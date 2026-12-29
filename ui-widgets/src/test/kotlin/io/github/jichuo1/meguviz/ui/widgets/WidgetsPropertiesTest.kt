// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.widgets

import android.content.Context
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

/** Verifies built-in immutable PropertySpec factories and dimension guards. */
class WidgetsPropertiesTest {

    @Test
    fun builtInPropertySpecsReturnCachedSingletons() {
        assertSame(Properties.plainText(), Properties.plainText())
        assertSame(Properties.richText(), Properties.richText())
        assertSame(Properties.textColor(), Properties.textColor())
        assertSame(Properties.visibility(), Properties.visibility())
        assertSame(Properties.checked(), Properties.checked())
    }

    @Test
    fun dpAndSpRejectNonFiniteValuesBeforeTouchingContext() {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
        val unusedContext = allocate.invoke(unsafe, android.content.ContextWrapper::class.java) as Context
        assertThrows(IllegalArgumentException::class.java) { Dp(Float.NaN).pixels(unusedContext) }
        assertThrows(IllegalArgumentException::class.java) { Dp(Float.POSITIVE_INFINITY).pixels(unusedContext) }
        assertThrows(IllegalArgumentException::class.java) { Dp(Float.NEGATIVE_INFINITY).pixels(unusedContext) }
        assertThrows(IllegalArgumentException::class.java) { Sp(Float.NaN).pixels(unusedContext) }
        assertThrows(IllegalArgumentException::class.java) { Sp(Float.POSITIVE_INFINITY).pixels(unusedContext) }
        assertThrows(IllegalArgumentException::class.java) { Sp(Float.NEGATIVE_INFINITY).pixels(unusedContext) }
    }
}
