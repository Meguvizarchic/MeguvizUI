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
import androidx.recyclerview.widget.RecyclerView
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.Executor

/** Marks the constructor that copies only the submitted list, never its elements. */
private object ImmutableModels : (Any) -> Any { override fun invoke(p1: Any): Any = p1 }

private object AdapterMainHandler {
    @Volatile private var cachedLooper: Looper? = null
    @Volatile private var cachedHandler: Handler? = null

    fun current(): Handler {
        val main = Looper.getMainLooper()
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

private class BindingEpoch {
    var value: Long = 0L
    fun advance() { value++ }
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
    private class Diff(val ids: LongArray, val result: DiffUtil.DiffResult)
    private val copyOnly = snapshotItem === ImmutableModels
    private val handler = AdapterMainHandler.current()
    private val ownerThread: Thread = handler.looper.thread
    private val postLock = Any()
    private val bindings = IdentityHashMap<H, BindingEpoch>()
    private val attached = Collections.newSetFromMap(IdentityHashMap<RecyclerView, Boolean>())
    private var items: List<T> = emptyList()
    private var itemIds = LongArray(0)
    private var failureHandler: ((Throwable) -> Unit)? = onDiffFailure
    @Volatile private var closed = false
    private val worker = LatestWork<Change<T>, Diff>(background, Executor { command ->
        synchronized(postLock) {
            if (!closed) {
                val message = Message.obtain(handler, command)
                message.obj = postLock
                if (!handler.sendMessage(message)) {
                    message.recycle()
                    error("Main looper rejected list result")
                }
            }
        }
    }, { change ->
        val ids = LongArray(change.next.size) { stableId(change.next[it]) }
        require(StableIdValidator.validate(ids)) { "Stable IDs must be unique and not NO_ID" }
        Diff(ids, DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = change.old.size
            override fun getNewListSize() = change.next.size
            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                val same = itemCallback.areItemsTheSame(change.old[oldItemPosition], change.next[newItemPosition])
                check(same == (change.oldIds[oldItemPosition] == ids[newItemPosition])) { "Diff identity must agree with stable IDs" }
                return same
            }
            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                itemCallback.areContentsTheSame(change.old[oldItemPosition], change.next[newItemPosition])
            override fun getChangePayload(oldItemPosition: Int, newItemPosition: Int): Any? =
                itemCallback.getChangePayload(change.old[oldItemPosition], change.next[newItemPosition])
        }))
    }, { change, diff ->
        assertOwner()
        if (!closed) { items = change.next; itemIds = diff.ids; diff.result.dispatchUpdatesTo(this) }
    }, { error -> assertOwner(); if (!closed) failureHandler?.invoke(error) })

    init { assertOwner(); setHasStableIds(true) }

    /**
     * Snapshots immediately on the owner thread (only the list itself for the immutable-model
     * constructor); same ID must represent the same item.
     * IDs are validated with the diff, so a list with duplicate or NO_ID IDs is reported to the
     * failure callback and never applied. A list superseded before its diff starts is not validated.
     */
    fun submitList(input: List<T>) {
        assertOwner(); check(!closed)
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
        assertOwner(); check(!closed)
        val epoch = bindings[holder]
        if (epoch != null) epoch.advance() else bindings[holder] = BindingEpoch()
        onRebind(holder)
        if (closed) return
        if (payloads.isEmpty()) bindFull(holder, item(position)) else bindPartial(holder, item(position), payloads)
    }

    /** Release the previous item's UiSession bindings here, for example with UiSession.rebind(ref). */
    protected open fun onRebind(holder: H) = Unit
    protected abstract fun bindFull(holder: H, item: T)
    /** Default is a full bind; callers overriding this must handle merged payloads. */
    protected open fun bindPartial(holder: H, item: T, payloads: List<Any>) = bindFull(holder, item)

    /** Capture after bind; check on the main thread before applying a delayed item result. */
    protected fun bindingToken(holder: H): () -> Boolean {
        assertOwner()
        val epoch = checkNotNull(bindings[holder]) { "Holder has not been bound" }
        val captured = epoch.value
        return { assertOwner(); !closed && bindings[holder] === epoch && epoch.value == captured }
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
        assertOwner(); check(!closed)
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
        check(attached.isEmpty()) { "Detach the adapter from every RecyclerView before close" }
        synchronized(postLock) {
            closed = true
            handler.removeCallbacksAndMessages(postLock)
        }
        worker.close()
        failureHandler = null
        bindings.values.forEach(BindingEpoch::advance)
        val holders = bindings.keys.toList()
        bindings.clear()
        items = emptyList()
        itemIds = LongArray(0)
        var failure: Throwable? = null
        holders.forEach { holder ->
            try { onRebind(holder) } catch (error: Throwable) {
                val current = failure
                failure = when {
                    current == null -> error
                    current === error -> current
                    error is Error && current !is Error -> {
                        error.addSuppressed(current)
                        error
                    }
                    else -> {
                        current.addSuppressed(error)
                        current
                    }
                }
            }
        }
        failure?.let { throw it }
    }

    private fun assertOwner() { check(Thread.currentThread() === ownerThread) { wrongThreadMessage() } }

    /** Built out of line so the hot check above keeps its original, tiny body. */
    private fun wrongThreadMessage(): String =
        "Main thread required: UiListAdapter was used on thread '${Thread.currentThread().name}'. Call it from the main thread, for example with view.post { ... }."
}
