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
 *   real platform deadline exhausts the frame budget mid-fan-out.
 * - A client throwing a non-`Error` does not stop the others. An `Error` is recorded, the other
 *   clients still run, and the first `Error` is rethrown after the fan-out and state recovery so
 *   the platform still sees it (matching the single-driver contract).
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
class SharedFrameDriver(
    private val source: FrameSource,
    override val owner: String = "meguviz.ui.shared-frame",
    private val ownerCheck: () -> Unit = ::assertMainThread,
) : UiFrameDriver, AutoCloseable {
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

    // A lambda, not `::deliver`: a bound reference to a private function compiles to a synthetic
    // class that calls a public static `access$deliver`, which would leak into the JVM API baseline.
    private val onFrame: (FrameBudget) -> Unit = { budget -> deliver(budget) }

    override fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket {
        assertOwner()
        check(!closed) { "Shared frame driver closed" }
        check(activeLive < MAX_CLIENTS) { "Shared frame driver client capacity exceeded" }
        check(nextRequest != Long.MAX_VALUE) { "Shared frame driver request identities exhausted" }
        val request = ++nextRequest
        if (activeSize == activeIds.size) {
            if (activeLive < activeSize) compactActive() else growActive()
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
        return FrameTicket {
            assertOwner()
            cancelRequest(request, index)
        }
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

    private fun growActive() {
        val nextCapacity = minOf(activeIds.size * 2, MAX_CLIENTS)
        activeIds = activeIds.copyOf(nextCapacity)
        activeCallbacks = activeCallbacks.copyOf(nextCapacity)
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
        try {
            // Double-buffer swap: `snapshot*` becomes this frame's work and `active*` collects
            // requests made from inside the callbacks for the next frame.
            val batchIds = activeIds
            val batchCallbacks = activeCallbacks
            val count = activeSize
            activeIds = snapshotIds
            activeCallbacks = snapshotCallbacks
            activeSize = 0
            activeLive = 0
            snapshotIds = batchIds
            snapshotCallbacks = batchCallbacks
            snapshotSize = count
            val start = if (count <= 1) 0 else rotationCursor % count
            var dispatched = 0
            for (offset in 0 until count) {
                // A callback may close the driver; stop handing out frames and let finally clear.
                if (closed) break
                val idx = if (start + offset < count) start + offset else start + offset - count
                val callback = batchCallbacks[idx] ?: continue
                dispatched++
                try {
                    callback(budget)
                } catch (failure: Throwable) {
                    lastFailure = "${failure.javaClass.name}: ${failure.message}"
                    if (failure is Error && firstError == null) firstError = failure
                }
            }
            if (dispatched > 1) {
                rotationCursor = (start + 1) and Int.MAX_VALUE
            }
        } finally {
            // Clear on every path: a leftover entry here would be swapped back into `active` by the
            // next fan-out and delivered a second time.
            snapshotCallbacks.fill(null, 0, snapshotSize)
            snapshotSize = 0
            dispatching = false
            if (closed) {
                activeCallbacks.fill(null, 0, activeSize)
                activeSize = 0
                activeLive = 0
            } else {
                try {
                    requestSourceIfNeeded()
                } catch (postFailure: Throwable) {
                    // This runs inside the platform frame callback, where a non-Error would crash
                    // the owner thread. requestSourceIfNeeded already recorded lastFailure and kept
                    // the requests pending; the next requestFrame retries the source.
                    if (postFailure is Error) {
                        if (firstError == null) throw postFailure
                        if (postFailure !== firstError) firstError.addSuppressed(postFailure)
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
        }
        cancelSource()
    }

    private fun assertOwner() {
        ownerCheck()
    }

    // Both modifiers are required: a bare `const val` in a private companion still compiles to a
    // public static field on the outer class, which would freeze it into the JVM API baseline.
    private companion object {
        private const val INITIAL_CAPACITY = 8
        /** Bounded so a leaked client cannot grow the fan-out without limit. */
        private const val MAX_CLIENTS = 256

        private fun assertMainThread() {
            SharedDriverMainThread.assertMainThread()
        }
    }
}
