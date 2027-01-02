// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.text

import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater

private class TextExecutionSlot {
    @JvmField @Volatile var flags: Int = 0
    @JvmField var input: Any? = null
    @JvmField var output: Any? = null
    @JvmField var failure: Throwable? = null
    lateinit var bgTask: Runnable
    lateinit var ownerTask: Runnable
}

private object TextSlotFlags {
    const val SUBMITTING = 1
    const val STARTED = 2
    const val DELIVERING = 4
    const val BG_DONE = 8
    const val COMPUTED = 16
    private val updater: AtomicIntegerFieldUpdater<TextExecutionSlot> =
        AtomicIntegerFieldUpdater.newUpdater(TextExecutionSlot::class.java, "flags")

    fun get(slot: TextExecutionSlot): Int = updater.get(slot)
    fun set(slot: TextExecutionSlot, value: Int) { updater.set(slot, value) }

    fun setFlag(slot: TextExecutionSlot, bit: Int) {
        while (true) {
            val current = updater.get(slot)
            if ((current and bit) != 0 || updater.compareAndSet(slot, current, current or bit)) return
        }
    }

    fun clearFlag(slot: TextExecutionSlot, bit: Int) {
        while (true) {
            val current = updater.get(slot)
            if ((current and bit) == 0 || updater.compareAndSet(slot, current, current and bit.inv())) return
        }
    }
}

/** Owner-thread admission. A running calculation is never interrupted; only the latest result commits. */
internal class LatestTextWork<I, O>(
    private val background: Executor,
    private val owner: Executor,
    private val calculate: (I) -> O,
    private val onComplete: (I, Result<O>) -> Unit,
) : AutoCloseable {
    private val ownerThread = Thread.currentThread()
    private var running: TextExecutionSlot? = null
    private var hasPending = false
    private var pendingValue: Any? = null
    private var slotA: TextExecutionSlot? = null
    private var slotB: TextExecutionSlot? = null
    @Volatile private var closed = false
    private var dispatchFailure: Throwable? = null

    fun submit(value: I) {
        check(Thread.currentThread() === ownerThread) { "Owner thread required" }
        val start = synchronized(this) {
            dispatchFailure?.let { throw IllegalStateException("Owner dispatcher failed; controller is closed", it) }
            check(!closed) { "Text controller closed" }
            if (running != null) {
                pendingValue = value
                hasPending = true
                null
            } else {
                acquireSlot(value).also { running = it }
            }
        }
        if (start != null) launch(start)
    }

    @Synchronized fun invalidate() {
        hasPending = false
        pendingValue = null
    }

    private fun acquireSlot(value: I): TextExecutionSlot {
        val a = slotA
        if (a == null) {
            return createSlot().also { slotA = it; prepareSlot(it, value) }
        }
        if (a !== running && (TextSlotFlags.get(a) and TextSlotFlags.BG_DONE) != 0) {
            prepareSlot(a, value)
            return a
        }
        val b = slotB
        if (b == null) {
            return createSlot().also { slotB = it; prepareSlot(it, value) }
        }
        if (b !== running && (TextSlotFlags.get(b) and TextSlotFlags.BG_DONE) != 0) {
            prepareSlot(b, value)
            return b
        }
        return createSlot().also { prepareSlot(it, value) }
    }

    private fun createSlot(): TextExecutionSlot {
        val slot = TextExecutionSlot()
        slot.bgTask = Runnable { runBackground(slot) }
        slot.ownerTask = Runnable { runOwner(slot) }
        return slot
    }

    private fun prepareSlot(slot: TextExecutionSlot, value: I) {
        slot.input = value
        slot.output = null
        slot.failure = null
        TextSlotFlags.set(slot, TextSlotFlags.SUBMITTING)
    }

    private fun launch(slot: TextExecutionSlot) {
        try {
            background.execute(slot.bgTask)
        } catch (failure: Throwable) {
            TextSlotFlags.clearFlag(slot, TextSlotFlags.SUBMITTING)
            if ((TextSlotFlags.get(slot) and TextSlotFlags.STARTED) != 0) throw failure
            @Suppress("UNCHECKED_CAST")
            val value = slot.input as I
            val next: TextExecutionSlot?
            synchronized(this) {
                slot.input = null
                TextSlotFlags.setFlag(slot, TextSlotFlags.BG_DONE)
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
            if (next != null) launch(next) else onComplete(value, Result.failure(failure))
            return
        }
        TextSlotFlags.clearFlag(slot, TextSlotFlags.SUBMITTING)
    }

    private fun runBackground(slot: TextExecutionSlot) {
        try {
            if (Thread.currentThread() === ownerThread) {
                val error = IllegalStateException("Background executor must run off the owner thread")
                if ((TextSlotFlags.get(slot) and TextSlotFlags.SUBMITTING) != 0) throw error
                failDispatch(error)
                return
            }
            TextSlotFlags.setFlag(slot, TextSlotFlags.STARTED)
            if (!closed) {
                @Suppress("UNCHECKED_CAST")
                val value = slot.input as I
                try {
                    slot.output = calculate(value)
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
            // TextSlotFlags.setFlag(slot, DELIVERING) on the owner thread so custom non-locking
            // Executors still observe slot.output and slot.failure safely under the JMM.
            TextSlotFlags.setFlag(slot, TextSlotFlags.COMPUTED)
            try {
                owner.execute(slot.ownerTask)
            } catch (failure: Throwable) {
                if ((TextSlotFlags.get(slot) and TextSlotFlags.DELIVERING) != 0) throw failure
                failDispatch(failure)
                if (failure is Error) throw failure
            }
        } finally {
            TextSlotFlags.setFlag(slot, TextSlotFlags.BG_DONE)
        }
    }

    private fun runOwner(slot: TextExecutionSlot) {
        TextSlotFlags.setFlag(slot, TextSlotFlags.DELIVERING)
        if (Thread.currentThread() !== ownerThread) {
            slot.input = null
            slot.output = null
            slot.failure = null
            failDispatch(IllegalStateException("Owner executor ran on the wrong thread"))
        } else {
            complete(slot)
        }
    }

    private fun complete(slot: TextExecutionSlot) {
        val rawInput = slot.input
        val output = slot.output
        val failure = slot.failure
        slot.input = null
        slot.output = null
        slot.failure = null
        val next: TextExecutionSlot?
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
        } else {
            @Suppress("UNCHECKED_CAST")
            val result = if (failure != null) Result.failure(failure) else Result.success(output as O)
            @Suppress("UNCHECKED_CAST")
            onComplete(rawInput as I, result)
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
