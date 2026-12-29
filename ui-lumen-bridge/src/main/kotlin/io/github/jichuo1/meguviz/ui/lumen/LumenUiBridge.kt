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

/**
 * Bridges a [UiSession] to a real [LumenSurfaceSession] (Maven Central `lumen-engine:1.6.6`).
 *
 * Lumen retains all material, sampling, and animation decisions; this bridge owns only
 * registrations and reserves `"background"` on each bound [ViewRef] so UI properties and
 * `MeguvizDrawable`'s `UiSession.bindRecipeBackground` cannot silently overwrite the same View's
 * background (foreground overlays via `UiSession.bindRecipeForeground` occupy `"foreground"` and
 * compose cleanly).
 *
 * All methods require the [UiSession] main thread. When [ownsSession] is `false` (default),
 * [close] releases registrations without closing the shared [LumenSurfaceSession], and [pause] /
 * [resume] are refused. Never store [SurfaceRegistration] or [PrismRegistration] as values in a
 * `WeakHashMap<View, ...>` because they retain the target View via Lumen's binding chain.
 */
class LumenUiBridge(private val ui: UiSession, lumen: LumenSurfaceSession, private val ownsSession: Boolean = false) : AutoCloseable {
    private var lumen: LumenSurfaceSession? = lumen
    private val registrations = LinkedHashSet<AutoCloseable>()
    init { ui.onClose { close() } }

    /**
     * Binds [ref] to a Lumen glass/frosted surface with optional backdrop [source] View.
     *
     * Reserves `"background"` on [ref] and rolls back the reservation if Lumen fails. Released
     * automatically when [ref] is rebound/released or when this bridge closes.
     */
    fun <V : View> bind(ref: ViewRef<V>, options: LumenSurfaceOptions, source: View? = null): SurfaceRegistration =
        bindSurface(ref) { engine, view -> engine.bind(view, options, source) }

    /**
     * Binds [ref] to a Lumen surface with optional backdrop [source] View and [enhancements]
     * (such as DirectSurface or legibility enhancements). Reserves `"background"` on [ref].
     */
    fun <V : View> bind(
        ref: ViewRef<V>,
        options: LumenSurfaceOptions,
        source: View?,
        enhancements: LumenSurfaceEnhancements,
    ): SurfaceRegistration =
        bindSurface(ref) { engine, view -> engine.bind(view, options, source, enhancements) }

    /**
     * Binds [ref] to a Lumen surface fed by a custom [LumenContentSource] (for example a viewport
     * content source). Exposed to Java as `bindSource` to avoid overload ambiguity with
     * `bind(ref, options, null)`. Reserves `"background"` on [ref].
     */
    @JvmName("bindSource")
    fun <V : View> bind(
        ref: ViewRef<V>,
        options: LumenSurfaceOptions,
        source: LumenContentSource,
    ): SurfaceRegistration =
        bindSurface(ref) { engine, view -> engine.bindSource(view, options, source) }

    /**
     * Binds [ref] to a Lumen surface fed by a custom [LumenContentSource] with [enhancements].
     * Exposed to Java as `bindSource`. Reserves `"background"` on [ref].
     */
    @JvmName("bindSource")
    fun <V : View> bind(
        ref: ViewRef<V>,
        options: LumenSurfaceOptions,
        source: LumenContentSource,
        enhancements: LumenSurfaceEnhancements,
    ): SurfaceRegistration =
        bindSurface(ref) { engine, view -> engine.bindSource(view, options, source, enhancements) }

    /**
     * Binds [ref] to a session-managed [LumenPrismGlass] surface using [palette], [options], and
     * optional backdrop [source] View.
     *
     * Reserves `"background"` on [ref], rolls back cleanly on construction failure, and closes
     * automatically on [UiSession.release] / [UiSession.rebind] / [close].
     */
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

    /** Pauses the owned [LumenSurfaceSession]. Refused when [ownsSession] is `false`. */
    fun pause() { ui.assertOwner(); check(ownsSession); checkNotNull(lumen).pause() }

    /** Resumes the owned [LumenSurfaceSession]. Refused when [ownsSession] is `false`. */
    fun resume() { ui.assertOwner(); check(ownsSession); checkNotNull(lumen).resume() }

    /**
     * Closes all active registrations in reverse order and releases their `"background"` leases.
     * Closes the underlying [LumenSurfaceSession] only when [ownsSession] is `true`. Idempotent.
     */
    override fun close() {
        ui.assertOwner()
        val engine = lumen ?: return
        lumen = null
        val active = if (registrations.isEmpty()) emptyList() else registrations.toList().also { registrations.clear() }
        val failure = LumenBridgeSupport.closeAllReversed(active, if (ownsSession) engine else null)
        failure?.let { throw it }
    }
}

/**
 * Owned handle for a [LumenSurfaceBinding] created by [LumenUiBridge.bind].
 *
 * Owner-thread only. Closing releases both the Lumen surface binding and the `"background"`
 * reservation on the bound [ViewRef]. Do not store as a `WeakHashMap<View, ...>` value.
 */
class SurfaceRegistration internal constructor(
    private val ui: UiSession,
    binding: LumenSurfaceBinding,
    ownership: AutoCloseable,
    onClosed: (SurfaceRegistration) -> Unit,
) : AutoCloseable {
    private var binding: LumenSurfaceBinding? = binding
    private var ownership: AutoCloseable? = ownership
    private var onClosed: ((SurfaceRegistration) -> Unit)? = onClosed

    /** True after [close] (including automatic release on node rebind/release or bridge close). */
    val isClosed: Boolean
        get() {
            ui.assertOwner()
            return binding == null
        }

    /** Updates the underlying surface [options]; throws if already closed. */
    fun update(options: LumenSurfaceOptions) {
        ui.assertOwner()
        checkNotNull(binding) { "Surface registration closed" }.update(options)
    }

    /** Updates surface [enhancements] in place; throws if already closed. */
    fun updateEnhancements(enhancements: LumenSurfaceEnhancements) {
        ui.assertOwner()
        checkNotNull(binding) { "Surface registration closed" }.updateEnhancements(enhancements)
    }

    /** Forwards quality/thermal [pressure] to the underlying Lumen binding; throws if closed. */
    fun setQualityPressure(pressure: Float) {
        ui.assertOwner()
        checkNotNull(binding) { "Surface registration closed" }.setQualityPressure(pressure)
    }

    /** Notifies Lumen that the bound View's position changed; throws if closed. */
    fun notifyPositionChanged() {
        ui.assertOwner()
        checkNotNull(binding) { "Surface registration closed" }.notifyPositionChanged()
    }

    /** Idempotently closes the Lumen surface binding and releases the `"background"` property slot. */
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

/**
 * Owned handle for a [LumenPrismGlass] created by [LumenUiBridge.bindPrism].
 *
 * Owner-thread only. Closing releases both the prism glass controller and the `"background"`
 * reservation on the bound [ViewRef]. Do not store as a `WeakHashMap<View, ...>` value.
 */
class PrismRegistration internal constructor(
    private val ui: UiSession,
    prism: LumenPrismGlass,
    ownership: AutoCloseable,
    onClosed: (PrismRegistration) -> Unit,
) : AutoCloseable {
    private var prism: LumenPrismGlass? = prism
    private var ownership: AutoCloseable? = ownership
    private var onClosed: ((PrismRegistration) -> Unit)? = onClosed

    /** True after [close] or once the underlying [LumenPrismGlass] has closed. */
    val isClosed: Boolean
        get() {
            ui.assertOwner()
            val current = prism ?: return true
            return current.isClosed
        }

    /** Updates prism [options]; throws if closed. */
    fun update(options: LumenPrismOptions) {
        ui.assertOwner()
        checkNotNull(prism) { "Prism registration closed" }.update(options)
    }

    /** Updates the prism [palette]; throws if closed. */
    fun updatePalette(palette: LumenPalette) {
        ui.assertOwner()
        checkNotNull(prism) { "Prism registration closed" }.updatePalette(palette)
    }

    /** Notifies the prism controller that the bound View's position changed; throws if closed. */
    fun notifyPositionChanged() {
        ui.assertOwner()
        checkNotNull(prism) { "Prism registration closed" }.notifyPositionChanged()
    }

    /** Adjusts material [opacity] on the prism surface without rebuilding options; throws if closed. */
    fun setMaterialOpacity(opacity: Float) {
        ui.assertOwner()
        checkNotNull(prism) { "Prism registration closed" }.setMaterialOpacity(opacity)
    }

    /** Adjusts material [opacity] with explicit [legibility] override; throws if closed. */
    fun setMaterialOpacity(opacity: Float, legibility: LumenMaterialLegibility) {
        ui.assertOwner()
        checkNotNull(prism) { "Prism registration closed" }.setMaterialOpacity(opacity, legibility)
    }

    /** Returns current [LumenPrismDiagnostics]; throws if closed. */
    fun diagnostics(): LumenPrismDiagnostics {
        ui.assertOwner()
        return checkNotNull(prism) { "Prism registration closed" }.diagnostics()
    }

    /** Idempotently closes the [LumenPrismGlass] and releases the `"background"` property slot. */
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
