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
import io.github.jichuo1.meguviz.ui.scheduler.SubmitResult
import io.github.jichuo1.meguviz.ui.scheduler.StateSlot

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

enum class PropertyOwnership { EXCLUSIVE, SHARED_READ, ALWAYS_WRITE }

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
        require(id.isNotBlank())
        require(ownership != PropertyOwnership.SHARED_READ || read != null) { "Shared comparison requires a live getter" }
    }
}

class PropertyBinding<V : View, T> internal constructor(
    private val ref: ViewRef<V>,
    spec: PropertySpec<V, T>,
    release: () -> Unit,
) : AutoCloseable {
    private class Applied<T>(val value: T)
    private var applied: Applied<T>? = null
    private var closed = false
    private var property: PropertySpec<V, T>? = spec
    private var releaseAction: (() -> Unit)? = release
    private val slot = StateSlot(ref.identity, spec.id)
    private var validityToken: BindingToken? = null
    private var validity: (() -> Boolean)? = null
    var writes: Long = 0; private set
    var skips: Long = 0; private set

    fun invalidate() { ref.session.assertOwner(); applied = null }

    fun submit(value: T): SubmitResult {
        ref.session.assertOwner()
        check(!closed) { "Binding closed: this property binding was already released (its view ref or session was released or closed), so submit() is refused. Bind the property again on a live view ref." }
        val spec = checkNotNull(property)
        val snapshot = spec.snapshot(value)
        val valid = validityOf(ref.token(resources = spec.resourceSensitive))
        val action = { apply(snapshot) }
        return if (spec.coalescible) ref.session.scheduler.submitState(slot, valid, action)
        else ref.session.scheduler.submitCommand(valid, action)
    }

    /** Used by ordered batches; the batch preserves calls and is not a transaction. */
    fun operation(value: T): ScheduledOperation {
        ref.session.assertOwner()
        check(!closed)
        val spec = checkNotNull(property)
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

    private fun apply(value: T) {
        val spec = checkNotNull(property)
        val view = ref.get()
        val equals = if (spec.comparisonAllowed(view)) spec.equivalent else null
        if (closed) return
        // Only ownership modes that keep a cache can compare; a read is only worth its cost then.
        // Keep the `when` form: the compiler emits PropertyBinding$WhenMappings for it, which is
        // part of the published API baseline.
        val previous: Applied<T>? = when (spec.ownership) {
            PropertyOwnership.EXCLUSIVE -> applied
            PropertyOwnership.SHARED_READ -> if (equals != null) Applied(spec.read!!.invoke(view)) else null
            PropertyOwnership.ALWAYS_WRITE -> null
        }
        if (closed) return
        if (equals != null && previous != null && equals(previous.value, value)) { skips++; return }
        if (closed) return
        spec.write(view, value)
        writes++
        if (closed) return
        // Only EXCLUSIVE keeps a cache for the next comparison; a read-back for the other modes
        // would be dead work (the value is never read).
        if (spec.ownership == PropertyOwnership.EXCLUSIVE) {
            val confirmed = spec.snapshot(spec.read?.invoke(view) ?: value)
            if (!closed) applied = Applied(confirmed)
        }
    }

    override fun close() {
        ref.session.assertOwner()
        if (closed) return
        closed = true
        applied = null
        property = null
        validityToken = null
        validity = null
        val release = releaseAction
        releaseAction = null
        try { release?.invoke() } finally { ref.session.discardForBindingClose() }
    }
}
