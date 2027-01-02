// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.frames

import android.os.Looper
import io.github.jichuo1.meguviz.ui.scheduler.FrameBudget
import io.github.jichuo1.meguviz.ui.scheduler.FrameTicket
import io.github.jichuo1.meguviz.ui.scheduler.FrameWorkReporter
import io.github.jichuo1.meguviz.ui.scheduler.UiFrameDriver

/**
 * One platform frame source shared by several [SharedFrameDriver] clients.
 *
 * The source delivers at most one callback per requested frame on the owner thread.
 * [SharedFrameDriver] never calls a client synchronously from [requestFrame]. A source that
 * violates either rule is rejected with an [IllegalStateException] instead of recursing or
 * corrupting the fan-out.
 */
interface FrameSource {
    /** Enqueues one frame opportunity; [callback] must not be invoked before this returns. */
    fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket
}

private val EMPTY_SHARED_IDS = LongArray(0)
private val EMPTY_SHARED_CALLBACKS = arrayOfNulls<((FrameBudget) -> Unit)?>(0)

private fun interface RequestCanceller {
    fun cancel(request: Long, hintIndex: Int)
}

private class RequestTicket(
    private val canceller: RequestCanceller,
    private val request: Long,
    private val hintIndex: Int,
) : FrameTicket {
    override fun cancel() {
        canceller.cancel(request, hintIndex)
    }
}

private object SharedDriverMainThread {
    @Volatile private var cachedLooper: Looper? = null
    @Volatile private var cachedThread: Thread? = null

    fun assertMainThread() {
        val thread = cachedThread
        if (thread != null && Thread.currentThread() === thread) return
        val main = Looper.getMainLooper()
        if (main != null) {
            val mainThread = main.thread
            if (cachedLooper !== main) {
                cachedLooper = main
                cachedThread = mainThread
            }
            check(Thread.currentThread() === mainThread) {
                "Shared frame driver requires the main thread"
            }
        } else {
            check(Looper.myLooper() === main) {
                "Shared frame driver requires the main thread"
            }
        }
    }
}

/**
 * Optional per-thread driver that multiplexes many [UiFrameDriver] clients onto one
 * [FrameSource] request per frame.
 *
 * This module is never required by the core: a session keeps its own driver unless the caller
 * explicitly constructs a shared one. Every method asserts the main thread, matching
 * [io.github.jichuo1.meguviz.ui.UiSession], which is main-thread-only.
 *
 * Semantics:
 * - Every [requestFrame] call is an independent one-shot request with its own ticket. There is no
 *   client identity, so two calls are two requests; use one request per client and keep its ticket.
 * - A ticket only cancels its own request; a stale ticket cannot cancel a later one.
 * - Fan-out uses a snapshot, so a client may request, cancel or close from inside a callback;
 *   such work is deferred to the next frame.
 * - Multi-client frames advance a rotating start cursor so tail sessions are not starved when a
 *   real platform deadline exhausts the frame budget mid-fan-out. At least one client runs per
 *   frame, and any remaining clients yielded by a real deadline stay queued for the next frame.
 * - A client throwing a non-`Error` does not stop the others. An `Error` is recorded, the other
 *   clients still run, and the highest-priority `Error` (promoting fatal JVM errors over non-fatal
 *   `Error`s) is rethrown after the fan-out and state recovery so the platform still sees it.
 * - A [requestFrame] that throws accepted nothing: its callback is never delivered and it holds
 *   no capacity, so a caller may retry without accumulating duplicates. Requests accepted
 *   earlier keep their tickets and stay pending.
 * - A source failure while re-arming after a fan-out is not thrown into the platform frame
 *   callback (a non-`Error` there would crash the owner thread). It is recorded in `lastFailure`,
 *   the requests stay pending, and the next [requestFrame] retries the source. A driver that is
 *   never asked again keeps those requests until [close], which is visible through [pendingCount].
 *   An `Error` from the source is still rethrown.
 * - Only text is retained for diagnostics; no Throwable or client reference is kept.
 */
class SharedFrameDriver private constructor(
    private val source: FrameSource,
    override val owner: String,
    private val ownerCheck: () -> Unit,
    private val nanoTime: () -> Long,
    @Suppress("UNUSED_PARAMETER") marker: Boolean,
) : UiFrameDriver, AutoCloseable {
    /** Three-argument constructor matching the original binary signature and `$default` bridge. */
    constructor(
        source: FrameSource,
        owner: String = "meguviz.ui.shared-frame",
        ownerCheck: () -> Unit = ::assertMainThread,
    ) : this(source, owner, ownerCheck, System::nanoTime, false)

    /**
     * Additive four-argument constructor accepting a custom monotonic clock while keeping the
     * 3-argument constructor and its `$default` synthetic ABI unchanged.
     */
    constructor(
        source: FrameSource,
        owner: String,
        ownerCheck: () -> Unit,
        nanoTime: () -> Long,
    ) : this(source, owner, ownerCheck, nanoTime, false)
    /** Next-frame requests in strictly ascending request-id order. Swapped with snapshot each frame. */
    private var activeIds = LongArray(INITIAL_CAPACITY)
    private var activeCallbacks = arrayOfNulls<((FrameBudget) -> Unit)?>(INITIAL_CAPACITY)
    private var activeSize = 0
    private var activeLive = 0

    /** Requests captured for the frame currently being delivered, also strictly ascending by id. */
    private var snapshotIds = LongArray(INITIAL_CAPACITY)
    private var snapshotCallbacks = arrayOfNulls<((FrameBudget) -> Unit)?>(INITIAL_CAPACITY)
    private var snapshotSize = 0

    private var nextRequest = 0L
    private var rotationCursor = 0
    private var lowWaterFrames = 0
    private var sourceTicket: FrameTicket? = null
    private var requested = false
    /** True while [FrameSource.requestFrame] runs; a synchronous callback is a contract violation. */
    private var requesting = false
    /** True between a successful source request and its delivery; a second delivery is a violation. */
    private var awaitingDelivery = false
    private var dispatching = false
    private var closed = false

    /** Last failure as text; never holds the Throwable or the client. */
    var lastFailure: String? = null
        private set

    /**
     * Requests waiting for the next frame. Requests already captured for the frame being delivered
     * are in flight and are not counted, so this reads 0 during a fan-out.
     */
    val pendingCount: Int
        get() {
            assertOwner()
            return activeLive
        }

    // Lambdas, not `::method`: a bound reference to a private function compiles to a synthetic
    // class that calls a public static `access$...`, which would leak into the JVM API baseline.
    private val onFrame: (FrameBudget) -> Unit = { budget -> deliver(budget) }
    private val canceller = RequestCanceller { request, hintIndex ->
        assertOwner()
        cancelRequest(request, hintIndex)
    }

    override fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket {
        assertOwner()
        check(!closed) { "Shared frame driver closed" }
        check(activeLive < MAX_CLIENTS) { "Shared frame driver client capacity exceeded" }
        check(nextRequest != Long.MAX_VALUE) { "Shared frame driver request identities exhausted" }
        val request = ++nextRequest
        if (activeSize == activeIds.size) {
            if (activeLive < activeSize) compactActive() else growActive(activeIds.size * 2)
        }
        val index = activeSize
        activeIds[index] = request
        activeCallbacks[index] = callback
        activeSize = index + 1
        activeLive++
        try {
            requestSourceIfNeeded()
        } catch (failure: Throwable) {
            // The caller gets an exception and no ticket, so it cannot cancel this request: keep it
            // and its callback would run later anyway, and every retry would add an uncancellable
            // duplicate. Roll back only this request; earlier ones still hold their tickets.
            removeActive(request, index)
            throw failure
        }
        return RequestTicket(canceller, request, index)
    }

    private fun cancelRequest(request: Long, hintIndex: Int) {
        if (removeActive(request, hintIndex)) {
            if (activeLive == 0) cancelSource()
            return
        }
        // The request may already have been captured for the frame being delivered; clear its
        // callback so the fan-out skips it without touching the next frame's arrays.
        val snapIdx = findIndex(snapshotIds, snapshotSize, request, hintIndex)
        if (snapIdx >= 0) {
            snapshotCallbacks[snapIdx] = null
        }
    }

    private fun removeActive(request: Long, hintIndex: Int): Boolean {
        val idx = findIndex(activeIds, activeSize, request, hintIndex)
        if (idx < 0 || activeCallbacks[idx] == null) return false
        activeCallbacks[idx] = null
        activeLive--
        if (idx == activeSize - 1) {
            while (activeSize > 0 && activeCallbacks[activeSize - 1] == null) activeSize--
        }
        return true
    }

    private fun findIndex(ids: LongArray, size: Int, target: Long, hintIndex: Int): Int {
        if (hintIndex in 0 until size && ids[hintIndex] == target) return hintIndex
        var low = 0
        var high = size - 1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val midVal = ids[mid]
            when {
                midVal < target -> low = mid + 1
                midVal > target -> high = mid - 1
                else -> return mid
            }
        }
        return -1
    }

    private fun compactActive() {
        var write = 0
        for (read in 0 until activeSize) {
            val cb = activeCallbacks[read] ?: continue
            if (write != read) {
                activeIds[write] = activeIds[read]
                activeCallbacks[write] = cb
                activeCallbacks[read] = null
            }
            write++
        }
        activeSize = write
    }

    private fun growActive(minCapacity: Int) {
        val target = maxOf(INITIAL_CAPACITY, minCapacity)
        var nextCapacity = maxOf(INITIAL_CAPACITY, activeIds.size)
        while (nextCapacity < target) {
            val doubled = nextCapacity shl 1
            nextCapacity = if (doubled > nextCapacity) doubled else target
        }
        activeIds = activeIds.copyOf(nextCapacity)
        activeCallbacks = activeCallbacks.copyOf(nextCapacity)
    }

    private fun requeueDeferred(
        batchIds: LongArray,
        batchCallbacks: Array<((FrameBudget) -> Unit)?>,
        count: Int,
    ) {
        var deferredCount = 0
        for (i in 0 until count) {
            if (batchCallbacks[i] != null) deferredCount++
        }
        if (deferredCount == 0) return
        if (activeLive < activeSize) compactActive()
        val existing = activeSize
        val needed = deferredCount + existing
        if (activeIds.size < needed) {
            growActive(needed)
        }
        // Deferred entries always have strictly smaller request IDs than any re-entrant requests
        // added during this frame, so placing them before existing active entries preserves
        // strictly ascending request-id order for binary search in cancelRequest.
        if (existing > 0) {
            System.arraycopy(activeIds, 0, activeIds, deferredCount, existing)
            System.arraycopy(activeCallbacks, 0, activeCallbacks, deferredCount, existing)
        }
        var write = 0
        for (i in 0 until count) {
            val cb = batchCallbacks[i] ?: continue
            activeIds[write] = batchIds[i]
            activeCallbacks[write] = cb
            write++
        }
        activeSize = needed
        activeLive = needed
    }

    private fun maybeShrinkIdleBuffers(dispatchedBatchCount: Int) {
        if (snapshotIds.size <= SHRINK_THRESHOLD && activeIds.size <= SHRINK_THRESHOLD) {
            lowWaterFrames = 0
            return
        }
        val lowSnapshot = dispatchedBatchCount <= (snapshotIds.size ushr 2)
        val lowActive = activeLive <= (activeIds.size ushr 2)
        if (lowSnapshot && lowActive) {
            if (++lowWaterFrames >= SHRINK_HYSTERESIS_FRAMES) {
                if (snapshotIds.size > SHRINK_THRESHOLD) {
                    snapshotIds = LongArray(INITIAL_CAPACITY)
                    snapshotCallbacks = arrayOfNulls(INITIAL_CAPACITY)
                }
                if (activeLive == 0 && activeIds.size > SHRINK_THRESHOLD) {
                    activeIds = LongArray(INITIAL_CAPACITY)
                    activeCallbacks = arrayOfNulls(INITIAL_CAPACITY)
                    activeSize = 0
                }
                lowWaterFrames = 0
            }
        } else {
            lowWaterFrames = 0
        }
    }

    private fun requestSourceIfNeeded() {
        if (requested || dispatching || activeLive == 0 || closed) return
        requested = true
        awaitingDelivery = true
        requesting = true
        try {
            sourceTicket = source.requestFrame(onFrame)
        } catch (failure: Throwable) {
            // Keep the accepted requests: the next requestFrame retries the source, and the other
            // clients' requests must not be dropped silently.
            requested = false
            awaitingDelivery = false
            sourceTicket = null
            lastFailure = "${failure.javaClass.name}: ${failure.message}"
            throw failure
        } finally {
            requesting = false
        }
    }

    private fun deliver(budget: FrameBudget) {
        assertOwner()
        // A synchronous callback would recurse through requestSourceIfNeeded; a second delivery for
        // one request would swap buffers that the outer fan-out is still iterating.
        check(awaitingDelivery && !requesting) {
            "FrameSource must deliver asynchronously and at most once per request"
        }
        awaitingDelivery = false
        requested = false
        sourceTicket = null
        if (closed) return
        dispatching = true
        var firstError: Error? = null
        var count = 0
        try {
            // Double-buffer swap: `snapshot*` becomes this frame's work and `active*` collects
            // requests made from inside the callbacks for the next frame.
            val batchIds = activeIds
            val batchCallbacks = activeCallbacks
            count = activeSize
            activeIds = snapshotIds
            activeCallbacks = snapshotCallbacks
            activeSize = 0
            activeLive = 0
            snapshotIds = batchIds
            snapshotCallbacks = batchCallbacks
            snapshotSize = count
            val deadline = if (budget.estimated) null else budget.deadlineNanos
            val start = if (count <= 1) 0 else rotationCursor % count
            var dispatched = 0
            var workedCount = 0
            var yielded = false
            var fatalAborted = false
            for (offset in 0 until count) {
                // A callback may close the driver; stop handing out frames and let finally clear.
                if (closed) break
                val idx = if (start + offset < count) start + offset else start + offset - count
                val callback = batchCallbacks[idx] ?: continue
                if (deadline != null && (workedCount > 0 || dispatched > 0)) {
                    val now = nanoTime()
                    if ((workedCount > 0 && isDeadlineExhausted(deadline, now)) || (dispatched > 0 && now >= deadline)) {
                        yielded = true
                        break
                    }
                }
                batchCallbacks[idx] = null
                dispatched++
                try {
                    callback(budget)
                    if (callback !is FrameWorkReporter || callback.lastFrameWorkCount() > 0) {
                        workedCount++
                    }
                } catch (failure: Throwable) {
                    lastFailure = "${failure.javaClass.name}: ${failure.message}"
                    if (failure is Error) {
                        firstError = combineError(firstError, failure)
                        if (isFatal(failure)) {
                            fatalAborted = true
                            break
                        }
                    }
                    workedCount++
                }
            }
            if (!fatalAborted && yielded && !closed) {
                requeueDeferred(batchIds, batchCallbacks, count)
            }
            if (yielded) {
                // requeueDeferred places deferred clients ahead of reentrant requests in ascending
                // request-id order; reset to 0 so the first deferred client runs next frame.
                rotationCursor = 0
            } else if (dispatched > 1) {
                rotationCursor = (start + 1) and Int.MAX_VALUE
            }
        } finally {
            // Clear on every path: a leftover entry here would be swapped back into `active` by the
            // next fan-out and delivered a second time.
            snapshotCallbacks.fill(null, 0, snapshotSize)
            snapshotSize = 0
            dispatching = false
            val fatal = firstError
            if (closed) {
                activeCallbacks.fill(null, 0, activeSize)
                activeSize = 0
                activeLive = 0
                activeIds = EMPTY_SHARED_IDS
                activeCallbacks = EMPTY_SHARED_CALLBACKS
                snapshotIds = EMPTY_SHARED_IDS
                snapshotCallbacks = EMPTY_SHARED_CALLBACKS
            } else if (fatal != null && isFatal(fatal)) {
                activeCallbacks.fill(null, 0, activeSize)
                activeSize = 0
                activeLive = 0
            } else {
                maybeShrinkIdleBuffers(count)
                try {
                    requestSourceIfNeeded()
                } catch (postFailure: Throwable) {
                    // This runs inside the platform frame callback, where a non-Error would crash
                    // the owner thread. requestSourceIfNeeded already recorded lastFailure and kept
                    // the requests pending; the next requestFrame retries the source.
                    if (postFailure is Error) {
                        firstError = combineError(firstError, postFailure)
                    }
                }
            }
            firstError?.let { throw it }
        }
    }

    /** Returns and clears the last recorded failure text. */
    fun takeFailure(): String? {
        assertOwner()
        val failure = lastFailure
        lastFailure = null
        return failure
    }

    private fun cancelSource() {
        requested = false
        awaitingDelivery = false
        val ticket = sourceTicket
        sourceTicket = null
        try {
            ticket?.cancel()
        } catch (failure: Exception) {
            // Never overwrite a client failure with a cancellation failure: the root cause matters.
            if (lastFailure == null) lastFailure = "${failure.javaClass.name}: ${failure.message}"
        }
    }

    override fun close() {
        assertOwner()
        if (closed) return
        closed = true
        // While a fan-out is in progress `snapshotCallbacks` is being walked; the fan-out stops at
        // the next entry because it checks `closed`, and both buffers are cleared in its finally.
        if (!dispatching) {
            activeCallbacks.fill(null, 0, activeSize)
            activeSize = 0
            activeLive = 0
            snapshotCallbacks.fill(null, 0, snapshotSize)
            snapshotSize = 0
            activeIds = EMPTY_SHARED_IDS
            activeCallbacks = EMPTY_SHARED_CALLBACKS
            snapshotIds = EMPTY_SHARED_IDS
            snapshotCallbacks = EMPTY_SHARED_CALLBACKS
        }
        cancelSource()
    }

    private fun assertOwner() {
        ownerCheck()
    }

    private fun isDeadlineExhausted(deadlineNanos: Long, nowNanos: Long): Boolean {
        if (deadlineNanos <= nowNanos) return true
        val remaining = deadlineNanos - nowNanos
        if (remaining < 0L) return false
        return remaining <= DEADLINE_RESERVE_NANOS
    }

    @Suppress("DEPRECATION")
    private fun isFatal(error: Throwable): Boolean =
        error is VirtualMachineError || error is ThreadDeath || error is LinkageError

    private fun combineError(current: Error?, next: Error): Error {
        if (current == null) return next
        if (current === next) return current
        if (isFatal(next) && !isFatal(current)) {
            if (next.suppressed.size < MAX_SUPPRESSED) next.addSuppressed(current)
            return next
        }
        if (current.suppressed.size < MAX_SUPPRESSED) current.addSuppressed(next)
        return current
    }

    // Both modifiers are required: a bare `const val` in a private companion still compiles to a
    // public static field on the outer class, which would freeze it into the JVM API baseline.
    private companion object {
        private const val INITIAL_CAPACITY = 8
        /** Bounded so a leaked client cannot grow the fan-out without limit. */
        private const val MAX_CLIENTS = 256
        /** Matches UiScheduler's fixed traversal/draw reserve tail on real platform deadlines. */
        private const val DEADLINE_RESERVE_NANOS = 1_000_000L
        private const val SHRINK_THRESHOLD = 32
        private const val SHRINK_HYSTERESIS_FRAMES = 8
        private const val MAX_SUPPRESSED = 8

        private fun assertMainThread() {
            SharedDriverMainThread.assertMainThread()
        }
    }
}
