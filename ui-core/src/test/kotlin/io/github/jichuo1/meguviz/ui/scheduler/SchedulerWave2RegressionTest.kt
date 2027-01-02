// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.scheduler

import android.os.Looper
import io.github.jichuo1.meguviz.ui.testkit.VirtualFrameDriver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Hardcore Wave 2 regression tests for UiScheduler concurrency/bounds/shrinking and MainVsyncHub. */
class SchedulerWave2RegressionTest {

    @Test
    fun piggybackedStateProducerStillGetsWakeupWhenFirstPostThrows() {
        val driver = VirtualFrameDriver()
        val enteredFirstPost = CountDownLatch(1)
        val releaseFirstPost = CountDownLatch(1)
        val posted = ArrayDeque<Runnable>()
        val postCalls = AtomicInteger(0)
        val dispatcher = OwnerThreadDispatcher { callback ->
            val call = postCalls.incrementAndGet()
            if (call == 1) {
                enteredFirstPost.countDown()
                assertTrue(releaseFirstPost.await(5, TimeUnit.SECONDS))
                throw IllegalStateException("first post boom")
            }
            synchronized(posted) { posted.addLast(callback) }
            true
        }
        val scheduler = UiScheduler(driver, {}, 16, 16, 16, Long.MAX_VALUE, { 0L }, dispatcher)
        val log = Collections.synchronizedList(mutableListOf<String>())
        val firstFailure = AtomicReference<Throwable>()

        val p1 = Thread {
            try {
                scheduler.submitStateAsync("s1") { log += "s1" }
            } catch (t: Throwable) {
                firstFailure.set(t)
            }
        }
        p1.start()
        assertTrue(enteredFirstPost.await(5, TimeUnit.SECONDS))

        // Producer 2 piggybacks while Producer 1 is inside dispatcher.post() (handoffDispatchPending == true).
        assertEquals(SubmitResult.Accepted, scheduler.submitStateAsync("s2") { log += "s2" })
        releaseFirstPost.countDown()
        p1.join(5_000)

        assertTrue("first producer must observe post() exception", firstFailure.get() is IllegalStateException)
        assertEquals("rollback must retry post() for piggybacked producer", 2, postCalls.get())
        while (true) {
            val next = synchronized(posted) { posted.pollFirst() } ?: break
            next.run()
        }
        driver.tick()
        assertEquals(listOf("s2"), log)
        scheduler.close()
    }

    @Test
    fun piggybackedCommandProducerStillGetsWakeupAndFatalRetryErrorIsPromoted() {
        // Case 1: piggybacked command survives first post() exception via protective retry.
        run {
            val driver = VirtualFrameDriver()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val posted = ArrayDeque<Runnable>()
            val calls = AtomicInteger(0)
            val dispatcher = OwnerThreadDispatcher { cb ->
                if (calls.incrementAndGet() == 1) {
                    entered.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                    throw IllegalStateException("cmd post boom")
                }
                synchronized(posted) { posted.addLast(cb) }
                true
            }
            val scheduler = UiScheduler(driver, {}, 16, 16, 16, Long.MAX_VALUE, { 0L }, dispatcher)
            val log = Collections.synchronizedList(mutableListOf<String>())
            val err = AtomicReference<Throwable>()
            val p1 = Thread {
                try { scheduler.submitCommandAsync { log += "c1" } } catch (t: Throwable) { err.set(t) }
            }
            p1.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(SubmitResult.Accepted, scheduler.submitCommandAsync { log += "c2" })
            release.countDown()
            p1.join(5_000)

            assertTrue(err.get() is IllegalStateException)
            assertEquals(2, calls.get())
            while (true) {
                val next = synchronized(posted) { posted.pollFirst() } ?: break
                next.run()
            }
            driver.tick()
            assertEquals(listOf("c2"), log)
            scheduler.close()
        }

        // Case 2: if protective retry post() throws a fatal Error, it is promoted with original suppressed.
        run {
            val driver = VirtualFrameDriver()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val calls = AtomicInteger(0)
            val dispatcher = OwnerThreadDispatcher {
                when (calls.incrementAndGet()) {
                    1 -> {
                        entered.countDown()
                        assertTrue(release.await(5, TimeUnit.SECONDS))
                        throw IllegalStateException("initial non-fatal")
                    }
                    else -> throw LinkageError("retry fatal")
                }
            }
            val scheduler = UiScheduler(driver, {}, 16, 16, 16, Long.MAX_VALUE, { 0L }, dispatcher)
            val err = AtomicReference<Throwable>()
            val p1 = Thread {
                try { scheduler.submitCommandAsync {} } catch (t: Throwable) { err.set(t) }
            }
            p1.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(SubmitResult.Accepted, scheduler.submitCommandAsync {})
            release.countDown()
            p1.join(5_000)

            assertTrue("fatal retry error must be promoted", err.get() is LinkageError)
            assertEquals(1, err.get()!!.suppressed.size)
            assertTrue(err.get()!!.suppressed[0] is IllegalStateException)
            scheduler.close()
        }
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun submitBatchWithJavaNullThrowsNpeWithoutCrashingFrameDrain() {
        val driver = VirtualFrameDriver()
        val scheduler = UiScheduler(driver, {}, 16, 16, 16, Long.MAX_VALUE, { 0L })
        val ran = mutableListOf<String>()

        val listWithNull = mutableListOf<ScheduledOperation?>(
            ScheduledOperation("ok") { ran += "never" },
            null,
        ) as List<ScheduledOperation>
        assertThrows(NullPointerException::class.java) { scheduler.submitBatch(listWithNull) }
        assertEquals(0, scheduler.pendingCommandCount)
        assertEquals(0, driver.pendingCount)

        val arrayWithNull = arrayOf<ScheduledOperation?>(
            ScheduledOperation("ok") { ran += "never" },
            null,
        ) as Array<ScheduledOperation>
        assertThrows(NullPointerException::class.java) { scheduler.submitBatch(*arrayWithNull) }
        assertEquals(0, scheduler.pendingCommandCount)
        assertEquals(0, driver.pendingCount)

        // Scheduler stays healthy and drains subsequent work cleanly.
        assertEquals(SubmitResult.Accepted, scheduler.submitCommand { ran += "healthy" })
        driver.tick()
        assertEquals(listOf("healthy"), ran)
        assertEquals(SchedulerState.ACTIVE, scheduler.state)
        scheduler.close()
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun submitStatesThrowingMidBatchStillRequestsFrameForEarlierEnqueuedEntries() {
        val driver = VirtualFrameDriver()
        val scheduler = UiScheduler(driver, {}, 16, 16, 16, Long.MAX_VALUE, { 0L })
        val ran = mutableListOf<String>()

        val listWithNull = mutableListOf<StateUpdate?>(
            StateUpdate("first") { ran += "first" },
            null,
        ) as List<StateUpdate>

        assertThrows(NullPointerException::class.java) { scheduler.submitStates(listWithNull) }
        assertEquals("first entry was enqueued before NPE", 1, scheduler.pendingStateCount)
        assertEquals("finally must still request a frame so queued state does not stall", 1, driver.pendingCount)

        driver.tick()
        assertEquals(listOf("first"), ran)
        assertEquals(0, scheduler.pendingStateCount)
        scheduler.close()
    }

    @Test
    fun sixtyFourBitClockSubtractionOverflowSaturatesSafely() {
        val driver = VirtualFrameDriver()
        var now = Long.MIN_VALUE + 1_000L
        val scheduler = UiScheduler(driver, {}, 16, 16, 16, 2_000_000L, { now })
        val ran = mutableListOf<Int>()
        scheduler.submitCommand { ran += 1 }
        scheduler.submitCommand { ran += 2 }

        // deadline - started overflows signed 64-bit Long to negative without saturation.
        // Saturation must clamp remaining to Long.MAX_VALUE and allow full maxFrameWorkNanos work.
        driver.tick(FrameBudget(0L, deadlineNanos = Long.MAX_VALUE - 1_000L, estimated = false))
        assertEquals(listOf(1, 2), ran)

        // Elapsed time overflow: started near Long.MIN_VALUE and now jumps to Long.MAX_VALUE.
        val ran2 = mutableListOf<Int>()
        now = Long.MIN_VALUE + 100L
        scheduler.submitCommand {
            ran2 += 10
            now = Long.MAX_VALUE - 100L
        }
        scheduler.submitCommand { ran2 += 20 }
        driver.tick(FrameBudget(0L, deadlineNanos = null, estimated = true))
        assertEquals("elapsed saturation must stop the frame instead of wrapping negative", listOf(10), ran2)
        driver.tick(FrameBudget(0L, deadlineNanos = null, estimated = true))
        assertEquals(listOf(10, 20), ran2)
        scheduler.close()
    }

    @Test
    fun stateTableHysteresisAndPauseShrinkRebuildNonNullPayloadsAndCloseShrinksHandoff() {
        val driver = VirtualFrameDriver()
        val posted = ArrayDeque<Runnable>()
        val dispatcher = OwnerThreadDispatcher { posted.addLast(it); true }
        val scheduler = UiScheduler(driver, {}, 256, 256, 256, Long.MAX_VALUE, { 0L }, dispatcher)
        val statesField = UiScheduler::class.java.getDeclaredField("states").apply { isAccessible = true }
        val spareStatesField = UiScheduler::class.java.getDeclaredField("spareStates").apply { isAccessible = true }
        val handoffStatesField = UiScheduler::class.java.getDeclaredField("handoffStates").apply { isAccessible = true }
        val spareHandoffStatesField = UiScheduler::class.java.getDeclaredField("spareHandoffStates").apply { isAccessible = true }
        val tableClass = Class.forName("io.github.jichuo1.meguviz.ui.scheduler.UiScheduler\$StateTable")
        val slotsField = tableClass.getDeclaredField("slots").apply { isAccessible = true }
        val payloadsField = tableClass.getDeclaredField("payloads").apply { isAccessible = true }

        val applied = mutableListOf<Int>()
        // Grow states table beyond SHRINK_TRIGGER_CAPACITY (64) using submitStateWithValue so payloads is allocated.
        for (i in 0 until 80) {
            assertEquals(
                SubmitResult.Accepted,
                scheduler.submitStateWithValue("slot-$i", { true }, i) { v -> applied += v },
            )
        }
        val grownSlots = slotsField.get(statesField.get(scheduler)) as Array<*>
        val grownPayloads = payloadsField.get(statesField.get(scheduler)) as Array<*>?
        assertTrue("expected grown capacity > 64, was ${grownSlots.size}", grownSlots.size > 64)
        assertNotNull("payloads must be allocated after submitStateWithValue", grownPayloads)
        driver.tick()
        assertEquals(80, applied.size)

        // Drive 64 low-load frames (1 command per frame, 0 states) to trigger deterministic hysteresis shrink.
        repeat(64) {
            scheduler.submitCommand {}
            driver.tick()
        }
        val shrunkStates = statesField.get(scheduler)
        val shrunkSpare = spareStatesField.get(scheduler)
        assertEquals(16, (slotsField.get(shrunkStates) as Array<*>).size)
        assertEquals(16, (slotsField.get(shrunkSpare) as Array<*>).size)
        // Whichever table had payloads allocated MUST keep payloads non-null at size 16!
        val sparePayloads = payloadsField.get(shrunkSpare) as Array<*>?
        val activePayloads = payloadsField.get(shrunkStates) as Array<*>?
        assertTrue(
            "allocated payloads must be rebuilt to length 16 and never nulled out",
            (sparePayloads != null && sparePayloads.size == 16) || (activePayloads != null && activePayloads.size == 16),
        )

        // Subsequent submitStateWithValue works cleanly after shrinking without NPE.
        applied.clear()
        assertEquals(SubmitResult.Accepted, scheduler.submitStateWithValue("after-shrink", { true }, 99) { applied += it })
        driver.tick()
        assertEquals(listOf(99), applied)

        // Grow again, pause() must immediately trim idle memory while preserving non-null payloads.
        for (i in 0 until 80) {
            scheduler.submitStateWithValue("pause-$i", { true }, i) {}
        }
        assertTrue((slotsField.get(statesField.get(scheduler)) as Array<*>).size > 64)
        scheduler.pause(clearPending = true)
        assertEquals(16, (slotsField.get(statesField.get(scheduler)) as Array<*>).size)
        val pausedPayloads = payloadsField.get(statesField.get(scheduler)) as Array<*>?
        assertNotNull("pause() trim must rebuild payloads non-null", pausedPayloads)
        assertEquals(16, pausedPayloads!!.size)
        scheduler.resume()

        // Grow async handoff table beyond 64, then close() must clear spareHandoff* and shrink handoff*.
        for (i in 0 until 80) {
            assertEquals(SubmitResult.Accepted, scheduler.submitStateAsync("async-$i") {})
        }
        assertTrue((slotsField.get(handoffStatesField.get(scheduler)) as Array<*>).size > 64)
        scheduler.close()
        assertNull("close() must release spareHandoffStates", spareHandoffStatesField.get(scheduler))
        assertEquals(16, (slotsField.get(handoffStatesField.get(scheduler)) as Array<*>).size)
    }

    @Test
    fun mainVsyncHubCoalescesClearsOnZeroAndIsolatesExceptionsWithFatalPromotion() {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
        val fakeLooper = allocate.invoke(unsafe, Looper::class.java) as Looper

        val hubClass = Class.forName("io.github.jichuo1.meguviz.ui.scheduler.MainVsyncHub")
        val hubInstance = hubClass.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
        val hubsField = hubClass.getDeclaredField("hubs").apply { isAccessible = true }
        val requestMethod = hubClass.getDeclaredMethod(
            "request",
            Looper::class.java,
            Thread::class.java,
            UiFrameDriver::class.java,
            Function1::class.java,
        ).apply { isAccessible = true }

        @Suppress("UNCHECKED_CAST")
        fun hubMap(): Map<*, *> = hubsField.get(hubInstance) as Map<*, *>

        var posterRequests = 0
        var posterCancels = 0
        var pendingPosterCb: ((FrameBudget) -> Unit)? = null
        var failPoster = false
        val poster = object : UiFrameDriver {
            override val owner = "test.poster"
            override fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket {
                if (failPoster) throw IllegalStateException("poster failed")
                posterRequests++
                pendingPosterCb = callback
                return FrameTicket {
                    posterCancels++
                    if (pendingPosterCb === callback) pendingPosterCb = null
                }
            }
        }

        fun request(cb: (FrameBudget) -> Unit): FrameTicket =
            requestMethod.invoke(hubInstance, fakeLooper, Thread.currentThread(), poster, cb) as FrameTicket

        // 1. Two clients coalesce into 1 poster request; cancelling both cancels poster and clears static hub map.
        val t1 = request { error("canceled") }
        val t2 = request { error("canceled") }
        assertEquals(1, posterRequests)
        assertEquals(1, hubMap().size)
        t1.cancel()
        assertEquals(0, posterCancels)
        assertEquals(1, hubMap().size)
        t2.cancel()
        assertEquals(1, posterCancels)
        assertTrue("hubs map must be empty when client count drops to zero", hubMap().isEmpty())

        // 2. Delivery removes hub BEFORE invoking callbacks and promotes fatal Error while still delivering all clients.
        val delivered = mutableListOf<String>()
        var reentrantTicket: FrameTicket? = null
        request {
            delivered += "c1"
            assertTrue("hubs must already be cleared before callback runs", hubMap().isEmpty())
            reentrantTicket = request { delivered += "next-frame" }
            throw IllegalStateException("client-1 non-fatal")
        }
        request {
            delivered += "c2"
            throw LinkageError("client-2 fatal")
        }
        request { delivered += "c3" }
        val fatal = assertThrows(LinkageError::class.java) {
            pendingPosterCb!!.invoke(FrameBudget(100L, source = "test"))
        }
        assertEquals(listOf("c1", "c2", "c3"), delivered)
        assertEquals(1, fatal.suppressed.size)
        assertTrue(fatal.suppressed[0] is IllegalStateException)
        assertEquals("reentrant request opened a fresh hub", 1, hubMap().size)
        reentrantTicket!!.cancel()
        assertTrue("cancelling reentrant request must empty hubs again", hubMap().isEmpty())

        // 3. Failed poster.requestFrame rolls back and leaves hubs empty.
        failPoster = true
        val ex = assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
            request {}
        }
        assertTrue(ex.cause is IllegalStateException)
        assertTrue("failed poster must not retain hub entry", hubMap().isEmpty())
    }
}
