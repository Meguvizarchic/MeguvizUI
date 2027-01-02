// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui

import android.content.Context
import android.view.View
import android.view.ViewGroup

/** Restricts nested [io.github.jichuo1.meguviz.ui.widgets.ParentScope] DSL receivers so outer scopes cannot be invoked accidentally. */
@DslMarker
@Target(AnnotationTarget.CLASS, AnnotationTarget.TYPE)
annotation class UiDsl

/**
 * Process-local identity. Overflow replaces the domain instead of reviving old tokens.
 * Owner-thread only: the cached token is safe because every caller is guarded by the session's
 * owner check, and the cache self-heals if the fields are ever changed behind [advance].
 */
class EpochDomain {
    private var identity = Any()
    private var epoch = 0L
    private var cachedIdentity: Any = identity
    private var cachedEpoch = epoch
    private var cachedToken = EpochToken(identity, epoch)

    /** EpochToken is immutable and compared by identity+epoch, so the current token can be cached. */
    fun token(): EpochToken {
        if (cachedIdentity !== identity || cachedEpoch != epoch) {
            cachedIdentity = identity
            cachedEpoch = epoch
            cachedToken = EpochToken(identity, epoch)
        }
        return cachedToken
    }

    fun advance() {
        if (epoch == Long.MAX_VALUE) { identity = Any(); epoch = 0 } else epoch++
        cachedIdentity = identity
        cachedEpoch = epoch
        cachedToken = EpochToken(identity, epoch)
    }
}

class EpochToken internal constructor(private val identity: Any, private val epoch: Long) {
    override fun equals(other: Any?): Boolean = other is EpochToken && identity === other.identity && epoch == other.epoch
    override fun hashCode(): Int = 31 * System.identityHashCode(identity) + epoch.hashCode()
}

/** A bridge supplies its authority through closures; UI does not increment an upstream epoch. */
class ResourceAuthority(val capture: () -> Any, val isCurrent: (Any) -> Boolean)

/**
 * Preserves the caller's actual themed [context] and optional upstream [resourceAuthority].
 *
 * MeguvizUI never silently replaces [context] with `applicationContext`.
 */
class CreationEnvironment(
    val context: Context,
    val resourceOwner: String = "application",
    val resourceAuthority: ResourceAuthority? = null,
)

/** Direct factory creating an unparented [View] from a [CreationEnvironment]; no reflection or fallback. */
fun interface ViewFactory<V : View> { fun create(environment: CreationEnvironment): V }

/** Stable component identity (`id`, `viewClass`, positive `schema`) shared by mounts, plans, and registries. */
class ComponentType<V : View>(val id: String, val viewClass: Class<V>, val schema: Int = 1) {
    init {
        require(id.isNotBlank()) { "ComponentType id must not be blank" }
        require(schema > 0) { "ComponentType schema must be > 0, got $schema for id='$id'" }
    }
}

/**
 * Non-blank sibling key scoped to its immediate parent `ViewGroup`.
 *
 * Java callers can pass plain `String` keys through `ParentScope`'s `@JvmOverloads` overloads,
 * which wrap into [ViewKey] with identical validation and zero extra object allocation.
 */
@JvmInline
value class ViewKey(val value: String) {
    init {
        require(value.isNotBlank()) { "ViewKey value must not be blank" }
    }
}

/** LP is invariant: a LinearLayout policy cannot accept FrameLayout parameters. */
interface ParentPolicy<P : ViewGroup, LP : ViewGroup.LayoutParams> {
    fun attach(parent: P, child: View, params: LP) { parent.addView(child, params) }
}

/** Ownership of a node's native [View]: [CREATED] and [TRANSFERRED] detach on release; [BORROWED] stays caller-owned. */
enum class NativeOwnership { CREATED, BORROWED, TRANSFERRED }

/** Snapshot of node binding, session attach, and optional theme/resource epochs checked via [isCurrent]. */
class BindingToken internal constructor(internal val current: () -> Boolean) {
    /** Returns true while the captured binding, attach, and optional resource/theme epochs remain current. */
    fun isCurrent(): Boolean = current()
}

/**
 * Strongly typed handle to a node owned or borrowed by a [UiSession].
 *
 * Owner-thread only. Do not retain past [UiSession.release] or [UiSession.close], and never store
 * derived bindings in a `WeakHashMap<View, ...>` (they indirectly retain the native View).
 */
class ViewRef<V : View> internal constructor(
    internal val session: UiSession,
    internal val identity: Long,
    val key: ViewKey,
    val component: ComponentType<V>,
) {
    /** Owner thread only; fails after this node or its session is released. */
    fun get(): V = session.resolve(this)

    /** Captures a [BindingToken] valid until rebind, release, detach, or (when [resources] is true) theme/resource invalidation. */
    fun token(resources: Boolean = false): BindingToken = session.token(this, resources)

    /**
     * Fluent shorthand for [UiSession.bind] on the owning session. The delegate performs the exact
     * active/resolve/property-conflict checks and cleanup registration; no lifecycle step is skipped.
     */
    fun <T> bind(property: PropertySpec<V, T>): PropertyBinding<V, T> = session.bind(this, property)
}
