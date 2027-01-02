// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.prewarm

import io.github.jichuo1.meguviz.ui.UiSession
import io.github.jichuo1.meguviz.ui.scheduler.SchedulerState
import io.github.jichuo1.meguviz.ui.scheduler.SubmitResult
import io.github.jichuo1.meguviz.ui.scheduler.UiScheduler
import java.util.ArrayDeque

/** Reason a [PrewarmWork] was aborted and passed to [PrewarmWork.discard]. */
enum class PrewarmStop { CANCELLED, DETACHED, LOW_MEMORY, RESOURCE_CHANGED, OVER_BUDGET, UNIT_LIMIT, FAILED, SCHEDULER_UNAVAILABLE, CLOSED }

/** Result of [UiPrewarmer.submit]; only [Accepted] transfers ownership of the work to the prewarmer. */
sealed class PrewarmSubmission {
    data object Accepted : PrewarmSubmission()
    data object Closed : PrewarmSubmission()
    data object AtCapacity : PrewarmSubmission()
    data object SchedulerUnavailable : PrewarmSubmission()
}

private object PrewarmDefaults {
    val alwaysNeeded: () -> Boolean = { true }
}

/**
 * The caller owns staged objects and must release them in [discard] unless [ready] accepts them.
 *
 * - [isCurrent] guards environment/session/resource validity and is checked both before and after
 *   each [step] unit (failing with [PrewarmStop.RESOURCE_CHANGED]).
 * - [isNeeded] guards pre-step work eligibility (for example `!builtPages[index]`) and is checked
 *   **only before** [step] starts, so completing the target inside [step] never self-invalidates
 *   the finished unit. When [isNeeded] returns false before a unit starts, the entry is skipped
 *   without invoking [step] and discarded with [PrewarmStop.CANCELLED].
 */
class PrewarmWork(
    val isCurrent: () -> Boolean,
    val isNeeded: () -> Boolean,
    val step: () -> Boolean,
    val ready: () -> Unit,
    val discard: (PrewarmStop) -> Unit,
) {
    /** Four-argument constructor compatible with 1.0.0/1.2.0 callers; [isNeeded] defaults to always true. */
    constructor(
        isCurrent: () -> Boolean,
        step: () -> Boolean,
        ready: () -> Unit,
        discard: (PrewarmStop) -> Unit,
    ) : this(isCurrent, PrewarmDefaults.alwaysNeeded, step, ready, discard)
}

/**
 * Explicitly opted-in work that runs on the scheduler owner, at most one unit per frame.
 * A false [PrewarmWork.step] means more work is needed; true transfers ownership via ready.
 * The time limit detects a slow unit after it returns: it cannot preempt a View constructor.
 */
class UiPrewarmer(
    private val scheduler: UiScheduler,
    private val assertOwner: () -> Unit,
    val capacity: Int = 4,
    val maxUnitsPerWork: Int = 32,
    val maxUnitNanos: Long = 2_000_000,
    private val nanoTime: () -> Long = System::nanoTime,
) : AutoCloseable {
    private class Entry(val work: PrewarmWork, var units: Int = 0)
    private val queue = ArrayDeque<Entry>()
    private var scheduled = false
    private var scheduledGeneration = 0L
    private var probedGeneration = 0L
    private var scheduledReleasedBaseline = 0L
    private var yieldOnOverBudget = false
    private var detachSubscription: AutoCloseable? = null
    private var resourceSubscription: AutoCloseable? = null
    private var closed = false
    private var discarding = false
    private var running: Entry? = null
    private var deferredStop: PrewarmStop? = null
    val pendingCount: Int get() { assertOwner(); return queue.size }

    init {
        assertOwner()
        require(capacity > 0) { "UiPrewarmer capacity must be positive, got $capacity" }
        require(maxUnitsPerWork > 0) { "UiPrewarmer maxUnitsPerWork must be positive, got $maxUnitsPerWork" }
        require(maxUnitNanos > 0L) { "UiPrewarmer maxUnitNanos must be positive, got $maxUnitNanos" }
    }

    private fun configureModeAndSession(session: UiSession?, yieldMode: Boolean) {
        if (yieldMode) yieldOnOverBudget = true
        if (session == null) return
        var detachHandle: AutoCloseable? = null
        var resourceHandle: AutoCloseable? = null
        try {
            detachHandle = session.onDetach(::onDetached)
            resourceHandle = session.onResourcesChanged(::onResourcesChanged)
            session.onClose(::close)
            detachSubscription = detachHandle
            resourceSubscription = resourceHandle
        } catch (failure: Throwable) {
            var combined = failure
            if (resourceHandle != null) {
                try { resourceHandle.close() } catch (cleanup: Throwable) { combined = combineFailure(combined, cleanup) }
            }
            if (detachHandle != null) {
                try { detachHandle.close() } catch (cleanup: Throwable) { combined = combineFailure(combined, cleanup) }
            }
            try { close() } catch (cleanup: Throwable) { combined = combineFailure(combined, cleanup) }
            throw combined
        }
    }

    companion object {
        /**
         * Attaches a [UiPrewarmer] to [session], automatically cancelling staged work when [session]
         * detaches, invalidates local resources, or closes.
         */
        fun attach(session: UiSession, capacity: Int = 4, maxUnitsPerWork: Int = 32, maxUnitNanos: Long = 2_000_000): UiPrewarmer {
            session.assertOwner()
            val prewarmer = UiPrewarmer(session.scheduler, session::assertOwner, capacity, maxUnitsPerWork, maxUnitNanos)
            prewarmer.configureModeAndSession(session, yieldMode = false)
            return prewarmer
        }

        /**
         * Creates a frame-budget-yielding [UiPrewarmer] where a unit exceeding [maxUnitNanos] yields
         * to the next frame (or publishes if already complete) instead of aborting with
         * [PrewarmStop.OVER_BUDGET], while still enforcing [maxUnitsPerWork].
         */
        fun yielding(
            scheduler: UiScheduler,
            assertOwner: () -> Unit,
            capacity: Int = 4,
            maxUnitsPerWork: Int = 32,
            maxUnitNanos: Long = 2_000_000,
            nanoTime: () -> Long = System::nanoTime,
        ): UiPrewarmer {
            val prewarmer = UiPrewarmer(scheduler, assertOwner, capacity, maxUnitsPerWork, maxUnitNanos, nanoTime)
            prewarmer.configureModeAndSession(session = null, yieldMode = true)
            return prewarmer
        }

        /**
         * Attaches a frame-budget-yielding [UiPrewarmer] to [session], automatically cancelling
         * staged work when [session] detaches, invalidates local resources, or closes.
         */
        fun attachYielding(
            session: UiSession,
            capacity: Int = 4,
            maxUnitsPerWork: Int = 32,
            maxUnitNanos: Long = 2_000_000,
        ): UiPrewarmer {
            session.assertOwner()
            val prewarmer = UiPrewarmer(session.scheduler, session::assertOwner, capacity, maxUnitsPerWork, maxUnitNanos)
            prewarmer.configureModeAndSession(session, yieldMode = true)
            return prewarmer
        }
    }

    /** On rejection ownership stays with the caller; discard is not invoked. */
    fun submit(work: PrewarmWork): PrewarmSubmission {
        assertOwner()
        if (closed) return PrewarmSubmission.Closed
        if (discarding) return PrewarmSubmission.SchedulerUnavailable
        if (!checkScheduler()) return PrewarmSubmission.SchedulerUnavailable
        if (closed) return PrewarmSubmission.Closed
        if (discarding) return PrewarmSubmission.SchedulerUnavailable
        if (queue.size >= capacity) return PrewarmSubmission.AtCapacity
        val entry = Entry(work)
        queue.addLast(entry)
        if (!scheduled && !schedule()) {
            queue.removeLastOccurrence(entry)
            return PrewarmSubmission.SchedulerUnavailable
        }
        return PrewarmSubmission.Accepted
    }

    fun cancel() = discardAll(PrewarmStop.CANCELLED)
    fun onDetached() = discardAll(PrewarmStop.DETACHED)
    fun onLowMemory() = discardAll(PrewarmStop.LOW_MEMORY)
    fun onResourcesChanged() = discardAll(PrewarmStop.RESOURCE_CHANGED)

    /** Notify the queue after another operation faults or pauses its shared scheduler. */
    fun checkScheduler(): Boolean {
        assertOwner()
        if (scheduler.state == SchedulerState.ACTIVE) {
            if (scheduled && running == null) {
                var commandStillQueued = false
                if (scheduler.pendingCommandCount > 0) {
                    val currentReleased = scheduler.counters.releasedOperations
                    if (currentReleased == scheduledReleasedBaseline) {
                        // Nothing has been released from the scheduler since our generation was
                        // enqueued, so our command is still queued without needing a queue sweep.
                        commandStillQueued = true
                    } else {
                        // Probe via discardInvalid(): our active generation's isValid records
                        // probedGeneration == scheduledGeneration iff our command is still present
                        // in this shared scheduler (even when other clients hold pending commands).
                        probedGeneration = 0L
                        scheduler.discardInvalid()
                        if (scheduler.state != SchedulerState.ACTIVE) {
                            discardAll(PrewarmStop.SCHEDULER_UNAVAILABLE)
                            return false
                        }
                        if (probedGeneration == scheduledGeneration) {
                            scheduledReleasedBaseline = scheduler.counters.releasedOperations
                            commandStillQueued = true
                        }
                    }
                }
                if (!commandStillQueued) {
                    scheduled = false
                    advanceGeneration()
                    if (!closed && queue.isNotEmpty() && !schedule()) {
                        discardAll(PrewarmStop.SCHEDULER_UNAVAILABLE)
                        return false
                    }
                }
            }
            return true
        }
        discardAll(PrewarmStop.SCHEDULER_UNAVAILABLE)
        return false
    }

    override fun close() {
        assertOwner()
        if (closed) return
        closed = true
        val detachSub = detachSubscription; detachSubscription = null
        val resourceSub = resourceSubscription; resourceSubscription = null
        var failure: Throwable? = null
        if (detachSub != null) {
            try { detachSub.close() } catch (error: Throwable) { failure = combineFailure(failure, error) }
        }
        if (resourceSub != null) {
            try { resourceSub.close() } catch (error: Throwable) { failure = combineFailure(failure, error) }
        }
        try {
            discardAll(PrewarmStop.CLOSED)
        } catch (error: Throwable) {
            failure = combineFailure(failure, error)
        }
        failure?.let { throw it }
    }

    private fun advanceGeneration(): Long {
        var next = ++scheduledGeneration
        if (next == 0L) next = ++scheduledGeneration
        return next
    }

    private fun schedule(): Boolean {
        if (queue.isEmpty() || closed || scheduled) return true
        val generation = advanceGeneration()
        scheduled = true
        val submission = scheduler.submitCommand(
            isValid = {
                if (scheduled && scheduledGeneration == generation && !closed && queue.isNotEmpty()) {
                    probedGeneration = generation
                    true
                } else {
                    false
                }
            },
            action = {
                if (scheduled && scheduledGeneration == generation) {
                    scheduled = false
                    runUnit()
                }
            },
        )
        if (submission is SubmitResult.Rejected || scheduler.state != SchedulerState.ACTIVE) {
            scheduled = false
            advanceGeneration()
            return false
        }
        scheduledReleasedBaseline = scheduler.counters.releasedOperations
        return true
    }

    private fun runUnit() {
        assertOwner()
        val frameStarted = if (yieldOnOverBudget) nanoTime() else 0L
        while (!closed) {
            val entry = queue.peekFirst() ?: return
            val work = entry.work
            running = entry
            var primaryFailure: Throwable? = null
            var skippedStale = false
            var yieldFrame = false
            try {
                if (!work.isCurrent()) {
                    if (queue.peekFirst() === entry) {
                        finishDiscard(entry, PrewarmStop.RESOURCE_CHANGED)
                        skippedStale = true
                    }
                } else if (queue.peekFirst() === entry &&
                    work.isNeeded !== PrewarmDefaults.alwaysNeeded &&
                    !work.isNeeded()
                ) {
                    if (queue.peekFirst() === entry) {
                        finishDiscard(entry, PrewarmStop.CANCELLED)
                        skippedStale = true
                    }
                } else if (queue.peekFirst() === entry) {
                    val started = nanoTime()
                    val complete = work.step()
                    val elapsed = saturatingElapsedNanos(started, nanoTime())
                    entry.units++
                    val currentAfter = queue.peekFirst() === entry && work.isCurrent()
                    val overBudget = elapsed > maxUnitNanos
                    when {
                        queue.peekFirst() !== entry -> Unit // A callback explicitly cancelled or closed the queue.
                        !currentAfter -> finishDiscard(entry, PrewarmStop.RESOURCE_CHANGED)
                        overBudget && !yieldOnOverBudget -> finishDiscard(entry, PrewarmStop.OVER_BUDGET)
                        complete -> {
                            queue.removeFirst()
                            try { work.ready() } catch (error: Throwable) {
                                var combined: Throwable = error
                                try { work.discard(PrewarmStop.FAILED) } catch (cleanup: Throwable) {
                                    combined = combineFailure(combined, cleanup)
                                }
                                throw combined
                            }
                        }
                        entry.units >= maxUnitsPerWork -> finishDiscard(entry, PrewarmStop.UNIT_LIMIT)
                    }
                }
                if (skippedStale && yieldOnOverBudget && saturatingElapsedNanos(frameStarted, nanoTime()) > maxUnitNanos) {
                    yieldFrame = true
                }
            } catch (error: Throwable) {
                var combined: Throwable = error
                if (queue.peekFirst() === entry) {
                    try { finishDiscard(entry, PrewarmStop.FAILED) } catch (cleanup: Throwable) {
                        combined = combineFailure(combined, cleanup)
                    }
                }
                try { discardAll(PrewarmStop.FAILED) } catch (cleanup: Throwable) {
                    combined = combineFailure(combined, cleanup)
                }
                primaryFailure = combined
                throw combined
            } finally {
                running = null
                val reason = deferredStop
                deferredStop = null
                var cleanupFailure: Throwable? = null
                try {
                    if (reason != null) work.discard(reason)
                } catch (error: Throwable) {
                    cleanupFailure = error
                }
                if (!skippedStale || yieldFrame || scheduled || closed || primaryFailure != null || cleanupFailure != null || queue.isEmpty()) {
                    try {
                        if (!closed && queue.isNotEmpty() && !schedule()) discardAll(PrewarmStop.SCHEDULER_UNAVAILABLE)
                    } catch (error: Throwable) {
                        cleanupFailure = combineFailure(cleanupFailure, error)
                    }
                }
                if (cleanupFailure != null) {
                    val primary = primaryFailure
                    when {
                        primary == null -> throw cleanupFailure
                        cleanupFailure === primary -> Unit
                        else -> {
                            val combined = combineFailure(primary, cleanupFailure)
                            if (combined !== primary) throw combined
                        }
                    }
                }
            }
            if (!skippedStale || yieldFrame || scheduled) return
        }
    }

    private fun saturatingElapsedNanos(started: Long, finished: Long): Long {
        if (finished <= started) return 0L
        val elapsed = finished - started
        return if (elapsed < 0L) Long.MAX_VALUE else elapsed
    }

    private fun finishDiscard(entry: Entry, reason: PrewarmStop) {
        check(queue.removeFirst() === entry) { "Prewarm queue head mutated unexpectedly during discard ($reason)" }
        entry.work.discard(reason)
    }

    private fun discardAll(reason: PrewarmStop) {
        assertOwner()
        if (discarding) return
        discarding = true
        scheduled = false
        advanceGeneration()
        var failure: Throwable? = null
        try {
            while (queue.isNotEmpty()) {
                val entry = queue.removeFirst()
                if (entry === running) {
                    deferredStop = deferredStop ?: reason
                    continue
                }
                try { entry.work.discard(reason) } catch (error: Throwable) {
                    failure = combineFailure(failure, error)
                }
            }
            scheduler.discardInvalid()
        } finally {
            discarding = false
        }
        if (failure != null) throw failure
    }

    @Suppress("DEPRECATION")
    private fun isFatal(error: Throwable): Boolean =
        error is VirtualMachineError || error is ThreadDeath || error is LinkageError

    private fun combineFailure(current: Throwable?, next: Throwable): Throwable {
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
