// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.scheduler

/**
 * One slot update inside a [UiScheduler.submitStates] batch.
 *
 * The last update for a slot wins, exactly like calling [UiScheduler.submitState] repeatedly.
 * [isValid] is rechecked immediately before [action] runs, never at submission time.
 */
class StateUpdate(
    val slot: Any,
    val isValid: () -> Boolean = { true },
    val action: () -> Unit,
)
