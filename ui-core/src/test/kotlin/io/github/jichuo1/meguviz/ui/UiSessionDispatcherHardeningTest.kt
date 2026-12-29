// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui

import io.github.jichuo1.meguviz.ui.scheduler.OwnerThreadDispatcher
import io.github.jichuo1.meguviz.ui.scheduler.SubmitResult
import io.github.jichuo1.meguviz.ui.scheduler.UiFrameDriver
import io.github.jichuo1.meguviz.ui.scheduler.UiScheduler
import io.github.jichuo1.meguviz.ui.testkit.VirtualFrameDriver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque

/**
 * Pure JVM contracts for Wave 3 F1a: [UiSession] preserves exact 1.0.0 binary constructors while
 * exposing `(CreationEnvironment, UiFrameDriver, OwnerThreadDispatcher?)` that reuses a non-null
 * upstream dispatcher directly for [UiScheduler] and off-thread [UiSession.requestClose] without
 * allocating or invoking `MainLooperCache` / `android.os.Handler`.
 */
class UiSessionDispatcherHardeningTest {

    @Test
    fun publicConstructorsPreserveLegacyBinaryShapeAndExposeThreeArgOverload() {
        val defaultMarker = Class.forName("kotlin.jvm.internal.DefaultConstructorMarker")
        assertNotNull(
            UiSession::class.java.getConstructor(
                CreationEnvironment::class.java,
                UiFrameDriver::class.java,
            ),
        )
        assertNotNull(
            UiSession::class.java.getConstructor(
                CreationEnvironment::class.java,
                UiFrameDriver::class.java,
                Int::class.javaPrimitiveType,
                defaultMarker,
            ),
        )
        assertNotNull(
            UiSession::class.java.getConstructor(
                CreationEnvironment::class.java,
                UiFrameDriver::class.java,
                OwnerThreadDispatcher::class.java,
            ),
        )
        // UiSession must retain ownerDispatcher directly and carry no redundant android.os.Handler field.
        val dispatcherField = UiSession::class.java.getDeclaredField("ownerDispatcher")
        assertSame(OwnerThreadDispatcher::class.java, dispatcherField.type)
        assertTrue(
            "UiSession must not hold an android.os.Handler field once unified on OwnerThreadDispatcher",
            UiSession::class.java.declaredFields.none { it.type.name == "android.os.Handler" },
        )
    }

    @Test
    fun nonNullOwnerDispatcherIsReusedDirectlyWithoutTouchingMainLooperCacheOrHandler() {
        val cacheClass = Class.forName("io.github.jichuo1.meguviz.ui.MainLooperCache")
        val cacheInstance = cacheClass.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
        val resolveMethod = cacheClass.getDeclaredMethod("resolveDispatcher", OwnerThreadDispatcher::class.java)
            .apply { isAccessible = true }
        val cachedLooperField = cacheClass.getDeclaredField("cachedLooper").apply { isAccessible = true }
        val cachedDispatcherField = cacheClass.getDeclaredField("cachedDispatcher").apply { isAccessible = true }

        val posted = ArrayDeque<Runnable>()
        val upstream = OwnerThreadDispatcher { runnable -> posted.addLast(runnable); true }

        // 1. Non-null upstream dispatcher returns the exact instance without touching Looper/Handler.
        val resolved = resolveMethod.invoke(cacheInstance, upstream)
        assertSame(upstream, resolved)
        assertNull("MainLooperCache must not touch Looper when upstream dispatcher is provided", cachedLooperField.get(cacheInstance))
        assertNull("MainLooperCache must not allocate a Handler dispatcher when upstream dispatcher is provided", cachedDispatcherField.get(cacheInstance))

        // 2. UiScheduler receives and dispatches async work directly through the upstream dispatcher.
        val driver = VirtualFrameDriver()
        val scheduler = UiScheduler(driver, {}, dispatcher = resolved as OwnerThreadDispatcher)
        val ran = mutableListOf<String>()
        assertEquals(SubmitResult.Accepted, scheduler.submitStateAsync("slot") { ran += "async" })
        assertEquals(1, posted.size)
        posted.removeFirst().run()
        driver.tick()
        assertEquals(listOf("async"), ran)
        scheduler.close()

        // 3. Off-thread requestClose() dispatches through the exact same upstream dispatcher.
        val supportClass = Class.forName("io.github.jichuo1.meguviz.ui.SessionSupport")
        val supportInstance = supportClass.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
        val postClose = supportClass.getDeclaredMethod(
            "postClose",
            OwnerThreadDispatcher::class.java,
            CloseRequest::class.java,
            Function0::class.java,
        ).apply { isAccessible = true }

        val receipt = CloseRequest()
        var closed = false
        postClose.invoke(supportInstance, upstream, receipt, { closed = true; receipt.completed = true })
        assertEquals(1, posted.size)
        posted.removeFirst().run()
        assertTrue(closed)
        assertTrue(receipt.completed)
        assertNull(receipt.failure)

        // Non-fatal failure is swallowed (retained in receipt); fatal Error propagates; refusal sets receipt.failure.
        val nonFatalReceipt = CloseRequest()
        postClose.invoke(supportInstance, upstream, nonFatalReceipt, { throw IllegalStateException("non-fatal") })
        posted.removeFirst().run()

        val fatalReceipt = CloseRequest()
        postClose.invoke(supportInstance, upstream, fatalReceipt, { throw LinkageError("fatal") })
        assertThrows(LinkageError::class.java) { posted.removeFirst().run() }

        val refusedReceipt = CloseRequest()
        val refusing = OwnerThreadDispatcher { false }
        postClose.invoke(supportInstance, refusing, refusedReceipt, { error("must not run") })
        assertTrue(refusedReceipt.failure is IllegalStateException)

        // When owner already completed close concurrently, a false or throwing post must not overwrite receipt.failure.
        val alreadyCompleted = CloseRequest().apply { completed = true }
        postClose.invoke(supportInstance, refusing, alreadyCompleted, { error("must not run") })
        assertNull("completed receipt must not be overwritten by post()==false", alreadyCompleted.failure)

        val throwingNonFatal = OwnerThreadDispatcher { throw IllegalStateException("post failed") }
        val nonFatalPostReceipt = CloseRequest()
        postClose.invoke(supportInstance, throwingNonFatal, nonFatalPostReceipt, { error("must not run") })
        assertEquals("post failed", nonFatalPostReceipt.failure?.message)

        postClose.invoke(supportInstance, throwingNonFatal, alreadyCompleted, { error("must not run") })
        assertNull("completed receipt must not be overwritten by throwing post()", alreadyCompleted.failure)

        val throwingFatal = OwnerThreadDispatcher { throw LinkageError("post fatal") }
        val fatalPostReceipt = CloseRequest()
        val invocationError = assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
            postClose.invoke(supportInstance, throwingFatal, fatalPostReceipt, { error("must not run") })
        }
        assertTrue(invocationError.cause is LinkageError)
        assertSame(invocationError.cause, fatalPostReceipt.failure)

        assertNull(cachedLooperField.get(cacheInstance))
        assertNull(cachedDispatcherField.get(cacheInstance))
    }
}
