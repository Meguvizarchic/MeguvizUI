// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.android

import android.view.View
import io.github.jichuo1.meguviz.android.runtime.core.LifecycleScope
import io.github.jichuo1.meguviz.android.runtime.core.Registration
import io.github.jichuo1.meguviz.android.window.ViewScope
import io.github.jichuo1.meguviz.android.window.WindowSession
import io.github.jichuo1.meguviz.ui.CreationEnvironment
import io.github.jichuo1.meguviz.ui.SessionState
import io.github.jichuo1.meguviz.ui.UiSession
import io.github.jichuo1.meguviz.ui.scheduler.OwnerThreadDispatcher
import io.github.jichuo1.meguviz.ui.scheduler.SchedulerState

/**
 * Owns a new upstream [ViewScope], an [AndroidWindowFrameDriver], and a [UiSession] bound to a
 * caller-owned [WindowSession] and [root] View.
 *
 * Always close this binding before closing the shared [WindowSession] or its `FrameScheduler`
 * (closing [WindowSession] cascades into this binding via its owned [Registration]). Do not store
 * an [AndroidUiBinding] as a `WeakHashMap<View, ...>` value because it retains [root].
 */
class AndroidUiBinding private constructor(
    val ui: UiSession,
    root: View,
    scope: ViewScope,
    driver: AndroidWindowFrameDriver,
    lifecycle: LifecycleScope,
) : AutoCloseable {
    private val dispatcher = scope.dispatcher()
    private var root: View? = root
    private var scope: ViewScope? = scope
    private var driver: AndroidWindowFrameDriver? = driver
    private var lifecycle: LifecycleScope? = lifecycle
    private var registration: Registration? = null
    private var closed = false
    private val attachment = object : View.OnAttachStateChangeListener {
        override fun onViewDetachedFromWindow(view: View) {
            if (closed) return
            val activeDriver = this@AndroidUiBinding.driver ?: return
            // Cancel the upstream request before the session stops consuming frames.
            activeDriver.setAttached(false)
            if (ui.state == SessionState.ACTIVE) ui.detach()
        }
        override fun onViewAttachedToWindow(view: View) {
            if (closed) return
            val activeLifecycle = this@AndroidUiBinding.lifecycle
            if (activeLifecycle != null && (activeLifecycle.isClosed || activeLifecycle.admissionClosed())) {
                return
            }
            val activeDriver = this@AndroidUiBinding.driver ?: return
            // Attach first so reattach's scheduler.resume() issues the frame request directly
            // instead of relying on setAttached to replay it.
            activeDriver.setAttached(true)
            if (closed) return
            // scheduler.resume() requires PAUSED; a recovered ACTIVE scheduler may also reattach,
            // while a FAULTED scheduler must still be recovered explicitly first.
            val schedulerState = ui.scheduler.state
            if (ui.state == SessionState.DETACHED &&
                (schedulerState == SchedulerState.PAUSED || schedulerState == SchedulerState.ACTIVE)
            ) {
                ui.reattach()
            }
        }
    }

    private fun install() {
        dispatcher.checkOwner()
        val ownedScope = checkNotNull(scope) { "AndroidUiBinding ViewScope is unavailable" }
        val target = checkNotNull(root) { "AndroidUiBinding root View is unavailable" }
        registration = ownedScope.own(Registration(dispatcher) { close() })
        target.addOnAttachStateChangeListener(attachment)
        checkNotNull(driver) { "AndroidUiBinding frame driver is unavailable" }.onClose { close() }
        ui.onClose { close() }
    }

    /**
     * Idempotently removes the attach listener, closes [ui], the window frame driver, and the owned
     * [ViewScope] on the window owner thread. Call before closing the shared [WindowSession].
     */
    override fun close() {
        dispatcher.checkOwner()
        if (closed) return
        closed = true
        val target = root; root = null
        val ownedScope = scope; scope = null
        val ownedDriver = driver; driver = null
        lifecycle = null
        val ownedRegistration = registration; registration = null
        var failure: Throwable? = null
        if (target != null) {
            try { target.removeOnAttachStateChangeListener(attachment) } catch (e: Throwable) { failure = FrameRequestSlot.combineFailure(failure, e) }
        }
        try { ui.close() } catch (e: Throwable) { failure = FrameRequestSlot.combineFailure(failure, e) }
        if (ownedDriver != null) {
            try { ownedDriver.close() } catch (e: Throwable) { failure = FrameRequestSlot.combineFailure(failure, e) }
        }
        if (ownedRegistration != null) {
            try { ownedRegistration.close() } catch (e: Throwable) { failure = FrameRequestSlot.combineFailure(failure, e) }
        }
        if (ownedScope != null) {
            try { ownedScope.close() } catch (e: Throwable) { failure = FrameRequestSlot.combineFailure(failure, e) }
        }
        failure?.let { throw it }
    }

    companion object {
        /**
         * Opens a [UiSession] backed by [window]'s frame channel, [androidResourceAuthority], and
         * [ViewScope.dispatcher] (reusing the upstream owner dispatcher directly with zero extra
         * `Handler`). Automatically forwards [root]'s attach/detach events to [UiSession.detach] /
         * [UiSession.reattach].
         *
         * Requires [WindowSession.Permission.APPLY_LOCAL]. The supplied [root] must not already be
         * owned by another [ViewScope] in this window. Close the returned binding before closing
         * [window].
         */
        @JvmStatic
        fun open(window: WindowSession, root: View): AndroidUiBinding {
            window.requirePermission(WindowSession.Permission.APPLY_LOCAL)
            val scope = window.scope(root)
            var driver: AndroidWindowFrameDriver? = null
            var ui: UiSession? = null
            var binding: AndroidUiBinding? = null
            try {
                driver = AndroidWindowFrameDriver(window, scope, root.isAttachedToWindow)
                val resources = scope.resources()
                val ownerDispatcher = scope.dispatcher()
                ui = UiSession(
                    CreationEnvironment(root.context, resources.state().namespace(), androidResourceAuthority(resources)),
                    driver,
                    OwnerThreadDispatcher { runnable -> ownerDispatcher.post(runnable) },
                )
                binding = AndroidUiBinding(ui, root, scope, driver, window.lifecycle())
                binding.install()
                return binding
            } catch (failure: Throwable) {
                var primary = failure
                try {
                    if (binding != null) binding.close()
                    else {
                        if (ui != null) try { ui.close() } catch (c: Throwable) { primary = FrameRequestSlot.combineFailure(primary, c) }
                        if (driver != null) try { driver.close() } catch (c: Throwable) { primary = FrameRequestSlot.combineFailure(primary, c) }
                        try { scope.close() } catch (c: Throwable) { primary = FrameRequestSlot.combineFailure(primary, c) }
                    }
                } catch (cleanup: Throwable) { primary = FrameRequestSlot.combineFailure(primary, cleanup) }
                throw primary
            }
        }

        /**
         * Opens a lightweight [AndroidWindowFrameDriver] on [window]'s frame channel without
         * creating a full [UiSession] or claiming a [ViewScope]. Tracks [root]'s attach/detach
         * state automatically and unregisters the attach listener on [AndroidWindowFrameDriver.close],
         * leaving [AndroidWindowFrameDriver.onClose] free for the caller's scheduler cleanup.
         */
        @JvmStatic
        fun openFrameDriver(window: WindowSession, root: View): AndroidWindowFrameDriver {
            window.dispatcher().checkOwner()
            val driver = AndroidWindowFrameDriver(window, root, root.isAttachedToWindow)
            val listener = WindowAttachListener(driver)
            var target: View? = root
            try {
                root.addOnAttachStateChangeListener(listener)
                driver.onInternalClose {
                    val attachedView = target
                    target = null
                    attachedView?.removeOnAttachStateChangeListener(listener)
                }
                return driver
            } catch (failure: Throwable) {
                var primary = failure
                val attachedView = target
                target = null
                if (attachedView != null) {
                    try { attachedView.removeOnAttachStateChangeListener(listener) } catch (c: Throwable) { primary = FrameRequestSlot.combineFailure(primary, c) }
                }
                try { driver.close() } catch (c: Throwable) { primary = FrameRequestSlot.combineFailure(primary, c) }
                throw primary
            }
        }

        /**
         * Opens a lightweight [AndroidWindowFrameDriver] on [window]'s frame channel for a custom
         * [identity] without attaching to a [View]. Callers drive [AndroidWindowFrameDriver.setAttached]
         * explicitly if attachment gating is needed.
         */
        @JvmStatic
        fun openFrameDriver(
            window: WindowSession,
            identity: Any,
            initiallyAttached: Boolean,
        ): AndroidWindowFrameDriver = AndroidWindowFrameDriver(window, identity, initiallyAttached)
    }

    private class WindowAttachListener(
        private val driver: AndroidWindowFrameDriver,
    ) : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) {
            if (!driver.isClosed) driver.setAttached(true)
        }

        override fun onViewDetachedFromWindow(view: View) {
            if (!driver.isClosed) driver.setAttached(false)
        }
    }
}
