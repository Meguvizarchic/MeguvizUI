// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package fixtures

import io.github.jichuo1.meguviz.ui.ViewKey
import io.github.jichuo1.meguviz.ui.widgets.FrameScope
import io.github.jichuo1.meguviz.ui.widgets.frameParams

fun wrongNestedReceiver(scope: FrameScope) = with(scope) {
    linear(ViewKey("row"), frameParams()) {
        // Without UiDsl this could implicitly select the outer FrameScope.
        text(ViewKey("must-not-mount-in-outer-frame"), frameParams())
    }
}
