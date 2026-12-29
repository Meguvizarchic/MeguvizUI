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

/**
 * Choreographer-backed [FrameSource]. One instance per owner thread; [SharedFrameDriver] keeps a
 * single platform callback alive for all of its clients.
 *
 * API 33+ copies the preferred timeline deadline (`estimated = false`); older releases report an
 * advisory budget (`deadlineNanos = null`, `estimated = true`).
 */
class ChoreographerFrameSource : FrameSource {
    private val ownerThread: Thread
    private val choreographer: Choreographer
    private val vsyncSource: FrameSource?
    private var legacyGeneration = 0L
    private var legacyCallback: ((FrameBudget) -> Unit)? = null
    private val legacyPlatformCallback = Choreographer.FrameCallback { time ->
        val consumer = legacyCallback
        legacyCallback = null
        consumer?.invoke(FrameBudget(time, source = SOURCE))
    }

    init {
        val mainLooper = Looper.getMainLooper()
        check(Looper.myLooper() === mainLooper) { "Frame source requires the main thread" }
        ownerThread = mainLooper.thread
        choreographer = Choreographer.getInstance()
        // API 33+ exposes the frame deadline through postVsyncCallback; older releases keep the
        // fixed work budget and an advisory budget. VsyncSource is a separate class so its
        // Choreographer.VsyncCallback reference is only resolved on API 33+; the same reference in
        // this class body would abort class verification on API 27-32 and block optimization.
        vsyncSource = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            VsyncSource(choreographer, ownerThread)
        } else null
    }

    override fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket {
        checkMainThread()
        val source = vsyncSource
        return if (source != null) source.requestFrame(callback) else legacyFrame(callback)
    }

    private fun legacyFrame(callback: (FrameBudget) -> Unit): FrameTicket {
        if (legacyCallback == null) {
            val generation = ++legacyGeneration
            legacyCallback = callback
            try {
                choreographer.postFrameCallback(legacyPlatformCallback)
            } catch (failure: Throwable) {
                if (legacyGeneration == generation) legacyCallback = null
                throw failure
            }
            return FrameTicket {
                checkMainThread()
                if (legacyGeneration == generation && legacyCallback != null) {
                    legacyCallback = null
                    choreographer.removeFrameCallback(legacyPlatformCallback)
                }
            }
        }
        var pending: ((FrameBudget) -> Unit)? = callback
        val platformCallback = Choreographer.FrameCallback { time ->
            val consumer = pending
            pending = null
            consumer?.invoke(FrameBudget(time, source = SOURCE))
        }
        choreographer.postFrameCallback(platformCallback)
        return FrameTicket {
            checkMainThread()
            pending = null
            choreographer.removeFrameCallback(platformCallback)
        }
    }

    private fun checkMainThread() {
        check(Thread.currentThread() === ownerThread) { "Frame source requires the main thread" }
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
    ) : FrameSource {
        private var generation = 0L
        private var activeCallback: ((FrameBudget) -> Unit)? = null
        private val platformCallback = Choreographer.VsyncCallback { data ->
            val consumer = activeCallback
            activeCallback = null
            if (consumer != null) deliverVsync(data, consumer)
        }

        override fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket {
            if (activeCallback == null) {
                val token = ++generation
                activeCallback = callback
                try {
                    choreographer.postVsyncCallback(platformCallback)
                } catch (failure: Throwable) {
                    if (generation == token) activeCallback = null
                    throw failure
                }
                return FrameTicket {
                    checkMainThread()
                    if (generation == token && activeCallback != null) {
                        activeCallback = null
                        choreographer.removeVsyncCallback(platformCallback)
                    }
                }
            }
            var pending: ((FrameBudget) -> Unit)? = callback
            val oneShot = Choreographer.VsyncCallback { data ->
                val consumer = pending
                pending = null
                if (consumer != null) deliverVsync(data, consumer)
            }
            choreographer.postVsyncCallback(oneShot)
            return FrameTicket {
                checkMainThread()
                pending = null
                choreographer.removeVsyncCallback(oneShot)
            }
        }

        private fun deliverVsync(data: Choreographer.FrameData, consumer: (FrameBudget) -> Unit) {
            var frameTime = 0L
            var deadline: Long? = null
            try {
                // Read frameTimeNanos inside the try block as well: a metadata failure must never
                // escape into Choreographer and leave SharedFrameDriver stalled.
                frameTime = data.frameTimeNanos
                deadline = data.preferredFrameTimeline.deadlineNanos.takeIf { it > 0 }
            } catch (_: Exception) {
                // Platform timeline unavailable: keep an advisory budget instead of stalling.
                if (frameTime <= 0L) frameTime = System.nanoTime()
                deadline = null
            }
            consumer(FrameBudget(frameTime, deadline, deadline == null, SOURCE))
        }

        private fun checkMainThread() {
            check(Thread.currentThread() === ownerThread) { "Frame source requires the main thread" }
        }
    }

    // Both modifiers are required: a bare `const val` in a private companion still compiles to a
    // public static field on the outer class, which would freeze it into the JVM API baseline.
    private companion object {
        private const val SOURCE = "meguviz.ui.shared-frame.choreographer"
    }
}
