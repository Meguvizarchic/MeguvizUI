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

enum class SchedulerState { ACTIVE, PAUSED, FAULTED, CLOSED }

enum class RejectionReason { PAUSED, FAULTED, CLOSED, STATE_CAPACITY, COMMAND_CAPACITY, EMPTY_BATCH }

/** Stable owner and property identities provide round-robin fairness between active bindings. */
data class StateSlot(val binding: Any, val property: Any)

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

data class SchedulerFailure(
    val operation: String,
    val operationIndex: Int,
    val appliedInBatch: Int,
    val phase: String,
    val exceptionType: String,
    val message: String?,
)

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
    val SYSTEM_NANO_TIME: () -> Long = System::nanoTime
    val REJECTED_RESULTS: Array<SubmitResult.Rejected> =
        Array(RejectionReason.entries.size) { SubmitResult.Rejected(RejectionReason.entries[it]) }

    fun rejectedResult(reason: RejectionReason): SubmitResult.Rejected =
        REJECTED_RESULTS[reason.ordinal]

    fun mixHash(hash: Int): Int = hash xor (hash ushr 16)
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
     * Flat open-addressing insertion-ordered state table backed by parallel primitive/reference
     * arrays. Replaces `LinkedHashMap<Any, StateEntry>` to eliminate per-slot `Entry` + `StateEntry`
     * heap allocations on steady-state frames while preserving exact insertion order and in-place
     * coalescing semantics.
     *
     * Also stores an optional inline payload + value-consumer (`valueActions`/`payloads`) so
     * [io.github.jichuo1.meguviz.ui.PropertyBinding] submits coalescible snapshots with zero
     * closure allocation and guaranteed physical release on `discardInvalid`/`pause`/`close`.
     */
    private class StateTable(initialCapacity: Int = 16) {
        private var table: IntArray = IntArray(initialCapacity)
        private var tableMask: Int = initialCapacity - 1
        var slots: Array<Any?> = arrayOfNulls(initialCapacity)
        var valids: Array<(() -> Boolean)?> = arrayOfNulls(initialCapacity)
        var actions: Array<(() -> Unit)?> = arrayOfNulls(initialCapacity)
        var valueActions: Array<((Any?) -> Unit)?> = arrayOfNulls(initialCapacity)
        var payloads: Array<Any?> = arrayOfNulls(initialCapacity)
        private var hashes: IntArray = IntArray(initialCapacity)
        var entryIds: LongArray = LongArray(initialCapacity)
        var revisions: LongArray = LongArray(initialCapacity)
        // Tracks the highest revision rolled back on a live entry so a later-unwinding coalesced
        // producer never resurrects an already-rejected earlier value.
        var abandonedBelow: LongArray = LongArray(initialCapacity)
        private var orderPrev: IntArray = IntArray(initialCapacity)
        private var orderNext: IntArray = IntArray(initialCapacity)
        var size: Int = 0
            private set
        private var usedEntries: Int = 0
        private var freeHead: Int = -1
        var orderHead: Int = -1
            private set
        private var orderTail: Int = -1

        fun isEmpty(): Boolean = size == 0
        fun isNotEmpty(): Boolean = size > 0
        fun nextOf(idx: Int): Int = orderNext[idx]

        fun containsKey(slot: Any): Boolean = findIndex(slot) >= 0

        fun findIndex(slot: Any): Int {
            if (size == 0) return -1
            return findIndexWithHash(slot, SchedulerSupport.mixHash(slot.hashCode()))
        }

        fun findIndexWithHash(slot: Any, hash: Int): Int {
            if (size == 0) return -1
            var bucket = hash and tableMask
            while (true) {
                val encoded = table[bucket]
                if (encoded == 0) return -1
                val idx = encoded - 1
                if (hashes[idx] == hash && slots[idx] == slot) return idx
                bucket = (bucket + 1) and tableMask
            }
        }

        fun isAliveAt(idx: Int, slot: Any): Boolean =
            idx in 0 until slots.size && slots[idx] == slot

        fun updateExisting(idx: Int, isValid: () -> Boolean, action: () -> Unit): Long {
            valids[idx] = isValid
            actions[idx] = action
            valueActions[idx] = null
            payloads[idx] = null
            val rev = revisions[idx] + 1L
            revisions[idx] = rev
            return rev
        }

        fun updateExistingWithValue(
            idx: Int,
            isValid: () -> Boolean,
            value: Any?,
            valueAction: (Any?) -> Unit,
        ): Long {
            valids[idx] = isValid
            actions[idx] = null
            valueActions[idx] = valueAction
            payloads[idx] = value
            val rev = revisions[idx] + 1L
            revisions[idx] = rev
            return rev
        }

        fun restoreExisting(idx: Int, isValid: () -> Boolean, action: () -> Unit, previousRevision: Long) {
            valids[idx] = isValid
            actions[idx] = action
            valueActions[idx] = null
            payloads[idx] = null
            revisions[idx] = previousRevision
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
            if (size >= (table.size ushr 1) + (table.size ushr 2)) growTable()
            var bucket = hash and tableMask
            while (table[bucket] != 0) bucket = (bucket + 1) and tableMask
            val idx = allocateEntry()
            slots[idx] = slot
            valids[idx] = isValid
            actions[idx] = action
            valueActions[idx] = valueAction
            payloads[idx] = value
            hashes[idx] = hash
            entryIds[idx] = entryId
            revisions[idx] = 1L
            abandonedBelow[idx] = 0L
            val tail = orderTail
            orderPrev[idx] = tail
            orderNext[idx] = -1
            if (tail >= 0) orderNext[tail] = idx else orderHead = idx
            orderTail = idx
            table[bucket] = idx + 1
            size++
            return idx
        }

        /**
         * Inserts or replaces [slot], keeping [entryId] on overwrite so reentrant overwrite replaces
         * the mapped entry identity just like `LinkedHashMap.put`. Returns `true` if coalesced.
         */
        fun putReplacing(
            slot: Any,
            isValid: () -> Boolean,
            action: (() -> Unit)?,
            value: Any?,
            valueAction: ((Any?) -> Unit)?,
            entryId: Long,
        ): Boolean {
            val hash = SchedulerSupport.mixHash(slot.hashCode())
            val existing = findIndexWithHash(slot, hash)
            if (existing >= 0) {
                valids[existing] = isValid
                actions[existing] = action
                valueActions[existing] = valueAction
                payloads[existing] = value
                entryIds[existing] = entryId
                revisions[existing]++
                abandonedBelow[existing] = 0L
                return true
            }
            insertNewWithHash(slot, hash, isValid, action, value, valueAction, entryId)
            return false
        }

        fun removeIndex(idx: Int) {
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
            val prev = orderPrev[idx]
            val next = orderNext[idx]
            if (prev >= 0) orderNext[prev] = next else orderHead = next
            if (next >= 0) orderPrev[next] = prev else orderTail = prev
            slots[idx] = null
            valids[idx] = null
            actions[idx] = null
            valueActions[idx] = null
            payloads[idx] = null
            entryIds[idx] = 0L
            revisions[idx] = 0L
            abandonedBelow[idx] = 0L
            orderPrev[idx] = -1
            orderNext[idx] = freeHead
            freeHead = idx
            size--
        }

        fun copyKeysInto(dest: Array<Any?>) {
            var out = 0
            var cur = orderHead
            while (cur >= 0) {
                dest[out++] = slots[cur]
                cur = orderNext[cur]
            }
        }

        fun clear() {
            if (size == 0) return
            var cur = orderHead
            while (cur >= 0) {
                val next = orderNext[cur]
                slots[cur] = null
                valids[cur] = null
                actions[cur] = null
                valueActions[cur] = null
                payloads[cur] = null
                entryIds[cur] = 0L
                revisions[cur] = 0L
                abandonedBelow[cur] = 0L
                cur = next
            }
            table.fill(0)
            size = 0
            usedEntries = 0
            freeHead = -1
            orderHead = -1
            orderTail = -1
        }

        private fun removeAtBucket(removeBucket: Int) {
            var hole = removeBucket
            var scan = (hole + 1) and tableMask
            while (true) {
                val encoded = table[scan]
                if (encoded == 0) {
                    table[hole] = 0
                    return
                }
                val ideal = hashes[encoded - 1] and tableMask
                if (((hole - ideal) and tableMask) < ((scan - ideal) and tableMask)) {
                    table[hole] = encoded
                    hole = scan
                }
                scan = (scan + 1) and tableMask
            }
        }

        private fun allocateEntry(): Int {
            val free = freeHead
            if (free >= 0) {
                freeHead = orderNext[free]
                return free
            }
            val idx = usedEntries
            if (idx == slots.size) growEntries()
            usedEntries = idx + 1
            return idx
        }

        private fun growEntries() {
            val newCap = slots.size shl 1
            check(newCap > 0) { "State table entry capacity overflow" }
            slots = slots.copyOf(newCap)
            valids = valids.copyOf(newCap)
            actions = actions.copyOf(newCap)
            valueActions = valueActions.copyOf(newCap)
            payloads = payloads.copyOf(newCap)
            hashes = hashes.copyOf(newCap)
            entryIds = entryIds.copyOf(newCap)
            revisions = revisions.copyOf(newCap)
            abandonedBelow = abandonedBelow.copyOf(newCap)
            orderPrev = orderPrev.copyOf(newCap)
            orderNext = orderNext.copyOf(newCap)
        }

        private fun growTable() {
            val newCap = table.size shl 1
            check(newCap > 0) { "State table hash capacity overflow" }
            val newTable = IntArray(newCap)
            val newMask = newCap - 1
            var cur = orderHead
            while (cur >= 0) {
                var bucket = hashes[cur] and newMask
                while (newTable[bucket] != 0) bucket = (bucket + 1) and newMask
                newTable[bucket] = cur + 1
                cur = orderNext[cur]
            }
            table = newTable
            tableMask = newMask
        }
    }

    /**
     * Circular parallel-array FIFO command queue storing either a single command
     * (`valids[pos] != null`, `actions[pos]` is `() -> Unit`, `tokens[pos] != 0L`) or a [Batch]
     * (`valids[pos] == null`, `actions[pos]` is [Batch], `tokens[pos] == 0L`). Eliminates
     * per-command wrapper object allocation while preserving O(1) logical discard + O(C) compaction.
     */
    private class CommandQueue(initialCapacity: Int = 16) {
        var valids: Array<(() -> Boolean)?> = arrayOfNulls(initialCapacity)
        var actions: Array<Any?> = arrayOfNulls(initialCapacity)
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
            val pos = (head + size) and mask
            valids[pos] = null
            actions[pos] = batch
            tokens[pos] = 0L
            size++
        }

        fun addAllFrom(other: CommandQueue) {
            val otherSize = other.size
            if (otherSize == 0) return
            ensureCapacity(size + otherSize)
            val otherHead = other.head
            val otherMask = other.mask
            for (i in 0 until otherSize) {
                val src = (otherHead + i) and otherMask
                val action = other.actions[src] ?: continue
                val dst = (head + size) and mask
                valids[dst] = other.valids[src]
                actions[dst] = action
                tokens[dst] = other.tokens[src]
                size++
            }
        }

        fun peekFirstAction(): Any? = if (size == 0) null else actions[head]
        fun peekFirstValid(): (() -> Boolean)? = valids[head]

        fun removeFirst() {
            val h = head
            valids[h] = null
            actions[h] = null
            tokens[h] = 0L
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
                tokens[hintPos] = 0L
                return true
            }
            for (i in 0 until size) {
                val pos = (head + i) and mask
                if (tokens[pos] == token && actions[pos] != null) {
                    valids[pos] = null
                    actions[pos] = null
                    tokens[pos] = 0L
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
                    tokens[pos] = 0L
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
            var write = 0
            for (read in 0 until count) {
                val src = (head + read) and mask
                val action = actions[src] ?: continue
                if (action is Batch && action.remaining <= 0) continue
                if (write != read) {
                    val dst = (head + write) and mask
                    valids[dst] = valids[src]
                    actions[dst] = action
                    tokens[dst] = tokens[src]
                }
                write++
            }
            for (clear in write until count) {
                val pos = (head + clear) and mask
                valids[pos] = null
                actions[pos] = null
                tokens[pos] = 0L
            }
            size = write
            modCount++
        }

        fun clearAll() {
            if (size == 0) return
            for (i in 0 until size) {
                val pos = (head + i) and mask
                val action = actions[pos]
                if (action is Batch) action.clear()
                valids[pos] = null
                actions[pos] = null
                tokens[pos] = 0L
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

        private fun resize(newCap: Int) {
            val newValids = arrayOfNulls<(() -> Boolean)>(newCap)
            val newActions = arrayOfNulls<Any>(newCap)
            val newTokens = LongArray(newCap)
            for (i in 0 until size) {
                val src = (head + i) and mask
                newValids[i] = valids[src]
                newActions[i] = actions[src]
                newTokens[i] = tokens[src]
            }
            valids = newValids
            actions = newActions
            tokens = newTokens
            head = 0
            mask = newCap - 1
            modCount++
        }
    }

    /**
     * Reusable open-addressing group table. Group ids are assigned in insertion order, so
     * [keyAt] iterates groups in the same order as the previous LinkedHashMap implementation.
     * Only these index buffers are reused across frames; the state/command queues are separate.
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
        var mark: BooleanArray = BooleanArray(initialCapacity)
        var size = 0
            private set
        private var capacity = initialCapacity
        private var mask = initialCapacity - 1

        fun clear() {
            keys.fill(null)
            groupKeys.fill(null, 0, size)
            // Defensive: orderedGroups resets the marks it sets, but a future early return must
            // not leave stale marks behind.
            mark.fill(false, 0, size)
            size = 0
        }

        fun groupId(key: Any): Int {
            var index = key.hashCode() and mask
            var probes = 0
            while (probes++ < capacity) {
                val existing = keys[index]
                if (existing == null) return -1
                if (existing == key) return ids[index] - 1
                index = (index + 1) and mask
            }
            return -1
        }

        fun groupIdOrInsert(key: Any): Int {
            var index = key.hashCode() and mask
            var probes = 0
            while (probes++ < capacity) {
                val existing = keys[index]
                if (existing == null) {
                    if (size >= (capacity ushr 1) + (capacity ushr 2)) {
                        grow()
                        return groupIdOrInsert(key)
                    }
                    val id = size++
                    keys[index] = key
                    ids[index] = id + 1
                    groupKeys[id] = key
                    head[id] = -1
                    tail[id] = -1
                    return id
                }
                if (existing == key) return ids[index] - 1
                index = (index + 1) and mask
            }
            // Unreachable while the table stays below 75% load; fail closed rather than loop.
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
            mark = BooleanArray(newCapacity)
            capacity = newCapacity
            mask = newCapacity - 1
            for (id in 0 until oldSize) {
                head[id] = oldHead[id]
                tail[id] = oldTail[id]
                groupKeys[id] = oldGroupKeys[id]
            }
            for (index in oldKeys.indices) {
                val key = oldKeys[index] ?: continue
                var slot = key.hashCode() and mask
                while (keys[slot] != null) slot = (slot + 1) and mask
                keys[slot] = key
                ids[slot] = oldIds[index]
            }
        }
    }

    private class StateIndex(
        var slots: Array<Any?>,
        var next: IntArray,
        var groups: GroupTable,
        var entryIndices: IntArray = IntArray(slots.size),
        var usedSlots: Int = 0,
    )

    private val useSystemClock: Boolean =
        nanoTime === SchedulerSupport.SYSTEM_NANO_TIME || nanoTime == SchedulerSupport.SYSTEM_NANO_TIME

    private var states = StateTable()
    private var driver: UiFrameDriver? = driver
    private var commands = CommandQueue()
    private var frameStates: StateTable? = null
    private var frameCommands: CommandQueue? = null
    private var frameGroups: ArrayDeque<Any>? = null
    private var frameIndex: StateIndex? = null
    private var spareIndex: StateIndex? = null
    private var spareStates: StateTable? = null
    private var spareCommands: CommandQueue? = null
    private var spareGroupSet: MutableSet<Any>? = null
    private var spareGroupList: MutableList<Any>? = null
    // Reusable outermost discardInvalid snapshot buffers (cleared in finally).
    private var scratchStateSlots: Array<Any?> = emptyArray()
    private var scratchCmdItems: Array<Any?> = emptyArray()
    private var scratchCmdTokens: LongArray = LongArray(0)
    private var scratchCmdPositions: IntArray = IntArray(0)

    // --- Asynchronous submission handoff ---------------------------------------------
    // Producers append here under `handoffLock` from any thread; the owner merges everything into
    // the queues in [mergeHandoff]. Buffers are lazily allocated on first async use so synchronous
    // sessions allocate nothing and pay zero monitor traffic during drain/close.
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

    // Lazily sized deque instead of eagerly allocating O(stateCapacity) upfront.
    private var nextStateGroups = ArrayDeque<Any>()
    private var stateEntrySeq = 0L
    private var commandTokenSeq = 0L
    private var overlappingStates = 0
    private var pendingCommands = 0
    private var pendingTicket: FrameTicket? = null
    private var frameIdentity = 0L
    private var frameSequence = 0L
    private var requestingFrame = false
    private val frameCallback: (FrameBudget) -> Unit = { budget -> onFrameDelivered(budget) }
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

    val driverOwner: String = checkNotNull(driver).owner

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
        require(stateCapacity > 0 && commandCapacity > 0)
        require(maxOperationsPerFrame > 0 && maxFrameWorkNanos > 0)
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

    fun submitState(slot: Any, isValid: () -> Boolean = { true }, action: () -> Unit): SubmitResult {
        assertOwner()
        rejectionForState()?.let { return reject(it) }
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
        rejectionForState()?.let { return reject(it) }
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
        val hash = SchedulerSupport.mixHash(slot.hashCode())
        val queuedIdx = states.findIndexWithHash(slot, hash)
        if (queuedIdx >= 0) {
            states.updateExisting(queuedIdx, isValid, action)
            coalesced++
            released++
            return SubmitResult.Coalesced
        }
        val frameQueue = frameStates
        val overlaps = frameQueue != null && frameQueue.findIndexWithHash(slot, hash) >= 0
        if (pendingStateCount >= stateCapacity && !overlaps) return null
        states.insertNewWithHash(slot, hash, isValid, action, null, null, ++stateEntrySeq)
        if (overlaps) overlappingStates++
        return SubmitResult.Accepted
    }

    private fun enqueueStateWithValue(
        slot: Any,
        isValid: () -> Boolean,
        value: Any?,
        valueAction: (Any?) -> Unit,
    ): SubmitResult? {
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
        if (pendingStateCount >= stateCapacity && !overlaps) return null
        states.insertNewWithHash(slot, hash, isValid, null, value, valueAction, ++stateEntrySeq)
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
        rejectionForState()?.let { return reject(it) }
        if (updates.isEmpty()) return reject(RejectionReason.EMPTY_BATCH)
        var queuedNewSlot = false
        for (i in updates.indices) {
            val update = updates[i]
            val result = enqueueState(update.slot, update.isValid, update.action)
            if (result == null) {
                requestIfNeeded()
                return reject(RejectionReason.STATE_CAPACITY)
            }
            accepted++
            if (result === SubmitResult.Accepted) queuedNewSlot = true
        }
        requestIfNeeded()
        return if (queuedNewSlot) SubmitResult.Accepted else SubmitResult.Coalesced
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
            rejectionForState()?.let { return handoffReject(it) }
            val staged = handoffStates ?: StateTable().also {
                handoffStates = it
                if (spareHandoffStates == null) spareHandoffStates = StateTable()
            }
            val hash = SchedulerSupport.mixHash(slot.hashCode())
            val existingIdx = staged.findIndexWithHash(slot, hash)
            if (existingIdx >= 0) {
                prevIsValid = staged.valids[existingIdx]
                prevAction = staged.actions[existingIdx]
                prevRevision = staged.revisions[existingIdx]
                revision = staged.updateExisting(existingIdx, isValid, action)
                entryIdx = existingIdx
                handoffCoalesced++
                wasCoalesced = true
            } else {
                if (staged.size >= stateCapacity) {
                    return handoffReject(RejectionReason.STATE_CAPACITY)
                }
                entryIdx = staged.insertNewWithHash(slot, hash, isValid, action, null, null, 0L)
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
            unwindRefusedState(
                slot, entryIdx, wasCoalesced, prevIsValid, prevAction, prevRevision, revision,
                dispatcher, epoch, verdict, retryDispatch = false,
            )
            throw failure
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
            rejectionForState()?.let { return handoffReject(it) }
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
            unwindRefusedCommand(token, dispatcher, epoch, retryDispatch = false)
            throw failure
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
                if (staged != null && staged.isAliveAt(entryIdx, slot)) {
                    if (wasCoalesced) {
                        if (staged.revisions[entryIdx] == revision) {
                            if (prevRevision <= staged.abandonedBelow[entryIdx]) {
                                // The earlier creator/coalescer already rolled back; remove the slot
                                // instead of resurrecting an already-rejected value.
                                staged.removeIndex(entryIdx)
                            } else {
                                staged.restoreExisting(entryIdx, prevIsValid!!, prevAction!!, prevRevision)
                            }
                        } else if (revision > staged.abandonedBelow[entryIdx]) {
                            staged.abandonedBelow[entryIdx] = revision
                        }
                        if (handoffCoalesced > 0L) handoffCoalesced--
                    } else {
                        if (staged.revisions[entryIdx] == revision) {
                            staged.removeIndex(entryIdx)
                        } else {
                            // Another producer coalesced onto our staged slot while post was in
                            // flight; mark our revision abandoned so if that coalescer also rolls
                            // back it removes the slot instead of resurrecting our rejected value.
                            if (revision > staged.abandonedBelow[entryIdx]) {
                                staged.abandonedBelow[entryIdx] = revision
                            }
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
        if (fromDispatch) {
            handoffDispatchPending.set(false)
            assertOwner()
            if (!handoffHasData) return
        } else {
            assertOwner()
            if (!handoffActive) return
            handoffDispatchPending.set(false)
            if (!handoffHasData) return
        }
        var stagedStates: StateTable? = null
        var stagedCommands: CommandQueue? = null
        synchronized(handoffLock) {
            if (state != SchedulerState.ACTIVE) {
                if (state == SchedulerState.CLOSED || state == SchedulerState.FAULTED) {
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
                var cur = drainedStates.orderHead
                while (cur >= 0) {
                    val next = drainedStates.nextOf(cur)
                    val slot = drainedStates.slots[cur]!!
                    val valid = drainedStates.valids[cur]!!
                    val action = drainedStates.actions[cur]!!
                    checkNotNull(enqueueState(slot, valid, action)) { "handoff fast path admitted beyond capacity" }
                    cur = next
                }
            }
            if (drainedCommands != null) {
                val count = drainedCommands.size
                val head = drainedCommands.head
                val mask = drainedCommands.mask
                for (i in 0 until count) {
                    val pos = (head + i) and mask
                    val valid = drainedCommands.valids[pos] ?: continue
                    @Suppress("UNCHECKED_CAST")
                    val action = drainedCommands.actions[pos] as (() -> Unit)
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
            var cur = hs.orderHead
            while (cur >= 0) {
                val next = hs.nextOf(cur)
                val slot = hs.slots[cur]!!
                val valid = hs.valids[cur]!!
                val action = hs.actions[cur]!!
                if (enqueueState(slot, valid, action) == null) {
                    leftovers.insertNewWithHash(slot, SchedulerSupport.mixHash(slot.hashCode()), valid, action, null, null, 0L)
                }
                cur = next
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
                val valid = hc.valids[pos] ?: continue
                @Suppress("UNCHECKED_CAST")
                val action = hc.actions[pos] as (() -> Unit)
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

    fun submitCommand(isValid: () -> Boolean = { true }, action: () -> Unit): SubmitResult {
        assertOwner()
        rejectionForState()?.let { return reject(it) }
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
        rejectionForState()?.let { return reject(it) }
        if (operations.isEmpty()) return reject(RejectionReason.EMPTY_BATCH)
        if (operations.size > commandCapacity - pendingCommands) return reject(RejectionReason.COMMAND_CAPACITY)
        return enqueueBatch(Batch(operations.toTypedArray<ScheduledOperation?>()))
    }

    /** Convenience overload with the same admission, snapshot and FIFO contract as the list form. */
    fun submitBatch(vararg operations: ScheduledOperation): SubmitResult {
        assertOwner()
        rejectionForState()?.let { return reject(it) }
        if (operations.isEmpty()) return reject(RejectionReason.EMPTY_BATCH)
        if (operations.size > commandCapacity - pendingCommands) return reject(RejectionReason.COMMAND_CAPACITY)
        val snapshot = arrayOfNulls<ScheduledOperation>(operations.size)
        operations.copyInto(snapshot)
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
        if (state == SchedulerState.CLOSED || state == SchedulerState.FAULTED) return
        state = SchedulerState.PAUSED
        // A driver cancel that raises an Error must not skip the queue cleanup.
        try { cancelFrame() } finally { if (clearPending) clearQueues() }
    }

    fun resume() {
        assertOwner()
        check(state == SchedulerState.PAUSED) { "Only a paused scheduler can resume" }
        state = SchedulerState.ACTIVE
        // Work staged before the pause was deliberately left queued; bring it in now.
        mergeHandoff(fromDispatch = false, requestFrame = false)
        requestIfNeeded()
    }

    /** Caller must reconcile or rebuild actual state first. Failed operations are never retried. */
    fun recover() {
        assertOwner()
        check(state == SchedulerState.FAULTED) { "Only a faulted scheduler can recover" }
        failure = null
        state = SchedulerState.ACTIVE
        mergeHandoff(fromDispatch = false, requestFrame = true)
    }

    /** Physically releases invalid pending work after rebind/release, without executing actions. */
    fun discardInvalid() {
        assertOwner()
        if (state == SchedulerState.CLOSED || state == SchedulerState.FAULTED) return
        // Fast O(1) empty-queue shortcut: avoids any scan or buffer touches on the common teardown path.
        if (states.isEmpty() && (frameStates == null || frameStates!!.isEmpty()) && pendingCommands == 0) {
            if (state == SchedulerState.ACTIVE && handoffHadLeftover) {
                mergeHandoff(fromDispatch = false, requestFrame = !draining)
            }
            if (pendingStateCount == 0 && pendingCommandCount == 0 && frameIdentity != 0L) cancelFrame()
            return
        }
        var removedState = false
        stateSweeps++
        try {
            if (states.isNotEmpty()) {
                if (sweepStateQueue(states, frameStates)) removedState = true
            }
            val activeFrameStates = frameStates
            if (activeFrameStates != null && activeFrameStates.isNotEmpty() &&
                state != SchedulerState.CLOSED && state != SchedulerState.FAULTED
            ) {
                if (sweepStateQueue(activeFrameStates, states)) removedState = true
            }
        } finally {
            stateSweeps--
        }
        if (state == SchedulerState.CLOSED || state == SchedulerState.FAULTED) return

        var removedCommand = false
        if (commands.isNotEmpty() || (frameCommands != null && frameCommands!!.isNotEmpty())) {
            commandSweeps++
            try {
                if (commands.isNotEmpty()) {
                    if (sweepCommandQueue(commands)) removedCommand = true
                }
                val activeFrameCommands = frameCommands
                if (activeFrameCommands != null && activeFrameCommands.isNotEmpty() &&
                    state != SchedulerState.CLOSED && state != SchedulerState.FAULTED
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
        if (state == SchedulerState.CLOSED || state == SchedulerState.FAULTED) return

        if (removedState) {
            pruneGroupOrder()
        }
        // If discarding freed capacity while async leftovers waited behind a full queue, pull them
        // in now before possibly cancelling the pending frame.
        if ((removedState || removedCommand) && state == SchedulerState.ACTIVE && handoffHadLeftover) {
            mergeHandoff(fromDispatch = false, requestFrame = !draining)
        }
        if (pendingStateCount == 0 && pendingCommandCount == 0) cancelFrame()
    }

    private fun sweepStateQueue(queue: StateTable, other: StateTable?): Boolean {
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
                if (state == SchedulerState.CLOSED || state == SchedulerState.FAULTED) return removed
                val slot = snapshot[i]!!
                val idx = queue.findIndex(slot)
                if (idx < 0) continue
                val entryId = queue.entryIds[idx]
                val valid = checkPending("state", queue.valids[idx]!!, 0, 0) ?: return removed
                if (!valid) {
                    val afterIdx = queue.findIndex(slot)
                    if (afterIdx >= 0 && queue.entryIds[afterIdx] == entryId) {
                        if (other != null && other.containsKey(slot)) overlappingStates--
                        queue.removeIndex(afterIdx)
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
        val items: Array<Any?>
        val tokens: LongArray
        val positions: IntArray
        if (useScratch) {
            if (scratchCmdItems.size < qSize) {
                scratchCmdItems = arrayOfNulls(qSize)
                scratchCmdTokens = LongArray(qSize)
                scratchCmdPositions = IntArray(qSize)
            }
            items = scratchCmdItems
            tokens = scratchCmdTokens
            positions = scratchCmdPositions
        } else {
            items = arrayOfNulls(qSize)
            tokens = LongArray(qSize)
            positions = IntArray(qSize)
        }
        val savedMod = queue.modCount
        var count = 0
        val head = queue.head
        val mask = queue.mask
        for (i in 0 until qSize) {
            val pos = (head + i) and mask
            val action = queue.actions[pos] ?: continue
            if (action is Batch) {
                items[count] = action
                tokens[count] = 0L
                positions[count] = pos
                count++
            } else {
                items[count] = queue.valids[pos]
                tokens[count] = queue.tokens[pos]
                positions[count] = pos
                count++
            }
        }
        var removed = false
        try {
            for (i in 0 until count) {
                val token = tokens[i]
                if (token == 0L) {
                    val entry = items[i] as Batch
                    for (index in entry.cursor until entry.operations.size) {
                        if (state == SchedulerState.CLOSED || state == SchedulerState.FAULTED) return removed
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
                    if (state == SchedulerState.CLOSED || state == SchedulerState.FAULTED) return removed
                    @Suppress("UNCHECKED_CAST")
                    val isValid = items[i] as () -> Boolean
                    val valid = checkPending("command", isValid, 0, 0) ?: return removed
                    if (!valid && queue.discardToken(token, positions[i], savedMod)) {
                        pendingCommands--
                        removed = true
                        stale++
                        released++
                    }
                }
            }
        } finally {
            if (useScratch) items.fill(null, 0, count)
        }
        return removed
    }

    private fun pruneGroupOrder() {
        val activeFrameStates = frameStates
        if (states.isEmpty() && (activeFrameStates == null || activeFrameStates.isEmpty())) {
            nextStateGroups.clear()
            frameGroups?.clear()
            return
        }
        val liveGroups = spareGroupSet ?: linkedSetOf()
        spareGroupSet = null
        liveGroups.clear()
        collectStateGroups(states, liveGroups)
        if (activeFrameStates != null) collectStateGroups(activeFrameStates, liveGroups)
        retainLiveGroups(nextStateGroups, liveGroups)
        frameGroups?.let { retainLiveGroups(it, liveGroups) }
        liveGroups.clear()
        spareGroupSet = liveGroups
    }

    private fun collectStateGroups(table: StateTable, target: MutableSet<Any>) {
        var cur = table.orderHead
        while (cur >= 0) {
            target.add(stateGroup(table.slots[cur]!!))
            cur = table.nextOf(cur)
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

    override fun close() {
        assertOwner()
        if (state == SchedulerState.CLOSED) return
        state = SchedulerState.CLOSED
        try { cancelFrame() } finally {
            clearQueues()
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
        if (frameIdentity == 0L || state != SchedulerState.ACTIVE) return
        frameIdentity = 0L
        pendingTicket = null
        drain(budget)
    }

    private fun requestIfNeeded() {
        // pendingCommands rather than commands.isEmpty(): outside a drain they agree, except that a
        // discardInvalid sweep may still hold released entries awaiting compaction.
        if (state != SchedulerState.ACTIVE || draining || frameIdentity != 0L ||
            (states.isEmpty() && pendingCommands == 0)
        ) return
        val identity = ++frameSequence
        frameIdentity = identity
        requestingFrame = true
        requested++
        try {
            val ticket = checkNotNull(driver).requestFrame(frameCallback)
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
        try {
            mergeHandoff(fromDispatch = false, requestFrame = false)
        } catch (failure: Throwable) {
            draining = false
            throw failure
        }
        drained++
        if (commandSweeps > 0) commands.compact()
        frameStates = states
        frameCommands = commands
        val index = if (states.isEmpty()) null else indexStates(states)
        frameIndex = index
        val previousGroups = nextStateGroups
        val ordered = if (index == null) {
            previousGroups.clear()
            previousGroups
        } else {
            orderedGroups(previousGroups, index)
        }
        frameGroups = ordered
        val incomingStates = spareStates ?: StateTable()
        spareStates = null
        val incomingCommands = spareCommands ?: CommandQueue()
        spareCommands = null
        states = incomingStates
        commands = incomingCommands
        val started = currentNanos()
        // A real platform deadline caps the work budget by the time left before it, minus a tail
        // reserved for traversal/draw. An estimated or unknown deadline keeps the fixed budget.
        val reservedTailNanos = 1_000_000L // traversal/draw tail; see docs/guides/scheduler.md
        val deadline = if (budget.estimated) null else budget.deadlineNanos
        val workBudgetNanos = if (deadline == null) {
            maxFrameWorkNanos
        } else {
            val remaining = deadline - started
            if (remaining <= reservedTailNanos) 0L
            else minOf(remaining - reservedTailNanos, maxFrameWorkNanos)
        }
        var operationCount = 0
        try {
            if (workBudgetNanos > 0L) {
                while (state == SchedulerState.ACTIVE && operationCount < maxOperationsPerFrame) {
                    val stateWork = frameStates!!.isNotEmpty()
                    val commandWork = frameCommands!!.isNotEmpty()
                    if (!stateWork && !commandWork) break
                    val now = currentNanos()
                    if (now - started >= workBudgetNanos) break
                    val takeState = stateWork && (!commandWork || preferState)
                    preferState = !takeState
                    if (takeState) applyState() else applyCommand()
                    operationCount++
                }
            }
        } finally {
            var recycledStates = incomingStates
            var recycledCommands = incomingCommands
            val keepSpares = state == SchedulerState.ACTIVE || state == SchedulerState.PAUSED
            if (keepSpares) {
                val remainingStates = frameStates!!
                if (remainingStates.isEmpty() && stateSweeps == 0) {
                    states = incomingStates
                    recycledStates = remainingStates
                } else {
                    if (incomingStates.isNotEmpty()) {
                        var cur = incomingStates.orderHead
                        while (cur >= 0) {
                            val next = incomingStates.nextOf(cur)
                            val key = incomingStates.slots[cur]!!
                            val valid = incomingStates.valids[cur]!!
                            val action = incomingStates.actions[cur]
                            val valueAction = incomingStates.valueActions[cur]
                            val payload = incomingStates.payloads[cur]
                            val id = incomingStates.entryIds[cur]
                            if (remainingStates.putReplacing(key, valid, action, payload, valueAction, id)) {
                                coalesced++
                                released++
                            }
                            cur = next
                        }
                    }
                    states = remainingStates
                }
                if (states.isEmpty()) {
                    frameGroups!!.clear()
                    nextStateGroups = frameGroups!!
                } else {
                    val remainingGroups = spareGroupSet ?: linkedSetOf()
                    spareGroupSet = null
                    remainingGroups.clear()
                    collectStateGroups(states, remainingGroups)
                    nextStateGroups = orderedGroups(frameGroups!!, remainingGroups)
                    remainingGroups.clear()
                    spareGroupSet = remainingGroups
                }
                val remainingCommands = frameCommands!!
                if (remainingCommands.isEmpty() && commandSweeps == 0) {
                    commands = incomingCommands
                    recycledCommands = remainingCommands
                } else {
                    if (incomingCommands.isNotEmpty()) remainingCommands.addAllFrom(incomingCommands)
                    commands = remainingCommands
                }
            } else {
                states = frameStates ?: StateTable()
                commands = frameCommands ?: CommandQueue()
            }
            recycledStates.clear()
            recycledCommands.clearAll()
            if (index != null) {
                // Drop object references; only retain primitive buffers while ACTIVE/PAUSED.
                index.slots.fill(null, 0, index.usedSlots)
                index.usedSlots = 0
                index.groups.clear()
            }
            if (keepSpares) {
                spareStates = recycledStates
                spareCommands = recycledCommands
                if (index != null) spareIndex = index
            }
            frameStates = null
            frameCommands = null
            frameGroups = null
            frameIndex = null
            overlappingStates = 0
            draining = false
            // If handoff leftovers stayed behind a previously full owner queue, pull them in now
            // that this drain freed capacity, before deciding whether another frame is needed.
            if (state == SchedulerState.ACTIVE && handoffHadLeftover) {
                mergeHandoff(fromDispatch = false, requestFrame = false)
            }
            requestIfNeeded()
        }
    }

    private fun applyState() {
        val queue = frameStates!!
        val groups = frameGroups!!
        while (groups.isNotEmpty()) {
            val group = groups.removeFirst()
            val index = frameIndex ?: return
            val id = index.groups.groupId(group)
            if (id < 0) continue
            var head = index.groups.head[id]
            while (head >= 0 && queue.slots[index.entryIndices[head]] == null) head = index.next[head]
            if (head < 0) continue
            val entryIdx = index.entryIndices[head]
            val slot = index.slots[head]!!
            val isValid = queue.valids[entryIdx]!!
            val action = queue.actions[entryIdx]
            val valueAction = queue.valueActions[entryIdx]
            val payload = queue.payloads[entryIdx]
            index.groups.head[id] = index.next[head]
            queue.removeIndex(entryIdx)
            if (overlappingStates > 0 && states.containsKey(slot)) overlappingStates--
            head = index.groups.head[id]
            while (head >= 0 && queue.slots[index.entryIndices[head]] == null) head = index.next[head]
            if (head >= 0) groups.addLast(group)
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
        val index = spareIndex ?: StateIndex(emptyArray(), IntArray(0), GroupTable(16, groupTableBound()))
        spareIndex = null
        val count = queue.size
        if (index.slots.size < count) {
            index.slots = arrayOfNulls(count)
            index.next = IntArray(count) { -1 }
            index.entryIndices = IntArray(count)
        } else {
            index.next.fill(-1, 0, count)
        }
        index.groups.clear()
        var slotIndex = 0
        var cur = queue.orderHead
        while (cur >= 0) {
            val slot = queue.slots[cur]!!
            index.slots[slotIndex] = slot
            index.entryIndices[slotIndex] = cur
            val group = stateGroup(slot)
            val id = index.groups.groupIdOrInsert(group)
            if (index.groups.head[id] < 0) index.groups.head[id] = slotIndex
            else index.next[index.groups.tail[id]] = slotIndex
            index.groups.tail[id] = slotIndex
            slotIndex++
            cur = queue.nextOf(cur)
        }
        index.usedSlots = slotIndex
        return index
    }

    private fun orderedGroups(previous: ArrayDeque<Any>, index: StateIndex): ArrayDeque<Any> {
        val groupCount = index.groups.size
        if (groupCount == 0) {
            previous.clear()
            return previous
        }
        if (previous.isEmpty()) {
            for (id in 0 until groupCount) previous.addLast(index.groups.keyAt(id))
            return previous
        }
        val marked = index.groups.mark
        val surviving = spareGroupList ?: arrayListOf()
        spareGroupList = null
        surviving.clear()
        for (group in previous) {
            val id = index.groups.groupId(group)
            if (id >= 0 && !marked[id]) {
                marked[id] = true
                surviving.add(group)
            }
        }
        previous.clear()
        for (i in surviving.indices) previous.addLast(surviving[i])
        surviving.clear()
        spareGroupList = surviving
        for (id in 0 until groupCount) {
            if (marked[id]) marked[id] = false else previous.addLast(index.groups.keyAt(id))
        }
        return previous
    }

    /**
     * Rebuilds [previous] in place and returns it. When [previous] is non-empty, [current] is
     * consumed as scratch and left holding only the groups absent from [previous].
     */
    private fun orderedGroups(previous: ArrayDeque<Any>, current: MutableSet<Any>): ArrayDeque<Any> {
        if (current.isEmpty()) {
            previous.clear()
            return previous
        }
        if (previous.isEmpty()) {
            previous.addAll(current)
            return previous
        }
        val surviving = spareGroupList ?: arrayListOf()
        spareGroupList = null
        surviving.clear()
        for (group in previous) {
            if (current.remove(group)) surviving.add(group)
        }
        previous.clear()
        for (i in surviving.indices) previous.addLast(surviving[i])
        surviving.clear()
        spareGroupList = surviving
        previous.addAll(current)
        return previous
    }

    private fun applyCommand() {
        val queue = frameCommands!!
        val entry = queue.peekFirstAction()!!
        if (entry is Batch) {
            while (entry.operations[entry.cursor] == null) entry.cursor++
            val index = entry.cursor++
            val operation = entry.operations[index]!!
            entry.remove(index)
            pendingCommands--
            if (entry.remaining == 0) queue.removeFirst()
            if (apply(operation.label, operation.isValid, operation.action, index, entry.applied)) entry.applied++
        } else {
            val isValid = queue.peekFirstValid()!!
            @Suppress("UNCHECKED_CAST")
            val action = entry as () -> Unit
            queue.removeFirst()
            pendingCommands--
            apply("command", isValid, action, 0, 0)
        }
    }

    private fun apply(label: String, isValid: () -> Boolean, action: () -> Unit, index: Int, appliedInBatch: Int): Boolean {
        var phase = "validation"
        return try {
            if (!isValid()) {
                stale++
                false
            } else if (state != SchedulerState.ACTIVE) {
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
            } else if (state != SchedulerState.ACTIVE) {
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
        if (state != SchedulerState.CLOSED) {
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
        frameGroups?.clear()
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
        scratchCmdItems = emptyArray()
        scratchCmdTokens = LongArray(0)
        scratchCmdPositions = IntArray(0)
    }
}
