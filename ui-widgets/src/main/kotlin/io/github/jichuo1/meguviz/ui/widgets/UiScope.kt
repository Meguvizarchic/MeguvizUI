// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.widgets

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.app.Activity
import android.app.Application
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.widget.FrameLayout
import io.github.jichuo1.meguviz.ui.CreationEnvironment
import io.github.jichuo1.meguviz.ui.SessionState
import io.github.jichuo1.meguviz.ui.UiSession
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/**
 * One [UiSession], its root [FrameLayout] and the [FrameScope] bound to that root.
 *
 * Obtain it with [openMeguvizUi] instead of assembling the three by hand. [close] disposes the
 * session; it is idempotent, so a lifecycle callback and an explicit `onDestroy` call are both safe.
 *
 * ```kotlin
 * val ui = openMeguvizUi()
 * setContentView(ui.root)
 * val title = ui.scope.text("title", frameParams()) { text = "Ready" }
 * title.bind(Properties.plainText()).submit("Updated")
 * ```
 */
class UiScope(
    val session: UiSession,
    val root: FrameLayout,
) : AutoCloseable {
    /** Scope over [root]; the same instance for the lifetime of this object. */
    val scope: FrameScope = FrameScope(session, root)

    private var closed = false

    /** True after [close] or after [session] is disposed directly; the scope is unusable then. */
    val isClosed: Boolean get() = closed || session.state == SessionState.DISPOSED

    override fun close() {
        session.assertOwner()
        if (closed) return
        closed = true
        session.close()
    }
}

/**
 * Opened scopes by Activity. Values are weak because a scope holds its Activity through the session;
 * a strong value would keep a destroyed Activity reachable for as long as the map lives. Only the
 * main thread touches this map, matching [UiSession]'s owner-thread contract.
 */
private object OpenedScopes {
    val map = WeakHashMap<Activity, WeakReference<UiScope>>()
}

@SuppressLint("UseRequiresApi")
@TargetApi(Build.VERSION_CODES.Q)
private object ActivityCallbacksApi29 {
    fun register(activity: Activity, callbacks: Application.ActivityLifecycleCallbacks) {
        activity.registerActivityLifecycleCallbacks(callbacks)
    }

    fun unregister(activity: Activity, callbacks: Application.ActivityLifecycleCallbacks) {
        activity.unregisterActivityLifecycleCallbacks(callbacks)
    }
}

/**
 * Destroy/lifecycle observer registered on the Activity (API 29+) or Application (API 27-28)
 * and actively unregistered on either `onActivityDestroyed` or explicit `UiScope`/`UiSession.close()`.
 *
 * - On API 29+, registration lives on the `Activity` itself, so [retainedScope] strongly anchors
 *   [UiScope] for as long as the Activity stays alive and open—eliminating the isolated GC cycle
 *   when callers drop the local [UiScope] reference. Both `onActivityDestroyed` and `close()` clear
 *   [retainedScope] and unregister immediately (zero leak).
 * - On API 27–28, registration lives on the `Application`, so all references on this hook stay weak
 *   (never leaking an Activity from the Application) and [UiScope] is anchored instead via a
 *   private view tag (`R.id.meguviz_ui_scope_anchor`) on [UiScope.root], cleared on cleanup.
 */
private class ActivityDestroyHook(
    activity: Activity,
    scope: UiScope,
) : Application.ActivityLifecycleCallbacks {
    private val activityRef = WeakReference(activity)
    private val scopeRef = WeakReference(scope)
    private val sessionRef = WeakReference(scope.session)
    private var rootRef: WeakReference<FrameLayout>? = null
    private var retainedScope: UiScope? = null
    private var hasRootAnchor = false
    private var registeredApplication: Application? = null
    private var registeredOnActivity = false
    private var unregistered = false
    private var autoPausedByLifecycle = false

    fun register(activity: Activity, scope: UiScope) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ActivityCallbacksApi29.register(activity, this)
            registeredOnActivity = true
            retainForActivity(scope)
        } else {
            val app = activity.application
            if (app != null) {
                app.registerActivityLifecycleCallbacks(this)
                registeredApplication = app
            }
            retainOnRoot(scope)
        }
    }

    fun retainForActivity(scope: UiScope) {
        retainedScope = scope
    }

    fun retainOnRoot(scope: UiScope) {
        val root = scope.root
        root.setTag(R.id.meguviz_ui_scope_anchor, scope)
        rootRef = WeakReference(root)
        hasRootAnchor = true
    }

    private fun releaseRetention() {
        val retained = retainedScope
        retainedScope = null
        if (hasRootAnchor) {
            hasRootAnchor = false
            val root = rootRef?.get() ?: retained?.root ?: scopeRef.get()?.root
            rootRef?.clear()
            rootRef = null
            root?.setTag(R.id.meguviz_ui_scope_anchor, null)
        }
    }

    fun unregister() {
        if (unregistered) return
        unregistered = true
        autoPausedByLifecycle = false
        val expectedScope = retainedScope ?: scopeRef.get()
        releaseRetention()
        val activity = activityRef.get()
        if (activity != null) {
            val existing = OpenedScopes.map[activity]?.get()
            val expectedSession = sessionRef.get()
            if (existing != null && (existing === expectedScope || (expectedSession != null && existing.session === expectedSession))) {
                OpenedScopes.map.remove(activity)
            }
        }
        if (registeredOnActivity) {
            registeredOnActivity = false
            if (activity != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ActivityCallbacksApi29.unregister(activity, this)
            }
        }
        val app = registeredApplication
        if (app != null) {
            registeredApplication = null
            app.unregisterActivityLifecycleCallbacks(this)
        }
    }

    override fun onActivityDestroyed(activity: Activity) {
        val expected = activityRef.get()
        if (expected != null && activity !== expected) return
        if (expected == null && registeredApplication != null) {
            unregister()
            scopeRef.clear()
            sessionRef.clear()
            return
        }
        val scope = retainedScope ?: scopeRef.get()
        val session = scope?.session ?: sessionRef.get()
        try {
            unregister()
            if (scope != null) {
                scope.close()
            } else {
                session?.close()
            }
        } finally {
            scopeRef.clear()
            sessionRef.clear()
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

    override fun onActivityStarted(activity: Activity) {
        if (unregistered) return
        val expected = activityRef.get()
        if (expected == null || activity !== expected) return
        if (!autoPausedByLifecycle) return
        autoPausedByLifecycle = false
        sessionRef.get()?.resumeFromStop()
    }

    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit

    override fun onActivityStopped(activity: Activity) {
        if (unregistered) return
        val expected = activityRef.get()
        if (expected == null || activity !== expected) return
        if (autoPausedByLifecycle) return
        val session = sessionRef.get() ?: return
        if (session.pauseForStop()) {
            autoPausedByLifecycle = true
        }
    }

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}

/**
 * One-line entry: creates the root [FrameLayout], a [UiSession] for this Activity and a [FrameScope]
 * over that root, and closes the session when the Activity is destroyed. No `onDestroy` needed.
 *
 * - **Idempotent**: calling this again on the same Activity returns the same open scope while the
 *   session stays live. On API 29+, the `Activity`-scoped lifecycle hook strongly anchors [UiScope]
 *   while open (cleared and unregistered on `onActivityDestroyed` or `close()`); on API 27–28, the
 *   `Application`-scoped hook stays weak (no Activity leak) and [UiScope] is anchored instead via a
 *   private view tag (`R.id.meguviz_ui_scope_anchor`) on [UiScope.root], cleared on cleanup.
 * - **Misuse throws**: a non-main thread or an already destroyed Activity raises instead of returning
 *   a session nobody closes.
 * - **No AndroidX**: this is the framework `Activity` extension, so a plain `android.app.Activity`
 *   works and no `LifecycleOwner` is required.
 *
 * The root is caller-owned: pass it to `setContentView` yourself and keep building through
 * [UiScope.scope]. For a `WindowSession`-backed binding in `:ui-android-bridge`, use
 * `AndroidUiBinding.open(window, root)` instead, which returns an `AndroidUiBinding` whose `ui`
 * property is the [UiSession] and closes with `window` (or via `close()`).
 */
fun Activity.openMeguvizUi(): UiScope {
    // No @JvmOverloads: there are no default parameters, so the single JVM signature is
    // UiScopeKt.openMeguvizUi(Activity), which Java callers use directly.
    check(Looper.myLooper() === Looper.getMainLooper()) {
        "openMeguvizUi must be called on the main thread (current=${Thread.currentThread().name})"
    }
    check(!isDestroyed) { "${javaClass.name} is destroyed" }
    OpenedScopes.map[this]?.get()?.let { existing ->
        if (!existing.isClosed) return existing
        // The caller closed it; fall through and open a fresh one rather than handing back a corpse.
    }
    val scope = UiScope(UiSession(CreationEnvironment(this)), FrameLayout(this))
    val hook = ActivityDestroyHook(this, scope)
    try {
        hook.register(this, scope)
        scope.session.onClose {
            hook.unregister()
        }
    } catch (failure: Throwable) {
        try { hook.unregister() } catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
        try { scope.close() } catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
        throw failure
    }
    OpenedScopes.map[this] = WeakReference(scope)
    return scope
}
