// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.android

import android.view.View
import io.github.jichuo1.meguviz.android.runtime.core.Registration
import io.github.jichuo1.meguviz.android.window.ViewScope
import io.github.jichuo1.meguviz.android.window.WindowSession
import io.github.jichuo1.meguviz.ui.CreationEnvironment
import io.github.jichuo1.meguviz.ui.SessionState
import io.github.jichuo1.meguviz.ui.UiSession
import io.github.jichuo1.meguviz.ui.scheduler.OwnerThreadDispatcher
import io.github.jichuo1.meguviz.ui.scheduler.SchedulerState

/** Owns a new upstream ViewScope and a UI session; the caller retains its WindowSession and root. */
class AndroidUiBinding private constructor(
    val ui: UiSession,
    root: View,
    scope: ViewScope,
    driver: AndroidWindowFrameDriver,
) : AutoCloseable {
    private val dispatcher = scope.dispatcher()
    private var root: View? = root
    private var scope: ViewScope? = scope
    private var driver: AndroidWindowFrameDriver? = driver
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
            val activeDriver = this@AndroidUiBinding.driver ?: return
            // Attach first so reattach's scheduler.resume() issues the frame request directly
            // instead of relying on setAttached to replay it.
            activeDriver.setAttached(true)
            // scheduler.resume() requires PAUSED; a FAULTED scheduler must be recovered explicitly.
            if (ui.state == SessionState.DETACHED && ui.scheduler.state == SchedulerState.PAUSED) ui.reattach()
        }
    }

    private fun install() {
        dispatcher.checkOwner()
        val ownedScope = checkNotNull(scope)
        val target = checkNotNull(root)
        registration = ownedScope.own(Registration(dispatcher) { close() })
        target.addOnAttachStateChangeListener(attachment)
        checkNotNull(driver).onClose { close() }
        ui.onClose { close() }
    }

    override fun close() {
        dispatcher.checkOwner()
        if (closed) return
        closed = true
        val target = root; root = null
        val ownedScope = scope; scope = null
        val ownedDriver = driver; driver = null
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
        /** The supplied root must not already be owned by another ViewScope in this window. */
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
                binding = AndroidUiBinding(ui, root, scope, driver)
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
    }
}
