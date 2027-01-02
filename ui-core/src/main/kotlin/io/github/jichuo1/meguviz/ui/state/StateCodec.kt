// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.state

private fun normalizeDecimal(value: Double): Double {
    require(value.isFinite()) { "StateValue.Decimal must be finite, got $value" }
    return if (value == 0.0) 0.0 else value
}

/** Closed, immutable pure-data values. No Parcelable, Context, lambda, receiver or epoch. */
sealed interface StateValue {
    data class Text(val value: String) : StateValue
    data class Integer(val value: Long) : StateValue
    class Decimal(value: Double) : StateValue {
        val value: Double = normalizeDecimal(value)
        operator fun component1(): Double = value
        fun copy(value: Double = this.value): Decimal = Decimal(value)
        override fun equals(other: Any?): Boolean =
            this === other || (other is Decimal && value.toBits() == other.value.toBits())
        override fun hashCode(): Int = value.hashCode()
        override fun toString(): String = "Decimal(value=$value)"
    }
    data class Flag(val value: Boolean) : StateValue
    data object Empty : StateValue
    class Sequence(values: List<StateValue>) : StateValue {
        val values: List<StateValue> = java.util.Collections.unmodifiableList(
            ArrayList<StateValue>(values.size).also { copy ->
                for (i in values.indices) {
                    copy.add(
                        java.util.Objects.requireNonNull(
                            values[i],
                            "StateValue.Sequence element[$i] must not be null",
                        ),
                    )
                }
            },
        )
        override fun equals(other: Any?): Boolean = this === other || (other is Sequence && values == other.values)
        override fun hashCode(): Int = values.hashCode()
        override fun toString(): String = "Sequence(values=$values)"
    }
    class Record(values: Map<String, StateValue>) : StateValue {
        val values: Map<String, StateValue> = java.util.Collections.unmodifiableMap(
            LinkedHashMap<String, StateValue>(values.size * 2 + 1).also { copy ->
                for (entry in values.entries) {
                    val key = java.util.Objects.requireNonNull(
                        entry.key,
                        "StateValue.Record key must not be null",
                    )
                    val value = java.util.Objects.requireNonNull(
                        entry.value,
                        "StateValue.Record value for key '$key' must not be null",
                    )
                    copy[key] = value
                }
            },
        )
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
    init {
        require(codecId.isNotBlank()) { "EncodedState codecId must not be blank" }
        require(version > 0) { "EncodedState version must be > 0, got $version for codec '$codecId'" }
    }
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
    init {
        require(path.isNotBlank()) { "NodeIdentity path must not be blank" }
        require(component.isNotBlank()) { "NodeIdentity component must not be blank for path='$path'" }
        require(schema > 0) { "NodeIdentity schema must be > 0, got $schema for path='$path', component='$component'" }
    }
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
            require(id in 1..MAX_STABLE_ID) { "Stable IDs must be in the generated-ID range (got $id for path='${identity.path}')" }
            if (!usedIds.add(id)) {
                throw IllegalArgumentException(
                    "Duplicate native ID: ${ids.entries.groupBy({ it.value }, { it.key.path }).filterValues { it.size > 1 }} (id -> stable paths). Every stable path needs its own id."
                )
            }
            require(byPath.put(identity.path, identity) == null) { "Duplicate stable path: '${identity.path}'" }
        }
    }

    fun idFor(identity: NodeIdentity, occupied: Set<Int> = emptySet()): Int {
        val oldIdentity = byPath[identity.path]
        require(oldIdentity == null || oldIdentity == identity) {
            "Component type/schema changed for path='${identity.path}': old=$oldIdentity, new=$identity; explicitly rebuild its saved identity"
        }
        ids[identity]?.let {
            require(it !in occupied) { "Restored ID $it for path='${identity.path}' conflicts with native View" }
            return it
        }
        var candidate = if (nextId > MAX_STABLE_ID) 1 else nextId
        var scanned = 0
        while (candidate in usedIds || candidate in occupied) {
            scanned++
            check(scanned < MAX_STABLE_ID) { "Stable View IDs exhausted (requested path='${identity.path}')" }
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

    internal fun clear() {
        ids.clear()
        byPath.clear()
        usedIds.clear()
        nextId = 1
    }

    fun snapshot(): Map<NodeIdentity, Int> = ids.toMap()
}
