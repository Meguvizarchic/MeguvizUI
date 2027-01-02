// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.lumen

import android.graphics.Canvas
import android.view.View
import com.lumen.coacervation.engine.host.LumenContentSource
import com.lumen.coacervation.engine.host.LumenMaterialLegibility
import com.lumen.coacervation.engine.host.LumenPrismOptions
import com.lumen.coacervation.engine.host.LumenSurfaceEnhancements
import com.lumen.coacervation.engine.host.LumenSurfaceOptions
import com.lumen.coacervation.engine.host.LumenSurfaceSession
import com.lumen.coacervation.engine.model.LumenPalette
import io.github.jichuo1.meguviz.ui.UiSession
import io.github.jichuo1.meguviz.ui.ViewRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-JVM contracts for ui-lumen-bridge 1.6.6 APIs, legacy ABI preservation, and failure handling. */
class LumenUiBridgeContractTest {

    @Test
    fun legacyAndAdditiveOverloadsExistWithoutBreakingExistingDescriptors() {
        val bridge = LumenUiBridge::class.java
        // Legacy 1.0.0/1.2.0 constructors & bind(ref, options, source: View? = null)
        assertNotNull(bridge.getConstructor(UiSession::class.java, LumenSurfaceSession::class.java, Boolean::class.javaPrimitiveType))
        assertNotNull(bridge.getMethod("bind", ViewRef::class.java, LumenSurfaceOptions::class.java, View::class.java))
        assertNotNull(bridge.getMethod("pause"))
        assertNotNull(bridge.getMethod("resume"))
        assertNotNull(bridge.getMethod("close"))

        // Additive 1.6.6 overloads: View + Enhancements, LumenContentSource, LumenContentSource + Enhancements, PrismGlass
        assertNotNull(
            bridge.getMethod(
                "bind",
                ViewRef::class.java,
                LumenSurfaceOptions::class.java,
                View::class.java,
                LumenSurfaceEnhancements::class.java,
            ),
        )
        assertNotNull(
            bridge.getMethod(
                "bindSource",
                ViewRef::class.java,
                LumenSurfaceOptions::class.java,
                LumenContentSource::class.java,
            ),
        )
        assertNotNull(
            bridge.getMethod(
                "bindSource",
                ViewRef::class.java,
                LumenSurfaceOptions::class.java,
                LumenContentSource::class.java,
                LumenSurfaceEnhancements::class.java,
            ),
        )
        assertNotNull(
            bridge.getMethod(
                "bindPrism",
                ViewRef::class.java,
                LumenPalette::class.java,
                LumenPrismOptions::class.java,
                View::class.java,
            ),
        )

        // SurfaceRegistration legacy + additive controls
        val surfaceReg = SurfaceRegistration::class.java
        assertNotNull(surfaceReg.getMethod("isClosed"))
        assertNotNull(surfaceReg.getMethod("update", LumenSurfaceOptions::class.java))
        assertNotNull(surfaceReg.getMethod("updateEnhancements", LumenSurfaceEnhancements::class.java))
        assertNotNull(surfaceReg.getMethod("setQualityPressure", Float::class.javaPrimitiveType))
        assertNotNull(surfaceReg.getMethod("notifyPositionChanged"))
        assertNotNull(surfaceReg.getMethod("close"))

        // PrismRegistration controls
        val prismReg = PrismRegistration::class.java
        assertNotNull(prismReg.getMethod("isClosed"))
        assertNotNull(prismReg.getMethod("update", LumenPrismOptions::class.java))
        assertNotNull(prismReg.getMethod("updatePalette", LumenPalette::class.java))
        assertNotNull(prismReg.getMethod("notifyPositionChanged"))
        assertNotNull(prismReg.getMethod("setMaterialOpacity", Float::class.javaPrimitiveType))
        assertNotNull(prismReg.getMethod("setMaterialOpacity", Float::class.javaPrimitiveType, LumenMaterialLegibility::class.java))
        assertNotNull(prismReg.getMethod("diagnostics"))
        assertNotNull(prismReg.getMethod("close"))
    }

    @Test
    fun kotlinCallSitesCompileUnambiguouslyForAllBindOverloads() {
        // Compile-time overload resolution contract (never executed on host JVM without Android Looper).
        @Suppress("UNUSED_VARIABLE")
        val checkResolution: (
            LumenUiBridge,
            ViewRef<View>,
            LumenSurfaceOptions,
            View?,
            LumenContentSource,
            LumenSurfaceEnhancements,
            LumenPalette,
            LumenPrismOptions,
        ) -> Unit = { bridge, ref, options, view, contentSource, enhancements, palette, prismOptions ->
            val r0: SurfaceRegistration = bridge.bind(ref, options)
            val r1: SurfaceRegistration = bridge.bind(ref, options, null)
            val r2: SurfaceRegistration = bridge.bind(ref, options, view)
            val r3: SurfaceRegistration = bridge.bind(ref, options, view, enhancements)
            val r4: SurfaceRegistration = bridge.bind(ref, options, contentSource)
            val r5: SurfaceRegistration = bridge.bind(ref, options, contentSource, enhancements)
            val p0: PrismRegistration = bridge.bindPrism(ref, palette)
            val p1: PrismRegistration = bridge.bindPrism(ref, palette, prismOptions, view)
            r0.updateEnhancements(enhancements)
            r1.setQualityPressure(0.5f)
            r2.notifyPositionChanged()
            r3.close(); r4.close(); r5.close()
            p0.update(prismOptions)
            p1.updatePalette(palette)
        }
        assertNotNull(checkResolution)
        assertNotNull(LumenSurfaceEnhancements.DEFAULT)
        assertNotNull(LumenPrismOptions())
        val source = object : LumenContentSource {
            override val coordinateView: View get() = error("unused")
            override fun drawContent(canvas: Canvas) = Unit
        }
        assertFalse(source.excludesSurfaces)
    }

    @Test
    fun backgroundPropertiesAndFailureCombiningPromoteFatalAndPreventSelfSuppression() {
        assertEquals(setOf("background"), LumenBridgeSupport.BACKGROUND_PROPERTIES)
        assertTrue(LumenBridgeSupport.isFatal(LinkageError("link")))
        assertTrue(LumenBridgeSupport.isFatal(OutOfMemoryError("oom")))
        assertFalse(LumenBridgeSupport.isFatal(IllegalStateException("non-fatal")))

        val shared = IllegalStateException("same")
        val sameCombined = LumenBridgeSupport.combineFailure(shared, shared)
        assertSame(shared, sameCombined)
        assertEquals(0, sameCombined.suppressed.size)

        val nonFatal = IllegalStateException("first")
        val fatal = LinkageError("fatal")
        val promoted = LumenBridgeSupport.combineFailure(nonFatal, fatal)
        assertSame(fatal, promoted)
        assertEquals(1, promoted.suppressed.size)
        assertSame(nonFatal, promoted.suppressed[0])

        val secondNonFatal = IllegalArgumentException("second")
        val keptFirst = LumenBridgeSupport.combineFailure(nonFatal, secondNonFatal)
        assertSame(nonFatal, keptFirst)
    }

    @Test
    fun rollbackAndManagedCloseRunInDeterministicOrderAndCollectFailures() {
        // Rollback preserves primary failure, closes resource, and promotes Fatal Error if thrown during rollback.
        val order = mutableListOf<String>()
        val primary = IllegalStateException("bind failed")
        val rollbackNormal = LumenBridgeSupport.rollbackCloseable(primary, AutoCloseable { order += "lease" })
        assertSame(primary, rollbackNormal)
        assertEquals(listOf("lease"), order)

        val fatalRollback = LinkageError("fatal lease close")
        val promotedRollback = LumenBridgeSupport.rollbackCloseable(primary, AutoCloseable { throw fatalRollback })
        assertSame(fatalRollback, promotedRollback)
        assertSame(primary, promotedRollback.suppressed[0])

        // closeRegistrationParts runs target -> lease -> onClosed even when earlier steps throw.
        order.clear()
        val firstErr = IllegalStateException("target")
        val secondErr = IllegalArgumentException("lease")
        val marker = Any()
        var receivedMarker: Any? = null
        val regFailure = LumenBridgeSupport.closeRegistrationParts(
            AutoCloseable { order += "target"; throw firstErr },
            AutoCloseable { order += "lease"; throw secondErr },
            { reg: Any -> receivedMarker = reg; order += "callback" },
            marker,
        )
        assertSame(marker, receivedMarker)
        assertEquals(listOf("target", "lease", "callback"), order)
        assertSame(firstErr, regFailure)
        assertEquals(1, firstErr.suppressed.size)
        assertSame(secondErr, firstErr.suppressed[0])
        assertTrue(
            "unused 3-arg closeRegistrationParts(AutoCloseable, AutoCloseable, Runnable) must be removed",
            LumenBridgeSupport::class.java.declaredMethods.none {
                it.name == "closeRegistrationParts" && it.parameterCount == 3
            },
        )

        // closeAllReversed tears down registrations LIFO before closing the owned session.
        order.clear()
        val closeAllResult = LumenBridgeSupport.closeAllReversed(
            listOf(
                AutoCloseable { order += "reg-0" },
                AutoCloseable { order += "reg-1" },
                AutoCloseable { order += "prism-2" },
            ),
            AutoCloseable { order += "session" },
        )
        assertNull(closeAllResult)
        assertEquals(listOf("prism-2", "reg-1", "reg-0", "session"), order)
    }

    private class FakeLongSparseArray<E> : android.util.LongSparseArray<E>() {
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

    @Suppress("UNCHECKED_CAST")
    private fun newJvmSessionAndRef(): Pair<UiSession, ViewRef<View>> {
        val context = allocateUnsafe(android.content.ContextWrapper::class.java) as android.content.Context
        val driver = object : io.github.jichuo1.meguviz.ui.scheduler.UiFrameDriver {
            override val owner = "test.lumen"
            override fun requestFrame(callback: (io.github.jichuo1.meguviz.ui.scheduler.FrameBudget) -> Unit) =
                io.github.jichuo1.meguviz.ui.scheduler.FrameTicket {}
        }
        val ctor = UiSession::class.java.getDeclaredConstructor(
            io.github.jichuo1.meguviz.ui.CreationEnvironment::class.java,
            io.github.jichuo1.meguviz.ui.scheduler.UiFrameDriver::class.java,
            Thread::class.java,
            io.github.jichuo1.meguviz.ui.scheduler.OwnerThreadDispatcher::class.java,
        ).apply { isAccessible = true }
        val session = ctor.newInstance(
            io.github.jichuo1.meguviz.ui.CreationEnvironment(context),
            driver,
            Thread.currentThread(),
            io.github.jichuo1.meguviz.ui.scheduler.OwnerThreadDispatcher { true },
        )
        val fakeNodes = allocateUnsafe(FakeLongSparseArray::class.java) as FakeLongSparseArray<*>
        FakeLongSparseArray::class.java.getDeclaredField("map").apply { isAccessible = true }
            .set(fakeNodes, LinkedHashMap<Long, Any>())
        UiSession::class.java.getDeclaredField("nodes").apply { isAccessible = true }.set(session, fakeNodes)
        val fakeView = allocateUnsafe(View::class.java) as View
        val registerMethod = UiSession::class.java.declaredMethods
            .first { it.name.startsWith("register") && it.parameterCount == 5 }
            .apply { isAccessible = true }
        val ref = registerMethod.invoke(
            session,
            fakeView,
            null,
            "glass",
            io.github.jichuo1.meguviz.ui.ComponentType("test.view", View::class.java),
            io.github.jichuo1.meguviz.ui.NativeOwnership.BORROWED,
        ) as ViewRef<View>
        return session to ref
    }

    @Test
    fun prismRegistrationReleasesBackgroundPropertyWhenUnderlyingPrismClosesFirst() {
        val (session, ref) = newJvmSessionAndRef()
        val prismClosedField = com.lumen.coacervation.engine.host.LumenPrismGlass::class.java
            .getDeclaredField("closed")
            .apply { isAccessible = true }
        try {
            // Case 1: observing isClosed after underlying LumenPrismGlass closed releases "background" slot immediately.
            val fakePrism1 = allocateUnsafe(com.lumen.coacervation.engine.host.LumenPrismGlass::class.java)
                as com.lumen.coacervation.engine.host.LumenPrismGlass
            prismClosedField.setBoolean(fakePrism1, false)
            val lease1 = session.reserveProperties(ref, setOf("background"))
            var onClosedCount1 = 0
            val reg1 = PrismRegistration(session, fakePrism1, lease1) { onClosedCount1++ }
            val opts = LumenPrismOptions()
            val palette = LumenPalette(1, 2, 3, 4, 5, 6, 7, 8, 9)
            reg1.seedInitialState(opts, palette)

            assertFalse(reg1.isClosed)
            // Equality short-circuit avoids calling underlying native update()/updatePalette().
            reg1.update(opts)
            reg1.updatePalette(palette)
            org.junit.Assert.assertThrows(IllegalStateException::class.java) {
                session.reserveProperties(ref, setOf("background"))
            }

            // Underlying prism closes independently (e.g. borrowed LumenSurfaceSession closed first).
            prismClosedField.setBoolean(fakePrism1, true)
            assertTrue(reg1.isClosed)
            assertEquals("observing isClosed must invoke bridge removal callback", 1, onClosedCount1)
            // "background" slot is now released and immediately re-reservable!
            val reacquired = session.reserveProperties(ref, setOf("background"))
            reacquired.close()

            // Case 2: calling update() after underlying prism closed also releases "background" and throws ISE.
            val fakePrism2 = allocateUnsafe(com.lumen.coacervation.engine.host.LumenPrismGlass::class.java)
                as com.lumen.coacervation.engine.host.LumenPrismGlass
            prismClosedField.setBoolean(fakePrism2, false)
            val lease2 = session.reserveProperties(ref, setOf("background"))
            var onClosedCount2 = 0
            val reg2 = PrismRegistration(session, fakePrism2, lease2) { onClosedCount2++ }
            prismClosedField.setBoolean(fakePrism2, true)
            org.junit.Assert.assertThrows(IllegalStateException::class.java) { reg2.update(opts) }
            assertEquals(1, onClosedCount2)
            session.reserveProperties(ref, setOf("background")).close()

            // Case 3: SurfaceRegistration observing !isBound via isClosed, update (even equal opts),
            // updateEnhancements (even equal enhancements), setQualityPressure, and notifyPositionChanged
            // releases the "background" lease immediately instead of leaking the slot.
            val bindingSessionField = com.lumen.coacervation.engine.host.LumenSurfaceBinding::class.java
                .getDeclaredField("session")
                .apply { isAccessible = true }
            val lumenClosedField = LumenSurfaceSession::class.java
                .getDeclaredField("closed")
                .apply { isAccessible = true }
            fun newUnboundBinding(): com.lumen.coacervation.engine.host.LumenSurfaceBinding {
                val closedLumen = allocateUnsafe(LumenSurfaceSession::class.java) as LumenSurfaceSession
                lumenClosedField.setBoolean(closedLumen, true)
                val b = allocateUnsafe(com.lumen.coacervation.engine.host.LumenSurfaceBinding::class.java)
                    as com.lumen.coacervation.engine.host.LumenSurfaceBinding
                bindingSessionField.set(b, java.lang.ref.WeakReference(closedLumen))
                return b
            }

            val surfOpts = LumenSurfaceOptions()
            run {
                val lease = session.reserveProperties(ref, setOf("background"))
                var closedCount = 0
                val surfReg = SurfaceRegistration(session, newUnboundBinding(), lease) { closedCount++ }
                assertTrue(surfReg.isClosed)
                assertEquals(1, closedCount)
                session.reserveProperties(ref, setOf("background")).close()
            }
            run {
                val lease = session.reserveProperties(ref, setOf("background"))
                var closedCount = 0
                val surfReg = SurfaceRegistration(session, newUnboundBinding(), lease) { closedCount++ }
                surfReg.seedInitialState(surfOpts, LumenSurfaceEnhancements.DEFAULT)
                org.junit.Assert.assertThrows(IllegalStateException::class.java) { surfReg.update(surfOpts) }
                assertEquals(1, closedCount)
                session.reserveProperties(ref, setOf("background")).close()
            }
            run {
                val lease = session.reserveProperties(ref, setOf("background"))
                var closedCount = 0
                val surfReg = SurfaceRegistration(session, newUnboundBinding(), lease) { closedCount++ }
                surfReg.seedInitialState(surfOpts, LumenSurfaceEnhancements.DEFAULT)
                org.junit.Assert.assertThrows(IllegalStateException::class.java) {
                    surfReg.updateEnhancements(LumenSurfaceEnhancements.DEFAULT)
                }
                assertEquals(1, closedCount)
                session.reserveProperties(ref, setOf("background")).close()
            }
            run {
                val lease = session.reserveProperties(ref, setOf("background"))
                var closedCount = 0
                val surfReg = SurfaceRegistration(session, newUnboundBinding(), lease) { closedCount++ }
                org.junit.Assert.assertThrows(IllegalStateException::class.java) { surfReg.setQualityPressure(0.5f) }
                assertEquals(1, closedCount)
                session.reserveProperties(ref, setOf("background")).close()
            }
            run {
                val lease = session.reserveProperties(ref, setOf("background"))
                var closedCount = 0
                val surfReg = SurfaceRegistration(session, newUnboundBinding(), lease) { closedCount++ }
                org.junit.Assert.assertThrows(IllegalStateException::class.java) { surfReg.notifyPositionChanged() }
                assertEquals(1, closedCount)
                session.reserveProperties(ref, setOf("background")).close()
            }
        } finally {
            session.close()
        }
    }

    @Test
    fun lumenUiBridgePausesOwnedSessionOnDetachOnlyWhenOwnedAndUnlinksReleaseHandlesOnManualClose() {
        val lumenClosedField = LumenSurfaceSession::class.java
            .getDeclaredField("closed")
            .apply { isAccessible = true }
        val lumenPausedField = LumenSurfaceSession::class.java
            .getDeclaredField("paused")
            .apply { isAccessible = true }
        val detachListenersField = UiSession::class.java
            .getDeclaredField("detachListeners")
            .apply { isAccessible = true }
        val reattachListenersField = UiSession::class.java
            .getDeclaredField("reattachListeners")
            .apply { isAccessible = true }

        // 1. Borrowed session (ownsSession = false): does NOT register onDetach and never calls pause().
        run {
            val (session, _) = newJvmSessionAndRef()
            val borrowedLumen = allocateUnsafe(LumenSurfaceSession::class.java) as LumenSurfaceSession
            lumenClosedField.setBoolean(borrowedLumen, false)
            lumenPausedField.setBoolean(borrowedLumen, false)
            val bridge = LumenUiBridge(session, borrowedLumen, ownsSession = false)
            try {
                assertNull("ownsSession=false must not subscribe to ui.onDetach", detachListenersField.get(session))
                assertNull("ownsSession=false must not subscribe to ui.onReattach", reattachListenersField.get(session))
                // If pause() were called on unpaused borrowedLumen on pure JVM it would hit Looper stub and throw.
                session.detach()
                bridge.close()
            } finally {
                session.close()
            }
        }

        // 2. Owned session (ownsSession = true): ui.detach() invokes lumen.pause(), and bridge.close() unsubscribes.
        run {
            val (session, _) = newJvmSessionAndRef()
            val ownedLumen = allocateUnsafe(LumenSurfaceSession::class.java) as LumenSurfaceSession
            lumenClosedField.setBoolean(ownedLumen, false)
            lumenPausedField.setBoolean(ownedLumen, false)
            val bridge = LumenUiBridge(session, ownedLumen, ownsSession = true)
            try {
                val listeners = detachListenersField.get(session) as List<*>
                val reattachListeners = reattachListenersField.get(session) as List<*>
                assertEquals(1, listeners.size)
                assertEquals(1, reattachListeners.size)
                // Invoking session.detach() calls ownedLumen.pause(), which reaches checkMain() -> JVM Looper stub.
                org.junit.Assert.assertThrows(RuntimeException::class.java) { session.detach() }
                // Because pause() threw, pausedByDetach remains false so reattach() does not call resume().
                val pausedByDetachField = LumenUiBridge::class.java.getDeclaredField("pausedByDetach")
                    .apply { isAccessible = true }
                assertTrue(!pausedByDetachField.getBoolean(bridge))
                session.reattach()
                // Simulate a successful detach pause: reattach() clears pausedByDetach and invokes ownedLumen.resume() (hits JVM Looper stub).
                org.junit.Assert.assertThrows(RuntimeException::class.java) { session.detach() }
                pausedByDetachField.setBoolean(bridge, true)
                org.junit.Assert.assertThrows(RuntimeException::class.java) { session.reattach() }
                assertTrue(!pausedByDetachField.getBoolean(bridge))
                // Mark hostPaused=true: detach must skip calling ownedLumen.pause() and leave pausedByDetach false.
                val hostPausedField = LumenUiBridge::class.java.getDeclaredField("hostPaused")
                    .apply { isAccessible = true }
                hostPausedField.setBoolean(bridge, true)
                session.detach()
                assertTrue(!pausedByDetachField.getBoolean(bridge))
                session.reattach()
                // Mark closed before bridge.close() so ownedLumen.close() returns cleanly on JVM stub.
                lumenClosedField.setBoolean(ownedLumen, true)
                bridge.close()
                assertTrue("bridge.close() must unsubscribe detach listener", listeners.isEmpty())
                assertTrue("bridge.close() must unsubscribe reattach listener", reattachListeners.isEmpty())
            } finally {
                session.close()
            }
        }

        // 3. Manual registration.close() immediately unlinks UiSession.onReleaseHandle CleanupEntry.
        run {
            val (session, ref) = newJvmSessionAndRef()
            val borrowedLumen = allocateUnsafe(LumenSurfaceSession::class.java) as LumenSurfaceSession
            lumenClosedField.setBoolean(borrowedLumen, true)
            val bridge = LumenUiBridge(session, borrowedLumen, ownsSession = false)
            val bindingSessionField = com.lumen.coacervation.engine.host.LumenSurfaceBinding::class.java
                .getDeclaredField("session")
                .apply { isAccessible = true }
            val bindManaged = LumenUiBridge::class.java.declaredMethods
                .first { it.name == "bindManaged" }
                .apply { isAccessible = true }
            val removeRegistrationField = LumenUiBridge::class.java
                .getDeclaredField("removeRegistration")
                .apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val removeReg = removeRegistrationField.get(bridge) as (AutoCloseable) -> Unit
            try {
                repeat(15) {
                    val reg = bindManaged.invoke(
                        bridge,
                        ref,
                        "bind",
                        { _: LumenSurfaceSession, _: View ->
                            val b = allocateUnsafe(com.lumen.coacervation.engine.host.LumenSurfaceBinding::class.java)
                                as com.lumen.coacervation.engine.host.LumenSurfaceBinding
                            bindingSessionField.set(b, java.lang.ref.WeakReference<LumenSurfaceSession>(null))
                            b
                        },
                        { binding: AutoCloseable, ownership: AutoCloseable ->
                            SurfaceRegistration(
                                session,
                                binding as com.lumen.coacervation.engine.host.LumenSurfaceBinding,
                                ownership,
                                removeReg,
                            )
                        },
                    ) as SurfaceRegistration
                    reg.close()
                }
                val nodesField = UiSession::class.java.getDeclaredField("nodes").apply { isAccessible = true }
                val nodes = nodesField.get(session) as android.util.LongSparseArray<*>
                val node = nodes.valueAt(0)!!
                val cleanupField = node.javaClass.getDeclaredField("cleanup").apply { isAccessible = true }
                val cleanupChain = cleanupField.get(node)
                if (cleanupChain != null) {
                    val headField = cleanupChain.javaClass.getDeclaredField("head").apply { isAccessible = true }
                    assertNull("manual registration.close() must unlink CleanupChain entries", headField.get(cleanupChain))
                }
                val releaseHandlesField = LumenUiBridge::class.java.getDeclaredField("releaseHandles").apply { isAccessible = true }
                assertTrue((releaseHandlesField.get(bridge) as Map<*, *>).isEmpty())
                bridge.close()
            } finally {
                session.close()
            }
        }
    }

    @Test
    fun lumenUiBridgeConstructorFailureClosesOwnedSessionOnlyWhenOwnsSessionIsTrue() {
        val (session, _) = newJvmSessionAndRef()
        session.close() // forces ui.onClose { close() } in LumenUiBridge.init to fail

        val fakeLumen = allocateUnsafe(LumenSurfaceSession::class.java) as LumenSurfaceSession
        // ownsSession = false must NOT attempt to close fakeLumen.
        val borrowedFailure = org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            LumenUiBridge(session, fakeLumen, ownsSession = false)
        }
        assertEquals(0, borrowedFailure.suppressed.size)

        // ownsSession = true attempts to close fakeLumen (which runs close() and fails on JVM Looper stub -> suppressed).
        val ownedFailure = org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            LumenUiBridge(session, fakeLumen, ownsSession = true)
        }
        assertEquals("ownsSession=true must invoke lumen.close() on constructor rollback", 1, ownedFailure.suppressed.size)
    }
}
