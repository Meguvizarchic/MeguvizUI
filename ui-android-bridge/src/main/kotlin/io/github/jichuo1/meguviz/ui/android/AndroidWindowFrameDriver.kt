// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.android

import io.github.jichuo1.meguviz.android.runtime.core.FrameTick
import io.github.jichuo1.meguviz.android.runtime.core.LifecycleScope
import io.github.jichuo1.meguviz.android.runtime.core.Registration
import io.github.jichuo1.meguviz.android.window.WindowSession
import io.github.jichuo1.meguviz.ui.scheduler.FrameBudget
import io.github.jichuo1.meguviz.ui.scheduler.FrameTicket
import io.github.jichuo1.meguviz.ui.scheduler.FrameWorkReporter
import io.github.jichuo1.meguviz.ui.scheduler.UiFrameDriver

/**
 * Window-backed [UiFrameDriver] whose lifecycle gating is performed by the upstream
 * [WindowSession.WindowFrameChannel]. Prefer [AndroidUiBinding.openFrameDriver] when tracking a
 * root [android.view.View]'s attach/detach state automatically.
 */
class AndroidWindowFrameDriver(window: WindowSession, identity: Any, initiallyAttached: Boolean) : UiFrameDriver, AutoCloseable {
    override val owner = "meguviz-android.window"
    private val dispatcher = window.dispatcher()
    private val slot = FrameRequestSlot(dispatcher, owner)
    private var lifecycle: LifecycleScope? = window.lifecycle()
    private var channel: WindowSession.WindowFrameChannel? = null
    private val cancelUpstream = Runnable { channel?.cancelPending() }
    private var registration: Registration? = null
    private var closed = false
    private var attached = initiallyAttached
    private var internalCloseAction: (() -> Unit)? = null
    private var closeAction: (() -> Unit)? = null

    /** True once [close] has run (either explicitly or when the owning [WindowSession] closes). */
    val isClosed: Boolean
        get() {
            dispatcher.checkOwner()
            return closed
        }

    init {
        dispatcher.checkOwner()
        val opened = window.openFrameChannel(identity, { tick, _ -> deliver(tick) }, 1)
        channel = opened
        try {
            registration = window.own(Registration(dispatcher) { close() })
        } catch (failure: Throwable) {
            var primary = failure
            try { opened.close() } catch (cleanup: Throwable) {
                primary = FrameRequestSlot.combineFailure(primary, cleanup)
            }
            channel = null
            lifecycle = null
            throw primary
        }
    }

    internal fun onInternalClose(action: () -> Unit) {
        dispatcher.checkOwner()
        check(!closed) { "Window frame driver is already closed" }
        check(internalCloseAction == null) { "Window frame driver internal close listener is already owned" }
        internalCloseAction = action
    }

    /** Registers a single owner-thread callback invoked when this driver closes. */
    fun onClose(action: () -> Unit) {
        dispatcher.checkOwner()
        check(!closed) { "Window frame driver is already closed" }
        check(closeAction == null) { "Window frame driver close listener is already owned" }
        closeAction = action
    }

    /**
     * Updates attachment gating on the window owner thread. Detaching cancels any pending upstream
     * request without dropping the caller's pending callback; reattaching replays the request
     * unless parent window admission/lifecycle is closed or the upstream channel has already closed.
     */
    fun setAttached(value: Boolean) {
        dispatcher.checkOwner()
        if (closed || attached == value) return
        if (value) {
            val activeChannel = channel
            val activeLifecycle = lifecycle
            if (activeChannel == null || activeLifecycle == null || activeLifecycle.isClosed || activeLifecycle.admissionClosed()) {
                return
            }
            attached = true
            if (slot.hasPending()) {
                try {
                    activeChannel.requestFrame()
                } catch (_: IllegalStateException) {
                    // Upstream FrameScheduler or WindowSession closed the channel before this
                    // driver closed; close cleanly instead of crashing onViewAttachedToWindow.
                    attached = false
                    close()
                    return
                }
            }
        } else {
            attached = false
            channel?.cancelPending()
        }
    }

    /** Enqueues at most one pending frame request on the upstream [WindowSession.WindowFrameChannel]. */
    override fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket {
        dispatcher.checkOwner()
        check(!closed) { "Window frame driver is already closed" }
        check(!slot.hasPending()) { "Window frame driver already has a pending frame request" }
        val generation = slot.beginRequest(callback)
        try {
            if (attached) checkNotNull(channel) { "Window frame driver channel is unavailable" }.requestFrame()
        } catch (failure: Throwable) {
            slot.rollbackRequest(generation)
            throw failure
        }
        return slot.createTicket(generation, cancelUpstream)
    }

    private fun deliver(tick: FrameTick): Int {
        dispatcher.checkOwner()
        // Check closed / attached BEFORE consuming the pending callback so a racing tick during
        // detach never wipes the pending request and stalls UiScheduler on reattach.
        if (closed) {
            slot.clear()
            return 0
        }
        if (!attached) return 0
        val callback = slot.takePending() ?: return 0
        try {
            callback.invoke(tick.toUiBudget(slot.sourceOf(tick)))
        } catch (failure: Throwable) {
            // Upstream FrameScheduler closes the channel when its drain callback throws; close this
            // driver immediately so isClosed and onClose stay consistent with the closed channel.
            var primary = failure
            try {
                close()
            } catch (cleanup: Throwable) {
                primary = FrameRequestSlot.combineFailure(primary, cleanup)
            }
            throw primary
        }
        return if (callback is FrameWorkReporter) {
            if (callback.lastFrameWorkCount() > 0) 1 else 0
        } else {
            1
        }
    }

    /**
     * Idempotently closes the upstream frame channel, removes internal attach listeners, releases
     * the window registration, and notifies [onClose]. Always close before the shared [WindowSession].
     */
    override fun close() {
        dispatcher.checkOwner()
        if (closed) return
        closed = true
        slot.clear()
        lifecycle = null
        val ownedChannel = channel; channel = null
        val ownedRegistration = registration; registration = null
        val internalAction = internalCloseAction; internalCloseAction = null
        val action = closeAction; closeAction = null
        var failure: Throwable? = null
        if (internalAction != null) {
            try { internalAction.invoke() } catch (error: Throwable) { failure = FrameRequestSlot.combineFailure(failure, error) }
        }
        if (ownedChannel != null) {
            try { ownedChannel.close() } catch (error: Throwable) { failure = FrameRequestSlot.combineFailure(failure, error) }
        }
        if (ownedRegistration != null) {
            try { ownedRegistration.close() } catch (error: Throwable) { failure = FrameRequestSlot.combineFailure(failure, error) }
        }
        if (action != null) {
            try { action.invoke() } catch (error: Throwable) { failure = FrameRequestSlot.combineFailure(failure, error) }
        }
        failure?.let { throw it }
    }
}
