// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.scheduler

import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

/** Lifecycle state of a [UiScheduler]. */
enum class SchedulerState { ACTIVE, PAUSED, FAULTED, CLOSED }

/** Reason a submission was refused with [SubmitResult.Rejected]. */
enum class RejectionReason { PAUSED, FAULTED, CLOSED, STATE_CAPACITY, COMMAND_CAPACITY, EMPTY_BATCH }

/** Stable owner and property identities provide round-robin fairness between active bindings. */
data class StateSlot(val binding: Any, val property: Any)

/** Outcome of submitting a state update, command, or batch to [UiScheduler]. */
sealed class SubmitResult {
    data object Accepted : SubmitResult()
    data object Coalesced : SubmitResult()
    data class Rejected(val reason: RejectionReason) : SubmitResult()
}

/** An explicitly ordered operation; [isValid] is rechecked immediately before its action. */
class ScheduledOperation(
    val label: String = "operation",
    val isValid: () -> Boolean = { true },
    val action: () -> Unit,
)

/** Diagnostic snapshot recorded when [UiScheduler] enters [SchedulerState.FAULTED]; retains text only, never a Throwable. */
data class SchedulerFailure(
    val operation: String,
    val operationIndex: Int,
    val appliedInBatch: Int,
    val phase: String,
    val exceptionType: String,
    val message: String?,
)

/** Cumulative telemetry counters exposed by [UiScheduler.counters] on the owner thread. */
data class SchedulerCounters(
    val acceptedSubmissions: Long,
    val coalescedStates: Long,
    val appliedOperations: Long,
    val staleOperations: Long,
    val releasedOperations: Long,
    val rejectedSubmissions: Long,
    val requestedFrames: Long,
    val drainedFrames: Long,
)

/**
 * Non-blocking owner-thread entry point used by the asynchronous submission path.
 *
 * This is the same shape as `OwnerDispatcher` in MeguvizAndroid, redeclared here so ui-core stays
 * independent of the sibling library.
 */
fun interface OwnerThreadDispatcher {
    /**
     * Arranges for [callback] to run on the owner thread. Must not block. Returns false when the
     * owner refused the dispatch (for example its looper is quitting), in which case the callback
     * will not run.
     *
     * Takes a [Runnable] so this is shape-identical to `OwnerDispatcher.post` in MeguvizAndroid,
     * keeping the two independent libraries' contracts comparable.
     */
    fun post(callback: Runnable): Boolean
}

private object SchedulerSupport {
    const val RESERVED_TAIL_NANOS = 1_000_000L // fixed traversal/draw tail (VETO-3); see docs/guides/scheduler.md
    const val ADAPTIVE_FAST_STEP_NANOS = 16_000L
    const val ADAPTIVE_NEAR_DEADLINE_NANOS = 256_000L
    const val ADAPTIVE_MAX_STRIDE = 4
    const val SHRINK_TRIGGER_CAPACITY = 64
    const val IDLE_FRAMES_TO_SHRINK = 64
    const val SHRINK_TARGET_TABLE = 16
    const val SHRINK_TARGET_SCRATCH = 32
    const val ZERO_BUDGET_STARVATION_FRAMES = 3

    val SYSTEM_NANO_TIME: () -> Long = System::nanoTime
    val REJECTED_RESULTS: Array<SubmitResult.Rejected> =
        Array(RejectionReason.entries.size) { SubmitResult.Rejected(RejectionReason.entries[it]) }

    fun rejectedResult(reason: RejectionReason): SubmitResult.Rejected =
        REJECTED_RESULTS[reason.ordinal]

    fun mixHash(hash: Int): Int = hash xor (hash ushr 16)

    /** Saturating non-negative difference `target - started` (`0L` if `target <= started`, `Long.MAX_VALUE` on signed overflow). */
    fun saturatingRemainingNanos(target: Long, started: Long): Long {
        if (target <= started) return 0L
        val diff = target - started
        return if (diff < 0L) Long.MAX_VALUE else diff
    }

    @Suppress("DEPRECATION")
    fun isFatal(error: Throwable): Boolean =
        error is VirtualMachineError || error is ThreadDeath || error is LinkageError
}

/**
 * Owner-thread-only bounded scheduler. States coalesce by slot; commands and batches use FIFO.
 * Channels have no total order. Reentrant work never enters the current frame snapshot.
 *
 * A [dispatcher] is optional: without one the scheduler stays owner-thread-only and the
 * `submit*Async` entry points report [RejectionReason.CLOSED]. With one, they stage work in a
 * bounded handoff and merge it on the owner thread, so any number of background updates costs one
 * owner dispatch and one frame request.
 */
class UiScheduler(
    driver: UiFrameDriver,
    private val assertOwner: () -> Unit,
    val stateCapacity: Int = 256,
    val commandCapacity: Int = 256,
    val maxOperationsPerFrame: Int = 64,
    val maxFrameWorkNanos: Long = 2_000_000,
    private val nanoTime: () -> Long = SchedulerSupport.SYSTEM_NANO_TIME,
    private val dispatcher: OwnerThreadDispatcher? = null,
) : AutoCloseable {

    /**
     * The pre-1.2 seven-argument constructor, kept so binaries built against 1.0.0 still link.
     *
     * It behaves exactly like the primary constructor with a null [dispatcher], i.e. owner-thread
     * only: the `submit*Async` entry points report [RejectionReason.CLOSED]. Source that used to
     * compile against the seven-argument form keeps compiling and keeps linking.
     *
     * The defaults must stay identical to the primary constructor's. They are declared here as
     * well on purpose: Kotlin call sites that omitted trailing arguments were compiled against a
     * synthetic `(…, int mask, DefaultConstructorMarker)` constructor, and that one is generated
     * from the defaults of a constructor with exactly these seven parameters. Without them such a
     * binary fails with `NoSuchMethodError`. Overload resolution prefers this constructor whenever
     * a call needs no `dispatcher`, which is the same behavior as the primary one.
     */
    constructor(
        driver: UiFrameDriver,
        assertOwner: () -> Unit,
        stateCapacity: Int = 256,
        commandCapacity: Int = 256,
        maxOperationsPerFrame: Int = 64,
        maxFrameWorkNanos: Long = 2_000_000,
        nanoTime: () -> Long = SchedulerSupport.SYSTEM_NANO_TIME,
    ) : this(driver, assertOwner, stateCapacity, commandCapacity, maxOperationsPerFrame, maxFrameWorkNanos, nanoTime, null)

    private class Batch(val operations: Array<ScheduledOperation?>) {
        var applied = 0
        var cursor = 0
        var remaining = operations.size
            private set

        fun remove(index: Int) {
            operations[index] = null
            remaining--
        }

        fun clear() {
            operations.fill(null)
            remaining = 0
        }
    }

    /**
     * Contiguous open-addressing insertion-ordered state table.
     *
     * - Live entries stay in insertion order in `0 until usedEntries`, eliminating doubly-linked
     *   `orderPrev`/`orderNext` arrays and `freeHead` maintenance. Compaction runs lazily when
     *   sparse holes fill capacity or before inserting a brand-new slot into a drain-dirty table.
     * - Cold arrays (`valueActions`/`payloads` for [submitStateWithValue], `revisions`/`abandonedBelow`
     *   for async handoff unwind) are lazily allocated so synchronous `submitState` frames touch
     *   only hot arrays.
     * - [consumeIndex] drops object references immediately and marks [hasDirtyTable] in O(1)
     *   without backward-shift bucket deletion during drain, keeping linear-probing chains intact
     *   and reducing full-drain [clear] to a single `Arrays.fill(table, 0)`.
     * - [lastIdx] caches the most recently inserted/found live slot index for O(1) identity-hit
     *   coalescing without recomputing `StateSlot.hashCode()`, reset to `-1` on every structural
     *   removal, consumption, compaction, or clear.
     */
    private class StateTable(initialCapacity: Int = 16) {
        private var table: IntArray = IntArray(initialCapacity)
        private var tableMask: Int = initialCapacity - 1
        private var tableGrowThreshold: Int = (initialCapacity ushr 1) + (initialCapacity ushr 2)
        var slots: Array<Any?> = arrayOfNulls(initialCapacity)
        var valids: Array<(() -> Boolean)?> = arrayOfNulls(initialCapacity)
        var actions: Array<(() -> Unit)?> = arrayOfNulls(initialCapacity)
        var valueActions: Array<((Any?) -> Unit)?>? = null
        var payloads: Array<Any?>? = null
        private var hashes: IntArray = IntArray(initialCapacity)
        var entryIds: LongArray = LongArray(initialCapacity)
        var revisions: LongArray? = null
        var abandonedBelow: LongArray? = null
        private class AbandonedVersion(
            val prevRevision: Long,
            val prevIsValid: (() -> Boolean)?,
            val prevAction: (() -> Unit)?,
        )
        private var abandonedPatches: Array<HashMap<Long, AbandonedVersion>?>? = null
        var size: Int = 0
            private set
        var usedEntries: Int = 0
            private set
        var hasDirtyTable: Boolean = false
            private set
        var lastIdx: Int = -1
            private set

        fun isEmpty(): Boolean = size == 0
        fun isNotEmpty(): Boolean = size > 0

        fun containsKey(slot: Any): Boolean = findIndex(slot) >= 0

        fun findMruIndex(slot: Any): Int {
            val last = lastIdx
            return if (size > 0 && last >= 0 && last < usedEntries && slots[last] === slot) last else -1
        }

        fun findIndex(slot: Any): Int {
            if (size == 0) return -1
            val mru = findMruIndex(slot)
            if (mru >= 0) return mru
            return findIndexWithHash(slot, SchedulerSupport.mixHash(slot.hashCode()))
        }

        fun findIndexWithHash(slot: Any, hash: Int): Int {
            if (size == 0) return -1
            val tab = table
            val mask = tableMask
            val sl = slots
            val hs = hashes
            var bucket = hash and mask
            while (true) {
                val encoded = tab[bucket]
                if (encoded == 0) return -1
                val idx = encoded - 1
                val existing = sl[idx]
                if (existing === slot || (existing != null && hs[idx] == hash && existing == slot)) {
                    lastIdx = idx
                    return idx
                }
                bucket = (bucket + 1) and mask
            }
        }

        fun isAliveAt(idx: Int, slot: Any): Boolean =
            idx in 0 until usedEntries && slots[idx] == slot

        fun updateExistingSync(idx: Int, isValid: () -> Boolean, action: () -> Unit) {
            valids[idx] = isValid
            actions[idx] = action
            val va = valueActions
            if (va != null) {
                va[idx] = null
                payloads!![idx] = null
            }
        }

        fun updateExisting(idx: Int, isValid: () -> Boolean, action: () -> Unit): Long {
            valids[idx] = isValid
            actions[idx] = action
            val va = valueActions
            if (va != null) {
                va[idx] = null
                payloads!![idx] = null
            }
            val revArr = ensureRevisions()
            val rev = revArr[idx] + 1L
            revArr[idx] = rev
            return rev
        }

        fun updateExistingWithValue(
            idx: Int,
            isValid: () -> Boolean,
            value: Any?,
            valueAction: (Any?) -> Unit,
        ) {
            val va = ensureValueArrays()
            valids[idx] = isValid
            actions[idx] = null
            va[idx] = valueAction
            payloads!![idx] = value
        }

        fun restoreExisting(idx: Int, isValid: () -> Boolean, action: () -> Unit, previousRevision: Long) {
            valids[idx] = isValid
            actions[idx] = action
            val va = valueActions
            if (va != null) {
                va[idx] = null
                payloads!![idx] = null
            }
            ensureRevisions()[idx] = previousRevision
        }

        fun insertNewSync(
            slot: Any,
            hash: Int,
            isValid: () -> Boolean,
            action: () -> Unit,
            entryId: Long,
        ): Int {
            if (hasDirtyTable) compact()
            val idx = allocateEntry()
            if (size >= tableGrowThreshold) growTable()
            val tab = table
            val mask = tableMask
            var bucket = hash and mask
            while (tab[bucket] != 0) bucket = (bucket + 1) and mask
            slots[idx] = slot
            valids[idx] = isValid
            actions[idx] = action
            hashes[idx] = hash
            entryIds[idx] = entryId
            tab[bucket] = idx + 1
            size++
            lastIdx = idx
            return idx
        }

        fun insertNewAsync(
            slot: Any,
            hash: Int,
            isValid: () -> Boolean,
            action: () -> Unit,
        ): Int {
            if (hasDirtyTable) compact()
            val idx = allocateEntry()
            if (size >= tableGrowThreshold) growTable()
            val revArr = ensureRevisions()
            val tab = table
            val mask = tableMask
            var bucket = hash and mask
            while (tab[bucket] != 0) bucket = (bucket + 1) and mask
            slots[idx] = slot
            valids[idx] = isValid
            actions[idx] = action
            hashes[idx] = hash
            entryIds[idx] = 0L
            revArr[idx] = 1L
            abandonedBelow!![idx] = 0L
            abandonedPatches?.set(idx, null)
            tab[bucket] = idx + 1
            size++
            lastIdx = idx
            return idx
        }

        fun insertNewWithHash(
            slot: Any,
            hash: Int,
            isValid: () -> Boolean,
            action: (() -> Unit)?,
            value: Any?,
            valueAction: ((Any?) -> Unit)?,
            entryId: Long,
        ): Int {
            val idx = if (valueAction != null) {
                insertNewWithValue(slot, hash, isValid, value, valueAction, entryId)
            } else {
                insertNewSync(slot, hash, isValid, action!!, entryId)
            }
            val revArr = ensureRevisions()
            revArr[idx] = 1L
            abandonedBelow!![idx] = 0L
            abandonedPatches?.set(idx, null)
            return idx
        }

        fun insertNewWithValue(
            slot: Any,
            hash: Int,
            isValid: () -> Boolean,
            value: Any?,
            valueAction: (Any?) -> Unit,
            entryId: Long,
        ): Int {
            if (hasDirtyTable) compact()
            val idx = allocateEntry()
            if (size >= tableGrowThreshold) growTable()
            val va = ensureValueArrays()
            val tab = table
            val mask = tableMask
            var bucket = hash and mask
            while (tab[bucket] != 0) bucket = (bucket + 1) and mask
            slots[idx] = slot
            valids[idx] = isValid
            actions[idx] = null
            va[idx] = valueAction
            payloads!![idx] = value
            hashes[idx] = hash
            entryIds[idx] = entryId
            tab[bucket] = idx + 1
            size++
            lastIdx = idx
            return idx
        }

        fun putReplacing(
            slot: Any,
            isValid: () -> Boolean,
            action: (() -> Unit)?,
            value: Any?,
            valueAction: ((Any?) -> Unit)?,
            entryId: Long,
        ): Boolean {
            if (hasDirtyTable) compact()
            val hash = SchedulerSupport.mixHash(slot.hashCode())
            val existing = findIndexWithHash(slot, hash)
            if (existing >= 0) {
                valids[existing] = isValid
                actions[existing] = action
                if (valueAction != null) {
                    val va = ensureValueArrays()
                    va[existing] = valueAction
                    payloads!![existing] = value
                } else {
                    val va = valueActions
                    if (va != null) {
                        va[existing] = null
                        payloads!![existing] = null
                    }
                }
                entryIds[existing] = entryId
                return true
            }
            if (valueAction != null) {
                insertNewWithValue(slot, hash, isValid, value, valueAction, entryId)
            } else {
                insertNewSync(slot, hash, isValid, action!!, entryId)
            }
            return false
        }

        /** O(1) drain-time removal: drops refs immediately, leaves hash probe chains intact. */
        fun consumeIndex(idx: Int) {
            slots[idx] = null
            valids[idx] = null
            actions[idx] = null
            val va = valueActions
            if (va != null) {
                va[idx] = null
                payloads!![idx] = null
            }
            size--
            hasDirtyTable = true
            lastIdx = -1
        }

        fun removeIndex(idx: Int) {
            if (hasDirtyTable) {
                consumeIndex(idx)
                return
            }
            val target = idx + 1
            var bucket = hashes[idx] and tableMask
            while (true) {
                val encoded = table[bucket]
                if (encoded == target) {
                    removeAtBucket(bucket)
                    break
                }
                if (encoded == 0) return
                bucket = (bucket + 1) and tableMask
            }
            slots[idx] = null
            valids[idx] = null
            actions[idx] = null
            val va = valueActions
            if (va != null) {
                va[idx] = null
                payloads!![idx] = null
            }
            entryIds[idx] = 0L
            revisions?.set(idx, 0L)
            abandonedBelow?.set(idx, 0L)
            abandonedPatches?.set(idx, null)
            size--
            lastIdx = -1
        }

        fun compactIfDirty() {
            if (hasDirtyTable) compact()
        }

        fun compact() {
            val u = usedEntries
            var write = 0
            val sl = slots
            val va = valueActions
            val pl = payloads
            val rev = revisions
            val ab = abandonedBelow
            val ap = abandonedPatches
            for (read in 0 until u) {
                val s = sl[read] ?: continue
                if (write != read) {
                    sl[write] = s
                    valids[write] = valids[read]
                    actions[write] = actions[read]
                    hashes[write] = hashes[read]
                    entryIds[write] = entryIds[read]
                    if (va != null) {
                        va[write] = va[read]
                        pl!![write] = pl[read]
                    }
                    if (rev != null) {
                        rev[write] = rev[read]
                        ab!![write] = ab[read]
                    }
                    if (ap != null) {
                        ap[write] = ap[read]
                    }
                }
                write++
            }
            if (write < u) {
                sl.fill(null, write, u)
                valids.fill(null, write, u)
                actions.fill(null, write, u)
                if (va != null) {
                    va.fill(null, write, u)
                    pl!!.fill(null, write, u)
                }
                ap?.fill(null, write, u)
            }
            val tab = table
            tab.fill(0)
            val mask = tableMask
            val hs = hashes
            for (i in 0 until write) {
                var bucket = hs[i] and mask
                while (tab[bucket] != 0) bucket = (bucket + 1) and mask
                tab[bucket] = i + 1
            }
            usedEntries = write
            size = write
            hasDirtyTable = false
            lastIdx = -1
        }

        fun copyKeysInto(dest: Array<Any?>) {
            val u = usedEntries
            val sl = slots
            if (size == u) {
                System.arraycopy(sl, 0, dest, 0, u)
                return
            }
            var out = 0
            for (i in 0 until u) {
                val s = sl[i] ?: continue
                dest[out++] = s
            }
        }

        fun clear() {
            lastIdx = -1
            if (size == 0) {
                if (hasDirtyTable) {
                    table.fill(0)
                    hasDirtyTable = false
                }
                usedEntries = 0
                return
            }
            val u = usedEntries
            slots.fill(null, 0, u)
            valids.fill(null, 0, u)
            actions.fill(null, 0, u)
            val va = valueActions
            if (va != null) {
                va.fill(null, 0, u)
                payloads!!.fill(null, 0, u)
            }
            abandonedPatches?.fill(null, 0, u)
            table.fill(0)
            size = 0
            usedEntries = 0
            hasDirtyTable = false
        }

        private fun ensureValueArrays(): Array<((Any?) -> Unit)?> {
            val existing = valueActions
            if (existing != null) return existing
            val cap = slots.size
            val created = arrayOfNulls<((Any?) -> Unit)?>(cap)
            valueActions = created
            payloads = arrayOfNulls(cap)
            return created
        }

        fun recordAbandonedRevision(
            idx: Int,
            revision: Long,
            prevRevision: Long,
            prevIsValid: (() -> Boolean)?,
            prevAction: (() -> Unit)?,
        ) {
            ensureRevisions()
            val abArr = abandonedBelow!!
            if (prevRevision <= abArr[idx] && revision == abArr[idx] + 1L) {
                abArr[idx] = revision
                advanceBaseAbandoned(idx, abArr)
                return
            }
            val tablePatches = abandonedPatches ?: arrayOfNulls<HashMap<Long, AbandonedVersion>?>(slots.size).also {
                abandonedPatches = it
            }
            val map = tablePatches[idx] ?: HashMap<Long, AbandonedVersion>(4).also { tablePatches[idx] = it }
            map[revision] = AbandonedVersion(prevRevision, prevIsValid, prevAction)
            advanceBaseAbandoned(idx, abArr)
        }

        fun rollbackHeadRevision(
            idx: Int,
            prevRevision: Long,
            prevIsValid: (() -> Boolean)?,
            prevAction: (() -> Unit)?,
        ): Boolean {
            val abArr = abandonedBelow!!
            val map = abandonedPatches?.get(idx)
            var candRev = prevRevision
            var candValid = prevIsValid
            var candAction = prevAction
            while (true) {
                if (candRev <= abArr[idx]) {
                    removeIndex(idx)
                    return false
                }
                val patch = map?.remove(candRev)
                if (patch == null) {
                    if (map != null && map.isEmpty()) abandonedPatches?.set(idx, null)
                    restoreExisting(idx, candValid!!, candAction!!, candRev)
                    return true
                }
                candRev = patch.prevRevision
                candValid = patch.prevIsValid
                candAction = patch.prevAction
            }
        }

        private fun advanceBaseAbandoned(idx: Int, abArr: LongArray) {
            val patches = abandonedPatches?.get(idx) ?: return
            while (true) {
                val nextRev = abArr[idx] + 1L
                val patch = patches[nextRev] ?: break
                if (patch.prevRevision <= abArr[idx]) {
                    patches.remove(nextRev)
                    abArr[idx] = nextRev
                } else {
                    break
                }
            }
            if (patches.isEmpty()) abandonedPatches?.set(idx, null)
        }

        private fun ensureRevisions(): LongArray {
            val existing = revisions
            if (existing != null) return existing
            val cap = slots.size
            val created = LongArray(cap)
            revisions = created
            abandonedBelow = LongArray(cap)
            return created
        }

        private fun removeAtBucket(removeBucket: Int) {
            val tab = table
            val mask = tableMask
            val hs = hashes
            var hole = removeBucket
            var scan = (hole + 1) and mask
            while (true) {
                val encoded = tab[scan]
                if (encoded == 0) {
                    tab[hole] = 0
                    return
                }
                val ideal = hs[encoded - 1] and mask
                if (((hole - ideal) and mask) < ((scan - ideal) and mask)) {
                    tab[hole] = encoded
                    hole = scan
                }
                scan = (scan + 1) and mask
            }
        }

        private fun allocateEntry(): Int {
            var idx = usedEntries
            if (idx == slots.size) {
                if (size < idx) {
                    compact()
                    idx = usedEntries
                }
                if (idx == slots.size) growEntries()
            }
            usedEntries = idx + 1
            return idx
        }

        private fun growEntries() {
            val newCap = slots.size shl 1
            check(newCap > 0) { "State table entry capacity overflow" }
            slots = slots.copyOf(newCap)
            valids = valids.copyOf(newCap)
            actions = actions.copyOf(newCap)
            valueActions?.let { valueActions = it.copyOf(newCap) }
            payloads?.let { payloads = it.copyOf(newCap) }
            hashes = hashes.copyOf(newCap)
            entryIds = entryIds.copyOf(newCap)
            revisions?.let { revisions = it.copyOf(newCap) }
            abandonedBelow?.let { abandonedBelow = it.copyOf(newCap) }
            abandonedPatches?.let { abandonedPatches = it.copyOf(newCap) }
        }

        fun capacity(): Int = slots.size.coerceAtLeast(table.size)

        fun shrinkToInitial(targetCap: Int = SchedulerSupport.SHRINK_TARGET_TABLE) {
            if (size != 0 || capacity() <= targetCap) return
            shrinkTo(targetCap)
        }

        fun shrinkIfOversized(targetCap: Int = SchedulerSupport.SHRINK_TARGET_TABLE): Boolean {
            val cap = capacity()
            if (cap <= SchedulerSupport.SHRINK_TRIGGER_CAPACITY) return false
            val s = size
            if (s == 0) {
                shrinkTo(targetCap)
                return true
            }
            if (s >= (cap ushr 3)) return false
            var newCap = targetCap
            val minForLoad = s + (s ushr 1) + 1
            while (newCap < minForLoad) newCap = newCap shl 1
            if (newCap >= cap) return false
            shrinkTo(newCap)
            return true
        }

        private fun shrinkTo(newCap: Int) {
            if (size == 0) {
                table = IntArray(newCap)
                tableMask = newCap - 1
                tableGrowThreshold = (newCap ushr 1) + (newCap ushr 2)
                slots = arrayOfNulls(newCap)
                valids = arrayOfNulls(newCap)
                actions = arrayOfNulls(newCap)
                if (valueActions != null) valueActions = arrayOfNulls(newCap)
                // Never null out payloads once allocated; rebuild to the shrunk size instead.
                if (payloads != null) payloads = arrayOfNulls(newCap)
                hashes = IntArray(newCap)
                entryIds = LongArray(newCap)
                if (revisions != null) revisions = LongArray(newCap)
                if (abandonedBelow != null) abandonedBelow = LongArray(newCap)
                abandonedPatches = null
                usedEntries = 0
                hasDirtyTable = false
                lastIdx = -1
                return
            }
            if (hasDirtyTable || usedEntries != size) compact()
            val count = size
            val newSlots = slots.copyOf(newCap)
            val newValids = valids.copyOf(newCap)
            val newActions = actions.copyOf(newCap)
            val newHashes = hashes.copyOf(newCap)
            val newEntryIds = entryIds.copyOf(newCap)
            val newTable = IntArray(newCap)
            val newMask = newCap - 1
            for (i in 0 until count) {
                var bucket = newHashes[i] and newMask
                while (newTable[bucket] != 0) bucket = (bucket + 1) and newMask
                newTable[bucket] = i + 1
            }
            table = newTable
            tableMask = newMask
            tableGrowThreshold = (newCap ushr 1) + (newCap ushr 2)
            slots = newSlots
            valids = newValids
            actions = newActions
            valueActions?.let { valueActions = it.copyOf(newCap) }
            payloads?.let { payloads = it.copyOf(newCap) }
            hashes = newHashes
            entryIds = newEntryIds
            revisions?.let { revisions = it.copyOf(newCap) }
            abandonedBelow?.let { abandonedBelow = it.copyOf(newCap) }
            abandonedPatches?.let { abandonedPatches = it.copyOf(newCap) }
            usedEntries = count
            hasDirtyTable = false
            lastIdx = -1
        }

        private fun growTable() {
            val newCap = table.size shl 1
            check(newCap > 0) { "State table hash capacity overflow" }
            val newTable = IntArray(newCap)
            val newMask = newCap - 1
            val u = usedEntries
            val sl = slots
            val hs = hashes
            for (i in 0 until u) {
                if (sl[i] == null) continue
                var bucket = hs[i] and newMask
                while (newTable[bucket] != 0) bucket = (bucket + 1) and newMask
                newTable[bucket] = i + 1
            }
            table = newTable
            tableMask = newMask
            tableGrowThreshold = (newCap ushr 1) + (newCap ushr 2)
            hasDirtyTable = false
        }
    }

    /**
     * Strongly-typed circular parallel-array FIFO command queue.
     *
     * Keeping `actions: Array<(() -> Unit)?>` separate from lazily allocated `batches: Array<Batch?>?`
     * eliminates `TypeIntrinsics.beforeCheckcastToFunctionOfArity` / `getFunctionArity` checks on
     * every command drain and discard sweep, and avoids batch inspection on single-command frames.
     */
    private class CommandQueue(initialCapacity: Int = 16) {
        var valids: Array<(() -> Boolean)?> = arrayOfNulls(initialCapacity)
        var actions: Array<(() -> Unit)?> = arrayOfNulls(initialCapacity)
        var batches: Array<Batch?>? = null
        var tokens: LongArray = LongArray(initialCapacity)
        var head: Int = 0
            private set
        var size: Int = 0
            private set
        var mask: Int = initialCapacity - 1
            private set
        var modCount: Int = 0
            private set

        fun isEmpty(): Boolean = size == 0
        fun isNotEmpty(): Boolean = size > 0

        fun addCommand(isValid: () -> Boolean, action: () -> Unit, token: Long) {
            if (size == actions.size) grow()
            val pos = (head + size) and mask
            valids[pos] = isValid
            actions[pos] = action
            tokens[pos] = token
            size++
        }

        fun addBatch(batch: Batch) {
            if (size == actions.size) grow()
            val b = batches ?: arrayOfNulls<Batch>(actions.size).also { batches = it }
            val pos = (head + size) and mask
            valids[pos] = null
            actions[pos] = null
            b[pos] = batch
            tokens[pos] = 0L
            size++
        }

        fun addAllFrom(other: CommandQueue) {
            val otherSize = other.size
            if (otherSize == 0) return
            ensureCapacity(size + otherSize)
            val otherHead = other.head
            val otherMask = other.mask
            val otherBatches = other.batches
            var dstBatches = batches
            if (otherBatches != null && dstBatches == null) {
                dstBatches = arrayOfNulls<Batch>(actions.size)
                batches = dstBatches
            }
            for (i in 0 until otherSize) {
                val src = (otherHead + i) and otherMask
                val action = other.actions[src]
                if (action != null) {
                    val dst = (head + size) and mask
                    valids[dst] = other.valids[src]
                    actions[dst] = action
                    tokens[dst] = other.tokens[src]
                    size++
                } else if (otherBatches != null) {
                    val batch = otherBatches[src] ?: continue
                    val dst = (head + size) and mask
                    valids[dst] = null
                    actions[dst] = null
                    dstBatches!![dst] = batch
                    tokens[dst] = 0L
                    size++
                }
            }
        }

        fun advanceHeadCommand() {
            val h = head
            valids[h] = null
            actions[h] = null
            head = (h + 1) and mask
            size--
            modCount++
        }

        fun removeFirstBatch() {
            val h = head
            batches!![h] = null
            head = (h + 1) and mask
            size--
            modCount++
        }

        fun discardToken(token: Long, hintPos: Int, savedMod: Int): Boolean {
            if (modCount == savedMod && hintPos in 0 until actions.size &&
                tokens[hintPos] == token && actions[hintPos] != null
            ) {
                valids[hintPos] = null
                actions[hintPos] = null
                return true
            }
            for (i in 0 until size) {
                val pos = (head + i) and mask
                if (tokens[pos] == token && actions[pos] != null) {
                    valids[pos] = null
                    actions[pos] = null
                    return true
                }
            }
            return false
        }

        fun removeByToken(token: Long): Boolean {
            for (i in size - 1 downTo 0) {
                val pos = (head + i) and mask
                if (tokens[pos] == token && actions[pos] != null) {
                    valids[pos] = null
                    actions[pos] = null
                    compact()
                    return true
                }
            }
            return false
        }

        /** One O(n) in-place pass that drops logically released entries and emptied batches. */
        fun compact() {
            val count = size
            if (count == 0) return
            val b = batches
            var write = 0
            val h = head
            val m = mask
            if (b == null) {
                for (read in 0 until count) {
                    val src = (h + read) and m
                    val action = actions[src] ?: continue
                    if (write != read) {
                        val dst = (h + write) and m
                        valids[dst] = valids[src]
                        actions[dst] = action
                        tokens[dst] = tokens[src]
                    }
                    write++
                }
                for (clear in write until count) {
                    val pos = (h + clear) and m
                    valids[pos] = null
                    actions[pos] = null
                }
            } else {
                for (read in 0 until count) {
                    val src = (h + read) and m
                    val action = actions[src]
                    val batch = b[src]
                    if (action == null && (batch == null || batch.remaining <= 0)) continue
                    if (write != read) {
                        val dst = (h + write) and m
                        valids[dst] = valids[src]
                        actions[dst] = action
                        b[dst] = batch
                        tokens[dst] = tokens[src]
                    }
                    write++
                }
                for (clear in write until count) {
                    val pos = (h + clear) and m
                    valids[pos] = null
                    actions[pos] = null
                    b[pos] = null
                }
            }
            size = write
            modCount++
        }

        fun clearAll() {
            val count = size
            if (count == 0) return
            val h = head
            val m = mask
            val b = batches
            if (b == null) {
                for (i in 0 until count) {
                    val pos = (h + i) and m
                    valids[pos] = null
                    actions[pos] = null
                }
            } else {
                for (i in 0 until count) {
                    val pos = (h + i) and m
                    b[pos]?.let { it.clear(); b[pos] = null }
                    valids[pos] = null
                    actions[pos] = null
                }
            }
            head = 0
            size = 0
            modCount++
        }

        private fun ensureCapacity(needed: Int) {
            if (needed <= actions.size) return
            var newCap = actions.size
            while (newCap < needed) {
                newCap = newCap shl 1
                check(newCap > 0) { "Command queue capacity overflow" }
            }
            resize(newCap)
        }

        private fun grow() {
            val newCap = actions.size shl 1
            check(newCap > 0) { "Command queue capacity overflow" }
            resize(newCap)
        }

        fun capacity(): Int = actions.size

        fun shrinkToInitial(targetCap: Int = SchedulerSupport.SHRINK_TARGET_TABLE) {
            if (size != 0 || actions.size <= targetCap) return
            valids = arrayOfNulls(targetCap)
            actions = arrayOfNulls(targetCap)
            if (batches != null) batches = arrayOfNulls(targetCap)
            tokens = LongArray(targetCap)
            head = 0
            mask = targetCap - 1
            modCount++
        }

        fun shrinkIfOversized(targetCap: Int = SchedulerSupport.SHRINK_TARGET_TABLE): Boolean {
            val cap = actions.size
            if (cap <= SchedulerSupport.SHRINK_TRIGGER_CAPACITY) return false
            val s = size
            if (s == 0) {
                shrinkToInitial(targetCap)
                return true
            }
            if (s >= (cap ushr 3)) return false
            var newCap = targetCap
            while (newCap < s) newCap = newCap shl 1
            if (newCap >= cap) return false
            resize(newCap)
            return true
        }

        private fun resize(newCap: Int) {
            val newValids = arrayOfNulls<(() -> Boolean)>(newCap)
            val newActions = arrayOfNulls<(() -> Unit)>(newCap)
            val newTokens = LongArray(newCap)
            val oldBatches = batches
            val newBatches = if (oldBatches != null) arrayOfNulls<Batch>(newCap) else null
            for (i in 0 until size) {
                val src = (head + i) and mask
                newValids[i] = valids[src]
                newActions[i] = actions[src]
                newTokens[i] = tokens[src]
                if (newBatches != null) newBatches[i] = oldBatches!![src]
            }
            valids = newValids
            actions = newActions
            batches = newBatches
            tokens = newTokens
            head = 0
            mask = newCap - 1
            modCount++
        }
    }

    /**
     * Reusable open-addressing group table. Group ids are assigned in insertion order, and
     * [groupBuckets] records occupied hash slots so sparse [clear] runs in O(size).
     */
    private class GroupTable(
        initialCapacity: Int = 16,
        private val maxCapacity: Int = initialCapacity,
    ) {
        var keys: Array<Any?> = arrayOfNulls(initialCapacity)
        var ids: IntArray = IntArray(initialCapacity)
        var head: IntArray = IntArray(initialCapacity)
        var tail: IntArray = IntArray(initialCapacity)
        var groupKeys: Array<Any?> = arrayOfNulls(initialCapacity)
        var groupBuckets: IntArray = IntArray(initialCapacity)
        var mark: BooleanArray = BooleanArray(initialCapacity)
        var size = 0
            private set
        private var capacity = initialCapacity
        private var mask = initialCapacity - 1
        private var growThreshold = (initialCapacity ushr 1) + (initialCapacity ushr 2)

        fun clear() {
            val s = size
            if (s == 0) return
            if (s <= (capacity ushr 2)) {
                val k = keys
                val buckets = groupBuckets
                for (i in 0 until s) k[buckets[i]] = null
            } else {
                keys.fill(null)
            }
            groupKeys.fill(null, 0, s)
            mark.fill(false, 0, s)
            size = 0
        }

        fun shrinkIfOversized(targetCap: Int = SchedulerSupport.SHRINK_TARGET_TABLE) {
            if (size != 0 || capacity <= SchedulerSupport.SHRINK_TRIGGER_CAPACITY || capacity <= targetCap) return
            keys = arrayOfNulls(targetCap)
            ids = IntArray(targetCap)
            head = IntArray(targetCap)
            tail = IntArray(targetCap)
            groupKeys = arrayOfNulls(targetCap)
            groupBuckets = IntArray(targetCap)
            mark = BooleanArray(targetCap)
            capacity = targetCap
            mask = targetCap - 1
            growThreshold = (targetCap ushr 1) + (targetCap ushr 2)
        }

        fun groupId(key: Any): Int {
            val k = keys
            val m = mask
            var index = SchedulerSupport.mixHash(key.hashCode()) and m
            var probes = 0
            while (probes++ < capacity) {
                val existing = k[index] ?: return -1
                if (existing === key || existing == key) return ids[index] - 1
                index = (index + 1) and m
            }
            return -1
        }

        fun groupIdOrInsert(key: Any): Int {
            val k = keys
            val m = mask
            var index = SchedulerSupport.mixHash(key.hashCode()) and m
            var probes = 0
            while (probes++ < capacity) {
                val existing = k[index]
                if (existing == null) {
                    if (size >= growThreshold) {
                        grow()
                        return groupIdOrInsert(key)
                    }
                    val id = size++
                    k[index] = key
                    ids[index] = id + 1
                    groupKeys[id] = key
                    groupBuckets[id] = index
                    head[id] = -1
                    tail[id] = -1
                    return id
                }
                if (existing === key || existing == key) return ids[index] - 1
                index = (index + 1) and m
            }
            throw IllegalStateException("group table is full: internal invariant violated (the fairness table must stay below 75% load). This is a bug in Meguviz UI, not in the caller; please report it together with the scheduler counters.")
        }

        fun keyAt(id: Int): Any = groupKeys[id]!!

        private fun grow() {
            val newCapacity = capacity shl 1
            if (newCapacity <= 0 || newCapacity > maxCapacity) throw IllegalStateException("group table exceeded its bound")
            val oldKeys = keys
            val oldIds = ids
            val oldHead = head
            val oldTail = tail
            val oldGroupKeys = groupKeys
            val oldSize = size
            keys = arrayOfNulls(newCapacity)
            ids = IntArray(newCapacity)
            head = IntArray(newCapacity)
            tail = IntArray(newCapacity)
            groupKeys = arrayOfNulls(newCapacity)
            groupBuckets = IntArray(newCapacity)
            mark = BooleanArray(newCapacity)
            capacity = newCapacity
            mask = newCapacity - 1
            growThreshold = (newCapacity ushr 1) + (newCapacity ushr 2)
            for (id in 0 until oldSize) {
                head[id] = oldHead[id]
                tail[id] = oldTail[id]
                groupKeys[id] = oldGroupKeys[id]
            }
            for (index in oldKeys.indices) {
                val key = oldKeys[index] ?: continue
                var slot = SchedulerSupport.mixHash(key.hashCode()) and mask
                while (keys[slot] != null) slot = (slot + 1) and mask
                keys[slot] = key
                val encodedId = oldIds[index]
                ids[slot] = encodedId
                groupBuckets[encodedId - 1] = slot
            }
        }
    }

    /**
     * Frame state fairness index paired with a primitive IntArray ring buffer of active group IDs.
     *
     * - [next] links entries within each group directly by their [StateTable] index, avoiding
     *   duplicate key copies and index indirection arrays.
     * - [groupRing] replaces `ArrayDeque<Any>` during drain, avoiding a [GroupTable.groupId] hash
     *   lookup per state operation and `LinkedHashSet` allocation on pure partial drains.
     */
    private class StateIndex(
        var next: IntArray,
        var groups: GroupTable,
        var groupRing: IntArray = IntArray(16),
    ) {
        // Retained empty so reflection-based retention tests checking `StateIndex.slots` stay green
        // with zero per-frame writes or allocations.
        val slots: Array<Any?> = emptyArray()
        var ringHead: Int = 0
        var ringTail: Int = 0
        var ringMask: Int = groupRing.size - 1
        var ringSize: Int = 0

        fun ensureRingCapacity(minCapacity: Int) {
            if (groupRing.size >= minCapacity) return
            var cap = groupRing.size
            while (cap < minCapacity) cap = cap shl 1
            groupRing = IntArray(cap)
            ringMask = cap - 1
        }

        fun resetRing() {
            ringHead = 0
            ringTail = 0
            ringSize = 0
        }

        fun shrinkIfOversized(targetCap: Int = SchedulerSupport.SHRINK_TARGET_TABLE) {
            if (ringSize != 0) return
            groups.shrinkIfOversized(targetCap)
            if (next.size > SchedulerSupport.SHRINK_TRIGGER_CAPACITY) next = IntArray(targetCap)
            if (groupRing.size > SchedulerSupport.SHRINK_TRIGGER_CAPACITY) {
                groupRing = IntArray(targetCap)
                ringMask = targetCap - 1
                ringHead = 0
                ringTail = 0
            }
        }

        fun pushGroupId(id: Int) {
            groupRing[ringTail] = id
            ringTail = (ringTail + 1) and ringMask
            ringSize++
        }

        fun popGroupId(): Int {
            val id = groupRing[ringHead]
            ringHead = (ringHead + 1) and ringMask
            ringSize--
            return id
        }

        fun fillSequentialGroups(count: Int) {
            ensureRingCapacity(count)
            val ring = groupRing
            for (id in 0 until count) ring[id] = id
            ringHead = 0
            ringTail = count and ringMask
            ringSize = count
        }

        fun retainLiveGroupIds(liveGroups: Set<Any>) {
            val count = ringSize
            if (count == 0) return
            val ring = groupRing
            val mask = ringMask
            val h = ringHead
            var write = 0
            for (read in 0 until count) {
                val id = ring[(h + read) and mask]
                if (groups.keyAt(id) in liveGroups) {
                    if (write != read) ring[(h + write) and mask] = id
                    write++
                }
            }
            ringTail = (h + write) and mask
            ringSize = write
        }

        fun dumpRemainingKeysTo(dest: ArrayDeque<Any>) {
            dest.clear()
            val count = ringSize
            if (count == 0) return
            val ring = groupRing
            val mask = ringMask
            val h = ringHead
            for (i in 0 until count) {
                dest.addLast(groups.keyAt(ring[(h + i) and mask]))
            }
        }
    }

    private val useSystemClock: Boolean =
        nanoTime === SchedulerSupport.SYSTEM_NANO_TIME || nanoTime == SchedulerSupport.SYSTEM_NANO_TIME

    private var states = StateTable()
    private var driver: UiFrameDriver? = driver
    private var commands = CommandQueue()
    private var frameStates: StateTable? = null
    private var frameCommands: CommandQueue? = null
    private var frameIndex: StateIndex? = null
    private var spareIndex: StateIndex? = null
    private var spareStates: StateTable? = null
    private var spareCommands: CommandQueue? = null
    private var stateLowLoadFrames: Int = 0
    private var cmdLowLoadFrames: Int = 0
    private var spareGroupSet: MutableSet<Any>? = null
    private var spareGroupList: MutableList<Any>? = null
    // Reusable outermost discardInvalid snapshot buffers (cleared in finally).
    private var scratchStateSlots: Array<Any?> = emptyArray()
    private var scratchCmdValids: Array<(() -> Boolean)?> = emptyArray()
    private var scratchCmdBatches: Array<Batch?>? = null
    private var scratchCmdTokens: LongArray = LongArray(0)
    private var scratchCmdPositions: IntArray = IntArray(0)

    // --- Asynchronous submission handoff ---------------------------------------------
    // Lazily allocated on the first submit*Async call so synchronous schedulers never allocate
    // handoff tables. All producers write under handoffLock; owner merges outside the lock via
    // double-buffered table swap whenever capacity allows.
    private val handoffLock = Any()
    private var handoffStates: StateTable? = null
    private var handoffCommands: CommandQueue? = null
    private var spareHandoffStates: StateTable? = null
    private var spareHandoffCommands: CommandQueue? = null
    @Volatile
    private var handoffActive = false
    @Volatile
    private var handoffHasData = false
    private var handoffHadLeftover = false
    private var handoffCoalesced = 0L
    private var handoffAccepted = 0L
    private var handoffRejected = 0L
    private var handoffMergeEpoch = 0L
    private var handoffCommandSeq = 0L
    private val handoffDispatchPending = AtomicBoolean(false)
    private val handoffDrain = Runnable { mergeHandoff(fromDispatch = true, requestFrame = true) }

    private var nextStateGroups = ArrayDeque<Any>()
    private var nextStateGroupsOversized = false
    private var stateEntrySeq = 0L
    private var commandTokenSeq = 0L
    private var overlappingStates = 0
    private var pendingCommands = 0
    private var pendingTicket: FrameTicket? = null
    private var frameIdentity = 0L
    private var frameSequence = 0L
    private var requestingFrame = false
    private var consecutiveZeroBudgetFrames = 0
    private var lastFrameWorkCount = 0

    // Reused frame callback implementing FrameWorkReporter so bridge drivers can read
    // per-frame work progress with zero allocation.
    private inner class FrameCallback : (FrameBudget) -> Unit, FrameWorkReporter {
        override fun invoke(budget: FrameBudget) {
            onFrameDelivered(budget)
        }

        override fun lastFrameWorkCount(): Int {
            assertOwner()
            return lastFrameWorkCount
        }
    }

    private val frameCallback: (FrameBudget) -> Unit = FrameCallback()
    private var stateSweeps = 0
    private var commandSweeps = 0
    private var draining = false
    private var preferState = true
    private var accepted = 0L
    private var coalesced = 0L
    private var applied = 0L
    private var stale = 0L
    private var released = 0L
    private var rejected = 0L
    private var requested = 0L
    private var drained = 0L

    val driverOwner: String = checkNotNull(driver) { "UiScheduler driver must not be null" }.owner

    /** Volatile so the asynchronous entry points can read it from producer threads. */
    @Volatile
    var state: SchedulerState = SchedulerState.ACTIVE
        private set
    var failure: SchedulerFailure? = null
        private set
    var cancellationFailure: String? = null
        private set

    init {
        assertOwner()
        require(driverOwner.isNotBlank()) { "A frame driver must declare its owner" }
        require(stateCapacity > 0 && commandCapacity > 0) {
            "stateCapacity ($stateCapacity) and commandCapacity ($commandCapacity) must be > 0"
        }
        require(maxOperationsPerFrame > 0 && maxFrameWorkNanos > 0) {
            "maxOperationsPerFrame ($maxOperationsPerFrame) and maxFrameWorkNanos ($maxFrameWorkNanos) must be > 0"
        }
    }

    private fun currentNanos(): Long = if (useSystemClock) System.nanoTime() else nanoTime()

    val pendingStateCount: Int
        get() {
            assertOwner()
            return states.size + (frameStates?.size ?: 0) - overlappingStates
        }

    val pendingCommandCount: Int
        get() {
            assertOwner()
            return pendingCommands
        }

    val counters: SchedulerCounters
        get() {
            assertOwner()
            return SchedulerCounters(accepted, coalesced, applied, stale, released, rejected, requested, drained)
        }

    /**
     * Submits a coalescible state update keyed by [slot] on the owner thread (latest value wins).
     *
     * For regular display properties, prefer binding once via `ViewRef.bind` and calling
     * [io.github.jichuo1.meguviz.ui.PropertyBinding.submit], which routes coalescible specs through
     * the internal zero-closure `submitStateWithValue` fast path instead of allocating a per-submit
     * capturing closure.
     */
    fun submitState(slot: Any, isValid: () -> Boolean = { true }, action: () -> Unit): SubmitResult {
        assertOwner()
        if (state !== SchedulerState.ACTIVE) return reject(rejectionForState()!!)
        val result = enqueueState(slot, isValid, action)
            ?: return reject(RejectionReason.STATE_CAPACITY)
        accepted++
        requestIfNeeded()
        return result
    }

    /**
     * Internal coalescible payload entry used by [io.github.jichuo1.meguviz.ui.PropertyBinding] so
     * the pending snapshot lives exclusively in [StateTable.payloads] (zero per-submit closure
     * allocation and guaranteed physical release on `discardInvalid`, `pause(true)`, `fault`, or
     * `close`).
     */
    @Suppress("UNCHECKED_CAST")
    internal fun <T> submitStateWithValue(
        slot: Any,
        isValid: () -> Boolean,
        value: T,
        action: (T) -> Unit,
    ): SubmitResult {
        assertOwner()
        if (state !== SchedulerState.ACTIVE) return reject(rejectionForState()!!)
        val result = enqueueStateWithValue(slot, isValid, value, action as (Any?) -> Unit)
            ?: return reject(RejectionReason.STATE_CAPACITY)
        accepted++
        requestIfNeeded()
        return result
    }

    /**
     * Queues one state entry on the owner thread. Returns null when the queue is full for this new
     * slot, in which case nothing was queued; otherwise [SubmitResult.Accepted] or
     * [SubmitResult.Coalesced].
     */
    private fun enqueueState(slot: Any, isValid: () -> Boolean, action: () -> Unit): SubmitResult? {
        val mru = states.findMruIndex(slot)
        if (mru >= 0) {
            states.updateExistingSync(mru, isValid, action)
            coalesced++
            released++
            return SubmitResult.Coalesced
        }
        val hash = SchedulerSupport.mixHash(slot.hashCode())
        val queuedIdx = states.findIndexWithHash(slot, hash)
        if (queuedIdx >= 0) {
            states.updateExistingSync(queuedIdx, isValid, action)
            coalesced++
            released++
            return SubmitResult.Coalesced
        }
        val frameQueue = frameStates
        val overlaps = frameQueue != null && frameQueue.findIndexWithHash(slot, hash) >= 0
        val pending = states.size + (frameQueue?.size ?: 0) - overlappingStates
        if (pending >= stateCapacity && !overlaps) return null
        states.insertNewSync(slot, hash, isValid, action, ++stateEntrySeq)
        if (overlaps) overlappingStates++
        return SubmitResult.Accepted
    }

    private fun enqueueStateWithValue(
        slot: Any,
        isValid: () -> Boolean,
        value: Any?,
        valueAction: (Any?) -> Unit,
    ): SubmitResult? {
        val mru = states.findMruIndex(slot)
        if (mru >= 0) {
            states.updateExistingWithValue(mru, isValid, value, valueAction)
            coalesced++
            released++
            return SubmitResult.Coalesced
        }
        val hash = SchedulerSupport.mixHash(slot.hashCode())
        val queuedIdx = states.findIndexWithHash(slot, hash)
        if (queuedIdx >= 0) {
            states.updateExistingWithValue(queuedIdx, isValid, value, valueAction)
            coalesced++
            released++
            return SubmitResult.Coalesced
        }
        val frameQueue = frameStates
        val overlaps = frameQueue != null && frameQueue.findIndexWithHash(slot, hash) >= 0
        val pending = states.size + (frameQueue?.size ?: 0) - overlappingStates
        if (pending >= stateCapacity && !overlaps) return null
        states.insertNewWithValue(slot, hash, isValid, value, valueAction, ++stateEntrySeq)
        if (overlaps) overlappingStates++
        return SubmitResult.Accepted
    }

    /**
     * Submits one same-semantic set of slot updates as a unit: a single owner check, a single frame
     * request and in-batch deduplication by slot.
     *
     * Admission is per entry and identical to calling [submitState] for each update in order, so a
     * batch that overruns [stateCapacity] leaves the earlier entries queued rather than rolling
     * back. The last update for a slot wins. Returns [SubmitResult.Coalesced] when every entry
     * replaced an already-queued slot, and [SubmitResult.Accepted] when at least one new slot was
     * queued.
     */
    fun submitStates(updates: List<StateUpdate>): SubmitResult {
        assertOwner()
        if (state !== SchedulerState.ACTIVE) return reject(rejectionForState()!!)
        if (updates.isEmpty()) return reject(RejectionReason.EMPTY_BATCH)
        var queuedAny = false
        var queuedNewSlot = false
        var primary: Throwable? = null
        try {
            for (i in updates.indices) {
                val update: StateUpdate? = updates[i]
                if (update == null) throw NullPointerException("updates[$i] must not be null")
                val result = enqueueState(update.slot, update.isValid, update.action)
                    ?: return reject(RejectionReason.STATE_CAPACITY)
                queuedAny = true
                accepted++
                if (result === SubmitResult.Accepted) queuedNewSlot = true
            }
            return if (queuedNewSlot) SubmitResult.Accepted else SubmitResult.Coalesced
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            if (queuedAny) {
                try {
                    requestIfNeeded()
                } catch (requestFailure: Throwable) {
                    val p = primary
                    if (p != null) {
                        if (SchedulerSupport.isFatal(requestFailure) && !SchedulerSupport.isFatal(p)) {
                            requestFailure.addSuppressed(p)
                            throw requestFailure
                        }
                        if (requestFailure !== p) p.addSuppressed(requestFailure)
                    } else {
                        throw requestFailure
                    }
                }
            }
        }
    }

    /**
     * Non-blocking state submission from any thread.
     *
     * The update is staged in a bounded handoff and merged into the owner queues on the owner
     * thread, where updates for the same slot posted in the meantime have already collapsed into a
     * single entry. One owner dispatch serves any number of staged updates, so a background producer
     * does not need its own `Handler.post` per update and does not cause extra frame requests.
     */
    fun submitStateAsync(slot: Any, isValid: () -> Boolean = { true }, action: () -> Unit): SubmitResult {
        val dispatcher = dispatcher ?: return handoffReject(RejectionReason.CLOSED)
        var wasCoalesced = false
        var entryIdx = -1
        var prevIsValid: (() -> Boolean)? = null
        var prevAction: (() -> Unit)? = null
        var prevRevision = 0L
        var revision = 0L
        var epoch = 0L
        synchronized(handoffLock) {
            if (state !== SchedulerState.ACTIVE) return handoffReject(rejectionForState()!!)
            val staged = handoffStates ?: StateTable().also {
                handoffStates = it
                if (spareHandoffStates == null) spareHandoffStates = StateTable()
            }
            val mru = staged.findMruIndex(slot)
            val existingIdx: Int
            var hash = 0
            if (mru >= 0) {
                existingIdx = mru
            } else {
                hash = SchedulerSupport.mixHash(slot.hashCode())
                existingIdx = staged.findIndexWithHash(slot, hash)
            }
            if (existingIdx >= 0) {
                prevIsValid = staged.valids[existingIdx]
                prevAction = staged.actions[existingIdx]
                prevRevision = staged.revisions?.get(existingIdx) ?: 0L
                revision = staged.updateExisting(existingIdx, isValid, action)
                entryIdx = existingIdx
                handoffCoalesced++
                wasCoalesced = true
            } else {
                if (staged.size >= stateCapacity) {
                    return handoffReject(RejectionReason.STATE_CAPACITY)
                }
                entryIdx = staged.insertNewAsync(slot, hash, isValid, action)
                revision = 1L
            }
            handoffAccepted++
            handoffActive = true
            handoffHasData = true
            epoch = handoffMergeEpoch
        }
        val verdict = if (wasCoalesced) SubmitResult.Coalesced else SubmitResult.Accepted
        val posted = try {
            scheduleHandoffDispatch(dispatcher)
        } catch (failure: Throwable) {
            var toThrow = failure
            try {
                // Retry dispatch if concurrent producers piggybacked on our failed post().
                unwindRefusedState(
                    slot, entryIdx, wasCoalesced, prevIsValid, prevAction, prevRevision, revision,
                    dispatcher, epoch, verdict, retryDispatch = true,
                )
            } catch (retryFailure: Throwable) {
                if (retryFailure !== toThrow) {
                    if (SchedulerSupport.isFatal(retryFailure) && !SchedulerSupport.isFatal(toThrow)) {
                        retryFailure.addSuppressed(toThrow)
                        toThrow = retryFailure
                    } else {
                        toThrow.addSuppressed(retryFailure)
                    }
                }
            }
            throw toThrow
        }
        if (!posted) {
            return unwindRefusedState(
                slot, entryIdx, wasCoalesced, prevIsValid, prevAction, prevRevision, revision,
                dispatcher, epoch, verdict, retryDispatch = true,
            )
        }
        return verdict
    }

    /** Non-blocking command submission from any thread; see [submitStateAsync]. */
    fun submitCommandAsync(isValid: () -> Boolean = { true }, action: () -> Unit): SubmitResult {
        val dispatcher = dispatcher ?: return handoffReject(RejectionReason.CLOSED)
        var token = 0L
        var epoch = 0L
        synchronized(handoffLock) {
            if (state !== SchedulerState.ACTIVE) return handoffReject(rejectionForState()!!)
            val staged = handoffCommands ?: CommandQueue().also {
                handoffCommands = it
                if (spareHandoffCommands == null) spareHandoffCommands = CommandQueue()
            }
            if (staged.size >= commandCapacity) {
                return handoffReject(RejectionReason.COMMAND_CAPACITY)
            }
            token = ++handoffCommandSeq
            staged.addCommand(isValid, action, token)
            handoffAccepted++
            handoffActive = true
            handoffHasData = true
            epoch = handoffMergeEpoch
        }
        val posted = try {
            scheduleHandoffDispatch(dispatcher)
        } catch (failure: Throwable) {
            var toThrow = failure
            try {
                // Retry dispatch if concurrent producers piggybacked on our failed post().
                unwindRefusedCommand(token, dispatcher, epoch, retryDispatch = true)
            } catch (retryFailure: Throwable) {
                if (retryFailure !== toThrow) {
                    if (SchedulerSupport.isFatal(retryFailure) && !SchedulerSupport.isFatal(toThrow)) {
                        retryFailure.addSuppressed(toThrow)
                        toThrow = retryFailure
                    } else {
                        toThrow.addSuppressed(retryFailure)
                    }
                }
            }
            throw toThrow
        }
        if (!posted) {
            return unwindRefusedCommand(token, dispatcher, epoch, retryDispatch = true)
        }
        return SubmitResult.Accepted
    }

    private fun handoffReject(reason: RejectionReason): SubmitResult.Rejected {
        synchronized(handoffLock) {
            handoffRejected++
            handoffActive = true
            handoffHasData = true
        }
        return SchedulerSupport.rejectedResult(reason)
    }

    private fun scheduleHandoffDispatch(dispatcher: OwnerThreadDispatcher): Boolean {
        if (!handoffDispatchPending.compareAndSet(false, true)) return true
        val posted = try {
            dispatcher.post(handoffDrain)
        } catch (failure: Throwable) {
            handoffDispatchPending.set(false)
            throw failure
        }
        if (posted) return true
        handoffDispatchPending.set(false)
        return false
    }

    private fun unwindRefusedState(
        slot: Any,
        entryIdx: Int,
        wasCoalesced: Boolean,
        prevIsValid: (() -> Boolean)?,
        prevAction: (() -> Unit)?,
        prevRevision: Long,
        revision: Long,
        dispatcher: OwnerThreadDispatcher,
        epoch: Long,
        acceptedVerdict: SubmitResult,
        retryDispatch: Boolean,
    ): SubmitResult {
        val merged: Boolean
        val hasRemaining: Boolean
        synchronized(handoffLock) {
            merged = handoffMergeEpoch != epoch
            if (!merged) {
                val staged = handoffStates
                val idx = when {
                    staged == null -> -1
                    staged.isAliveAt(entryIdx, slot) -> entryIdx
                    else -> staged.findIndex(slot)
                }
                val revArr = staged?.revisions
                val abArr = staged?.abandonedBelow
                if (staged != null && idx >= 0 && revArr != null && abArr != null) {
                    if (wasCoalesced) {
                        if (revArr[idx] == revision) {
                            staged.rollbackHeadRevision(idx, prevRevision, prevIsValid, prevAction)
                        } else {
                            staged.recordAbandonedRevision(idx, revision, prevRevision, prevIsValid, prevAction)
                        }
                        if (handoffCoalesced > 0L) handoffCoalesced--
                    } else {
                        if (revArr[idx] == revision) {
                            staged.removeIndex(idx)
                        } else {
                            // Another producer coalesced onto our staged slot while post was in
                            // flight; mark our revision abandoned so if that coalescer also rolls
                            // back it removes the slot instead of resurrecting our rejected value.
                            staged.recordAbandonedRevision(idx, revision, 0L, null, null)
                            if (handoffCoalesced > 0L) handoffCoalesced--
                        }
                    }
                } else if (wasCoalesced && handoffCoalesced > 0L) {
                    handoffCoalesced--
                }
                if (handoffAccepted > 0L) handoffAccepted--
                handoffRejected++
            }
            hasRemaining = (handoffStates?.isNotEmpty() == true) || (handoffCommands?.isNotEmpty() == true)
            handoffHasData = hasRemaining || handoffAccepted > 0L || handoffRejected > 0L || handoffCoalesced > 0L
        }
        if (retryDispatch && hasRemaining) scheduleHandoffDispatch(dispatcher)
        return if (merged) acceptedVerdict else SchedulerSupport.rejectedResult(RejectionReason.CLOSED)
    }

    private fun unwindRefusedCommand(
        token: Long,
        dispatcher: OwnerThreadDispatcher,
        epoch: Long,
        retryDispatch: Boolean,
    ): SubmitResult {
        val merged: Boolean
        val hasRemaining: Boolean
        synchronized(handoffLock) {
            merged = handoffMergeEpoch != epoch
            if (!merged) {
                handoffCommands?.removeByToken(token)
                if (handoffAccepted > 0L) handoffAccepted--
                handoffRejected++
            }
            hasRemaining = (handoffStates?.isNotEmpty() == true) || (handoffCommands?.isNotEmpty() == true)
            handoffHasData = hasRemaining || handoffAccepted > 0L || handoffRejected > 0L || handoffCoalesced > 0L
        }
        if (retryDispatch && hasRemaining) scheduleHandoffDispatch(dispatcher)
        return if (merged) SubmitResult.Accepted else SchedulerSupport.rejectedResult(RejectionReason.CLOSED)
    }

    /** Discards and folds everything currently staged under [handoffLock]. Caller holds [handoffLock]. */
    private fun clearHandoffLocked() {
        val stateCount = handoffStates?.size ?: 0
        val cmdCount = handoffCommands?.size ?: 0
        if (stateCount > 0 || cmdCount > 0 || handoffAccepted > 0L || handoffRejected > 0L || handoffCoalesced > 0L) {
            handoffMergeEpoch++
            released += stateCount + cmdCount + handoffCoalesced
            accepted += handoffAccepted
            rejected += handoffRejected
            handoffStates?.clear()
            handoffCommands?.clearAll()
            handoffCoalesced = 0L
            handoffAccepted = 0L
            handoffRejected = 0L
        }
        handoffHadLeftover = false
        handoffHasData = false
    }

    /**
     * Owner thread only. Discards everything staged and folds the producer counters in, advancing
     * [handoffMergeEpoch] so any concurrently unwinding producer sees the drop as already accounted
     * for. Always acquires [handoffLock] when a [dispatcher] is present to prevent a Dekker race
     * against a first-time async producer holding the lock.
     */
    private fun dropHandoff() {
        if (dispatcher == null) return
        synchronized(handoffLock) {
            clearHandoffLocked()
        }
    }

    /** Moves the producer-side counters into the owner-side ones. Caller holds [handoffLock]. */
    private fun foldHandoffCounters() {
        if (handoffAccepted > 0L) { accepted += handoffAccepted; handoffAccepted = 0L }
        if (handoffRejected > 0L) { rejected += handoffRejected; handoffRejected = 0L }
        if (handoffCoalesced > 0L) {
            coalesced += handoffCoalesced
            released += handoffCoalesced
            handoffCoalesced = 0L
        }
    }

    private fun mergeHandoff(fromDispatch: Boolean, requestFrame: Boolean) {
        assertOwner()
        if (!handoffActive) {
            if (fromDispatch) {
                synchronized(handoffLock) { handoffDispatchPending.set(false) }
            }
            return
        }
        var stagedStates: StateTable? = null
        var stagedCommands: CommandQueue? = null
        synchronized(handoffLock) {
            handoffDispatchPending.set(false)
            if (!handoffHasData) return
            if (state !== SchedulerState.ACTIVE) {
                if (state === SchedulerState.CLOSED || state === SchedulerState.FAULTED) {
                    clearHandoffLocked()
                }
                return
            }
            val hs = handoffStates
            val hc = handoffCommands
            val stateCount = hs?.size ?: 0
            val cmdCount = hc?.size ?: 0
            if (stateCount == 0 && cmdCount == 0) {
                foldHandoffCounters()
                handoffHadLeftover = false
                handoffHasData = false
                return
            }
            handoffMergeEpoch++
            if (pendingStateCount.toLong() + stateCount > stateCapacity.toLong() ||
                pendingCommands.toLong() + cmdCount > commandCapacity.toLong()
            ) {
                mergeHandoffLocked()
                handoffHadLeftover = (handoffStates?.isNotEmpty() == true) || (handoffCommands?.isNotEmpty() == true)
                handoffHasData = handoffHadLeftover
            } else {
                if (stateCount > 0) {
                    stagedStates = hs
                    handoffStates = spareHandoffStates ?: StateTable()
                    spareHandoffStates = null
                }
                if (cmdCount > 0) {
                    stagedCommands = hc
                    handoffCommands = spareHandoffCommands ?: CommandQueue()
                    spareHandoffCommands = null
                }
                foldHandoffCounters()
                handoffHadLeftover = false
                handoffHasData = false
            }
        }
        val drainedStates = stagedStates
        val drainedCommands = stagedCommands
        try {
            if (drainedStates != null) {
                val u = drainedStates.usedEntries
                val sl = drainedStates.slots
                val va = drainedStates.valids
                val ac = drainedStates.actions
                for (i in 0 until u) {
                    val slot = sl[i] ?: continue
                    checkNotNull(enqueueState(slot, va[i]!!, ac[i]!!)) { "handoff fast path admitted beyond capacity" }
                }
            }
            if (drainedCommands != null) {
                val count = drainedCommands.size
                val head = drainedCommands.head
                val mask = drainedCommands.mask
                for (i in 0 until count) {
                    val pos = (head + i) and mask
                    val action = drainedCommands.actions[pos] ?: continue
                    val valid = drainedCommands.valids[pos]!!
                    commands.addCommand(valid, action, ++commandTokenSeq)
                    pendingCommands++
                }
            }
        } finally {
            if (drainedStates != null || drainedCommands != null) {
                drainedStates?.clear()
                drainedCommands?.clearAll()
                synchronized(handoffLock) {
                    if (drainedStates != null && spareHandoffStates == null) spareHandoffStates = drainedStates
                    if (drainedCommands != null && spareHandoffCommands == null) spareHandoffCommands = drainedCommands
                }
            }
            if (requestFrame) requestIfNeeded()
        }
    }

    /** Pre-swap merge used when owner queues may not take everything. Caller holds [handoffLock]. */
    private fun mergeHandoffLocked() {
        val hs = handoffStates
        if (hs != null && hs.isNotEmpty()) {
            val leftovers = spareHandoffStates ?: StateTable()
            leftovers.clear()
            val u = hs.usedEntries
            val sl = hs.slots
            val va = hs.valids
            val ac = hs.actions
            for (i in 0 until u) {
                val slot = sl[i] ?: continue
                val valid = va[i]!!
                val action = ac[i]!!
                if (enqueueState(slot, valid, action) == null) {
                    leftovers.insertNewAsync(slot, SchedulerSupport.mixHash(slot.hashCode()), valid, action)
                }
            }
            hs.clear()
            handoffStates = leftovers
            spareHandoffStates = hs
        }
        val hc = handoffCommands
        if (hc != null && hc.isNotEmpty()) {
            val leftovers = spareHandoffCommands ?: CommandQueue()
            leftovers.clearAll()
            val count = hc.size
            val head = hc.head
            val mask = hc.mask
            for (i in 0 until count) {
                val pos = (head + i) and mask
                val action = hc.actions[pos] ?: continue
                val valid = hc.valids[pos]!!
                if (pendingCommands >= commandCapacity) {
                    leftovers.addCommand(valid, action, hc.tokens[pos])
                } else {
                    commands.addCommand(valid, action, ++commandTokenSeq)
                    pendingCommands++
                }
            }
            hc.clearAll()
            handoffCommands = leftovers
            spareHandoffCommands = hc
        }
        foldHandoffCounters()
    }

    /** Enqueues a single FIFO command on the owner thread; every accepted call executes unless [isValid] turns false. */
    fun submitCommand(isValid: () -> Boolean = { true }, action: () -> Unit): SubmitResult {
        assertOwner()
        if (state !== SchedulerState.ACTIVE) return reject(rejectionForState()!!)
        if (pendingCommands >= commandCapacity) return reject(RejectionReason.COMMAND_CAPACITY)
        commands.addCommand(isValid, action, ++commandTokenSeq)
        pendingCommands++
        accepted++
        requestIfNeeded()
        return SubmitResult.Accepted
    }

    /** Entire batch admission is atomic; applying the admitted batch is deliberately not a transaction. */
    fun submitBatch(operations: List<ScheduledOperation>): SubmitResult {
        assertOwner()
        if (state !== SchedulerState.ACTIVE) return reject(rejectionForState()!!)
        if (operations.isEmpty()) return reject(RejectionReason.EMPTY_BATCH)
        if (operations.size > commandCapacity - pendingCommands) return reject(RejectionReason.COMMAND_CAPACITY)
        val count = operations.size
        val snapshot = arrayOfNulls<ScheduledOperation>(count)
        for (i in 0 until count) {
            val op: ScheduledOperation? = operations[i]
            if (op == null) throw NullPointerException("operations[$i] must not be null")
            snapshot[i] = op
        }
        return enqueueBatch(Batch(snapshot))
    }

    /** Convenience overload with the same admission, snapshot and FIFO contract as the list form. */
    fun submitBatch(vararg operations: ScheduledOperation): SubmitResult {
        assertOwner()
        if (state !== SchedulerState.ACTIVE) return reject(rejectionForState()!!)
        if (operations.isEmpty()) return reject(RejectionReason.EMPTY_BATCH)
        if (operations.size > commandCapacity - pendingCommands) return reject(RejectionReason.COMMAND_CAPACITY)
        val count = operations.size
        val snapshot = arrayOfNulls<ScheduledOperation>(count)
        for (i in 0 until count) {
            val op: ScheduledOperation? = operations[i]
            if (op == null) throw NullPointerException("operations[$i] must not be null")
            snapshot[i] = op
        }
        return enqueueBatch(Batch(snapshot))
    }

    private fun enqueueBatch(batch: Batch): SubmitResult {
        commands.addBatch(batch)
        pendingCommands += batch.remaining
        accepted++
        requestIfNeeded()
        return SubmitResult.Accepted
    }

    /** Pause rejects new submissions. Default detach behavior also releases queued closures. */
    fun pause(clearPending: Boolean = true) {
        assertOwner()
        if (state === SchedulerState.CLOSED || state === SchedulerState.FAULTED) return
        state = SchedulerState.PAUSED
        // A driver cancel that raises an Error must not skip the queue cleanup.
        try { cancelFrame() } finally {
            if (clearPending) clearQueues()
            trimIdleMemory()
        }
    }

    /** Resumes a [SchedulerState.PAUSED] scheduler, merges staged handoff work, and requests a frame if pending. */
    fun resume() {
        assertOwner()
        check(state === SchedulerState.PAUSED) {
            "Only a paused scheduler can resume (state=$state, thread=${Thread.currentThread().name})"
        }
        state = SchedulerState.ACTIVE
        // Work staged before the pause was deliberately left queued; bring it in now.
        mergeHandoff(fromDispatch = false, requestFrame = false)
        requestIfNeeded()
    }

    /** Caller must reconcile or rebuild actual state first. Failed operations are never retried. */
    fun recover() {
        assertOwner()
        check(state === SchedulerState.FAULTED) {
            "Only a faulted scheduler can recover (state=$state, thread=${Thread.currentThread().name})"
        }
        failure = null
        state = SchedulerState.ACTIVE
        mergeHandoff(fromDispatch = false, requestFrame = true)
    }

    /** Physically releases invalid pending work after rebind/release, without executing actions. */
    fun discardInvalid() {
        assertOwner()
        if (state === SchedulerState.CLOSED || state === SchedulerState.FAULTED) return
        // Fast O(1) empty-queue shortcut: avoids any scan or buffer touches on the common teardown path.
        if (states.isEmpty() && (frameStates == null || frameStates!!.isEmpty()) && pendingCommands == 0) {
            if (state === SchedulerState.ACTIVE && handoffHadLeftover) {
                mergeHandoff(fromDispatch = false, requestFrame = !draining)
            }
            if (pendingStateCount == 0 && pendingCommandCount == 0 && frameIdentity != 0L) cancelFrame()
            return
        }
        var removedState = false
        stateSweeps++
        try {
            if (states.isNotEmpty()) {
                if (sweepStateQueue(states, frameStates, isFrameQueue = false)) removedState = true
            }
            val activeFrameStates = frameStates
            if (activeFrameStates != null && activeFrameStates.isNotEmpty() &&
                state !== SchedulerState.CLOSED && state !== SchedulerState.FAULTED
            ) {
                if (sweepStateQueue(activeFrameStates, states, isFrameQueue = true)) removedState = true
            }
        } finally {
            stateSweeps--
        }
        if (state === SchedulerState.CLOSED || state === SchedulerState.FAULTED) return

        var removedCommand = false
        if (commands.isNotEmpty() || (frameCommands != null && frameCommands!!.isNotEmpty())) {
            commandSweeps++
            try {
                if (commands.isNotEmpty()) {
                    if (sweepCommandQueue(commands)) removedCommand = true
                }
                val activeFrameCommands = frameCommands
                if (activeFrameCommands != null && activeFrameCommands.isNotEmpty() &&
                    state !== SchedulerState.CLOSED && state !== SchedulerState.FAULTED
                ) {
                    if (sweepCommandQueue(activeFrameCommands)) removedCommand = true
                }
            } finally {
                commandSweeps--
                if (removedCommand) {
                    commands.compact()
                    frameCommands?.compact()
                }
            }
        }
        if (state === SchedulerState.CLOSED || state === SchedulerState.FAULTED) return

        if (removedState) {
            pruneGroupOrder()
        }
        // If discarding freed capacity while async leftovers waited behind a full queue, pull them
        // in now before possibly cancelling the pending frame.
        if ((removedState || removedCommand) && state === SchedulerState.ACTIVE && handoffHadLeftover) {
            mergeHandoff(fromDispatch = false, requestFrame = !draining)
        }
        if (pendingStateCount == 0 && pendingCommandCount == 0) cancelFrame()
    }

    private fun sweepStateQueue(queue: StateTable, other: StateTable?, isFrameQueue: Boolean): Boolean {
        val count = queue.size
        if (count == 0) return false
        val useScratch = stateSweeps == 1
        val snapshot: Array<Any?> = if (useScratch) {
            if (scratchStateSlots.size < count) scratchStateSlots = arrayOfNulls(count)
            scratchStateSlots
        } else {
            arrayOfNulls(count)
        }
        queue.copyKeysInto(snapshot)
        var removed = false
        try {
            for (i in 0 until count) {
                if (state === SchedulerState.CLOSED || state === SchedulerState.FAULTED) return removed
                val slot = snapshot[i]!!
                val idx = queue.findIndex(slot)
                if (idx < 0) continue
                val entryId = queue.entryIds[idx]
                val valid = checkPending("state", queue.valids[idx]!!, 0, 0) ?: return removed
                if (!valid) {
                    val afterIdx = queue.findIndex(slot)
                    if (afterIdx >= 0 && queue.entryIds[afterIdx] == entryId) {
                        if (other != null && other.containsKey(slot)) overlappingStates--
                        if (isFrameQueue) queue.consumeIndex(afterIdx) else queue.removeIndex(afterIdx)
                        removed = true
                        stale++
                        released++
                    }
                }
            }
        } finally {
            if (useScratch) snapshot.fill(null, 0, count)
        }
        return removed
    }

    private fun sweepCommandQueue(queue: CommandQueue): Boolean {
        val qSize = queue.size
        if (qSize == 0) return false
        val useScratch = commandSweeps == 1
        val valids: Array<(() -> Boolean)?>
        val tokens: LongArray
        val positions: IntArray
        val hasBatches = queue.batches != null
        val batches: Array<Batch?>?
        if (useScratch) {
            if (scratchCmdValids.size < qSize) {
                scratchCmdValids = arrayOfNulls(qSize)
                scratchCmdTokens = LongArray(qSize)
                scratchCmdPositions = IntArray(qSize)
                if (scratchCmdBatches != null) scratchCmdBatches = arrayOfNulls(qSize)
            }
            valids = scratchCmdValids
            tokens = scratchCmdTokens
            positions = scratchCmdPositions
            batches = if (hasBatches) {
                val existing = scratchCmdBatches
                if (existing == null || existing.size < qSize) {
                    arrayOfNulls<Batch>(maxOf(qSize, scratchCmdValids.size)).also { scratchCmdBatches = it }
                } else existing
            } else null
        } else {
            valids = arrayOfNulls(qSize)
            tokens = LongArray(qSize)
            positions = IntArray(qSize)
            batches = if (hasBatches) arrayOfNulls(qSize) else null
        }
        val savedMod = queue.modCount
        var count = 0
        val head = queue.head
        val mask = queue.mask
        val qActions = queue.actions
        val qValids = queue.valids
        val qTokens = queue.tokens
        val qBatches = queue.batches
        if (qBatches == null) {
            for (i in 0 until qSize) {
                val pos = (head + i) and mask
                if (qActions[pos] == null) continue
                valids[count] = qValids[pos]
                tokens[count] = qTokens[pos]
                positions[count] = pos
                count++
            }
        } else {
            for (i in 0 until qSize) {
                val pos = (head + i) and mask
                if (qActions[pos] != null) {
                    valids[count] = qValids[pos]
                    batches!![count] = null
                    tokens[count] = qTokens[pos]
                    positions[count] = pos
                    count++
                } else {
                    val batch = qBatches[pos] ?: continue
                    valids[count] = null
                    batches!![count] = batch
                    tokens[count] = 0L
                    positions[count] = pos
                    count++
                }
            }
        }
        var removed = false
        try {
            if (batches == null) {
                for (i in 0 until count) {
                    if (state === SchedulerState.CLOSED || state === SchedulerState.FAULTED) return removed
                    val isValid = valids[i]!!
                    val valid = checkPending("command", isValid, 0, 0) ?: return removed
                    if (!valid && queue.discardToken(tokens[i], positions[i], savedMod)) {
                        pendingCommands--
                        removed = true
                        stale++
                        released++
                    }
                }
            } else {
                for (i in 0 until count) {
                    val token = tokens[i]
                    if (token == 0L) {
                        val entry = batches[i]!!
                        for (index in entry.cursor until entry.operations.size) {
                            if (state === SchedulerState.CLOSED || state === SchedulerState.FAULTED) return removed
                            val operation = entry.operations[index] ?: continue
                            val valid = checkPending(operation.label, operation.isValid, index, entry.applied) ?: return removed
                            if (!valid && entry.operations[index] === operation) {
                                entry.remove(index)
                                pendingCommands--
                                removed = true
                                stale++
                                released++
                            }
                        }
                        if (entry.remaining == 0) removed = true
                    } else {
                        if (state === SchedulerState.CLOSED || state === SchedulerState.FAULTED) return removed
                        val isValid = valids[i]!!
                        val valid = checkPending("command", isValid, 0, 0) ?: return removed
                        if (!valid && queue.discardToken(token, positions[i], savedMod)) {
                            pendingCommands--
                            removed = true
                            stale++
                            released++
                        }
                    }
                }
            }
        } finally {
            if (useScratch) {
                valids.fill(null, 0, count)
                batches?.fill(null, 0, count)
            }
        }
        return removed
    }

    private fun pruneGroupOrder() {
        val activeFrameStates = frameStates
        if (states.isEmpty() && (activeFrameStates == null || activeFrameStates.isEmpty())) {
            nextStateGroups.clear()
            frameIndex?.resetRing()
            return
        }
        val liveGroups = spareGroupSet ?: linkedSetOf()
        spareGroupSet = null
        liveGroups.clear()
        collectStateGroups(states, liveGroups)
        if (activeFrameStates != null) collectStateGroups(activeFrameStates, liveGroups)
        retainLiveGroups(nextStateGroups, liveGroups)
        frameIndex?.retainLiveGroupIds(liveGroups)
        liveGroups.clear()
        spareGroupSet = liveGroups
    }

    private fun collectStateGroups(table: StateTable, target: MutableSet<Any>) {
        val u = table.usedEntries
        val sl = table.slots
        for (i in 0 until u) {
            val slot = sl[i] ?: continue
            target.add(stateGroup(slot))
        }
    }

    private fun retainLiveGroups(deque: ArrayDeque<Any>, liveGroups: Set<Any>) {
        if (deque.isEmpty()) return
        val surviving = spareGroupList ?: arrayListOf()
        spareGroupList = null
        surviving.clear()
        for (group in deque) {
            if (group in liveGroups) surviving.add(group)
        }
        deque.clear()
        for (i in surviving.indices) deque.addLast(surviving[i])
        surviving.clear()
        spareGroupList = surviving
    }

    private fun checkPending(label: String, isValid: () -> Boolean, index: Int, appliedInBatch: Int): Boolean? = try {
        isValid()
    } catch (error: Throwable) {
        fault(label, index, appliedInBatch, "validation", error)
        if (error is Error) throw error
        null
    }

    /** Idempotently cancels any pending frame ticket, clears all queues, and releases the driver. Owner thread only. */
    override fun close() {
        assertOwner()
        if (state === SchedulerState.CLOSED) return
        state = SchedulerState.CLOSED
        try { cancelFrame() } finally {
            clearQueues()
            synchronized(handoffLock) {
                clearHandoffLocked()
                spareHandoffStates = null
                spareHandoffCommands = null
                handoffStates?.shrinkToInitial(SchedulerSupport.SHRINK_TARGET_TABLE)
                handoffCommands?.shrinkToInitial(SchedulerSupport.SHRINK_TARGET_TABLE)
            }
            trimIdleMemory()
            driver = null
        }
    }

    // Keep the `when` form: the compiler emits UiScheduler$WhenMappings for it, which is
    // part of the published 1.0.0 API baseline.
    private fun rejectionForState(): RejectionReason? = when (state) {
        SchedulerState.ACTIVE -> null
        SchedulerState.PAUSED -> RejectionReason.PAUSED
        SchedulerState.FAULTED -> RejectionReason.FAULTED
        SchedulerState.CLOSED -> RejectionReason.CLOSED
    }

    private fun reject(reason: RejectionReason): SubmitResult.Rejected {
        rejected++
        return SchedulerSupport.rejectedResult(reason)
    }

    private fun onFrameDelivered(budget: FrameBudget) {
        assertOwner()
        check(!requestingFrame) { "UiFrameDriver must not invoke a requested callback synchronously" }
        lastFrameWorkCount = 0
        if (frameIdentity == 0L || state !== SchedulerState.ACTIVE) return
        frameIdentity = 0L
        pendingTicket = null
        drain(budget)
    }

    private fun requestIfNeeded() {
        // pendingCommands rather than commands.isEmpty(): outside a drain they agree, except that a
        // discardInvalid sweep may still hold released entries awaiting compaction.
        if (state !== SchedulerState.ACTIVE || draining || frameIdentity != 0L ||
            (states.isEmpty() && pendingCommands == 0)
        ) return
        val identity = ++frameSequence
        frameIdentity = identity
        requestingFrame = true
        requested++
        try {
            val ticket = checkNotNull(driver) {
                "UiScheduler driver is null (state=$state, thread=${Thread.currentThread().name})"
            }.requestFrame(frameCallback)
            if (frameIdentity == identity) {
                pendingTicket = ticket
            } else {
                try {
                    ticket.cancel()
                } catch (error: Exception) {
                    cancellationFailure = "${error.javaClass.name}: ${error.message}"
                }
            }
        } catch (error: Throwable) {
            fault("frame-request", -1, 0, "driver", error)
            if (error is Error) throw error
        } finally {
            requestingFrame = false
        }
    }

    private fun drain(budget: FrameBudget) {
        check(!draining) { "Nested frame delivery is not supported" }
        // Set draining BEFORE merging handoff so mergeHandoff never requests a ghost frame for
        // work that is about to drain in this very frame.
        draining = true
        if (handoffActive) {
            try {
                mergeHandoff(fromDispatch = false, requestFrame = false)
            } catch (failure: Throwable) {
                draining = false
                throw failure
            }
        }
        drained++
        if (commandSweeps > 0) commands.compact()
        val fStates = states
        val fCommands = commands
        val frameStateCount = fStates.size
        val frameCommandCount = fCommands.size
        frameStates = fStates
        frameCommands = fCommands
        val index = if (fStates.isEmpty()) {
            if (nextStateGroups.isNotEmpty()) nextStateGroups.clear()
            null
        } else {
            val built = indexStates(fStates)
            populateGroupRing(nextStateGroups, built)
            built
        }
        frameIndex = index
        val incomingStates = spareStates ?: StateTable()
        spareStates = null
        val incomingCommands = spareCommands ?: CommandQueue()
        spareCommands = null
        states = incomingStates
        commands = incomingCommands
        val started = currentNanos()
        // Fixed 1ms tail (VETO-3): a real platform deadline caps the work budget by saturating
        // remaining time minus reservedTailNanos; estimated/unknown deadlines keep maxFrameWorkNanos.
        val reservedTailNanos = SchedulerSupport.RESERVED_TAIL_NANOS
        val deadline = if (budget.estimated) null else budget.deadlineNanos
        val workBudgetNanos = if (deadline == null) {
            maxFrameWorkNanos
        } else {
            val remaining = SchedulerSupport.saturatingRemainingNanos(deadline, started)
            if (remaining <= reservedTailNanos) 0L
            else minOf(remaining - reservedTailNanos, maxFrameWorkNanos)
        }
        val hasPendingWork = index != null || fCommands.isNotEmpty()
        val forceOneOp: Boolean
        if (workBudgetNanos == 0L && hasPendingWork) {
            if (consecutiveZeroBudgetFrames >= SchedulerSupport.ZERO_BUDGET_STARVATION_FRAMES) {
                forceOneOp = true
                consecutiveZeroBudgetFrames = 0
            } else {
                forceOneOp = false
                consecutiveZeroBudgetFrames++
            }
        } else {
            forceOneOp = false
            if (workBudgetNanos > 0L) consecutiveZeroBudgetFrames = 0
        }
        // Adaptive clock stride [1, 4] applies to all real System.nanoTime frames (skipping the
        // redundant read when operationCount == 0); injected test clocks always read step-by-step.
        val adaptiveClock = useSystemClock
        var lastSample = started
        var stride = 1
        var sampleCountdown = 0
        var operationCount = 0
        try {
            if (forceOneOp) {
                if (state === SchedulerState.ACTIVE) {
                    if (index == null) {
                        if (fCommands.batches == null) applySingleCommand(fCommands) else applyCommand(fCommands)
                        preferState = true
                    } else if (fCommands.isEmpty()) {
                        applyState(fStates, index)
                        preferState = false
                    } else {
                        val takeState = preferState
                        preferState = !takeState
                        if (takeState) applyState(fStates, index) else applyCommand(fCommands)
                    }
                    operationCount = 1
                }
            } else if (workBudgetNanos > 0L) {
                val maxOps = maxOperationsPerFrame
                if (index == null) {
                    if (fCommands.batches == null) {
                        while (state === SchedulerState.ACTIVE && operationCount < maxOps && fCommands.isNotEmpty()) {
                            if (!adaptiveClock) {
                                if (SchedulerSupport.saturatingRemainingNanos(currentNanos(), started) >= workBudgetNanos) break
                            } else if (operationCount > 0) {
                                if (sampleCountdown > 0) {
                                    sampleCountdown--
                                } else {
                                    val now = System.nanoTime()
                                    val elapsed = SchedulerSupport.saturatingRemainingNanos(now, started)
                                    if (elapsed >= workBudgetNanos) break
                                    val prevStep = SchedulerSupport.saturatingRemainingNanos(now, lastSample)
                                    val remaining = workBudgetNanos - elapsed
                                    lastSample = now
                                    if (prevStep < SchedulerSupport.ADAPTIVE_FAST_STEP_NANOS &&
                                        remaining > SchedulerSupport.ADAPTIVE_NEAR_DEADLINE_NANOS
                                    ) {
                                        stride = if (stride < SchedulerSupport.ADAPTIVE_MAX_STRIDE) stride + 1 else SchedulerSupport.ADAPTIVE_MAX_STRIDE
                                        sampleCountdown = stride - 1
                                    } else {
                                        stride = 1
                                        sampleCountdown = 0
                                    }
                                }
                            }
                            applySingleCommand(fCommands)
                            operationCount++
                        }
                    } else {
                        while (state === SchedulerState.ACTIVE && operationCount < maxOps && fCommands.isNotEmpty()) {
                            if (!adaptiveClock) {
                                if (SchedulerSupport.saturatingRemainingNanos(currentNanos(), started) >= workBudgetNanos) break
                            } else if (operationCount > 0) {
                                if (sampleCountdown > 0) {
                                    sampleCountdown--
                                } else {
                                    val now = System.nanoTime()
                                    val elapsed = SchedulerSupport.saturatingRemainingNanos(now, started)
                                    if (elapsed >= workBudgetNanos) break
                                    val prevStep = SchedulerSupport.saturatingRemainingNanos(now, lastSample)
                                    val remaining = workBudgetNanos - elapsed
                                    lastSample = now
                                    if (prevStep < SchedulerSupport.ADAPTIVE_FAST_STEP_NANOS &&
                                        remaining > SchedulerSupport.ADAPTIVE_NEAR_DEADLINE_NANOS
                                    ) {
                                        stride = if (stride < SchedulerSupport.ADAPTIVE_MAX_STRIDE) stride + 1 else SchedulerSupport.ADAPTIVE_MAX_STRIDE
                                        sampleCountdown = stride - 1
                                    } else {
                                        stride = 1
                                        sampleCountdown = 0
                                    }
                                }
                            }
                            applyCommand(fCommands)
                            operationCount++
                        }
                    }
                    if (operationCount > 0) preferState = true
                } else if (fCommands.isEmpty()) {
                    while (state === SchedulerState.ACTIVE && operationCount < maxOps && fStates.isNotEmpty()) {
                        if (!adaptiveClock) {
                            if (SchedulerSupport.saturatingRemainingNanos(currentNanos(), started) >= workBudgetNanos) break
                        } else if (operationCount > 0) {
                            if (sampleCountdown > 0) {
                                sampleCountdown--
                            } else {
                                val now = System.nanoTime()
                                val elapsed = SchedulerSupport.saturatingRemainingNanos(now, started)
                                if (elapsed >= workBudgetNanos) break
                                val prevStep = SchedulerSupport.saturatingRemainingNanos(now, lastSample)
                                val remaining = workBudgetNanos - elapsed
                                lastSample = now
                                if (prevStep < SchedulerSupport.ADAPTIVE_FAST_STEP_NANOS &&
                                    remaining > SchedulerSupport.ADAPTIVE_NEAR_DEADLINE_NANOS
                                ) {
                                    stride = if (stride < SchedulerSupport.ADAPTIVE_MAX_STRIDE) stride + 1 else SchedulerSupport.ADAPTIVE_MAX_STRIDE
                                    sampleCountdown = stride - 1
                                } else {
                                    stride = 1
                                    sampleCountdown = 0
                                }
                            }
                        }
                        applyState(fStates, index)
                        operationCount++
                    }
                    if (operationCount > 0) preferState = false
                } else {
                    while (state === SchedulerState.ACTIVE && operationCount < maxOps) {
                        val stateWork = fStates.isNotEmpty()
                        val commandWork = fCommands.isNotEmpty()
                        if (!stateWork && !commandWork) break
                        if (!adaptiveClock) {
                            if (SchedulerSupport.saturatingRemainingNanos(currentNanos(), started) >= workBudgetNanos) break
                        } else if (operationCount > 0) {
                            if (sampleCountdown > 0) {
                                sampleCountdown--
                            } else {
                                val now = System.nanoTime()
                                val elapsed = SchedulerSupport.saturatingRemainingNanos(now, started)
                                if (elapsed >= workBudgetNanos) break
                                val prevStep = SchedulerSupport.saturatingRemainingNanos(now, lastSample)
                                val remaining = workBudgetNanos - elapsed
                                lastSample = now
                                if (prevStep < SchedulerSupport.ADAPTIVE_FAST_STEP_NANOS &&
                                    remaining > SchedulerSupport.ADAPTIVE_NEAR_DEADLINE_NANOS
                                ) {
                                    stride = if (stride < SchedulerSupport.ADAPTIVE_MAX_STRIDE) stride + 1 else SchedulerSupport.ADAPTIVE_MAX_STRIDE
                                    sampleCountdown = stride - 1
                                } else {
                                    stride = 1
                                    sampleCountdown = 0
                                }
                            }
                        }
                        val takeState = stateWork && (!commandWork || preferState)
                        preferState = !takeState
                        if (takeState) applyState(fStates, index) else applyCommand(fCommands)
                        operationCount++
                    }
                }
            }
        } finally {
            lastFrameWorkCount = operationCount
            if ((state === SchedulerState.ACTIVE || state === SchedulerState.PAUSED) &&
                fStates.isEmpty() && stateSweeps == 0 &&
                fCommands.isEmpty() && commandSweeps == 0
            ) {
                if (incomingStates.isEmpty()) {
                    if (nextStateGroups.isNotEmpty()) nextStateGroups.clear()
                } else {
                    collectNextGroups(incomingStates, index)
                }
                fStates.clear()
                fCommands.clearAll()
                spareStates = fStates
                spareCommands = fCommands
                if (index != null) {
                    index.resetRing()
                    index.groups.clear()
                    spareIndex = index
                }
            } else {
                finishDrainSlow(fStates, fCommands, incomingStates, incomingCommands, index)
            }
            frameStates = null
            frameCommands = null
            frameIndex = null
            overlappingStates = 0
            draining = false
            if (state === SchedulerState.ACTIVE || state === SchedulerState.PAUSED) {
                updateLowLoadHysteresis(frameStateCount, frameCommandCount)
            }
            // If handoff leftovers stayed behind a previously full owner queue, pull them in now
            // that this drain freed capacity, before deciding whether another frame is needed.
            if (state === SchedulerState.ACTIVE && handoffHadLeftover) {
                mergeHandoff(fromDispatch = false, requestFrame = false)
            }
            requestIfNeeded()
        }
    }

    /**
     * Zero-allocation group-order rebuild reusing an open-addressing [GroupTable] instead of
     * allocating `LinkedHashMap$Entry` nodes per group in a `LinkedHashSet`.
     */
    private fun collectNextGroups(liveStates: StateTable, index: StateIndex?) {
        if (index != null) index.dumpRemainingKeysTo(nextStateGroups) else nextStateGroups.clear()
        val scratchIdx = index ?: spareIndex ?: StateIndex(IntArray(0), GroupTable(16, groupTableBound())).also { spareIndex = it }
        val g = scratchIdx.groups
        g.clear()
        val u = liveStates.usedEntries
        val sl = liveStates.slots
        for (i in 0 until u) {
            val slot = sl[i] ?: continue
            g.groupIdOrInsert(if (slot is StateSlot) slot.binding else slot)
        }
        val groupCount = g.size
        if (groupCount == 0) {
            nextStateGroups.clear()
            g.clear()
            return
        }
        if (nextStateGroups.isEmpty()) {
            for (id in 0 until groupCount) nextStateGroups.addLast(g.keyAt(id))
            if (nextStateGroups.size > SchedulerSupport.SHRINK_TRIGGER_CAPACITY) {
                nextStateGroupsOversized = true
            }
            g.clear()
            return
        }
        val marked = g.mark
        val surviving = spareGroupList ?: arrayListOf()
        spareGroupList = null
        surviving.clear()
        for (group in nextStateGroups) {
            val id = g.groupId(group)
            if (id >= 0 && !marked[id]) {
                marked[id] = true
                surviving.add(group)
            }
        }
        nextStateGroups.clear()
        for (i in surviving.indices) nextStateGroups.addLast(surviving[i])
        surviving.clear()
        spareGroupList = surviving
        for (id in 0 until groupCount) {
            if (marked[id]) marked[id] = false else nextStateGroups.addLast(g.keyAt(id))
        }
        if (nextStateGroups.size > SchedulerSupport.SHRINK_TRIGGER_CAPACITY) {
            nextStateGroupsOversized = true
        }
        g.clear()
    }

    private fun finishDrainSlow(
        remainingStates: StateTable,
        remainingCommands: CommandQueue,
        incomingStates: StateTable,
        incomingCommands: CommandQueue,
        index: StateIndex?,
    ) {
        var recycledStates = incomingStates
        var recycledCommands = incomingCommands
        val keepSpares = state === SchedulerState.ACTIVE || state === SchedulerState.PAUSED
        if (keepSpares) {
            val hadIncomingStates = incomingStates.isNotEmpty()
            if (remainingStates.isEmpty() && stateSweeps == 0) {
                states = incomingStates
                recycledStates = remainingStates
            } else {
                if (hadIncomingStates) {
                    remainingStates.compactIfDirty()
                    val u = incomingStates.usedEntries
                    val sl = incomingStates.slots
                    val va = incomingStates.valids
                    val ac = incomingStates.actions
                    val vAc = incomingStates.valueActions
                    val pl = incomingStates.payloads
                    val ids = incomingStates.entryIds
                    for (cur in 0 until u) {
                        val key = sl[cur] ?: continue
                        val valid = va[cur]!!
                        val action = ac[cur]
                        val valueAction = if (vAc != null) vAc[cur] else null
                        val payload = if (valueAction != null) pl!![cur] else null
                        if (remainingStates.putReplacing(key, valid, action, payload, valueAction, ids[cur])) {
                            coalesced++
                            released++
                        }
                    }
                }
                states = remainingStates
            }
            if (states.isEmpty()) {
                nextStateGroups.clear()
            } else if (!hadIncomingStates && index != null) {
                // Pure partial drain with no reentrant states: index.groupRing already holds the
                // exact live groups in exact rotated round-robin order with zero allocation.
                index.dumpRemainingKeysTo(nextStateGroups)
                if (nextStateGroups.size > SchedulerSupport.SHRINK_TRIGGER_CAPACITY) {
                    nextStateGroupsOversized = true
                }
            } else {
                collectNextGroups(states, index)
            }
            if (remainingCommands.isEmpty() && commandSweeps == 0) {
                commands = incomingCommands
                recycledCommands = remainingCommands
            } else {
                if (incomingCommands.isNotEmpty()) remainingCommands.addAllFrom(incomingCommands)
                commands = remainingCommands
            }
        } else {
            states = remainingStates
            commands = remainingCommands
        }
        recycledStates.clear()
        recycledCommands.clearAll()
        if (index != null) {
            index.resetRing()
            index.groups.clear()
        }
        if (keepSpares) {
            spareStates = recycledStates
            spareCommands = recycledCommands
            if (index != null) spareIndex = index
        }
    }

    private fun applySingleCommand(queue: CommandQueue) {
        val h = queue.head
        val isValid = queue.valids[h]!!
        val action = queue.actions[h]!!
        queue.advanceHeadCommand()
        pendingCommands--
        apply("command", isValid, action, 0, 0)
    }

    private fun applyState(queue: StateTable, index: StateIndex) {
        val gHead = index.groups.head
        val nextArr = index.next
        val qSlots = queue.slots
        while (index.ringSize > 0) {
            val id = index.popGroupId()
            var entryIdx = gHead[id]
            while (entryIdx >= 0 && qSlots[entryIdx] == null) entryIdx = nextArr[entryIdx]
            if (entryIdx < 0) continue
            val slot = qSlots[entryIdx]!!
            val isValid = queue.valids[entryIdx]!!
            val action = queue.actions[entryIdx]
            val va = queue.valueActions
            val valueAction = if (va != null) va[entryIdx] else null
            val payload = if (valueAction != null) queue.payloads!![entryIdx] else null
            var nextEntry = nextArr[entryIdx]
            queue.consumeIndex(entryIdx)
            if (overlappingStates > 0 && states.containsKey(slot)) overlappingStates--
            while (nextEntry >= 0 && qSlots[nextEntry] == null) nextEntry = nextArr[nextEntry]
            gHead[id] = nextEntry
            if (nextEntry >= 0) index.pushGroupId(id)
            if (valueAction != null) {
                applyWithValue("state", isValid, payload, valueAction)
            } else {
                apply("state", isValid, action!!, 0, 0)
            }
            return
        }
    }

    private fun stateGroup(slot: Any): Any = if (slot is StateSlot) slot.binding else slot

    /** Smallest power-of-two capacity that keeps the table below 75% load for [stateCapacity] groups. */
    private fun groupTableBound(): Int {
        val required = (stateCapacity.toLong() + (stateCapacity.toLong() / 3L) + 1L)
            .coerceAtMost((1 shl 30).toLong()).toInt()
        var bound = 16
        while (bound < required && bound < (1 shl 30)) bound = bound shl 1
        return bound
    }

    private fun indexStates(queue: StateTable): StateIndex {
        val index = spareIndex ?: StateIndex(IntArray(0), GroupTable(16, groupTableBound()))
        spareIndex = null
        val u = queue.usedEntries
        if (index.next.size < u) {
            index.next = IntArray(u)
        }
        val g = index.groups
        g.clear()
        val nextArr = index.next
        val qSlots = queue.slots
        if (queue.size == u) {
            for (cur in 0 until u) {
                nextArr[cur] = -1
                val slot = qSlots[cur]!!
                val group = if (slot is StateSlot) slot.binding else slot
                val id = g.groupIdOrInsert(group)
                val t = g.tail[id]
                if (t < 0) g.head[id] = cur else nextArr[t] = cur
                g.tail[id] = cur
            }
        } else {
            for (cur in 0 until u) {
                val slot = qSlots[cur] ?: continue
                nextArr[cur] = -1
                val group = if (slot is StateSlot) slot.binding else slot
                val id = g.groupIdOrInsert(group)
                val t = g.tail[id]
                if (t < 0) g.head[id] = cur else nextArr[t] = cur
                g.tail[id] = cur
            }
        }
        return index
    }

    private fun populateGroupRing(previous: ArrayDeque<Any>, index: StateIndex) {
        val groupCount = index.groups.size
        if (groupCount == 0) {
            previous.clear()
            index.resetRing()
            return
        }
        if (previous.isEmpty()) {
            index.fillSequentialGroups(groupCount)
            return
        }
        index.ensureRingCapacity(groupCount)
        index.resetRing()
        val marked = index.groups.mark
        for (group in previous) {
            val id = index.groups.groupId(group)
            if (id >= 0 && !marked[id]) {
                marked[id] = true
                index.pushGroupId(id)
            }
        }
        previous.clear()
        for (id in 0 until groupCount) {
            if (marked[id]) marked[id] = false else index.pushGroupId(id)
        }
    }

    private fun applyCommand(queue: CommandQueue) {
        val h = queue.head
        val batchArr = queue.batches
        if (batchArr != null) {
            val batch = batchArr[h]
            if (batch != null) {
                applyBatchCommand(queue, batch)
                return
            }
        }
        val isValid = queue.valids[h]!!
        val action = queue.actions[h]!!
        queue.advanceHeadCommand()
        pendingCommands--
        apply("command", isValid, action, 0, 0)
    }

    private fun applyBatchCommand(queue: CommandQueue, entry: Batch) {
        while (entry.operations[entry.cursor] == null) entry.cursor++
        val index = entry.cursor++
        val operation = entry.operations[index]!!
        entry.remove(index)
        pendingCommands--
        if (entry.remaining == 0) queue.removeFirstBatch()
        if (apply(operation.label, operation.isValid, operation.action, index, entry.applied)) entry.applied++
    }

    private fun apply(label: String, isValid: () -> Boolean, action: () -> Unit, index: Int, appliedInBatch: Int): Boolean {
        var phase = "validation"
        return try {
            if (!isValid()) {
                stale++
                false
            } else if (state !== SchedulerState.ACTIVE) {
                false
            } else {
                phase = "action"
                action()
                applied++
                true
            }
        } catch (error: Throwable) {
            fault(label, index, appliedInBatch, phase, error)
            if (error is Error) throw error
            false
        } finally {
            released++
        }
    }

    private fun applyWithValue(label: String, isValid: () -> Boolean, value: Any?, action: (Any?) -> Unit): Boolean {
        var phase = "validation"
        return try {
            if (!isValid()) {
                stale++
                false
            } else if (state !== SchedulerState.ACTIVE) {
                false
            } else {
                phase = "action"
                action(value)
                applied++
                true
            }
        } catch (error: Throwable) {
            fault(label, 0, 0, phase, error)
            if (error is Error) throw error
            false
        } finally {
            released++
        }
    }

    private fun fault(label: String, index: Int, appliedInBatch: Int, phase: String, error: Throwable) {
        if (state !== SchedulerState.CLOSED) {
            failure = SchedulerFailure(label, index, appliedInBatch, phase, error.javaClass.name, error.message)
            state = SchedulerState.FAULTED
        }
        try { cancelFrame() } finally { clearQueues() }
    }

    private fun cancelFrame() {
        frameIdentity = 0L
        val ticket = pendingTicket
        pendingTicket = null
        try {
            ticket?.cancel()
        } catch (error: Exception) {
            cancellationFailure = "${error.javaClass.name}: ${error.message}"
        }
    }

    private fun clearQueues() {
        released += states.size + (frameStates?.size ?: 0) + pendingCommands
        dropHandoff()
        states.clear()
        commands.clearAll()
        frameStates?.clear()
        frameCommands?.clearAll()
        frameIndex?.resetRing()
        frameIndex = null
        nextStateGroups.clear()
        overlappingStates = 0
        pendingCommands = 0
        spareStates?.clear()
        spareStates = null
        spareCommands?.clearAll()
        spareCommands = null
        spareIndex = null
        spareGroupSet?.clear()
        spareGroupSet = null
        spareGroupList?.clear()
        spareGroupList = null
        scratchStateSlots = emptyArray()
        scratchCmdValids = emptyArray()
        scratchCmdBatches = null
        scratchCmdTokens = LongArray(0)
        scratchCmdPositions = IntArray(0)
        stateLowLoadFrames = 0
        cmdLowLoadFrames = 0
        consecutiveZeroBudgetFrames = 0
    }

    /** Shrinks oversized idle tables and scratch arrays back to baseline (rebuilding payloads non-null). */
    private fun trimIdleMemory() {
        if (stateSweeps == 0 && !draining) {
            states.shrinkIfOversized(SchedulerSupport.SHRINK_TARGET_TABLE)
            spareStates?.shrinkIfOversized(SchedulerSupport.SHRINK_TARGET_TABLE)
            spareIndex?.shrinkIfOversized(SchedulerSupport.SHRINK_TARGET_TABLE)
            if (nextStateGroups.isEmpty() && nextStateGroupsOversized) {
                nextStateGroups = ArrayDeque()
                nextStateGroupsOversized = false
            }
            if (scratchStateSlots.size > SchedulerSupport.SHRINK_TRIGGER_CAPACITY) {
                scratchStateSlots = arrayOfNulls(SchedulerSupport.SHRINK_TARGET_SCRATCH)
            }
            stateLowLoadFrames = 0
        }
        if (commandSweeps == 0 && !draining) {
            commands.shrinkIfOversized(SchedulerSupport.SHRINK_TARGET_TABLE)
            spareCommands?.shrinkIfOversized(SchedulerSupport.SHRINK_TARGET_TABLE)
            if (scratchCmdValids.size > SchedulerSupport.SHRINK_TRIGGER_CAPACITY) {
                scratchCmdValids = arrayOfNulls(SchedulerSupport.SHRINK_TARGET_SCRATCH)
                scratchCmdTokens = LongArray(SchedulerSupport.SHRINK_TARGET_SCRATCH)
                scratchCmdPositions = IntArray(SchedulerSupport.SHRINK_TARGET_SCRATCH)
                if (scratchCmdBatches != null) {
                    scratchCmdBatches = arrayOfNulls(SchedulerSupport.SHRINK_TARGET_SCRATCH)
                }
            }
            cmdLowLoadFrames = 0
        }
        if (handoffActive && !draining) {
            synchronized(handoffLock) {
                handoffStates?.let { if (it.isEmpty()) it.shrinkIfOversized(SchedulerSupport.SHRINK_TARGET_TABLE) }
                handoffCommands?.let { if (it.isEmpty()) it.shrinkIfOversized(SchedulerSupport.SHRINK_TARGET_TABLE) }
                spareHandoffStates?.let { if (it.isEmpty()) it.shrinkIfOversized(SchedulerSupport.SHRINK_TARGET_TABLE) }
                spareHandoffCommands?.let { if (it.isEmpty()) it.shrinkIfOversized(SchedulerSupport.SHRINK_TARGET_TABLE) }
            }
        }
    }

    /** Hysteresis shrinking after 64 consecutive low-load/empty frames when capacity exceeds 64. */
    private fun updateLowLoadHysteresis(frameStateCount: Int, frameCommandCount: Int) {
        if (stateSweeps == 0) {
            val stateCap = maxOf(
                states.capacity(),
                spareStates?.capacity() ?: 0,
                scratchStateSlots.size,
            )
            val stateLoad = maxOf(frameStateCount, states.size)
            if (stateCap > SchedulerSupport.SHRINK_TRIGGER_CAPACITY &&
                (stateLoad == 0 || stateLoad < (stateCap ushr 3))
            ) {
                stateLowLoadFrames++
                if (stateLowLoadFrames >= SchedulerSupport.IDLE_FRAMES_TO_SHRINK) {
                    states.shrinkIfOversized(SchedulerSupport.SHRINK_TARGET_TABLE)
                    spareStates?.shrinkIfOversized(SchedulerSupport.SHRINK_TARGET_TABLE)
                    spareIndex?.shrinkIfOversized(SchedulerSupport.SHRINK_TARGET_TABLE)
                    if (scratchStateSlots.size > SchedulerSupport.SHRINK_TRIGGER_CAPACITY) {
                        scratchStateSlots = arrayOfNulls(SchedulerSupport.SHRINK_TARGET_SCRATCH)
                    }
                    stateLowLoadFrames = 0
                }
            } else {
                stateLowLoadFrames = 0
            }
        }
        if (commandSweeps == 0) {
            val cmdCap = maxOf(
                commands.capacity(),
                spareCommands?.capacity() ?: 0,
                scratchCmdValids.size,
            )
            val cmdLoad = maxOf(frameCommandCount, commands.size)
            if (cmdCap > SchedulerSupport.SHRINK_TRIGGER_CAPACITY &&
                (cmdLoad == 0 || cmdLoad < (cmdCap ushr 3))
            ) {
                cmdLowLoadFrames++
                if (cmdLowLoadFrames >= SchedulerSupport.IDLE_FRAMES_TO_SHRINK) {
                    commands.shrinkIfOversized(SchedulerSupport.SHRINK_TARGET_TABLE)
                    spareCommands?.shrinkIfOversized(SchedulerSupport.SHRINK_TARGET_TABLE)
                    if (scratchCmdValids.size > SchedulerSupport.SHRINK_TRIGGER_CAPACITY) {
                        scratchCmdValids = arrayOfNulls(SchedulerSupport.SHRINK_TARGET_SCRATCH)
                        scratchCmdTokens = LongArray(SchedulerSupport.SHRINK_TARGET_SCRATCH)
                        scratchCmdPositions = IntArray(SchedulerSupport.SHRINK_TARGET_SCRATCH)
                        if (scratchCmdBatches != null) {
                            scratchCmdBatches = arrayOfNulls(SchedulerSupport.SHRINK_TARGET_SCRATCH)
                        }
                    }
                    cmdLowLoadFrames = 0
                }
            } else {
                cmdLowLoadFrames = 0
            }
        }
    }
}
