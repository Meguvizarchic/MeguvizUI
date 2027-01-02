// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.prewarm

import io.github.jichuo1.meguviz.ui.scheduler.UiScheduler
import io.github.jichuo1.meguviz.ui.testkit.VirtualFrameDriver
import org.junit.Assert.*
import org.junit.Test

class UiPrewarmerTest {
    private val driver = VirtualFrameDriver()
    private val scheduler = UiScheduler(driver, {}, nanoTime = { 0L })
    private val events = mutableListOf<String>()

    private fun work(
        current: () -> Boolean = { true },
        step: () -> Boolean = { true },
    ) = PrewarmWork(current, step, { events += "ready" }, { events += "discard:$it" })

    @Test fun oneUnitPerFrameUsesOnlyTheExistingDriver() {
        val queue = UiPrewarmer(scheduler, {}, maxUnitNanos = Long.MAX_VALUE)
        var units = 0
        assertEquals(PrewarmSubmission.Accepted, queue.submit(work(step = { ++units == 3 })))
        assertEquals(1, driver.pendingCount)
        repeat(2) { driver.tick(); assertTrue(events.isEmpty()); assertEquals(it + 1, units) }
        driver.tick()
        assertEquals(listOf("ready"), events)
        assertEquals(0, queue.pendingCount)
        assertEquals(0, driver.pendingCount)
    }

    @Test fun rejectedSubmissionLeavesOwnershipWithCaller() {
        run {
            val queue = UiPrewarmer(scheduler, {}, capacity = 1, maxUnitNanos = Long.MAX_VALUE)
            assertEquals(PrewarmSubmission.Accepted, queue.submit(work()))
            assertEquals(PrewarmSubmission.AtCapacity, queue.submit(work()))
            queue.cancel()
            assertEquals(listOf("discard:CANCELLED"), events)
            assertEquals(0, driver.pendingCount)
            driver.tick()
            assertEquals(1, events.size)
        }
        events.clear()
        run {
            val driver = VirtualFrameDriver()
            val full = UiScheduler(driver, {}, commandCapacity = 1, nanoTime = { 0L })
            full.submitCommand {}
            val queue = UiPrewarmer(full, {})
            assertEquals(PrewarmSubmission.SchedulerUnavailable, queue.submit(work()))
            assertEquals(0, queue.pendingCount)
            assertTrue(events.isEmpty())
        }
    }

    @Test fun changedGenerationIsDiscardedBeforeAndAfterAUnit() {
        val queue = UiPrewarmer(scheduler, {}, maxUnitNanos = Long.MAX_VALUE)
        var current = true
        queue.submit(work(current = { current }, step = { current = false; true }))
        driver.tick()
        assertEquals(listOf("discard:RESOURCE_CHANGED"), events)
        queue.submit(work(current = { false }))
        driver.tick()
        assertEquals(listOf("discard:RESOURCE_CHANGED", "discard:RESOURCE_CHANGED"), events)
    }

    @Test fun lowMemoryDetachAndCloseReleaseStagedReferences() {
        val queue = UiPrewarmer(scheduler, {}, maxUnitNanos = Long.MAX_VALUE)
        queue.submit(work()); queue.onLowMemory()
        queue.submit(work()); queue.onDetached()
        queue.submit(work()); queue.close()
        assertEquals(listOf("discard:LOW_MEMORY", "discard:DETACHED", "discard:CLOSED"), events)
        assertEquals(PrewarmSubmission.Closed, queue.submit(work()))
        assertEquals(0, driver.pendingCount)
    }

    @Test fun longUnitIsDetectedAfterItReturnsAndDoesNotPublishResult() {
        var time = 0L
        val queue = UiPrewarmer(scheduler, {}, maxUnitNanos = 5, nanoTime = { time })
        queue.submit(work(step = { time += 6; true }))
        driver.tick()
        assertEquals(listOf("discard:OVER_BUDGET"), events)
        assertEquals(0, driver.pendingCount)
    }

    @Test fun unitLimitDoesNotAllowUnboundedRescheduling() {
        val queue = UiPrewarmer(scheduler, {}, maxUnitsPerWork = 2, maxUnitNanos = Long.MAX_VALUE)
        queue.submit(work(step = { false }))
        driver.tick(); driver.tick()
        assertEquals(listOf("discard:UNIT_LIMIT"), events)
        assertEquals(0, driver.pendingCount)
    }

    @Test fun reentrantCancelAndCloseDeferReleaseUntilUnitReturns() {
        run {
            val queue = UiPrewarmer(scheduler, {}, maxUnitNanos = Long.MAX_VALUE)
            queue.submit(work(step = {
                events += "before"
                queue.cancel()
                events += "after"
                true
            }))
            driver.tick()
            assertEquals(listOf("before", "after", "discard:CANCELLED"), events)
            assertEquals(0, driver.pendingCount)
        }
        events.clear()
        run {
            val driver = VirtualFrameDriver()
            val scheduler = UiScheduler(driver, {}, nanoTime = { 0L })
            val queue = UiPrewarmer(scheduler, {}, maxUnitNanos = Long.MAX_VALUE)
            queue.submit(work(step = { events += "before"; queue.close(); events += "after"; true }))
            driver.tick()
            assertEquals(listOf("before", "after", "discard:CLOSED"), events)
            assertEquals(PrewarmSubmission.Closed, queue.submit(work()))
        }
    }

    @Test fun failureDiscardsCurrentAndRemainingTasksWithoutPublishing() {
        val queue = UiPrewarmer(scheduler, {}, maxUnitNanos = Long.MAX_VALUE)
        queue.submit(work(step = { error("creation failed") }))
        queue.submit(work())
        driver.tick()
        assertEquals(listOf("discard:FAILED", "discard:FAILED"), events)
        assertEquals(0, queue.pendingCount)
        assertEquals(io.github.jichuo1.meguviz.ui.scheduler.SchedulerState.FAULTED, scheduler.state)
    }

    @Test fun ownerCheckRejectsBackgroundSubmission() {
        val owner = Thread.currentThread()
        val queue = UiPrewarmer(scheduler, { check(Thread.currentThread() === owner) }, maxUnitNanos = Long.MAX_VALUE)
        var failure: Throwable? = null
        val thread = Thread {
            try { queue.submit(work()) } catch (error: Throwable) { failure = error }
        }
        thread.start()
        thread.join()
        assertTrue(failure is IllegalStateException)
        assertEquals(0, queue.pendingCount)
        assertEquals(0, driver.pendingCount)
    }

    @Test fun reentrantCancelCleanupFailureDoesNotReplaceWorkFailure() {
        val queue = UiPrewarmer(scheduler, {}, maxUnitNanos = Long.MAX_VALUE)
        queue.submit(PrewarmWork({ true }, { queue.cancel(); error("work failure") }, {}, { error("cleanup failure") }))
        driver.tick()
        assertEquals("work failure", scheduler.failure?.message)
        assertEquals(0, queue.pendingCount)
    }

    @Test fun resourceValidationMayCancelWithoutFaultingScheduler() {
        val queue = UiPrewarmer(scheduler, {}, maxUnitNanos = Long.MAX_VALUE)
        var checks = 0
        queue.submit(work(current = { checks++; if (checks == 2) { queue.cancel(); false } else true }))
        driver.tick()
        assertEquals(listOf("discard:CANCELLED"), events)
        assertEquals(io.github.jichuo1.meguviz.ui.scheduler.SchedulerState.ACTIVE, scheduler.state)
    }

    @Test fun externalSchedulerFaultRejectsAndReleasesPreviouslyAdmittedWork() {
        val queue = UiPrewarmer(scheduler, {}, maxUnitNanos = Long.MAX_VALUE)
        queue.submit(work())
        scheduler.submitState("unrelated") { error("external failure") }
        driver.tick()
        assertEquals(io.github.jichuo1.meguviz.ui.scheduler.SchedulerState.FAULTED, scheduler.state)
        assertEquals(PrewarmSubmission.SchedulerUnavailable, queue.submit(work()))
        assertEquals(listOf("discard:SCHEDULER_UNAVAILABLE"), events)
        assertEquals(0, queue.pendingCount)
    }

    @Test fun selfHealsAfterSchedulerPauseAndResumeWithoutOnDetached() {
        val queue = UiPrewarmer(scheduler, {}, maxUnitNanos = Long.MAX_VALUE)
        assertEquals(PrewarmSubmission.Accepted, queue.submit(work()))
        scheduler.pause(clearPending = true)
        scheduler.resume()
        assertEquals(0, driver.pendingCount)
        assertEquals(PrewarmSubmission.Accepted, queue.submit(work()))
        assertEquals(1, driver.pendingCount)
        driver.tick()
        driver.tick()
        assertEquals(listOf("ready", "ready"), events)
        assertEquals(0, queue.pendingCount)
    }

    @Test fun selfHealsAfterExternalFaultAndRecoverViaCheckScheduler() {
        val queue = UiPrewarmer(scheduler, {}, maxUnitNanos = Long.MAX_VALUE)
        assertEquals(PrewarmSubmission.Accepted, queue.submit(work()))
        scheduler.submitState("unrelated") { error("boom") }
        driver.tick()
        scheduler.recover()
        assertTrue(queue.checkScheduler())
        assertEquals(1, driver.pendingCount)
        driver.tick()
        assertEquals(listOf("ready"), events)
        assertEquals(0, queue.pendingCount)
    }

    @Test fun skipsConsecutiveStaleEntriesWithinSingleFrame() {
        val queue = UiPrewarmer(scheduler, {}, capacity = 4, maxUnitNanos = Long.MAX_VALUE)
        assertEquals(PrewarmSubmission.Accepted, queue.submit(work(current = { false })))
        assertEquals(PrewarmSubmission.Accepted, queue.submit(work(current = { false })))
        assertEquals(PrewarmSubmission.Accepted, queue.submit(work(current = { true })))
        driver.tick()
        assertEquals(listOf("discard:RESOURCE_CHANGED", "discard:RESOURCE_CHANGED", "ready"), events)
        assertEquals(0, queue.pendingCount)
        assertEquals(0, driver.pendingCount)
    }

    @Test fun preStepIsNeededDoesNotSelfInvalidateCompletedUnitAndStillChecksBudget() {
        var time = 0L
        val queue = UiPrewarmer(scheduler, {}, maxUnitNanos = 5L, nanoTime = { time })
        var built = false
        assertEquals(
            PrewarmSubmission.Accepted,
            queue.submit(
                PrewarmWork(
                    isCurrent = { true },
                    isNeeded = { !built },
                    step = {
                        built = true
                        time += 2L
                        true
                    },
                    ready = { events += "ready:built" },
                    discard = { events += "discard:$it" },
                ),
            ),
        )
        driver.tick()
        assertEquals(listOf("ready:built"), events)

        // When step flips isNeeded to false AND exceeds budget, OVER_BUDGET still triggers properly.
        var builtSlow = false
        assertEquals(
            PrewarmSubmission.Accepted,
            queue.submit(
                PrewarmWork(
                    isCurrent = { true },
                    isNeeded = { !builtSlow },
                    step = {
                        builtSlow = true
                        time += 6L
                        true
                    },
                    ready = { events += "ready:slow" },
                    discard = { events += "discard:$it" },
                ),
            ),
        )
        driver.tick()
        assertEquals(listOf("ready:built", "discard:OVER_BUDGET"), events)
    }

    @Test fun preStepIsNeededFalseSkipsStepAndAdvancesInSameFrame() {
        val queue = UiPrewarmer(scheduler, {}, capacity = 4, maxUnitNanos = Long.MAX_VALUE)
        var skippedStepCalls = 0
        assertEquals(
            PrewarmSubmission.Accepted,
            queue.submit(
                PrewarmWork(
                    isCurrent = { true },
                    isNeeded = { false },
                    step = { skippedStepCalls++; true },
                    ready = { events += "ready:first" },
                    discard = { events += "discard:first:$it" },
                ),
            ),
        )
        assertEquals(
            PrewarmSubmission.Accepted,
            queue.submit(
                PrewarmWork(
                    isCurrent = { true },
                    isNeeded = { true },
                    step = { true },
                    ready = { events += "ready:second" },
                    discard = { events += "discard:second:$it" },
                ),
            ),
        )
        driver.tick()
        assertEquals(0, skippedStepCalls)
        assertEquals(listOf("discard:first:CANCELLED", "ready:second"), events)
        assertEquals(0, queue.pendingCount)
        assertEquals(0, driver.pendingCount)
    }

    @Test fun postStepEnvironmentChangeAndReentrantCancelInIsNeededStaySafe() {
        val queue = UiPrewarmer(scheduler, {}, maxUnitNanos = Long.MAX_VALUE)
        var envValid = true
        var built = false
        assertEquals(
            PrewarmSubmission.Accepted,
            queue.submit(
                PrewarmWork(
                    isCurrent = { envValid },
                    isNeeded = { !built },
                    step = {
                        built = true
                        envValid = false
                        true
                    },
                    ready = { events += "ready:env" },
                    discard = { events += "discard:env:$it" },
                ),
            ),
        )
        driver.tick()
        assertEquals(listOf("discard:env:RESOURCE_CHANGED"), events)

        // Reentrant cancel inside isNeeded must not double-discard or fault the scheduler.
        assertEquals(
            PrewarmSubmission.Accepted,
            queue.submit(
                PrewarmWork(
                    isCurrent = { true },
                    isNeeded = {
                        queue.cancel()
                        false
                    },
                    step = { error("step must not run after cancel in isNeeded") },
                    ready = { events += "ready:reentrant" },
                    discard = { events += "discard:reentrant:$it" },
                ),
            ),
        )
        driver.tick()
        assertEquals(listOf("discard:env:RESOURCE_CHANGED", "discard:reentrant:CANCELLED"), events)
        assertEquals(io.github.jichuo1.meguviz.ui.scheduler.SchedulerState.ACTIVE, scheduler.state)
    }

    @Test fun fatalCleanupErrorInFinallyIsPromotedOverNonFatalStepFailure() {
        val queue = UiPrewarmer(scheduler, {}, maxUnitNanos = Long.MAX_VALUE)
        val nonFatal = IllegalStateException("step failure")
        val fatal = AssertionError("fatal discard failure")
        queue.submit(
            PrewarmWork(
                isCurrent = { true },
                step = {
                    queue.cancel()
                    throw nonFatal
                },
                ready = { },
                discard = { throw fatal },
            ),
        )
        val thrown = assertThrows(AssertionError::class.java) { driver.tick() }
        assertSame(fatal, thrown)
        assertEquals(1, thrown.suppressed.size)
        assertSame(nonFatal, thrown.suppressed[0])
    }

    @Test fun fatalErrorInReadyDiscardIsPromotedOverNonFatalReadyFailure() {
        val queue = UiPrewarmer(scheduler, {}, maxUnitNanos = Long.MAX_VALUE)
        val nonFatal = IllegalStateException("ready failed")
        val fatal = LinkageError("fatal discard")
        queue.submit(
            PrewarmWork(
                isCurrent = { true },
                step = { true },
                ready = { throw nonFatal },
                discard = { throw fatal },
            ),
        )
        val thrown = assertThrows(LinkageError::class.java) { driver.tick() }
        assertSame(fatal, thrown)
        assertEquals(1, thrown.suppressed.size)
        assertSame(nonFatal, thrown.suppressed[0])
    }

    @Test fun selfHealsOnSharedSchedulerEvenWhenExternalClientsKeepCommandQueueNonEmpty() {
        val queue = UiPrewarmer(scheduler, {}, maxUnitNanos = Long.MAX_VALUE)
        assertEquals(PrewarmSubmission.Accepted, queue.submit(work()))

        // Pause clears all pending commands (including prewarmer's scheduled command), then resume.
        scheduler.pause(clearPending = true)
        scheduler.resume()

        // Another client immediately enqueues a command, so scheduler.pendingCommandCount == 1 (non-empty!).
        val externalLog = mutableListOf<String>()
        scheduler.submitCommand { externalLog += "external" }
        assertEquals(1, scheduler.pendingCommandCount)

        // Generation-sentinel probe must detect that prewarmer's own command is gone and reschedule it.
        assertTrue(queue.checkScheduler())
        assertEquals(2, scheduler.pendingCommandCount)
        driver.tick()
        assertEquals(listOf("external"), externalLog)
        assertEquals(listOf("ready"), events)
        assertEquals(0, queue.pendingCount)
    }

    @Test fun sixtyFourBitElapsedOverflowTriggersOverBudgetInsteadOfWrappingNegative() {
        var now = Long.MIN_VALUE + 10L
        val queue = UiPrewarmer(scheduler, {}, maxUnitNanos = 1_000_000L, nanoTime = { now })
        queue.submit(work(step = {
            now = Long.MAX_VALUE - 10L // finished - started overflows signed Long to negative without saturation
            true
        }))
        driver.tick()
        assertEquals(listOf("discard:OVER_BUDGET"), events)
        assertEquals(0, queue.pendingCount)
    }

    @Test fun yieldingModeContinuesOverBudgetUnitsUntilCompleteOrUnitLimit() {
        var now = 0L
        val queue = UiPrewarmer.yielding(scheduler, {}, maxUnitsPerWork = 3, maxUnitNanos = 5L, nanoTime = { now })
        var steps = 0
        queue.submit(work(step = {
            now += 20L // exceeds maxUnitNanos every step
            ++steps == 2
        }))
        driver.tick()
        assertTrue("incomplete over-budget unit must yield instead of discarding", events.isEmpty())
        assertEquals(1, queue.pendingCount)
        driver.tick()
        assertEquals(listOf("ready"), events)
        assertEquals(0, queue.pendingCount)

        // Still enforces maxUnitsPerWork in yielding mode.
        events.clear()
        queue.submit(work(step = { now += 20L; false }))
        repeat(3) { driver.tick() }
        assertEquals(listOf("discard:UNIT_LIMIT"), events)
    }

    @Test fun attachSubscribesToSessionDetachResourcesAndCloseAndUnsubscribesOnClose() {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
        val context = allocate.invoke(unsafe, android.content.ContextWrapper::class.java) as android.content.Context
        val localDriver = VirtualFrameDriver()
        val sessionCtor = io.github.jichuo1.meguviz.ui.UiSession::class.java.getDeclaredConstructor(
            io.github.jichuo1.meguviz.ui.CreationEnvironment::class.java,
            io.github.jichuo1.meguviz.ui.scheduler.UiFrameDriver::class.java,
            Thread::class.java,
            io.github.jichuo1.meguviz.ui.scheduler.OwnerThreadDispatcher::class.java,
        ).apply { isAccessible = true }
        val session = sessionCtor.newInstance(
            io.github.jichuo1.meguviz.ui.CreationEnvironment(context),
            localDriver,
            Thread.currentThread(),
            io.github.jichuo1.meguviz.ui.scheduler.OwnerThreadDispatcher { true },
        )
        try {
            val prewarmer = UiPrewarmer.attach(session, maxUnitNanos = Long.MAX_VALUE)
            assertEquals(PrewarmSubmission.Accepted, prewarmer.submit(work()))
            session.invalidateResources()
            assertEquals(listOf("discard:RESOURCE_CHANGED"), events)

            assertEquals(PrewarmSubmission.Accepted, prewarmer.submit(work()))
            session.detach()
            assertEquals(listOf("discard:RESOURCE_CHANGED", "discard:DETACHED"), events)

            session.reattach()
            assertEquals(PrewarmSubmission.Accepted, prewarmer.submit(work()))
            prewarmer.close()
            assertEquals(listOf("discard:RESOURCE_CHANGED", "discard:DETACHED", "discard:CLOSED"), events)
            assertEquals(PrewarmSubmission.Closed, prewarmer.submit(work()))
        } finally {
            session.scheduler.close()
        }
    }

    @Test fun checkSchedulerIsO1WithoutScanningUnrelatedPendingWorkDuringCoalesces() {
        val queue = UiPrewarmer(scheduler, {}, capacity = 4, maxUnitNanos = Long.MAX_VALUE)
        assertEquals(PrewarmSubmission.Accepted, queue.submit(work()))

        var unrelatedStateValidChecks = 0
        var unrelatedCommandValidChecks = 0
        scheduler.submitCommand(isValid = { unrelatedCommandValidChecks++; true }) {}
        repeat(20) {
            scheduler.submitState("hot-slot", isValid = { unrelatedStateValidChecks++; true }) {}
        }
        assertTrue(
            "coalescing states should advance releasedOperations without clearing commands",
            scheduler.counters.releasedOperations >= 19L,
        )

        repeat(5) {
            assertTrue(queue.checkScheduler())
        }
        assertEquals(PrewarmSubmission.Accepted, queue.submit(work()))
        assertEquals("checkScheduler must not call discardInvalid() to scan pending states", 0, unrelatedStateValidChecks)
        assertEquals("checkScheduler must not call discardInvalid() to scan pending commands", 0, unrelatedCommandValidChecks)
        assertEquals(2, scheduler.pendingCommandCount)

        driver.tick()
        driver.tick()
        assertEquals(listOf("ready", "ready"), events)
        assertEquals(0, queue.pendingCount)
    }

    @Test fun checkSchedulerPreservesCommandAcrossNonClearingPauseAndResume() {
        val queue = UiPrewarmer(scheduler, {}, maxUnitNanos = Long.MAX_VALUE)
        assertEquals(PrewarmSubmission.Accepted, queue.submit(work()))
        assertEquals(1, scheduler.pendingCommandCount)

        scheduler.pause(clearPending = false)
        scheduler.resume()
        assertTrue(queue.checkScheduler())
        assertEquals("non-clearing pause/resume keeps original prewarm command queued", 1, scheduler.pendingCommandCount)

        driver.tick()
        assertEquals(listOf("ready"), events)
        assertEquals(0, queue.pendingCount)
    }

    @Test fun staleDiscardBurstYieldsToNextFrameWhenOverBudgetInStandardMode() {
        var now = 0L
        val queue = UiPrewarmer(scheduler, {}, capacity = 4, maxUnitNanos = 5L, nanoTime = { now })
        queue.submit(PrewarmWork({ false }, { true }, { events += "ready:0" }, { now += 10L; events += "discard:0:$it" }))
        queue.submit(PrewarmWork({ false }, { true }, { events += "ready:1" }, { events += "discard:1:$it" }))
        queue.submit(work())

        driver.tick()
        assertEquals(listOf("discard:0:RESOURCE_CHANGED"), events)
        assertEquals(2, queue.pendingCount)
        assertEquals(1, driver.pendingCount)

        driver.tick()
        assertEquals(listOf("discard:0:RESOURCE_CHANGED", "discard:1:RESOURCE_CHANGED", "ready"), events)
        assertEquals(0, queue.pendingCount)
        assertEquals(0, driver.pendingCount)
    }

    @Test fun checkSchedulerIgnoresAsyncHandoffDropButReschedulesAfterOwnerClearQueues() {
        val asyncDriver = VirtualFrameDriver()
        val asyncScheduler = UiScheduler(
            driver = asyncDriver,
            assertOwner = {},
            dispatcher = io.github.jichuo1.meguviz.ui.scheduler.OwnerThreadDispatcher { true },
        )
        try {
            val queue = UiPrewarmer(asyncScheduler, {}, maxUnitNanos = Long.MAX_VALUE)
            assertEquals(PrewarmSubmission.Accepted, queue.submit(work()))
            assertEquals(1, asyncScheduler.pendingCommandCount)
            val epochBefore = asyncScheduler.ownerQueueClearEpoch

            // Stage async work and simulate clearHandoffLocked() advancing releasedOperations without clearing owner queues.
            assertEquals(
                io.github.jichuo1.meguviz.ui.scheduler.SubmitResult.Accepted,
                asyncScheduler.submitStateAsync("bg-slot") {},
            )
            val clearHandoff = UiScheduler::class.java.getDeclaredMethod("dropHandoff").apply { isAccessible = true }
            val releasedBefore = asyncScheduler.counters.releasedOperations
            clearHandoff.invoke(asyncScheduler)
            assertTrue("handoff drop advances releasedOperations", asyncScheduler.counters.releasedOperations > releasedBefore)
            assertEquals("handoff drop must not advance ownerQueueClearEpoch", epochBefore, asyncScheduler.ownerQueueClearEpoch)
            assertTrue(queue.checkScheduler())
            assertEquals("checkScheduler must not duplicate the live prewarm command", 1, asyncScheduler.pendingCommandCount)

            // Owner queue clear (pause(clearPending = true)) MUST advance ownerQueueClearEpoch and trigger reschedule.
            asyncScheduler.pause(clearPending = true)
            assertTrue(asyncScheduler.ownerQueueClearEpoch > epochBefore)
            assertEquals(0, asyncScheduler.pendingCommandCount)
            asyncScheduler.resume()
            assertTrue(queue.checkScheduler())
            assertEquals(1, asyncScheduler.pendingCommandCount)
            asyncDriver.tick()
            assertEquals(listOf("ready"), events)
        } finally {
            asyncScheduler.close()
        }
    }
}
