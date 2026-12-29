// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.state

/** Closed, immutable pure-data values. No Parcelable, Context, lambda, receiver or epoch. */
sealed interface StateValue {
    data class Text(val value: String) : StateValue
    data class Integer(val value: Long) : StateValue
    data class Decimal(val value: Double) : StateValue
    data class Flag(val value: Boolean) : StateValue
    data object Empty : StateValue
    class Sequence(values: List<StateValue>) : StateValue {
        val values: List<StateValue> = java.util.Collections.unmodifiableList(values.toList())
        override fun equals(other: Any?): Boolean = this === other || (other is Sequence && values == other.values)
        override fun hashCode(): Int = values.hashCode()
        override fun toString(): String = "Sequence(values=$values)"
    }
    class Record(values: Map<String, StateValue>) : StateValue {
        val values: Map<String, StateValue> = java.util.Collections.unmodifiableMap(values.toMap())
        override fun equals(other: Any?): Boolean = this === other || (other is Record && values == other.values)
        override fun hashCode(): Int = values.hashCode()
        override fun toString(): String = "Record(values=$values)"
    }
}

/** Versioned pure-data codec mapping application state [S] to and from [StateValue.Record]. */
interface StateCodec<S> {
    val id: String
    val version: Int
    fun encode(state: S): StateValue.Record
    /** Implement explicit migrations here; unknown versions must be rejected. */
    fun decode(version: Int, data: StateValue.Record): S
}

/** Version-tagged immutable [StateValue.Record] envelope produced by [StateCodec.snapshot]. */
data class EncodedState(val codecId: String, val version: Int, val data: StateValue.Record) {
    init { require(codecId.isNotBlank()); require(version > 0) }
    /** Decodes this payload with [codec]; rejects mismatched codec IDs. */
    fun <S> decode(codec: StateCodec<S>): S {
        require(codec.id == codecId) { "Wrong state codec: this state was encoded by codec '$codecId' but decode() was given codec '${codec.id}'. Decode it with the codec whose id matches." }
        return codec.decode(version, data)
    }
}

/** Encodes [state] into a versioned [EncodedState] envelope tagged with [StateCodec.id] and [StateCodec.version]. */
fun <S> StateCodec<S>.snapshot(state: S): EncodedState = EncodedState(id, version, encode(state))

/** Stable restoration key pairing a unique [path] with component id and positive [schema]. */
data class NodeIdentity(val path: String, val component: String, val schema: Int) {
    init { require(path.isNotBlank()); require(component.isNotBlank()); require(schema > 0) }
}

private const val MAX_STABLE_ID = 0x00ffffff

/** Persist the table. Sequential IDs are checked against both the table and the native tree. */
class StableIdStore(restored: Map<NodeIdentity, Int> = emptyMap()) {
    private val ids = restored.toMutableMap()
    private val byPath = HashMap<String, NodeIdentity>(ids.size * 2 + 1)
    private val usedIds = HashSet<Int>(ids.size * 2 + 1)
    private var nextId = 1

    init {
        for ((identity, id) in ids) {
            require(id in 1..MAX_STABLE_ID) { "Stable IDs must be in the generated-ID range" }
            if (!usedIds.add(id)) {
                throw IllegalArgumentException(
                    "Duplicate native ID: ${ids.entries.groupBy({ it.value }, { it.key.path }).filterValues { it.size > 1 }} (id -> stable paths). Every stable path needs its own id."
                )
            }
            require(byPath.put(identity.path, identity) == null) { "Duplicate stable path" }
        }
    }

    fun idFor(identity: NodeIdentity, occupied: Set<Int> = emptySet()): Int {
        val oldIdentity = byPath[identity.path]
        require(oldIdentity == null || oldIdentity == identity) { "Component type/schema changed; explicitly rebuild its saved identity" }
        ids[identity]?.let { require(it !in occupied) { "Restored ID conflicts with native View" }; return it }
        var candidate = if (nextId > MAX_STABLE_ID) 1 else nextId
        var scanned = 0
        while (candidate in usedIds || candidate in occupied) {
            scanned++
            check(scanned < MAX_STABLE_ID) { "Stable View IDs exhausted" }
            candidate = if (candidate >= MAX_STABLE_ID) 1 else candidate + 1
        }
        ids[identity] = candidate
        byPath[identity.path] = identity
        usedIds.add(candidate)
        nextId = if (candidate >= MAX_STABLE_ID) 1 else candidate + 1
        return candidate
    }

    fun rebuild(path: String) {
        val removedIdentity = byPath.remove(path) ?: return
        val removedId = ids.remove(removedIdentity)
        if (removedId != null) usedIds.remove(removedId)
    }

    fun snapshot(): Map<NodeIdentity, Int> = ids.toMap()
}
