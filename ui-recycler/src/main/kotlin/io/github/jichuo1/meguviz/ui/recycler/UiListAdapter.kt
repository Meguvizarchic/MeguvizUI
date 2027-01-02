// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.recycler

import android.os.Handler
import android.os.Looper
import android.os.Message
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListUpdateCallback
import androidx.recyclerview.widget.RecyclerView
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.Executor

private const val DIFF_NONE = 0
private const val DIFF_INSERT_RANGE = 1
private const val DIFF_REMOVE_RANGE = 2
private const val DIFF_UTIL = 3
private val EMPTY_IDS = LongArray(0)

/** Marks the constructor that copies only the submitted list, never its elements. */
private object ImmutableModels : (Any) -> Any { override fun invoke(p1: Any): Any = p1 }

private object AdapterMainHandler {
    @Volatile private var cachedLooper: Looper? = null
    @Volatile private var cachedHandler: Handler? = null

    fun resolveOwnerThread(): Thread {
        val main = try { Looper.getMainLooper() } catch (_: RuntimeException) { null }
        return main?.thread ?: Thread.currentThread()
    }

    fun current(): Handler {
        val main = checkNotNull(Looper.getMainLooper()) { "Main looper is unavailable" }
        val existing = cachedHandler
        if (existing != null && cachedLooper === main) return existing
        return synchronized(this) {
            val current = cachedHandler
            if (current != null && cachedLooper === main) current
            else {
                val created = Handler(main)
                cachedLooper = main
                cachedHandler = created
                created
            }
        }
    }
}

private object AdapterSupport {
    @Suppress("DEPRECATION")
    fun isFatal(error: Throwable): Boolean =
        error is VirtualMachineError || error is ThreadDeath || error is LinkageError

    fun combineFailure(current: Throwable?, next: Throwable): Throwable {
        if (current == null) return next
        if (current === next) return current
        val promote = (isFatal(next) && !isFatal(current)) || (next is Error && current !is Error)
        return if (promote) {
            next.addSuppressed(current)
            next
        } else {
            current.addSuppressed(next)
            current
        }
    }
}

private class OffsetListUpdateCallback(
    private val adapter: RecyclerView.Adapter<*>,
    private val offset: Int,
) : ListUpdateCallback {
    override fun onInserted(position: Int, count: Int) {
        adapter.notifyItemRangeInserted(position + offset, count)
    }

    override fun onRemoved(position: Int, count: Int) {
        adapter.notifyItemRangeRemoved(position + offset, count)
    }

    override fun onMoved(fromPosition: Int, toPosition: Int) {
        adapter.notifyItemMoved(fromPosition + offset, toPosition + offset)
    }

    override fun onChanged(position: Int, count: Int, payload: Any?) {
        adapter.notifyItemRangeChanged(position + offset, count, payload)
    }
}

private class BindingEpoch {
    var value: Long = 0L
    var itemId: Long = RecyclerView.NO_ID
    var cachedToken: (() -> Boolean)? = null

    fun advance() {
        value++
        cachedToken = null
    }

    fun advance(newItemId: Long) {
        value++
        itemId = newItemId
        cachedToken = null
    }
}

private object StableIdValidator {
    fun validate(ids: LongArray): Boolean {
        val size = ids.size
        if (size == 0) return true
        val first = ids[0]
        if (first == RecyclerView.NO_ID) return false
        if (size == 1) return true
        val second = ids[1]
        if (second == RecyclerView.NO_ID || second == first) return false
        if (second > first) {
            var prev = second
            var monotonic = true
            for (i in 2 until size) {
                val id = ids[i]
                if (id == RecyclerView.NO_ID) return false
                if (id <= prev) {
                    if (id == prev) return false
                    monotonic = false
                    break
                }
                prev = id
            }
            if (monotonic) return true
        } else {
            var prev = second
            var monotonic = true
            for (i in 2 until size) {
                val id = ids[i]
                if (id == RecyclerView.NO_ID) return false
                if (id >= prev) {
                    if (id == prev) return false
                    monotonic = false
                    break
                }
                prev = id
            }
            if (monotonic) return true
        }
        // Non-monotonic fallback: O(N) open-addressing primitive Long hash set.
        // RecyclerView.NO_ID (-1L) is disallowed as an ID and serves as the empty sentinel.
        var capacity = 8
        val target = (size.toLong() * 4L / 3L) + 1L
        while (capacity.toLong() < target && capacity < (1 shl 30)) capacity = capacity shl 1
        val table = LongArray(capacity) { RecyclerView.NO_ID }
        val mask = capacity - 1
        for (i in 0 until size) {
            val id = ids[i]
            if (id == RecyclerView.NO_ID) return false
            var slot = mix(id) and mask
            while (true) {
                val existing = table[slot]
                if (existing == RecyclerView.NO_ID) {
                    table[slot] = id
                    break
                }
                if (existing == id) return false
                slot = (slot + 1) and mask
            }
        }
        return true
    }

    private fun mix(value: Long): Int {
        var x = value xor (value ushr 33)
        x *= -0xae502812aa7333L
        x = x xor (x ushr 33)
        return x.toInt()
    }
}

/**
 * Models returned by [snapshotItem], including their diff fields, must be immutable.
 * [stableId] and [itemCallback] run on [background]; invalid IDs are reported to the failure callback.
 */
abstract class UiListAdapter<T : Any, H : RecyclerView.ViewHolder>(
    private val background: Executor,
    private val snapshotItem: (T) -> T,
    private val stableId: (T) -> Long,
    private val itemCallback: DiffUtil.ItemCallback<T>,
    onDiffFailure: (Throwable) -> Unit,
) : RecyclerView.Adapter<H>(), AutoCloseable {
    /**
     * For models the caller declares immutable, including every field used by [stableId] and
     * [itemCallback]. Each submission copies the list in one bulk array copy and calls no
     * per-item function on the owner thread; mutating a submitted element is a caller error.
     */
    @Suppress("UNCHECKED_CAST")
    constructor(
        background: Executor,
        stableId: (T) -> Long,
        itemCallback: DiffUtil.ItemCallback<T>,
        onDiffFailure: (Throwable) -> Unit,
    ) : this(background, ImmutableModels as (T) -> T, stableId, itemCallback, onDiffFailure)

    private class Change<T>(val old: List<T>, val oldIds: LongArray, val next: List<T>)
    private class Diff(
        val ids: LongArray,
        val kind: Int,
        val offset: Int,
        val count: Int,
        val result: DiffUtil.DiffResult?,
    )
    private val copyOnly = snapshotItem === ImmutableModels
    private var resolvedHandler: Handler? = null
    private val ownerThread: Thread = AdapterMainHandler.resolveOwnerThread()
    private val postLock = Any()
    private val bindings = IdentityHashMap<H, BindingEpoch>()
    private val attached = Collections.newSetFromMap(IdentityHashMap<RecyclerView, Boolean>())
    private var partialBindHolder: H? = null
    private var items: List<T> = emptyList()
    private var itemIds = EMPTY_IDS
    private var failureHandler: ((Throwable) -> Unit)? = onDiffFailure
    @Volatile private var closed = false
    private val worker = LatestWork<Change<T>, Diff>(background, Executor { command ->
        synchronized(postLock) {
            if (!closed) {
                val targetHandler = requireHandlerLocked()
                val message = Message.obtain(targetHandler, command)
                message.obj = postLock
                if (!targetHandler.sendMessage(message)) {
                    message.recycle()
                    error("Main looper rejected list result")
                }
            }
        }
    }, { change ->
        val ids = if (change.next.isEmpty()) EMPTY_IDS else LongArray(change.next.size) { stableId(change.next[it]) }
        require(StableIdValidator.validate(ids)) { "Stable IDs must be unique and not NO_ID" }
        val old = change.old
        val next = change.next
        if (old.isEmpty()) {
            if (next.isEmpty()) Diff(ids, DIFF_NONE, 0, 0, null)
            else Diff(ids, DIFF_INSERT_RANGE, 0, next.size, null)
        } else if (next.isEmpty()) {
            Diff(ids, DIFF_REMOVE_RANGE, 0, old.size, null)
        } else {
            val packed = trimUnchangedBounds(old, change.oldIds, next, ids)
            val prefix = (packed ushr 32).toInt()
            val suffix = packed.toInt()
            val midOldSize = old.size - prefix - suffix
            val midNewSize = next.size - prefix - suffix
            when {
                midOldSize == 0 && midNewSize == 0 -> Diff(ids, DIFF_NONE, 0, 0, null)
                midOldSize == 0 -> Diff(ids, DIFF_INSERT_RANGE, prefix, midNewSize, null)
                midNewSize == 0 -> Diff(ids, DIFF_REMOVE_RANGE, prefix, midOldSize, null)
                else -> Diff(ids, DIFF_UTIL, prefix, 0, DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                    override fun getOldListSize() = midOldSize
                    override fun getNewListSize() = midNewSize
                    override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                        val oldIndex = prefix + oldItemPosition
                        val newIndex = prefix + newItemPosition
                        val same = itemCallback.areItemsTheSame(old[oldIndex], next[newIndex])
                        check(same == (change.oldIds[oldIndex] == ids[newIndex])) { "Diff identity must agree with stable IDs" }
                        return same
                    }
                    override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                        itemCallback.areContentsTheSame(old[prefix + oldItemPosition], next[prefix + newItemPosition])
                    override fun getChangePayload(oldItemPosition: Int, newItemPosition: Int): Any? =
                        itemCallback.getChangePayload(old[prefix + oldItemPosition], next[prefix + newItemPosition])
                }))
            }
        }
    }, { change, diff ->
        assertOwner()
        if (!closed) {
            items = change.next
            itemIds = diff.ids
            when (diff.kind) {
                DIFF_NONE -> Unit
                DIFF_INSERT_RANGE -> notifyItemRangeInserted(diff.offset, diff.count)
                DIFF_REMOVE_RANGE -> notifyItemRangeRemoved(diff.offset, diff.count)
                else -> {
                    val result = checkNotNull(diff.result) { "Missing DiffResult for DIFF_UTIL dispatch" }
                    if (diff.offset == 0) result.dispatchUpdatesTo(this)
                    else result.dispatchUpdatesTo(OffsetListUpdateCallback(this, diff.offset))
                }
            }
        }
    }, { error -> assertOwner(); if (!closed) failureHandler?.invoke(error) })

    init { assertOwner(); setHasStableIds(true) }

    private fun requireHandlerLocked(): Handler {
        resolvedHandler?.let { return it }
        val current = AdapterMainHandler.current()
        resolvedHandler = current
        return current
    }

    private fun trimUnchangedBounds(
        old: List<T>,
        oldIds: LongArray,
        next: List<T>,
        newIds: LongArray,
    ): Long {
        val oldSize = old.size
        val newSize = next.size
        val minSize = minOf(oldSize, newSize)
        var prefix = 0
        while (prefix < minSize) {
            val sameItem = itemCallback.areItemsTheSame(old[prefix], next[prefix])
            check(sameItem == (oldIds[prefix] == newIds[prefix])) { "Diff identity must agree with stable IDs" }
            if (!sameItem || !itemCallback.areContentsTheSame(old[prefix], next[prefix])) break
            prefix++
        }
        val maxSuffix = minSize - prefix
        var suffix = 0
        while (suffix < maxSuffix) {
            val oldIndex = oldSize - 1 - suffix
            val newIndex = newSize - 1 - suffix
            val sameItem = itemCallback.areItemsTheSame(old[oldIndex], next[newIndex])
            check(sameItem == (oldIds[oldIndex] == newIds[newIndex])) { "Diff identity must agree with stable IDs" }
            if (!sameItem || !itemCallback.areContentsTheSame(old[oldIndex], next[newIndex])) break
            suffix++
        }
        return (prefix.toLong() shl 32) or (suffix.toLong() and 0xFFFF_FFFFL)
    }

    /**
     * Snapshots immediately on the owner thread (only the list itself for the immutable-model
     * constructor); same ID must represent the same item.
     * IDs are validated with the diff, so a list with duplicate or NO_ID IDs is reported to the
     * failure callback and never applied. A list superseded before its diff starts is not validated.
     */
    fun submitList(input: List<T>) {
        assertOwner()
        check(!closed) { "UiListAdapter is already closed" }
        if (items.isEmpty() && input.isEmpty() && worker.isIdleAndOpen()) return
        val snapshot: List<T> = when {
            input.isEmpty() -> emptyList()
            copyOnly -> ArrayList(input)
            else -> ArrayList<T>(input.size).also { copy ->
                for (item in input) copy.add(snapshotItem(item))
            }
        }
        worker.submit(Change(items, itemIds, snapshot))
    }

    final override fun getItemCount() = items.size
    final override fun getItemId(position: Int): Long = itemIds[position]
    protected fun item(position: Int): T = items[position]

    final override fun onBindViewHolder(holder: H, position: Int) = bind(holder, position, emptyList())
    final override fun onBindViewHolder(holder: H, position: Int, payloads: MutableList<Any>) = bind(holder, position, payloads)
    private fun bind(holder: H, position: Int, payloads: List<Any>) {
        assertOwner()
        check(!closed) { "UiListAdapter is already closed" }
        val id = itemIds[position]
        val existing = bindings[holder]
        if (payloads.isNotEmpty() && existing != null && existing.itemId == id) {
            val previous = partialBindHolder
            partialBindHolder = holder
            try {
                bindPartial(holder, item(position), payloads)
            } finally {
                partialBindHolder = previous
            }
            return
        }
        if (existing != null) {
            existing.advance(id)
        } else {
            bindings[holder] = BindingEpoch().also { it.itemId = id }
        }
        onRebind(holder)
        if (closed) return
        if (payloads.isEmpty()) bindFull(holder, item(position)) else bindPartial(holder, item(position), payloads)
    }

    /** Release the previous item's UiSession bindings here, for example with UiSession.rebind(ref). */
    protected open fun onRebind(holder: H) = Unit
    protected abstract fun bindFull(holder: H, item: T)
    /**
     * Default falls back to a full rebind ([onRebind] + [bindFull]); callers overriding this handle
     * merged [payloads] in place without tearing down existing bindings when the holder stays bound
     * to the same item ID.
     */
    protected open fun bindPartial(holder: H, item: T, payloads: List<Any>) {
        if (partialBindHolder === holder) {
            partialBindHolder = null
            bindings[holder]?.let { it.advance(it.itemId) }
            onRebind(holder)
            if (closed) return
        }
        bindFull(holder, item)
    }

    /** Capture after bind; check on the main thread before applying a delayed item result. */
    protected fun bindingToken(holder: H): () -> Boolean {
        assertOwner()
        val epoch = checkNotNull(bindings[holder]) { "Holder has not been bound" }
        epoch.cachedToken?.let { return it }
        val captured = epoch.value
        val token: () -> Boolean = { assertOwner(); !closed && epoch.value == captured }
        epoch.cachedToken = token
        return token
    }

    final override fun onViewRecycled(holder: H) {
        assertOwner()
        bindings.remove(holder)?.advance()
        onRebind(holder)
        onRecycled(holder)
        super.onViewRecycled(holder)
    }

    /**
     * Advances the holder's binding epoch and invokes [onRebind] and [onRecycled] when recycling
     * fails so delayed item work and `UiSession` bindings do not leak across abandoned holders.
     */
    override fun onFailedToRecycleView(holder: H): Boolean {
        assertOwner()
        val recycled = super.onFailedToRecycleView(holder)
        if (!recycled) {
            bindings.remove(holder)?.advance()
            onRebind(holder)
            onRecycled(holder)
        }
        return recycled
    }

    protected open fun onRecycled(holder: H) = Unit

    final override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        assertOwner()
        check(!closed) { "UiListAdapter is already closed" }
        attached.add(recyclerView)
        super.onAttachedToRecyclerView(recyclerView)
    }

    final override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        assertOwner()
        attached.remove(recyclerView)
        super.onDetachedFromRecyclerView(recyclerView)
    }

    override fun close() {
        assertOwner()
        if (closed) return
        check(attached.isEmpty()) {
            "Detach the adapter from every RecyclerView (recyclerView.adapter = null) before close"
        }
        var failure: Throwable? = null
        val holders: List<H>
        try {
            synchronized(postLock) {
                closed = true
                resolvedHandler?.removeCallbacksAndMessages(postLock)
            }
        } catch (error: Throwable) {
            closed = true
            failure = AdapterSupport.combineFailure(failure, error)
        } finally {
            try { worker.close() } catch (error: Throwable) {
                failure = AdapterSupport.combineFailure(failure, error)
            }
            failureHandler = null
            bindings.values.forEach(BindingEpoch::advance)
            holders = bindings.keys.toList()
            bindings.clear()
            items = emptyList()
            itemIds = EMPTY_IDS
        }
        holders.forEach { holder ->
            try { onRebind(holder) } catch (error: Throwable) {
                failure = AdapterSupport.combineFailure(failure, error)
            }
        }
        failure?.let { throw it }
    }

    private fun assertOwner() { check(Thread.currentThread() === ownerThread) { wrongThreadMessage() } }

    /** Built out of line so the hot check above keeps its original, tiny body. */
    private fun wrongThreadMessage(): String =
        "Main thread required: UiListAdapter was used on thread '${Thread.currentThread().name}'. Call it from the main thread, for example with view.post { ... }."
}
