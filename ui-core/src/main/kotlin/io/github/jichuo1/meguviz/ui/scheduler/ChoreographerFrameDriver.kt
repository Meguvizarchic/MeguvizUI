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

/** Default platform driver backed by a per-[Looper] reference-counted VSync hub. Android bridge sessions supply their own driver instead. */
class ChoreographerFrameDriver : UiFrameDriver {
    override val owner: String = "android.choreographer"
    private val mainLooper: Looper = Looper.getMainLooper()
    private val mainThread: Thread = mainLooper.thread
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
        val poster: UiFrameDriver = if (driver != null) {
            driver
        } else {
            checkNotNull(legacySlot) { "ChoreographerFrameDriver legacy slot is uninitialized" }
        }
        return MainVsyncHub.request(mainLooper, mainThread, poster, callback)
    }

    private fun checkMainThread() {
        check(Thread.currentThread() === mainThread) {
            "Frame driver requires the main thread (current=${Thread.currentThread().name}, main=${mainThread.name})"
        }
    }

    /**
     * Reusable single-outstanding-frame legacy slot (avoids allocating a new
     * [Choreographer.FrameCallback] and `Ref.ObjectRef` box every frame). Uses an explicit
     * [LegacyTicket] class instead of a lambda so R8 cannot merge it with API 33 callbacks.
     */
    private class LegacySlot(
        private val choreographer: Choreographer,
        private val mainThread: Thread,
        override val owner: String,
    ) : UiFrameDriver, Choreographer.FrameCallback {
        private var pending: ((FrameBudget) -> Unit)? = null
        private var generation: Long = 0L

        override fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket {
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
            return LegacyTicket(this, gen)
        }

        fun cancelGeneration(gen: Long) {
            check(Thread.currentThread() === mainThread) {
                "Frame driver requires the main thread (current=${Thread.currentThread().name}, main=${mainThread.name})"
            }
            if (generation == gen && pending != null) {
                pending = null
                choreographer.removeFrameCallback(this)
            }
        }

        override fun doFrame(frameTimeNanos: Long) {
            val consumer = pending
            pending = null
            consumer?.invoke(FrameBudget(frameTimeNanos, source = owner))
        }

        private class LegacyTicket(
            private val slot: LegacySlot,
            private val gen: Long,
        ) : FrameTicket {
            override fun cancel() {
                slot.cancelGeneration(gen)
            }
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
            check(Thread.currentThread() === mainThread) {
                "Frame driver requires the main thread (current=${Thread.currentThread().name}, main=${mainThread.name})"
            }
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
            return VsyncTicket(this, gen)
        }

        fun cancelGeneration(gen: Long) {
            check(Thread.currentThread() === mainThread) {
                "Frame driver requires the main thread (current=${Thread.currentThread().name}, main=${mainThread.name})"
            }
            if (generation == gen && pending != null) {
                pending = null
                choreographer.removeVsyncCallback(this)
            }
        }

        override fun onVsync(data: Choreographer.FrameData) {
            val consumer = pending
            pending = null
            if (consumer == null) return
            VsyncDelivery.deliver(data, owner, consumer)
        }

        private class VsyncTicket(
            private val driver: VsyncDriver,
            private val gen: Long,
        ) : FrameTicket {
            override fun cancel() {
                driver.cancelGeneration(gen)
            }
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
                check(Thread.currentThread() === mainThread) {
                    "Frame driver requires the main thread (current=${Thread.currentThread().name}, main=${mainThread.name})"
                }
                if (pending != null) {
                    pending = null
                    choreographer.removeVsyncCallback(this)
                }
            }
        }
    }
}

/**
 * Per-[Looper] reference-counted VSync fan-out hub shared across [ChoreographerFrameDriver]
 * instances on the same thread. Reuses a double-buffered pair of slots exclusively for
 * [Looper.getMainLooper] (clearing every subscriber reference on idle/cancel/delivery so zero
 * business objects linger), while non-main [Looper]s are removed from [hubs] whenever idle so
 * exited threads are never pinned by strong keys.
 */
private object MainVsyncHub {
    private const val MAX_RETAINED_EXTRAS = 16
    private const val MAX_SUPPRESSED = 8
    private val hubs = HashMap<Looper, LooperHub>()
    @Volatile
    private var mainLooperRef: Looper? = null
    private var activeMainHub: LooperHub? = null
    private var spareMainHub: LooperHub? = null

    private fun resolveMainLooper(): Looper? =
        mainLooperRef ?: try {
            Looper.getMainLooper()?.also { mainLooperRef = it }
        } catch (_: RuntimeException) {
            null
        }

    fun request(
        looper: Looper,
        mainThread: Thread,
        poster: UiFrameDriver,
        callback: (FrameBudget) -> Unit,
    ): FrameTicket {
        val mainLooper = resolveMainLooper()
        val isMain = mainLooper != null && looper === mainLooper
        val hub: LooperHub
        val needPost: Boolean
        synchronized(hubs) {
            if (isMain) {
                val existing = activeMainHub
                if (existing == null) {
                    val reused = spareMainHub?.also {
                        spareMainHub = null
                        it.resetForReuse()
                    } ?: LooperHub(looper, mainThread, isMainSlot = true)
                    hub = reused
                    activeMainHub = reused
                    needPost = true
                } else {
                    hub = existing
                    needPost = false
                }
            } else {
                val existing = hubs[looper]
                if (existing == null) {
                    hub = LooperHub(looper, mainThread, isMainSlot = false)
                    hubs[looper] = hub
                    needPost = true
                } else {
                    hub = existing
                    needPost = false
                }
            }
        }
        val ticket = hub.add(callback)
        if (needPost) {
            hub.posted = true
            val posterTicket = try {
                poster.requestFrame(hub)
            } catch (failure: Throwable) {
                hub.rollbackFailedPost(ticket)
                releaseHubIfSame(looper, hub, recycleMain = true)
                throw failure
            }
            if (hub.posted && !hub.dispatched) {
                hub.posterTicket = posterTicket
            }
        }
        return ticket
    }

    private fun releaseHubIfSame(looper: Looper, hub: LooperHub, recycleMain: Boolean) {
        synchronized(hubs) {
            if (hub.isMainSlot) {
                if (activeMainHub === hub) activeMainHub = null
                if (recycleMain && spareMainHub == null) {
                    hub.trimOversizedExtras()
                    spareMainHub = hub
                }
            } else if (hubs[looper] === hub) {
                hubs.remove(looper)
            }
        }
    }

    private fun recycleMainHub(hub: LooperHub) {
        if (!hub.isMainSlot) return
        hub.trimOversizedExtras()
        synchronized(hubs) {
            if (spareMainHub == null) spareMainHub = hub
        }
    }

    @Suppress("DEPRECATION")
    private fun isFatal(error: Throwable): Boolean =
        error is VirtualMachineError || error is ThreadDeath || error is LinkageError

    private fun combineFailure(current: Throwable?, next: Throwable): Throwable {
        if (current == null) return next
        if (current === next) return current
        val promote = (isFatal(next) && !isFatal(current)) || (next is Error && current !is Error)
        return if (promote) {
            if (next.suppressed.size < MAX_SUPPRESSED) next.addSuppressed(current)
            next
        } else {
            if (current.suppressed.size < MAX_SUPPRESSED) current.addSuppressed(next)
            current
        }
    }

    private class HubTicket(
        private val hub: LooperHub,
    ) : FrameTicket {
        var canceled: Boolean = false

        override fun cancel() {
            hub.cancel(this)
        }
    }

    private class LooperHub(
        private val looper: Looper,
        private val mainThread: Thread,
        val isMainSlot: Boolean,
    ) : (FrameBudget) -> Unit {
        var posted: Boolean = false
        var dispatched: Boolean = false
        var posterTicket: FrameTicket? = null
        private var singleCallback: ((FrameBudget) -> Unit)? = null
        private var singleTicket: HubTicket? = null
        private var extraCallbacks: Array<((FrameBudget) -> Unit)?>? = null
        private var extraTickets: Array<HubTicket?>? = null
        private var extraCount: Int = 0

        fun resetForReuse() {
            posted = false
            dispatched = false
            posterTicket = null
            singleCallback = null
            singleTicket = null
            extraCount = 0
        }

        fun trimOversizedExtras() {
            val cbs = extraCallbacks
            if (cbs != null && cbs.size > MAX_RETAINED_EXTRAS) {
                extraCallbacks = null
                extraTickets = null
            }
        }

        fun add(callback: (FrameBudget) -> Unit): HubTicket {
            val ticket = HubTicket(this)
            if (singleTicket == null) {
                singleCallback = callback
                singleTicket = ticket
                return ticket
            }
            var cbs = extraCallbacks
            var ts = extraTickets
            if (cbs == null || ts == null) {
                cbs = arrayOfNulls(4)
                ts = arrayOfNulls(4)
                extraCallbacks = cbs
                extraTickets = ts
            } else if (extraCount == cbs.size) {
                val newCap = cbs.size shl 1
                cbs = cbs.copyOf(newCap)
                ts = ts.copyOf(newCap)
                extraCallbacks = cbs
                extraTickets = ts
            }
            cbs[extraCount] = callback
            ts[extraCount] = ticket
            extraCount++
            return ticket
        }

        fun rollbackFailedPost(ticket: HubTicket) {
            ticket.canceled = true
            if (singleTicket === ticket) {
                singleTicket = null
                singleCallback = null
            } else {
                removeExtra(ticket)
            }
            posted = false
            posterTicket = null
        }

        fun cancel(ticket: HubTicket) {
            check(Thread.currentThread() === mainThread) {
                "Frame driver requires the main thread (current=${Thread.currentThread().name}, main=${mainThread.name})"
            }
            if (ticket.canceled) return
            ticket.canceled = true
            if (singleTicket === ticket) {
                singleTicket = null
                singleCallback = null
            } else {
                removeExtra(ticket)
            }
            if (singleTicket == null && extraCount == 0 && posted) {
                posted = false
                val pt = posterTicket
                posterTicket = null
                releaseHubIfSame(looper, this, recycleMain = true)
                pt?.cancel()
            }
        }

        private fun removeExtra(ticket: HubTicket) {
            val ts = extraTickets ?: return
            val cbs = extraCallbacks ?: return
            val count = extraCount
            for (i in 0 until count) {
                if (ts[i] === ticket) {
                    val last = count - 1
                    if (i < last) {
                        System.arraycopy(ts, i + 1, ts, i, last - i)
                        System.arraycopy(cbs, i + 1, cbs, i, last - i)
                    }
                    ts[last] = null
                    cbs[last] = null
                    extraCount = last
                    return
                }
            }
        }

        override fun invoke(budget: FrameBudget) {
            dispatched = true
            posted = false
            releaseHubIfSame(looper, this, recycleMain = false)
            posterTicket = null
            val firstCb = singleCallback
            val firstT = singleTicket
            val extras = extraCallbacks
            val extraTs = extraTickets
            val count = extraCount
            singleCallback = null
            singleTicket = null
            extraCount = 0
            if (!isMainSlot) {
                extraCallbacks = null
                extraTickets = null
            }

            try {
                // Single-client fast path: zero extra wrapping, zero loop, zero snapshot allocation.
                if (count == 0) {
                    if (firstCb != null && firstT != null && !firstT.canceled) {
                        firstT.canceled = true
                        firstCb(budget)
                    }
                    return
                }

                var failure: Throwable? = null
                var fatalAborted = false
                if (firstCb != null && firstT != null && !firstT.canceled) {
                    firstT.canceled = true
                    try {
                        firstCb(budget)
                    } catch (error: Throwable) {
                        failure = combineFailure(failure, error)
                        if (isFatal(error)) fatalAborted = true
                    }
                }
                if (!fatalAborted && extras != null && extraTs != null) {
                    for (i in 0 until count) {
                        val ticket = extraTs[i]
                        val cb = extras[i]
                        extraTs[i] = null
                        extras[i] = null
                        if (ticket != null && cb != null && !ticket.canceled) {
                            ticket.canceled = true
                            try {
                                cb(budget)
                            } catch (error: Throwable) {
                                failure = combineFailure(failure, error)
                                if (isFatal(error)) break
                            }
                        }
                    }
                }
                if (failure != null) throw failure
            } finally {
                if (isMainSlot) {
                    if (count > 0 && extras != null && extraTs != null) {
                        for (i in 0 until count) {
                            extraTs[i] = null
                            extras[i] = null
                        }
                    }
                    recycleMainHub(this)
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
