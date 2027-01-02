// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.text

import android.content.Context
import android.content.ContextWrapper
import android.text.InputFilter
import android.text.SpannedString
import android.util.LongSparseArray
import android.view.View
import android.widget.TextView
import io.github.jichuo1.meguviz.ui.ComponentType
import io.github.jichuo1.meguviz.ui.CreationEnvironment
import io.github.jichuo1.meguviz.ui.NativeOwnership
import io.github.jichuo1.meguviz.ui.UiSession
import io.github.jichuo1.meguviz.ui.ViewRef
import io.github.jichuo1.meguviz.ui.scheduler.FrameBudget
import io.github.jichuo1.meguviz.ui.scheduler.FrameTicket
import io.github.jichuo1.meguviz.ui.scheduler.OwnerThreadDispatcher
import io.github.jichuo1.meguviz.ui.scheduler.UiFrameDriver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.util.concurrent.Executor

/**
 * Hardcore Wave 2 regression tests for PrecomputedTextBinding lazy MainLooper construction,
 * property reservation lifecycle, plain fallback non-cloning, LatestTextWork volatile barrier,
 * and compiled setText(PrecomputedText) IllegalArgumentException fallback guard.
 */
class PrecomputedTextBindingRegressionTest {

    private class FakeDriver : UiFrameDriver {
        override val owner = "test.text"
        var pending: ((FrameBudget) -> Unit)? = null
        override fun requestFrame(callback: (FrameBudget) -> Unit): FrameTicket {
            pending = callback
            return FrameTicket { if (pending === callback) pending = null }
        }
    }

    private class FakeTextView : TextView(null) {
        override fun getFilters(): Array<InputFilter> = emptyArray()
    }

    private class FakeLongSparseArray<E> : LongSparseArray<E>() {
        private val map = LinkedHashMap<Long, E>()
        override fun put(key: Long, value: E) { map[key] = value }
        override fun get(key: Long): E? = map[key]
        override fun remove(key: Long) { map.remove(key) }
        override fun size(): Int = map.size
        override fun keyAt(index: Int): Long = map.keys.elementAt(index)
        override fun valueAt(index: Int): E = map.values.elementAt(index)
        override fun clear() { map.clear() }
    }

    private fun allocateUnsafe(clazz: Class<*>): Any {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, clazz)!!
    }

    @Suppress("UNCHECKED_CAST")
    private fun newSessionAndRef(): Triple<UiSession, FakeDriver, ViewRef<TextView>> {
        val context = allocateUnsafe(ContextWrapper::class.java) as Context
        val driver = FakeDriver()
        val ctor = UiSession::class.java.getDeclaredConstructor(
            CreationEnvironment::class.java,
            UiFrameDriver::class.java,
            Thread::class.java,
            OwnerThreadDispatcher::class.java,
        ).apply { isAccessible = true }
        val session = ctor.newInstance(
            CreationEnvironment(context),
            driver,
            Thread.currentThread(),
            OwnerThreadDispatcher { true },
        )
        val fakeNodes = allocateUnsafe(FakeLongSparseArray::class.java) as FakeLongSparseArray<*>
        FakeLongSparseArray::class.java.getDeclaredField("map").apply { isAccessible = true }
            .set(fakeNodes, LinkedHashMap<Long, Any>())
        UiSession::class.java.getDeclaredField("nodes").apply { isAccessible = true }.set(session, fakeNodes)
        val view = allocateUnsafe(FakeTextView::class.java) as FakeTextView
        val registerMethod = UiSession::class.java.declaredMethods
            .first { it.name.startsWith("register") && it.parameterCount == 5 }
            .apply { isAccessible = true }
        val ref = registerMethod.invoke(
            session,
            view,
            null,
            "label",
            ComponentType("test.text", TextView::class.java),
            NativeOwnership.BORROWED,
        ) as ViewRef<TextView>
        return Triple(session, driver, ref)
    }

    @Test
    fun constructsLazilyWithoutMainLooperReservesTextAndQueuesPlainFallbacksWithoutCloning() {
        val (session, driver, ref) = newSessionAndRef()
        var bgInvocations = 0
        val background = Executor { bgInvocations++; it.run() }
        try {
            val binding = PrecomputedTextBinding(
                session = session,
                ref = ref,
                background = background,
                onFailure = { throw AssertionError(it) },
                enabled = true,
                minimumLength = 16,
            )
            // Lazy Handler resolution: must stay null until background actually posts a result.
            val handlerField = PrecomputedTextBinding::class.java.getDeclaredField("resolvedHandler")
                .apply { isAccessible = true }
            assertNull("MainLooper Handler must stay lazy on construction", handlerField.get(binding))

            // Property "text" is exclusively reserved.
            assertThrows(IllegalStateException::class.java) {
                session.reserveProperties(ref, setOf("text"))
            }

            // Unrelated scheduler entry tracks whether binding.invalidate() triggers a global sweep.
            var unrelatedValidChecks = 0
            session.scheduler.submitState("unrelated", isValid = { unrelatedValidChecks++; true }) {}

            // Plain String fallback uses state channel, never calls background executor.
            assertFalse(binding.submit("short"))
            assertEquals(0, bgInvocations)
            assertEquals(2, session.scheduler.pendingStateCount)

            // Exact SpannedString does not call SpannedString(CharSequence) constructor (which would fail on JVM stub!).
            val exactSpanned = allocateUnsafe(SpannedString::class.java) as SpannedString
            assertFalse(binding.submit(exactSpanned))
            assertEquals(0, bgInvocations)
            assertEquals(1, session.scheduler.pendingCommandCount)

            // invalidate() advances version in O(1) without calling global scheduler.discardInvalid().
            binding.invalidate()
            assertEquals("invalidate() must not sweep unrelated scheduler entries", 0, unrelatedValidChecks)

            // On the next frame drain, invalidated text entries are discarded as stale without writing to view.
            driver.pending!!.invoke(FrameBudget(0L))
            assertEquals(0, session.scheduler.pendingStateCount)
            assertEquals(0, session.scheduler.pendingCommandCount)
            assertEquals(1L, session.scheduler.counters.appliedOperations)
            assertEquals(2L, session.scheduler.counters.staleOperations)

            // Closing releases "text" reservation cleanly and unlinks without sweeping unrelated items.
            unrelatedValidChecks = 0
            session.scheduler.submitState("unrelated2", isValid = { unrelatedValidChecks++; true }) {}
            binding.close()
            assertEquals("close() must not sweep unrelated scheduler entries", 0, unrelatedValidChecks)
            session.reserveProperties(ref, setOf("text")).close()
        } finally {
            session.close()
        }
    }

    @Test
    fun latestTextWorkPublishesComputedVolatileFlagBeforeOwnerExecute() {
        val bgTasks = java.util.ArrayDeque<Runnable>()
        val observedFlagsBeforeOwner = mutableListOf<Int>()
        val slotClass = Class.forName("io.github.jichuo1.meguviz.ui.text.TextExecutionSlot")
        val flagsField = slotClass.getDeclaredField("flags").apply { isAccessible = true }
        val flagsClass = Class.forName("io.github.jichuo1.meguviz.ui.text.TextSlotFlags")
        val computedBit = flagsClass.getDeclaredField("COMPUTED").apply { isAccessible = true }.getInt(null)
        lateinit var work: LatestTextWork<Int, Int>
        val runningField = LatestTextWork::class.java.getDeclaredField("running").apply { isAccessible = true }
        work = LatestTextWork(
            background = Executor { bgTasks.addLast(it) },
            owner = Executor {
                val slot = runningField.get(work)!!
                observedFlagsBeforeOwner += flagsField.getInt(slot)
                it.run()
            },
            calculate = { it + 1 },
            onComplete = { _, _ -> },
        )
        work.submit(41)
        val t = Thread { bgTasks.removeFirst().run() }
        t.start()
        t.join(5_000)
        assertEquals(1, observedFlagsBeforeOwner.size)
        assertTrue(
            "TextSlotFlags.COMPUTED volatile release barrier must be set before owner.execute",
            (observedFlagsBeforeOwner[0] and computedBit) != 0,
        )
        work.close()
    }

    @Test
    fun finishSchedulerActionHandlesIllegalArgumentExceptionFromSetTextPrecomputedFallback() {
        // Verify the compiled bytecode of PrecomputedTextBinding contains an explicit exception
        // handler catching java/lang/IllegalArgumentException inside the finish$lambda action
        // (guarding TextView.setText(PrecomputedText) against paint/metric drift).
        val stream = PrecomputedTextBinding::class.java.getResourceAsStream("PrecomputedTextBinding.class")
            ?: throw AssertionError("PrecomputedTextBinding.class resource missing")
        val caughtInFinishLambda = stream.use { input ->
            val data = DataInputStream(input)
            assertEquals(0xCAFEBABE.toInt(), data.readInt())
            data.readUnsignedShort() // minor
            data.readUnsignedShort() // major
            val cpCount = data.readUnsignedShort()
            val utf8 = HashMap<Int, String>()
            val classNameIndex = HashMap<Int, Int>()
            var idx = 1
            while (idx < cpCount) {
                when (val tag = data.readUnsignedByte()) {
                    1 -> utf8[idx] = data.readUTF()
                    3, 4 -> data.skipBytes(4)
                    5, 6 -> { data.skipBytes(8); idx++ }
                    7 -> classNameIndex[idx] = data.readUnsignedShort()
                    8, 16, 19, 20 -> data.skipBytes(2)
                    9, 10, 11, 12, 17, 18 -> data.skipBytes(4)
                    15 -> data.skipBytes(3)
                    else -> error("Unsupported constant pool tag $tag")
                }
                idx++
            }
            data.skipBytes(6) // access, this, super
            val interfaces = data.readUnsignedShort()
            data.skipBytes(interfaces * 2)
            val fields = data.readUnsignedShort()
            repeat(fields) {
                data.skipBytes(6)
                val attrs = data.readUnsignedShort()
                repeat(attrs) { data.skipBytes(2); data.skipBytes(data.readInt()) }
            }
            var foundIaeCatch = false
            val methods = data.readUnsignedShort()
            repeat(methods) {
                data.skipBytes(2) // access
                val name = utf8[data.readUnsignedShort()] ?: ""
                data.skipBytes(2) // descriptor
                val attrs = data.readUnsignedShort()
                repeat(attrs) {
                    val attrName = utf8[data.readUnsignedShort()] ?: ""
                    val attrLen = data.readInt()
                    if (attrName == "Code" && name.contains("finish")) {
                        val bytes = ByteArray(attrLen)
                        data.readFully(bytes)
                        val codeIn = DataInputStream(bytes.inputStream())
                        codeIn.skipBytes(4) // max_stack, max_locals
                        val codeLen = codeIn.readInt()
                        codeIn.skipBytes(codeLen)
                        val exTableLen = codeIn.readUnsignedShort()
                        repeat(exTableLen) {
                            codeIn.skipBytes(6) // start_pc, end_pc, handler_pc
                            val catchType = codeIn.readUnsignedShort()
                            val caughtClass = classNameIndex[catchType]?.let { utf8[it] }
                            if (caughtClass == "java/lang/IllegalArgumentException") {
                                foundIaeCatch = true
                            }
                        }
                    } else {
                        data.skipBytes(attrLen)
                    }
                }
            }
            foundIaeCatch
        }
        assertTrue(
            "PrecomputedTextBinding.finish state action must catch IllegalArgumentException and fall back to plain text",
            caughtInFinishLambda,
        )
    }

    @Test
    fun defaultConstructorKeepsEnabledFalseReusesStateClosuresAndUnlinksReleaseHandleOnClose() {
        val (session, driver, ref) = newSessionAndRef()
        val background = Executor { it.run() }
        val failures = mutableListOf<Throwable>()
        try {
            // Default 6-arg constructor must keep enabled = false and minimumLength = 256.
            val defaultBinding = PrecomputedTextBinding(session, ref, background, { failures += it })
            val enabledField = PrecomputedTextBinding::class.java.getDeclaredField("enabled").apply { isAccessible = true }
            val minLenField = PrecomputedTextBinding::class.java.getDeclaredField("minimumLength").apply { isAccessible = true }
            assertFalse("default constructor must keep enabled=false", enabledField.getBoolean(defaultBinding))
            assertEquals(256, minLenField.getInt(defaultBinding))

            // Repeated plain-String submits reuse cached stateValid/stateApply closures and coalesce in-place.
            val stateValidField = PrecomputedTextBinding::class.java.getDeclaredField("stateValid").apply { isAccessible = true }
            val stateApplyField = PrecomputedTextBinding::class.java.getDeclaredField("stateApply").apply { isAccessible = true }
            val validBefore = stateValidField.get(defaultBinding)
            val applyBefore = stateApplyField.get(defaultBinding)
            assertFalse(defaultBinding.submit("first"))
            assertFalse(defaultBinding.submit("second"))
            assertEquals(1, session.scheduler.pendingStateCount)
            assertEquals(validBefore, stateValidField.get(defaultBinding))
            assertEquals(applyBefore, stateApplyField.get(defaultBinding))

            // A rejected submit while paused must invalidate the prior queued entry so resume cannot apply stale text.
            session.scheduler.pause(clearPending = false)
            assertFalse(defaultBinding.submit("rejected-while-paused"))
            assertEquals(1, failures.size)
            session.scheduler.resume()
            driver.pending!!.invoke(FrameBudget(0L))
            assertEquals(0L, session.scheduler.counters.appliedOperations)
            assertEquals(1L, session.scheduler.counters.staleOperations)
            defaultBinding.close()

            // Repeated create/close cycles must unlink onReleaseHandle entries so node.cleanup does not accumulate.
            repeat(20) {
                val transient = PrecomputedTextBinding(session, ref, background, { throw AssertionError(it) })
                transient.close()
            }
            val nodesField = UiSession::class.java.getDeclaredField("nodes").apply { isAccessible = true }
            val nodes = nodesField.get(session) as LongSparseArray<*>
            val node = nodes.valueAt(0)!!
            val cleanupField = node.javaClass.getDeclaredField("cleanup").apply { isAccessible = true }
            val cleanupChain = cleanupField.get(node)
            if (cleanupChain != null) {
                val headField = cleanupChain.javaClass.getDeclaredField("head").apply { isAccessible = true }
                assertNull("manual PrecomputedTextBinding.close() must unlink all CleanupChain entries", headField.get(cleanupChain))
            }
        } finally {
            session.close()
        }
    }
}
