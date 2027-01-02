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
import java.util.ArrayDeque
import java.util.Collections

private class IndexedPlanComponent(val index: Int, val component: PlanComponent<*, *, *>)

private class ValidateFrame(
    val siblings: List<PlanNode>,
    val depth: Int,
    val keys: HashSet<String>?,
    var index: Int = 0,
)

private class ResolveFrame(
    val nodes: List<PlanNode>,
    val parentKind: String,
    val forParent: HashMap<String, IndexedPlanComponent>?,
    val out: ArrayList<ResolvedNode>,
    var index: Int = 0,
    var pendingNode: PlanNode? = null,
    var pendingHandle: ResolvedComponent? = null,
    var pendingChildren: ArrayList<ResolvedNode>? = null,
)

private class MountFrame(
    val parent: ViewGroup,
    val nodes: List<ResolvedNode>,
    val path: List<String>,
    val top: Boolean,
    var index: Int = 0,
)

private object PlanSupport {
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
    require(schemaMajor == 1 && schemaMinor == 0) { "Unsupported plan schema: $schemaMajor.$schemaMinor" }
    require(rootKind.isNotBlank()) { "Plan rootKind must not be blank" }
    require(maxNodes > 0) { "Plan maxNodes must be positive, got $maxNodes" }
    require(maxDepth > 0) { "Plan maxDepth must be positive, got $maxDepth" }
    if (nodes.isEmpty()) return ValidatedUiPlan(this)
    var count = 0
    val stack = ArrayDeque<ValidateFrame>()
    stack.addLast(ValidateFrame(nodes, 1, if (nodes.size > 4) HashSet(nodes.size * 2) else null))
    while (stack.isNotEmpty()) {
        val frame = stack.peekLast() ?: break
        if (frame.index >= frame.siblings.size) {
            stack.removeLast()
            continue
        }
        val i = frame.index++
        val node = frame.siblings[i]
        val key = node.key
        val keys = frame.keys
        val unique = when {
            keys != null -> keys.add(key)
            i == 0 -> true
            else -> {
                var dup = false
                for (j in 0 until i) {
                    if (frame.siblings[j].key == key) {
                        dup = true
                        break
                    }
                }
                !dup
            }
        }
        require(key.isNotBlank() && unique) { "Empty or duplicate sibling key: $key" }
        require(node.componentId.isNotBlank() && node.componentSchema > 0) {
            "Invalid component identity for node '$key': id='${node.componentId}', schema=${node.componentSchema}"
        }
        require(node.width >= 0 || node.width == -1 || node.width == -2) {
            "Invalid width ${node.width} for node '$key': use a size >= 0 (pixels), -1 (match parent) or -2 (wrap content)"
        }
        require(node.height >= 0 || node.height == -1 || node.height == -2) {
            "Invalid height ${node.height} for node '$key': use a size >= 0 (pixels), -1 (match parent) or -2 (wrap content)"
        }
        require(++count <= maxNodes) { "Plan size exceeds limit ($maxNodes)" }
        val children = node.children
        if (children.isNotEmpty()) {
            val nextDepth = frame.depth + 1
            require(nextDepth <= maxDepth) { "Plan depth exceeds limit ($maxDepth)" }
            stack.addLast(ValidateFrame(children, nextDepth, if (children.size > 4) HashSet(children.size * 2) else null))
        }
    }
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
        require(parentKind.isNotBlank()) { "PlanComponent parentKind must not be blank for component '${type.id}'" }
        require(childKind == null || childKind.isNotBlank()) { "PlanComponent childKind must not be blank for component '${type.id}'" }
        require(childKind == null || ViewGroup::class.java.isAssignableFrom(type.viewClass)) { "Children require a ViewGroup" }
    }

    internal fun resolve(registry: RegistrySnapshot): ResolvedComponent {
        val factory = registry.resolve(type)
        return object : ResolvedComponent {
            override fun mount(session: UiSession, parent: ViewGroup, node: PlanNode): ViewRef<*> {
                val typedParent = requireNotNull(parentClass.cast(parent)) {
                    "Parent type mismatch: the parent view is ${parent.javaClass.name} but node '${node.key}' expects ${parentClass.name}. Check the parent node's component type in the plan."
                }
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
        check(session.state == SessionState.ACTIVE) { "Session is not active (state=${session.state})" }
        require(this.rootKind == rootKind) { "Root parent kind mismatch: expected '${this.rootKind}', got '$rootKind'" }
        require(nodes.all { it.component.accepts(root) }) { "Root parent type mismatch: ${root.javaClass.name}" }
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
            "Duplicate plan component '${type.id}' for parent kind '${component.parentKind}'"
        }
        val existingType = typeIdentity[type.id]
        if (existingType == null) {
            typeIdentity[type.id] = type
        } else {
            require(type.schema == existingType.schema && type.viewClass === existingType.viewClass) {
                "Component identity differs across parent kinds for '${type.id}'"
            }
        }
    }
    if (plan.nodes.isEmpty()) return ResolvedUiPlan(plan.rootKind, emptyList())
    val resolved = arrayOfNulls<ResolvedComponent>(components.size)
    val rootOut = ArrayList<ResolvedNode>(plan.nodes.size)
    val stack = ArrayDeque<ResolveFrame>()
    stack.addLast(ResolveFrame(plan.nodes, plan.rootKind, byParentKind[plan.rootKind], rootOut))
    while (stack.isNotEmpty()) {
        val frame = stack.peekLast() ?: break
        val completedNode = frame.pendingNode
        if (completedNode != null) {
            frame.out.add(ResolvedNode(completedNode, frame.pendingHandle!!, frame.pendingChildren!!))
            frame.pendingNode = null
            frame.pendingHandle = null
            frame.pendingChildren = null
        }
        if (frame.index >= frame.nodes.size) {
            stack.removeLast()
            continue
        }
        val node = frame.nodes[frame.index++]
        val indexed = requireNotNull(frame.forParent?.get(node.componentId)) {
            "Unknown component or parent kind: ${node.componentId}/${frame.parentKind}"
        }
        val adapter = indexed.component
        require(adapter.type.schema == node.componentSchema) {
            "Component schema mismatch for '${node.componentId}': expected ${adapter.type.schema}, got ${node.componentSchema}"
        }
        val childKind = adapter.childKind
        require(node.children.isEmpty() || childKind != null) {
            "Component '${node.componentId}' cannot have children"
        }
        val handle = resolved[indexed.index] ?: adapter.resolve(registry).also { resolved[indexed.index] = it }
        if (childKind == null || node.children.isEmpty()) {
            frame.out.add(ResolvedNode(node, handle, emptyList()))
        } else {
            val childOut = ArrayList<ResolvedNode>(node.children.size)
            frame.pendingNode = node
            frame.pendingHandle = handle
            frame.pendingChildren = childOut
            stack.addLast(ResolveFrame(node.children, childKind, byParentKind[childKind], childOut))
        }
    }
    return ResolvedUiPlan(plan.rootKind, rootOut)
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
        check(session.state == SessionState.ACTIVE) { "Session is not active (state=${session.state})" }
        val root = checkNotNull(parent) { "BoundUiPlan parent root is unavailable" }
        val nodes = checkNotNull(entries) { "BoundUiPlan resolved nodes are unavailable" }
        owner = null; parent = null; entries = null
        val roots = ArrayList<ViewRef<*>>(nodes.size)
        val refs = HashMap<List<String>, ViewRef<*>>(maxOf(16, nodes.size * 2))
        try {
            if (nodes.isNotEmpty()) {
                val stack = ArrayDeque<MountFrame>()
                stack.addLast(MountFrame(root, nodes, emptyList(), top = true))
                while (stack.isNotEmpty()) {
                    val frame = stack.peekLast() ?: break
                    if (frame.index >= frame.nodes.size) {
                        stack.removeLast()
                        continue
                    }
                    val resolved = frame.nodes[frame.index++]
                    if (!frame.top) {
                        require(resolved.component.accepts(frame.parent)) {
                            "Actual parent type mismatch for node '${resolved.node.key}': parent is ${frame.parent.javaClass.name}"
                        }
                    }
                    val ref = resolved.component.mount(session, frame.parent, resolved.node)
                    if (frame.top) roots.add(ref)
                    val childPath: List<String> = if (frame.path.isEmpty()) {
                        Collections.singletonList(resolved.node.key)
                    } else {
                        ArrayList<String>(frame.path.size + 1).apply { addAll(frame.path); add(resolved.node.key) }
                    }
                    refs[childPath] = ref
                    if (resolved.children.isNotEmpty()) {
                        val childParent = ref.get() as? ViewGroup
                            ?: error("Resolved component '${resolved.node.componentId}' for node '${resolved.node.key}' is not a ViewGroup")
                        stack.addLast(MountFrame(childParent, resolved.children, childPath, top = false))
                    }
                }
            }
        } catch (failure: Throwable) {
            var primary = failure
            for (i in roots.lastIndex downTo 0) {
                try { session.release(roots[i]) } catch (cleanup: Throwable) {
                    primary = PlanSupport.combineFailure(primary, cleanup)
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
        require(ref.component.id == type.id && ref.component.schema == type.schema && ref.component.viewClass === type.viewClass) {
            "Component type mismatch for path $path: expected ${type.id}@${type.schema} (${type.viewClass.name}), got ${ref.component.id}@${ref.component.schema} (${ref.component.viewClass.name})"
        }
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
                failure = PlanSupport.combineFailure(failure, error)
            }
        }
        failure?.let { throw it }
    }
}
