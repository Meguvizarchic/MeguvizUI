// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.android

import io.github.jichuo1.meguviz.android.runtime.core.ErrorSink
import io.github.jichuo1.meguviz.android.runtime.core.FrameDriver
import io.github.jichuo1.meguviz.android.runtime.core.FrameScheduler
import io.github.jichuo1.meguviz.android.runtime.core.LifecycleScope
import io.github.jichuo1.meguviz.android.runtime.core.OwnerDispatcher
import io.github.jichuo1.meguviz.android.window.WindowSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

/** Unit contracts for Wave 2/3 Android bridge hardening (FrameRequestSlot, AndroidWindowFrameDriver & @JvmStatic). */
class AndroidBridgeHardeningTest {

    private class EmptyLongSparseArray<E> : android.util.LongSparseArray<E>() {
        override fun size(): Int = 0
        override fun clear() = Unit
    }

    private val ownerDispatcher = object : OwnerDispatcher {
        private val owner = Thread.currentThread()
        override fun isOwnerThread(): Boolean = Thread.currentThread() === owner
        override fun post(callback: Runnable): Boolean = error("unused")
        override fun remove(callback: Runnable) = Unit
    }

    private class FakeClock : OwnerDispatcher, FrameDriver {
        private val owner = Thread.currentThread()
        private var frame: FrameDriver.Callback? = null
        private var nanos = 0L
        var requests = 0
        val errors = mutableListOf<Throwable>()
        override fun isOwnerThread(): Boolean = Thread.currentThread() === owner
        override fun post(callback: Runnable): Boolean = true
        override fun remove(callback: Runnable) = Unit
        override fun request(callback: FrameDriver.Callback): Boolean {
            checkOwner()
            requests++
            frame = callback
            return true
        }
        override fun remove(callback: FrameDriver.Callback) {
            checkOwner()
            if (frame === callback) frame = null
        }
        fun tick() {
            checkOwner()
            val cb = checkNotNull(frame)
            frame = null
            nanos += 16_666_667L
            cb.onFrame(nanos)
        }
        fun hasFrame(): Boolean = frame != null
    }

    private fun createJvmWindowSession(clock: FakeClock, scheduler: FrameScheduler): WindowSession {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val window = unsafeClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, WindowSession::class.java) as WindowSession
        val sink = ErrorSink { clock.errors += it }
        val lifecycle = LifecycleScope(clock, sink)
        lifecycle.setAttached(true)
        lifecycle.setStarted(true)
        lifecycle.setVisible(true)
        fun set(name: String, value: Any?) {
            WindowSession::class.java.getDeclaredField(name).apply { isAccessible = true }.set(window, value)
        }
        set("owner", clock)
        set("scheduler", scheduler)
        set("ownsScheduler", false)
        set("permission", WindowSession.Permission.APPLY_LOCAL)
        set("errorSink", sink)
        set("lifecycle", lifecycle)
        set("views", ArrayList<Any>())
        set("channels", ArrayList<Any>())
        return window
    }

    @Test
    fun combineFailurePromotesFatalAndErrorAndPreventsSelfSuppression() {
        val shared = IllegalStateException("same")
        val sameCombined = FrameRequestSlot.combineFailure(shared, shared)
        assertSame(shared, sameCombined)
        assertEquals(0, sameCombined.suppressed.size)

        val nonFatal = IllegalStateException("non-fatal")
        val assertionError = AssertionError("non-fatal error")
        val promotedError = FrameRequestSlot.combineFailure(nonFatal, assertionError)
        assertSame(assertionError, promotedError)
        assertEquals(1, promotedError.suppressed.size)
        assertSame(nonFatal, promotedError.suppressed[0])

        val fatal = LinkageError("fatal")
        val promotedFatal = FrameRequestSlot.combineFailure(assertionError, fatal)
        assertSame(fatal, promotedFatal)
        assertEquals(1, promotedFatal.suppressed.size)
        assertSame(assertionError, promotedFatal.suppressed[0])
    }

    @Test
    fun frameRequestSlotGuardsGenerationsAndRollbackAndClearsPendingOnCancel() {
        val slot = FrameRequestSlot(ownerDispatcher, "meguviz-android.window")
        val pendingOnCancelField = FrameRequestSlot::class.java.getDeclaredField("pendingOnCancel")
            .apply { isAccessible = true }
        var cancels = 0
        val onCancel = Runnable { cancels++ }

        val g1 = slot.beginRequest { }
        val t1 = slot.createTicket(g1, onCancel)
        assertTrue(slot.hasPending())
        assertSame(onCancel, pendingOnCancelField.get(slot))
        assertNotNull(slot.takePending())
        assertFalse(slot.hasPending())
        assertNull("takePending must clear pendingOnCancel", pendingOnCancelField.get(slot))

        val g2 = slot.beginRequest { }
        val t2 = slot.createTicket(g2, onCancel)
        // Stale ticket from generation 1 must not cancel generation 2.
        t1.cancel()
        assertEquals(0, cancels)
        assertTrue(slot.hasPending())

        t2.cancel()
        assertEquals(1, cancels)
        assertFalse(slot.hasPending())
        assertNull(pendingOnCancelField.get(slot))
        assertNull(slot.takePending())

        val g3 = slot.beginRequest { }
        slot.createTicket(g3, onCancel)
        slot.rollbackRequest(g3)
        assertFalse(slot.hasPending())
        assertNull("rollbackRequest must clear pendingOnCancel", pendingOnCancelField.get(slot))
    }

    @Test
    fun staleDeliveredTicketFromFrame1CannotCancelFrame3OrLaterRequests() {
        val slot = FrameRequestSlot(ownerDispatcher, "meguviz-android.runtime")
        var cancels = 0
        val onCancel = Runnable { cancels++ }

        // Frame 1: retain its ticket without cancelling on Frame 2.
        val g1 = slot.beginRequest { }
        val t1 = slot.createTicket(g1, onCancel)
        assertNotNull(slot.takePending())

        // Frame 2: deliver normally.
        val g2 = slot.beginRequest { }
        val t2 = slot.createTicket(g2, onCancel)
        assertNotSame(t1, t2)
        assertNotNull(slot.takePending())

        // Frame 3: pending — cancelling the retained Frame 1 ticket must be a strict no-op.
        val g3 = slot.beginRequest { }
        val t3 = slot.createTicket(g3, onCancel)
        assertNotSame(t1, t3)
        assertNotSame(t2, t3)
        t1.cancel()
        t2.cancel()
        assertEquals(0, cancels)
        assertTrue(slot.hasPending())
        assertNotNull(slot.takePending())

        // Cancelled, cleared, and rolled-back tickets also stay inert across subsequent frames.
        val gCancelled = slot.beginRequest { }
        val cancelled = slot.createTicket(gCancelled, onCancel)
        cancelled.cancel()
        assertEquals(1, cancels)

        val gCleared = slot.beginRequest { }
        val cleared = slot.createTicket(gCleared, onCancel)
        slot.clear()

        val gRolled = slot.beginRequest { }
        val rolled = slot.createTicket(gRolled, onCancel)
        slot.rollbackRequest(gRolled)

        val gLive = slot.beginRequest { }
        val live = slot.createTicket(gLive, onCancel)
        assertNotSame(cancelled, live)
        assertNotSame(cleared, live)
        assertNotSame(rolled, live)
        t1.cancel()
        cancelled.cancel()
        cleared.cancel()
        rolled.cancel()
        assertEquals(1, cancels)
        assertTrue(slot.hasPending())
        assertNotNull(slot.takePending())
    }

    @Test
    fun androidWindowFrameDriverCascadesWindowCloseCallbackFailureAndGuardsSetAttached() {
        // 1. WindowSession.close() cascades via owned Registration to driver.close() and onClose.
        run {
            val clock = FakeClock()
            val upstream = FrameScheduler(clock, clock, { clock.errors += it }, 64)
            val window = createJvmWindowSession(clock, upstream)
            val driver = AndroidWindowFrameDriver(window, Any(), initiallyAttached = true)
            var closeCallbacks = 0
            driver.onClose { closeCallbacks++ }
            window.close()
            assertTrue(driver.isClosed)
            assertEquals(1, closeCallbacks)
            upstream.close()
        }

        // 2. Callback failure in deliver(tick) immediately closes AndroidWindowFrameDriver and cascades onClose.
        run {
            val clock = FakeClock()
            val upstream = FrameScheduler(clock, clock, { clock.errors += it }, 64)
            val window = createJvmWindowSession(clock, upstream)
            val driver = AndroidWindowFrameDriver(window, Any(), initiallyAttached = true)
            var closeCallbacks = 0
            driver.onClose { closeCallbacks++ }
            driver.requestFrame { error("window consumer boom") }
            clock.tick()
            assertTrue("consumer failure must cascade driver close", driver.isClosed)
            assertEquals(1, closeCallbacks)
            assertEquals(1, clock.errors.size)
            assertEquals("window consumer boom", clock.errors.single().message)
            upstream.close()
        }

        // 3. Upstream FrameScheduler closed before WindowSession: setAttached(true) closes cleanly without throwing.
        run {
            val clock = FakeClock()
            val upstream = FrameScheduler(clock, clock, { clock.errors += it }, 64)
            val window = createJvmWindowSession(clock, upstream)
            val driver = AndroidWindowFrameDriver(window, Any(), initiallyAttached = false)
            var closeCallbacks = 0
            driver.onClose { closeCallbacks++ }
            driver.requestFrame { }
            upstream.close()
            driver.setAttached(true) // must not crash on closed upstream WindowFrameChannel
            assertTrue("replaying against closed upstream channel must close driver", driver.isClosed)
            assertEquals(1, closeCallbacks)
        }

        // 4. Parent lifecycle admissionClosed() blocks setAttached(true) from re-arming.
        run {
            val clock = FakeClock()
            val upstream = FrameScheduler(clock, clock, { clock.errors += it }, 64)
            val window = createJvmWindowSession(clock, upstream)
            val driver = AndroidWindowFrameDriver(window, Any(), initiallyAttached = false)
            driver.requestFrame { }
            // Simulate off-thread requestClose() marking admissionClosed without running owner close() yet.
            val bg = Thread { window.requestClose() }
            bg.start()
            bg.join(5_000)
            assertTrue(window.lifecycle().admissionClosed())
            driver.setAttached(true)
            assertFalse("setAttached(true) must not request a frame once admissionClosed", clock.hasFrame())
            driver.close()
            upstream.close()
        }
    }

    @Test
    fun windowFrameDriverAndOpenFrameDriverFactoriesArePubliclyAccessibleAndJvmStatic() {
        val driverClass = AndroidWindowFrameDriver::class.java
        assertTrue(Modifier.isPublic(driverClass.modifiers))
        assertNotNull(driverClass.getMethod("isClosed"))
        assertNotNull(driverClass.getMethod("onClose", Function0::class.java))
        assertNotNull(driverClass.getMethod("setAttached", Boolean::class.javaPrimitiveType))

        val bindingClass = AndroidUiBinding::class.java
        val staticOpen = bindingClass.getMethod("open", WindowSession::class.java, android.view.View::class.java)
        assertTrue(Modifier.isStatic(staticOpen.modifiers))
        val staticFrameView = bindingClass.getMethod("openFrameDriver", WindowSession::class.java, android.view.View::class.java)
        assertTrue(Modifier.isStatic(staticFrameView.modifiers))
        val staticFrameId = bindingClass.getMethod(
            "openFrameDriver",
            WindowSession::class.java,
            Any::class.java,
            Boolean::class.javaPrimitiveType,
        )
        assertTrue(Modifier.isStatic(staticFrameId.modifiers))

        val companionClass = AndroidUiBinding.Companion::class.java
        assertNotNull(companionClass.getMethod("openFrameDriver", WindowSession::class.java, android.view.View::class.java))
        assertNotNull(
            companionClass.getMethod(
                "openFrameDriver",
                WindowSession::class.java,
                Any::class.java,
                Boolean::class.javaPrimitiveType,
            ),
        )
    }

    @Test
    fun androidUiBindingAttachGuardSkipsReattachWhenWindowAdmissionClosed() {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)

        val clock = FakeClock()
        val upstream = FrameScheduler(clock, clock, { clock.errors += it }, 64)
        val window = createJvmWindowSession(clock, upstream)
        val driver = AndroidWindowFrameDriver(window, Any(), initiallyAttached = false)
        val context = allocate.invoke(unsafe, android.content.ContextWrapper::class.java) as android.content.Context
        val view = allocate.invoke(unsafe, android.view.View::class.java) as android.view.View
        val scope = allocate.invoke(unsafe, io.github.jichuo1.meguviz.android.window.ViewScope::class.java)
        io.github.jichuo1.meguviz.android.window.ViewScope::class.java.getDeclaredField("owner")
            .apply { isAccessible = true }.set(scope, clock)

        val uiCtor = io.github.jichuo1.meguviz.ui.UiSession::class.java.getDeclaredConstructor(
            io.github.jichuo1.meguviz.ui.CreationEnvironment::class.java,
            io.github.jichuo1.meguviz.ui.scheduler.UiFrameDriver::class.java,
            Thread::class.java,
            io.github.jichuo1.meguviz.ui.scheduler.OwnerThreadDispatcher::class.java,
        ).apply { isAccessible = true }
        val ui = uiCtor.newInstance(
            io.github.jichuo1.meguviz.ui.CreationEnvironment(context),
            driver,
            Thread.currentThread(),
            io.github.jichuo1.meguviz.ui.scheduler.OwnerThreadDispatcher { true },
        )
        val fakeNodes = allocate.invoke(unsafe, EmptyLongSparseArray::class.java) as android.util.LongSparseArray<*>
        io.github.jichuo1.meguviz.ui.UiSession::class.java.getDeclaredField("nodes")
            .apply { isAccessible = true }.set(ui, fakeNodes)
        val bindingCtor = AndroidUiBinding::class.java.getDeclaredConstructor(
            io.github.jichuo1.meguviz.ui.UiSession::class.java,
            android.view.View::class.java,
            io.github.jichuo1.meguviz.android.window.ViewScope::class.java,
            AndroidWindowFrameDriver::class.java,
            LifecycleScope::class.java,
        ).apply { isAccessible = true }
        val binding = bindingCtor.newInstance(ui, view, scope, driver, window.lifecycle())
        try {
            ui.detach()
            assertEquals(io.github.jichuo1.meguviz.ui.SessionState.DETACHED, ui.state)

            val bg = Thread { window.requestClose() }
            bg.start()
            bg.join(5_000)
            assertTrue(window.lifecycle().admissionClosed())

            val attachment = AndroidUiBinding::class.java.getDeclaredField("attachment")
                .apply { isAccessible = true }.get(binding) as android.view.View.OnAttachStateChangeListener
            attachment.onViewAttachedToWindow(view)

            assertEquals("admissionClosed must block reattach on late attach callback", io.github.jichuo1.meguviz.ui.SessionState.DETACHED, ui.state)
            assertFalse("admissionClosed must not request an upstream frame", clock.hasFrame())
        } finally {
            ui.close()
            driver.close()
            upstream.close()
        }
    }

    @Test
    fun androidWindowFrameDriverDeliverReportsZeroWhenUiSchedulerSkipsZeroBudgetFrameAndOneWhenAdvanced() {
        val clock = FakeClock()
        val upstream = FrameScheduler(clock, clock, { clock.errors += it }, 64)
        val window = createJvmWindowSession(clock, upstream)
        val driver = AndroidWindowFrameDriver(window, Any(), initiallyAttached = true)
        val now = 10_000_000L
        val scheduler = io.github.jichuo1.meguviz.ui.scheduler.UiScheduler(
            driver,
            clock::checkOwner,
            16,
            16,
            16,
            2_000_000L,
            { now },
        )
        val tickCtor = io.github.jichuo1.meguviz.android.runtime.core.FrameTick::class.java.getDeclaredConstructor(
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            Long::class.javaObjectType,
            Long::class.javaObjectType,
        ).apply { isAccessible = true }
        val deliverMethod = AndroidWindowFrameDriver::class.java.getDeclaredMethod(
            "deliver",
            io.github.jichuo1.meguviz.android.runtime.core.FrameTick::class.java,
        ).apply { isAccessible = true }

        val ran = mutableListOf<Int>()
        scheduler.submitCommand { ran += 1 }
        // Remaining 500us <= 1ms reserved tail -> scheduler skips, deliver() must return 0.
        val tightTick = tickCtor.newInstance(1L, now, now + 500_000L, null)
        assertEquals(0, deliverMethod.invoke(driver, tightTick))
        assertTrue(ran.isEmpty())

        // Remaining 3ms -> scheduler executes command, deliver() must return 1.
        val roomyTick = tickCtor.newInstance(2L, now, now + 3_000_000L, null)
        assertEquals(1, deliverMethod.invoke(driver, roomyTick))
        assertEquals(listOf(1), ran)

        scheduler.close()
        driver.close()
        upstream.close()
    }

    @Test
    fun androidFrameDriverDeliverReportsZeroOnZeroBudgetSkipAndOneWhenWorkAdvances() {
        val clock = FakeClock()
        val upstream = FrameScheduler(clock, clock, { clock.errors += it }, 64)
        val driver = AndroidFrameDriver(clock, upstream, Any())
        val now = 20_000_000L
        val scheduler = io.github.jichuo1.meguviz.ui.scheduler.UiScheduler(
            driver,
            clock::checkOwner,
            16,
            16,
            16,
            2_000_000L,
            { now },
        )
        val tickCtor = io.github.jichuo1.meguviz.android.runtime.core.FrameTick::class.java.getDeclaredConstructor(
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            Long::class.javaObjectType,
            Long::class.javaObjectType,
        ).apply { isAccessible = true }
        val deliverMethod = AndroidFrameDriver::class.java.getDeclaredMethod(
            "deliver",
            io.github.jichuo1.meguviz.android.runtime.core.FrameTick::class.java,
        ).apply { isAccessible = true }

        val ran = mutableListOf<Int>()
        scheduler.submitCommand { ran += 1 }
        val tightTick = tickCtor.newInstance(1L, now, now + 500_000L, null)
        assertEquals(0, deliverMethod.invoke(driver, tightTick))
        assertTrue(ran.isEmpty())

        val roomyTick = tickCtor.newInstance(2L, now, now + 3_000_000L, null)
        assertEquals(1, deliverMethod.invoke(driver, roomyTick))
        assertEquals(listOf(1), ran)

        scheduler.close()
        driver.close()
        upstream.close()
    }
}
