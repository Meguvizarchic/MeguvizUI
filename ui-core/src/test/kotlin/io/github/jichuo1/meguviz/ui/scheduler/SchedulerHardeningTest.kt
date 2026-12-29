// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.scheduler

import io.github.jichuo1.meguviz.ui.testkit.VirtualFrameDriver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Regression tests for Wave 2 UiScheduler P0 fixes and flat StateTable/CommandQueue structures. */
class SchedulerHardeningTest {

    private class QueueDispatcher : OwnerThreadDispatcher {
        val posted = ArrayDeque<Runnable>()
        var throwOnPost: RuntimeException? = null

        override fun post(callback: Runnable): Boolean {
            throwOnPost?.let { throw it }
            posted.addLast(callback)
            return true
        }

        fun drainAll() {
            while (true) {
                val next = posted.pollFirst() ?: break
                next.run()
            }
        }
    }

    @Test
    fun stagedWorkJoiningCurrentFrameRequestsNoGhostFrame() {
        val driver = VirtualFrameDriver()
        val dispatcher = QueueDispatcher()
        val scheduler = UiScheduler(driver, {}, 64, 64, 64, Long.MAX_VALUE, { 0L }, dispatcher)
        val log = mutableListOf<String>()

        assertEquals(SubmitResult.Accepted, scheduler.submitState("sync") { log += "sync" })
        assertEquals(SubmitResult.Accepted, scheduler.submitStateAsync("async") { log += "async" })
        assertEquals(1, driver.pendingCount)

        driver.tick()

        assertEquals(listOf("sync", "async"), log)
        assertEquals("draining all work in one frame must not schedule a ghost frame", 0, driver.pendingCount)
        assertEquals(1L, scheduler.counters.requestedFrames)
        assertEquals(1L, scheduler.counters.drainedFrames)
        scheduler.close()
    }

    @Test
    fun discardInvalidRecoversStrandedAsyncLeftovers() {
        // Command channel leftover behind a full owner queue
        run {
            val driver = VirtualFrameDriver()
            val dispatcher = QueueDispatcher()
            val scheduler = UiScheduler(driver, {}, stateCapacity = 4, commandCapacity = 1, maxOperationsPerFrame = 4, maxFrameWorkNanos = Long.MAX_VALUE, nanoTime = { 0L }, dispatcher = dispatcher)
            var valid = true
            val log = mutableListOf<String>()
            assertEquals(SubmitResult.Accepted, scheduler.submitCommand({ valid }) { log += "stale" })
            assertEquals(SubmitResult.Accepted, scheduler.submitCommandAsync { log += "async-cmd" })
            dispatcher.drainAll() // owner queue is full -> async-cmd stays as handoff leftover
            assertEquals(1, scheduler.pendingCommandCount)

            valid = false
            scheduler.discardInvalid()

            assertEquals("leftover command must be pulled in after discardInvalid frees space", 1, scheduler.pendingCommandCount)
            assertEquals("a frame must remain scheduled for the recovered leftover", 1, driver.pendingCount)
            driver.tick()
            assertEquals(listOf("async-cmd"), log)
            assertEquals(0, driver.pendingCount)
            scheduler.close()
        }
        // State channel leftover behind a full owner queue
        run {
            val driver = VirtualFrameDriver()
            val dispatcher = QueueDispatcher()
            val scheduler = UiScheduler(driver, {}, stateCapacity = 1, commandCapacity = 4, maxOperationsPerFrame = 4, maxFrameWorkNanos = Long.MAX_VALUE, nanoTime = { 0L }, dispatcher = dispatcher)
            var valid = true
            val log = mutableListOf<String>()
            assertEquals(SubmitResult.Accepted, scheduler.submitState("a", { valid }) { log += "stale" })
            assertEquals(SubmitResult.Accepted, scheduler.submitStateAsync("b") { log += "async-state" })
            dispatcher.drainAll()
            assertEquals(1, scheduler.pendingStateCount)

            valid = false
            scheduler.discardInvalid()

            assertEquals(1, scheduler.pendingStateCount)
            assertEquals(1, driver.pendingCount)
            driver.tick()
            assertEquals(listOf("async-state"), log)
            assertEquals(0, driver.pendingCount)
            scheduler.close()
        }
    }

    @Test
    fun postDrainMergesLeftoversAndRequestsExactlyOneNextFrame() {
        val driver = VirtualFrameDriver()
        val dispatcher = QueueDispatcher()
        val scheduler = UiScheduler(driver, {}, stateCapacity = 1, commandCapacity = 1, maxOperationsPerFrame = 4, maxFrameWorkNanos = Long.MAX_VALUE, nanoTime = { 0L }, dispatcher = dispatcher)
        val log = mutableListOf<String>()

        scheduler.submitState("s1") { log += "s1" }
        scheduler.submitCommand { log += "c1" }
        scheduler.submitStateAsync("s2") { log += "s2" }
        scheduler.submitCommandAsync { log += "c2" }
        dispatcher.drainAll()

        driver.tick()
        assertEquals(listOf("s1", "c1"), log)
        assertEquals(1, scheduler.pendingStateCount)
        assertEquals(1, scheduler.pendingCommandCount)
        assertEquals(1, driver.pendingCount)

        driver.tick()
        assertEquals(listOf("s1", "c1", "s2", "c2"), log)
        assertEquals(0, scheduler.pendingStateCount)
        assertEquals(0, scheduler.pendingCommandCount)
        assertEquals(0, driver.pendingCount)
        assertEquals(2L, scheduler.counters.requestedFrames)
        scheduler.close()
    }

    @Test
    fun dispatcherPostExceptionDoesNotDeadlockSubsequentAsyncSubmissions() {
        val driver = VirtualFrameDriver()
        val dispatcher = QueueDispatcher()
        val scheduler = UiScheduler(driver, {}, 16, 16, 16, Long.MAX_VALUE, { 0L }, dispatcher)
        val log = mutableListOf<String>()

        dispatcher.throwOnPost = IllegalStateException("post boom")
        assertThrows(IllegalStateException::class.java) {
            scheduler.submitStateAsync("a") { log += "rolled-back-state" }
        }
        assertThrows(IllegalStateException::class.java) {
            scheduler.submitCommandAsync { log += "rolled-back-cmd" }
        }

        dispatcher.throwOnPost = null
        assertEquals(SubmitResult.Accepted, scheduler.submitStateAsync("b") { log += "ok-state" })
        assertEquals(SubmitResult.Accepted, scheduler.submitCommandAsync { log += "ok-cmd" })
        assertEquals(1, dispatcher.posted.size)

        dispatcher.drainAll()
        driver.tick()
        assertEquals(listOf("ok-state", "ok-cmd"), log)
        scheduler.close()
    }

    @Test
    fun concurrentCoalesceDuringRefusedPostPreservesAccountingInvariants() {
        val driver = VirtualFrameDriver()
        val enteredPost = CountDownLatch(1)
        val releasePost = CountDownLatch(1)
        val posted = ArrayDeque<Runnable>()
        var firstPost = true
        val dispatcher = OwnerThreadDispatcher { callback ->
            if (firstPost) {
                firstPost = false
                enteredPost.countDown()
                assertTrue(releasePost.await(5, TimeUnit.SECONDS))
                false
            } else {
                posted.addLast(callback)
                true
            }
        }
        val scheduler = UiScheduler(driver, {}, 16, 16, 16, Long.MAX_VALUE, { 0L }, dispatcher)
        val log = java.util.Collections.synchronizedList(mutableListOf<String>())
        val firstResult = AtomicReference<SubmitResult>()

        val p1 = Thread { firstResult.set(scheduler.submitStateAsync("hot") { log += "v1" }) }
        p1.start()
        assertTrue(enteredPost.await(5, TimeUnit.SECONDS))
        assertEquals(SubmitResult.Coalesced, scheduler.submitStateAsync("hot") { log += "v2" })
        releasePost.countDown()
        p1.join(5_000)

        assertEquals(SubmitResult.Rejected(RejectionReason.CLOSED), firstResult.get())
        while (true) {
            val cb = posted.pollFirst() ?: break
            cb.run()
        }
        driver.tick()
        assertEquals(listOf("v2"), log)
        val c = scheduler.counters
        assertEquals(1L, c.acceptedSubmissions)
        assertEquals(0L, c.coalescedStates)
        assertEquals(1L, c.appliedOperations)
        assertEquals(1L, c.releasedOperations)
        assertEquals(1L, c.rejectedSubmissions)
        scheduler.close()
    }

    @Test
    fun dropHandoffDuringRefusedPostDoesNotDoubleCountOrStrandRejections() {
        val driver = VirtualFrameDriver()
        val enteredPost = CountDownLatch(1)
        val releasePost = CountDownLatch(1)
        val dispatcher = OwnerThreadDispatcher { _ ->
            enteredPost.countDown()
            assertTrue(releasePost.await(5, TimeUnit.SECONDS))
            false
        }
        val scheduler = UiScheduler(driver, {}, 16, 16, 16, Long.MAX_VALUE, { 0L }, dispatcher)
        val result = AtomicReference<SubmitResult>()
        val p1 = Thread { result.set(scheduler.submitStateAsync("x") {}) }
        p1.start()
        assertTrue(enteredPost.await(5, TimeUnit.SECONDS))
        scheduler.close()
        releasePost.countDown()
        p1.join(5_000)

        assertEquals(SubmitResult.Accepted, result.get())
        val c = scheduler.counters
        assertEquals(1L, c.acceptedSubmissions)
        assertEquals(1L, c.releasedOperations)
        assertEquals(0L, c.rejectedSubmissions)
    }

    @Test
    fun deadlineUnderflowDoesNotGrantFullFrameBudget() {
        val driver = VirtualFrameDriver()
        val now = 0L
        val scheduler = UiScheduler(driver, {}, 16, 16, 16, 2_000_000L, { now })
        val ran = mutableListOf<Int>()
        scheduler.submitCommand { ran += 1 }
        // remaining = (Long.MIN_VALUE + 500_000L) - 0L is negative; subtracting reservedTailNanos
        // (1_000_000L) directly would underflow to a large positive Long and grant full budget.
        driver.tick(FrameBudget(0, deadlineNanos = Long.MIN_VALUE + 500_000L, estimated = false))
        assertTrue("underflowed deadline must yield zero budget", ran.isEmpty())
        // Remaining <= 1ms reserved tail must also yield zero budget.
        driver.tick(FrameBudget(0, deadlineNanos = now + 1_000_000L, estimated = false))
        assertTrue("deadline within reserved tail must yield zero budget", ran.isEmpty())
        driver.tick(FrameBudget(0, deadlineNanos = now + 2_000_000L, estimated = false))
        assertEquals(listOf(1), ran)
        scheduler.close()
    }

    @Test
    fun cancelFailureDuringClosedFrameRequestDoesNotOverwriteFailure() {
        lateinit var scheduler: UiScheduler
        val driver = object : UiFrameDriver {
            override val owner = "test.close-in-request"
            override fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket {
                scheduler.close()
                return FrameTicket { throw IllegalStateException("cancel boom") }
            }
        }
        scheduler = UiScheduler(driver, {}, nanoTime = { 0L })
        scheduler.submitCommand {}
        assertEquals(SchedulerState.CLOSED, scheduler.state)
        assertNull("closed scheduler must not record a fault failure from ticket cancel", scheduler.failure)
        assertTrue(scheduler.cancellationFailure?.contains("cancel boom") == true)
    }

    @Test
    fun stateTableAndCommandQueueSurviveHeavyCollisionsRemovalsAndWrapAround() {
        class Colliding(val id: Int) {
            override fun hashCode() = 7
            override fun equals(other: Any?) = other is Colliding && id == other.id
        }
        val driver = VirtualFrameDriver()
        val scheduler = UiScheduler(driver, {}, stateCapacity = 128, commandCapacity = 128, maxOperationsPerFrame = 64, maxFrameWorkNanos = Long.MAX_VALUE, nanoTime = { 0L })
        val states = mutableListOf<Int>()
        val cmds = mutableListOf<Int>()
        var keepEven = true

        // Repeated rounds force ring-buffer wrap-around, backward-shift deletion and free-list reuse.
        repeat(6) { round ->
            keepEven = true
            repeat(64) { i ->
                val key = Colliding(i)
                scheduler.submitState(key, isValid = { keepEven || i % 2 == 1 }) { states += round * 100 + i }
                scheduler.submitCommand(isValid = { keepEven || i % 2 == 1 }) { cmds += round * 100 + i }
            }
            keepEven = false
            scheduler.discardInvalid()
            assertEquals(32, scheduler.pendingStateCount)
            assertEquals(32, scheduler.pendingCommandCount)
            driver.tick()
            assertEquals(0, scheduler.pendingStateCount)
            assertEquals(0, scheduler.pendingCommandCount)
        }
        assertEquals(6 * 32, states.size)
        assertEquals(6 * 32, cmds.size)
        scheduler.close()
    }

    @Test
    fun dualRefusedAsyncCoalesceLeavesNoStrayStateInEitherUnwindOrder() {
        // Deterministic dual-refused unwind test for BOTH T2-then-T1 and T1-then-T2 orders!
        for (t2First in listOf(true, false)) {
            val driver = VirtualFrameDriver()
            val refuseAll = OwnerThreadDispatcher { false }
            val scheduler = UiScheduler(driver, {}, 16, 16, 16, Long.MAX_VALUE, { 0L }, refuseAll)
            val log = mutableListOf<String>()

            // Stage A1 (rev=1) and A2 (rev=2) directly into handoffStates as if both passed
            // synchronized staging and both received post()==false before either unwound.
            val hsField = UiScheduler::class.java.getDeclaredField("handoffStates").apply { isAccessible = true }
            val stateTableClass = Class.forName("io.github.jichuo1.meguviz.ui.scheduler.UiScheduler\$StateTable")
            val staged = stateTableClass.getDeclaredConstructor(Int::class.javaPrimitiveType).apply { isAccessible = true }.newInstance(16)
            hsField.set(scheduler, staged)
            val a1: () -> Unit = { log += "A1" }
            val a2: () -> Unit = { log += "A2" }
            val valid: () -> Boolean = { true }
            val insertNew = stateTableClass.getDeclaredMethod(
                "insertNewWithHash", Any::class.java, Int::class.javaPrimitiveType,
                Function0::class.java, Function0::class.java, Any::class.java, Function1::class.java, Long::class.javaPrimitiveType
            ).apply { isAccessible = true }
            val updateExisting = stateTableClass.getDeclaredMethod(
                "updateExisting", Int::class.javaPrimitiveType, Function0::class.java, Function0::class.java
            ).apply { isAccessible = true }
            val hash = "hot".hashCode() xor ("hot".hashCode() ushr 16)
            val idx = insertNew.invoke(staged, "hot", hash, valid, a1, null, null, 0L) as Int
            val rev2 = updateExisting.invoke(staged, idx, valid, a2) as Long
            assertEquals(2L, rev2)

            UiScheduler::class.java.getDeclaredField("handoffAccepted").apply { isAccessible = true }.setLong(scheduler, 2L)
            UiScheduler::class.java.getDeclaredField("handoffCoalesced").apply { isAccessible = true }.setLong(scheduler, 1L)
            UiScheduler::class.java.getDeclaredField("handoffActive").apply { isAccessible = true }.setBoolean(scheduler, true)
            UiScheduler::class.java.getDeclaredField("handoffHasData").apply { isAccessible = true }.setBoolean(scheduler, true)

            val unwind = UiScheduler::class.java.getDeclaredMethod(
                "unwindRefusedState",
                Any::class.java, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
                Function0::class.java, Function0::class.java, Long::class.javaPrimitiveType, Long::class.javaPrimitiveType,
                OwnerThreadDispatcher::class.java, Long::class.javaPrimitiveType, SubmitResult::class.java, Boolean::class.javaPrimitiveType
            ).apply { isAccessible = true }

            if (t2First) {
                assertEquals(SubmitResult.Rejected(RejectionReason.CLOSED), unwind.invoke(scheduler, "hot", idx, true, valid, a1, 1L, 2L, refuseAll, 0L, SubmitResult.Coalesced, false))
                assertEquals(SubmitResult.Rejected(RejectionReason.CLOSED), unwind.invoke(scheduler, "hot", idx, false, null, null, 0L, 1L, refuseAll, 0L, SubmitResult.Accepted, false))
            } else {
                assertEquals(SubmitResult.Rejected(RejectionReason.CLOSED), unwind.invoke(scheduler, "hot", idx, false, null, null, 0L, 1L, refuseAll, 0L, SubmitResult.Accepted, false))
                assertEquals(SubmitResult.Rejected(RejectionReason.CLOSED), unwind.invoke(scheduler, "hot", idx, true, valid, a1, 1L, 2L, refuseAll, 0L, SubmitResult.Coalesced, false))
            }

            // Merge via close() to fold counters and verify ZERO stray states and exact accounting.
            scheduler.close()
            val sizeMethod = stateTableClass.getDeclaredMethod("getSize").apply { isAccessible = true }
            assertEquals("handoffStates must be empty after both unwinds (t2First=$t2First)", 0, sizeMethod.invoke(staged))
            assertTrue("rejected actions must never run", log.isEmpty())
            val c = scheduler.counters
            assertEquals("accepted (t2First=$t2First)", 0L, c.acceptedSubmissions)
            assertEquals("coalesced (t2First=$t2First)", 0L, c.coalescedStates)
            assertEquals("released (t2First=$t2First)", 0L, c.releasedOperations)
            assertEquals("rejected (t2First=$t2First)", 2L, c.rejectedSubmissions)
        }
    }

    @Test
    fun dropHandoffSynchronizesWithFirstAsyncSubmissionOnClose() {
        val driver = VirtualFrameDriver()
        val dispatcher = QueueDispatcher()
        val scheduler = UiScheduler(driver, {}, 16, 16, 16, Long.MAX_VALUE, { 0L }, dispatcher)
        val handoffLock = checkNotNull(UiScheduler::class.java.getDeclaredField("handoffLock").apply { isAccessible = true }.get(scheduler))
        val lockHeld = CountDownLatch(1)
        val closeWaiting = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)

        // Hold handoffLock while handoffActive is still false, mimicking a first-time producer
        // mid-staging; owner close() must block on handoffLock rather than skipping dropHandoff().
        val holder = Thread {
            synchronized(handoffLock) {
                lockHeld.countDown()
                assertTrue(closeWaiting.await(5, TimeUnit.SECONDS))
                assertTrue(releaseLock.await(5, TimeUnit.SECONDS))
            }
        }
        holder.start()
        assertTrue(lockHeld.await(5, TimeUnit.SECONDS))

        val closeFinished = CountDownLatch(1)
        val closer = Thread {
            closeWaiting.countDown()
            scheduler.close()
            closeFinished.countDown()
        }
        closer.start()
        assertTrue(closeWaiting.await(5, TimeUnit.SECONDS))
        // While handoffLock is still held, close() must NOT finish early by skipping dropHandoff().
        assertEquals(false, closeFinished.await(50, TimeUnit.MILLISECONDS))
        releaseLock.countDown()
        holder.join(5_000)
        closer.join(5_000)
        assertEquals(SchedulerState.CLOSED, scheduler.state)
    }

    @Test
    fun submitStateWithValuePhysicallyClearsPayloadOnDiscardPauseAndDrain() {
        val driver = VirtualFrameDriver()
        val scheduler = UiScheduler(driver, {}, 16, 16, 16, Long.MAX_VALUE, { 0L })
        val applied = mutableListOf<String>()
        var valid = true

        // 1. Discard clears payload physically
        assertEquals(
            SubmitResult.Accepted,
            scheduler.submitStateWithValue("slot", { valid }, "discarded-payload") { applied += it },
        )
        valid = false
        scheduler.discardInvalid()
        assertEquals(0, scheduler.pendingStateCount)
        val statesTable = UiScheduler::class.java.getDeclaredField("states").apply { isAccessible = true }.get(scheduler)
        val payloadsField = statesTable.javaClass.getDeclaredField("payloads").apply { isAccessible = true }
        assertTrue("discardInvalid must physically null payload", (payloadsField.get(statesTable) as Array<*>).all { it == null })

        // 2. Coalesce replaces payload in-place and drain delivers latest then nulls payload
        valid = true
        assertEquals(SubmitResult.Accepted, scheduler.submitStateWithValue("slot", { valid }, "v1") { applied += it })
        assertEquals(SubmitResult.Coalesced, scheduler.submitStateWithValue("slot", { valid }, "v2") { applied += it })
        driver.tick()
        assertEquals(listOf("v2"), applied)
        assertTrue("drain must physically null payload", (payloadsField.get(statesTable) as Array<*>).all { it == null })

        // 3. pause(clearPending = true) clears payload physically
        assertEquals(SubmitResult.Accepted, scheduler.submitStateWithValue("slot", { true }, "paused-payload") { applied += it })
        scheduler.pause(clearPending = true)
        assertTrue("pause(clearPending=true) must physically null payload", (payloadsField.get(statesTable) as Array<*>).all { it == null })

        // 4. close() during drain does not repopulate spareStates/spareIndex
        scheduler.resume()
        scheduler.submitStateWithValue("slot", { true }, "closing") { scheduler.close() }
        driver.tick()
        val spareStates = UiScheduler::class.java.getDeclaredField("spareStates").apply { isAccessible = true }.get(scheduler)
        val spareIndex = UiScheduler::class.java.getDeclaredField("spareIndex").apply { isAccessible = true }.get(scheduler)
        assertNull("close() during drain must not retain spareStates", spareStates)
        assertNull("close() during drain must not retain spareIndex", spareIndex)
    }

    @Test
    fun partialDrainDirtyTableCompactsCleanlyBeforeNewInsertsAndResetsMruIndex() {
        val driver = VirtualFrameDriver()
        val scheduler = UiScheduler(driver, {}, stateCapacity = 16, commandCapacity = 16, maxOperationsPerFrame = 2, maxFrameWorkNanos = Long.MAX_VALUE, nanoTime = { 0L })
        val applied = mutableListOf<String>()
        val s0 = StateSlot("g0", "p0")
        val s1 = StateSlot("g1", "p0")
        val s2 = StateSlot("g2", "p0")
        val s3 = StateSlot("g3", "p0")
        val s4 = StateSlot("g4", "p0")

        // Fill 4 slots; coalesce s3 via MRU hit before first partial drain.
        assertEquals(SubmitResult.Accepted, scheduler.submitState(s0) { applied += "s0" })
        assertEquals(SubmitResult.Accepted, scheduler.submitState(s1) { applied += "s1" })
        assertEquals(SubmitResult.Accepted, scheduler.submitState(s2) { applied += "s2" })
        assertEquals(SubmitResult.Accepted, scheduler.submitState(s3) { applied += "s3-old" })
        assertEquals(SubmitResult.Coalesced, scheduler.submitState(s3) { applied += "s3-new" })

        // Tick 1 drains s0, s1 leaving dirty table with s2, s3.
        driver.tick()
        assertEquals(listOf("s0", "s1"), applied)
        assertEquals(2, scheduler.pendingStateCount)

        // Coalesce remaining s2 and insert brand-new s4 into the dirty leftover table (triggers lazy compact).
        assertEquals(SubmitResult.Coalesced, scheduler.submitState(s2) { applied += "s2-updated" })
        assertEquals(SubmitResult.Accepted, scheduler.submitState(s4) { applied += "s4" })
        assertEquals(3, scheduler.pendingStateCount)

        // Drain remaining frames and verify exact rotated fairness order without duplicates.
        driver.tick()
        driver.tick()
        assertEquals(listOf("s0", "s1", "s2-updated", "s3-new", "s4"), applied)
        assertEquals(0, scheduler.pendingStateCount)
    }

    @Test
    fun commandOnlyFastLoopAndLazyBatchesPreserveStrictFifoAndDiscardSemantics() {
        val driver = VirtualFrameDriver()
        val scheduler = UiScheduler(driver, {}, stateCapacity = 16, commandCapacity = 16, maxOperationsPerFrame = 16, maxFrameWorkNanos = Long.MAX_VALUE, nanoTime = { 0L })
        val applied = mutableListOf<String>()

        // Pure single-command frame (batches == null fast path).
        scheduler.submitCommand { applied += "c1" }
        scheduler.submitCommand { applied += "c2" }
        driver.tick()
        assertEquals(listOf("c1", "c2"), applied)

        // Transition to mixed single commands + batch with invalidation sweep.
        var keepBatchFirst = false
        var keepSingle = false
        scheduler.submitCommand(isValid = { keepSingle }) { applied += "dropped-single" }
        scheduler.submitBatch(
            ScheduledOperation("b1", isValid = { keepBatchFirst }) { applied += "dropped-b1" },
            ScheduledOperation("b2") { applied += "b2" },
        )
        scheduler.submitCommand { applied += "c3" }
        scheduler.discardInvalid()
        assertEquals(2, scheduler.pendingCommandCount)
        driver.tick()
        assertEquals(listOf("c1", "c2", "b2", "c3"), applied)
        assertEquals(0, scheduler.pendingCommandCount)
    }
}
