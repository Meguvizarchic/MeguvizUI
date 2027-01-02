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

    @Test
    fun textColorComparisonAllowedChecksNonNullAndNonStatefulTextColors() {
        val spec = Properties.textColor()
        val view = allocateUnsafe(FakeTextView::class.java) as FakeTextView

        // Unlike default comparisonAllowed (e.g. visibility, which unconditionally returns true),
        // TEXT_COLOR must actually query view.textColors (which hits the Android stub on pure JVM).
        assertTrue(Properties.visibility().comparisonAllowed(view))
        assertThrows(RuntimeException::class.java) {
            spec.comparisonAllowed(view)
            Unit
        }

        // Verify the compiled TEXT_COLOR comparisonAllowed lambda checks getTextColors() != null
        // and !ColorStateList.isStateful() in bytecode.
        val stream = Properties::class.java.getResourceAsStream("Properties.class")
            ?: throw AssertionError("Properties.class resource missing")
        val verified = stream.use { input ->
            val data = java.io.DataInputStream(input)
            assertEquals(0xCAFEBABE.toInt(), data.readInt())
            data.readUnsignedShort() // minor
            data.readUnsignedShort() // major
            val cpCount = data.readUnsignedShort()
            val utf8 = HashMap<Int, String>()
            val classNameIndex = HashMap<Int, Int>()
            val nameAndType = HashMap<Int, Pair<Int, Int>>()
            val methodRef = HashMap<Int, Pair<Int, Int>>()
            var idx = 1
            while (idx < cpCount) {
                when (val tag = data.readUnsignedByte()) {
                    1 -> utf8[idx] = data.readUTF()
                    3, 4 -> data.skipBytes(4)
                    5, 6 -> { data.skipBytes(8); idx++ }
                    7 -> classNameIndex[idx] = data.readUnsignedShort()
                    8, 16, 19, 20 -> data.skipBytes(2)
                    9 -> data.skipBytes(4)
                    10, 11 -> methodRef[idx] = data.readUnsignedShort() to data.readUnsignedShort()
                    12 -> nameAndType[idx] = data.readUnsignedShort() to data.readUnsignedShort()
                    15 -> data.skipBytes(3)
                    17, 18 -> data.skipBytes(4)
                    else -> error("Unsupported constant pool tag $tag")
                }
                idx++
            }
            data.skipBytes(6) // access, this, super
            data.skipBytes(data.readUnsignedShort() * 2) // interfaces
            val fields = data.readUnsignedShort()
            repeat(fields) {
                data.skipBytes(6)
                repeat(data.readUnsignedShort()) { data.skipBytes(2); data.skipBytes(data.readInt()) }
            }
            var foundGuard = false
            val methods = data.readUnsignedShort()
            repeat(methods) {
                data.skipBytes(2) // access
                val name = utf8[data.readUnsignedShort()] ?: ""
                val desc = utf8[data.readUnsignedShort()] ?: ""
                val attrs = data.readUnsignedShort()
                repeat(attrs) {
                    val attrName = utf8[data.readUnsignedShort()] ?: ""
                    val attrLen = data.readInt()
                    if (attrName == "Code" && name.contains("TEXT_COLOR") && desc == "(Landroid/widget/TextView;)Z") {
                        val bytes = ByteArray(attrLen)
                        data.readFully(bytes)
                        val codeIn = java.io.DataInputStream(bytes.inputStream())
                        codeIn.skipBytes(4) // max_stack, max_locals
                        val codeLen = codeIn.readInt()
                        val code = ByteArray(codeLen)
                        codeIn.readFully(code)
                        var calledGetTextColors = false
                        var calledIsStateful = false
                        var hasNullBranch = false
                        var i = 0
                        while (i < code.size) {
                            val op = code[i].toInt() and 0xFF
                            if (op == 0xC6 || op == 0xC7) hasNullBranch = true // ifnull / ifnonnull
                            if (op == 0xB6 && i + 2 < code.size) { // invokevirtual
                                val cpIdx = ((code[i + 1].toInt() and 0xFF) shl 8) or (code[i + 2].toInt() and 0xFF)
                                val ref = methodRef[cpIdx]
                                if (ref != null) {
                                    val owner = classNameIndex[ref.first]?.let { utf8[it] }
                                    val nt = nameAndType[ref.second]
                                    val mName = nt?.first?.let { utf8[it] }
                                    if (owner == "android/widget/TextView" && mName == "getTextColors") {
                                        calledGetTextColors = true
                                    }
                                    if (owner == "android/content/res/ColorStateList" && mName == "isStateful") {
                                        calledIsStateful = true
                                    }
                                }
                            }
                            i++
                        }
                        if (calledGetTextColors && calledIsStateful && hasNullBranch) foundGuard = true
                    } else {
                        data.skipBytes(attrLen)
                    }
                }
            }
            foundGuard
        }
        assertTrue("TEXT_COLOR comparisonAllowed must guard on view.textColors != null && !isStateful", verified)
    }

    @Test
    fun activityDestroyHookLightPausesOnStopAndResumesOnStartWithoutDetachOrOverwritingHostPause() {
        val hookClass = Class.forName("io.github.jichuo1.meguviz.ui.widgets.ActivityDestroyHook")
        val hookCtor = hookClass.getDeclaredConstructor(Activity::class.java, UiScope::class.java)
            .apply { isAccessible = true }
        val onStopped = hookClass.getMethod("onActivityStopped", Activity::class.java)
        val onStarted = hookClass.getMethod("onActivityStarted", Activity::class.java)
        val onDestroyed = hookClass.getMethod("onActivityDestroyed", Activity::class.java)

        val activity = allocateUnsafe(FakeActivity::class.java) as FakeActivity
        val otherActivity = allocateUnsafe(FakeActivity::class.java) as FakeActivity
        val session = newSession(activity)
        val scope = UiScope(session, allocateUnsafe(FakeFrameLayout::class.java) as FrameLayout)
        val hook = hookCtor.newInstance(activity, scope)

        try {
            // Queue pending work before stop so we verify light pause does not clear pending work or detach.
            session.scheduler.submitState("slot") {}
            assertEquals(1, session.scheduler.pendingStateCount)

            // Unrelated activity callbacks are ignored.
            onStopped.invoke(hook, otherActivity)
            assertEquals(SessionState.ACTIVE, session.state)
            assertEquals(io.github.jichuo1.meguviz.ui.scheduler.SchedulerState.ACTIVE, session.scheduler.state)

            // Stop performs lossless light pause: session stays ACTIVE, scheduler becomes PAUSED, pending kept.
            onStopped.invoke(hook, activity)
            assertEquals(SessionState.ACTIVE, session.state)
            assertEquals(io.github.jichuo1.meguviz.ui.scheduler.SchedulerState.PAUSED, session.scheduler.state)
            assertEquals(1, session.scheduler.pendingStateCount)

            // Start restores the scheduler paused by lifecycle.
            onStarted.invoke(hook, activity)
            assertEquals(SessionState.ACTIVE, session.state)
            assertEquals(io.github.jichuo1.meguviz.ui.scheduler.SchedulerState.ACTIVE, session.scheduler.state)
            assertEquals(1, session.scheduler.pendingStateCount)

            // Explicit host pause before onActivityStopped must NOT be overwritten by onActivityStarted.
            session.scheduler.pause(clearPending = false)
            assertEquals(io.github.jichuo1.meguviz.ui.scheduler.SchedulerState.PAUSED, session.scheduler.state)
            onStopped.invoke(hook, activity)
            onStarted.invoke(hook, activity)
            assertEquals(
                "onActivityStarted must not resume a scheduler explicitly paused by the host",
                io.github.jichuo1.meguviz.ui.scheduler.SchedulerState.PAUSED,
                session.scheduler.state,
            )

            // Recover host pause, then detach while stopped: onActivityStarted must not resume detached session.
            session.scheduler.resume()
            onStopped.invoke(hook, activity)
            assertEquals(io.github.jichuo1.meguviz.ui.scheduler.SchedulerState.PAUSED, session.scheduler.state)
            session.detach()
            onStarted.invoke(hook, activity)
            assertEquals(SessionState.DETACHED, session.state)
            assertEquals(io.github.jichuo1.meguviz.ui.scheduler.SchedulerState.PAUSED, session.scheduler.state)

            onDestroyed.invoke(hook, activity)
            assertEquals(SessionState.DISPOSED, session.state)
        } finally {
            session.close()
        }
    }

    private class FakeTagFrameLayout(context: Context) : FrameLayout(context) {
        var tags: MutableMap<Int, Any?>? = null
        override fun setTag(key: Int, tag: Any?) {
            val map = tags ?: HashMap<Int, Any?>().also { tags = it }
            if (tag == null) map.remove(key) else map[key] = tag
        }

        override fun getTag(key: Int): Any? = tags?.get(key)
    }

    private fun setupApi29AnchoredScope(
        hookCtor: java.lang.reflect.Constructor<*>,
        retainForActivity: java.lang.reflect.Method,
        unregister: java.lang.reflect.Method,
        openedMap: MutableMap<Activity, WeakReference<UiScope>>,
        activity: Activity,
    ): Triple<Any, WeakReference<UiScope>, WeakReference<UiSession>> {
        val session = newSession(activity)
        val scope = UiScope(session, allocateUnsafe(FakeFrameLayout::class.java) as FrameLayout)
        val hook = hookCtor.newInstance(activity, scope)
        retainForActivity.invoke(hook, scope)
        session.onClose { unregister.invoke(hook) }
        openedMap[activity] = WeakReference(scope)
        return Triple(hook, WeakReference(scope), WeakReference(session))
    }

    private fun setupApi27RootAnchoredScope(
        hookCtor: java.lang.reflect.Constructor<*>,
        retainOnRoot: java.lang.reflect.Method,
        unregister: java.lang.reflect.Method,
        openedMap: MutableMap<Activity, WeakReference<UiScope>>,
        activity: Activity,
    ): Pair<Any, Pair<FrameLayout, Pair<WeakReference<UiScope>, WeakReference<UiSession>>>> {
        val session = newSession(activity)
        val root = allocateUnsafe(FakeTagFrameLayout::class.java) as FakeTagFrameLayout
        val scope = UiScope(session, root)
        val hook = hookCtor.newInstance(activity, scope)
        retainOnRoot.invoke(hook, scope)
        session.onClose { unregister.invoke(hook) }
        openedMap[activity] = WeakReference(scope)
        return hook to (root to (WeakReference(scope) to WeakReference(session)))
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun activityDestroyHookAnchorsScopeWithoutLocalSessionRefOnApi29AndApi27WithoutLeaking() {
        val hookClass = Class.forName("io.github.jichuo1.meguviz.ui.widgets.ActivityDestroyHook")
        val hookCtor = hookClass.getDeclaredConstructor(Activity::class.java, UiScope::class.java)
            .apply { isAccessible = true }
        val retainForActivity = hookClass.getDeclaredMethod("retainForActivity", UiScope::class.java)
            .apply { isAccessible = true }
        val retainOnRoot = hookClass.getDeclaredMethod("retainOnRoot", UiScope::class.java)
            .apply { isAccessible = true }
        val retainedScopeField = hookClass.getDeclaredField("retainedScope").apply { isAccessible = true }
        val onDestroyed = hookClass.getMethod("onActivityDestroyed", Activity::class.java)
        val unregister = hookClass.getDeclaredMethod("unregister").apply { isAccessible = true }

        val openedClass = Class.forName("io.github.jichuo1.meguviz.ui.widgets.OpenedScopes")
        val openedInstance = openedClass.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
        val openedMap = openedClass.getDeclaredMethod("getMap").apply { isAccessible = true }
            .invoke(openedInstance) as MutableMap<Activity, WeakReference<UiScope>>

        // API 29+: no strong local UiScope OR UiSession reference; hook strongly anchors scope while Activity lives.
        run {
            val activity = allocateUnsafe(FakeActivity::class.java) as FakeActivity
            val (hook, scopeWeak, sessionWeak) = setupApi29AnchoredScope(
                hookCtor, retainForActivity, unregister, openedMap, activity,
            )
            repeat(6) {
                System.gc()
                Thread.sleep(10)
            }
            assertNotNull("API 29+ Activity-anchored hook must keep UiScope alive without local session ref", scopeWeak.get())
            assertNotNull("API 29+ Activity-anchored hook must keep UiSession alive without local session ref", sessionWeak.get())
            assertSame(scopeWeak.get(), openedMap[activity]?.get())

            onDestroyed.invoke(hook, activity)
            assertNull("retainedScope must be nulled on destroy", retainedScopeField.get(hook))
            assertNull(openedMap[activity])
            assertTrue("UiScope must be GC-collectible after onActivityDestroyed", forceGcUntil { scopeWeak.get() == null })
            assertTrue("UiSession must be GC-collectible after onActivityDestroyed", forceGcUntil { sessionWeak.get() == null })
        }

        // API 27-28: Application-held hook keeps NO strong Activity/Scope ref; root view tag keeps scope alive.
        run {
            val activity = allocateUnsafe(FakeActivity::class.java) as FakeActivity
            val (hook, rest) = setupApi27RootAnchoredScope(
                hookCtor, retainOnRoot, unregister, openedMap, activity,
            )
            val (root, refs) = rest
            val (scopeWeak, sessionWeak) = refs
            assertNull("API 27-28 hook must never hold strong retainedScope on Application", retainedScopeField.get(hook))
            repeat(6) {
                System.gc()
                Thread.sleep(10)
            }
            assertNotNull("API 27-28 root tag must keep UiScope alive without local session ref", scopeWeak.get())
            assertNotNull("API 27-28 root tag must keep UiSession alive without local session ref", sessionWeak.get())
            assertNotNull(root.getTag(R.id.meguviz_ui_scope_anchor))

            onDestroyed.invoke(hook, activity)
            assertNull("root tag anchor must be cleared on destroy", root.getTag(R.id.meguviz_ui_scope_anchor))
            assertNull(openedMap[activity])
            assertTrue("UiScope must be GC-collectible after destroy clears root tag", forceGcUntil { scopeWeak.get() == null })
            assertTrue("UiSession must be GC-collectible after destroy clears root tag", forceGcUntil { sessionWeak.get() == null })
        }

        // API 27-28: hook held by Application does not pin a GC'd Activity.
        run {
            fun createWithWeakActivity(): Pair<Any, Pair<FrameLayout, WeakReference<Activity>>> {
                val transientActivity = allocateUnsafe(FakeActivity::class.java) as FakeActivity
                val (hook, rest) = setupApi27RootAnchoredScope(
                    hookCtor, retainOnRoot, unregister, openedMap, transientActivity,
                )
                return hook to (rest.first to WeakReference(transientActivity))
            }
            val (hook, pair) = createWithWeakActivity()
            val (root, activityWeak) = pair
            // Drop root's scope anchor via explicit close and verify Activity is collectible while hook lives.
            (root.getTag(R.id.meguviz_ui_scope_anchor) as UiScope).close()
            assertNull(root.getTag(R.id.meguviz_ui_scope_anchor))
            assertTrue("Application-held hook must not retain Activity", forceGcUntil { activityWeak.get() == null })
            assertNotNull(hook)
        }
    }
}
