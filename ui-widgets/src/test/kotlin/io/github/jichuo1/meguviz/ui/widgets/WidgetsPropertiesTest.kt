// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.widgets

import org.junit.Assert.assertSame
import org.junit.Test

/** Verifies built-in immutable PropertySpec factories reuse cached singletons. */
class WidgetsPropertiesTest {

    @Test
    fun builtInPropertySpecsReturnCachedSingletons() {
        assertSame(Properties.plainText(), Properties.plainText())
        assertSame(Properties.richText(), Properties.richText())
        assertSame(Properties.textColor(), Properties.textColor())
        assertSame(Properties.visibility(), Properties.visibility())
        assertSame(Properties.checked(), Properties.checked())
    }
}
