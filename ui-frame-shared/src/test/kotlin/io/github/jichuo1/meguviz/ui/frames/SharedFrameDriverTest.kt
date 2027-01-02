// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.frames

import io.github.jichuo1.meguviz.ui.scheduler.FrameBudget
import io.github.jichuo1.meguviz.ui.scheduler.FrameTicket
import org.junit.Assert.*
import org.junit.Test

class SharedFrameDriverTest {
    /** Manual source: records requests and lets the test emit exactly one frame. */
    private class FakeSource : FrameSource {
        var requests = 0
        var cancels = 0
        private var callback: ((FrameBudget) -> Unit)? = null

        override fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket {
            check(this.callback == null) { "duplicate source request" }
            requests++
            this.callback = callback
            return FrameTicket {
                cancels++
                if (this.callback === callback) this.callback = null
            }
        }

        fun emit(budget: FrameBudget = FrameBudget(0)) {
            val current = checkNotNull(callback) { "no pending source request" }
            callback = null
            current(budget)
        }

        fun hasRequest(): Boolean = callback != null
    }

    @Test fun coalescesManyClientsIntoOneSourceRequest() {
        val source = FakeSource()
        val driver = SharedFrameDriver(source, ownerCheck = {})
        val seen = mutableListOf<Int>()
        repeat(3) { index -> driver.requestFrame { seen += index } }
        assertEquals(1, source.requests)
        assertEquals(3, driver.pendingCount)
        source.emit()
        assertEquals(listOf(0, 1, 2), seen)
        assertEquals(0, driver.pendingCount)
        assertFalse(source.hasRequest())
    }

    @Test fun staleTicketCannotCancelALaterRequest() {
        val source = FakeSource()
        val driver = SharedFrameDriver(source, ownerCheck = {})
        val seen = mutableListOf<String>()
        val stale = driver.requestFrame { seen += "first" }
        source.emit()
        driver.requestFrame { seen += "second" }
        stale.cancel()
        assertEquals(0, source.cancels)
        source.emit()
        assertEquals(listOf("first", "second"), seen)
    }

    @Test fun cancellingAllPendingCancelsTheSourceRequest() {
        val source = FakeSource()
        val driver = SharedFrameDriver(source, ownerCheck = {})
        val first = driver.requestFrame { fail("cancelled") }
        val second = driver.requestFrame { fail("cancelled") }
        first.cancel()
        assertTrue(source.hasRequest())
        second.cancel()
        assertFalse(source.hasRequest())
        assertEquals(1, source.cancels)
        assertEquals(0, driver.pendingCount)
    }

    @Test fun oneClientFailureDoesNotBlockTheOthers() {
        val source = FakeSource()
        val driver = SharedFrameDriver(source, ownerCheck = {})
        val seen = mutableListOf<String>()
        driver.requestFrame { error("boom") }
        driver.requestFrame { seen += "second" }
        source.emit()
        assertEquals(listOf("second"), seen)
        assertNotNull(driver.takeFailure())
        assertNull(driver.takeFailure())
    }

    @Test fun errorIsRethrownAfterFanOut() {
        val source = FakeSource()
        val driver = SharedFrameDriver(source, ownerCheck = {})
        val seen = mutableListOf<String>()
        driver.requestFrame { throw AssertionError("boom") }
        driver.requestFrame { seen += "second" }
        val failure = runCatching { source.emit() }.exceptionOrNull()
        assertTrue("Error must be rethrown after the fan-out", failure is AssertionError)
        assertEquals(listOf("second"), seen)
        assertNotNull(driver.takeFailure())
    }

    @Test fun reentrantRequestWaitsForTheNextFrame() {
        val source = FakeSource()
        val driver = SharedFrameDriver(source, ownerCheck = {})
        val seen = mutableListOf<String>()
        driver.requestFrame {
            seen += "outer"
            driver.requestFrame { seen += "inner" }
        }
        source.emit()
        assertEquals(listOf("outer"), seen)
        assertTrue(source.hasRequest())
        source.emit()
        assertEquals(listOf("outer", "inner"), seen)
    }

    @Test fun cancelFromInsideCallbackSkipsThatClient() {
        val source = FakeSource()
        val driver = SharedFrameDriver(source, ownerCheck = {})
        val seen = mutableListOf<String>()
        var second: FrameTicket? = null
        driver.requestFrame {
            seen += "first"
            second?.cancel()
        }
        second = driver.requestFrame { seen += "second" }
        source.emit()
        assertEquals(listOf("first"), seen)
    }

    @Test fun closeDropsPendingWithoutDelivering() {
        val source = FakeSource()
        val driver = SharedFrameDriver(source, ownerCheck = {})
        driver.requestFrame { fail("delivered after close") }
        driver.close()
        assertEquals(0, driver.pendingCount)
        assertFalse(source.hasRequest())
        assertThrows(IllegalStateException::class.java) { driver.requestFrame { } }
    }

    @Test fun closeFromInsideCallbackDoesNotThrowOrStarveTheIterator() {
        val source = FakeSource()
        val driver = SharedFrameDriver(source, ownerCheck = {})
        val seen = mutableListOf<String>()
        driver.requestFrame {
            seen += "first"
            driver.close()
        }
        driver.requestFrame { seen += "second" }
        // Must not throw ConcurrentModificationException into the platform callback.
        source.emit()
        assertEquals(listOf("first"), seen)
        assertEquals(0, driver.pendingCount)
    }

    @Test fun sourceFailureKeepsPendingRequestsAndRecordsDiagnostics() {
        var fail = false
        var pending: ((FrameBudget) -> Unit)? = null
        val flaky = object : FrameSource {
            override fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket {
                if (fail) throw IllegalStateException("source broken")
                pending = callback
                return FrameTicket { pending = null }
            }
        }
        val driver = SharedFrameDriver(flaky, ownerCheck = {})
        // Reentrant request from inside the fan-out forces a second source request; that request
        // is the one that fails, and it must not silently drop the reentrant client.
        val seen = mutableListOf<String>()
        driver.requestFrame { driver.requestFrame { seen += "reentrant" } }
        fail = true
        // The re-arm runs inside the platform frame callback: a non-Error must not escape there.
        checkNotNull(pending).invoke(FrameBudget(0))
        assertNotNull(driver.lastFailure)
        // The accepted request survives the failure, so the next requestFrame retries the source
        // instead of the driver becoming a permanent dead end.
        assertEquals(1, driver.pendingCount)
        fail = false
        driver.requestFrame { seen += "next" }
        checkNotNull(pending).invoke(FrameBudget(0))
        assertEquals(listOf("reentrant", "next"), seen)
    }

    @Test fun rearmErrorStillReachesThePlatform() {
        var fail = false
        var pending: ((FrameBudget) -> Unit)? = null
        val flaky = object : FrameSource {
            override fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket {
                if (fail) throw OutOfMemoryError("source exhausted")
                pending = callback
                return FrameTicket { pending = null }
            }
        }
        val driver = SharedFrameDriver(flaky, ownerCheck = {})
        driver.requestFrame { driver.requestFrame { } }
        fail = true
        assertThrows(OutOfMemoryError::class.java) { checkNotNull(pending).invoke(FrameBudget(0)) }
        assertEquals(1, driver.pendingCount)
    }

    @Test fun failedRequestIsNeverDeliveredAndRetriesDoNotAccumulate() {
        var fail = true
        var pending: ((FrameBudget) -> Unit)? = null
        val flaky = object : FrameSource {
            override fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket {
                if (fail) throw IllegalStateException("source broken")
                pending = callback
                return FrameTicket { pending = null }
            }
        }
        val driver = SharedFrameDriver(flaky, ownerCheck = {})
        val seen = mutableListOf<String>()
        // The caller sees an exception and holds no ticket, so nothing may stay behind.
        repeat(3) { attempt ->
            assertThrows(IllegalStateException::class.java) { driver.requestFrame { seen += "failed-$attempt" } }
        }
        assertEquals(0, driver.pendingCount)
        fail = false
        driver.requestFrame { seen += "accepted" }
        checkNotNull(pending).invoke(FrameBudget(0))
        assertEquals(listOf("accepted"), seen)
    }

    @Test fun failedRequestKeepsEarlierAcceptedRequests() {
        var fail = false
        val pending = mutableListOf<(FrameBudget) -> Unit>()
        val flaky = object : FrameSource {
            override fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket {
                if (fail) throw IllegalStateException("source broken")
                pending += callback
                return FrameTicket { pending.remove(callback) }
            }
        }
        val driver = SharedFrameDriver(flaky, ownerCheck = {})
        val seen = mutableListOf<String>()
        // The re-arm fails, leaving an accepted request pending without a source request.
        driver.requestFrame { driver.requestFrame { seen += "earlier" } }
        fail = true
        pending.removeAt(0).invoke(FrameBudget(0))
        assertThrows(IllegalStateException::class.java) { driver.requestFrame { seen += "failed" } }
        assertEquals(1, driver.pendingCount)
        fail = false
        driver.requestFrame { seen += "later" }
        pending.single().invoke(FrameBudget(0))
        assertEquals(listOf("earlier", "later"), seen)
    }

    @Test fun sourceFailureIsRetriedByTheNextRequest() {
        var fail = true
        var pending: ((FrameBudget) -> Unit)? = null
        val flaky = object : FrameSource {
            override fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket {
                if (fail) throw IllegalStateException("source broken")
                pending = callback
                return FrameTicket { pending = null }
            }
        }
        val driver = SharedFrameDriver(flaky, ownerCheck = {})
        val seen = mutableListOf<String>()
        assertThrows(IllegalStateException::class.java) { driver.requestFrame { seen += "failed" } }
        assertNotNull(driver.lastFailure)
        // The failed call was rolled back: its caller has no ticket to cancel it with.
        assertEquals(0, driver.pendingCount)
        fail = false
        driver.requestFrame { seen += "recovered" }
        assertEquals(1, driver.pendingCount)
        checkNotNull(pending).invoke(FrameBudget(0))
        assertEquals(listOf("recovered"), seen)
        assertEquals(0, driver.pendingCount)
    }

    @Test fun synchronousSourceIsRejectedInsteadOfRecursing() {
        val synchronous = object : FrameSource {
            override fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket {
                callback(FrameBudget(0))
                return FrameTicket { }
            }
        }
        val driver = SharedFrameDriver(synchronous, ownerCheck = {})
        val failure = runCatching { driver.requestFrame { } }.exceptionOrNull()
        assertTrue("synchronous delivery must be a contract failure: $failure", failure is IllegalStateException)
        assertTrue(
            "message must name the async contract: ${failure?.message}",
            failure?.message?.contains("asynchronously") == true,
        )
    }

    @Test fun secondDeliveryForOneRequestIsRejected() {
        var pending: ((FrameBudget) -> Unit)? = null
        val manual = object : FrameSource {
            override fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket {
                pending = callback
                return FrameTicket { pending = null }
            }
        }
        val driver = SharedFrameDriver(manual, ownerCheck = {})
        val seen = mutableListOf<String>()
        driver.requestFrame { seen += "once" }
        val deliver = checkNotNull(pending)
        deliver(FrameBudget(0))
        assertEquals(listOf("once"), seen)
        // A source that delivers one request twice would swap a map the outer fan-out is iterating.
        assertThrows(IllegalStateException::class.java) { deliver(FrameBudget(0)) }
        assertEquals(listOf("once"), seen)
    }

    @Test fun capacityRejectsBeyondMaxClients() {
        val source = FakeSource()
        val driver = SharedFrameDriver(source, ownerCheck = {})
        repeat(256) { driver.requestFrame { } }
        assertEquals(256, driver.pendingCount)
        assertEquals(1, source.requests)
        assertThrows(IllegalStateException::class.java) { driver.requestFrame { } }
        assertEquals(256, driver.pendingCount)
    }

    @Test fun closeIsIdempotentAndCancelsTheSourceRequest() {
        val source = FakeSource()
        val driver = SharedFrameDriver(source, ownerCheck = {})
        driver.requestFrame { fail("delivered after close") }
        driver.close()
        driver.close()
        assertEquals(0, driver.pendingCount)
        assertFalse(source.hasRequest())
        assertEquals(1, source.cancels)
    }

    @Test fun cancellationFailureDoesNotOverwriteAClientFailure() {
        var pending: ((FrameBudget) -> Unit)? = null
        val source = object : FrameSource {
            override fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket {
                pending = callback
                return FrameTicket { throw IllegalStateException("cancel broken") }
            }
        }
        val driver = SharedFrameDriver(source, ownerCheck = {})
        driver.requestFrame { error("root cause") }
        checkNotNull(pending).invoke(FrameBudget(0))
        driver.close()
        // The client's Error text is the root cause; a cancellation failure must not replace it.
        assertTrue("root cause must survive: ${driver.lastFailure}",
            driver.lastFailure?.contains("root cause") == true)
    }

    @Test fun rotatesStartCursorAcrossMultiClientFrames() {
        val source = FakeSource()
        val driver = SharedFrameDriver(source, ownerCheck = {})
        val frames = mutableListOf<List<Int>>()
        repeat(4) {
            val seen = mutableListOf<Int>()
            repeat(3) { client -> driver.requestFrame { seen += client } }
            source.emit()
            frames += seen
        }
        assertEquals(
            listOf(listOf(0, 1, 2), listOf(1, 2, 0), listOf(2, 0, 1), listOf(0, 1, 2)),
            frames,
        )
    }

    @Test fun compactionPreservesOrderAndAllowsCancellingShiftedRequests() {
        val source = FakeSource()
        val driver = SharedFrameDriver(source, ownerCheck = {})
        val seen = mutableListOf<Int>()
        val tickets = (0 until 8).map { id -> driver.requestFrame { seen += id } }
        // Cancel the first 6 so activeSize == 8 while activeLive == 2, then add 4 to trigger compaction.
        for (i in 0 until 6) tickets[i].cancel()
        assertEquals(2, driver.pendingCount)
        val extra = (8 until 12).map { id -> driver.requestFrame { seen += id } }
        assertEquals(6, driver.pendingCount)
        // Cancel a shifted entry using its pre-compaction ticket (forces binary-search path).
        tickets[7].cancel()
        extra[1].cancel()
        assertEquals(4, driver.pendingCount)
        source.emit()
        assertEquals(listOf(6, 8, 10, 11), seen)
        assertEquals(0, driver.pendingCount)
    }

    @Test fun deliverAndPendingCountEnforceOwnerCheck() {
        val source = FakeSource()
        var allowOwner = true
        val driver = SharedFrameDriver(source, ownerCheck = { check(allowOwner) { "wrong thread" } })
        driver.requestFrame { }
        allowOwner = false
        assertThrows(IllegalStateException::class.java) { driver.pendingCount }
        assertThrows(IllegalStateException::class.java) { source.emit() }
    }

    @Test fun sameErrorThrownByClientAndRearmDoesNotSelfSuppress() {
        val sharedError = AssertionError("shared fatal")
        var failRearm = false
        var pending: ((FrameBudget) -> Unit)? = null
        val source = object : FrameSource {
            override fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket {
                if (failRearm) throw sharedError
                pending = callback
                return FrameTicket { pending = null }
            }
        }
        val driver = SharedFrameDriver(source, ownerCheck = {})
        driver.requestFrame {
            driver.requestFrame { }
            failRearm = true
            throw sharedError
        }
        val thrown = assertThrows(AssertionError::class.java) {
            checkNotNull(pending).invoke(FrameBudget(0))
        }
        assertSame(sharedError, thrown)
        assertEquals(0, thrown.suppressed.size)
    }

    @Test fun realDeadlineExhaustionDispatchesAtLeastOneDefersRemainingAndRotatesCursor() {
        val source = FakeSource()
        val driver = SharedFrameDriver(source, ownerCheck = {})
        val seen = mutableListOf<String>()
        driver.requestFrame { seen += "c0" }
        val t1 = driver.requestFrame { seen += "c1" }
        driver.requestFrame { seen += "c2" }

        // Real deadline already within 1ms reserve: must dispatch client 0 (never starve), defer c1 & c2, and re-arm.
        val exhausted = FrameBudget(
            frameTimeNanos = System.nanoTime(),
            deadlineNanos = System.nanoTime() + 100_000L,
            estimated = false,
            source = "test.vsync",
        )
        source.emit(exhausted)
        assertEquals(listOf("c0"), seen)
        assertEquals(2, driver.pendingCount)
        assertTrue("deferred clients must re-arm FrameSource automatically", source.hasRequest())

        // Cancelling a deferred client via its original ticket still works cleanly!
        t1.cancel()
        assertEquals(1, driver.pendingCount)

        // Next frame delivers remaining deferred client c2.
        source.emit(FrameBudget(0L, deadlineNanos = null, estimated = true))
        assertEquals(listOf("c0", "c2"), seen)
        assertEquals(0, driver.pendingCount)

        // Now verify rotation across multiple real-deadline frames without starvation.
        seen.clear()
        driver.requestFrame { seen += "a" }
        driver.requestFrame { seen += "b" }
        driver.requestFrame { seen += "c" }
        repeat(3) {
            source.emit(
                FrameBudget(
                    frameTimeNanos = System.nanoTime(),
                    deadlineNanos = System.nanoTime() + 100_000L,
                    estimated = false,
                    source = "test.vsync",
                ),
            )
        }
        assertEquals(3, seen.size)
        assertEquals(setOf("a", "b", "c"), seen.toSet())
        assertEquals(0, driver.pendingCount)
    }

    @Test fun deliverPromotesFatalErrorOverNonFatalAssertionErrorAndRearmError() {
        val nonFatalErr = AssertionError("client assertion")
        val fatalErr = LinkageError("client fatal")
        val source = FakeSource()
        val driver = SharedFrameDriver(source, ownerCheck = {})
        driver.requestFrame { throw nonFatalErr }
        driver.requestFrame { throw fatalErr }
        val thrown = assertThrows(LinkageError::class.java) { source.emit() }
        assertSame(fatalErr, thrown)
        assertEquals(1, thrown.suppressed.size)
        assertSame(nonFatalErr, thrown.suppressed[0])

        // Re-arm fatal OutOfMemoryError is promoted over client non-fatal AssertionError.
        var failRearm = false
        var pending: ((FrameBudget) -> Unit)? = null
        val oom = OutOfMemoryError("rearm oom")
        val flakySource = object : FrameSource {
            override fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket {
                if (failRearm) throw oom
                pending = callback
                return FrameTicket { pending = null }
            }
        }
        val driver2 = SharedFrameDriver(flakySource, ownerCheck = {})
        val clientErr = AssertionError("client assertion 2")
        driver2.requestFrame {
            driver2.requestFrame { }
            failRearm = true
            throw clientErr
        }
        val promoted = assertThrows(OutOfMemoryError::class.java) { pending!!.invoke(FrameBudget(0)) }
        assertSame(oom, promoted)
        assertEquals(1, promoted.suppressed.size)
        assertSame(clientErr, promoted.suppressed[0])
    }

    @Test fun idleBuffersShrinkAfterLowWaterHysteresisAndReleaseOnClose() {
        val source = FakeSource()
        val driver = SharedFrameDriver(source, ownerCheck = {})
        val activeIdsField = SharedFrameDriver::class.java.getDeclaredField("activeIds").apply { isAccessible = true }
        val snapshotIdsField = SharedFrameDriver::class.java.getDeclaredField("snapshotIds").apply { isAccessible = true }

        repeat(40) { driver.requestFrame { } }
        source.emit()
        assertTrue((snapshotIdsField.get(driver) as LongArray).size > 32)

        // 8 consecutive low-water frames shrink buffers back to INITIAL_CAPACITY (8).
        repeat(8) {
            driver.requestFrame { }
            source.emit()
        }
        assertEquals(8, (snapshotIdsField.get(driver) as LongArray).size)
        assertEquals(8, (activeIdsField.get(driver) as LongArray).size)

        driver.close()
        assertEquals(0, (activeIdsField.get(driver) as LongArray).size)
        assertEquals(0, (snapshotIdsField.get(driver) as LongArray).size)
    }

    @Test fun yieldedMultiClientWithReentrantHeadResetsCursorAndServesAllFourClientsWithoutStarvation() {
        val source = FakeSource()
        val driver = SharedFrameDriver(source, ownerCheck = {})
        val seen = mutableListOf<String>()

        fun rearmA() {
            driver.requestFrame {
                seen += "a"
                rearmA()
            }
        }
        rearmA()
        driver.requestFrame { seen += "b" }
        driver.requestFrame { seen += "c" }
        driver.requestFrame { seen += "d" }

        repeat(4) {
            source.emit(
                FrameBudget(
                    frameTimeNanos = System.nanoTime(),
                    deadlineNanos = System.nanoTime() + 100_000L,
                    estimated = false,
                    source = "test.vsync",
                ),
            )
        }
        assertEquals(listOf("a", "b", "c", "d"), seen)
        assertEquals(1, driver.pendingCount)
        driver.close()
    }

    @Test fun zeroWorkReporterClientDoesNotStarveSiblingAndFatalErrorAbortsFanoutAndLegacyCtorSurvives() {
        val source = FakeSource()
        var clock = 1_000_000L
        val driver = SharedFrameDriver(source, "test.shared", ownerCheck = {}, nanoTime = { clock })
        val ran = mutableListOf<String>()

        val zeroWorkClient = object : (FrameBudget) -> Unit, io.github.jichuo1.meguviz.ui.scheduler.FrameWorkReporter {
            override fun invoke(budget: FrameBudget) {
                ran += "zero"
                // Enter the 1ms reserve tail (isDeadlineExhausted == true) while still before hard deadline.
                clock = budget.deadlineNanos!! - 500_000L
            }
            override fun lastFrameWorkCount(): Int = 0
        }
        driver.requestFrame(zeroWorkClient)
        driver.requestFrame { ran += "sibling" }
        source.emit(FrameBudget(frameTimeNanos = clock, deadlineNanos = clock + 2_000_000L, estimated = false, source = "test"))
        assertEquals("zero-work first client must not defer sibling client before hard deadline", listOf("zero", "sibling"), ran)

        // Past hard deadline (now >= deadline), even a zero-work first client must yield remaining clients.
        val lateRan = mutableListOf<String>()
        val lateZeroWork = object : (FrameBudget) -> Unit, io.github.jichuo1.meguviz.ui.scheduler.FrameWorkReporter {
            override fun invoke(budget: FrameBudget) {
                lateRan += "zero"
                clock = budget.deadlineNanos!!
            }
            override fun lastFrameWorkCount(): Int = 0
        }
        driver.requestFrame(lateZeroWork)
        driver.requestFrame { lateRan += "late-sibling" }
        source.emit(FrameBudget(frameTimeNanos = clock, deadlineNanos = clock + 2_000_000L, estimated = false, source = "test"))
        assertEquals("hard deadline must yield remaining clients even after zero-work client", listOf("zero"), lateRan)
        assertEquals(1, driver.pendingCount)
        source.emit(FrameBudget(frameTimeNanos = clock, source = "test"))
        assertEquals(listOf("zero", "late-sibling"), lateRan)

        // Fatal error aborts remaining clients immediately without re-arming and clears pending active callbacks.
        val afterFatal = mutableListOf<String>()
        val linkage = LinkageError("fatal linkage")
        driver.requestFrame {
            afterFatal += "first"
            driver.requestFrame { afterFatal += "reentrant-dropped" }
            throw linkage
        }
        driver.requestFrame { afterFatal += "second" }
        val thrown = assertThrows(LinkageError::class.java) {
            source.emit(FrameBudget(frameTimeNanos = clock, source = "test"))
        }
        assertSame(linkage, thrown)
        assertEquals(listOf("first"), afterFatal)
        assertEquals(0, driver.pendingCount)
        driver.close()

        // Confirm legacy 3-arg constructor and Kotlin $default bridge remain intact.
        SharedFrameDriver::class.java.getConstructor(
            FrameSource::class.java,
            String::class.java,
            Function0::class.java,
        )
        SharedFrameDriver::class.java.getDeclaredConstructor(
            FrameSource::class.java,
            String::class.java,
            Function0::class.java,
            Int::class.javaPrimitiveType,
            kotlin.jvm.internal.DefaultConstructorMarker::class.java,
        )
    }
}
