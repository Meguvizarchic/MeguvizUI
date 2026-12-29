// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.lumen

import android.view.View
import com.lumen.coacervation.engine.host.LumenContentSource
import com.lumen.coacervation.engine.host.LumenMaterialLegibility
import com.lumen.coacervation.engine.host.LumenPrismDiagnostics
import com.lumen.coacervation.engine.host.LumenPrismGlass
import com.lumen.coacervation.engine.host.LumenPrismOptions
import com.lumen.coacervation.engine.host.LumenSurfaceBinding
import com.lumen.coacervation.engine.host.LumenSurfaceEnhancements
import com.lumen.coacervation.engine.host.LumenSurfaceOptions
import com.lumen.coacervation.engine.host.LumenSurfaceSession
import com.lumen.coacervation.engine.model.LumenPalette
import io.github.jichuo1.meguviz.ui.UiSession
import io.github.jichuo1.meguviz.ui.ViewRef

/** Lumen retains all material/sampling/animation decisions. This bridge owns only registrations. */
class LumenUiBridge(private val ui: UiSession, lumen: LumenSurfaceSession, private val ownsSession: Boolean = false) : AutoCloseable {
    private var lumen: LumenSurfaceSession? = lumen
    private val registrations = LinkedHashSet<AutoCloseable>()
    init { ui.onClose { close() } }

    fun <V : View> bind(ref: ViewRef<V>, options: LumenSurfaceOptions, source: View? = null): SurfaceRegistration =
        bindSurface(ref) { engine, view -> engine.bind(view, options, source) }

    fun <V : View> bind(
        ref: ViewRef<V>,
        options: LumenSurfaceOptions,
        source: View?,
        enhancements: LumenSurfaceEnhancements,
    ): SurfaceRegistration =
        bindSurface(ref) { engine, view -> engine.bind(view, options, source, enhancements) }

    @JvmName("bindSource")
    fun <V : View> bind(
        ref: ViewRef<V>,
        options: LumenSurfaceOptions,
        source: LumenContentSource,
    ): SurfaceRegistration =
        bindSurface(ref) { engine, view -> engine.bindSource(view, options, source) }

    @JvmName("bindSource")
    fun <V : View> bind(
        ref: ViewRef<V>,
        options: LumenSurfaceOptions,
        source: LumenContentSource,
        enhancements: LumenSurfaceEnhancements,
    ): SurfaceRegistration =
        bindSurface(ref) { engine, view -> engine.bindSource(view, options, source, enhancements) }

    fun <V : View> bindPrism(
        ref: ViewRef<V>,
        palette: LumenPalette,
        options: LumenPrismOptions = LumenPrismOptions(),
        source: View? = null,
    ): PrismRegistration {
        ui.assertOwner()
        val engine = checkNotNull(lumen) {
            "Lumen bridge closed: the bridge was already closed, so bindPrism() is refused. Create a new bridge for the new session."
        }
        val ownership = ui.reserveProperties(ref, LumenBridgeSupport.BACKGROUND_PROPERTIES)
        val prism = try {
            LumenPrismGlass(ref.get(), palette, options, engine, source)
        } catch (failure: Throwable) {
            throw LumenBridgeSupport.rollbackCloseable(failure, ownership)
        }
        val registration = PrismRegistration(ui, prism, ownership) { registrations.remove(it) }
        registrations += registration
        try {
            ui.onRelease(ref) { registration.close() }
        } catch (failure: Throwable) {
            throw LumenBridgeSupport.rollbackCloseable(failure, registration)
        }
        return registration
    }

    private fun <V : View> bindSurface(
        ref: ViewRef<V>,
        createBinding: (LumenSurfaceSession, V) -> LumenSurfaceBinding,
    ): SurfaceRegistration {
        ui.assertOwner()
        val engine = checkNotNull(lumen) {
            "Lumen bridge closed: the bridge was already closed, so bind() is refused. Create a new bridge for the new session."
        }
        val ownership = ui.reserveProperties(ref, LumenBridgeSupport.BACKGROUND_PROPERTIES)
        val binding = try {
            createBinding(engine, ref.get())
        } catch (failure: Throwable) {
            throw LumenBridgeSupport.rollbackCloseable(failure, ownership)
        }
        val registration = SurfaceRegistration(ui, binding, ownership) { registrations.remove(it) }
        registrations += registration
        try {
            ui.onRelease(ref) { registration.close() }
        } catch (failure: Throwable) {
            throw LumenBridgeSupport.rollbackCloseable(failure, registration)
        }
        return registration
    }

    /** Shared Lumen sessions must be controlled by their actual owner. */
    fun pause() { ui.assertOwner(); check(ownsSession); checkNotNull(lumen).pause() }
    fun resume() { ui.assertOwner(); check(ownsSession); checkNotNull(lumen).resume() }

    override fun close() {
        ui.assertOwner()
        val engine = lumen ?: return
        lumen = null
        val active = if (registrations.isEmpty()) emptyList() else registrations.toList().also { registrations.clear() }
        val failure = LumenBridgeSupport.closeAllReversed(active, if (ownsSession) engine else null)
        failure?.let { throw it }
    }
}

class SurfaceRegistration internal constructor(
    private val ui: UiSession,
    binding: LumenSurfaceBinding,
    ownership: AutoCloseable,
    onClosed: (SurfaceRegistration) -> Unit,
) : AutoCloseable {
    private var binding: LumenSurfaceBinding? = binding
    private var ownership: AutoCloseable? = ownership
    private var onClosed: ((SurfaceRegistration) -> Unit)? = onClosed

    fun update(options: LumenSurfaceOptions) {
        ui.assertOwner()
        checkNotNull(binding) { "Surface registration closed" }.update(options)
    }

    fun updateEnhancements(enhancements: LumenSurfaceEnhancements) {
        ui.assertOwner()
        checkNotNull(binding) { "Surface registration closed" }.updateEnhancements(enhancements)
    }

    fun setQualityPressure(pressure: Float) {
        ui.assertOwner()
        checkNotNull(binding) { "Surface registration closed" }.setQualityPressure(pressure)
    }

    fun notifyPositionChanged() {
        ui.assertOwner()
        checkNotNull(binding) { "Surface registration closed" }.notifyPositionChanged()
    }

    override fun close() {
        ui.assertOwner()
        val current = binding ?: return
        binding = null
        val lease = ownership; ownership = null
        val callback = onClosed; onClosed = null
        val failure = LumenBridgeSupport.closeRegistrationParts(current, lease, callback?.let { Runnable { it.invoke(this) } })
        failure?.let { throw it }
    }
}

class PrismRegistration internal constructor(
    private val ui: UiSession,
    prism: LumenPrismGlass,
    ownership: AutoCloseable,
    onClosed: (PrismRegistration) -> Unit,
) : AutoCloseable {
    private var prism: LumenPrismGlass? = prism
    private var ownership: AutoCloseable? = ownership
    private var onClosed: ((PrismRegistration) -> Unit)? = onClosed

    val isClosed: Boolean
        get() {
            ui.assertOwner()
            val current = prism ?: return true
            return current.isClosed
        }

    fun update(options: LumenPrismOptions) {
        ui.assertOwner()
        checkNotNull(prism) { "Prism registration closed" }.update(options)
    }

    fun updatePalette(palette: LumenPalette) {
        ui.assertOwner()
        checkNotNull(prism) { "Prism registration closed" }.updatePalette(palette)
    }

    fun notifyPositionChanged() {
        ui.assertOwner()
        checkNotNull(prism) { "Prism registration closed" }.notifyPositionChanged()
    }

    fun setMaterialOpacity(opacity: Float) {
        ui.assertOwner()
        checkNotNull(prism) { "Prism registration closed" }.setMaterialOpacity(opacity)
    }

    fun setMaterialOpacity(opacity: Float, legibility: LumenMaterialLegibility) {
        ui.assertOwner()
        checkNotNull(prism) { "Prism registration closed" }.setMaterialOpacity(opacity, legibility)
    }

    fun diagnostics(): LumenPrismDiagnostics {
        ui.assertOwner()
        return checkNotNull(prism) { "Prism registration closed" }.diagnostics()
    }

    override fun close() {
        ui.assertOwner()
        val current = prism ?: return
        prism = null
        val lease = ownership; ownership = null
        val callback = onClosed; onClosed = null
        val failure = LumenBridgeSupport.closeRegistrationParts(current, lease, callback?.let { Runnable { it.invoke(this) } })
        failure?.let { throw it }
    }
}
