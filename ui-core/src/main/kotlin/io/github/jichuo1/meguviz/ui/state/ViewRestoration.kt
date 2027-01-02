// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.state

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.os.BadParcelableException
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.EditText
import io.github.jichuo1.meguviz.ui.BindingToken
import io.github.jichuo1.meguviz.ui.SessionState
import io.github.jichuo1.meguviz.ui.UiSession
import io.github.jichuo1.meguviz.ui.ViewRef
import io.github.jichuo1.meguviz.ui.scheduler.SchedulerState
import java.util.ArrayDeque

/** Transient UI presentation snapshot (focus, scroll offsets, and EditText selection). Never stores text. */
data class ViewPresentation(val focused: Boolean, val scrollX: Int, val scrollY: Int, val selectionStart: Int?, val selectionEnd: Int?)

/** Serializable snapshot of stable node IDs and [ViewPresentation] state for [ViewRestoration]. */
class RestorationSnapshot(ids: Map<NodeIdentity, Int>, presentation: Map<NodeIdentity, ViewPresentation>) {
    val ids = ids.toMap()
    val presentation = presentation.toMap()
    init {
        val seenIds = HashSet<Int>(this.ids.size * 2 + 1)
        val seenPaths = HashSet<String>(this.ids.size * 2 + 1)
        for ((identity, id) in this.ids) {
            require(id in 1..0x00ffffff) { "Stable IDs must be in the generated-ID range (got $id for path='${identity.path}')" }
            if (!seenIds.add(id)) {
                throw IllegalArgumentException(
                    "Duplicate native ID: ${this.ids.entries.groupBy({ it.value }, { it.key.path }).filterValues { it.size > 1 }} (id -> stable paths). Every stable path needs its own id."
                )
            }
            require(seenPaths.add(identity.path)) { "Duplicate stable path: '${identity.path}'" }
        }
        require(this.presentation.keys.all { it in this.ids }) {
            "Presentation contains identities missing from ids: ${this.presentation.keys.filter { it !in this.ids }}"
        }
    }

    /** Encodes this snapshot into a schema-versioned [Bundle] for `onSaveInstanceState`. */
    fun toBundle(): Bundle = Bundle().apply {
        putInt("schema", 1)
        putParcelableArrayList("nodes", ArrayList(ids.map { (identity, id) -> Bundle().apply {
            putString("path", identity.path); putString("component", identity.component); putInt("componentSchema", identity.schema); putInt("id", id)
            presentation[identity]?.let { state ->
                putBoolean("presentation", true); putBoolean("focused", state.focused)
                putInt("scrollX", state.scrollX); putInt("scrollY", state.scrollY)
                state.selectionStart?.let { putInt("selectionStart", it) }; state.selectionEnd?.let { putInt("selectionEnd", it) }
            }
        } }))
    }

    @SuppressLint("UseRequiresApi")
    @TargetApi(Build.VERSION_CODES.TIRAMISU)
    private object RestorationBundleApi33 {
        fun readNodes(bundle: Bundle): ArrayList<Bundle>? =
            bundle.getParcelableArrayList("nodes", Bundle::class.java)
    }

    companion object {
        /** Decodes a schema-1 [Bundle] produced by [toBundle]; rejects unknown schemas or malformed nodes. */
        @JvmStatic
        @Suppress("DEPRECATION")
        fun fromBundle(bundle: Bundle): RestorationSnapshot {
            val ids = linkedMapOf<NodeIdentity, Int>()
            val presentation = linkedMapOf<NodeIdentity, ViewPresentation>()
            val previousLoader = bundle.classLoader
            try {
                bundle.classLoader = Bundle::class.java.classLoader
                require(bundle.getInt("schema") == 1) { "Unknown restoration schema: ${bundle.getInt("schema")}" }
                val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    RestorationBundleApi33.readNodes(bundle)
                } else {
                    bundle.getParcelableArrayList<Bundle>("nodes")
                }
                val nodes = requireNotNull(list) { "Restoration bundle is missing 'nodes' list" }
                require(nodes.size <= 10000) { "Restoration node limit exceeded: ${nodes.size} > 10000" }
                for (i in 0 until nodes.size) {
                    val raw: Any? = nodes[i]
                    require(raw is Bundle) { "Invalid restoration node at index $i" }
                    val node = raw
                    val identity = NodeIdentity(
                        requireNotNull(node.getString("path")) { "Restoration node[$i] is missing 'path'" },
                        requireNotNull(node.getString("component")) { "Restoration node[$i] is missing 'component'" },
                        node.getInt("componentSchema"),
                    )
                    require(ids.put(identity, node.getInt("id")) == null) { "Duplicate restoration node: '${identity.path}'" }
                    if (node.getBoolean("presentation")) presentation[identity] = ViewPresentation(
                        node.getBoolean("focused"), node.getInt("scrollX"), node.getInt("scrollY"),
                        if (node.containsKey("selectionStart")) node.getInt("selectionStart") else null,
                        if (node.containsKey("selectionEnd")) node.getInt("selectionEnd") else null,
                    )
                }
            } catch (error: BadParcelableException) {
                throw IllegalArgumentException("Invalid restoration bundle payload: ${error.message}", error)
            } finally {
                bundle.classLoader = previousLoader
            }
            return RestorationSnapshot(ids, presentation)
        }
    }
}

/**
 * Coordinates stable native View IDs and post-layout presentation restoration (focus, scroll,
 * selection) within a [UiSession].
 *
 * Apply the authoritative application model before calling [register] / [registerAll] and
 * [restoreAfterLayout]; text content never comes from UI snapshots. Owner-thread only; closes
 * automatically with [session].
 */
class ViewRestoration(private val session: UiSession, restored: RestorationSnapshot? = null) : AutoCloseable {
    private val ids = StableIdStore(restored?.ids.orEmpty())
    private val assignedIds = HashMap<NodeIdentity, Int>(restored?.ids.orEmpty())
    private var saved = restored?.presentation.orEmpty()
    private val refs = linkedMapOf<NodeIdentity, ViewRef<*>>()
    private val registeredPaths = HashSet<String>()
    private var occupiedScratch = HashSet<Int>()
    private var occupiedScratchPeak = 0
    private var interactionRevision = 0L
    private var closed = false
    private var pendingCancel: (() -> Unit)? = null
    init { session.onClose { close() } }

    /** Call from the application's input/event controller before recording a new user intent. */
    fun userInteracted() {
        session.assertOwner()
        check(!closed) { "ViewRestoration is closed (sessionState=${session.state}, thread=${Thread.currentThread().name})" }
        interactionRevision++
        cancelPending()
    }

    /**
     * Assigns or validates a stable native ID for [ref] under unique [path] relative to [root].
     *
     * Requires both [session] and its scheduler to be `ACTIVE`; rolls back any partial ID or table
     * mutations on failure. Automatically unregisters when [ref] is released.
     */
    fun register(path: String, ref: ViewRef<*>, root: View) {
        session.assertOwner()
        check(!closed) { "ViewRestoration is closed (path='$path', sessionState=${session.state}, thread=${Thread.currentThread().name})" }
        requireActiveSession()
        val identity = NodeIdentity(path, ref.component.id, ref.component.schema)
        check(path !in registeredPaths) { "Duplicate restore path: '$path'" }
        val view = ref.get()
        val previousViewId = view.id
        val hadSavedId = identity in assignedIds
        check(previousViewId == View.NO_ID || assignedIds[identity] == previousViewId) {
            "Explicit native ID $previousViewId for path='$path' must be managed by the caller's hierarchy restoration"
        }
        val occupied = occupiedScratch
        occupied.clear()
        var registered = false
        var allocatedNewId = false
        try {
            collectOccupiedIds(root, view, occupied)
            val assigned = ids.idFor(identity, occupied)
            if (!hadSavedId) allocatedNewId = true
            view.id = assigned
            assignedIds[identity] = assigned
            registeredPaths.add(path)
            refs[identity] = ref
            session.onRelease(ref) {
                if (refs[identity] === ref) {
                    refs.remove(identity)
                    registeredPaths.remove(path)
                }
            }
            registered = true
        } finally {
            clearOccupiedScratch(occupied.size)
            if (!registered) {
                if (refs[identity] === ref) refs.remove(identity)
                registeredPaths.remove(path)
                if (allocatedNewId) {
                    assignedIds.remove(identity)
                    ids.rebuild(path)
                }
                if (view.id != previousViewId) view.id = previousViewId
            }
        }
    }

    /**
     * Batch variant of [register] that scans [root]'s occupied native View IDs once instead of
     * once per entry, avoiding O(N^2) hierarchy traversal. Rolls back all newly assigned entries
     * if any registration fails.
     */
    fun registerAll(entries: List<Pair<String, ViewRef<*>>>, root: View) {
        session.assertOwner()
        check(!closed) { "ViewRestoration is closed (sessionState=${session.state}, thread=${Thread.currentThread().name})" }
        requireActiveSession()
        if (entries.isEmpty()) return
        val seenBatchPaths = HashSet<String>(entries.size * 2)
        val idCounts = HashMap<Int, Int>()
        val occupied = occupiedScratch
        occupied.clear()
        val applied = ArrayList<BatchRecord>(entries.size)
        try {
            collectOccupiedIdCounts(root, occupied, idCounts)
            for (i in entries.indices) {
                val (path, ref) = entries[i]
                val identity = NodeIdentity(path, ref.component.id, ref.component.schema)
                check(path !in registeredPaths && seenBatchPaths.add(path)) { "Duplicate restore path: '$path'" }
                val view = ref.get()
                val previousViewId = view.id
                val hadSavedId = identity in assignedIds
                check(previousViewId == View.NO_ID || assignedIds[identity] == previousViewId) {
                    "Explicit native ID $previousViewId for path='$path' must be managed by the caller's hierarchy restoration"
                }
                val excludedOwnId = previousViewId != View.NO_ID && idCounts[previousViewId] == 1
                if (excludedOwnId) occupied.remove(previousViewId)
                var allocatedNewId = false
                val assigned = try {
                    val value = ids.idFor(identity, occupied)
                    if (!hadSavedId) allocatedNewId = true
                    value
                } finally {
                    if (excludedOwnId) occupied.add(previousViewId)
                }
                view.id = assigned
                if (assigned != previousViewId) {
                    if (previousViewId != View.NO_ID) {
                        val oldCount = idCounts[previousViewId] ?: 1
                        if (oldCount <= 1) {
                            idCounts.remove(previousViewId)
                            occupied.remove(previousViewId)
                        } else {
                            idCounts[previousViewId] = oldCount - 1
                        }
                    }
                    occupied.add(assigned)
                    idCounts[assigned] = (idCounts[assigned] ?: 0) + 1
                }
                assignedIds[identity] = assigned
                registeredPaths.add(path)
                refs[identity] = ref
                applied.add(BatchRecord(path, identity, ref, view, previousViewId, allocatedNewId))
            }
            for (i in applied.indices) {
                val record = applied[i]
                val identity = record.identity
                val ref = record.ref
                val path = record.path
                session.onRelease(ref) {
                    if (refs[identity] === ref) {
                        refs.remove(identity)
                        registeredPaths.remove(path)
                    }
                }
            }
        } catch (failure: Throwable) {
            for (i in applied.indices.reversed()) {
                val record = applied[i]
                if (refs[record.identity] === record.ref) refs.remove(record.identity)
                registeredPaths.remove(record.path)
                if (record.allocatedNewId) {
                    assignedIds.remove(record.identity)
                    ids.rebuild(record.path)
                }
                if (record.view.id != record.previousViewId) record.view.id = record.previousViewId
            }
            throw failure
        } finally {
            clearOccupiedScratch(occupied.size)
        }
    }

    private class BatchRecord(
        val path: String,
        val identity: NodeIdentity,
        val ref: ViewRef<*>,
        val view: View,
        val previousViewId: Int,
        val allocatedNewId: Boolean,
    )

    private fun requireActiveSession() {
        check(session.state == SessionState.ACTIVE && session.scheduler.state == SchedulerState.ACTIVE) {
            "Session is not active (sessionState=${session.state}, schedulerState=${session.scheduler.state}, thread=${Thread.currentThread().name})"
        }
    }

    private fun collectOccupiedIds(root: View, target: View, occupied: MutableSet<Int>) {
        val stack = ArrayDeque<View>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            if (node !== target && node.id != View.NO_ID) occupied.add(node.id)
            if (node is ViewGroup) {
                for (index in node.childCount - 1 downTo 0) {
                    stack.addLast(node.getChildAt(index))
                }
            }
        }
    }

    private fun collectOccupiedIdCounts(root: View, occupied: MutableSet<Int>, counts: MutableMap<Int, Int>) {
        val stack = ArrayDeque<View>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            val id = node.id
            if (id != View.NO_ID) {
                occupied.add(id)
                counts[id] = (counts[id] ?: 0) + 1
            }
            if (node is ViewGroup) {
                for (index in node.childCount - 1 downTo 0) {
                    stack.addLast(node.getChildAt(index))
                }
            }
        }
    }

    /** Captures current stable IDs and presentation state for all registered nodes. Main thread only. */
    fun snapshot(): RestorationSnapshot {
        session.assertOwner()
        check(!closed) { "ViewRestoration is closed (sessionState=${session.state}, thread=${Thread.currentThread().name})" }
        return RestorationSnapshot(ids.snapshot(), refs.mapValues { (_, ref) ->
            val view = ref.get()
            val edit = view as? EditText
            ViewPresentation(view.hasFocus(), view.scrollX, view.scrollY, edit?.selectionStart, edit?.selectionEnd)
        })
    }

    /**
     * Schedules one-shot restoration of saved focus, scroll, and selection after [root] completes
     * layout, aborted immediately if [userInteracted] runs first or tokens expire. If the session
     * transitions to [SessionState.DETACHED] before layout completes, saved presentation state is
     * preserved so a subsequent [restoreAfterLayout] after reattach can still apply it.
     *
     * Tracks merged `ViewTreeObserver` transitions across window attach/reattach and clears its
     * single cancel handle immediately upon completion so neither [root] nor registered [ViewRef]s
     * are retained past layout.
     */
    fun restoreAfterLayout(root: View) {
        session.assertOwner()
        check(!closed) { "ViewRestoration is closed (sessionState=${session.state}, thread=${Thread.currentThread().name})" }
        requireActiveSession()
        cancelPending()
        if (saved.isEmpty()) return
        val expectedInput = interactionRevision
        var pendingList: MutableList<PendingRestore>? = null
        for ((identity, ref) in refs) {
            val state = saved[identity] ?: continue
            val list = pendingList ?: ArrayList<PendingRestore>().also { pendingList = it }
            list.add(PendingRestore(identity, ref, ref.token(resources = true), state))
        }
        val pending = pendingList ?: return
        val initialObserver = root.viewTreeObserver
        lateinit var listener: ViewTreeObserver.OnGlobalLayoutListener
        val attachObserver = AttachObserver()
        var canceled = false
        lateinit var cancel: () -> Unit
        cancel = {
            if (!canceled) {
                canceled = true
                if (pendingCancel === cancel) pendingCancel = null
                attachObserver.canceled = true
                attachObserver.listener = null
                root.removeOnAttachStateChangeListener(attachObserver)
                if (initialObserver.isAlive) initialObserver.removeOnGlobalLayoutListener(listener)
                val merged = attachObserver.mergedObserver
                attachObserver.mergedObserver = null
                if (merged != null && merged !== initialObserver && merged.isAlive) {
                    merged.removeOnGlobalLayoutListener(listener)
                }
                val current = root.viewTreeObserver
                if (current !== initialObserver && current !== merged && current.isAlive) {
                    current.removeOnGlobalLayoutListener(listener)
                }
            }
        }
        if (root.isAttachedToWindow) attachObserver.mergedObserver = initialObserver
        listener = ViewTreeObserver.OnGlobalLayoutListener {
            if (closed || interactionRevision != expectedInput) {
                cancel()
                return@OnGlobalLayoutListener
            }
            if (session.state != SessionState.ACTIVE) {
                cancel()
                return@OnGlobalLayoutListener
            }
            if (root.isLaidOut) {
                cancel()
                var appliedIdentities: MutableList<NodeIdentity>? = null
                for (i in pending.indices) {
                    if (closed || interactionRevision != expectedInput || session.state != SessionState.ACTIVE) break
                    val entry = pending[i]
                    if (entry.token.isCurrent()) {
                        val state = entry.state
                        val view = entry.ref.get()
                        view.scrollTo(state.scrollX, state.scrollY)
                        if (closed || interactionRevision != expectedInput || session.state != SessionState.ACTIVE) break
                        if (view is EditText && state.selectionStart != null && state.selectionEnd != null) {
                            val length = view.text?.length ?: 0
                            if (state.selectionStart in 0..length && state.selectionEnd in 0..length) {
                                view.setSelection(state.selectionStart, state.selectionEnd)
                            }
                        }
                        if (closed || interactionRevision != expectedInput || session.state != SessionState.ACTIVE) break
                        if (state.focused) view.requestFocus()
                        val applied = appliedIdentities ?: ArrayList<NodeIdentity>().also { appliedIdentities = it }
                        applied.add(entry.identity)
                    }
                }
                val applied = appliedIdentities
                if (!closed && !applied.isNullOrEmpty()) {
                    if (applied.size == saved.size) {
                        saved = emptyMap()
                    } else {
                        val remaining = LinkedHashMap(saved)
                        for (i in applied.indices) remaining.remove(applied[i])
                        saved = remaining
                    }
                }
            }
        }
        attachObserver.listener = listener
        pendingCancel = cancel
        try {
            root.addOnAttachStateChangeListener(attachObserver)
            initialObserver.addOnGlobalLayoutListener(listener)
            root.requestLayout()
        } catch (failure: Throwable) {
            try {
                cancel()
            } catch (cleanup: Throwable) {
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }

    private class PendingRestore(
        val identity: NodeIdentity,
        val ref: ViewRef<*>,
        val token: BindingToken,
        val state: ViewPresentation,
    )

    private class AttachObserver : View.OnAttachStateChangeListener {
        var mergedObserver: ViewTreeObserver? = null
        var listener: ViewTreeObserver.OnGlobalLayoutListener? = null
        var canceled: Boolean = false

        override fun onViewAttachedToWindow(view: View) {
            if (!canceled) {
                val previous = mergedObserver
                val current = view.viewTreeObserver
                if (previous !== current) {
                    val cb = listener
                    if (cb != null) {
                        if (previous != null && previous.isAlive) {
                            previous.removeOnGlobalLayoutListener(cb)
                        }
                        if (current.isAlive) {
                            // Deduplicate in case Android already merged the floating VTO into current.
                            current.removeOnGlobalLayoutListener(cb)
                            current.addOnGlobalLayoutListener(cb)
                        }
                    }
                    mergedObserver = current
                }
            }
        }

        override fun onViewDetachedFromWindow(view: View) {
            // Capture the still-live window VTO before Android swaps root to a fresh floating VTO.
            if (!canceled) {
                val live = view.viewTreeObserver
                if (live.isAlive) mergedObserver = live
            }
        }
    }

    private fun cancelPending() {
        val active = pendingCancel ?: return
        pendingCancel = null
        active()
    }

    private fun clearOccupiedScratch(observedSize: Int) {
        if (observedSize > occupiedScratchPeak) occupiedScratchPeak = observedSize
        if (occupiedScratchPeak > SCRATCH_SHRINK_THRESHOLD) {
            occupiedScratch = HashSet()
            occupiedScratchPeak = 0
        } else {
            occupiedScratch.clear()
        }
    }

    override fun close() {
        session.assertOwner()
        if (closed) return
        closed = true
        cancelPending()
        refs.clear()
        registeredPaths.clear()
        assignedIds.clear()
        ids.clear()
        occupiedScratch = HashSet()
        occupiedScratchPeak = 0
        saved = emptyMap()
    }

    private companion object {
        private const val SCRATCH_SHRINK_THRESHOLD = 64
    }
}
