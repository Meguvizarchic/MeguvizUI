// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.recycler

import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListUpdateCallback
import androidx.recyclerview.widget.RecyclerView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.Executor

/**
 * Hardcore Wave 2 regression tests for UiListAdapter lazy MainLooper, empty-list short-circuit,
 * prefix/suffix trimmed Diff equivalence, stable-ID identity guards, and close() Fatal Error priority.
 */
class UiListAdapterRegressionTest {

    private data class Item(val id: Long, val label: String)

    private class FakeHolder : RecyclerView.ViewHolder(
        run {
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
            unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, android.view.View::class.java) as android.view.View
        },
    )

    private val itemCallback = object : DiffUtil.ItemCallback<Item>() {
        override fun areItemsTheSame(oldItem: Item, newItem: Item): Boolean = oldItem.id == newItem.id
        override fun areContentsTheSame(oldItem: Item, newItem: Item): Boolean = oldItem == newItem
        override fun getChangePayload(oldItem: Item, newItem: Item): Any = newItem.label
    }

    private fun allocateUnsafe(clazz: Class<*>): Any {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, clazz)!!
    }

    private open class TestAdapter(
        background: Executor,
        callback: DiffUtil.ItemCallback<Item>,
        onFailure: (Throwable) -> Unit,
    ) : UiListAdapter<Item, FakeHolder>(background, { it.id }, callback, onFailure) {
        var rebindAction: ((FakeHolder) -> Unit)? = null
        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): FakeHolder = error("unused")
        override fun bindFull(holder: FakeHolder, item: Item) = Unit
        override fun onRebind(holder: FakeHolder) {
            rebindAction?.invoke(holder)
        }
    }

    /** Allocates a TestAdapter instance on pure JVM (bypassing android.database.Observable stub in RecyclerView.Adapter). */
    private fun createJvmAdapter(
        background: Executor,
        callback: DiffUtil.ItemCallback<Item> = itemCallback,
        onFailure: (Throwable) -> Unit = { throw it },
        ownerExecutor: Executor? = null,
    ): Pair<TestAdapter, LatestWork<Any, Any>> {
        val adapter = allocateUnsafe(TestAdapter::class.java) as TestAdapter
        fun setField(name: String, value: Any?) {
            val f = UiListAdapter::class.java.getDeclaredField(name).apply { isAccessible = true }
            f.set(adapter, value)
        }
        val resolveOwnerThread = Class.forName("io.github.jichuo1.meguviz.ui.recycler.AdapterMainHandler")
            .let { cls ->
                val inst = cls.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
                cls.getDeclaredMethod("resolveOwnerThread").apply { isAccessible = true }.invoke(inst) as Thread
            }
        setField("background", background)
        setField("snapshotItem", { item: Item -> item })
        setField("stableId", { item: Item -> item.id })
        setField("itemCallback", callback)
        setField("copyOnly", true)
        setField("resolvedHandler", null)
        setField("ownerThread", resolveOwnerThread)
        setField("postLock", Any())
        setField("bindings", IdentityHashMap<FakeHolder, Any>())
        setField("attached", Collections.newSetFromMap(IdentityHashMap<RecyclerView, Boolean>()))
        setField("items", emptyList<Item>())
        setField("itemIds", LongArray(0))
        setField("failureHandler", onFailure)
        setField("closed", false)
        val worker = LatestWork<Any, Any>(
            background,
            ownerExecutor ?: Executor { it.run() },
            { it },
            { _, _ -> },
            onFailure,
        )
        setField("worker", worker)
        return adapter to worker
    }

    @Test
    fun lazyMainLooperResolvesCurrentThreadInPureJvmWithoutCrashing() {
        val handlerClass = Class.forName("io.github.jichuo1.meguviz.ui.recycler.AdapterMainHandler")
        val instance = handlerClass.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
        val resolved = handlerClass.getDeclaredMethod("resolveOwnerThread").apply { isAccessible = true }
            .invoke(instance) as Thread
        assertSame(
            "AdapterMainHandler.resolveOwnerThread must fall back to currentThread when Looper is mocked/absent",
            Thread.currentThread(),
            resolved,
        )
    }

    @Test
    fun emptyListShortCircuitSkipsOnlyWhenIdleAndDoesNotSkipWhenWorkInFlight() {
        var bgCalls = 0
        val bgQueue = java.util.ArrayDeque<Runnable>()
        val bg = Executor { bgCalls++; bgQueue.addLast(it) }
        val (adapter, worker) = createJvmAdapter(bg)

        // 1. items is empty AND worker is idle -> submitList(emptyList()) short-circuits with 0 bg calls.
        assertTrue(worker.isIdleAndOpen())
        adapter.submitList(emptyList())
        assertEquals(0, bgCalls)

        // 2. Submit non-empty list so worker is busy -> submitList(emptyList()) MUST NOT short-circuit!
        adapter.submitList(listOf(Item(1L, "a")))
        assertEquals(1, bgCalls)
        assertFalse(worker.isIdleAndOpen())
        adapter.submitList(emptyList())
        val hasPendingField = LatestWork::class.java.getDeclaredField("hasPending").apply { isAccessible = true }
        assertTrue("empty list while work is in flight must be queued to supersede in-flight work", hasPendingField.getBoolean(worker))
        worker.close()
    }

    @Test
    fun headTailTrimmingAndEmptyFastPathsProduceExactDiffEquivalenceAndValidateIds() {
        val (adapter, worker) = createJvmAdapter(Executor { it.run() })
        val trimMethod = UiListAdapter::class.java.getDeclaredMethod(
            "trimUnchangedBounds",
            List::class.java,
            LongArray::class.java,
            List::class.java,
            LongArray::class.java,
        ).apply { isAccessible = true }

        data class Slot(var item: Item?, var dirty: Boolean)

        fun applyTrimmedDiff(old: List<Item>, next: List<Item>): Pair<List<Item>, List<String>> {
            val oldIds = LongArray(old.size) { old[it].id }
            val nextIds = LongArray(next.size) { next[it].id }
            val slots = old.map { Slot(it, dirty = false) }.toMutableList()
            val ops = mutableListOf<String>()
            val tracker = object : ListUpdateCallback {
                override fun onInserted(position: Int, count: Int) {
                    ops += "ins($position,$count)"
                    for (i in 0 until count) slots.add(position + i, Slot(null, dirty = true))
                }
                override fun onRemoved(position: Int, count: Int) {
                    ops += "rem($position,$count)"
                    repeat(count) { slots.removeAt(position) }
                }
                override fun onMoved(fromPosition: Int, toPosition: Int) {
                    ops += "mov($fromPosition,$toPosition)"
                    val moved = slots.removeAt(fromPosition)
                    slots.add(toPosition, moved)
                }
                override fun onChanged(position: Int, count: Int, payload: Any?) {
                    ops += "chg($position,$count)"
                    for (i in 0 until count) slots[position + i].dirty = true
                }
            }

            if (old.isEmpty()) {
                if (next.isNotEmpty()) tracker.onInserted(0, next.size)
            } else if (next.isEmpty()) {
                tracker.onRemoved(0, old.size)
            } else {
                val packed = trimMethod.invoke(adapter, old, oldIds, next, nextIds) as Long
                val prefix = (packed ushr 32).toInt()
                val suffix = packed.toInt()
                val midOld = old.size - prefix - suffix
                val midNew = next.size - prefix - suffix
                when {
                    midOld == 0 && midNew == 0 -> Unit
                    midOld == 0 -> tracker.onInserted(prefix, midNew)
                    midNew == 0 -> tracker.onRemoved(prefix, midOld)
                    else -> {
                        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                            override fun getOldListSize() = midOld
                            override fun getNewListSize() = midNew
                            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
                                itemCallback.areItemsTheSame(old[prefix + oldPos], next[prefix + newPos])
                            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
                                itemCallback.areContentsTheSame(old[prefix + oldPos], next[prefix + newPos])
                            override fun getChangePayload(oldPos: Int, newPos: Int): Any? =
                                itemCallback.getChangePayload(old[prefix + oldPos], next[prefix + newPos])
                        })
                        diff.dispatchUpdatesTo(object : ListUpdateCallback {
                            override fun onInserted(position: Int, count: Int) = tracker.onInserted(position + prefix, count)
                            override fun onRemoved(position: Int, count: Int) = tracker.onRemoved(position + prefix, count)
                            override fun onMoved(fromPosition: Int, toPosition: Int) = tracker.onMoved(fromPosition + prefix, toPosition + prefix)
                            override fun onChanged(position: Int, count: Int, payload: Any?) = tracker.onChanged(position + prefix, count, payload)
                        })
                    }
                }
            }

            // Faithful RecyclerView post-dispatch invariant:
            // 1. Final slot count equals next.size.
            // 2. Every clean (non-dirty) slot already holds the exact equal Item at next[i].
            // 3. Every dirty/inserted slot gets bound to next[i] during layout.
            assertEquals("final slot count must match next.size", next.size, slots.size)
            val resolved = ArrayList<Item>(slots.size)
            for (i in slots.indices) {
                val slot = slots[i]
                if (!slot.dirty) {
                    assertEquals("untouched slot at index $i must already equal next[$i]", next[i], slot.item)
                    resolved.add(slot.item!!)
                } else {
                    resolved.add(next[i])
                }
            }
            return resolved to ops
        }

        // 1. Empty -> non-empty & non-empty -> empty
        val a = listOf(Item(1, "a"), Item(2, "b"), Item(3, "c"))
        assertEquals(a, applyTrimmedDiff(emptyList(), a).first)
        assertEquals(emptyList<Item>(), applyTrimmedDiff(a, emptyList()).first)

        // 2. Identical -> 0 ops
        val (sameResult, sameOps) = applyTrimmedDiff(a, a)
        assertEquals(a, sameResult)
        assertTrue(sameOps.isEmpty())

        // 3. Middle insert with unchanged prefix [1] and suffix [3]
        val midInsert = listOf(Item(1, "a"), Item(2, "b"), Item(9, "x"), Item(3, "c"))
        val (insResult, insOps) = applyTrimmedDiff(a, midInsert)
        assertEquals(midInsert, insResult)
        assertEquals(listOf("ins(2,1)"), insOps)

        // 4. Middle remove with unchanged prefix [1] and suffix [3]
        val midRemove = listOf(Item(1, "a"), Item(3, "c"))
        val (remResult, remOps) = applyTrimmedDiff(a, midRemove)
        assertEquals(midRemove, remResult)
        assertEquals(listOf("rem(1,1)"), remOps)

        // 5. Middle swap + content update with unchanged prefix [1, 2] and suffix [6, 7]
        val before = listOf(Item(1, "1"), Item(2, "2"), Item(3, "3"), Item(4, "4"), Item(5, "5"), Item(6, "6"), Item(7, "7"))
        val after = listOf(Item(1, "1"), Item(2, "2"), Item(5, "5*"), Item(8, "8"), Item(3, "3"), Item(6, "6"), Item(7, "7"))
        assertEquals(after, applyTrimmedDiff(before, after).first)

        // 6. Diff identity mismatch inside trimmed prefix is caught!
        val brokenCallback = object : DiffUtil.ItemCallback<Item>() {
            override fun areItemsTheSame(oldItem: Item, newItem: Item) = true // disagrees with id 1 != 2
            override fun areContentsTheSame(oldItem: Item, newItem: Item) = true
        }
        val (brokenAdapter, brokenWorker) = createJvmAdapter(Executor { it.run() }, callback = brokenCallback)
        val mismatch = assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
            trimMethod.invoke(brokenAdapter, listOf(Item(1, "a")), longArrayOf(1), listOf(Item(2, "a")), longArrayOf(2))
        }
        assertTrue(mismatch.cause is IllegalStateException)
        assertTrue(mismatch.cause!!.message!!.contains("Diff identity"))

        worker.close()
        brokenWorker.close()
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun closeRejectsWhileAttachedWithoutCorruptingStateAndPromotesFatalErrorOnOfficialClose() {
        val (adapter, _) = createJvmAdapter(Executor { it.run() })
        val attachedField = UiListAdapter::class.java.getDeclaredField("attached").apply { isAccessible = true }
        val itemsField = UiListAdapter::class.java.getDeclaredField("items").apply { isAccessible = true }
        val bindingsField = UiListAdapter::class.java.getDeclaredField("bindings").apply { isAccessible = true }
        val epochClass = Class.forName("io.github.jichuo1.meguviz.ui.recycler.BindingEpoch")
        val epochCtor = epochClass.getDeclaredConstructor().apply { isAccessible = true }

        val fakeRv = allocateUnsafe(RecyclerView::class.java) as RecyclerView
        val attached = attachedField.get(adapter) as MutableSet<RecyclerView>
        attached.add(fakeRv)
        val initialItems = listOf(Item(1, "stay"))
        itemsField.set(adapter, initialItems)

        // Calling close() while attached must fail fast and leave items intact.
        val err = assertThrows(IllegalStateException::class.java) { adapter.close() }
        assertTrue(err.message!!.contains("recyclerView.adapter = null"))
        assertEquals(1, adapter.itemCount)

        // Detach and register two bound holders whose onRebind throws non-fatal then fatal Error.
        attached.clear()
        val bindings = bindingsField.get(adapter) as MutableMap<FakeHolder, Any>
        val h1 = allocateUnsafe(FakeHolder::class.java) as FakeHolder
        val h2 = allocateUnsafe(FakeHolder::class.java) as FakeHolder
        bindings[h1] = epochCtor.newInstance()
        bindings[h2] = epochCtor.newInstance()
        var call = 0
        adapter.rebindAction = {
            if (++call == 1) throw IllegalStateException("rebind non-fatal")
            else throw LinkageError("rebind fatal")
        }

        val fatal = assertThrows(LinkageError::class.java) { adapter.close() }
        assertEquals(1, fatal.suppressed.size)
        assertTrue(fatal.suppressed[0] is IllegalStateException)
        assertEquals(0, adapter.itemCount)
    }

    private class PartialAwareAdapter(
        background: Executor,
        callback: DiffUtil.ItemCallback<Item>,
        onFailure: (Throwable) -> Unit,
    ) : TestAdapter(background, callback, onFailure) {
        var fullBinds = 0
        var partialBinds = 0
        var rebinds = 0
        var delegateUnknownToSuper = false

        override fun onRebind(holder: FakeHolder) {
            rebinds++
            super.onRebind(holder)
        }

        override fun bindFull(holder: FakeHolder, item: Item) {
            fullBinds++
        }

        override fun bindPartial(holder: FakeHolder, item: Item, payloads: List<Any>) {
            if (delegateUnknownToSuper && payloads.contains("unknown")) {
                super.bindPartial(holder, item, payloads)
                return
            }
            partialBinds++
        }

        fun tokenOf(holder: FakeHolder): () -> Boolean = bindingToken(holder)
    }

    private class DefaultPartialAdapter(
        background: Executor,
        callback: DiffUtil.ItemCallback<Item>,
        onFailure: (Throwable) -> Unit,
    ) : TestAdapter(background, callback, onFailure) {
        var fullBinds = 0
        var rebinds = 0

        override fun onRebind(holder: FakeHolder) {
            rebinds++
            super.onRebind(holder)
        }

        override fun bindFull(holder: FakeHolder, item: Item) {
            fullBinds++
        }

        fun tokenOf(holder: FakeHolder): () -> Boolean = bindingToken(holder)
    }

    private fun <A : TestAdapter> initJvmAdapterInstance(adapter: A, items: List<Item>) {
        fun setField(name: String, value: Any?) {
            val f = UiListAdapter::class.java.getDeclaredField(name).apply { isAccessible = true }
            f.set(adapter, value)
        }
        val resolveOwnerThread = Class.forName("io.github.jichuo1.meguviz.ui.recycler.AdapterMainHandler")
            .let { cls ->
                val inst = cls.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
                cls.getDeclaredMethod("resolveOwnerThread").apply { isAccessible = true }.invoke(inst) as Thread
            }
        setField("background", Executor { it.run() })
        setField("snapshotItem", { item: Item -> item })
        setField("stableId", { item: Item -> item.id })
        setField("itemCallback", itemCallback)
        setField("copyOnly", true)
        setField("resolvedHandler", null)
        setField("ownerThread", resolveOwnerThread)
        setField("postLock", Any())
        setField("bindings", IdentityHashMap<FakeHolder, Any>())
        setField("attached", Collections.newSetFromMap(IdentityHashMap<RecyclerView, Boolean>()))
        setField("items", items)
        setField("itemIds", LongArray(items.size) { items[it].id })
        setField("failureHandler", { t: Throwable -> throw t })
        setField("closed", false)
        setField(
            "worker",
            LatestWork<Any, Any>(Executor { it.run() }, Executor { it.run() }, { it }, { _, _ -> }, { throw it }),
        )
    }

    @Test
    fun sameItemPartialBindSkipsOnRebindAndCachesBindingTokenWhileDefaultFallbackRebinds() {
        val list = listOf(Item(10L, "alpha"), Item(20L, "beta"))

        // 1. Subclass overriding bindPartial: same-item payload keeps existing bindings and cached token.
        val partialAdapter = allocateUnsafe(PartialAwareAdapter::class.java) as PartialAwareAdapter
        initJvmAdapterInstance(partialAdapter, list)
        val holder = allocateUnsafe(FakeHolder::class.java) as FakeHolder

        partialAdapter.onBindViewHolder(holder, 0, mutableListOf())
        assertEquals(1, partialAdapter.rebinds)
        assertEquals(1, partialAdapter.fullBinds)
        assertEquals(0, partialAdapter.partialBinds)

        val token1 = partialAdapter.tokenOf(holder)
        assertSame("bindingToken must return cached closure within same epoch", token1, partialAdapter.tokenOf(holder))
        assertTrue(token1())

        // Same item (id=10L) with payload -> bindPartial without calling onRebind or invalidating token.
        partialAdapter.onBindViewHolder(holder, 0, mutableListOf("like"))
        assertEquals("same-item partial bind must not invoke destructive onRebind", 1, partialAdapter.rebinds)
        assertEquals(1, partialAdapter.fullBinds)
        assertEquals(1, partialAdapter.partialBinds)
        assertTrue("same-item partial bind preserves current binding token", token1())
        assertSame(token1, partialAdapter.tokenOf(holder))

        // Unknown payload delegating to super.bindPartial runs onRebind + bindFull and invalidates token.
        partialAdapter.delegateUnknownToSuper = true
        partialAdapter.onBindViewHolder(holder, 0, mutableListOf("unknown"))
        assertEquals(2, partialAdapter.rebinds)
        assertEquals(2, partialAdapter.fullBinds)
        assertFalse("super.bindPartial fallback must invalidate previous binding token", token1())
        val tokenAfterSuper = partialAdapter.tokenOf(holder)
        assertTrue(tokenAfterSuper())

        // Binding same holder to a DIFFERENT item (id=20L) with payload MUST run onRebind and invalidate token.
        partialAdapter.delegateUnknownToSuper = false
        partialAdapter.onBindViewHolder(holder, 1, mutableListOf("like"))
        assertEquals(3, partialAdapter.rebinds)
        assertFalse(tokenAfterSuper())
        val tokenItem2 = partialAdapter.tokenOf(holder)
        assertTrue(tokenItem2())

        // Full rebind on same item runs onRebind and invalidates previous token.
        partialAdapter.onBindViewHolder(holder, 1, mutableListOf())
        assertEquals(4, partialAdapter.rebinds)
        assertFalse(tokenItem2())
        val tokenFull = partialAdapter.tokenOf(holder)
        assertTrue(tokenFull())

        partialAdapter.onViewRecycled(holder)
        assertFalse(tokenFull())
        partialAdapter.close()

        // 2. Subclass NOT overriding bindPartial: default fallback preserves onRebind + bindFull contract.
        val defaultAdapter = allocateUnsafe(DefaultPartialAdapter::class.java) as DefaultPartialAdapter
        initJvmAdapterInstance(defaultAdapter, list)
        val holder2 = allocateUnsafe(FakeHolder::class.java) as FakeHolder

        defaultAdapter.onBindViewHolder(holder2, 0, mutableListOf())
        val defaultToken = defaultAdapter.tokenOf(holder2)
        assertEquals(1, defaultAdapter.rebinds)
        assertEquals(1, defaultAdapter.fullBinds)

        defaultAdapter.onBindViewHolder(holder2, 0, mutableListOf("like"))
        assertEquals("default bindPartial must invoke onRebind before bindFull", 2, defaultAdapter.rebinds)
        assertEquals(2, defaultAdapter.fullBinds)
        assertFalse("default bindPartial must invalidate previous binding token", defaultToken())
        defaultAdapter.close()
    }
}
