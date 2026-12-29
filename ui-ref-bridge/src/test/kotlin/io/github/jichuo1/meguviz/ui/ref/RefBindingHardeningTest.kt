// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.ref

import io.github.jichuo1.meguviz.ref.api.descriptor.MemberKind
import io.github.jichuo1.meguviz.ref.api.query.QuerySpec
import io.github.jichuo1.meguviz.ref.scope.CodeScope
import io.github.jichuo1.meguviz.ui.scheduler.UiScheduler
import io.github.jichuo1.meguviz.ui.testkit.VirtualFrameDriver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

/** Unit contracts for Wave 2 Ref bridge hardening (zero-arg operation, self-suppression, fatal promotion). */
class RefBindingHardeningTest {

    class Target {
        var pings = 0
        fun ping() { pings++ }
        fun sum(a: Int, b: Int): Int = a + b
    }

    @Test
    fun refMethodOperationHandlesZeroAndMultiArgCallsCleanly() {
        CodeScope.open(Target::class.java.classLoader).use { code ->
            val driver = VirtualFrameDriver()
            val scheduler = UiScheduler(driver, {}, maxFrameWorkNanos = Long.MAX_VALUE)
            RefBindingSession(code, {}, invalidated = scheduler::discardInvalid).use { binding ->
                val target = Target()
                val lease = binding.receiver(target)
                val ping = lease.method(QuerySpec.builder(Target::class.java, MemberKind.METHOD).name("ping").build())
                val sum = lease.method(
                    QuerySpec.builder(Target::class.java, MemberKind.METHOD)
                        .name("sum").parameters(Integer.TYPE, Integer.TYPE).build()
                )
                assertEquals(7, sum.invoke(3, 4))
                scheduler.submitBatch(listOf(ping.operation("ping-1"), ping.operation("ping-2")))
                driver.tick()
                assertEquals(2, target.pings)
            }
            scheduler.close()
        }
    }

    @Test
    fun refBindingSessionClosePreventsSelfSuppressionAndPromotesFatalError() {
        CodeScope.open(Target::class.java.classLoader).use { code ->
            val shared = IllegalStateException("same")
            val binding = RefBindingSession(code, {}, invalidated = { throw shared })
            val failure = assertThrows(IllegalStateException::class.java) { binding.close() }
            assertSame(shared, failure)
            assertEquals(0, failure.suppressed.size)
        }
        CodeScope.open(Target::class.java.classLoader).use { code ->
            val fatal = LinkageError("fatal")
            val binding = RefBindingSession(code, {}, invalidated = { throw fatal })
            binding.receiver(Target())
            assertEquals(1, binding.retainedHandleCount)
            val thrown = assertThrows(LinkageError::class.java) { binding.close() }
            assertSame(fatal, thrown)
            assertEquals(0, binding.retainedHandleCount)
        }
    }
}
