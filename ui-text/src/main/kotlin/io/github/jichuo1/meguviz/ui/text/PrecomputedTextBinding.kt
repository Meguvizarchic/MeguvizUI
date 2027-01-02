// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.text

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.res.Configuration
import android.os.Build
import android.os.Handler
import android.os.LocaleList
import android.os.Looper
import android.os.Message
import android.text.PrecomputedText
import android.text.Spanned
import android.text.SpannedString
import android.widget.TextView
import io.github.jichuo1.meguviz.ui.BindingToken
import io.github.jichuo1.meguviz.ui.UiSession
import io.github.jichuo1.meguviz.ui.ViewRef
import io.github.jichuo1.meguviz.ui.scheduler.SubmitResult
import java.util.concurrent.Executor

private object TextMainHandler {
    @Volatile private var cachedLooper: Looper? = null
    @Volatile private var cachedHandler: Handler? = null

    fun current(): Handler {
        val main = checkNotNull(Looper.getMainLooper()) { "Main looper is unavailable" }
        val existing = cachedHandler
        if (existing != null && cachedLooper === main) return existing
        return synchronized(this) {
            val current = cachedHandler
            if (current != null && cachedLooper === main) current
            else {
                val created = Handler(main)
                cachedLooper = main
                cachedHandler = created
                created
            }
        }
    }
}

/**
 * Explicitly opt in for long, plain, immutable labels. Spanned or editable text uses its normal
 * setter; no future is awaited during measurement. Owner must invalidate after font/theme changes.
 *
 * Measurement parameters can change between submission and the result without any owner action,
 * for example when the layout direction resolves on attach. Such a result is never applied; the
 * latest text is recomputed with the current parameters, at most [MAX_PARAMETER_RETRIES] times,
 * after which (or if parameters change again before the frame) the normal setter applies it.
 */
class PrecomputedTextBinding<V : TextView>(
    session: UiSession,
    ref: ViewRef<V>,
    background: Executor,
    onFailure: (Throwable) -> Unit,
    private val enabled: Boolean = false,
    private val minimumLength: Int = 256,
) : AutoCloseable {
    private class Input(
        val text: String,
        val params: Any,
        val fontScale: Float,
        val uiMode: Int,
        val layoutDirection: Int,
        val locales: LocaleList,
        val fontWeightAdjustment: Int,
        val density: Int,
        val viewLayoutDirection: Int,
        val textDirection: Int,
        val lineBreakStyle: Int,
        val lineBreakWordStyle: Int,
        val version: Long,
    ) {
        var computed: CharSequence? = null
    }
    private var resolvedHandler: Handler? = null
    private val postLock = Any()
    private var version = 0L
    private var queuedStateVersion = 0L
    private var pendingStateText: String? = null
    private var pendingStateInput: Input? = null
    private val slot = Any()
    private var owner: UiSession? = session
    private var reference: ViewRef<V>? = ref
    private var reservation: AutoCloseable? = null
    private var releaseHandle: AutoCloseable? = null
    private var currentToken: BindingToken? = null
    private var failureHandler: ((Throwable) -> Unit)? = onFailure
    private var parameterRetries = 0
    @Volatile private var closed = false
    private val stateValid: () -> Boolean = {
        !closed && version == queuedStateVersion && currentToken?.isCurrent() == true
    }
    private val stateApply: () -> Unit = { finishApplyState() }
    private val worker = LatestTextWork<Input, CharSequence>(background, Executor { task ->
        synchronized(postLock) {
            if (!closed) {
                val targetHandler = requireHandlerLocked()
                val message = Message.obtain(targetHandler, task)
                message.obj = postLock
                if (!targetHandler.sendMessage(message)) {
                    message.recycle()
                    error("Main looper rejected text result")
                }
            }
        }
    }, { input -> Platform28.calculate(input.text, input.params) }, ::finish)

    init {
        require(minimumLength > 0) { "PrecomputedTextBinding minimumLength must be positive, got $minimumLength" }
        val owned = session.reserveProperties(ref, setOf("text"))
        reservation = owned
        try {
            releaseHandle = session.onReleaseHandle(ref) { close() }
        } catch (failure: Throwable) {
            owned.close()
            reservation = null
            throw failure
        }
    }

    private fun requireHandlerLocked(): Handler {
        resolvedHandler?.let { return it }
        val current = TextMainHandler.current()
        resolvedHandler = current
        return current
    }

    /** Returns false when a normal setter was queued instead of precomputation. */
    fun submit(value: CharSequence): Boolean {
        val session = checkNotNull(owner) { "Binding closed: this PrecomputedTextBinding was already closed, so the call is refused. Create a new binding." }
        session.assertOwner()
        check(!closed) { "Binding closed: this PrecomputedTextBinding was already closed, so submit() is refused." }
        val ref = checkNotNull(reference) { "PrecomputedTextBinding ViewRef is unavailable" }
        val view = ref.get()
        val token = ref.token(resources = true)
        val hasFilters = !view.filters.isNullOrEmpty()
        val usePlainFallback = !enabled || Build.VERSION.SDK_INT < 28 || value !is String || value.length < minimumLength ||
            view is android.widget.EditText || hasFilters
        val currentVersion = ++version
        queuedStateVersion = 0L
        pendingStateText = null
        pendingStateInput?.computed = null
        pendingStateInput = null
        worker.invalidate()
        parameterRetries = 0
        currentToken = token
        if (usePlainFallback) {
            if (value is String && view !is android.widget.EditText && !hasFilters) {
                pendingStateText = value
                val result = session.scheduler.submitState(slot, isValid = stateValid, action = stateApply)
                if (result is SubmitResult.Rejected) {
                    pendingStateText = null
                    queuedStateVersion = 0L
                    failureHandler?.invoke(IllegalStateException("Text update rejected: ${result.reason}"))
                } else {
                    queuedStateVersion = currentVersion
                }
                return false
            }
            val copy: CharSequence = when {
                value is String -> value
                value.javaClass === SpannedString::class.java -> value
                value is Spanned -> SpannedString(value)
                else -> value.toString()
            }
            val valid: () -> Boolean = { !closed && token.isCurrent() && version == currentVersion }
            val result = session.scheduler.submitCommand(isValid = valid) { ref.get().text = copy }
            if (result is SubmitResult.Rejected) failureHandler?.invoke(IllegalStateException("Text update rejected: ${result.reason}"))
            return false
        }
        worker.submit(captureInput(view, value, currentVersion))
        return true
    }

    /** Explicitly invalidate when an external font or theme owner changes in place. */
    fun invalidate() {
        val session = checkNotNull(owner) { "Binding closed: this PrecomputedTextBinding was already closed, so the call is refused. Create a new binding." }
        session.assertOwner()
        check(!closed) { "Binding closed: this PrecomputedTextBinding was already closed, so invalidate() is refused." }
        version++
        queuedStateVersion = 0L
        pendingStateText = null
        pendingStateInput?.computed = null
        pendingStateInput = null
        currentToken = null
        worker.invalidate()
    }

    private fun finish(input: Input, output: Result<CharSequence>) {
        val session = owner ?: return
        session.assertOwner()
        val ref = reference ?: return
        val token = currentToken ?: return
        if (closed || version != input.version || !token.isCurrent()) return
        val failure = output.exceptionOrNull()
        if (failure != null) {
            failureHandler?.invoke(failure)
            return
        }
        val computed = output.getOrThrow()
        val view = ref.get()
        val capturedParams = checkParamsForFinish(view, input)
        if (capturedParams !== PARAMS_MATCHED) {
            if (parameterRetries < MAX_PARAMETER_RETRIES && Build.VERSION.SDK_INT >= 28 &&
                view !is android.widget.EditText && view.filters.isNullOrEmpty()
            ) {
                parameterRetries++
                worker.submit(captureInput(view, input.text, input.version, capturedParams))
            } else {
                applyPlain(session, input)
            }
            return
        }
        input.computed = computed
        pendingStateText = null
        pendingStateInput = input
        val result = session.scheduler.submitState(slot, isValid = stateValid, action = stateApply)
        if (result is SubmitResult.Rejected) {
            input.computed = null
            pendingStateInput = null
            queuedStateVersion = 0L
            failureHandler?.invoke(IllegalStateException("Text update rejected: ${result.reason}"))
        } else {
            queuedStateVersion = input.version
        }
    }

    private fun finishApplyState() {
        val ref = reference ?: return
        val plain = pendingStateText
        val input = pendingStateInput
        pendingStateText = null
        pendingStateInput = null
        queuedStateVersion = 0L
        if (plain != null) {
            ref.get().text = plain
            return
        }
        if (input == null) return
        val computed = input.computed
        input.computed = null
        // Parameters may still change before the frame; check zero-alloc config/direction fields
        // first and fall back to plain text if TextView rejects drifted paint metrics.
        val target = ref.get()
        if (computed != null && currentConfigMatches(target, input)) {
            try {
                target.text = computed
            } catch (_: IllegalArgumentException) {
                // TextView.setText(PrecomputedText) throws IAE if paint/metrics drifted despite
                // matching config; fall back to plain text so UiScheduler does not fault.
                target.text = input.text
            }
        } else {
            target.text = input.text
        }
    }

    private fun applyPlain(session: UiSession, input: Input) {
        pendingStateInput?.computed = null
        pendingStateInput = null
        pendingStateText = input.text
        val result = session.scheduler.submitState(slot, isValid = stateValid, action = stateApply)
        if (result is SubmitResult.Rejected) {
            pendingStateText = null
            queuedStateVersion = 0L
            failureHandler?.invoke(IllegalStateException("Text update rejected: ${result.reason}"))
        } else {
            queuedStateVersion = input.version
        }
    }

    private fun captureInput(view: V, text: String, versionToken: Long, reusedParams: Any? = null): Input {
        val resources = view.resources
        val config = resources.configuration
        val fontWeight = if (Build.VERSION.SDK_INT >= 31) Platform31.fontWeightAdjustment(config) else 0
        val lineBreakStyle = if (Build.VERSION.SDK_INT >= 33) Platform33.lineBreakStyle(view) else 0
        val lineBreakWordStyle = if (Build.VERSION.SDK_INT >= 33) Platform33.lineBreakWordStyle(view) else 0
        return Input(
            text = text,
            params = reusedParams ?: Platform28.params(view),
            fontScale = config.fontScale,
            uiMode = config.uiMode,
            layoutDirection = config.layoutDirection,
            locales = config.locales,
            fontWeightAdjustment = fontWeight,
            density = resources.displayMetrics.densityDpi,
            viewLayoutDirection = view.layoutDirection,
            textDirection = view.textDirection,
            lineBreakStyle = lineBreakStyle,
            lineBreakWordStyle = lineBreakWordStyle,
            version = versionToken,
        )
    }

    private fun checkParamsForFinish(view: V, input: Input): Any? {
        if (!currentConfigMatches(view, input)) return null
        val actualParams = Platform28.params(view)
        return if (Platform28.matches(actualParams, input.params)) PARAMS_MATCHED else actualParams
    }

    private fun currentConfigMatches(view: V, input: Input): Boolean {
        if (Build.VERSION.SDK_INT < 28 || view is android.widget.EditText || !view.filters.isNullOrEmpty()) return false
        val resources = view.resources
        val config = resources.configuration
        val fontWeight = if (Build.VERSION.SDK_INT >= 31) Platform31.fontWeightAdjustment(config) else 0
        val lineBreakStyle = if (Build.VERSION.SDK_INT >= 33) Platform33.lineBreakStyle(view) else 0
        val lineBreakWordStyle = if (Build.VERSION.SDK_INT >= 33) Platform33.lineBreakWordStyle(view) else 0
        return config.fontScale == input.fontScale &&
            config.uiMode == input.uiMode &&
            config.layoutDirection == input.layoutDirection &&
            config.locales == input.locales &&
            fontWeight == input.fontWeightAdjustment &&
            resources.displayMetrics.densityDpi == input.density &&
            view.layoutDirection == input.viewLayoutDirection &&
            view.textDirection == input.textDirection &&
            lineBreakStyle == input.lineBreakStyle &&
            lineBreakWordStyle == input.lineBreakWordStyle
    }

    override fun close() {
        val session = owner ?: return
        session.assertOwner()
        if (closed) return
        synchronized(postLock) {
            closed = true
            resolvedHandler?.removeCallbacksAndMessages(postLock)
        }
        version++
        queuedStateVersion = 0L
        pendingStateText = null
        pendingStateInput?.computed = null
        pendingStateInput = null
        worker.close()
        currentToken = null
        failureHandler = null
        reference = null
        owner = null
        val release = releaseHandle
        releaseHandle = null
        val owned = reservation
        reservation = null
        var failure: Throwable? = null
        if (release != null) {
            try { release.close() } catch (t: Throwable) { failure = t }
        }
        if (owned != null) {
            try { owned.close() } catch (t: Throwable) {
                if (failure == null) failure = t
                else if (t !== failure) failure.addSuppressed(t)
            }
        }
        failure?.let { throw it }
    }

    private companion object {
        private const val MAX_PARAMETER_RETRIES = 2
        private val PARAMS_MATCHED = Any()
    }

    // The object is private; submit() only creates work after an SDK 28 check.
    @SuppressLint("UseRequiresApi")
    @TargetApi(28)
    private object Platform28 {
        fun params(view: TextView): Any = view.textMetricsParams
        fun matches(actual: Any, expected: Any): Boolean {
            val current = actual as PrecomputedText.Params
            val saved = expected as PrecomputedText.Params
            return current == saved && (Build.VERSION.SDK_INT < 33 || Platform33.lineBreakMatches(current, saved))
        }
        fun calculate(text: String, params: Any): CharSequence = PrecomputedText.create(text, params as PrecomputedText.Params)
    }

    @SuppressLint("UseRequiresApi")
    @TargetApi(31)
    private object Platform31 {
        fun fontWeightAdjustment(config: Configuration): Int = config.fontWeightAdjustment
    }

    @SuppressLint("UseRequiresApi")
    @TargetApi(33)
    private object Platform33 {
        fun lineBreakMatches(current: PrecomputedText.Params, saved: PrecomputedText.Params): Boolean =
            current.lineBreakConfig == saved.lineBreakConfig
        fun lineBreakStyle(view: TextView): Int = view.lineBreakStyle
        fun lineBreakWordStyle(view: TextView): Int = view.lineBreakWordStyle
    }
}
