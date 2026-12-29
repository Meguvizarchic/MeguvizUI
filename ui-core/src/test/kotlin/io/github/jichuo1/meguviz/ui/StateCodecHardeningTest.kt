// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui

import io.github.jichuo1.meguviz.ui.state.EncodedState
import io.github.jichuo1.meguviz.ui.state.NodeIdentity
import io.github.jichuo1.meguviz.ui.state.RestorationSnapshot
import io.github.jichuo1.meguviz.ui.state.StableIdStore
import io.github.jichuo1.meguviz.ui.state.StateValue
import io.github.jichuo1.meguviz.ui.state.ViewPresentation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** Unit contracts for StateValue equality, StableIdStore O(1)/wrap-around behavior, and RestorationSnapshot. */
class StateCodecHardeningTest {

    @Test
    fun sequenceAndRecordSupportStructuralEqualityAndEncodedStateComparison() {
        val seq1 = StateValue.Sequence(listOf(StateValue.Text("a"), StateValue.Integer(1)))
        val seq2 = StateValue.Sequence(listOf(StateValue.Text("a"), StateValue.Integer(1)))
        val seq3 = StateValue.Sequence(listOf(StateValue.Text("b"), StateValue.Integer(1)))
        assertEquals(seq1, seq2)
        assertEquals(seq1.hashCode(), seq2.hashCode())
        assertNotEquals(seq1, seq3)

        val rec1 = StateValue.Record(mapOf("items" to seq1, "flag" to StateValue.Flag(true)))
        val rec2 = StateValue.Record(mapOf("items" to seq2, "flag" to StateValue.Flag(true)))
        val rec3 = StateValue.Record(mapOf("items" to seq3, "flag" to StateValue.Flag(true)))
        assertEquals(rec1, rec2)
        assertEquals(rec1.hashCode(), rec2.hashCode())
        assertNotEquals(rec1, rec3)

        assertEquals(EncodedState("codec", 1, rec1), EncodedState("codec", 1, rec2))
        assertNotEquals(EncodedState("codec", 1, rec1), EncodedState("codec", 1, rec3))
    }

    @Test
    fun stableIdStoreReclaimsRebuiltIdsAfterWrapAround() {
        val first = NodeIdentity("root/first", "text", 1)
        val second = NodeIdentity("root/second", "text", 1)
        val store = StableIdStore()
        val firstId = store.idFor(first)
        assertEquals(1, firstId)
        store.rebuild(first.path)

        // Move nextId to the top of the legal range so the next allocation wraps and reclaims id 1.
        val nextField = StableIdStore::class.java.getDeclaredField("nextId")
        nextField.isAccessible = true
        nextField.setInt(store, 0x00ffffff)

        val maxId = store.idFor(second)
        assertEquals(0x00ffffff, maxId)
        val reclaimed = store.idFor(NodeIdentity("root/third", "text", 1))
        assertEquals(1, reclaimed)
    }

    @Test
    fun restorationSnapshotValidatesIdsWithoutExtraStoreAllocation() {
        val a = NodeIdentity("root/a", "text", 1)
        val b = NodeIdentity("root/b", "text", 1)
        val presentation = ViewPresentation(true, 10, 20, null, null)
        val snap = RestorationSnapshot(mapOf(a to 1, b to 2), mapOf(a to presentation))
        assertEquals(mapOf(a to 1, b to 2), snap.ids)
        assertThrows(IllegalArgumentException::class.java) {
            RestorationSnapshot(mapOf(a to 1, b to 1), emptyMap())
        }
        assertThrows(IllegalArgumentException::class.java) {
            RestorationSnapshot(mapOf(a to 0), emptyMap())
        }
        assertThrows(IllegalArgumentException::class.java) {
            RestorationSnapshot(mapOf(a to 1), mapOf(b to presentation))
        }
    }

    private open class FakeView : android.view.View(null) {
        var fakeId: Int = android.view.View.NO_ID
        var onSetId: ((Int) -> Unit)? = null
        override fun getId(): Int = fakeId
        override fun setId(id: Int) {
            fakeId = id
            onSetId?.invoke(id)
        }
    }

    private class FakeLongSparseArray<E> : android.util.LongSparseArray<E>() {
        private val map = LinkedHashMap<Long, E>()
        override fun put(key: Long, value: E) { map[key] = value }
        override fun get(key: Long): E? = map[key]
        override fun remove(key: Long) { map.remove(key) }
        override fun size(): Int = map.size
        override fun valueAt(index: Int): E = map.values.elementAt(index)
        override fun clear() { map.clear() }
    }

    @Test
    fun viewRestorationRegisterPreservesSavedIdOnSchemaChangeAndRollsBackNewAllocationOnFailure() {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)

        fun newFakeView(): FakeView = (allocate.invoke(unsafe, FakeView::class.java) as FakeView).apply {
            fakeId = android.view.View.NO_ID
        }

        val context = allocate.invoke(unsafe, android.content.ContextWrapper::class.java) as android.content.Context
        val driver = io.github.jichuo1.meguviz.ui.testkit.VirtualFrameDriver()
        val dispatcher = io.github.jichuo1.meguviz.ui.scheduler.OwnerThreadDispatcher { true }
        val sessionCtor = UiSession::class.java.getDeclaredConstructor(
            CreationEnvironment::class.java,
            io.github.jichuo1.meguviz.ui.scheduler.UiFrameDriver::class.java,
            Thread::class.java,
            io.github.jichuo1.meguviz.ui.scheduler.OwnerThreadDispatcher::class.java,
        ).apply { isAccessible = true }
        val session = sessionCtor.newInstance(CreationEnvironment(context), driver, Thread.currentThread(), dispatcher)
        val fakeNodes = allocate.invoke(unsafe, FakeLongSparseArray::class.java) as FakeLongSparseArray<*>
        FakeLongSparseArray::class.java.getDeclaredField("map").apply { isAccessible = true }
            .set(fakeNodes, LinkedHashMap<Long, Any>())
        UiSession::class.java.getDeclaredField("nodes").apply { isAccessible = true }.set(session, fakeNodes)

        val registerMethod = UiSession::class.java.declaredMethods
            .first { it.name.startsWith("register") && it.parameterCount == 5 }
            .apply { isAccessible = true }

        @Suppress("UNCHECKED_CAST")
        fun registerFake(view: FakeView, key: String, component: ComponentType<android.view.View>): ViewRef<android.view.View> =
            registerMethod.invoke(session, view, null, key, component, NativeOwnership.BORROWED) as ViewRef<android.view.View>

        try {
            val oldIdentity = NodeIdentity("header", "old.Text", 1)
            val savedSnapshot = RestorationSnapshot(mapOf(oldIdentity to 42), emptyMap())
            val restoration = io.github.jichuo1.meguviz.ui.state.ViewRestoration(session, savedSnapshot)
            val rootView = newFakeView()

            val newCompView = newFakeView()
            val newCompType = ComponentType("new.Button", android.view.View::class.java, 1)
            val newCompRef = registerFake(newCompView, "header-new", newCompType)

            // 1. First schema/component mismatch must fail without wiping oldIdentity -> 42.
            assertThrows(IllegalArgumentException::class.java) {
                restoration.register("header", newCompRef, rootView)
            }
            assertEquals(mapOf(oldIdentity to 42), restoration.snapshot().ids)
            assertEquals(android.view.View.NO_ID, newCompView.id)

            // 2. Second retry with the same mismatched component must STILL fail (guard not bypassed).
            assertThrows(IllegalArgumentException::class.java) {
                restoration.register("header", newCompRef, rootView)
            }
            assertEquals(mapOf(oldIdentity to 42), restoration.snapshot().ids)

            // 3. Fresh path failing AFTER ids.idFor() allocated a new ID must roll back view.id and StableIdStore.
            val freshView = newFakeView()
            val freshType = ComponentType("fresh.Text", android.view.View::class.java, 1)
            val freshRef = registerFake(freshView, "fresh", freshType)
            val closeRequestedField = UiSession::class.java.getDeclaredField("closeRequested").apply { isAccessible = true }
            val closeRequested = closeRequestedField.get(session) as java.util.concurrent.atomic.AtomicBoolean
            freshView.onSetId = { assigned ->
                if (assigned != android.view.View.NO_ID) {
                    // Trigger requireActive() failure inside session.onRelease(freshRef) after ids.idFor() succeeded.
                    closeRequested.set(true)
                }
            }
            assertThrows(IllegalStateException::class.java) {
                restoration.register("fresh", freshRef, rootView)
            }
            closeRequested.set(false)
            freshView.onSetId = null
            assertEquals(android.view.View.NO_ID, freshView.id)
            // Only the original header ID remains; the rolled-back "fresh" ID was cleaned from StableIdStore.
            assertEquals(mapOf(oldIdentity to 42), restoration.snapshot().ids)

            // 4. Matching component registers cleanly and receives the preserved saved ID 42.
            val oldCompView = newFakeView()
            val oldCompType = ComponentType("old.Text", android.view.View::class.java, 1)
            val oldCompRef = registerFake(oldCompView, "header-old", oldCompType)
            restoration.register("header", oldCompRef, rootView)
            assertEquals(42, oldCompView.id)
        } finally {
            session.scheduler.close()
        }
    }
}
