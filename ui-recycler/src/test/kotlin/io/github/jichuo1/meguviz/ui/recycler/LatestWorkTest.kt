// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.recycler

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

class LatestWorkTest {
    private class Queue : Executor {
        val tasks = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { tasks.add(command) }
        fun run() { tasks.removeFirst().run() }
        fun runBackground() {
            var failure: Throwable? = null
            val thread = Thread { try { run() } catch (error: Throwable) { failure = error } }
            thread.start(); thread.join(); failure?.let { throw it }
        }
    }

    @Test fun burstRunsAtMostOneAndKeepsOnlyLatest() {
        val background = Queue()
        val owner = Queue()
        val calculated = mutableListOf<Int>()
        val committed = mutableListOf<Int>()
        val work = LatestWork(background, owner, { n: Int -> calculated += n; n * 2 }, { _, n -> committed += n }, { throw it })
        repeat(1000) { work.submit(it) }
        assertEquals(1, background.tasks.size)
        background.runBackground(); owner.run()
        assertEquals(listOf(0), calculated)
        assertTrue(committed.isEmpty())
        assertEquals(1, background.tasks.size)
        background.runBackground(); owner.run()
        assertEquals(listOf(0, 999), calculated)
        assertEquals(listOf(1998), committed)
    }

    @Test fun closeDropsCompletionAndPendingBeforeOrAfterOwnerDelivery() {
        run {
            val background = Queue(); val owner = Queue(); val applied = mutableListOf<Int>()
            val work = LatestWork(background, owner, { n: Int -> n }, { _, n -> applied += n }, { throw it })
            work.submit(1); work.submit(2); work.close()
            background.runBackground(); owner.run()
            assertTrue(applied.isEmpty())
            assertTrue(background.tasks.isEmpty())
        }
        run {
            val background = Queue(); val owner = Queue(); val applied = mutableListOf<Int>()
            val work = LatestWork(background, owner, { n: Int -> n }, { _, n -> applied += n }, { throw it })
            work.submit(1); background.runBackground(); work.close(); owner.run()
            assertTrue(applied.isEmpty())
        }
    }

    @Test fun rejectedExecutorIsReported() {
        val failures = mutableListOf<Throwable>()
        val work = LatestWork<Int, Int>(Executor { throw RejectedExecutionException() }, Queue(), { it }, { _, _ -> }, { failures += it })
        work.submit(1)
        assertEquals(1, failures.size)
        assertTrue(failures.single() is RejectedExecutionException)
    }

    @Test fun ownerRejectionClearsWorkAndBlocksSubsequentSubmissions() {
        val background = Queue()
        val work = LatestWork<Int, Int>(background, Executor { throw RejectedExecutionException() }, { it }, { _, _ -> }, { throw it })
        work.submit(1); work.submit(2)
        background.runBackground()
        assertTrue(background.tasks.isEmpty())
        val error = assertThrows(IllegalStateException::class.java) { work.submit(3) }
        assertTrue(error.cause is RejectedExecutionException)
    }

    @Test fun synchronousOrDelayedBackgroundOnOwnerThreadIsRejected() {
        run {
            val failures = mutableListOf<Throwable>()
            val inline = LatestWork<Int, Int>(Executor { it.run() }, Queue(), { it }, { _, _ -> }, { failures += it })
            inline.submit(1)
            assertEquals(1, failures.size)
            val background = Queue()
            val wrongOwner = LatestWork<Int, Int>(background, Executor { it.run() }, { it }, { _, _ -> }, { throw it })
            wrongOwner.submit(1)
            background.runBackground()
            assertThrows(IllegalStateException::class.java) { wrongOwner.submit(2) }
        }
        run {
            val background = Queue()
            val work = LatestWork<Int, Int>(background, Queue(), { it }, { _, _ -> }, { throw it })
            work.submit(1)
            background.run()
            assertThrows(IllegalStateException::class.java) { work.submit(2) }
        }
    }

    @Test fun pendingSlotIsReusedAndOnlyLatestValueRuns() {
        val background = Queue()
        val owner = Queue()
        val calculated = mutableListOf<Int>()
        val committed = mutableListOf<Int>()
        val work = LatestWork(background, owner, { n: Int -> calculated += n; n * 2 }, { _, n -> committed += n }, { throw it })
        work.submit(1); work.submit(2); work.submit(3)
        assertEquals(1, background.tasks.size)
        background.runBackground(); owner.run()
        assertEquals(listOf(1), calculated)
        background.runBackground(); owner.run()
        assertEquals(listOf(1, 3), calculated)
        assertEquals(listOf(6), committed)
    }

    @Test fun failedComputeDoesNotBreakPending() {
        val background = Queue()
        val owner = Queue()
        val applied = mutableListOf<Int>()
        val work = LatestWork<Int, Int>(background, owner, { n: Int ->
            if (n == 1) throw IllegalStateException("boom") else n
        }, { _, n -> applied += n }, { throw it })
        work.submit(1); work.submit(2)
        background.runBackground(); owner.run()
        background.runBackground(); owner.run()
        assertEquals(listOf(2), applied)
    }

    @Test fun repeatedStormsStayBoundedAndConverge() {
        val background = Queue()
        val owner = Queue()
        val applied = mutableListOf<Int>()
        val work = LatestWork<Int, Int>(background, owner, { it }, { _, n -> applied += n }, { throw it })
        repeat(5) { storm ->
            val base = storm * 1000
            repeat(200) { work.submit(base + it) }
            assertEquals(1, background.tasks.size)
            background.runBackground(); owner.run()
            background.runBackground(); owner.run()
            assertEquals(base + 199, applied.last())
        }
    }

    @Test fun closeAfterRepeatedStormsDropsEverything() {
        val background = Queue()
        val owner = Queue()
        val applied = mutableListOf<Int>()
        val work = LatestWork<Int, Int>(background, owner, { it }, { _, n -> applied += n }, { throw it })
        repeat(3) { storm ->
            repeat(100) { work.submit(storm * 100 + it) }
            background.runBackground(); owner.run()
            background.runBackground(); owner.run()
        }
        work.submit(1); work.submit(2); work.close()
        background.runBackground(); owner.run()
        assertEquals(3, applied.size)
        assertThrows(IllegalStateException::class.java) { work.submit(3) }
    }

    @Test fun submitRequiresOwnerThread() {
        val background = Queue()
        val owner = Queue()
        val work = LatestWork<Int, Int>(background, owner, { it }, { _, _ -> }, { throw it })
        val failures = mutableListOf<Throwable>()
        val thread = Thread { try { work.submit(1) } catch (error: Throwable) { failures += error } }
        thread.start(); thread.join()
        assertTrue(failures.single() is IllegalStateException)
    }

    @Test fun snapshotInputStaysBoundedAndFailureDoesNotDisturbPending() {
        val background = Queue()
        val owner = Queue()
        val applied = mutableListOf<List<Int>>()
        val work = LatestWork<List<Int>, List<Int>>(background, owner, { it }, { _, n -> applied += n }, { throw it })
        val input = mutableListOf(1, 2, 3)
        // Test-side simulation of the adapter's snapshot: copy first, then submit. A throwing
        // snapshot never reaches submit, so the pending slot is left untouched.
        fun submitSnapshot(source: List<Int>, fail: Boolean = false) {
            if (fail) throw IllegalStateException("snapshot boom")
            work.submit(ArrayList(source))
        }
        submitSnapshot(input)
        submitSnapshot(input)
        input.clear(); input.add(9)
        assertThrows(IllegalStateException::class.java) { submitSnapshot(input, fail = true) }
        background.runBackground(); owner.run()
        background.runBackground(); owner.run()
        assertEquals(listOf(listOf(1, 2, 3)), applied)
    }

    @Test fun closeBeforeBackgroundSkipsComputeAndStaysSafe() {
        val background = Queue()
        val owner = Queue()
        var computeCalls = 0
        val applied = mutableListOf<Int>()
        val work = LatestWork<Int, Int>(background, owner, { n -> computeCalls++; n }, { _, n -> applied += n }, { throw it })
        work.submit(1); work.submit(2); work.close()
        background.runBackground(); owner.run()
        assertEquals(0, computeCalls)
        assertTrue(applied.isEmpty())
        assertTrue(background.tasks.isEmpty())
    }

    @Test fun reentrantSubmitInsideFailureCallbackStillDetectsInlineBackground() {
        val failures = mutableListOf<Throwable>()
        var retries = 0
        lateinit var work: LatestWork<Int, Int>
        work = LatestWork(Executor { it.run() }, Queue(), { it }, { _, _ -> }, { error ->
            failures += error
            if (retries++ == 0) work.submit(2)
        })
        work.submit(1)
        assertEquals(2, failures.size)
        assertTrue(failures.all { it is IllegalStateException })
    }

    @Test fun consecutiveExecutorRejectionsStillReuseSlotWithoutDegradation() {
        val background = Queue()
        val owner = Queue()
        val seenTasks = mutableListOf<Runnable>()
        val failures = mutableListOf<Throwable>()
        val applied = mutableListOf<Int>()
        var rejectionsRemaining = 5
        val work = LatestWork<Int, Int>(
            Executor { task ->
                seenTasks += task
                if (rejectionsRemaining > 0) {
                    rejectionsRemaining--
                    throw RejectedExecutionException("busy")
                }
                background.execute(task)
            },
            owner,
            { it * 10 },
            { _, value -> applied += value },
            { failures += it },
        )
        repeat(5) { work.submit(it) }
        assertEquals(5, failures.size)
        work.submit(7)
        background.runBackground(); owner.run()
        assertEquals(listOf(70), applied)
        assertEquals(6, seenTasks.size)
        assertTrue(seenTasks.all { it === seenTasks.first() })
    }

    @Test fun synchronousReentrantSubmitDuringRejectingExecuteRunsPending() {
        val background = Queue()
        val owner = Queue()
        val applied = mutableListOf<Int>()
        var rejectFirst = true
        lateinit var work: LatestWork<Int, Int>
        work = LatestWork(
            Executor { task ->
                if (rejectFirst) {
                    rejectFirst = false
                    work.submit(42)
                    throw RejectedExecutionException("first rejected")
                }
                background.execute(task)
            },
            owner,
            { it },
            { _, value -> applied += value },
            { throw it },
        )
        work.submit(1)
        background.runBackground(); owner.run()
        assertEquals(listOf(42), applied)
    }
}
