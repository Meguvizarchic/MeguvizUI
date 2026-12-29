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
import io.github.jichuo1.meguviz.ui.EpochDomain
import io.github.jichuo1.meguviz.ui.EpochToken
import io.github.jichuo1.meguviz.ui.UiSession
import io.github.jichuo1.meguviz.ui.ViewRef
import io.github.jichuo1.meguviz.ui.scheduler.SubmitResult
import java.util.concurrent.Executor

private object TextMainHandler {
    @Volatile private var cachedLooper: Looper? = null
    @Volatile private var cachedHandler: Handler? = null

    fun current(): Handler {
        val main = Looper.getMainLooper()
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
        val version: EpochToken,
    )
    private val handler = TextMainHandler.current()
    private val postLock = Any()
    private val version = EpochDomain()
    private val slot = Any()
    private var owner: UiSession? = session
    private var reference: ViewRef<V>? = ref
    private var reservation: AutoCloseable? = null
    private var currentToken: BindingToken? = null
    private var failureHandler: ((Throwable) -> Unit)? = onFailure
    private var parameterRetries = 0
    @Volatile private var closed = false
    private val worker = LatestTextWork<Input, CharSequence>(background, Executor { task ->
        synchronized(postLock) {
            if (!closed) {
                val message = Message.obtain(handler, task)
                message.obj = postLock
                check(handler.sendMessage(message)) { "Main looper rejected text result" }
            }
        }
    }, { input -> Platform28.calculate(input.text, input.params) }, ::finish)

    init {
        require(minimumLength > 0)
        val owned = session.reserveProperties(ref, setOf("text"))
        reservation = owned
        try { session.onRelease(ref) { closeInternal(discardFromScheduler = false) } } catch (failure: Throwable) {
            owned.close()
            reservation = null
            throw failure
        }
    }

    /** Returns false when a normal setter was queued instead of precomputation. */
    fun submit(value: CharSequence): Boolean {
        val session = checkNotNull(owner) { "Binding closed: this PrecomputedTextBinding was already closed, so the call is refused. Create a new binding." }
        session.assertOwner()
        check(!closed)
        version.advance()
        val currentVersion = version.token()
        worker.invalidate()
        parameterRetries = 0
        val ref = checkNotNull(reference)
        val view = ref.get()
        val token = ref.token(resources = true)
        currentToken = token
        if (!enabled || Build.VERSION.SDK_INT < 28 || value !is String || value.length < minimumLength ||
            view is android.widget.EditText || view.filters.isNotEmpty()) {
            val copy = if (value is Spanned) SpannedString(value) else value.toString()
            val valid: () -> Boolean = { !closed && token.isCurrent() && version.token() == currentVersion }
            val result = if (value is String && view !is android.widget.EditText && view.filters.isEmpty()) {
                session.scheduler.submitState(slot, isValid = valid) { ref.get().text = copy }
            } else session.scheduler.submitCommand(isValid = valid) { ref.get().text = copy }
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
        check(!closed)
        version.advance()
        currentToken = null
        worker.invalidate()
        session.scheduler.discardInvalid()
    }

    private fun finish(input: Input, output: Result<CharSequence>) {
        val session = owner ?: return
        session.assertOwner()
        val ref = reference ?: return
        val token = currentToken ?: return
        if (closed || version.token() != input.version || !token.isCurrent()) return
        val failure = output.exceptionOrNull()
        if (failure != null) {
            failureHandler?.invoke(failure)
            return
        }
        val computed = output.getOrThrow()
        val view = ref.get()
        if (!currentParamsMatch(view, input)) {
            if (parameterRetries < MAX_PARAMETER_RETRIES && Build.VERSION.SDK_INT >= 28 &&
                view !is android.widget.EditText && view.filters.isEmpty()) {
                parameterRetries++
                worker.submit(captureInput(view, input.text, input.version))
            } else applyPlain(session, ref, token, input)
            return
        }
        val result = session.scheduler.submitState(slot, isValid = {
            !closed && version.token() == input.version && token.isCurrent()
        }) {
            // Parameters may still change before the frame; the setter keeps the latest text correct.
            val target = ref.get()
            target.text = if (currentParamsMatch(target, input)) computed else input.text
        }
        if (result is SubmitResult.Rejected) failureHandler?.invoke(IllegalStateException("Text update rejected: ${result.reason}"))
    }

    private fun applyPlain(session: UiSession, ref: ViewRef<V>, token: BindingToken, input: Input) {
        val result = session.scheduler.submitState(slot, isValid = {
            !closed && version.token() == input.version && token.isCurrent()
        }) { ref.get().text = input.text }
        if (result is SubmitResult.Rejected) failureHandler?.invoke(IllegalStateException("Text update rejected: ${result.reason}"))
    }

    private fun captureInput(view: V, text: String, versionToken: EpochToken): Input {
        val resources = view.resources
        val config = resources.configuration
        val fontWeight = if (Build.VERSION.SDK_INT >= 31) Platform31.fontWeightAdjustment(config) else 0
        return Input(
            text = text,
            params = Platform28.params(view),
            fontScale = config.fontScale,
            uiMode = config.uiMode,
            layoutDirection = config.layoutDirection,
            locales = config.locales,
            fontWeightAdjustment = fontWeight,
            density = resources.displayMetrics.densityDpi,
            version = versionToken,
        )
    }

    private fun currentParamsMatch(view: V, input: Input): Boolean {
        if (Build.VERSION.SDK_INT < 28 || view is android.widget.EditText || view.filters.isNotEmpty()) return false
        val resources = view.resources
        val config = resources.configuration
        val fontWeight = if (Build.VERSION.SDK_INT >= 31) Platform31.fontWeightAdjustment(config) else 0
        return config.fontScale == input.fontScale &&
            config.uiMode == input.uiMode &&
            config.layoutDirection == input.layoutDirection &&
            config.locales == input.locales &&
            fontWeight == input.fontWeightAdjustment &&
            resources.displayMetrics.densityDpi == input.density &&
            Platform28.matches(Platform28.params(view), input.params)
    }

    override fun close() = closeInternal(discardFromScheduler = true)

    private fun closeInternal(discardFromScheduler: Boolean) {
        val session = owner ?: return
        session.assertOwner()
        if (closed) return
        synchronized(postLock) {
            closed = true
            handler.removeCallbacksAndMessages(postLock)
        }
        version.advance()
        worker.close()
        currentToken = null
        failureHandler = null
        reference = null
        owner = null
        val owned = reservation
        reservation = null
        try { owned?.close() } finally {
            if (discardFromScheduler) session.scheduler.discardInvalid()
        }
    }

    private companion object { private const val MAX_PARAMETER_RETRIES = 2 }

    // The object is private; submit() only creates work after an SDK 28 check.
    @SuppressLint("UseRequiresApi")
    @TargetApi(28)
    private object Platform28 {
        fun params(view: TextView): Any = view.textMetricsParams
        fun matches(actual: Any, expected: Any): Boolean {
            val current = actual as PrecomputedText.Params
            val saved = expected as PrecomputedText.Params
            return current == saved && (Build.VERSION.SDK_INT < 33 || current.lineBreakConfig == saved.lineBreakConfig)
        }
        fun calculate(text: String, params: Any): CharSequence = PrecomputedText.create(text, params as PrecomputedText.Params)
    }

    @SuppressLint("UseRequiresApi")
    @TargetApi(31)
    private object Platform31 {
        fun fontWeightAdjustment(config: Configuration): Int = config.fontWeightAdjustment
    }
}
