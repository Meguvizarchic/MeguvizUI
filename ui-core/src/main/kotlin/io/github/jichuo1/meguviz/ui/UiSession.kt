// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui

import android.os.Handler
import android.os.Looper
import android.util.LongSparseArray
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import io.github.jichuo1.meguviz.ui.scheduler.ChoreographerFrameDriver
import io.github.jichuo1.meguviz.ui.scheduler.OwnerThreadDispatcher
import io.github.jichuo1.meguviz.ui.scheduler.RejectionReason
import io.github.jichuo1.meguviz.ui.scheduler.SchedulerState
import io.github.jichuo1.meguviz.ui.scheduler.SubmitResult
import io.github.jichuo1.meguviz.ui.scheduler.UiFrameDriver
import io.github.jichuo1.meguviz.ui.scheduler.UiScheduler
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Lifecycle state of a [UiSession]. */
enum class SessionState { ACTIVE, DETACHED, DISPOSED }

/** Receipt returned by [UiSession.requestClose]; [completed] turns true once owner cleanup finishes. */
class CloseRequest internal constructor() {
    @Volatile var completed: Boolean = false; internal set
    @Volatile var failure: Throwable? = null; internal set
}

private object SessionSupport {
    const val CLICK_PROPERTY_ID = "event:click"
    const val MAX_SUPPRESSED = 8
    val REJECTED_CLOSED = SubmitResult.Rejected(RejectionReason.CLOSED)

    @Suppress("DEPRECATION")
    fun isFatal(error: Throwable): Boolean =
        error is VirtualMachineError || error is ThreadDeath || error is LinkageError

    fun postClose(dispatcher: OwnerThreadDispatcher, receipt: CloseRequest, onClose: () -> Unit) {
        val posted = try {
            dispatcher.post {
                try {
                    onClose()
                } catch (t: Throwable) {
                    if (isFatal(t)) throw t
                    /* non-fatal failure is retained in the receipt */
                }
            }
        } catch (t: Throwable) {
            if (!receipt.completed && receipt.failure == null) {
                receipt.failure = t
            }
            if (isFatal(t)) throw t
            return
        }
        if (!posted && !receipt.completed && receipt.failure == null) {
            receipt.failure = IllegalStateException("Owner looper rejected close")
        }
    }
}

private object MainLooperCache {
    @Volatile private var cachedLooper: Looper? = null
    @Volatile private var cachedDispatcher: OwnerThreadDispatcher? = null

    fun resolveDispatcher(provided: OwnerThreadDispatcher?): OwnerThreadDispatcher {
        if (provided != null) return provided
        return dispatcherFor(Looper.getMainLooper())
    }

    fun dispatcherFor(looper: Looper): OwnerThreadDispatcher {
        if (cachedLooper === looper) {
            cachedDispatcher?.let { return it }
        }
        return synchronized(this) {
            if (cachedLooper === looper) {
                cachedDispatcher?.let { return@synchronized it }
            }
            val handler = Handler(looper)
            val fresh = OwnerThreadDispatcher { runnable -> handler.post(runnable) }
            cachedLooper = looper
            cachedDispatcher = fresh
            fresh
        }
    }
}

/** Compact primitive Long list preserving child insertion order without boxing. */
private class LongList(initial: Long) {
    private var values: LongArray = LongArray(4)
    var size: Int = 1
        private set

    init {
        values[0] = initial
    }

    operator fun get(index: Int): Long = values[index]

    fun add(id: Long) {
        val current = size
        if (current == values.size) values = values.copyOf(current shl 1)
        values[current] = id
        size = current + 1
    }

    fun remove(id: Long): Boolean {
        for (i in 0 until size) {
            if (values[i] == id) {
                val last = size - 1
                if (i < last) System.arraycopy(values, i + 1, values, i, last - i)
                size = last
                return true
            }
        }
        return false
    }

    fun isEmpty(): Boolean = size == 0
}

/** One owner thread, one immutable frame driver, no global View or Context registry. */
class UiSession private constructor(
    environment: CreationEnvironment,
    driver: UiFrameDriver,
    /**
     * The main Looper's thread. A thread has at most one Looper and the main Looper never changes,
     * so comparing threads is the same test as comparing `Looper.myLooper()` with the main Looper,
     * without the thread-local lookup and the synchronized `Looper.getMainLooper()` per check.
     */
    private val ownerThread: Thread,
    private val ownerDispatcher: OwnerThreadDispatcher,
) : AutoCloseable {
    /**
     * Three-argument constructor allowing an Android bridge (such as `AndroidUiBinding`) to reuse
     * its existing [ownerDispatcher] directly for both [scheduler] and off-thread [requestClose],
     * avoiding a duplicate main-looper [Handler] hop. Passing `null` falls back to the shared
     * main-looper dispatcher.
     */
    constructor(
        environment: CreationEnvironment,
        driver: UiFrameDriver,
        ownerDispatcher: OwnerThreadDispatcher?,
    ) : this(
        environment,
        driver,
        Looper.getMainLooper().thread,
        MainLooperCache.resolveDispatcher(ownerDispatcher),
    )

    /**
     * Pre-1.2 two-argument constructor (with default [driver]), kept so binaries compiled against
     * 1.0.0/1.2.0 continue linking against both `(CreationEnvironment, UiFrameDriver)` and its
     * synthetic `(CreationEnvironment, UiFrameDriver, int, DefaultConstructorMarker)` overload.
     */
    constructor(
        environment: CreationEnvironment,
        driver: UiFrameDriver = ChoreographerFrameDriver(),
    ) : this(environment, driver, null)

    private var environmentValue: CreationEnvironment? = environment
    val environment: CreationEnvironment get() { assertOwner(); return checkNotNull(environmentValue) { "Session disposed: this UiSession is closed (close() was called, for example because its Activity was destroyed), so its creation environment is gone. Create a new session for the new Activity instead of reusing this one." } }
    private val closeRequested = AtomicBoolean(false)
    private val closeReceipt = CloseRequest()
    private val attachDomain = EpochDomain()
    private val themeDomain = EpochDomain()
    private val resourceDomain = EpochDomain()
    private val shared = Shared(this, closeRequested, attachDomain, themeDomain, resourceDomain, environment.resourceAuthority)
    private var nextIdentity = 1L
    private var releaseDepth = 0
    /**
     * Greater than zero while a rebind/release batch is running, so per-binding closes skip their
     * own `discardInvalid()` and the batch scans the pending queues once. Releasing a subtree of B
     * bindings costs one scan instead of B+1.
     */
    private var discardBatch = 0

    /** Runs [block] with the per-binding discard scan suppressed; the batch scans once itself. */
    private fun <T> batchedDiscard(block: () -> T): T {
        discardBatch++
        try { return block() } finally { discardBatch-- }
    }

    /**
     * [PropertyBinding.close] discards its queued work here. Inside a rebind/release batch the
     * batch performs the single scan, so closing many bindings does not rescan the queues per
     * binding.
     */
    internal fun discardForBindingClose() {
        if (discardBatch > 0) return
        scheduler.discardInvalid()
    }

    /**
     * Keyed by the primitive identity, so a lookup does not box it. Identities only grow, which
     * makes key order the registration order that [close] walks backwards.
     */
    private val nodes = LongSparseArray<Node>()
    // Store raw String values instead of ViewKey to avoid boxing the value class into HashSet.
    private val parentKeys = IdentityHashMap<ViewGroup, HashSet<String>>()
    // Map View -> Node directly instead of boxing Long identities.
    private val views = IdentityHashMap<View, Node>()
    // Keyed by the parent View (not its identity) so children attached to a parent that is
    // borrowed/transferred into the session later are still found when that parent is released.
    private val children = IdentityHashMap<View, LongList>()
    // Lazily allocated O(1) duplicate checker for unparented borrowed roots.
    private var rootKeys: HashSet<String>? = null
    private val sessionCleanup = mutableListOf<() -> Unit>()
    private class SessionListenerEntry(val action: () -> Unit, var active: Boolean = true)
    private var detachListeners: MutableList<SessionListenerEntry>? = null
    private var reattachListeners: MutableList<SessionListenerEntry>? = null
    private var resourceListeners: MutableList<SessionListenerEntry>? = null

    private class CleanupEntry(
        var chain: CleanupChain?,
        val action: () -> Unit,
    ) {
        var prev: CleanupEntry? = null
        var next: CleanupEntry? = null
        var unlinked: Boolean = false

        fun unlink() {
            unlinked = true
            val owner = chain ?: return
            chain = null
            val p = prev
            val n = next
            if (p != null) p.next = n else owner.head = n
            if (n != null) n.prev = p else owner.tail = p
            prev = null
            next = null
        }
    }

    private class CleanupChain {
        var head: CleanupEntry? = null
        var tail: CleanupEntry? = null

        fun add(action: () -> Unit): CleanupEntry {
            val entry = CleanupEntry(this, action)
            val currentTail = tail
            entry.prev = currentTail
            if (currentTail != null) currentTail.next = entry else head = entry
            tail = entry
            return entry
        }

        fun drain(): List<Throwable>? {
            val start = tail ?: return null
            head = null
            tail = null
            // Pass 1: detach every entry's owner pointer BEFORE invoking any callback so that a
            // callback calling another entry's unlink() (e.g. LumenUiBridge / PrecomputedTextBinding
            // closing its reserveProperties lease during onRelease) marks it unlinked without
            // mutating prev/next pointers or writing back into this chain's tail.
            var mark: CleanupEntry? = start
            while (mark != null) {
                mark.chain = null
                mark = mark.prev
            }
            // Pass 2: execute LIFO while skipping entries unlinked during earlier callbacks.
            var failures: MutableList<Throwable>? = null
            var cur: CleanupEntry? = start
            while (cur != null) {
                val prev = cur.prev
                cur.prev = null
                cur.next = null
                if (!cur.unlinked) {
                    cur.unlinked = true
                    try {
                        cur.action()
                    } catch (t: Throwable) {
                        val list = failures ?: mutableListOf<Throwable>().also { failures = it }
                        list.add(t)
                    }
                }
                cur = prev
            }
            return failures
        }
    }

    private class Node(
        val view: View,
        val key: ViewKey,
        val component: ComponentType<*>,
        val parent: ViewGroup?,
        val ownership: NativeOwnership,
    ) {
        private var bindingDomain: EpochDomain? = null
        /** Last token per kind, reused by [token] while a new capture would be identical. */
        var plainToken: BindingToken? = null
        var resourceToken: BindingToken? = null
        // Inline single property before upgrading to HashSet; most bound views own <= 1 property.
        private var singleProperty: String? = null
        private var extraProperties: HashSet<String>? = null
        var cleanup: CleanupChain? = null

        fun bindingDomainOrNull(): EpochDomain? = bindingDomain

        fun bindingDomainOrCreate(): EpochDomain =
            bindingDomain ?: EpochDomain().also { bindingDomain = it }

        fun advanceBindingIfAllocated() {
            bindingDomain?.advance()
            plainToken = null
            resourceToken = null
        }

        fun hasProperty(id: String): Boolean =
            singleProperty == id || extraProperties?.contains(id) == true

        fun addProperty(id: String): Boolean {
            if (singleProperty == null && extraProperties == null) {
                singleProperty = id
                return true
            }
            if (singleProperty == id) return false
            val set = extraProperties ?: HashSet<String>(4).also {
                singleProperty?.let(it::add)
                singleProperty = null
                extraProperties = it
            }
            return set.add(id)
        }

        fun removeProperty(id: String) {
            if (singleProperty == id) {
                singleProperty = null
            } else {
                extraProperties?.remove(id)
            }
        }

        fun clearProperties() {
            singleProperty = null
            extraProperties?.clear()
        }

        fun addCleanup(action: () -> Unit): CleanupEntry {
            val chain = cleanup ?: CleanupChain().also { cleanup = it }
            return chain.add(action)
        }
    }

    /**
     * What every capture of this session reads. One shared object keeps a capture the size of the
     * closure it replaces, and neither class reaches into the session's private state.
     * [authority] is cleared with the creation environment when the session closes.
     */
    private class Shared(
        val session: UiSession,
        val closeRequested: AtomicBoolean,
        val attach: EpochDomain,
        val theme: EpochDomain,
        val resource: EpochDomain,
        var authority: ResourceAuthority?,
    )

    /**
     * One capture of everything a [BindingToken] depends on, and its validity function. [theme] and
     * [localResource] are null for a capture that does not cover resources.
     *
     * It holds the node's epoch domain rather than the node, so a token kept after release does not
     * keep the released View reachable. The node leaves [nodes] and its domain advances in the same
     * step ([releaseNode]) and identities are never reused, so comparing against the domain gives
     * the same answer as looking the node up again.
     */
    private class Capture(
        private val shared: Shared,
        private val domain: EpochDomain,
        val binding: EpochToken,
        val attach: EpochToken,
        val theme: EpochToken?,
        val localResource: EpochToken?,
        val upstream: Any?,
    ) : () -> Boolean {
        override fun invoke(): Boolean {
            val session = shared.session
            session.assertOwner()
            return session.state == SessionState.ACTIVE && !shared.closeRequested.get() &&
                domain.token() === binding && shared.attach.token() === attach &&
                (theme == null || (shared.theme.token() === theme &&
                    if (upstream != null) shared.authority?.isCurrent?.invoke(upstream) == true else shared.resource.token() === localResource))
        }
    }

    var state = SessionState.ACTIVE; private set
    /** Reuses the caller-supplied owner dispatcher when present, or the shared main-looper dispatcher. */
    val scheduler = UiScheduler(driver, ::assertOwner, dispatcher = ownerDispatcher)

    init { assertOwner() }

    /** Verifies the caller is on the session's owner (main) thread; throws [IllegalStateException] otherwise. */
    fun assertOwner() {
        check(Thread.currentThread() === ownerThread) {
            "UI operation requires the main thread (current=${Thread.currentThread().name}, owner=${ownerThread.name})"
        }
    }
    private fun requireActive() {
        assertOwner()
        check(state == SessionState.ACTIVE && !closeRequested.get() && scheduler.state == SchedulerState.ACTIVE) {
            "Session is not active (state=$state, closeRequested=${closeRequested.get()}, schedulerState=${scheduler.state}, thread=${Thread.currentThread().name})"
        }
    }

    /**
     * Creates, configures, attaches, and registers a managed View under [parent] with sibling [key].
     *
     * Reserves [key] before construction and verifies after [configure] that the session is still
     * active and the View was neither parented prematurely nor already managed. Rolls back key
     * reservation and detaches on failure. Main thread only.
     */
    fun <P : ViewGroup, LP : ViewGroup.LayoutParams, V : View> mount(
        parent: P, policy: ParentPolicy<P, LP>, key: ViewKey, component: ComponentType<V>,
        params: LP, factory: ViewFactory<V>, configure: V.() -> Unit = {},
    ): ViewRef<V> {
        requireActive()
        reserve(parent, key)
        var view: V? = null
        var acquired = false
        try {
            view = factory.create(environment)
            require(component.viewClass.isInstance(view)) { "Factory type differs from component" }
            check(view.parent == null) { "Factory returned an already parented View" }
            check(!views.containsKey(view)) { "View already managed: this exact View instance (${view.javaClass.name}) is already mounted or borrowed by this session. Mount a View once; release its ref first with session.release(ref), or use a separate View." }
            acquired = true
            view.configure()
            requireActive()
            check(view.parent == null) { "Configure attached View to a parent before mount" }
            check(!views.containsKey(view)) { "View already managed: this exact View instance (${view.javaClass.name}) is already mounted or borrowed by this session. Mount a View once; release its ref first with session.release(ref), or use a separate View." }
            policy.attach(parent, view, params)
            return register(view, parent, key, component, NativeOwnership.CREATED)
        } catch (failure: Throwable) {
            if (acquired && view != null && view.parent === parent) parent.removeView(view)
            unreserve(parent, key)
            throw failure
        }
    }

    /**
     * Registers an existing caller-owned [view] under [key] with [NativeOwnership.BORROWED].
     *
     * Releasing or closing the session cleans up attached bindings/listeners without removing the
     * borrowed View from its parent hierarchy. Main thread only.
     */
    fun <V : View> borrow(view: V, key: ViewKey, component: ComponentType<V>): ViewRef<V> {
        requireActive()
        check(!views.containsKey(view)) { "View already managed: this exact View instance (${view.javaClass.name}) is already mounted or borrowed by this session. Mount a View once; release its ref first with session.release(ref), or use a separate View." }
        require(component.viewClass.isInstance(view)) {
            "Borrowed view type ${view.javaClass.name} does not match component '${component.id}' (${component.viewClass.name})"
        }
        val parent = view.parent as? ViewGroup
        if (parent != null) {
            reserve(parent, key)
        } else {
            val roots = rootKeys ?: HashSet<String>().also { rootKeys = it }
            check(roots.add(key.value)) { "Duplicate root key: $key" }
        }
        return try {
            register(view, parent, key, component, NativeOwnership.BORROWED)
        } catch (failure: Throwable) {
            if (parent != null) unreserve(parent, key) else rootKeys?.remove(key.value)
            throw failure
        }
    }

    /**
     * Attaches a detached [view] into [parent] under [key] with [NativeOwnership.TRANSFERRED].
     *
     * The caller must explicitly detach [view] from any previous parent first. Main thread only.
     */
    fun <P : ViewGroup, LP : ViewGroup.LayoutParams, V : View> transfer(
        view: V, parent: P, policy: ParentPolicy<P, LP>, params: LP, key: ViewKey, component: ComponentType<V>,
    ): ViewRef<V> {
        requireActive()
        require(view.parent == null) { "Explicitly detach before transferring; UI never steals an external child" }
        require(component.viewClass.isInstance(view)) {
            "Transferred view type ${view.javaClass.name} does not match component '${component.id}' (${component.viewClass.name})"
        }
        check(!views.containsKey(view)) {
            "View already managed: this exact View instance (${view.javaClass.name}) for key='${key.value}' (state=$state, thread=${Thread.currentThread().name})"
        }
        reserve(parent, key)
        try {
            policy.attach(parent, view, params)
            return register(view, parent, key, component, NativeOwnership.TRANSFERRED)
        } catch (failure: Throwable) {
            if (view.parent === parent) parent.removeView(view)
            unreserve(parent, key)
            throw failure
        }
    }

    /** Uses the caller's inflater/Factory2 and real parent. Managed merge roots are rejected. */
    fun inflate(inflater: LayoutInflater, resource: Int, parent: ViewGroup, key: ViewKey): ViewRef<View> {
        requireActive()
        reserve(parent, key)
        var view: View? = null
        var acquired = false
        try {
            inflater.context.resources.getLayout(resource).use { parser ->
                while (parser.eventType != org.xmlpull.v1.XmlPullParser.START_TAG && parser.eventType != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) parser.next()
                require(parser.name != "merge") { "Managed <merge> requires an explicit ownership protocol" }
            }
            view = inflater.inflate(resource, parent, false)
            check(view.parent == null && !views.containsKey(view)) { "Inflater returned an already owned View" }
            acquired = true
            requireActive()
            parent.addView(view)
            return register(view, parent, key, ComponentType("xml:$resource", View::class.java), NativeOwnership.CREATED)
        } catch (failure: Throwable) {
            if (acquired && view != null && view.parent === parent) parent.removeView(view)
            unreserve(parent, key)
            throw failure
        }
    }

    private fun reserve(parent: ViewGroup, key: ViewKey) {
        val set = parentKeys[parent] ?: HashSet<String>(4).also { parentKeys[parent] = it }
        check(set.add(key.value)) { "Duplicate key in parent: ${key.value}" }
    }

    private fun unreserve(parent: ViewGroup, key: ViewKey) {
        parentKeys[parent]?.let {
            it.remove(key.value)
            if (it.isEmpty()) parentKeys.remove(parent)
        }
    }

    private fun addChild(parent: ViewGroup, identity: Long) {
        val list = children[parent]
        if (list == null) children[parent] = LongList(identity) else list.add(identity)
    }

    private fun removeChild(parent: ViewGroup, identity: Long) {
        val list = children[parent] ?: return
        list.remove(identity)
        if (list.isEmpty()) children.remove(parent)
    }

    private fun <V : View> register(view: V, parent: ViewGroup?, key: ViewKey, component: ComponentType<V>, ownership: NativeOwnership): ViewRef<V> {
        requireActive()
        check(nextIdentity != Long.MAX_VALUE) { "Session node identities exhausted; create a new session" }
        val identity = nextIdentity++
        val node = Node(view, key, component, parent, ownership)
        nodes.put(identity, node)
        views[view] = node
        if (parent != null) addChild(parent, identity)
        return ViewRef(this, identity, key, component)
    }

    /** The owner, session, disposal and release checks every reference use starts with; one lookup. */
    private fun nodeOf(ref: ViewRef<*>): Node {
        assertOwner()
        check(ref.session === this) {
            "ViewRef belongs to a different UiSession (key='${ref.key.value}', identity=${ref.identity}, state=$state, thread=${Thread.currentThread().name})"
        }
        check(state != SessionState.DISPOSED) {
            "Session is disposed (key='${ref.key.value}', identity=${ref.identity}, thread=${Thread.currentThread().name})"
        }
        return checkNotNull(nodes[ref.identity]) {
            "View reference released (key='${ref.key.value}', identity=${ref.identity}, state=$state, thread=${Thread.currentThread().name})"
        }
    }

    internal fun <V : View> resolve(ref: ViewRef<V>): V =
        requireNotNull(ref.component.viewClass.cast(nodeOf(ref).view)) {
            "Resolved view is null for key='${ref.key.value}' (${ref.component.viewClass.name})"
        }

    /**
     * Captures the current binding, attach, theme and resource identity of [ref].
     *
     * Every call still reads each of them, and still asks the upstream authority for its token.
     * When all of them are the very objects the node's previous token holds, a new token would be
     * indistinguishable from it, so that one is returned instead of allocating another. Epoch
     * tokens are cached per domain until it advances; an upstream authority takes part only if it
     * returns the same token object while nothing changed, and one that returns a new object per
     * call gets a new token per call as before.
     */
    fun <V : View> token(ref: ViewRef<V>, resources: Boolean = false): BindingToken {
        val node = nodeOf(ref)
        val domain = node.bindingDomainOrCreate()
        val binding = domain.token()
        val attach = attachDomain.token()
        val theme = if (resources) themeDomain.token() else null
        val localResource = if (resources) resourceDomain.token() else null
        val upstream = if (resources) environment.resourceAuthority?.capture?.invoke() else null
        val previous = if (resources) node.resourceToken else node.plainToken
        if (previous != null) {
            val captured = previous.current as Capture
            if (captured.binding === binding && captured.attach === attach && captured.theme === theme &&
                captured.localResource === localResource && captured.upstream === upstream
            ) return previous
        }
        val token = BindingToken(Capture(shared, domain, binding, attach, theme, localResource, upstream))
        if (resources) node.resourceToken = token else node.plainToken = token
        return token
    }

    /**
     * Claims [property] exclusively for [ref] and returns a reusable [PropertyBinding].
     *
     * Bind once and reuse across frames; coalescible specs automatically take the zero-closure
     * scheduler path. Automatically closes on [rebind], [release], or [close]. Main thread only.
     */
    fun <V : View, T> bind(ref: ViewRef<V>, property: PropertySpec<V, T>): PropertyBinding<V, T> {
        requireActive()
        val node = nodeOf(ref)
        check(node.addProperty(property.id)) {
            "Property already owned: '${property.id}' on key='${node.key.value}' (state=$state, thread=${Thread.currentThread().name})"
        }
        var cleanupEntry: CleanupEntry? = null
        val binding = PropertyBinding(ref, property) {
            val entry = cleanupEntry
            cleanupEntry = null
            entry?.unlink()
            nodes[ref.identity]?.removeProperty(property.id)
        }
        cleanupEntry = node.addCleanup { binding.close() }
        return binding
    }

    /** Reserve properties controlled by Lumen/animations before installing UI bindings. */
    fun <V : View> reserveProperties(ref: ViewRef<V>, ids: Set<String>): AutoCloseable {
        requireActive()
        val node = nodeOf(ref)
        val size = ids.size
        if (size == 0) {
            var closed = false
            var cleanupEntry: CleanupEntry? = null
            val release = {
                assertOwner()
                if (!closed) {
                    closed = true
                    val entry = cleanupEntry
                    cleanupEntry = null
                    entry?.unlink()
                }
                Unit
            }
            cleanupEntry = node.addCleanup(release)
            return AutoCloseable(release)
        }
        if (size == 1) {
            val singleId = java.util.Objects.requireNonNull(ids.iterator().next(), "Property id must not be null")
            require(singleId.isNotBlank()) { "Property id must not be blank (key='${node.key.value}')" }
            check(!node.hasProperty(singleId)) {
                "Conflicting visual property owner for '$singleId' on key='${node.key.value}' (state=$state, thread=${Thread.currentThread().name})"
            }
            node.addProperty(singleId)
            var closed = false
            var cleanupEntry: CleanupEntry? = null
            val release = {
                assertOwner()
                if (!closed) {
                    closed = true
                    val entry = cleanupEntry
                    cleanupEntry = null
                    entry?.unlink()
                    nodes[ref.identity]?.removeProperty(singleId)
                }
                Unit
            }
            cleanupEntry = node.addCleanup(release)
            return AutoCloseable(release)
        }
        val snapshot = HashSet<String>(size * 2)
        for (raw in ids) {
            val id = java.util.Objects.requireNonNull(raw, "Property id must not be null")
            require(id.isNotBlank()) { "Property id must not be blank (key='${node.key.value}')" }
            snapshot.add(id)
        }
        for (id in snapshot) {
            check(!node.hasProperty(id)) {
                "Conflicting visual property owner for '$id' on key='${node.key.value}' (state=$state, thread=${Thread.currentThread().name})"
            }
        }
        for (id in snapshot) node.addProperty(id)
        var closed = false
        var cleanupEntry: CleanupEntry? = null
        val release = {
            assertOwner()
            if (!closed) {
                closed = true
                val entry = cleanupEntry
                cleanupEntry = null
                entry?.unlink()
                val current = nodes[ref.identity]
                if (current != null) {
                    for (id in snapshot) current.removeProperty(id)
                }
            }
            Unit
        }
        cleanupEntry = node.addCleanup(release)
        return AutoCloseable(release)
    }

    /**
     * Registers a cleanup callback run in reverse registration order when [ref] is rebound,
     * released, or when this session closes. Capture the native View directly rather than calling
     * `ref.get()` inside [cleanup]. Main thread only.
     */
    fun <V : View> onRelease(ref: ViewRef<V>, cleanup: () -> Unit) {
        requireActive()
        nodeOf(ref).addCleanup(cleanup)
    }

    /**
     * Registers a cancellable cleanup callback run in reverse registration order when [ref] is
     * rebound, released, or when this session closes. Calling the returned [AutoCloseable]
     * unlinks the entry immediately so repeated open/close cycles do not accumulate dead entries.
     * Capture the native View directly rather than calling `ref.get()` inside [cleanup].
     * Main thread only.
     */
    fun <V : View> onReleaseHandle(ref: ViewRef<V>, cleanup: () -> Unit): AutoCloseable {
        requireActive()
        var cleanupEntry: CleanupEntry? = nodeOf(ref).addCleanup(cleanup)
        return AutoCloseable {
            assertOwner()
            val entry = cleanupEntry ?: return@AutoCloseable
            cleanupEntry = null
            entry.unlink()
        }
    }

    /** Registers a session-scoped cleanup callback invoked during [close]. Main thread only. */
    fun onClose(cleanup: () -> Unit) { requireActive(); sessionCleanup += cleanup }

    /**
     * Subscribes [listener] to run during [detach] after transitioning to [SessionState.DETACHED]
     * and before [scheduler] is paused. Returns an idempotent [AutoCloseable] to unsubscribe.
     * Main thread only; cleared automatically on [close].
     */
    fun onDetach(listener: () -> Unit): AutoCloseable {
        requireActive()
        val list = detachListeners ?: mutableListOf<SessionListenerEntry>().also { detachListeners = it }
        val entry = SessionListenerEntry(listener)
        list.add(entry)
        return AutoCloseable {
            assertOwner()
            if (entry.active) {
                entry.active = false
                detachListeners?.remove(entry)
            }
        }
    }

    /**
     * Subscribes [listener] to run during [reattach] after transitioning back to
     * [SessionState.ACTIVE] and advancing the attach epoch. Returns an idempotent [AutoCloseable]
     * to unsubscribe. Main thread only; cleared automatically on [close].
     */
    fun onReattach(listener: () -> Unit): AutoCloseable {
        requireActive()
        val list = reattachListeners ?: mutableListOf<SessionListenerEntry>().also { reattachListeners = it }
        val entry = SessionListenerEntry(listener)
        list.add(entry)
        return AutoCloseable {
            assertOwner()
            if (entry.active) {
                entry.active = false
                reattachListeners?.remove(entry)
            }
        }
    }

    /**
     * Subscribes [listener] to run during [invalidateResources] after the local resource epoch
     * advances. Returns an idempotent [AutoCloseable] to unsubscribe.
     * Main thread only; cleared automatically on [close].
     */
    fun onResourcesChanged(listener: () -> Unit): AutoCloseable {
        requireActive()
        val list = resourceListeners ?: mutableListOf<SessionListenerEntry>().also { resourceListeners = it }
        val entry = SessionListenerEntry(listener)
        list.add(entry)
        return AutoCloseable {
            assertOwner()
            if (entry.active) {
                entry.active = false
                resourceListeners?.remove(entry)
            }
        }
    }

    /** Caller explicitly grants this listener slot. Externally replaced listeners must revoke first. */
    fun <V : View> click(ref: ViewRef<V>, action: (V) -> Unit): AutoCloseable {
        requireActive()
        val node = nodeOf(ref)
        val resolvedView = requireNotNull(ref.component.viewClass.cast(node.view)) {
            "Click target view is null for key='${ref.key.value}' (${ref.component.viewClass.name})"
        }
        check(node.addProperty(SessionSupport.CLICK_PROPERTY_ID)) {
            "Conflicting visual property owner for '${SessionSupport.CLICK_PROPERTY_ID}' on key='${node.key.value}' (state=$state, thread=${Thread.currentThread().name})"
        }
        val binding = node.bindingDomainOrCreate().token()
        var view: V? = resolvedView
        var closed = false
        var cleanupEntry: CleanupEntry? = null
        val release = {
            assertOwner()
            if (!closed) {
                closed = true
                val entry = cleanupEntry
                cleanupEntry = null
                entry?.unlink()
                val target = view
                view = null
                try {
                    target?.setOnClickListener(null)
                } finally {
                    nodes[ref.identity]?.removeProperty(SessionSupport.CLICK_PROPERTY_ID)
                }
            }
            Unit
        }
        try {
            resolvedView.setOnClickListener {
                if (!closed && state == SessionState.ACTIVE && !closeRequested.get() &&
                    nodes[ref.identity]?.bindingDomainOrNull()?.token() === binding
                ) {
                    action(ref.get())
                }
            }
            cleanupEntry = node.addCleanup(release)
        } catch (failure: Throwable) {
            node.removeProperty(SessionSupport.CLICK_PROPERTY_ID)
            throw failure
        }
        return AutoCloseable(release)
    }

    /**
     * Advances [ref]'s binding epoch, runs registered node cleanups (via re-entry-safe cleanup
     * chain without wiping newly rebound properties), and sweeps invalidated queued work once.
     */
    fun rebind(ref: ViewRef<*>) {
        requireActive()
        val node = nodeOf(ref)
        node.advanceBindingIfAllocated()
        var failures: MutableList<Throwable>? = null
        fun record(t: Throwable) {
            val list = failures ?: mutableListOf<Throwable>().also { failures = it }
            list.add(t)
        }
        try {
            batchedDiscard { runNodeCleanup(node) }
        } catch (t: Throwable) {
            record(t)
        }
        // Only wipe residual properties when cleanup did not reentrantly install new bindings on this node.
        if (node.cleanup?.head == null) {
            node.clearProperties()
        }
        try {
            scheduler.discardInvalid()
        } catch (t: Throwable) {
            record(t)
        }
        failures?.let(::throwCombined)
    }

    /** Moves the session to [SessionState.DETACHED], advances attach epoch, notifies [onDetach] listeners, and pauses [scheduler]. */
    fun detach() {
        assertOwner()
        check(state != SessionState.DISPOSED) {
            "Cannot detach a disposed session (thread=${Thread.currentThread().name})"
        }
        if (state == SessionState.DETACHED) return
        state = SessionState.DETACHED
        attachDomain.advance()
        val detachedAttach = attachDomain.token()
        var failures: MutableList<Throwable>? = null
        fun record(t: Throwable) {
            val list = failures ?: mutableListOf<Throwable>().also { failures = it }
            list.add(t)
        }
        try {
            notifyListeners(detachListeners)
        } catch (t: Throwable) {
            record(t)
        } finally {
            // Skip pausing if a listener reentrantly reattached, re-detached, or closed this session.
            if (state == SessionState.DETACHED && attachDomain.token() === detachedAttach) {
                try {
                    scheduler.pause()
                } catch (t: Throwable) {
                    record(t)
                }
            }
        }
        failures?.let(::throwCombined)
    }

    /**
     * Pauses frame delivery for a transient stop without detaching, clearing pending work, or
     * advancing the attach epoch. Safe when already detached, closing, disposed, or non-active.
     * Returns `true` only if this call transitioned an active scheduler into [SchedulerState.PAUSED].
     * Main thread only.
     */
    fun pauseForStop(): Boolean {
        assertOwner()
        if (state != SessionState.ACTIVE || closeRequested.get()) return false
        if (scheduler.state != SchedulerState.ACTIVE) return false
        scheduler.pause(clearPending = false)
        return scheduler.state == SchedulerState.PAUSED
    }

    /**
     * Resumes a scheduler previously paused by [pauseForStop] without advancing the attach epoch.
     * Does nothing if the session is closing, detached, disposed, or no longer paused.
     * Returns `true` only if this call transitioned a paused scheduler back to [SchedulerState.ACTIVE].
     * Main thread only.
     */
    fun resumeFromStop(): Boolean {
        assertOwner()
        if (state != SessionState.ACTIVE || closeRequested.get()) return false
        if (scheduler.state != SchedulerState.PAUSED) return false
        scheduler.resume()
        return scheduler.state == SchedulerState.ACTIVE
    }

    /**
     * Returns a [SessionState.DETACHED] session to [SessionState.ACTIVE] and advances attach epoch.
     *
     * Resumes a `PAUSED` scheduler or accepts one already explicitly recovered to `ACTIVE`; an
     * unrecovered `FAULTED` scheduler or a session with [requestClose] pending is refused.
     * Main thread only.
     */
    fun reattach() {
        assertOwner()
        check(state == SessionState.DETACHED) {
            "Cannot reattach session in state=$state (closeRequested=${closeRequested.get()}, thread=${Thread.currentThread().name})"
        }
        check(!closeRequested.get()) {
            "Session close has been requested; cannot reattach (state=$state, thread=${Thread.currentThread().name})"
        }
        if (scheduler.state == SchedulerState.PAUSED) {
            scheduler.resume()
        } else {
            // Allow reattach after a scheduler that was FAULTED before detach has been explicitly recovered.
            check(scheduler.state == SchedulerState.ACTIVE) {
                "Only a paused or recovered active scheduler can reattach (schedulerState=${scheduler.state}, sessionState=$state, thread=${Thread.currentThread().name})"
            }
        }
        check(!closeRequested.get() && state == SessionState.DETACHED && scheduler.state == SchedulerState.ACTIVE) {
            "Session closed, changed state, or scheduler did not remain active during reattach (state=$state, schedulerState=${scheduler.state}, closeRequested=${closeRequested.get()}, thread=${Thread.currentThread().name})"
        }
        attachDomain.advance()
        state = SessionState.ACTIVE
        notifyListeners(reattachListeners, stopIfNotActive = true)
    }

    /** Advances the session's local theme epoch and notifies [onResourcesChanged] listeners. Main thread only. */
    fun invalidateTheme() {
        requireActive()
        themeDomain.advance()
        notifyListeners(resourceListeners)
    }

    /**
     * Advances the local resource epoch and notifies [onResourcesChanged] listeners. Throws when an
     * upstream [CreationEnvironment.resourceAuthority] is installed; invalidate the upstream
     * authority instead. Main thread only.
     */
    fun invalidateResources() {
        requireActive()
        check(environment.resourceAuthority == null) { "Invalidate the upstream resource authority" }
        resourceDomain.advance()
        notifyListeners(resourceListeners)
    }

    /**
     * Recursively releases [ref] and its managed subtree, runs all node cleanups in reverse order,
     * sweeps invalidated scheduler work once, and detaches [NativeOwnership.CREATED] /
     * [NativeOwnership.TRANSFERRED] Views from their parents. Main thread only.
     */
    fun release(ref: ViewRef<*>) {
        assertOwner()
        check(ref.session === this) {
            "Cannot release ViewRef belonging to a different UiSession (key='${ref.key.value}', identity=${ref.identity}, state=$state, thread=${Thread.currentThread().name})"
        }
        // A subtree release recurses through every child; discardInvalid scans the whole pending
        // queue, so only the outermost release runs it. Children are covered by that scan.
        releaseDepth++
        try {
            releaseNode(ref.identity)
        } finally {
            releaseDepth--
        }
    }

    private fun releaseNode(identity: Long) {
        val node = nodes[identity] ?: return
        // Detach this node from session indexes before recursing or running user callbacks so
        // onRelease can legitimately re-mount the same key or re-borrow the view, and an Error in
        // cleanup or discardInvalid can never leave leaked index entries behind.
        nodes.remove(identity)
        views.remove(node.view)
        node.advanceBindingIfAllocated()
        val parent = node.parent
        if (parent != null) {
            unreserve(parent, node.key)
            removeChild(parent, identity)
        } else {
            rootKeys?.remove(node.key.value)
        }
        var failures: MutableList<Throwable>? = null
        fun record(t: Throwable) {
            val list = failures ?: mutableListOf<Throwable>().also { failures = it }
            list.add(t)
        }
        while (true) {
            val childIds = children.remove(node.view) ?: break
            for (i in 0 until childIds.size) {
                val childId = childIds[i]
                if (nodes[childId] != null) {
                    try { releaseNode(childId) } catch (t: Throwable) { record(t) }
                }
            }
        }
        // Closing the bindings is what invalidates their queued work, so the batch scan has to run
        // after the cleanup; doing it before forced every PropertyBinding.close to scan again.
        try { batchedDiscard { runNodeCleanup(node) } } catch (t: Throwable) { record(t) }
        node.clearProperties()
        if (releaseDepth == 1) {
            try { scheduler.discardInvalid() } catch (t: Throwable) { record(t) }
        }
        if (parent != null && node.ownership != NativeOwnership.BORROWED && node.view.parent === parent) {
            try { parent.removeView(node.view) } catch (t: Throwable) { record(t) }
        }
        failures?.let(::throwCombined)
    }

    /** accepted is observable immediately; completed only after owner cleanup finishes. */
    fun requestClose(): CloseRequest {
        if (closeRequested.compareAndSet(false, true)) {
            if (Thread.currentThread() === ownerThread) close()
            else SessionSupport.postClose(ownerDispatcher, closeReceipt, ::close)
        }
        return closeReceipt
    }

    /**
     * Submits a state update from any thread without blocking. The update is staged and merged on
     * the owner thread, where updates for the same slot posted in the meantime have already
     * collapsed into one entry — so a background producer does not need its own `Handler.post` per
     * update and does not cause extra frame requests.
     *
     * See [UiScheduler.submitStateAsync] for the rejection contract.
     */
    fun submitStateAsync(slot: Any, isValid: () -> Boolean = { true }, action: () -> Unit): SubmitResult =
        if (closeRequested.get()) SessionSupport.REJECTED_CLOSED else scheduler.submitStateAsync(slot, isValid, action)

    /** Non-blocking command submission from any thread; see [submitStateAsync]. */
    fun submitCommandAsync(isValid: () -> Boolean = { true }, action: () -> Unit): SubmitResult =
        if (closeRequested.get()) SessionSupport.REJECTED_CLOSED else scheduler.submitCommandAsync(isValid, action)

    /**
     * Idempotently disposes the session on the main thread: rejects new submissions, closes
     * [scheduler], releases all managed nodes and cleanups in reverse order, and combines any
     * cleanup failures (promoting fatal [Error]s).
     */
    override fun close() {
        assertOwner()
        if (state == SessionState.DISPOSED) return
        closeRequested.set(true); state = SessionState.DISPOSED; attachDomain.advance()
        var failures: MutableList<Throwable>? = null
        fun record(t: Throwable) {
            val list = failures ?: mutableListOf<Throwable>().also { failures = it }
            list.add(t)
        }
        try { scheduler.close() } catch (t: Throwable) { record(t) }
        val nodeCount = nodes.size()
        if (nodeCount > 0) {
            val identities = LongArray(nodeCount) { nodes.keyAt(it) }
            releaseDepth++
            try {
                for (index in identities.indices.reversed()) {
                    val id = identities[index]
                    if (nodes[id] != null) {
                        try { releaseNode(id) } catch (t: Throwable) { record(t) }
                    }
                }
            } finally {
                releaseDepth--
            }
        }
        try { runCleanup(sessionCleanup) } catch (t: Throwable) { record(t) }
        clearListeners(detachListeners); detachListeners = null
        clearListeners(reattachListeners); reattachListeners = null
        clearListeners(resourceListeners); resourceListeners = null
        nodes.clear(); parentKeys.clear(); views.clear(); children.clear(); rootKeys?.clear(); rootKeys = null
        environmentValue = null; shared.authority = null
        val recorded = failures
        if (recorded != null) {
            // Publish failure BEFORE volatile completed=true so off-thread pollers never observe
            // completed==true with a stale null failure.
            closeReceipt.failure = recorded.firstOrNull(SessionSupport::isFatal) ?: recorded[0]
            closeReceipt.completed = true
            throwCombined(recorded)
        } else {
            closeReceipt.completed = true
        }
    }

    private fun runNodeCleanup(node: Node) {
        val failures = node.cleanup?.drain() ?: return
        throwCombined(failures)
    }

    private fun clearListeners(listeners: MutableList<SessionListenerEntry>?) {
        if (listeners == null) return
        for (i in listeners.indices) listeners[i].active = false
        listeners.clear()
    }

    private fun notifyListeners(listeners: MutableList<SessionListenerEntry>?, stopIfNotActive: Boolean = false) {
        if (listeners == null || listeners.isEmpty()) return
        val pending = listeners.toList()
        var failures: MutableList<Throwable>? = null
        for (i in pending.indices) {
            if (stopIfNotActive && state != SessionState.ACTIVE) break
            val entry = pending[i]
            if (!entry.active) continue
            try {
                entry.action()
            } catch (t: Throwable) {
                if (failures == null) failures = mutableListOf()
                failures.add(t)
                if (SessionSupport.isFatal(t)) break
            }
        }
        failures?.let(::throwCombined)
    }

    private fun runCleanup(actions: MutableList<() -> Unit>) {
        if (actions.isEmpty()) return
        val pending = actions.toList().asReversed(); actions.clear()
        var failures: MutableList<Throwable>? = null
        for (i in pending.indices) {
            try { pending[i]() } catch (t: Throwable) {
                if (failures == null) failures = mutableListOf()
                failures.add(t)
            }
        }
        failures?.let(::throwCombined)
    }

    private fun throwCombined(failures: List<Throwable>) {
        if (failures.isEmpty()) return
        val primary = failures.firstOrNull(SessionSupport::isFatal) ?: failures[0]
        for (i in failures.indices) {
            val failure = failures[i]
            if (failure !== primary && primary.suppressed.size < SessionSupport.MAX_SUPPRESSED) {
                primary.addSuppressed(failure)
            }
        }
        throw primary
    }
}
