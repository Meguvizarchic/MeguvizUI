// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.ref

import android.content.Context
import android.view.View
import io.github.jichuo1.meguviz.ref.api.descriptor.MemberKind
import io.github.jichuo1.meguviz.ref.api.query.QuerySpec
import io.github.jichuo1.meguviz.ref.runtime.invoke.ConstructorPlan
import io.github.jichuo1.meguviz.ref.runtime.invoke.MethodPlan
import io.github.jichuo1.meguviz.ref.runtime.invoke.StalePlanException
import io.github.jichuo1.meguviz.ref.scope.CodeScope
import io.github.jichuo1.meguviz.ui.CreationEnvironment
import io.github.jichuo1.meguviz.ui.SessionState
import io.github.jichuo1.meguviz.ui.UiSession
import io.github.jichuo1.meguviz.ui.ViewFactory
import io.github.jichuo1.meguviz.ui.ViewRef
import io.github.jichuo1.meguviz.ui.scheduler.ScheduledOperation

private object RefBridgeSupport {
    const val MAX_METHOD_PLAN_CACHE = 64
    val ALWAYS_VALID: () -> Boolean = { true }
    val EMPTY_ARGUMENTS: Array<Any?> = emptyArray()
    private val methodPlanCaches = java.util.WeakHashMap<RefBindingSession, LinkedHashMap<QuerySpec, MethodPlan>>()

    fun cachedMethodPlan(session: RefBindingSession, query: QuerySpec): MethodPlan? =
        synchronized(methodPlanCaches) { methodPlanCaches[session]?.get(query) }

    fun cacheMethodPlan(session: RefBindingSession, query: QuerySpec, plan: MethodPlan) {
        synchronized(methodPlanCaches) {
            val cache = methodPlanCaches.getOrPut(session) { LinkedHashMap(16, 0.75f, true) }
            cache[query] = plan
            if (cache.size > MAX_METHOD_PLAN_CACHE) {
                val eldest = cache.entries.iterator()
                if (eldest.hasNext()) {
                    eldest.next()
                    eldest.remove()
                }
            }
        }
    }

    fun clearMethodPlans(session: RefBindingSession) {
        synchronized(methodPlanCaches) { methodPlanCaches.remove(session)?.clear() }
    }

    @Suppress("DEPRECATION")
    fun isFatal(error: Throwable): Boolean =
        error is VirtualMachineError || error is ThreadDeath || error is LinkageError

    fun combineFailure(current: Throwable?, next: Throwable): Throwable {
        if (current == null) return next
        if (current === next) return current
        if (!isFatal(current) && isFatal(next)) {
            next.addSuppressed(current)
            return next
        }
        current.addSuppressed(next)
        return current
    }
}

/** UI-owned lifetime. It borrows the real CodeScope and never closes that shared code owner. */
class RefBindingSession internal constructor(
    scope: CodeScope,
    ownerCheck: () -> Unit,
    uiCurrent: () -> Boolean = RefBridgeSupport.ALWAYS_VALID,
    invalidated: () -> Unit = {},
) : AutoCloseable {
    private var codeScope: CodeScope? = scope
    private var checkOwner: (() -> Unit)? = ownerCheck
    private var currentUi: (() -> Boolean)? = uiCurrent
    private var onInvalidated: (() -> Unit)? = invalidated
    private var ui: UiSession? = null
    private val identity = scope.identity()
    private val epoch = scope.codeEpoch()
    private val owned = linkedSetOf<AutoCloseable>()
    private var suppressInvalidation = false
    val isClosed: Boolean get() = codeScope == null
    internal val retainedHandleCount: Int get() = owned.size

    init { ownerCheck(); require(scope.state() == CodeScope.State.OPEN) { "CodeScope must be open" } }

    companion object {
        fun attach(ui: UiSession, code: CodeScope): RefBindingSession {
            ui.assertOwner()
            val binding = RefBindingSession(code, ui::assertOwner,
                { ui.state == SessionState.ACTIVE }, { ui.scheduler.discardInvalid() })
            binding.ui = ui
            try { ui.onClose(binding::close) } catch (failure: Throwable) {
                var combined: Throwable = failure
                try { binding.close() } catch (cleanup: Throwable) { combined = RefBridgeSupport.combineFailure(combined, cleanup) }
                throw combined
            }
            return binding
        }
    }

    /** Logical validity is rechecked on every call; no invented upstream close event or lease API. */
    fun isCurrent(): Boolean {
        val scope = codeScope ?: return false
        checkOwner?.invoke()
        return currentUi?.invoke() == true && codeScope === scope && scope.state() == CodeScope.State.OPEN &&
            scope.identity() == identity && scope.codeEpoch() == epoch
    }

    internal fun activeScope(): CodeScope {
        checkOwner?.invoke()
        val scope = checkNotNull(codeScope) { "Ref binding session is closed: the session was already closed, so refs, factories and method handles obtained from it are unusable. Obtain new ones from a live session." }
        check(currentUi?.invoke() == true && codeScope === scope) { "UI session is not active: the UiSession behind this Ref binding was closed or replaced. Bind again from the current UiSession." }
        if (scope.state() != CodeScope.State.OPEN || scope.identity() != identity || scope.codeEpoch() != epoch) {
            throw StalePlanException("The borrowed CodeScope identity or epoch changed")
        }
        return scope
    }

    /** Resolution happens once. Construction keeps the caller's actual themed Context. */
    fun <V : View> viewFactory(
        type: Class<V>,
        parameterTypes: Array<Class<*>> = arrayOf(Context::class.java),
        arguments: (CreationEnvironment) -> Array<out Any?> = { arrayOf(it.context) },
    ): RefViewFactory<V> {
        val scope = activeScope()
        require(scope.usesLoader(type.classLoader)) { "Dynamic factory type must belong to this CodeScope's actual loader" }
        val query = QuerySpec.builder(type, MemberKind.CONSTRUCTOR).parameters(*parameterTypes.copyOf()).build()
        val plan = scope.bindConstructor(scope.resolve(query).requireSingle())
        activeScope()
        return RefViewFactory(this, type, plan, arguments).also(owned::add)
    }

    /** onRelease verifies the ref belongs to this UiSession before a receiver lease is exposed. */
    fun <V : View> bindView(ref: ViewRef<V>, resources: Boolean = false): RefViewLease<V> {
        activeScope()
        val token = ref.token(resources)
        val receiver = receiver(ref.get(), token::isCurrent)
        val lease = RefViewLease(receiver)
        try {
            // UiSession.rebind / release already performs one batched discardInvalid() after
            // node cleanup; suppress per-lease discard scans during UiSession-driven release to
            // avoid O(K * Q) queue rescans on subtree teardown while keeping explicit lease.close()
            // invalidation immediate.
            checkNotNull(ui) { "Use attach for View bindings" }.onRelease(ref) {
                withSuppressedInvalidation { lease.close() }
            }
        } catch (failure: Throwable) {
            var combined: Throwable = failure
            try { receiver.close() } catch (cleanup: Throwable) { combined = RefBridgeSupport.combineFailure(combined, cleanup) }
            throw combined
        }
        return lease
    }

    internal fun <T : Any> receiver(value: T, valid: () -> Boolean = RefBridgeSupport.ALWAYS_VALID): ReceiverLease<T> {
        activeScope()
        return ReceiverLease(this, value, valid).also(owned::add)
    }

    private fun withSuppressedInvalidation(block: () -> Unit) {
        val previous = suppressInvalidation
        suppressInvalidation = true
        try { block() } finally { suppressInvalidation = previous }
    }

    internal fun released(value: AutoCloseable) {
        owned.remove(value)
        if (!suppressInvalidation) onInvalidated?.invoke()
    }
    internal fun assertOwner() { checkOwner?.invoke() }
    internal fun invalidatePending() {
        checkOwner?.invoke()
        if (!suppressInvalidation) onInvalidated?.invoke()
    }

    override fun close() {
        if (isClosed) return
        checkOwner?.invoke()
        codeScope = null
        RefBridgeSupport.clearMethodPlans(this)
        val callbacks = owned.toList(); owned.clear()
        val invalidate = onInvalidated
        onInvalidated = null
        var first: Throwable? = null
        for (i in callbacks.indices) {
            try { callbacks[i].close() } catch (failure: Throwable) { first = RefBridgeSupport.combineFailure(first, failure) }
        }
        currentUi = null; ui = null; checkOwner = null
        if (invalidate != null) {
            try { invalidate.invoke() } catch (failure: Throwable) { first = RefBridgeSupport.combineFailure(first, failure) }
        }
        first?.let { throw it }
    }
}

/** Resolved constructor handle. Failure is propagated without selecting another constructor/provider. */
class RefViewFactory<V : View> internal constructor(
    owner: RefBindingSession, type: Class<V>, plan: ConstructorPlan,
    arguments: (CreationEnvironment) -> Array<out Any?>,
) : ViewFactory<V>, AutoCloseable {
    private var owner: RefBindingSession? = owner
    private var type: Class<V>? = type
    private var plan: ConstructorPlan? = plan
    private var arguments: ((CreationEnvironment) -> Array<out Any?>)? = arguments

    override fun create(environment: CreationEnvironment): V {
        val currentOwner = checkNotNull(owner) { "Dynamic factory is closed: its Ref binding session was closed. Create the factory from a live session." }
        currentOwner.activeScope()
        val argsProvider = checkNotNull(arguments) { "Dynamic factory arguments provider is unavailable" }
        val values = argsProvider.invoke(environment)
        currentOwner.activeScope()
        val ctorPlan = checkNotNull(plan) { "Dynamic factory constructor plan is unavailable" }
        val instance = ctorPlan.newInstance(values)
        currentOwner.activeScope()
        val expectedType = checkNotNull(type) { "Dynamic factory target class is unavailable" }
        return checkNotNull(expectedType.cast(instance)) { "Dynamic factory constructed null instance for ${expectedType.name}" }
    }

    override fun close() {
        val previous = owner ?: return
        previous.assertOwner()
        owner = null; type = null; plan = null; arguments = null
        previous.released(this)
    }
}

/** UI-owned receiver lease, distinct from the upstream's receiver-free plans. */
class RefViewLease<V : View> internal constructor(private val receiver: ReceiverLease<V>) : AutoCloseable {
    fun isCurrent(): Boolean = receiver.isCurrent()
    fun method(query: QuerySpec): RefMethodHandle = receiver.method(query)
    fun operation(label: String = "ref-view", action: (V) -> Unit): ScheduledOperation =
        ScheduledOperation(label, receiver::isCurrent) { action(receiver.value()) }
    override fun close() = receiver.close()
}

internal class ReceiverLease<T : Any>(
    owner: RefBindingSession, receiver: T, valid: () -> Boolean,
) : AutoCloseable {
    private var owner: RefBindingSession? = owner
    private var receiver: T? = receiver
    private var valid: (() -> Boolean)? = valid
    private val methods = linkedSetOf<RefMethodHandle>()
    internal val retainsReceiver: Boolean get() = receiver != null

    fun isCurrent(): Boolean {
        val current = owner ?: return false
        val validator = valid ?: return false
        if (receiver == null || !current.isCurrent()) return false
        if (validator === RefBridgeSupport.ALWAYS_VALID) return true
        if (!validator.invoke()) return false
        return owner === current && receiver != null && current.isCurrent()
    }
    fun assertOwner() { owner?.assertOwner() }

    private fun validateAndScope(): CodeScope {
        val current = checkNotNull(owner) { "Receiver lease is closed: the lease (or its Ref binding session) was released before use. Take a new lease." }
        var scope = current.activeScope()
        val validator = valid
        if (validator !== RefBridgeSupport.ALWAYS_VALID) {
            check(validator?.invoke() == true) { "View binding token is stale: the view was rebound or released after this lease was taken. Take a new lease from the current binding." }
            scope = current.activeScope()
        }
        checkNotNull(receiver) { "Receiver lease is closed: the lease (or its Ref binding session) was released before use. Take a new lease." }
        return scope
    }

    fun value(): T {
        validateAndScope()
        return checkNotNull(receiver) { "Receiver lease is closed: the lease (or its Ref binding session) was released before value() was called. Take a new lease." }
    }

    fun method(query: QuerySpec): RefMethodHandle {
        val scope = validateAndScope()
        val currentOwner = checkNotNull(owner) { "Receiver lease is closed: the lease (or its Ref binding session) was released before use. Take a new lease." }
        val cached = RefBridgeSupport.cachedMethodPlan(currentOwner, query)
        val plan = if (cached != null) {
            cached
        } else {
            val resolved = scope.bindMethod(scope.resolve(query).requireSingle())
            validateAndScope()
            RefBridgeSupport.cacheMethodPlan(currentOwner, query, resolved)
            resolved
        }
        return RefMethodHandle(this, plan).also(methods::add)
    }

    fun released(method: RefMethodHandle) { methods.remove(method); owner?.invalidatePending() }

    override fun close() {
        val previous = owner ?: return
        previous.assertOwner()
        owner = null; receiver = null; valid = null
        var failure: Throwable? = null
        if (methods.isNotEmpty()) {
            val pending = methods.toList(); methods.clear()
            for (i in pending.indices) {
                try { pending[i].close() } catch (error: Throwable) { failure = RefBridgeSupport.combineFailure(failure, error) }
            }
        }
        try { previous.released(this) } catch (error: Throwable) { failure = RefBridgeSupport.combineFailure(failure, error) }
        failure?.let { throw it }
    }
}

/** A bound real MethodPlan. Its errors, including InvocationTargetException, remain unchanged. */
class RefMethodHandle internal constructor(receiver: ReceiverLease<*>, plan: MethodPlan) : AutoCloseable {
    private var receiver: ReceiverLease<*>? = receiver
    private var plan: MethodPlan? = plan
    fun isCurrent(): Boolean = receiver?.isCurrent() == true

    fun invoke(vararg arguments: Any?): Any? = invokeArray(arguments)

    private fun invokeArray(arguments: Array<out Any?>): Any? {
        val value = checkNotNull(receiver) { "Method handle is closed: its receiver lease was released. Obtain a new method handle from a live session." }.value()
        return checkNotNull(plan) { "Method handle plan is unavailable" }.invoke(value, arguments)
    }

    /** Submit through the owning UiSession scheduler; this remains an ordered, unmerged command. */
    fun operation(label: String = "ref-method", vararg arguments: Any?): ScheduledOperation {
        val values = if (arguments.isEmpty()) RefBridgeSupport.EMPTY_ARGUMENTS else arguments.copyOf()
        return ScheduledOperation(label, ::isCurrent) { invokeArray(values) }
    }

    override fun close() {
        val previous = receiver ?: return
        previous.assertOwner()
        receiver = null; plan = null
        previous.released(this)
    }
}
