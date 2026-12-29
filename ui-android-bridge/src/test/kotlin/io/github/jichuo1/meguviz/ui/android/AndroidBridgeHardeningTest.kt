// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.android

import io.github.jichuo1.meguviz.android.runtime.core.OwnerDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit contracts for Wave 2/3 Android bridge hardening (FrameRequestSlot & closeAll). */
class AndroidBridgeHardeningTest {

    private val ownerDispatcher = object : OwnerDispatcher {
        private val owner = Thread.currentThread()
        override fun isOwnerThread(): Boolean = Thread.currentThread() === owner
        override fun post(callback: Runnable): Boolean = error("unused")
        override fun remove(callback: Runnable) = Unit
    }

    @Test
    fun closeAllPromotesFatalErrorAndPreventsSelfSuppression() {
        val shared = IllegalStateException("same")
        val sameThrown = assertThrows(IllegalStateException::class.java) {
            closeAll(listOf({ throw shared }, { throw shared }))
        }
        assertSame(shared, sameThrown)
        assertEquals(0, sameThrown.suppressed.size)

        val nonFatal = IllegalStateException("non-fatal")
        val fatal = LinkageError("fatal")
        val promoted = assertThrows(LinkageError::class.java) {
            closeAll(listOf({ throw nonFatal }, { throw fatal }))
        }
        assertSame(fatal, promoted)
        assertEquals(1, promoted.suppressed.size)
        assertSame(nonFatal, promoted.suppressed[0])
    }

    @Test
    fun frameRequestSlotGuardsGenerationsAndRollback() {
        val slot = FrameRequestSlot(ownerDispatcher, "meguviz-android.window")
        var cancels = 0
        val onCancel = Runnable { cancels++ }

        val g1 = slot.beginRequest { }
        val t1 = slot.createTicket(g1, onCancel)
        assertTrue(slot.hasPending())
        assertNotNull(slot.takePending())
        assertFalse(slot.hasPending())

        val g2 = slot.beginRequest { }
        val t2 = slot.createTicket(g2, onCancel)
        // Stale ticket from generation 1 must not cancel generation 2.
        t1.cancel()
        assertEquals(0, cancels)
        assertTrue(slot.hasPending())

        t2.cancel()
        assertEquals(1, cancels)
        assertFalse(slot.hasPending())
        assertNull(slot.takePending())

        val g3 = slot.beginRequest { }
        slot.rollbackRequest(g3)
        assertFalse(slot.hasPending())
    }

    @Test
    fun staleDeliveredTicketFromFrame1CannotCancelFrame3OrLaterRequests() {
        val slot = FrameRequestSlot(ownerDispatcher, "meguviz-android.runtime")
        var cancels = 0
        val onCancel = Runnable { cancels++ }

        // Frame 1: retain its ticket without cancelling on Frame 2.
        val g1 = slot.beginRequest { }
        val t1 = slot.createTicket(g1, onCancel)
        assertNotNull(slot.takePending())

        // Frame 2: deliver normally.
        val g2 = slot.beginRequest { }
        val t2 = slot.createTicket(g2, onCancel)
        assertNotSame(t1, t2)
        assertNotNull(slot.takePending())

        // Frame 3: pending — cancelling the retained Frame 1 ticket must be a strict no-op.
        val g3 = slot.beginRequest { }
        val t3 = slot.createTicket(g3, onCancel)
        assertNotSame(t1, t3)
        assertNotSame(t2, t3)
        t1.cancel()
        t2.cancel()
        assertEquals(0, cancels)
        assertTrue(slot.hasPending())
        assertNotNull(slot.takePending())

        // Cancelled, cleared, and rolled-back tickets also stay inert across subsequent frames.
        val gCancelled = slot.beginRequest { }
        val cancelled = slot.createTicket(gCancelled, onCancel)
        cancelled.cancel()
        assertEquals(1, cancels)

        val gCleared = slot.beginRequest { }
        val cleared = slot.createTicket(gCleared, onCancel)
        slot.clear()

        val gRolled = slot.beginRequest { }
        val rolled = slot.createTicket(gRolled, onCancel)
        slot.rollbackRequest(gRolled)

        val gLive = slot.beginRequest { }
        val live = slot.createTicket(gLive, onCancel)
        assertNotSame(cancelled, live)
        assertNotSame(cleared, live)
        assertNotSame(rolled, live)
        t1.cancel()
        cancelled.cancel()
        cleared.cancel()
        rolled.cancel()
        assertEquals(1, cancels)
        assertTrue(slot.hasPending())
        assertNotNull(slot.takePending())
    }

    @Test
    fun windowFrameDriverAndOpenFrameDriverFactoriesArePubliclyAccessible() {
        val driverClass = AndroidWindowFrameDriver::class.java
        assertTrue(java.lang.reflect.Modifier.isPublic(driverClass.modifiers))
        assertNotNull(driverClass.getMethod("isClosed"))
        assertNotNull(driverClass.getMethod("onClose", Function0::class.java))
        assertNotNull(driverClass.getMethod("setAttached", Boolean::class.javaPrimitiveType))

        val companionClass = AndroidUiBinding.Companion::class.java
        assertNotNull(
            companionClass.getMethod(
                "openFrameDriver",
                io.github.jichuo1.meguviz.android.window.WindowSession::class.java,
                android.view.View::class.java,
            ),
        )
        assertNotNull(
            companionClass.getMethod(
                "openFrameDriver",
                io.github.jichuo1.meguviz.android.window.WindowSession::class.java,
                Any::class.java,
                Boolean::class.javaPrimitiveType,
            ),
        )
    }
}
