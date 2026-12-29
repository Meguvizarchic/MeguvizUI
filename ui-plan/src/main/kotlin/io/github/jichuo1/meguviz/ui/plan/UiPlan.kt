// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.plan

import android.view.View
import android.view.ViewGroup
import io.github.jichuo1.meguviz.ui.ComponentType
import io.github.jichuo1.meguviz.ui.ParentPolicy
import io.github.jichuo1.meguviz.ui.SessionState
import io.github.jichuo1.meguviz.ui.UiSession
import io.github.jichuo1.meguviz.ui.ViewKey
import io.github.jichuo1.meguviz.ui.ViewRef
import io.github.jichuo1.meguviz.ui.extensions.RegistrySnapshot
import java.util.Collections

private class IndexedPlanComponent(val index: Int, val component: PlanComponent<*, *, *>)

/** Pure description; references, factories and callbacks belong to resolved or bound plans. */
class PlanNode(
    val key: String,
    val componentId: String,
    val componentSchema: Int = 1,
    val width: Int = -1,
    val height: Int = -2,
    children: List<PlanNode> = emptyList(),
) {
    val children: List<PlanNode> = if (children.isEmpty()) emptyList() else Collections.unmodifiableList(children.toList())
}

/**
 * Pure immutable data plan describing a View tree rooted at [rootKind] under schema `1.0`.
 *
 * Execute in explicit phases: [validate] -> [resolve] -> [ResolvedUiPlan.bind] -> [BoundUiPlan.mount].
 */
class UiPlan(
    val schemaMajor: Int = 1,
    val schemaMinor: Int = 0,
    val rootKind: String,
    nodes: List<PlanNode>,
) {
    val nodes: List<PlanNode> = if (nodes.isEmpty()) emptyList() else Collections.unmodifiableList(nodes.toList())
}

/** Schema-, depth-, key-, and size-validated [UiPlan] ready for [resolve]. */
class ValidatedUiPlan internal constructor(internal val plan: UiPlan)

/** Limits prevent unbounded work on input supplied by external configuration. */
fun UiPlan.validate(maxNodes: Int = 4096, maxDepth: Int = 64): ValidatedUiPlan {
    require(schemaMajor == 1 && schemaMinor == 0) { "Unsupported plan schema" }
    require(rootKind.isNotBlank() && maxNodes > 0 && maxDepth > 0)
    var count = 0
    fun visit(siblings: List<PlanNode>, depth: Int) {
        require(depth <= maxDepth) { "Plan depth exceeds limit" }
        val size = siblings.size
        val keys = if (size > 4) HashSet<String>(size * 2) else null
        for (i in 0 until size) {
            val node = siblings[i]
            val key = node.key
            val unique = when {
                keys != null -> keys.add(key)
                i == 0 -> true
                else -> {
                    var dup = false
                    for (j in 0 until i) {
                        if (siblings[j].key == key) {
                            dup = true
                            break
                        }
                    }
                    !dup
                }
            }
            require(key.isNotBlank() && unique) { "Empty or duplicate sibling key: $key" }
            require(node.componentId.isNotBlank() && node.componentSchema > 0) { "Invalid component identity" }
            require(node.width >= 0 || node.width == -1 || node.width == -2) { "Invalid width ${node.width} for node '$key': use a size >= 0 (pixels), -1 (match parent) or -2 (wrap content)" }
            require(node.height >= 0 || node.height == -1 || node.height == -2) { "Invalid height ${node.height} for node '$key': use a size >= 0 (pixels), -1 (match parent) or -2 (wrap content)" }
            require(++count <= maxNodes) { "Plan size exceeds limit" }
            if (node.children.isNotEmpty()) visit(node.children, depth + 1)
        }
    }
    visit(nodes, 1)
    return ValidatedUiPlan(this)
}

/** Application-owned native adapters, constructed separately from the pure plan. */
class PlanComponent<P : ViewGroup, LP : ViewGroup.LayoutParams, V : View>(
    val type: ComponentType<V>,
    val parentKind: String,
    val parentClass: Class<P>,
    val parentPolicy: ParentPolicy<P, LP>,
    val layoutParams: (Int, Int) -> LP,
    val childKind: String? = null,
) {
    init {
        require(parentKind.isNotBlank() && (childKind == null || childKind.isNotBlank()))
        require(childKind == null || ViewGroup::class.java.isAssignableFrom(type.viewClass)) { "Children require a ViewGroup" }
    }

    internal fun resolve(registry: RegistrySnapshot): ResolvedComponent {
        val factory = registry.resolve(type)
        return object : ResolvedComponent {
            override fun mount(session: UiSession, parent: ViewGroup, node: PlanNode): ViewRef<*> {
                val typedParent = requireNotNull(parentClass.cast(parent)) { "Parent type mismatch: the parent view is ${parent.javaClass.name} but node '${node.key}' expects ${parentClass.name}. Check the parent node's component type in the plan." }
                return session.mount(typedParent, parentPolicy, ViewKey(node.key), type,
                    layoutParams(node.width, node.height), factory)
            }
            override fun accepts(parent: ViewGroup): Boolean = parentClass.isInstance(parent)
        }
    }
}

internal interface ResolvedComponent {
    fun accepts(parent: ViewGroup): Boolean
    fun mount(session: UiSession, parent: ViewGroup, node: PlanNode): ViewRef<*>
}

internal class ResolvedNode(val node: PlanNode, val component: ResolvedComponent, val children: List<ResolvedNode>)

class ResolvedUiPlan internal constructor(internal val rootKind: String, internal val nodes: List<ResolvedNode>) {
    /** Binding does not mount. The owner retains the session and native root. */
    fun bind(session: UiSession, root: ViewGroup, rootKind: String): BoundUiPlan {
        session.assertOwner()
        check(session.state == SessionState.ACTIVE) { "Session is not active" }
        require(this.rootKind == rootKind) { "Root parent kind mismatch" }
        require(nodes.all { it.component.accepts(root) }) { "Root parent type mismatch" }
        return BoundUiPlan(session, root, nodes)
    }
}

/** Resolves every node's component adapter and direct factory against [registry] once before binding/mounting. */
fun ValidatedUiPlan.resolve(registry: RegistrySnapshot, components: List<PlanComponent<*, *, *>>): ResolvedUiPlan {
    val byParentKind = HashMap<String, HashMap<String, IndexedPlanComponent>>()
    val typeIdentity = HashMap<String, ComponentType<*>>(components.size)
    for (index in components.indices) {
        val component = components[index]
        val type = component.type
        val forParent = byParentKind.getOrPut(component.parentKind) { HashMap() }
        require(forParent.put(type.id, IndexedPlanComponent(index, component)) == null) {
            "Duplicate plan component and parent kind"
        }
        val existingType = typeIdentity[type.id]
        if (existingType == null) {
            typeIdentity[type.id] = type
        } else {
            require(type.schema == existingType.schema && type.viewClass === existingType.viewClass) {
                "Component identity differs across parent kinds"
            }
        }
    }
    val resolved = arrayOfNulls<ResolvedComponent>(components.size)
    fun visit(nodes: List<PlanNode>, parentKind: String): List<ResolvedNode> {
        if (nodes.isEmpty()) return emptyList()
        val forParent = byParentKind[parentKind]
        val out = ArrayList<ResolvedNode>(nodes.size)
        for (node in nodes) {
            val indexed = requireNotNull(forParent?.get(node.componentId)) {
                "Unknown component or parent kind: ${node.componentId}/$parentKind"
            }
            val adapter = indexed.component
            require(adapter.type.schema == node.componentSchema) { "Component schema mismatch" }
            val childKind = adapter.childKind
            require(node.children.isEmpty() || childKind != null) { "Component cannot have children" }
            val handle = resolved[indexed.index] ?: adapter.resolve(registry).also { resolved[indexed.index] = it }
            val children = if (childKind == null || node.children.isEmpty()) emptyList() else visit(node.children, childKind)
            out.add(ResolvedNode(node, handle, children))
        }
        return out
    }
    return ResolvedUiPlan(plan.rootKind, visit(plan.nodes, plan.rootKind))
}

class BoundUiPlan internal constructor(
    session: UiSession,
    root: ViewGroup,
    nodes: List<ResolvedNode>,
) : AutoCloseable {
    private var owner: UiSession? = session
    private var parent: ViewGroup? = root
    private var entries: List<ResolvedNode>? = nodes
    override fun close() {
        val session = owner ?: return
        session.assertOwner()
        owner = null; parent = null; entries = null
    }
    fun mount(): MountedUiPlan {
        val session = checkNotNull(owner) { "A bound plan can be mounted only once" }
        session.assertOwner()
        check(session.state == SessionState.ACTIVE) { "Session is not active" }
        val root = checkNotNull(parent)
        val nodes = checkNotNull(entries)
        owner = null; parent = null; entries = null
        val roots = ArrayList<ViewRef<*>>(nodes.size)
        val refs = HashMap<List<String>, ViewRef<*>>(maxOf(16, nodes.size * 2))
        fun mountChildren(parent: ViewGroup, nodes: List<ResolvedNode>, path: List<String>, top: Boolean) {
            for (resolved in nodes) {
                if (!top) require(resolved.component.accepts(parent)) { "Actual parent type mismatch" }
                val ref = resolved.component.mount(session, parent, resolved.node)
                if (top) roots.add(ref)
                val childPath: List<String> = if (path.isEmpty()) {
                    Collections.singletonList(resolved.node.key)
                } else {
                    ArrayList<String>(path.size + 1).apply { addAll(path); add(resolved.node.key) }
                }
                refs[childPath] = ref
                if (resolved.children.isNotEmpty()) {
                    val childParent = ref.get() as? ViewGroup ?: error("Resolved component is not a ViewGroup")
                    mountChildren(childParent, resolved.children, childPath, false)
                }
            }
        }
        try { mountChildren(root, nodes, emptyList(), true) }
        catch (failure: Throwable) {
            var primary = failure
            for (i in roots.lastIndex downTo 0) {
                try { session.release(roots[i]) } catch (cleanup: Throwable) {
                    if (cleanup !== primary) {
                        if (cleanup is Error && primary !is Error) {
                            cleanup.addSuppressed(primary)
                            primary = cleanup
                        } else {
                            primary.addSuppressed(cleanup)
                        }
                    }
                }
            }
            throw primary
        }
        return MountedUiPlan(session, roots, refs)
    }
}

class MountedUiPlan internal constructor(
    session: UiSession,
    roots: List<ViewRef<*>>,
    refs: Map<List<String>, ViewRef<*>>,
) : AutoCloseable {
    private var owner: UiSession? = session
    private var rootRefs: List<ViewRef<*>> = roots
    private var viewRefs: Map<List<String>, ViewRef<*>> = refs
    fun <V : View> ref(path: List<String>, type: ComponentType<V>): ViewRef<V> {
        val session = checkNotNull(owner) { "Plan is closed: ref() was called after the plan (or its session) was closed. Resolve refs only while the plan is open." }
        session.assertOwner()
        if (session.state == SessionState.DISPOSED) {
            owner = null; rootRefs = emptyList(); viewRefs = emptyMap()
            error("Plan is closed: ref() was called after the plan (or its session) was closed. Resolve refs only while the plan is open.")
        }
        val ref = requireNotNull(viewRefs[path]) { "Unknown plan path: $path. Pass the key path of a node in this plan, starting at a root key." }
        require(ref.component.id == type.id && ref.component.schema == type.schema && ref.component.viewClass === type.viewClass) { "Component type mismatch" }
        @Suppress("UNCHECKED_CAST")
        return ref as ViewRef<V>
    }
    override fun close() {
        val session = owner ?: return
        session.assertOwner()
        val roots = rootRefs
        owner = null; rootRefs = emptyList(); viewRefs = emptyMap()
        if (session.state == SessionState.DISPOSED) return
        var failure: Throwable? = null
        for (i in roots.lastIndex downTo 0) {
            try { session.release(roots[i]) } catch (error: Throwable) {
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
}
