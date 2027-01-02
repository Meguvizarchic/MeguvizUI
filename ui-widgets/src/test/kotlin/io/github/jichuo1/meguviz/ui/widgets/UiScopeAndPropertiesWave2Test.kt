// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.widgets

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.text.SpannedString
import android.util.DisplayMetrics
import android.util.LongSparseArray
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import io.github.jichuo1.meguviz.ui.CreationEnvironment
import io.github.jichuo1.meguviz.ui.SessionState
import io.github.jichuo1.meguviz.ui.UiSession
import io.github.jichuo1.meguviz.ui.scheduler.FrameBudget
import io.github.jichuo1.meguviz.ui.scheduler.FrameTicket
import io.github.jichuo1.meguviz.ui.scheduler.OwnerThreadDispatcher
import io.github.jichuo1.meguviz.ui.scheduler.UiFrameDriver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.ref.WeakReference
import java.lang.reflect.Modifier

/** Hardcore Wave 2 regression tests for UiScope GC/destroy idempotency, Properties, and Dp/Sp bounds. */
class UiScopeAndPropertiesWave2Test {

    private class NoOpDriver : UiFrameDriver {
        override val owner = "test.widgets"
        override fun requestFrame(callback: (FrameBudget) -> Unit) = FrameTicket {}
    }

    private class FakeActivity : Activity() {
        override fun isDestroyed(): Boolean = false
    }

    private class FakeFrameLayout(context: Context) : FrameLayout(context)

    private class FakeView : View(null) {
        var fakeAlpha: Float = 1f
        var fakeEnabled: Boolean = true
        var fakeVisibility: Int = View.VISIBLE
        var fakeDesc: CharSequence? = null

        override fun getAlpha(): Float = fakeAlpha
        override fun setAlpha(alpha: Float) { fakeAlpha = alpha }
        override fun isEnabled(): Boolean = fakeEnabled
        override fun setEnabled(enabled: Boolean) { fakeEnabled = enabled }
        override fun getVisibility(): Int = fakeVisibility
        override fun setVisibility(visibility: Int) { fakeVisibility = visibility }
        override fun getContentDescription(): CharSequence? = fakeDesc
        override fun setContentDescription(contentDescription: CharSequence?) { fakeDesc = contentDescription }
    }

    private class FakeTextView : TextView(null) {
        var currentText: CharSequence? = null
        var textReads: Int = 0
        override fun getText(): CharSequence? {
            textReads++
            return currentText
        }
    }

    @Suppress("DEPRECATION")
    private class FakeResources : Resources(null, null, null) {
        var metrics: DisplayMetrics? = null
        override fun getDisplayMetrics(): DisplayMetrics = metrics!!
    }

    private class FakeContext : ContextWrapper(null) {
        var fakeResources: Resources? = null
        override fun getResources(): Resources = fakeResources!!
    }

    private class FakeLongSparseArray<E> : LongSparseArray<E>() {
        private val map = LinkedHashMap<Long, E>()
        override fun put(key: Long, value: E) { map[key] = value }
        override fun get(key: Long): E? = map[key]
        override fun remove(key: Long) { map.remove(key) }
        override fun size(): Int = map.size
        override fun keyAt(index: Int): Long = map.keys.elementAt(index)
        override fun valueAt(index: Int): E = map.values.elementAt(index)
        override fun clear() { map.clear() }
    }

    private fun allocateUnsafe(clazz: Class<*>): Any {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, clazz)!!
    }

    private fun newSession(context: Context): UiSession {
        val ctor = UiSession::class.java.getDeclaredConstructor(
            CreationEnvironment::class.java,
            UiFrameDriver::class.java,
            Thread::class.java,
            OwnerThreadDispatcher::class.java,
        ).apply { isAccessible = true }
        val session = ctor.newInstance(
            CreationEnvironment(context),
            NoOpDriver(),
            Thread.currentThread(),
            OwnerThreadDispatcher { true },
        )
        val fakeNodes = allocateUnsafe(FakeLongSparseArray::class.java) as FakeLongSparseArray<*>
        FakeLongSparseArray::class.java.getDeclaredField("map").apply { isAccessible = true }
            .set(fakeNodes, LinkedHashMap<Long, Any>())
        UiSession::class.java.getDeclaredField("nodes").apply { isAccessible = true }.set(session, fakeNodes)
        return session
    }

    private fun forceGcUntil(condition: () -> Boolean): Boolean {
        for (attempt in 0 until 20) {
            if (condition()) return true
            System.gc()
            System.runFinalization()
            @Suppress("UNUSED_VARIABLE")
            val pressure = ByteArray(1 shl 18)
            Thread.sleep(10)
        }
        return condition()
    }

    private fun createRetainedHook(
        hookCtor: java.lang.reflect.Constructor<*>,
        unregister: java.lang.reflect.Method,
        openedMap: MutableMap<Activity, WeakReference<UiScope>>,
        activity: Activity,
        session: UiSession,
    ): Pair<Any, WeakReference<UiScope>> {
        val scope = UiScope(session, allocateUnsafe(FakeFrameLayout::class.java) as FrameLayout)
        val createdHook = hookCtor.newInstance(activity, scope)
        var retainedScope: UiScope? = scope
        session.onClose {
            if (retainedScope != null) retainedScope = null
            unregister.invoke(createdHook)
        }
        openedMap[activity] = WeakReference(scope)
        return createdHook to WeakReference(scope)
    }

    private fun createUnretainedHook(
        hookCtor: java.lang.reflect.Constructor<*>,
        activity: Activity,
        session: UiSession,
    ): Pair<Any, WeakReference<UiScope>> {
        val scope = UiScope(session, allocateUnsafe(FakeFrameLayout::class.java) as FrameLayout)
        val hook = hookCtor.newInstance(activity, scope)
        return hook to WeakReference(scope)
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun activityDestroyHookClosesSessionIdempotentlyEvenAfterForcedGcOfScope() {
        val hookClass = Class.forName("io.github.jichuo1.meguviz.ui.widgets.ActivityDestroyHook")
        val hookCtor = hookClass.getDeclaredConstructor(Activity::class.java, UiScope::class.java)
            .apply { isAccessible = true }
        val onDestroyed = hookClass.getMethod("onActivityDestroyed", Activity::class.java)
        val unregister = hookClass.getDeclaredMethod("unregister").apply { isAccessible = true }

        val openedClass = Class.forName("io.github.jichuo1.meguviz.ui.widgets.OpenedScopes")
        val openedInstance = openedClass.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
        val openedMap = openedClass.getDeclaredMethod("getMap").apply { isAccessible = true }
            .invoke(openedInstance) as MutableMap<Activity, WeakReference<UiScope>>

        // Case 1: With openMeguvizUi's session.onClose scope retention, dropping local UiScope
        // and forcing GC keeps UiScope alive (preserving OpenedScopes idempotency), closes
        // UiSession on onActivityDestroyed, is idempotent, and releases UiScope for GC afterward.
        run {
            val activity = allocateUnsafe(FakeActivity::class.java) as FakeActivity
            val session = newSession(activity)
            val (hook, scopeWeak) = createRetainedHook(hookCtor, unregister, openedMap, activity, session)

            // Force GC while session is still live: retainedScope keeps UiScope reachable!
            repeat(5) {
                System.gc()
                Thread.sleep(10)
            }
            assertNotNull("live session must keep UiScope reachable for openMeguvizUi() idempotency", scopeWeak.get())
            assertSame(scopeWeak.get(), openedMap[activity]?.get())

            // onActivityDestroyed closes session, removes OpenedScopes entry, and is idempotent.
            onDestroyed.invoke(hook, activity)
            assertEquals(SessionState.DISPOSED, session.state)
            assertNull(openedMap[activity])
            onDestroyed.invoke(hook, activity) // idempotent second destroy callback
            assertEquals(SessionState.DISPOSED, session.state)

            // Once closed, retainedScope is cleared so UiScope is collectible without Activity cycle.
            assertTrue(
                "UiScope must become GC-collectible after close()",
                forceGcUntil { scopeWeak.get() == null },
            )
        }

        // Case 2: Even if scopeRef IS cleared by GC before onActivityDestroyed while session is
        // still referenced, ActivityDestroyHook's WeakReference<UiSession> still closes session!
        run {
            val activity = allocateUnsafe(FakeActivity::class.java) as FakeActivity
            val session = newSession(activity)
            val (hook, scopeWeak) = createUnretainedHook(hookCtor, activity, session)
            assertTrue("scope must be GC'd in Case 2 to exercise sessionRef fallback", forceGcUntil { scopeWeak.get() == null })
            assertEquals(SessionState.ACTIVE, session.state)

            onDestroyed.invoke(hook, activity)
            assertEquals("sessionRef fallback must close UiSession even when scopeRef was GC'd", SessionState.DISPOSED, session.state)
            onDestroyed.invoke(hook, activity) // idempotent
            assertEquals(SessionState.DISPOSED, session.state)
        }
    }

    @Test
    fun plainTextReadsViewOnceAndDistinguishesEmptyStringFromNonStringCharSequence() {
        val spec = Properties.plainText()
        val view = allocateUnsafe(FakeTextView::class.java) as FakeTextView
        view.textReads = 0

        // Empty String "" must be read ONCE and treated as equivalent to "".
        view.currentText = ""
        val readEmpty = spec.read!!.invoke(view)
        assertEquals("plainText read must call view.text exactly once", 1, view.textReads)
        assertTrue("empty String must match empty String (NON_STRING_TEXT must not be interned empty string)", spec.equivalent!!.invoke(readEmpty, ""))
        assertFalse(spec.equivalent!!.invoke(readEmpty, "hello"))

        // Non-String CharSequence (e.g. custom Spannable/CharSequence with content "") must NOT match "".
        val nonStringEmpty: CharSequence = StringBuilder("")
        view.textReads = 0
        view.currentText = nonStringEmpty
        val readNonString = spec.read!!.invoke(view)
        assertEquals(1, view.textReads)
        assertFalse("non-String empty CharSequence must never be treated as equivalent to String", spec.equivalent!!.invoke(readNonString, ""))
        assertFalse(spec.equivalent!!.invoke(readNonString, "\u0000"))

        // Null view.text must also read once and not match any incoming String.
        view.textReads = 0
        view.currentText = null
        val readNull = spec.read!!.invoke(view)
        assertEquals(1, view.textReads)
        assertFalse(spec.equivalent!!.invoke(readNull, ""))
        assertFalse(spec.equivalent!!.invoke(readNull, "\u0000"))
    }

    @Test
    fun richTextAvoidsCloningImmutableStringsAndSpannedStrings() {
        val spec = Properties.richText()
        val plain = "immutable"
        assertSame(plain, spec.snapshot(plain))
        val spanned = allocateUnsafe(SpannedString::class.java) as SpannedString
        assertSame(spanned, spec.snapshot(spanned))
    }

    @Test
    fun visibilityAndNewJvmStaticPropertySpecsValidateInputsAndCacheSingletons() {
        // Visibility accepts ONLY VISIBLE(0), INVISIBLE(4), GONE(8).
        val vis = Properties.visibility()
        assertEquals(View.VISIBLE, vis.snapshot(View.VISIBLE))
        assertEquals(View.INVISIBLE, vis.snapshot(View.INVISIBLE))
        assertEquals(View.GONE, vis.snapshot(View.GONE))
        assertThrows(IllegalArgumentException::class.java) { vis.snapshot(1); Unit }
        assertThrows(IllegalArgumentException::class.java) { vis.snapshot(-1); Unit }
        assertThrows(IllegalArgumentException::class.java) { vis.snapshot(9); Unit }

        // New specs are cached singletons and exposed as @JvmStatic on Properties.
        assertSame(Properties.alpha(), Properties.alpha())
        assertSame(Properties.enabled(), Properties.enabled())
        assertSame(Properties.contentDescription(), Properties.contentDescription())
        for (name in listOf("alpha", "enabled", "contentDescription")) {
            val m = Properties::class.java.getMethod(name)
            assertTrue("Properties.$name must be @JvmStatic", Modifier.isStatic(m.modifiers))
        }

        // Alpha validates finite [0, 1] and normalizes -0.0f to +0.0f.
        val alpha = Properties.alpha()
        assertEquals(0, alpha.snapshot(-0.0f).toRawBits())
        assertEquals(0.5f, alpha.snapshot(0.5f), 0f)
        assertThrows(IllegalArgumentException::class.java) { alpha.snapshot(Float.NaN); Unit }
        assertThrows(IllegalArgumentException::class.java) { alpha.snapshot(Float.POSITIVE_INFINITY); Unit }
        assertThrows(IllegalArgumentException::class.java) { alpha.snapshot(-0.01f); Unit }
        assertThrows(IllegalArgumentException::class.java) { alpha.snapshot(1.01f); Unit }

        val fakeView = allocateUnsafe(FakeView::class.java) as FakeView
        fakeView.fakeAlpha = -0.0f
        assertEquals(0, alpha.read!!.invoke(fakeView).toRawBits())
        alpha.write(fakeView, 0.25f)
        assertEquals(0.25f, fakeView.fakeAlpha, 0f)

        val enabled = Properties.enabled()
        enabled.write(fakeView, false)
        assertFalse(enabled.read!!.invoke(fakeView))

        val desc = Properties.contentDescription()
        assertNull(desc.snapshot(null))
        assertSame("label", desc.snapshot("label"))
        desc.write(fakeView, "desc")
        assertEquals("desc", desc.read!!.invoke(fakeView))
    }

    @Test
    @Suppress("DEPRECATION")
    fun dpAndSpRejectInvalidDensityBeforeTypedValue() {
        fun contextWithMetrics(density: Float, scaledDensity: Float): Context {
            val dm = allocateUnsafe(DisplayMetrics::class.java) as DisplayMetrics
            dm.density = density
            dm.scaledDensity = scaledDensity
            val res = (allocateUnsafe(FakeResources::class.java) as FakeResources).apply { metrics = dm }
            return (allocateUnsafe(FakeContext::class.java) as FakeContext).apply { fakeResources = res }
        }

        for (bad in listOf(0f, -1f, Float.NaN, Float.POSITIVE_INFINITY)) {
            val ctx = contextWithMetrics(bad, 1f)
            assertThrows(IllegalArgumentException::class.java) { Dp(8f).pixels(ctx) }
            assertThrows(IllegalArgumentException::class.java) { Sp(8f).pixels(ctx) }
            val badScaledCtx = contextWithMetrics(1f, bad)
            assertThrows(IllegalArgumentException::class.java) { Sp(8f).pixels(badScaledCtx) }
        }
    }
}
