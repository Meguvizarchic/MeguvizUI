// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.scheduler

/**
 * Copied monotonic timing values. No platform callback object escapes its callback.
 *
 * @param frameTimeNanos the frame's vsync timestamp (`System.nanoTime` base).
 * @param deadlineNanos the platform's frame deadline when it is known; null when it is not.
 * @param estimated true when [deadlineNanos] is unknown or only an estimate (the scheduler then
 *   ignores [deadlineNanos] and keeps its fixed work budget); false when the platform supplied a
 *   real deadline. A null [deadlineNanos] combined with `estimated = false` is rejected.
 * @param source identifies the driver/platform path that produced this budget.
 */
data class FrameBudget(
    val frameTimeNanos: Long,
    val deadlineNanos: Long? = null,
    val estimated: Boolean = true,
    val source: String = "unknown",
) {
    init {
        // A non-estimated budget must carry a real platform deadline; fail closed if null.
        require(estimated || deadlineNanos != null) {
            "estimated=false requires a platform deadline; use estimated=true for an advisory budget"
        }
    }
}

fun interface FrameTicket {
    /** Releases the driver's callback reference. A racing callback must still be invalidated. */
    fun cancel()
}

/** One immutable driver is selected when a session is assembled. Methods run on its owner. */
interface UiFrameDriver {
    val owner: String

    /** Must enqueue one opportunity, never invoke [callback] synchronously. */
    fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket
}

/**
 * Optional zero-allocation read-only progress counter implemented by [UiScheduler]'s frame
 * callback so bridge drivers can report whether a delivered frame actually processed work.
 */
interface FrameWorkReporter {
    /** Number of operations processed during the most recent frame delivery on the owner thread. */
    fun lastFrameWorkCount(): Int
}
