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
}
