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
        val regFailure = LumenBridgeSupport.closeRegistrationParts(
            AutoCloseable { order += "target"; throw firstErr },
            AutoCloseable { order += "lease"; throw secondErr },
            Runnable { order += "callback" },
        )
        assertEquals(listOf("target", "lease", "callback"), order)
        assertSame(firstErr, regFailure)
        assertEquals(1, firstErr.suppressed.size)
        assertSame(secondErr, firstErr.suppressed[0])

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
}
