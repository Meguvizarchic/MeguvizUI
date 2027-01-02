// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.recycler

import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater

private class ExecutionSlot {
    @JvmField @Volatile var flags: Int = 0
    @JvmField var input: Any? = null
    @JvmField var output: Any? = null
    @JvmField var failure: Throwable? = null
    lateinit var bgTask: Runnable
    lateinit var ownerTask: Runnable
}

private object SlotFlags {
    const val SUBMITTING = 1
    const val STARTED = 2
    const val DELIVERING = 4
    const val BG_DONE = 8
    const val COMPUTED = 16
    private val updater: AtomicIntegerFieldUpdater<ExecutionSlot> =
        AtomicIntegerFieldUpdater.newUpdater(ExecutionSlot::class.java, "flags")

    fun get(slot: ExecutionSlot): Int = updater.get(slot)
    fun set(slot: ExecutionSlot, value: Int) { updater.set(slot, value) }

    fun setFlag(slot: ExecutionSlot, bit: Int) {
        while (true) {
            val current = updater.get(slot)
            if ((current and bit) != 0 || updater.compareAndSet(slot, current, current or bit)) return
        }
    }

    fun clearFlag(slot: ExecutionSlot, bit: Int) {
        while (true) {
            val current = updater.get(slot)
            if ((current and bit) == 0 || updater.compareAndSet(slot, current, current and bit.inv())) return
        }
    }
}

/** Owner-thread admission. A running calculation is never interrupted; only the latest result commits. */
internal class LatestWork<I, O>(
    private val background: Executor,
    private val owner: Executor,
    private val compute: (I) -> O,
    private val apply: (I, O) -> Unit,
    private val failed: (Throwable) -> Unit,
) : AutoCloseable {
    private val ownerThread = Thread.currentThread()
    private var running: ExecutionSlot? = null
    private var hasPending = false
    private var pendingValue: Any? = null
    private var slotA: ExecutionSlot? = null
    private var slotB: ExecutionSlot? = null
    @Volatile private var closed = false
    private var dispatchFailure: Throwable? = null

    internal fun isIdleAndOpen(): Boolean = synchronized(this) {
        !closed && dispatchFailure == null && running == null && !hasPending
    }

    fun submit(value: I) {
        check(Thread.currentThread() === ownerThread) { "Owner thread required" }
        val start = synchronized(this) {
            dispatchFailure?.let { throw IllegalStateException("Owner dispatcher failed; controller is closed", it) }
            check(!closed) { "List controller closed" }
            if (running != null) {
                // Keep a single pending value in place: a superseded submission never runs and allocates nothing.
                pendingValue = value
                hasPending = true
                null
            } else {
                acquireSlot(value).also { running = it }
            }
        }
        if (start != null) launch(start)
    }

    private fun acquireSlot(value: I): ExecutionSlot {
        val a = slotA
        if (a == null) {
            return createSlot().also { slotA = it; prepareSlot(it, value) }
        }
        if (a !== running && (SlotFlags.get(a) and SlotFlags.BG_DONE) != 0) {
            prepareSlot(a, value)
            return a
        }
        val b = slotB
        if (b == null) {
            return createSlot().also { slotB = it; prepareSlot(it, value) }
        }
        if (b !== running && (SlotFlags.get(b) and SlotFlags.BG_DONE) != 0) {
            prepareSlot(b, value)
            return b
        }
        return createSlot().also { prepareSlot(it, value) }
    }

    private fun createSlot(): ExecutionSlot {
        val slot = ExecutionSlot()
        slot.bgTask = Runnable { runBackground(slot) }
        slot.ownerTask = Runnable { runOwner(slot) }
        return slot
    }

    private fun prepareSlot(slot: ExecutionSlot, value: I) {
        slot.input = value
        slot.output = null
        slot.failure = null
        SlotFlags.set(slot, SlotFlags.SUBMITTING)
    }

    private fun launch(slot: ExecutionSlot) {
        try {
            background.execute(slot.bgTask)
        } catch (failure: Throwable) {
            SlotFlags.clearFlag(slot, SlotFlags.SUBMITTING)
            if ((SlotFlags.get(slot) and SlotFlags.STARTED) != 0) throw failure
            val next: ExecutionSlot?
            synchronized(this) {
                slot.input = null
                SlotFlags.setFlag(slot, SlotFlags.BG_DONE)
                if (running === slot) {
                    running = null
                    if (hasPending) {
                        @Suppress("UNCHECKED_CAST")
                        val queued = pendingValue as I
                        hasPending = false
                        pendingValue = null
                        next = if (failure is Error) null else acquireSlot(queued)
                        if (next != null) running = next
                    } else {
                        next = null
                    }
                } else {
                    next = null
                }
            }
            if (failure is Error) throw failure
            if (next != null) launch(next) else failed(failure)
            return
        }
        SlotFlags.clearFlag(slot, SlotFlags.SUBMITTING)
    }

    private fun runBackground(slot: ExecutionSlot) {
        try {
            if (Thread.currentThread() === ownerThread) {
                val error = IllegalStateException("Background executor must run off the owner thread")
                if ((SlotFlags.get(slot) and SlotFlags.SUBMITTING) != 0) throw error
                failDispatch(error)
                return
            }
            SlotFlags.setFlag(slot, SlotFlags.STARTED)
            if (!closed) {
                @Suppress("UNCHECKED_CAST")
                val value = slot.input as I
                try {
                    slot.output = compute(value)
                    slot.failure = null
                } catch (failure: Throwable) {
                    if (failure is Error) {
                        failDispatch(failure)
                        throw failure
                    }
                    slot.output = null
                    slot.failure = failure
                }
            } else {
                slot.input = null
                slot.output = null
                slot.failure = null
            }
            // Volatile release barrier before handoff to owner.execute, pairing with
            // SlotFlags.setFlag(slot, DELIVERING) on the owner thread so custom non-locking
            // Executors still observe slot.output and slot.failure safely under the JMM.
            SlotFlags.setFlag(slot, SlotFlags.COMPUTED)
            try {
                owner.execute(slot.ownerTask)
            } catch (failure: Throwable) {
                if ((SlotFlags.get(slot) and SlotFlags.DELIVERING) != 0) throw failure
                failDispatch(failure)
                if (failure is Error) throw failure
            }
        } finally {
            SlotFlags.setFlag(slot, SlotFlags.BG_DONE)
        }
    }

    private fun runOwner(slot: ExecutionSlot) {
        SlotFlags.setFlag(slot, SlotFlags.DELIVERING)
        if (Thread.currentThread() !== ownerThread) {
            slot.input = null
            slot.output = null
            slot.failure = null
            failDispatch(IllegalStateException("Owner executor ran on the wrong thread"))
        } else {
            complete(slot)
        }
    }

    private fun complete(slot: ExecutionSlot) {
        val rawInput = slot.input
        val output = slot.output
        val failure = slot.failure
        slot.input = null
        slot.output = null
        slot.failure = null
        val next: ExecutionSlot?
        synchronized(this) {
            if (closed || running !== slot) return
            running = null
            if (hasPending) {
                @Suppress("UNCHECKED_CAST")
                val queued = pendingValue as I
                hasPending = false
                pendingValue = null
                next = acquireSlot(queued)
                running = next
            } else {
                next = null
            }
        }
        if (next != null) {
            launch(next)
        } else if (failure != null) {
            failed(failure)
        } else {
            @Suppress("UNCHECKED_CAST")
            apply(rawInput as I, output as O)
        }
    }

    @Synchronized private fun failDispatch(failure: Throwable) {
        if (closed) return
        dispatchFailure = failure
        closed = true
        running = null
        hasPending = false
        pendingValue = null
        slotA = null
        slotB = null
    }

    @Synchronized override fun close() {
        closed = true
        running = null
        hasPending = false
        pendingValue = null
        slotA = null
        slotB = null
    }
}
