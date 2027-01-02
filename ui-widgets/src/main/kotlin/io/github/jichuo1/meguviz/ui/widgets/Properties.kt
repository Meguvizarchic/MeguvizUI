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
 * [visibility], [alpha], [enabled], [contentDescription]) automatically route through the
 * scheduler's zero-closure value path.
 *
 * Existing factory methods stay instance methods on [Properties.INSTANCE] to preserve `1.0.0`
 * `invokevirtual` binary compatibility; newly added factories ([alpha], [enabled],
 * [contentDescription]) are annotated with `@JvmStatic`.
 */
object Properties {
    // Non-empty, non-interned identity sentinel (empty StringBuilder().toString() returns interned
    // "" on JDK 17/ART) so PLAIN_TEXT reads view.text once while still never treating a Spannable,
    // null CharSequence, or even literal "\u0000" as equivalent via !== identity check.
    private val NON_STRING_TEXT = StringBuilder(1).append('\u0000').toString()

    private val PLAIN_TEXT = PropertySpec<TextView, String>(
        id = "text", effect = EffectMask.LAYOUT or EffectMask.SEMANTICS,
        ownership = PropertyOwnership.SHARED_READ, coalescible = true,
        equivalent = { a, b -> a !== NON_STRING_TEXT && a == b },
        read = { view ->
            val current = view.text
            if (current is String) current else NON_STRING_TEXT
        },
        comparisonAllowed = { it !is android.widget.EditText && it.filters.isNullOrEmpty() },
        write = { view, text -> view.text = text },
    )

    private val RICH_TEXT = PropertySpec<TextView, CharSequence>(
        id = "text", effect = EffectMask.LAYOUT or EffectMask.SEMANTICS,
        snapshot = { if (it is String || it is android.text.SpannedString) it else android.text.SpannedString(it) },
        write = { view, text -> view.text = text },
    )

    private val TEXT_COLOR = PropertySpec<TextView, Int>(
        id = "textColor", effect = EffectMask.PAINT, ownership = PropertyOwnership.SHARED_READ,
        resourceSensitive = true,
        coalescible = true, equivalent = { a, b -> a == b }, read = { it.currentTextColor },
        comparisonAllowed = { view ->
            val colors = view.textColors
            colors != null && !colors.isStateful
        },
        write = { view, color -> view.setTextColor(color) },
    )

    private val VISIBILITY = PropertySpec<View, Int>(
        id = "visibility", effect = EffectMask.LAYOUT or EffectMask.SEMANTICS,
        ownership = PropertyOwnership.SHARED_READ, coalescible = true,
        snapshot = { value ->
            require(value == View.VISIBLE || value == View.INVISIBLE || value == View.GONE) {
                "Invalid View visibility: $value (expected View.VISIBLE=0, View.INVISIBLE=4, or View.GONE=8)"
            }
            value
        },
        equivalent = { a, b -> a == b }, read = { it.visibility }, write = { view, value -> view.visibility = value },
    )

    private val CHECKED = PropertySpec<CompoundButton, Boolean>(
        id = "checked", effect = EffectMask.PAINT or EffectMask.SEMANTICS,
        ownership = PropertyOwnership.ALWAYS_WRITE, write = { view, checked -> view.isChecked = checked },
    )

    private val ALPHA = PropertySpec<View, Float>(
        id = "alpha", effect = EffectMask.PAINT,
        ownership = PropertyOwnership.SHARED_READ, coalescible = true,
        snapshot = { value ->
            require(value.isFinite() && value in 0f..1f) {
                "View alpha must be finite in [0.0, 1.0], got $value"
            }
            if (value == 0f) 0f else value
        },
        equivalent = { a, b -> a.toRawBits() == b.toRawBits() },
        read = { view ->
            val current = view.alpha
            if (current == 0f) 0f else current
        },
        write = { view, value -> view.alpha = value },
    )

    private val ENABLED = PropertySpec<View, Boolean>(
        id = "enabled", effect = EffectMask.PAINT or EffectMask.SEMANTICS,
        ownership = PropertyOwnership.SHARED_READ, coalescible = true,
        equivalent = { a, b -> a == b },
        read = { it.isEnabled },
        write = { view, value -> view.isEnabled = value },
    )

    private val CONTENT_DESCRIPTION = PropertySpec<View, CharSequence?>(
        id = "contentDescription", effect = EffectMask.SEMANTICS,
        ownership = PropertyOwnership.SHARED_READ, coalescible = true,
        snapshot = { input ->
            if (input == null || input is String || input is android.text.SpannedString) input
            else android.text.SpannedString(input)
        },
        equivalent = { a, b -> a == b },
        read = { it.contentDescription },
        write = { view, value -> view.contentDescription = value },
    )

    /** Cached coalescible spec explicitly for immutable plain labels without editing/filter side effects. */
    fun plainText(): PropertySpec<TextView, String> = PLAIN_TEXT

    /** Cached FIFO command spec for spanned/rich text; snapshots mutable input and preserves every call. */
    fun richText(): PropertySpec<TextView, CharSequence> = RICH_TEXT

    /** Cached coalescible, resource-sensitive spec for [TextView.setTextColor]. */
    fun textColor(): PropertySpec<TextView, Int> = TEXT_COLOR

    /** Cached coalescible spec for [View.setVisibility]; rejects values other than `VISIBLE`/`INVISIBLE`/`GONE`. */
    fun visibility(): PropertySpec<View, Int> = VISIBILITY

    /** Cached FIFO command spec for [CompoundButton.setChecked]; preserves repeated attempts. */
    fun checked(): PropertySpec<CompoundButton, Boolean> = CHECKED

    /** Cached coalescible spec for [View.setAlpha]; requires a finite value in `[0.0, 1.0]` and normalizes `-0.0f`. */
    @JvmStatic
    fun alpha(): PropertySpec<View, Float> = ALPHA

    /** Cached coalescible spec for [View.setEnabled]. */
    @JvmStatic
    fun enabled(): PropertySpec<View, Boolean> = ENABLED

    /** Cached coalescible spec for [View.setContentDescription]; snapshots mutable input. */
    @JvmStatic
    fun contentDescription(): PropertySpec<View, CharSequence?> = CONTENT_DESCRIPTION
}
