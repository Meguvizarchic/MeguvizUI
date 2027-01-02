// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.android

import io.github.jichuo1.meguviz.android.runtime.core.FrameScheduler
import io.github.jichuo1.meguviz.android.runtime.core.FrameTick
import io.github.jichuo1.meguviz.android.runtime.core.OwnerDispatcher
import io.github.jichuo1.meguviz.ui.scheduler.FrameBudget
import io.github.jichuo1.meguviz.ui.scheduler.FrameTicket
import io.github.jichuo1.meguviz.ui.scheduler.FrameWorkReporter
import io.github.jichuo1.meguviz.ui.scheduler.UiFrameDriver

/**
 * Owns one [FrameScheduler.FrameChannel] on a caller-owned real MeguvizAndroid [FrameScheduler].
 *
 * Never creates a second platform driver. When assembling manually, pair [onClose] with
 * `UiSession.onClose { driver.close() }` and close this driver before the shared [FrameScheduler].
 */
class AndroidFrameDriver(
    private val dispatcher: OwnerDispatcher,
    scheduler: FrameScheduler,
    identity: Any,
) : UiFrameDriver, AutoCloseable {
    override val owner: String = "meguviz-android.runtime"
    private val slot = FrameRequestSlot(dispatcher, owner)
    private var channel: FrameScheduler.FrameChannel? = null
    private val cancelUpstream = Runnable { channel?.cancelPending() }
    private var closeAction: (() -> Unit)? = null
    /** True once this driver or its upstream [FrameScheduler.FrameChannel] has closed. */
    var isClosed: Boolean = false
        private set
    // Kept as a primitive so recording it does not box once per frame; the getter boxes on demand.
    private var frameSequence = 0L
    private var frameDelivered = false
    /** Sequence number of the last delivered upstream frame, or `null` before any frame arrives. */
    val lastFrameSequence: Long? get() = if (frameDelivered) frameSequence else null

    init {
        dispatcher.checkOwner()
        channel = scheduler.openChannel(identity, { tick, _ -> deliver(tick) }, 1).also { registered ->
            registered.onClose { closedByUpstream() }
        }
    }

    /** Registers a single close callback; upstream close clears pending tickets before notifying. */
    fun onClose(action: () -> Unit) {
        dispatcher.checkOwner()
        check(!isClosed) { "Android frame driver is already closed" }
        check(closeAction == null) { "Android frame driver close listener is already owned" }
        closeAction = action
    }

    /** Enqueues at most one pending frame request on the upstream channel. Owner-thread only. */
    override fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket {
        dispatcher.checkOwner()
        check(!isClosed) { "Android frame channel closed" }
        check(!slot.hasPending()) { "A UI session may have only one pending frame request" }
        val generation = slot.beginRequest(callback)
        try {
            checkNotNull(channel) { "Android frame channel is unavailable" }.requestFrame()
        } catch (failure: Throwable) {
            slot.rollbackRequest(generation)
            throw failure
        }
        return slot.createTicket(generation, cancelUpstream)
    }

    private fun deliver(tick: FrameTick): Int {
        dispatcher.checkOwner()
        if (isClosed) {
            slot.clear()
            return 0
        }
        val callback = slot.takePending() ?: return 0
        frameSequence = tick.sequence()
        frameDelivered = true
        // One upstream work unit is one bounded UI drain, not an unbounded second mailbox.
        callback.invoke(tick.toUiBudget(slot.sourceOf(tick)))
        return if (callback is FrameWorkReporter) {
            if (callback.lastFrameWorkCount() > 0) 1 else 0
        } else {
            1
        }
    }

    private fun closedByUpstream() {
        isClosed = true
        slot.clear()
        channel = null
        val action = closeAction
        closeAction = null
        action?.invoke()
    }

    /** Idempotently closes the upstream frame channel and invokes [onClose]. Owner-thread only. */
    override fun close() {
        dispatcher.checkOwner()
        if (isClosed) return
        slot.clear()
        val registered = channel
        channel = null
        try { registered?.close() }
        finally { if (!isClosed) closedByUpstream() }
    }
}

/**
 * Copies the upstream tick into a [FrameBudget].
 *
 * The derived work budget subtracts [FrameBudget.deadlineNanos] from the scheduler's
 * `System.nanoTime()`, so the upstream `FrameTick.deadlineNanos()` must share that time base.
 * Drivers that cannot guarantee it must leave the deadline null (`estimated = true`).
 *
 * [source] is the complete label, `"<driver owner>:<FrameTick.budgetSource()>"` for this tick;
 * each driver keeps it and rebuilds it only when the upstream part changes.
 */
internal fun FrameTick.toUiBudget(source: String): FrameBudget {
    // The platform only knows the deadline when the upstream driver supplied one; otherwise the
    // budget stays advisory (estimated) and the scheduler keeps its fixed work budget.
    val deadline = deadlineNanos()
    return FrameBudget(
        frameTimeNanos = frameTimeNanos(),
        deadlineNanos = deadline,
        estimated = deadline == null,
        source = source,
    )
}
