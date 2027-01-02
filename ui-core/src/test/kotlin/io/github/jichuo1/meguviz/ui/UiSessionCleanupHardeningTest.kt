// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host regression tests for [UiSession]'s intrusive `CleanupChain` verifying that reentrant
 * `unlink()` calls during LIFO teardown (e.g. `PrecomputedTextBinding` or `LumenUiBridge` closing
 * its `reserveProperties` lease inside `onRelease`) never truncate earlier cleanups or leave
 * zombie tails behind.
 */
class UiSessionCleanupHardeningTest {

    @Test
    fun reentrantUnlinkDuringDrainStillExecutesAllEarlierCleanupsAndLeavesEmptyChain() {
        val chainClass = Class.forName("io.github.jichuo1.meguviz.ui.UiSession\$CleanupChain")
        val entryClass = Class.forName("io.github.jichuo1.meguviz.ui.UiSession\$CleanupEntry")
        val chain = chainClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        val add = chainClass.getDeclaredMethod("add", Function0::class.java).apply { isAccessible = true }
        val drain = chainClass.getDeclaredMethod("drain").apply { isAccessible = true }
        val unlink = entryClass.getDeclaredMethod("unlink").apply { isAccessible = true }
        val headField = chainClass.getDeclaredField("head").apply { isAccessible = true }
        val tailField = chainClass.getDeclaredField("tail").apply { isAccessible = true }

        val log = mutableListOf<String>()

        // Exact production registration sequence from LumenUiBridge / PrecomputedTextBinding:
        // e0 = PropertyBinding, e1 = click listener, e2 = reserveProperties lease,
        // e3 = onRelease { lease.close() -> e2.unlink() }.
        var e2: Any? = null
        var e2Closed = false
        val closeE2 = {
            if (!e2Closed) {
                e2Closed = true
                unlink.invoke(e2!!)
                log += "reserveProperties"
            }
        }

        add.invoke(chain, { log += "propertyBinding" })
        add.invoke(chain, { log += "click" })
        e2 = add.invoke(chain, closeE2)
        add.invoke(chain, {
            log += "onRelease:start"
            closeE2()
            log += "onRelease:end"
        })

        val failures = drain.invoke(chain)
        assertNull(failures)
        assertEquals(
            listOf("onRelease:start", "reserveProperties", "onRelease:end", "click", "propertyBinding"),
            log,
        )
        assertNull("chain head must remain null after drain (no zombie write-back)", headField.get(chain))
        assertNull("chain tail must remain null after drain (no zombie write-back)", tailField.get(chain))

        // Rebind scenario: adding a fresh cleanup after drain works cleanly without stale entries.
        log.clear()
        add.invoke(chain, { log += "after-rebind" })
        assertNull(drain.invoke(chain))
        assertEquals(listOf("after-rebind"), log)
        assertTrue(headField.get(chain) == null && tailField.get(chain) == null)
    }

    @Test
    fun explicitUnlinkBeforeDrainRemovesOnlyTargetEntryAndPreservesRemainingOrder() {
        val chainClass = Class.forName("io.github.jichuo1.meguviz.ui.UiSession\$CleanupChain")
        val entryClass = Class.forName("io.github.jichuo1.meguviz.ui.UiSession\$CleanupEntry")
        val chain = chainClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        val add = chainClass.getDeclaredMethod("add", Function0::class.java).apply { isAccessible = true }
        val drain = chainClass.getDeclaredMethod("drain").apply { isAccessible = true }
        val unlink = entryClass.getDeclaredMethod("unlink").apply { isAccessible = true }

        val log = mutableListOf<String>()
        add.invoke(chain, { log += "first" })
        val middle = add.invoke(chain, { log += "middle" })
        add.invoke(chain, { log += "last" })

        unlink.invoke(middle)
        assertNull(drain.invoke(chain))
        assertEquals(listOf("last", "first"), log)
    }

    @Test
    fun reattachSucceedsAfterFaultedDetachAndExplicitRecoverButStillRejectsFaulted() {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
        val context = allocate.invoke(unsafe, android.content.ContextWrapper::class.java) as android.content.Context
        val driver = io.github.jichuo1.meguviz.ui.testkit.VirtualFrameDriver()
        val dispatcher = io.github.jichuo1.meguviz.ui.scheduler.OwnerThreadDispatcher { true }
        val ctor = UiSession::class.java.getDeclaredConstructor(
            CreationEnvironment::class.java,
            io.github.jichuo1.meguviz.ui.scheduler.UiFrameDriver::class.java,
            Thread::class.java,
            io.github.jichuo1.meguviz.ui.scheduler.OwnerThreadDispatcher::class.java,
        ).apply { isAccessible = true }
        val session = ctor.newInstance(CreationEnvironment(context), driver, Thread.currentThread(), dispatcher)
        try {
            // Fault the scheduler while session is ACTIVE.
            session.scheduler.submitCommand { error("boom") }
            driver.tick()
            assertEquals(io.github.jichuo1.meguviz.ui.scheduler.SchedulerState.FAULTED, session.scheduler.state)

            // Detach while FAULTED leaves scheduler FAULTED and session DETACHED.
            session.detach()
            assertEquals(SessionState.DETACHED, session.state)
            assertEquals(io.github.jichuo1.meguviz.ui.scheduler.SchedulerState.FAULTED, session.scheduler.state)

            // Reattach while still FAULTED must remain refused.
            val refused = org.junit.Assert.assertThrows(IllegalStateException::class.java) { session.reattach() }
            assertTrue("reattach refusal must mention paused/recovered and FAULTED: ${refused.message}",
                refused.message?.contains("paused") == true && refused.message?.contains("FAULTED") == true)
            assertEquals(SessionState.DETACHED, session.state)

            // Explicitly recover the scheduler, then reattach must succeed and advance attachDomain.
            val attachDomainField = UiSession::class.java.getDeclaredField("attachDomain").apply { isAccessible = true }
            val beforeAttach = (attachDomainField.get(session) as EpochDomain).token()
            session.scheduler.recover()
            assertEquals(io.github.jichuo1.meguviz.ui.scheduler.SchedulerState.ACTIVE, session.scheduler.state)
            session.reattach()
            assertEquals(SessionState.ACTIVE, session.state)
            val afterAttach = (attachDomainField.get(session) as EpochDomain).token()
            assertTrue("reattach must advance attachDomain", beforeAttach != afterAttach)
        } finally {
            session.scheduler.close()
        }
    }
}
