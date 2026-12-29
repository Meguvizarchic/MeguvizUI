// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.android

import io.github.jichuo1.meguviz.android.runtime.core.FrameTick
import io.github.jichuo1.meguviz.android.runtime.core.Registration
import io.github.jichuo1.meguviz.android.window.WindowSession
import io.github.jichuo1.meguviz.ui.scheduler.FrameBudget
import io.github.jichuo1.meguviz.ui.scheduler.FrameTicket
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
        channel = window.openFrameChannel(identity, { tick, _ -> deliver(tick) }, 1)
        try { registration = window.own(Registration(dispatcher) { close() }) }
        catch (failure: Throwable) {
            try { channel?.close() } catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
            channel = null
            throw failure
        }
    }

    internal fun onInternalClose(action: () -> Unit) {
        dispatcher.checkOwner()
        check(!closed && internalCloseAction == null)
        internalCloseAction = action
    }

    /** Registers a single owner-thread callback invoked when this driver closes. */
    fun onClose(action: () -> Unit) {
        dispatcher.checkOwner()
        check(!closed && closeAction == null) { "Frame driver closed or close listener already owned" }
        closeAction = action
    }

    /**
     * Updates attachment gating on the window owner thread. Detaching cancels any pending upstream
     * request without dropping the caller's pending callback; reattaching replays the request.
     */
    fun setAttached(value: Boolean) {
        dispatcher.checkOwner()
        if (closed || attached == value) return
        attached = value
        if (!value) channel?.cancelPending()
        // close() sets closed before clearing channel, and setAttached returns early once closed,
        // so a pending callback implies a live channel; fail fast if that invariant is ever broken.
        else if (slot.hasPending()) checkNotNull(channel).requestFrame()
    }

    /** Enqueues at most one pending frame request on the upstream [WindowSession.WindowFrameChannel]. */
    override fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket {
        dispatcher.checkOwner()
        check(!closed && !slot.hasPending()) { "Window driver closed or frame already pending" }
        val generation = slot.beginRequest(callback)
        try {
            if (attached) checkNotNull(channel).requestFrame()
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
        callback.invoke(tick.toUiBudget(slot.sourceOf(tick)))
        return 1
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

internal fun closeAll(actions: List<() -> Unit>) {
    var failure: Throwable? = null
    for (i in actions.indices) {
        try { actions[i]() } catch (error: Throwable) { failure = FrameRequestSlot.combineFailure(failure, error) }
    }
    failure?.let { throw it }
}
