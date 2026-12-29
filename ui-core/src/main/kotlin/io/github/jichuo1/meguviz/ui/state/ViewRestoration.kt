// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.state

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.EditText
import io.github.jichuo1.meguviz.ui.UiSession
import io.github.jichuo1.meguviz.ui.ViewRef

data class ViewPresentation(val focused: Boolean, val scrollX: Int, val scrollY: Int, val selectionStart: Int?, val selectionEnd: Int?)

class RestorationSnapshot(ids: Map<NodeIdentity, Int>, presentation: Map<NodeIdentity, ViewPresentation>) {
    val ids = ids.toMap()
    val presentation = presentation.toMap()
    init {
        val seenIds = HashSet<Int>(this.ids.size * 2 + 1)
        val seenPaths = HashSet<String>(this.ids.size * 2 + 1)
        for ((identity, id) in this.ids) {
            require(id in 1..0x00ffffff) { "Stable IDs must be in the generated-ID range" }
            if (!seenIds.add(id)) {
                throw IllegalArgumentException(
                    "Duplicate native ID: ${this.ids.entries.groupBy({ it.value }, { it.key.path }).filterValues { it.size > 1 }} (id -> stable paths). Every stable path needs its own id."
                )
            }
            require(seenPaths.add(identity.path)) { "Duplicate stable path" }
        }
        require(this.presentation.keys.all { it in this.ids })
    }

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

    companion object {
        @Suppress("DEPRECATION")
        fun fromBundle(bundle: Bundle): RestorationSnapshot {
            require(bundle.getInt("schema") == 1) { "Unknown restoration schema" }
            val ids = linkedMapOf<NodeIdentity, Int>()
            val presentation = linkedMapOf<NodeIdentity, ViewPresentation>()
            val nodes = requireNotNull(bundle.getParcelableArrayList<Bundle>("nodes"))
            require(nodes.size <= 10000) { "Restoration node limit exceeded" }
            for (i in 0 until nodes.size) {
                val raw: Any? = nodes[i]
                require(raw is Bundle) { "Invalid restoration node" }
                val node = raw
                val identity = NodeIdentity(requireNotNull(node.getString("path")), requireNotNull(node.getString("component")), node.getInt("componentSchema"))
                require(ids.put(identity, node.getInt("id")) == null) { "Duplicate restoration node" }
                if (node.getBoolean("presentation")) presentation[identity] = ViewPresentation(
                    node.getBoolean("focused"), node.getInt("scrollX"), node.getInt("scrollY"),
                    if (node.containsKey("selectionStart")) node.getInt("selectionStart") else null,
                    if (node.containsKey("selectionEnd")) node.getInt("selectionEnd") else null,
                )
            }
            return RestorationSnapshot(ids, presentation)
        }
    }
}

/** Apply the authoritative model before register/restoreAfterLayout. Text never comes from UI snapshots. */
class ViewRestoration(private val session: UiSession, restored: RestorationSnapshot? = null) : AutoCloseable {
    private val ids = StableIdStore(restored?.ids.orEmpty())
    private val assignedIds = HashMap<NodeIdentity, Int>(restored?.ids.orEmpty())
    private var saved = restored?.presentation.orEmpty()
    private val refs = linkedMapOf<NodeIdentity, ViewRef<*>>()
    private val registeredPaths = HashSet<String>()
    private val occupiedScratch = HashSet<Int>()
    private var interactionRevision = 0L
    private var closed = false
    private val callbacks = mutableListOf<() -> Unit>()
    init { session.onClose { close() } }

    /** Call from the application's input/event controller before recording a new user intent. */
    fun userInteracted() { session.assertOwner(); check(!closed); interactionRevision++; cancelPending() }

    fun register(path: String, ref: ViewRef<*>, root: View) {
        session.assertOwner(); check(!closed)
        val identity = NodeIdentity(path, ref.component.id, ref.component.schema)
        check(path !in registeredPaths) { "Duplicate restore path" }
        val view = ref.get()
        check(view.id == View.NO_ID || assignedIds[identity] == view.id) { "Explicit native ID must be managed by the caller's hierarchy restoration" }
        val occupied = occupiedScratch
        occupied.clear()
        try {
            collectOccupiedIds(root, view, occupied)
            val assigned = ids.idFor(identity, occupied)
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
        } finally {
            occupied.clear()
        }
    }

    private fun collectOccupiedIds(node: View, target: View, occupied: MutableSet<Int>) {
        if (node !== target && node.id != View.NO_ID) occupied.add(node.id)
        if (node is ViewGroup) {
            val count = node.childCount
            for (index in 0 until count) collectOccupiedIds(node.getChildAt(index), target, occupied)
        }
    }

    fun snapshot(): RestorationSnapshot {
        session.assertOwner(); check(!closed)
        return RestorationSnapshot(ids.snapshot(), refs.mapValues { (_, ref) ->
            val view = ref.get()
            val edit = view as? EditText
            ViewPresentation(view.hasFocus(), view.scrollX, view.scrollY, edit?.selectionStart, edit?.selectionEnd)
        })
    }

    fun restoreAfterLayout(root: View) {
        session.assertOwner(); check(!closed); cancelPending()
        val expectedInput = interactionRevision
        val pending = refs.map { (identity, ref) -> Triple(ref, ref.token(resources = true), saved[identity]) }
        val initialObserver = root.viewTreeObserver
        val attachObserver = AttachObserver()
        lateinit var listener: ViewTreeObserver.OnGlobalLayoutListener
        var canceled = false
        val cancel = {
            if (!canceled) {
                canceled = true
                attachObserver.canceled = true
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
            if (root.isLaidOut) {
                cancel()
                for (i in pending.indices) {
                    if (closed || interactionRevision != expectedInput) break
                    val (ref, token, state) = pending[i]
                    if (state != null && token.isCurrent()) {
                        val view = ref.get()
                        view.scrollTo(state.scrollX, state.scrollY)
                        if (closed || interactionRevision != expectedInput) break
                        if (view is EditText && state.selectionStart != null && state.selectionEnd != null) {
                            val length = view.text?.length ?: 0
                            if (state.selectionStart in 0..length && state.selectionEnd in 0..length) {
                                view.setSelection(state.selectionStart, state.selectionEnd)
                            }
                        }
                        if (closed || interactionRevision != expectedInput) break
                        if (state.focused) view.requestFocus()
                    }
                }
                saved = emptyMap()
            }
        }
        callbacks += cancel
        root.addOnAttachStateChangeListener(attachObserver)
        initialObserver.addOnGlobalLayoutListener(listener)
        root.requestLayout()
    }

    private class AttachObserver : View.OnAttachStateChangeListener {
        var mergedObserver: ViewTreeObserver? = null
        var canceled: Boolean = false

        override fun onViewAttachedToWindow(view: View) {
            if (!canceled) mergedObserver = view.viewTreeObserver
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
        if (callbacks.isEmpty()) return
        val active = callbacks.toList()
        callbacks.clear()
        for (i in active.indices) active[i]()
    }

    override fun close() {
        session.assertOwner()
        if (closed) return
        closed = true; cancelPending(); refs.clear(); registeredPaths.clear(); saved = emptyMap()
    }
}
