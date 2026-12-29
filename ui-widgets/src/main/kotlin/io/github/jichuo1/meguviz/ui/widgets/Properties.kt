// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.widgets

import android.view.View
import android.widget.CompoundButton
import android.widget.TextView
import io.github.jichuo1.meguviz.ui.EffectMask
import io.github.jichuo1.meguviz.ui.PropertyOwnership
import io.github.jichuo1.meguviz.ui.PropertySpec

/**
 * Built-in [PropertySpec] factories returning cached singleton instances (zero per-call allocation).
 *
 * Bind once per [io.github.jichuo1.meguviz.ui.ViewRef] and reuse the resulting
 * [io.github.jichuo1.meguviz.ui.PropertyBinding]: coalescible specs ([plainText], [textColor],
 * [visibility]) automatically route through the scheduler's zero-closure value path.
 */
object Properties {
    private val PLAIN_TEXT = PropertySpec<TextView, String>(
        id = "text", effect = EffectMask.LAYOUT or EffectMask.SEMANTICS,
        ownership = PropertyOwnership.SHARED_READ, coalescible = true,
        equivalent = { a, b -> a == b }, read = { it.text.toString() },
        comparisonAllowed = { it.text is String && it !is android.widget.EditText && it.filters.isNullOrEmpty() },
        write = { view, text -> view.text = text },
    )

    private val RICH_TEXT = PropertySpec<TextView, CharSequence>(
        id = "text", effect = EffectMask.LAYOUT or EffectMask.SEMANTICS,
        snapshot = { android.text.SpannedString(it) }, write = { view, text -> view.text = text },
    )

    private val TEXT_COLOR = PropertySpec<TextView, Int>(
        id = "textColor", effect = EffectMask.PAINT, ownership = PropertyOwnership.SHARED_READ,
        resourceSensitive = true,
        coalescible = true, equivalent = { a, b -> a == b }, read = { it.currentTextColor }, write = { view, color -> view.setTextColor(color) },
    )

    private val VISIBILITY = PropertySpec<View, Int>(
        id = "visibility", effect = EffectMask.LAYOUT or EffectMask.SEMANTICS,
        ownership = PropertyOwnership.SHARED_READ, coalescible = true,
        equivalent = { a, b -> a == b }, read = { it.visibility }, write = { view, value -> view.visibility = value },
    )

    private val CHECKED = PropertySpec<CompoundButton, Boolean>(
        id = "checked", effect = EffectMask.PAINT or EffectMask.SEMANTICS,
        ownership = PropertyOwnership.ALWAYS_WRITE, write = { view, checked -> view.isChecked = checked },
    )

    /** Cached coalescible spec explicitly for immutable plain labels without editing/filter side effects. */
    fun plainText(): PropertySpec<TextView, String> = PLAIN_TEXT

    /** Cached FIFO command spec for spanned/rich text; snapshots input and preserves every call. */
    fun richText(): PropertySpec<TextView, CharSequence> = RICH_TEXT

    /** Cached coalescible, resource-sensitive spec for [TextView.setTextColor]. */
    fun textColor(): PropertySpec<TextView, Int> = TEXT_COLOR

    /** Cached coalescible spec for [View.setVisibility]. */
    fun visibility(): PropertySpec<View, Int> = VISIBILITY

    /** Cached FIFO command spec for [CompoundButton.setChecked]; preserves repeated attempts. */
    fun checked(): PropertySpec<CompoundButton, Boolean> = CHECKED
}
