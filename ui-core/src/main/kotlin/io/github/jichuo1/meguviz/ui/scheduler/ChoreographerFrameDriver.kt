// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.scheduler

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.os.Build
import android.os.Looper
import android.view.Choreographer

/** Default platform driver. Android bridge sessions supply their own driver instead. */
class ChoreographerFrameDriver : UiFrameDriver {
    override val owner: String = "android.choreographer"
    private val mainThread: Thread = Looper.getMainLooper().thread
    private val choreographer: Choreographer
    private val legacySlot: LegacySlot?
    private val vsyncDriver: UiFrameDriver?

    init {
        checkMainThread()
        choreographer = Choreographer.getInstance()
        // API 33+ exposes the frame deadline through postVsyncCallback; older releases keep the
        // fixed work budget and an estimated (advisory) budget. VsyncDriver is a separate class so
        // its Choreographer.VsyncCallback reference is only resolved on API 33+.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            vsyncDriver = VsyncDriver(choreographer, mainThread, owner)
            legacySlot = null
        } else {
            vsyncDriver = null
            legacySlot = LegacySlot(choreographer, mainThread, owner)
        }
    }

    override fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket {
        checkMainThread()
        val driver = vsyncDriver
        if (driver != null) return driver.requestFrame(callback)
        return checkNotNull(legacySlot).request(callback)
    }

    private fun checkMainThread() {
        check(Thread.currentThread() === mainThread) { "Frame driver requires the main thread" }
    }

    /**
     * Reusable single-outstanding-frame legacy slot (avoids allocating a new
     * [Choreographer.FrameCallback] and `Ref.ObjectRef` box every frame). If a caller ever stacks a
     * second concurrent request on the same driver, falls back to an isolated one-shot slot.
     */
    private class LegacySlot(
        private val choreographer: Choreographer,
        private val mainThread: Thread,
        private val owner: String,
    ) : Choreographer.FrameCallback {
        private var pending: ((FrameBudget) -> Unit)? = null
        private var generation: Long = 0L

        fun request(callback: (FrameBudget) -> Unit): FrameTicket {
            if (pending != null) {
                val oneShot = OneShotLegacy(choreographer, mainThread, owner, callback)
                choreographer.postFrameCallback(oneShot)
                return oneShot
            }
            val gen = ++generation
            pending = callback
            try {
                choreographer.postFrameCallback(this)
            } catch (failure: Throwable) {
                if (generation == gen) pending = null
                throw failure
            }
            return FrameTicket {
                check(Thread.currentThread() === mainThread) { "Frame driver requires the main thread" }
                if (generation == gen && pending != null) {
                    pending = null
                    choreographer.removeFrameCallback(this)
                }
            }
        }

        override fun doFrame(frameTimeNanos: Long) {
            val consumer = pending
            pending = null
            consumer?.invoke(FrameBudget(frameTimeNanos, source = owner))
        }
    }

    private class OneShotLegacy(
        private val choreographer: Choreographer,
        private val mainThread: Thread,
        private val owner: String,
        private var pending: ((FrameBudget) -> Unit)?,
    ) : Choreographer.FrameCallback, FrameTicket {
        override fun doFrame(frameTimeNanos: Long) {
            val consumer = pending
            pending = null
            consumer?.invoke(FrameBudget(frameTimeNanos, source = owner))
        }

        override fun cancel() {
            check(Thread.currentThread() === mainThread) { "Frame driver requires the main thread" }
            if (pending != null) {
                pending = null
                choreographer.removeFrameCallback(this)
            }
        }
    }

    /**
     * API 33+ path: copies the preferred timeline's deadline so the scheduler can stop at the
     * real frame deadline instead of only its fixed work budget. The platform callback and the
     * timeline are only valid inside [onVsync], so both `frameTimeNanos` and `deadlineNanos` are
     * read inside the exception guard to prevent an invalidated `FrameData` from stalling delivery.
     */
    @SuppressLint("UseRequiresApi")
    @TargetApi(Build.VERSION_CODES.TIRAMISU)
    private class VsyncDriver(
        private val choreographer: Choreographer,
        private val mainThread: Thread,
        override val owner: String,
    ) : UiFrameDriver, Choreographer.VsyncCallback {
        private var pending: ((FrameBudget) -> Unit)? = null
        private var generation: Long = 0L

        override fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket {
            if (pending != null) {
                val oneShot = OneShotVsync(choreographer, mainThread, owner, callback)
                choreographer.postVsyncCallback(oneShot)
                return oneShot
            }
            val gen = ++generation
            pending = callback
            try {
                choreographer.postVsyncCallback(this)
            } catch (failure: Throwable) {
                if (generation == gen) pending = null
                throw failure
            }
            return FrameTicket {
                check(Thread.currentThread() === mainThread) { "Frame driver requires the main thread" }
                if (generation == gen && pending != null) {
                    pending = null
                    choreographer.removeVsyncCallback(this)
                }
            }
        }

        override fun onVsync(data: Choreographer.FrameData) {
            val consumer = pending
            pending = null
            if (consumer == null) return
            VsyncDelivery.deliver(data, owner, consumer)
        }

        private class OneShotVsync(
            private val choreographer: Choreographer,
            private val mainThread: Thread,
            private val owner: String,
            private var pending: ((FrameBudget) -> Unit)?,
        ) : Choreographer.VsyncCallback, FrameTicket {
            override fun onVsync(data: Choreographer.FrameData) {
                val consumer = pending
                pending = null
                if (consumer == null) return
                VsyncDelivery.deliver(data, owner, consumer)
            }

            override fun cancel() {
                check(Thread.currentThread() === mainThread) { "Frame driver requires the main thread" }
                if (pending != null) {
                    pending = null
                    choreographer.removeVsyncCallback(this)
                }
            }
        }
    }
}

@SuppressLint("UseRequiresApi")
@TargetApi(Build.VERSION_CODES.TIRAMISU)
private object VsyncDelivery {
    fun deliver(data: Choreographer.FrameData, owner: String, consumer: (FrameBudget) -> Unit) {
        var frameTimeNanos = 0L
        var deadline: Long? = null
        try {
            frameTimeNanos = data.frameTimeNanos
            deadline = data.preferredFrameTimeline.deadlineNanos.takeIf { it > 0 }
        } catch (_: Exception) {
            // Platform timeline unavailable (e.g. SurfaceFlinger restart or invalidated
            // FrameData): stay alive with an advisory budget instead of stalling delivery.
            if (frameTimeNanos <= 0L) frameTimeNanos = System.nanoTime()
            deadline = null
        }
        consumer(FrameBudget(frameTimeNanos, deadline, deadline == null, owner))
    }
}
