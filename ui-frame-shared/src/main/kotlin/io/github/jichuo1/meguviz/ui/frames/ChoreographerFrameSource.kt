// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.frames

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.os.Build
import android.os.Looper
import android.view.Choreographer
import io.github.jichuo1.meguviz.ui.scheduler.FrameBudget
import io.github.jichuo1.meguviz.ui.scheduler.FrameTicket

private const val CHOREOGRAPHER_SOURCE = "meguviz.ui.shared-frame.choreographer"

/**
 * Choreographer-backed [FrameSource]. One instance per owner thread; [SharedFrameDriver] keeps a
 * single platform callback alive for all of its clients.
 *
 * API 33+ copies the preferred timeline deadline (`estimated = false`); older releases report an
 * advisory budget (`deadlineNanos = null`, `estimated = true`).
 */
class ChoreographerFrameSource : FrameSource {
    private val ownerThread: Thread
    private val delegate: FrameSource

    init {
        val mainLooper = Looper.getMainLooper()
        check(mainLooper != null && Looper.myLooper() === mainLooper) { "Frame source requires the main thread" }
        ownerThread = mainLooper.thread
        val choreographer = Choreographer.getInstance()
        // API 33+ exposes the frame deadline through postVsyncCallback; older releases keep the
        // fixed work budget and an advisory budget. Keeping both LegacySource and VsyncSource as
        // distinct FrameSource implementations behind `delegate` (paired with consumer-rules.pro)
        // prevents R8 from narrowing `delegate` to VsyncSource or merging API 27/33 callbacks.
        delegate = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            VsyncSource(choreographer, ownerThread)
        } else {
            LegacySource(choreographer, ownerThread)
        }
    }

    override fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket {
        check(Thread.currentThread() === ownerThread) { "Frame source requires the main thread" }
        return delegate.requestFrame(callback)
    }

    private class LegacySource(
        private val choreographer: Choreographer,
        private val ownerThread: Thread,
    ) : FrameSource, Choreographer.FrameCallback {
        private var generation = 0L
        private var activeCallback: ((FrameBudget) -> Unit)? = null

        override fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket {
            if (activeCallback == null) {
                var token = ++generation
                if (token == 0L) token = ++generation
                activeCallback = callback
                try {
                    choreographer.postFrameCallback(this)
                } catch (failure: Throwable) {
                    if (generation == token) activeCallback = null
                    throw failure
                }
                return LegacyTicket(this, token)
            }
            val oneShot = OneShotLegacy(choreographer, ownerThread, callback)
            choreographer.postFrameCallback(oneShot)
            return oneShot
        }

        override fun doFrame(frameTimeNanos: Long) {
            val consumer = activeCallback
            activeCallback = null
            consumer?.invoke(FrameBudget(frameTimeNanos, source = CHOREOGRAPHER_SOURCE))
        }

        fun cancelToken(token: Long) {
            check(Thread.currentThread() === ownerThread) { "Frame source requires the main thread" }
            if (generation == token && activeCallback != null) {
                activeCallback = null
                choreographer.removeFrameCallback(this)
            }
        }

        private class LegacyTicket(
            private val source: LegacySource,
            private val token: Long,
        ) : FrameTicket {
            override fun cancel() {
                source.cancelToken(token)
            }
        }

        private class OneShotLegacy(
            private val choreographer: Choreographer,
            private val ownerThread: Thread,
            private var pending: ((FrameBudget) -> Unit)?,
        ) : Choreographer.FrameCallback, FrameTicket {
            override fun doFrame(frameTimeNanos: Long) {
                val consumer = pending
                pending = null
                consumer?.invoke(FrameBudget(frameTimeNanos, source = CHOREOGRAPHER_SOURCE))
            }

            override fun cancel() {
                check(Thread.currentThread() === ownerThread) { "Frame source requires the main thread" }
                if (pending != null) {
                    pending = null
                    choreographer.removeFrameCallback(this)
                }
            }
        }
    }

    /**
     * API 33+ path: copies the preferred timeline's deadline so the scheduler can stop at the
     * real frame deadline instead of only its fixed work budget. The platform callback and the
     * timeline are only valid inside [onVsync], so the deadline is copied immediately.
     */
    // The SDK_INT guard lives in the caller, so the API requirement does not need to propagate
    // beyond this class; @RequiresApi would force every caller to restate it.
    @SuppressLint("UseRequiresApi")
    @TargetApi(Build.VERSION_CODES.TIRAMISU)
    private class VsyncSource(
        private val choreographer: Choreographer,
        private val ownerThread: Thread,
    ) : FrameSource, Choreographer.VsyncCallback {
        private var generation = 0L
        private var activeCallback: ((FrameBudget) -> Unit)? = null

        override fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket {
            if (activeCallback == null) {
                var token = ++generation
                if (token == 0L) token = ++generation
                activeCallback = callback
                try {
                    choreographer.postVsyncCallback(this)
                } catch (failure: Throwable) {
                    if (generation == token) activeCallback = null
                    throw failure
                }
                return VsyncTicket(this, token)
            }
            val oneShot = OneShotVsync(choreographer, ownerThread, callback)
            choreographer.postVsyncCallback(oneShot)
            return oneShot
        }

        override fun onVsync(data: Choreographer.FrameData) {
            val consumer = activeCallback
            activeCallback = null
            if (consumer != null) VsyncSourceDelivery.deliver(data, consumer)
        }

        fun cancelToken(token: Long) {
            check(Thread.currentThread() === ownerThread) { "Frame source requires the main thread" }
            if (generation == token && activeCallback != null) {
                activeCallback = null
                choreographer.removeVsyncCallback(this)
            }
        }

        private class VsyncTicket(
            private val source: VsyncSource,
            private val token: Long,
        ) : FrameTicket {
            override fun cancel() {
                source.cancelToken(token)
            }
        }

        private class OneShotVsync(
            private val choreographer: Choreographer,
            private val ownerThread: Thread,
            private var pending: ((FrameBudget) -> Unit)?,
        ) : Choreographer.VsyncCallback, FrameTicket {
            override fun onVsync(data: Choreographer.FrameData) {
                val consumer = pending
                pending = null
                if (consumer != null) VsyncSourceDelivery.deliver(data, consumer)
            }

            override fun cancel() {
                check(Thread.currentThread() === ownerThread) { "Frame source requires the main thread" }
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
private object VsyncSourceDelivery {
    fun deliver(data: Choreographer.FrameData, consumer: (FrameBudget) -> Unit) {
        var frameTime = 0L
        var deadline: Long? = null
        try {
            // Read frameTimeNanos inside the try block as well: a metadata failure must never
            // escape into Choreographer and leave SharedFrameDriver stalled.
            frameTime = data.frameTimeNanos
            deadline = data.preferredFrameTimeline.deadlineNanos.takeIf { it > 0L }
        } catch (_: Exception) {
            // Platform timeline unavailable: keep an advisory budget instead of stalling.
            if (frameTime <= 0L) frameTime = System.nanoTime()
            deadline = null
        }
        consumer(FrameBudget(frameTime, deadline, deadline == null, CHOREOGRAPHER_SOURCE))
    }
}
