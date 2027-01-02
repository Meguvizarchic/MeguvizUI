// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.frames

import io.github.jichuo1.meguviz.ui.scheduler.ChoreographerFrameDriver
import io.github.jichuo1.meguviz.ui.scheduler.FrameBudget
import io.github.jichuo1.meguviz.ui.scheduler.FrameTicket

/**
 * Choreographer-backed [FrameSource] delegating to [ChoreographerFrameDriver] so shared and
 * standalone sessions share the same main-looper VSync fan-out hub.
 *
 * API 33+ copies the preferred timeline deadline (`estimated = false`); older releases report an
 * advisory budget (`deadlineNanos = null`, `estimated = true`).
 */
class ChoreographerFrameSource : FrameSource {
    private val driver = ChoreographerFrameDriver()

    override fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket =
        driver.requestFrame(callback)
}
