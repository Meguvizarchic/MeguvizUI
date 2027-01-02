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
import java.util.IdentityHashMap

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
    private val releaseHandles = IdentityHashMap<AutoCloseable, AutoCloseable>()
    private var detachSubscription: AutoCloseable? = null
    private var reattachSubscription: AutoCloseable? = null
    private var hostPaused = false
    private var pausedByDetach = false
    private val removeRegistration: (AutoCloseable) -> Unit = { reg ->
        registrations.remove(reg)
        releaseHandles.remove(reg)?.close()
    }

    init {
        var detachHandle: AutoCloseable? = null
        var reattachHandle: AutoCloseable? = null
        try {
            if (ownsSession) {
                detachHandle = ui.onDetach {
                    val engine = this.lumen ?: return@onDetach
                    if (!engine.isClosed && !hostPaused && !pausedByDetach && !engine.diagnostics().paused) {
                        engine.pause()
                        pausedByDetach = true
                    }
                }
                reattachHandle = ui.onReattach {
                    if (pausedByDetach) {
                        pausedByDetach = false
                        val engine = this.lumen ?: return@onReattach
                        if (!engine.isClosed) engine.resume()
                    }
                }
            }
            ui.onClose { close() }
            detachSubscription = detachHandle
            reattachSubscription = reattachHandle
        } catch (failure: Throwable) {
            this.lumen = null
            pausedByDetach = false
            var combined = LumenBridgeSupport.rollbackCloseable(failure, reattachHandle)
            combined = LumenBridgeSupport.rollbackCloseable(combined, detachHandle)
            if (ownsSession) {
                combined = LumenBridgeSupport.rollbackCloseable(combined, lumen)
            }
            throw combined
        }
    }

    /**
     * Binds [ref] to a Lumen glass/frosted surface with optional backdrop [source] View.
     *
     * Reserves `"background"` on [ref] and rolls back the reservation if Lumen fails. Released
     * automatically when [ref] is rebound/released or when this bridge closes.
     */
    fun <V : View> bind(ref: ViewRef<V>, options: LumenSurfaceOptions, source: View? = null): SurfaceRegistration =
        bindSurface(ref, options, null) { engine, view -> engine.bind(view, options, source) }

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
        bindSurface(ref, options, enhancements) { engine, view -> engine.bind(view, options, source, enhancements) }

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
        bindSurface(ref, options, null) { engine, view -> engine.bindSource(view, options, source) }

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
        bindSurface(ref, options, enhancements) { engine, view -> engine.bindSource(view, options, source, enhancements) }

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
    ): PrismRegistration = bindManaged(
        ref = ref,
        operationName = "bindPrism",
        createTarget = { engine, view -> LumenPrismGlass(view, palette, options, engine, source) },
        createRegistration = { prism, ownership ->
            PrismRegistration(ui, prism, ownership, removeRegistration).also {
                it.seedInitialState(options, palette)
            }
        },
    )

    private fun <V : View> bindSurface(
        ref: ViewRef<V>,
        initialOptions: LumenSurfaceOptions,
        initialEnhancements: LumenSurfaceEnhancements?,
        createBinding: (LumenSurfaceSession, V) -> LumenSurfaceBinding,
    ): SurfaceRegistration = bindManaged(
        ref = ref,
        operationName = "bind",
        createTarget = createBinding,
        createRegistration = { binding, ownership ->
            SurfaceRegistration(ui, binding, ownership, removeRegistration).also {
                it.seedInitialState(initialOptions, initialEnhancements)
            }
        },
    )

    private fun <V : View, T : AutoCloseable, R : AutoCloseable> bindManaged(
        ref: ViewRef<V>,
        operationName: String,
        createTarget: (LumenSurfaceSession, V) -> T,
        createRegistration: (T, AutoCloseable) -> R,
    ): R {
        ui.assertOwner()
        val engine = checkNotNull(lumen) {
            "Lumen bridge closed: the bridge was already closed, so $operationName() is refused. Create a new bridge for the new session."
        }
        val ownership = ui.reserveProperties(ref, LumenBridgeSupport.BACKGROUND_PROPERTIES)
        val target = try {
            createTarget(engine, ref.get())
        } catch (failure: Throwable) {
            throw LumenBridgeSupport.rollbackCloseable(failure, ownership)
        }
        val registration = try {
            createRegistration(target, ownership)
        } catch (failure: Throwable) {
            var combined = LumenBridgeSupport.rollbackCloseable(failure, target)
            combined = LumenBridgeSupport.rollbackCloseable(combined, ownership)
            throw combined
        }
        registrations += registration
        try {
            val releaseHandle = ui.onReleaseHandle(ref) { registration.close() }
            releaseHandles[registration] = releaseHandle
        } catch (failure: Throwable) {
            registrations.remove(registration)
            throw LumenBridgeSupport.rollbackCloseable(failure, registration)
        }
        return registration
    }

    /** Pauses the owned [LumenSurfaceSession]. Refused when [ownsSession] is `false`. */
    fun pause() {
        ui.assertOwner()
        check(ownsSession) { "Cannot pause a borrowed LumenSurfaceSession (ownsSession=false)" }
        checkNotNull(lumen) { "Lumen bridge closed: cannot pause() after close()" }.pause()
        hostPaused = true
        pausedByDetach = false
    }

    /** Resumes the owned [LumenSurfaceSession]. Refused when [ownsSession] is `false`. */
    fun resume() {
        ui.assertOwner()
        check(ownsSession) { "Cannot resume a borrowed LumenSurfaceSession (ownsSession=false)" }
        checkNotNull(lumen) { "Lumen bridge closed: cannot resume() after close()" }.resume()
        hostPaused = false
        pausedByDetach = false
    }

    /**
     * Closes all active registrations in reverse order and releases their `"background"` leases.
     * Closes the underlying [LumenSurfaceSession] only when [ownsSession] is `true`. Idempotent.
     */
    override fun close() {
        ui.assertOwner()
        val engine = lumen ?: return
        lumen = null
        hostPaused = false
        pausedByDetach = false
        val detachSub = detachSubscription
        detachSubscription = null
        val reattachSub = reattachSubscription
        reattachSubscription = null
        val active = if (registrations.isEmpty()) emptyList() else registrations.toList().also { registrations.clear() }
        var failure = LumenBridgeSupport.rollbackCloseable(null, reattachSub)
        failure = LumenBridgeSupport.rollbackCloseable(failure, detachSub)
        val closeFailure = LumenBridgeSupport.closeAllReversed(active, if (ownsSession) engine else null)
        if (closeFailure != null) {
            failure = LumenBridgeSupport.combineFailure(failure, closeFailure)
        }
        if (releaseHandles.isNotEmpty()) {
            val leftover = releaseHandles.values.toList()
            releaseHandles.clear()
            for (i in leftover.indices) {
                failure = LumenBridgeSupport.rollbackCloseable(failure, leftover[i])
            }
        }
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
    private var lastOptions: LumenSurfaceOptions? = null
    private var lastEnhancements: LumenSurfaceEnhancements? = null

    internal fun seedInitialState(options: LumenSurfaceOptions, enhancements: LumenSurfaceEnhancements?) {
        lastOptions = options
        lastEnhancements = enhancements
    }

    /**
     * True after [close] or once the underlying [LumenSurfaceBinding] is no longer bound.
     *
     * If the underlying [LumenSurfaceBinding] was unbound independently (for example when a
     * borrowed [LumenSurfaceSession] closed first), observing [isClosed] releases the held
     * `"background"` property reservation and bridge entry immediately so callers that guard
     * `if (!isClosed)` never leave the `"background"` slot leaked.
     */
    val isClosed: Boolean
        get() {
            ui.assertOwner()
            val current = binding ?: return true
            if (current.isBound) return false
            close()
            return true
        }

    private fun requireActiveBinding(): LumenSurfaceBinding {
        val current = checkNotNull(binding) { "Surface registration closed" }
        if (!current.isBound) {
            close()
            error("Surface registration closed")
        }
        return current
    }

    /** Updates the underlying surface [options]; throws if already closed. */
    fun update(options: LumenSurfaceOptions) {
        ui.assertOwner()
        val current = requireActiveBinding()
        if (lastOptions == options) return
        current.update(options)
        lastOptions = options
    }

    /** Updates surface [enhancements] in place; throws if already closed. */
    fun updateEnhancements(enhancements: LumenSurfaceEnhancements) {
        ui.assertOwner()
        val current = requireActiveBinding()
        if (lastEnhancements == enhancements) return
        current.updateEnhancements(enhancements)
        lastEnhancements = enhancements
    }

    /** Forwards quality/thermal [pressure] to the underlying Lumen binding; throws if closed. */
    fun setQualityPressure(pressure: Float) {
        ui.assertOwner()
        requireActiveBinding().setQualityPressure(pressure)
    }

    /** Notifies Lumen that the bound View's position changed; throws if closed. */
    fun notifyPositionChanged() {
        ui.assertOwner()
        requireActiveBinding().notifyPositionChanged()
    }

    /** Idempotently closes the Lumen surface binding and releases the `"background"` property slot. */
    override fun close() {
        ui.assertOwner()
        val current = binding ?: return
        binding = null
        lastOptions = null
        lastEnhancements = null
        val lease = ownership; ownership = null
        val callback = onClosed; onClosed = null
        val failure = LumenBridgeSupport.closeRegistrationParts(current, lease, callback, this)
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
    private var lastOptions: LumenPrismOptions? = null
    private var lastPalette: LumenPalette? = null

    internal fun seedInitialState(options: LumenPrismOptions, palette: LumenPalette) {
        lastOptions = options
        lastPalette = palette
    }

    /**
     * True after [close] or once the underlying [LumenPrismGlass] has closed.
     *
     * If the underlying [LumenPrismGlass] closed independently (for example when a borrowed
     * [LumenSurfaceSession] closed first), observing [isClosed] releases the held `"background"`
     * property reservation and bridge entry immediately so callers that guard `if (!isClosed)`
     * never leave the `"background"` slot leaked.
     */
    val isClosed: Boolean
        get() {
            ui.assertOwner()
            val current = prism ?: return true
            if (!current.isClosed) return false
            close()
            return true
        }

    private fun requireActivePrism(): LumenPrismGlass {
        val current = checkNotNull(prism) { "Prism registration closed" }
        if (current.isClosed) {
            close()
            error("Prism registration closed")
        }
        return current
    }

    /** Updates prism [options]; throws if closed. */
    fun update(options: LumenPrismOptions) {
        ui.assertOwner()
        val current = requireActivePrism()
        if (lastOptions == options) return
        current.update(options)
        lastOptions = options
    }

    /** Updates the prism [palette]; throws if closed. */
    fun updatePalette(palette: LumenPalette) {
        ui.assertOwner()
        val current = requireActivePrism()
        if (lastPalette == palette) return
        current.updatePalette(palette)
        lastPalette = palette
    }

    /** Notifies the prism controller that the bound View's position changed; throws if closed. */
    fun notifyPositionChanged() {
        ui.assertOwner()
        requireActivePrism().notifyPositionChanged()
    }

    /** Adjusts material [opacity] on the prism surface without rebuilding options; throws if closed. */
    fun setMaterialOpacity(opacity: Float) {
        ui.assertOwner()
        requireActivePrism().setMaterialOpacity(opacity)
    }

    /** Adjusts material [opacity] with explicit [legibility] override; throws if closed. */
    fun setMaterialOpacity(opacity: Float, legibility: LumenMaterialLegibility) {
        ui.assertOwner()
        requireActivePrism().setMaterialOpacity(opacity, legibility)
    }

    /** Returns current [LumenPrismDiagnostics]; throws if closed. */
    fun diagnostics(): LumenPrismDiagnostics {
        ui.assertOwner()
        return requireActivePrism().diagnostics()
    }

    /** Idempotently closes the [LumenPrismGlass] and releases the `"background"` property slot. */
    override fun close() {
        ui.assertOwner()
        val current = prism ?: return
        prism = null
        lastOptions = null
        lastPalette = null
        val lease = ownership; ownership = null
        val callback = onClosed; onClosed = null
        val failure = LumenBridgeSupport.closeRegistrationParts(current, lease, callback, this)
        failure?.let { throw it }
    }
}
