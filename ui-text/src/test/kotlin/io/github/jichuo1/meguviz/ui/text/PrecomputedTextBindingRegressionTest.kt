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
        val (session, _, ref) = newSessionAndRef()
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

            // Plain String fallback uses state channel, never calls background executor.
            assertFalse(binding.submit("short"))
            assertEquals(0, bgInvocations)
            assertEquals(1, session.scheduler.pendingStateCount)

            // Exact SpannedString does not call SpannedString(CharSequence) constructor (which would fail on JVM stub!).
            val exactSpanned = allocateUnsafe(SpannedString::class.java) as SpannedString
            assertFalse(binding.submit(exactSpanned))
            assertEquals(0, bgInvocations)
            assertEquals(1, session.scheduler.pendingCommandCount)

            binding.invalidate()
            assertEquals(0, session.scheduler.pendingStateCount)
            assertEquals(0, session.scheduler.pendingCommandCount)

            // Closing releases "text" reservation cleanly.
            binding.close()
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
}
