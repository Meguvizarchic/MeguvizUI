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
import org.junit.Assert.assertTrue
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

    @Test fun mountedUiPlanDetectsDirectlyDisposedSessionAndDropsRetainedRefs() {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
        val context = allocate.invoke(unsafe, android.content.ContextWrapper::class.java) as android.content.Context
        val driver = object : io.github.jichuo1.meguviz.ui.scheduler.UiFrameDriver {
            override val owner: String = "test.plan"
            override fun requestFrame(callback: (io.github.jichuo1.meguviz.ui.scheduler.FrameBudget) -> Unit) =
                io.github.jichuo1.meguviz.ui.scheduler.FrameTicket {}
        }
        val dispatcher = io.github.jichuo1.meguviz.ui.scheduler.OwnerThreadDispatcher { true }
        val ctor = io.github.jichuo1.meguviz.ui.UiSession::class.java.getDeclaredConstructor(
            io.github.jichuo1.meguviz.ui.CreationEnvironment::class.java,
            io.github.jichuo1.meguviz.ui.scheduler.UiFrameDriver::class.java,
            Thread::class.java,
            io.github.jichuo1.meguviz.ui.scheduler.OwnerThreadDispatcher::class.java,
        ).apply { isAccessible = true }
        val session = ctor.newInstance(
            io.github.jichuo1.meguviz.ui.CreationEnvironment(context),
            driver,
            Thread.currentThread(),
            dispatcher,
        )
        val mounted = MountedUiPlan(session, emptyList(), emptyMap())
        io.github.jichuo1.meguviz.ui.UiSession::class.java.getDeclaredField("state").apply { isAccessible = true }
            .set(session, io.github.jichuo1.meguviz.ui.SessionState.DISPOSED)
        session.scheduler.close()
        val type = ComponentType("test.text", TextView::class.java)
        val error = assertThrows(IllegalStateException::class.java) { mounted.ref(listOf("a"), type) }
        assertTrue(error.message!!.startsWith("Plan is closed:"))
        val ownerField = MountedUiPlan::class.java.getDeclaredField("owner").apply { isAccessible = true }
        assertEquals(null, ownerField.get(mounted))
        // Subsequent close() on a directly disposed session is a clean idempotent no-op.
        mounted.close()
    }

    @Test fun validateAndResolveHandle2000DeepNestedTreeIterativelyWithoutStackOverflow() {
        val depth = 2000
        var current = PlanNode(key = "n${depth - 1}", componentId = "test.box")
        for (i in depth - 2 downTo 0) {
            current = PlanNode(key = "n$i", componentId = "test.box", children = listOf(current))
        }
        val plan = UiPlan(rootKind = "frame", nodes = listOf(current))
        val validated = plan.validate(maxNodes = depth + 10, maxDepth = depth + 10)

        val boxType = ComponentType("test.box", FrameLayout::class.java)
        val factory = ViewFactory<FrameLayout> { error("resolve must not construct views") }
        val registry = RegistrySnapshot.install(
            listOf(FactoryRegistration(ExtensionDescriptor("test.box", "1.0.0"), boxType, factory)),
        )
        val adapter = PlanComponent(
            type = boxType,
            parentKind = "frame",
            parentClass = FrameLayout::class.java,
            parentPolicy = object : ParentPolicy<FrameLayout, FrameLayout.LayoutParams> {},
            layoutParams = { w, h -> FrameLayout.LayoutParams(w, h) },
            childKind = "frame",
        )
        val resolved = validated.resolve(registry, listOf(adapter))
        // Walk resolved tree iteratively to confirm all 2000 levels were preserved in order.
        var cursor: ResolvedNode? = resolved.nodes.single()
        var walked = 0
        while (cursor != null) {
            assertEquals("n$walked", cursor.node.key)
            walked++
            cursor = cursor.children.singleOrNull()
        }
        assertEquals(depth, walked)
        assertEquals(1L, registry.candidateChecks)
    }

    @Test fun planSupportCombineFailurePromotesFatalAndPreventsSelfSuppression() {
        val supportClass = Class.forName("io.github.jichuo1.meguviz.ui.plan.PlanSupport")
        val instance = supportClass.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
        val combine = supportClass.getDeclaredMethod("combineFailure", Throwable::class.java, Throwable::class.java)
            .apply { isAccessible = true }

        val nonFatal = IllegalStateException("first")
        val fatal = LinkageError("second fatal")
        val promoted = combine.invoke(instance, nonFatal, fatal) as Throwable
        assertTrue(promoted === fatal)
        assertEquals(1, promoted.suppressed.size)
        assertTrue(promoted.suppressed[0] === nonFatal)

        val selfCombined = combine.invoke(instance, nonFatal, nonFatal) as Throwable
        assertTrue(selfCombined === nonFatal)
        assertEquals(0, selfCombined.suppressed.size)
    }
}
