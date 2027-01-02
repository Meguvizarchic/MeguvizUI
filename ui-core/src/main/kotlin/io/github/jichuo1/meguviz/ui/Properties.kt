// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui

import android.view.View
import io.github.jichuo1.meguviz.ui.scheduler.ScheduledOperation
import io.github.jichuo1.meguviz.ui.scheduler.StateSlot
import io.github.jichuo1.meguviz.ui.scheduler.SubmitResult

/** Declared visual/layout/structural side-effect mask for a [PropertySpec]; advisory only. */
@JvmInline
value class EffectMask(val bits: Int) {
    infix fun or(other: EffectMask) = EffectMask(bits or other.bits)
    companion object {
        val PAINT = EffectMask(1)
        val LAYOUT = EffectMask(2)
        val STRUCTURE = EffectMask(4)
        val SEMANTICS = EffectMask(8)
        val CONSERVATIVE = EffectMask(15)
    }
}

/**
 * Declares how [PropertyBinding] compares incoming values before invoking [PropertySpec.write]:
 * - [EXCLUSIVE]: caches the last confirmed value (reading back via [PropertySpec.read] if given).
 * - [SHARED_READ]: reads the live getter immediately before each write; requires [PropertySpec.read].
 * - [ALWAYS_WRITE]: never skips writes or caches a read-back (safest default for side effects).
 */
enum class PropertyOwnership { EXCLUSIVE, SHARED_READ, ALWAYS_WRITE }

private object PropertySentinels {
    val UNSET = Any()
}

/** Equality is opt-in. snapshot must detach mutable input; effects never suppress native setters. */
class PropertySpec<V : View, T>(
    val id: String,
    val effect: EffectMask = EffectMask.CONSERVATIVE,
    val ownership: PropertyOwnership = PropertyOwnership.ALWAYS_WRITE,
    val coalescible: Boolean = false,
    val equivalent: ((T, T) -> Boolean)? = null,
    val snapshot: (T) -> T = { it },
    val read: ((V) -> T)? = null,
    val comparisonAllowed: (V) -> Boolean = { true },
    val resourceSensitive: Boolean = false,
    val write: (V, T) -> Unit,
) {
    init {
        require(id.isNotBlank()) { "PropertySpec id must not be blank" }
        require(ownership != PropertyOwnership.SHARED_READ || read != null) { "Shared comparison requires a live getter" }
    }
}

/**
 * Owned handle binding a single [PropertySpec] slot on a [ViewRef].
 *
 * Owner-thread only. Bind once and reuse across frames: when [PropertySpec.coalescible] is `true`,
 * [submit] routes through the scheduler's internal zero-closure `submitStateWithValue` fast path
 * and reuses cached validity/apply closures. Do not store as a `WeakHashMap<View, ...>` value.
 */
class PropertyBinding<V : View, T> internal constructor(
    private val ref: ViewRef<V>,
    spec: PropertySpec<V, T>,
    release: () -> Unit,
) : AutoCloseable {
    private var applied: Any? = PropertySentinels.UNSET
    private var closed = false
    private var property: PropertySpec<V, T>? = spec
    private var releaseAction: (() -> Unit)? = release
    private val slot = StateSlot(ref.identity, spec.id)
    private var validityToken: BindingToken? = null
    private var validity: (() -> Boolean)? = null
    private var applyAction: ((T) -> Unit)? = null

    /** Number of times [PropertySpec.write] actually ran through this binding. */
    var writes: Long = 0; private set
    /** Number of writes skipped by [PropertySpec.equivalent] comparison. */
    var skips: Long = 0; private set

    /** Clears the [PropertyOwnership.EXCLUSIVE] confirmed-value cache so the next submit writes. */
    fun invalidate() { ref.session.assertOwner(); applied = PropertySentinels.UNSET }

    /**
     * Enqueues [value] on the owning [UiSession.scheduler] (main thread only).
     *
     * When [PropertySpec.coalescible] is `true`, merges by slot using the internal zero-closure
     * value path; otherwise preserves every call in FIFO command order. Inspect the returned
     * [SubmitResult] to handle capacity, pause, fault, or close rejections.
     */
    fun submit(value: T): SubmitResult {
        ref.session.assertOwner()
        check(!closed) { "Binding closed: this property binding was already released (its view ref or session was released or closed), so submit() is refused. Bind the property again on a live view ref." }
        val spec = checkNotNull(property) { "Binding closed: property spec unavailable for slot=$slot" }
        val snapshot = spec.snapshot(value)
        val valid = validityOf(ref.token(resources = spec.resourceSensitive))
        if (spec.coalescible) {
            val writer = applyAction ?: ({ pending: T -> apply(pending) }).also { applyAction = it }
            return ref.session.scheduler.submitStateWithValue(slot, valid, snapshot, writer)
        }
        return ref.session.scheduler.submitCommand(valid) { apply(snapshot) }
    }

    /** Used by ordered batches; the batch preserves calls and is not a transaction. */
    fun operation(value: T): ScheduledOperation {
        ref.session.assertOwner()
        check(!closed) { "Binding closed: this property binding was already released (its view ref or session was released or closed), so operation() is refused. Bind the property again on a live view ref." }
        val spec = checkNotNull(property) { "Binding closed: property spec unavailable for slot=$slot" }
        val snapshot = spec.snapshot(value)
        return ScheduledOperation(isValid = validityOf(ref.token(resources = spec.resourceSensitive)), action = { apply(snapshot) })
    }

    /**
     * The validity check queued with each update. It depends only on this binding and [token], so
     * while the session keeps returning the same token object the same function is queued again.
     */
    private fun validityOf(token: BindingToken): () -> Boolean {
        val reusable = validity
        if (reusable != null && validityToken === token) return reusable
        val fresh = { !closed && token.isCurrent() }
        validityToken = token
        validity = fresh
        return fresh
    }

    @Suppress("UNCHECKED_CAST")
    private fun apply(value: T) {
        val spec = checkNotNull(property) { "Binding closed: property spec unavailable during apply for slot=$slot" }
        val view = ref.get()
        val equals = if (spec.comparisonAllowed(view)) spec.equivalent else null
        if (closed) return
        // Keep the `when` form: the compiler emits PropertyBinding$WhenMappings for it, which is
        // part of the published API baseline.
        val skip = when (spec.ownership) {
            PropertyOwnership.EXCLUSIVE -> equals != null && applied !== PropertySentinels.UNSET && equals(applied as T, value)
            PropertyOwnership.SHARED_READ -> equals != null && equals(
                checkNotNull(spec.read) { "PropertySpec '${spec.id}' with SHARED_READ requires a live getter" }.invoke(view),
                value,
            )
            PropertyOwnership.ALWAYS_WRITE -> false
        }
        if (closed) return
        if (skip) { skips++; return }
        spec.write(view, value)
        writes++
        if (closed) return
        // Only EXCLUSIVE keeps a cache for the next comparison; a read-back for the other modes
        // would be dead work (the value is never read).
        if (spec.ownership == PropertyOwnership.EXCLUSIVE) {
            val confirmed = spec.snapshot(spec.read?.invoke(view) ?: value)
            if (!closed) applied = confirmed
        }
    }

    override fun close() {
        ref.session.assertOwner()
        if (closed) return
        closed = true
        applied = PropertySentinels.UNSET
        property = null
        validityToken = null
        validity = null
        applyAction = null
        val release = releaseAction
        releaseAction = null
        try { release?.invoke() } finally { ref.session.discardForBindingClose() }
    }
}
