// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.plan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import io.github.jichuo1.meguviz.ui.ComponentType
import io.github.jichuo1.meguviz.ui.ParentPolicy
import io.github.jichuo1.meguviz.ui.ViewFactory
import io.github.jichuo1.meguviz.ui.extensions.ExtensionDescriptor
import io.github.jichuo1.meguviz.ui.extensions.FactoryRegistration
import io.github.jichuo1.meguviz.ui.extensions.RegistrySnapshot

class UiPlanValidationTest {
    @Test fun rejectsUnknownSchemaDuplicateKeysAndInvalidSizes() {
        assertThrows(IllegalArgumentException::class.java) { UiPlan(schemaMajor = 2, rootKind = "frame", nodes = emptyList()).validate() }
        assertThrows(IllegalArgumentException::class.java) { UiPlan(rootKind = "frame", nodes = listOf(PlanNode("x", "text"), PlanNode("x", "text"))).validate() }
        assertThrows(IllegalArgumentException::class.java) { UiPlan(rootKind = "frame", nodes = listOf(PlanNode("x", "text", width = -3))).validate() }
    }
    @Test fun boundsNestedInputAndCopiesCallerCollections() {
        val children = mutableListOf(PlanNode("child", "text"))
        val nodes = mutableListOf(PlanNode("parent", "container", children = children))
        val plan = UiPlan(rootKind = "frame", nodes = nodes)
        children.clear(); nodes.clear()
        assertEquals(1, plan.nodes.size)
        assertEquals(1, plan.nodes.single().children.size)
        assertThrows(IllegalArgumentException::class.java) { plan.validate(maxNodes = 1) }
        assertThrows(IllegalArgumentException::class.java) { plan.validate(maxDepth = 1) }
        plan.validate(maxNodes = 2, maxDepth = 2)
    }
    @Test fun resolveChecksParentAndSchemaAndCachesTypedHandles() {
        val type = ComponentType("test.text", TextView::class.java)
        val factory = ViewFactory<TextView> { error("resolution must not construct a View") }
        val registry = RegistrySnapshot.install(listOf(FactoryRegistration(ExtensionDescriptor("test", "1"), type, factory)))
        val adapter = PlanComponent(type, "frame", FrameLayout::class.java,
            object : ParentPolicy<FrameLayout, FrameLayout.LayoutParams> {}, { w, h -> FrameLayout.LayoutParams(w, h) })
        val nodes = listOf(PlanNode("a", "test.text"), PlanNode("b", "test.text"))
        assertThrows(IllegalArgumentException::class.java) { UiPlan(rootKind = "linear", nodes = nodes).validate().resolve(registry, listOf(adapter)) }
        assertThrows(IllegalArgumentException::class.java) { UiPlan(rootKind = "frame", nodes = listOf(PlanNode("a", "test.text", componentSchema = 2))).validate().resolve(registry, listOf(adapter)) }
        UiPlan(rootKind = "frame", nodes = nodes).validate().resolve(registry, listOf(adapter))
        assertEquals(1L, registry.candidateChecks)
        assertThrows(IllegalArgumentException::class.java) { UiPlan(rootKind = "frame", nodes = listOf(PlanNode("a", "test.text", children = listOf(PlanNode("b", "test.text"))))).validate().resolve(registry, listOf(adapter)) }
    }

    @Test fun emptyCollectionsReuseEmptyListAndValidateBothSmallAndLargeSiblingSets() {
        val emptyPlan = UiPlan(rootKind = "frame", nodes = emptyList())
        assertEquals(emptyList<PlanNode>(), emptyPlan.nodes)
        val leaf = PlanNode("leaf", "text")
        assertEquals(emptyList<PlanNode>(), leaf.children)
        // Small sibling set (<= 4): duplicate rejected.
        assertThrows(IllegalArgumentException::class.java) {
            UiPlan(rootKind = "frame", nodes = listOf(PlanNode("a", "t"), PlanNode("b", "t"), PlanNode("a", "t"))).validate()
        }
        // Large sibling set (> 4): duplicate rejected, unique accepted.
        assertThrows(IllegalArgumentException::class.java) {
            UiPlan(rootKind = "frame", nodes = (0..5).map { PlanNode(if (it == 5) "k1" else "k$it", "t") }).validate()
        }
        UiPlan(rootKind = "frame", nodes = (0..5).map { PlanNode("k$it", "t") }).validate()
    }

    @Test fun resolveSupportsMultiParentKindsAndRejectsDuplicatesOrIdentityDrift() {
        val type = ComponentType("test.text", TextView::class.java)
        val driftType = ComponentType("test.text", TextView::class.java, schema = 2)
        val factory = ViewFactory<TextView> { error("resolution must not construct a View") }
        val registry = RegistrySnapshot.install(listOf(FactoryRegistration(ExtensionDescriptor("test", "1"), type, factory)))
        val frameAdapter = PlanComponent(type, "frame", FrameLayout::class.java,
            object : ParentPolicy<FrameLayout, FrameLayout.LayoutParams> {}, { w, h -> FrameLayout.LayoutParams(w, h) })
        val linearAdapter = PlanComponent(type, "linear", android.widget.LinearLayout::class.java,
            object : ParentPolicy<android.widget.LinearLayout, android.widget.LinearLayout.LayoutParams> {},
            { w, h -> android.widget.LinearLayout.LayoutParams(w, h) })
        val driftAdapter = PlanComponent(driftType, "linear", android.widget.LinearLayout::class.java,
            object : ParentPolicy<android.widget.LinearLayout, android.widget.LinearLayout.LayoutParams> {},
            { w, h -> android.widget.LinearLayout.LayoutParams(w, h) })
        val plan = UiPlan(rootKind = "frame", nodes = listOf(PlanNode("a", "test.text"))).validate()
        // Same component under two distinct parent kinds resolves cleanly.
        plan.resolve(registry, listOf(frameAdapter, linearAdapter))
        // Duplicate (component, parentKind) rejected.
        assertThrows(IllegalArgumentException::class.java) { plan.resolve(registry, listOf(frameAdapter, frameAdapter)) }
        // Schema drift across parent kinds rejected.
        assertThrows(IllegalArgumentException::class.java) { plan.resolve(registry, listOf(frameAdapter, driftAdapter)) }
    }
}
