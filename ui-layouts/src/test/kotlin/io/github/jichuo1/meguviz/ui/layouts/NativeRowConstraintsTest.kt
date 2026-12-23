// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.layouts

import org.junit.Assert.assertThrows
import org.junit.Test

class NativeRowConstraintsTest {
    @Test fun acceptsEmptyAndMaximumInitialChildren() {
        val constraints = NativeRowConstraints(maxChildren = 2)
        constraints.checkChildCount(0)
        constraints.checkChildCount(2)
    }

    @Test fun rejectsOutOfRangeBoundsAndExcessChildren() {
        assertThrows(IllegalArgumentException::class.java) { NativeRowConstraints(0) }
        assertThrows(IllegalArgumentException::class.java) { NativeRowConstraints(33) }
        val constraints = NativeRowConstraints(maxChildren = 2)
        assertThrows(IllegalArgumentException::class.java) { constraints.checkChildCount(-1) }
        assertThrows(IllegalArgumentException::class.java) { constraints.checkChildCount(3) }
    }
}
