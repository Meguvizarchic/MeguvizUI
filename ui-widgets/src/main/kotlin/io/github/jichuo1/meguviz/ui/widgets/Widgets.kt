// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.widgets

import android.content.Context
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.jichuo1.meguviz.ui.ComponentType
import io.github.jichuo1.meguviz.ui.CreationEnvironment
import io.github.jichuo1.meguviz.ui.ParentPolicy
import io.github.jichuo1.meguviz.ui.UiSession
import io.github.jichuo1.meguviz.ui.UiDsl
import io.github.jichuo1.meguviz.ui.ViewFactory
import io.github.jichuo1.meguviz.ui.ViewKey
import io.github.jichuo1.meguviz.ui.ViewRef
import kotlin.math.roundToInt

val MatchParent: Int = ViewGroup.LayoutParams.MATCH_PARENT
val WrapContent: Int = ViewGroup.LayoutParams.WRAP_CONTENT

/** Density-independent pixel value; [pixels] rejects `NaN`, `±Infinity`, non-positive/non-finite density, and conversion overflow while allowing finite negative offsets. */
@JvmInline value class Dp(val value: Float) {
    /** Converts this finite dp value to rounded pixels using [context]'s display metrics (normalizing `-0.0f` to `0.0f`). */
    fun pixels(context: Context): Int {
        require(value.isFinite()) { "Dp value must be finite: $value" }
        val normalized = if (value == 0f) 0f else value
        val metrics = context.resources.displayMetrics
        val density = metrics.density
        require(density.isFinite() && density > 0f) { "Display density must be finite and positive: $density" }
        val raw = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, normalized, metrics)
        require(raw.isFinite()) { "Dp value $normalized overflowed pixel conversion (density=$density)" }
        return when {
            raw >= Int.MAX_VALUE.toFloat() -> Int.MAX_VALUE
            raw <= Int.MIN_VALUE.toFloat() -> Int.MIN_VALUE
            else -> raw.roundToInt()
        }
    }
}

/** Scale-independent pixel value; [pixels] rejects `NaN`, `±Infinity`, non-positive/non-finite density, and conversion overflow. */
@JvmInline value class Sp(val value: Float) {
    /** Converts this finite sp value to pixels using [context]'s display metrics (normalizing `-0.0f` to `0.0f`). */
    fun pixels(context: Context): Float {
        require(value.isFinite()) { "Sp value must be finite: $value" }
        val normalized = if (value == 0f) 0f else value
        val metrics = context.resources.displayMetrics
        val density = metrics.density
        require(density.isFinite() && density > 0f) { "Display density must be finite and positive: $density" }
        @Suppress("DEPRECATION")
        val scaledDensity = metrics.scaledDensity
        require(scaledDensity.isFinite() && scaledDensity > 0f) {
            "Display scaledDensity must be finite and positive: $scaledDensity"
        }
        val raw = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, normalized, metrics)
        require(raw.isFinite()) { "Sp value $normalized overflowed pixel conversion (scaledDensity=$scaledDensity)" }
        return if (raw == 0f) 0f else raw
    }
}

/** [ParentPolicy] pairing [LinearLayout] with [LinearLayout.LayoutParams]. */
object LinearPolicy : ParentPolicy<LinearLayout, LinearLayout.LayoutParams>
/** [ParentPolicy] pairing [FrameLayout] with [FrameLayout.LayoutParams]. */
object FramePolicy : ParentPolicy<FrameLayout, FrameLayout.LayoutParams>
/** [ParentPolicy] pairing [ScrollView] with [FrameLayout.LayoutParams]. */
object ScrollPolicy : ParentPolicy<ScrollView, FrameLayout.LayoutParams>

/** Builds [LinearLayout.LayoutParams] (default `MATCH_PARENT × WRAP_CONTENT`) with optional [configure]. */
fun linearParams(width: Int = MatchParent, height: Int = WrapContent, configure: LinearLayout.LayoutParams.() -> Unit = {}) = LinearLayout.LayoutParams(width, height).apply(configure)

/** Builds [FrameLayout.LayoutParams] (default `MATCH_PARENT × WRAP_CONTENT`) with optional [configure]. */
fun frameParams(width: Int = MatchParent, height: Int = WrapContent, configure: FrameLayout.LayoutParams.() -> Unit = {}) = FrameLayout.LayoutParams(width, height).apply(configure)

/** Built-in [ComponentType] definitions and direct `Context` [ViewFactory] instances for core Android widgets. */
object Framework {
    val text = ComponentType("framework.text", TextView::class.java)
    val edit = ComponentType("framework.edit", EditText::class.java)
    val button = ComponentType("framework.button", Button::class.java)
    val image = ComponentType("framework.image", ImageView::class.java)
    val linear = ComponentType("framework.linear", LinearLayout::class.java)
    val frame = ComponentType("framework.frame", FrameLayout::class.java)
    val scroll = ComponentType("framework.scroll", ScrollView::class.java)
    val textFactory = ViewFactory { env: CreationEnvironment -> TextView(env.context) }
    val editFactory = ViewFactory { env: CreationEnvironment -> EditText(env.context) }
    val buttonFactory = ViewFactory { env: CreationEnvironment -> Button(env.context) }
    val imageFactory = ViewFactory { env: CreationEnvironment -> ImageView(env.context) }
    val linearFactory = ViewFactory { env: CreationEnvironment -> LinearLayout(env.context) }
    val frameFactory = ViewFactory { env: CreationEnvironment -> FrameLayout(env.context) }
    val scrollFactory = ViewFactory { env: CreationEnvironment -> ScrollView(env.context) }
}

/** Direct scope calls; no node plan, provider lookup, synthetic XML, or reflective LP. */
@UiDsl
open class ParentScope<P : ViewGroup, LP : ViewGroup.LayoutParams>(
    val session: UiSession,
    val parent: P,
    val policy: ParentPolicy<P, LP>,
) {
    fun <V : View> view(key: ViewKey, type: ComponentType<V>, params: LP, factory: ViewFactory<V>, configure: V.() -> Unit = {}): ViewRef<V> =
        session.mount(parent, policy, key, type, params, factory, configure)

    fun text(key: ViewKey, params: LP, configure: TextView.() -> Unit = {}) = view(key, Framework.text, params, Framework.textFactory, configure)
    fun edit(key: ViewKey, params: LP, configure: EditText.() -> Unit = {}) = view(key, Framework.edit, params, Framework.editFactory, configure)
    fun button(key: ViewKey, params: LP, configure: Button.() -> Unit = {}) = view(key, Framework.button, params, Framework.buttonFactory, configure)
    fun image(key: ViewKey, params: LP, configure: ImageView.() -> Unit = {}) = view(key, Framework.image, params, Framework.imageFactory, configure)

    fun linear(key: ViewKey, params: LP, configure: LinearLayout.() -> Unit = {}, children: LinearScope.() -> Unit): ViewRef<LinearLayout> {
        val ref = view(key, Framework.linear, params, Framework.linearFactory, configure)
        try { LinearScope(session, ref.get()).children() } catch (failure: Throwable) {
            try { session.release(ref) } catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
            throw failure
        }
        return ref
    }
    fun frame(key: ViewKey, params: LP, configure: FrameLayout.() -> Unit = {}, children: FrameScope.() -> Unit): ViewRef<FrameLayout> {
        val ref = view(key, Framework.frame, params, Framework.frameFactory, configure)
        try { FrameScope(session, ref.get()).children() } catch (failure: Throwable) {
            try { session.release(ref) } catch (cleanup: Throwable) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
            throw failure
        }
        return ref
    }

    /**
     * String-key overload of [view] for both Kotlin and Java callers (`ViewKey` is a value class
     * whose JVM names are mangled). Wraps [key] into [ViewKey] with identical non-blank validation
     * and zero extra object allocation.
     */
    @JvmOverloads
    fun <V : View> view(key: String, type: ComponentType<V>, params: LP, factory: ViewFactory<V>, configure: V.() -> Unit = {}): ViewRef<V> =
        view(ViewKey(key), type, params, factory, configure)

    /** String-key overload of [text] (Java- and Kotlin-callable; shares the same parent key namespace). */
    @JvmOverloads fun text(key: String, params: LP, configure: TextView.() -> Unit = {}) = text(ViewKey(key), params, configure)
    /** String-key overload of [edit] (Java- and Kotlin-callable; shares the same parent key namespace). */
    @JvmOverloads fun edit(key: String, params: LP, configure: EditText.() -> Unit = {}) = edit(ViewKey(key), params, configure)
    /** String-key overload of [button] (Java- and Kotlin-callable; shares the same parent key namespace). */
    @JvmOverloads fun button(key: String, params: LP, configure: Button.() -> Unit = {}) = button(ViewKey(key), params, configure)
    /** String-key overload of [image] (Java- and Kotlin-callable; shares the same parent key namespace). */
    @JvmOverloads fun image(key: String, params: LP, configure: ImageView.() -> Unit = {}) = image(ViewKey(key), params, configure)

    /** String-key overload of [linear] (Java- and Kotlin-callable; rolls back the subtree if [children] throws). */
    @JvmOverloads
    fun linear(key: String, params: LP, configure: LinearLayout.() -> Unit = {}, children: LinearScope.() -> Unit): ViewRef<LinearLayout> =
        linear(ViewKey(key), params, configure, children)

    /** String-key overload of [frame] (Java- and Kotlin-callable; rolls back the subtree if [children] throws). */
    @JvmOverloads
    fun frame(key: String, params: LP, configure: FrameLayout.() -> Unit = {}, children: FrameScope.() -> Unit): ViewRef<FrameLayout> =
        frame(ViewKey(key), params, configure, children)
}

/** Typed [ParentScope] mounting children into a [LinearLayout] with [LinearLayout.LayoutParams]. */
class LinearScope(session: UiSession, parent: LinearLayout) : ParentScope<LinearLayout, LinearLayout.LayoutParams>(session, parent, LinearPolicy)

/** Typed [ParentScope] mounting children into a [FrameLayout] with [FrameLayout.LayoutParams]. */
class FrameScope(session: UiSession, parent: FrameLayout) : ParentScope<FrameLayout, FrameLayout.LayoutParams>(session, parent, FramePolicy)
