// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui

import android.content.Context
import android.content.ContextWrapper
import android.util.LongSparseArray
import android.view.View
import android.view.ViewTreeObserver
import io.github.jichuo1.meguviz.ui.extensions.ExtensionDescriptor
import io.github.jichuo1.meguviz.ui.extensions.FactoryRegistration
import io.github.jichuo1.meguviz.ui.extensions.RegistrySnapshot
import io.github.jichuo1.meguviz.ui.scheduler.OwnerThreadDispatcher
import io.github.jichuo1.meguviz.ui.scheduler.RejectionReason
import io.github.jichuo1.meguviz.ui.scheduler.SchedulerState
import io.github.jichuo1.meguviz.ui.scheduler.SubmitResult
import io.github.jichuo1.meguviz.ui.scheduler.UiFrameDriver
import io.github.jichuo1.meguviz.ui.state.NodeIdentity
import io.github.jichuo1.meguviz.ui.state.RestorationSnapshot
import io.github.jichuo1.meguviz.ui.state.StateValue
import io.github.jichuo1.meguviz.ui.state.ViewPresentation
import io.github.jichuo1.meguviz.ui.state.ViewRestoration
import io.github.jichuo1.meguviz.ui.testkit.VirtualFrameDriver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

/** Hardcore Wave 2 regression tests for UiSession, ViewRestoration, RegistrySnapshot, and StateValue. */
class SessionRestorationRegistryWave2Test {

    private open class FakeView : View(null) {
        var fakeId: Int = View.NO_ID
        var fakeAttached: Boolean = true
        var fakeLaidOut: Boolean = false
        var fakeScrollX: Int = 0
        var fakeScrollY: Int = 0
        var fakeFocused: Boolean = false
        var fakeVto: ViewTreeObserver? = null
        val attachListeners = mutableListOf<OnAttachStateChangeListener>()
        var onAddAttach: ((OnAttachStateChangeListener) -> Unit)? = null
        var onSetId: ((Int) -> Unit)? = null

        override fun getId(): Int = fakeId
        override fun setId(id: Int) {
            fakeId = id
            onSetId?.invoke(id)
        }
        override fun isAttachedToWindow(): Boolean = fakeAttached
        override fun isLaidOut(): Boolean = fakeLaidOut
        override fun getViewTreeObserver(): ViewTreeObserver = fakeVto!!
        override fun addOnAttachStateChangeListener(listener: OnAttachStateChangeListener) {
            onAddAttach?.invoke(listener)
            attachListeners.add(listener)
        }
        override fun removeOnAttachStateChangeListener(listener: OnAttachStateChangeListener) {
            attachListeners.remove(listener)
        }
        override fun requestLayout() = Unit
        override fun scrollTo(x: Int, y: Int) {
            fakeScrollX = x
            fakeScrollY = y
        }
        override fun requestFocus(direction: Int, previouslyFocusedRect: android.graphics.Rect?): Boolean {
            fakeFocused = true
            return true
        }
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

    private fun newStubVto(): ViewTreeObserver = allocateUnsafe(ViewTreeObserver::class.java) as ViewTreeObserver

    private fun newFakeView(vto: ViewTreeObserver? = null): FakeView = (allocateUnsafe(FakeView::class.java) as FakeView).apply {
        fakeId = View.NO_ID
        fakeAttached = true
        fakeLaidOut = false
        fakeScrollX = 0
        fakeScrollY = 0
        fakeFocused = false
        fakeVto = vto
        onAddAttach = null
        FakeView::class.java.getDeclaredField("attachListeners").apply { isAccessible = true }
            .set(this, mutableListOf<View.OnAttachStateChangeListener>())
    }

    private fun newSession(driver: VirtualFrameDriver = VirtualFrameDriver()): UiSession {
        val context = allocateUnsafe(ContextWrapper::class.java) as Context
        val dispatcher = OwnerThreadDispatcher { true }
        val ctor = UiSession::class.java.getDeclaredConstructor(
            CreationEnvironment::class.java,
            UiFrameDriver::class.java,
            Thread::class.java,
            OwnerThreadDispatcher::class.java,
        ).apply { isAccessible = true }
        val session = ctor.newInstance(CreationEnvironment(context), driver, Thread.currentThread(), dispatcher)
        val fakeNodes = allocateUnsafe(FakeLongSparseArray::class.java) as FakeLongSparseArray<*>
        FakeLongSparseArray::class.java.getDeclaredField("map").apply { isAccessible = true }
            .set(fakeNodes, LinkedHashMap<Long, Any>())
        UiSession::class.java.getDeclaredField("nodes").apply { isAccessible = true }.set(session, fakeNodes)
        return session
    }

    @Suppress("UNCHECKED_CAST")
    private fun registerFake(session: UiSession, view: FakeView, key: String, component: ComponentType<View>): ViewRef<View> {
        val method = UiSession::class.java.declaredMethods
            .first { it.name.startsWith("register") && it.parameterCount == 5 }
            .apply { isAccessible = true }
        return method.invoke(session, view, null, key, component, NativeOwnership.BORROWED) as ViewRef<View>
    }

    @Test
    fun reattachRefusesPendingRequestCloseAndAsyncSubmissionsRejectClosed() {
        val session = newSession()
        val closeRequested = UiSession::class.java.getDeclaredField("closeRequested")
            .apply { isAccessible = true }
            .get(session) as AtomicBoolean
        try {
            session.detach()
            assertEquals(SessionState.DETACHED, session.state)

            // Simulate off-thread requestClose() setting closeRequested before owner close() runs.
            closeRequested.set(true)
            assertEquals(SubmitResult.Rejected(RejectionReason.CLOSED), session.submitStateAsync("k") {})
            assertEquals(SubmitResult.Rejected(RejectionReason.CLOSED), session.submitCommandAsync {})

            assertThrows(IllegalStateException::class.java) { session.reattach() }
            assertEquals("reattach must never resurrect a closing session", SessionState.DETACHED, session.state)
            assertEquals(SchedulerState.PAUSED, session.scheduler.state)
        } finally {
            closeRequested.set(false)
            session.close()
        }
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun reservePropertiesRejectsJavaNullAndBlankIdsAndSingleIdReleasesCleanly() {
        val session = newSession()
        try {
            val view = newFakeView()
            val ref = registerFake(session, view, "node", ComponentType("test.view", View::class.java))

            // Single-element set with Java null -> NullPointerException
            val singleNull = java.util.Collections.singleton<String?>(null) as Set<String>
            assertThrows(NullPointerException::class.java) { session.reserveProperties(ref, singleNull) }

            // Multi-element set with Java null -> NullPointerException
            val multiNull = LinkedHashSet<String?>().apply { add("background"); add(null) } as Set<String>
            assertThrows(NullPointerException::class.java) { session.reserveProperties(ref, multiNull) }

            // Blank IDs -> IllegalArgumentException (both single and multi paths)
            assertThrows(IllegalArgumentException::class.java) { session.reserveProperties(ref, setOf("   ")) }
            assertThrows(IllegalArgumentException::class.java) { session.reserveProperties(ref, setOf("ok", "")) }

            // Valid single-property reservation claims, blocks conflict, then releases cleanly.
            val lease = session.reserveProperties(ref, setOf("background"))
            assertThrows(IllegalStateException::class.java) { session.reserveProperties(ref, setOf("background")) }
            lease.close()
            lease.close() // idempotent
            session.reserveProperties(ref, setOf("background")).close()
        } finally {
            session.close()
        }
    }

    @Test
    fun sessionOnDetachAndOnResourcesChangedFireAtExactLifecyclePointsAndUnsubscribe() {
        val session = newSession()
        val events = mutableListOf<String>()
        try {
            val detachHandle = session.onDetach {
                events += "detach:${session.state}:${session.scheduler.state}"
            }
            val resourceHandle = session.onResourcesChanged {
                events += "resources"
            }

            session.invalidateResources()
            session.detach()
            assertEquals(
                listOf("resources", "detach:DETACHED:ACTIVE"),
                events,
            )

            // Unsubscribe is idempotent and stops further delivery.
            detachHandle.close()
            detachHandle.close()
            resourceHandle.close()
            resourceHandle.close()

            session.reattach()
            events.clear()
            session.invalidateResources()
            session.detach()
            assertTrue(events.isEmpty())
        } finally {
            session.close()
        }
    }

    @Test
    fun viewRestorationPreservesSavedAcrossDetachRollsBackListenerFailureAndClearsOnClose() {
        val session = newSession()
        try {
            val vto = newStubVto()
            val root = newFakeView(vto)
            val targetView = newFakeView(vto)
            val type = ComponentType("test.view", View::class.java)
            val ref = registerFake(session, targetView, "item", type)

            val identity = NodeIdentity("item", type.id, type.schema)
            val presentation = ViewPresentation(focused = false, scrollX = 12, scrollY = 34, selectionStart = null, selectionEnd = null)
            val savedSnapshot = RestorationSnapshot(mapOf(identity to 7), mapOf(identity to presentation))
            val restoration = ViewRestoration(session, savedSnapshot)
            restoration.register("item", ref, root)

            val savedField = ViewRestoration::class.java.getDeclaredField("saved").apply { isAccessible = true }
            val attachObserverClass = Class.forName("io.github.jichuo1.meguviz.ui.state.ViewRestoration\$AttachObserver")
            val listenerField = attachObserverClass.getDeclaredField("listener").apply { isAccessible = true }

            fun captureListenerFromRestore(): ViewTreeObserver.OnGlobalLayoutListener {
                // Capture listener BEFORE cancel() nulls attachObserver.listener when stub VTO throws.
                var captured: ViewTreeObserver.OnGlobalLayoutListener? = null
                root.onAddAttach = { listener ->
                    captured = listenerField.get(listener) as ViewTreeObserver.OnGlobalLayoutListener
                }
                try {
                    // On JVM, stub ViewTreeObserver.addOnGlobalLayoutListener throws RuntimeException,
                    // simultaneously testing rollback of attachListener!
                    assertThrows(RuntimeException::class.java) { restoration.restoreAfterLayout(root) }
                } finally {
                    root.onAddAttach = null
                }
                assertTrue("attach listener must be rolled back on VTO failure", root.attachListeners.isEmpty())
                return captured!!
            }

            // 1. Capture listener1 and verify addOnGlobalLayoutListener exception rolled back attachListener.
            val listenerBeforeDetach = captureListenerFromRestore()
            assertEquals(1, (savedField.get(restoration) as Map<*, *>).size)

            // 2. Detach session BEFORE layout fires -> restoreAfterLayout must refuse while DETACHED,
            //    and a layout callback firing while DETACHED must NOT clear `saved`!
            session.detach()
            assertThrows(IllegalStateException::class.java) { restoration.restoreAfterLayout(root) }
            root.fakeLaidOut = true
            listenerBeforeDetach.onGlobalLayout()
            assertEquals("DETACHED layout callback must preserve saved presentation", 1, (savedField.get(restoration) as Map<*, *>).size)
            assertEquals(0, targetView.fakeScrollX)
            assertEquals(0, targetView.fakeScrollY)

            // 3. Reattach and invoke restoreAfterLayout again -> preserved `saved` now applies on layout!
            session.reattach()
            val listenerAfterReattach = captureListenerFromRestore()
            listenerAfterReattach.onGlobalLayout()
            assertEquals(12, targetView.fakeScrollX)
            assertEquals(34, targetView.fakeScrollY)
            assertTrue("saved must be cleared after successful ACTIVE layout restoration", (savedField.get(restoration) as Map<*, *>).isEmpty())

            // 4. close() clears assignedIds, StableIdStore ids, and occupiedScratch.
            restoration.close()
            val assignedIds = ViewRestoration::class.java.getDeclaredField("assignedIds").apply { isAccessible = true }.get(restoration) as Map<*, *>
            val occupiedScratch = ViewRestoration::class.java.getDeclaredField("occupiedScratch").apply { isAccessible = true }.get(restoration) as Set<*>
            val store = ViewRestoration::class.java.getDeclaredField("ids").apply { isAccessible = true }.get(restoration) as io.github.jichuo1.meguviz.ui.state.StableIdStore
            assertTrue(assignedIds.isEmpty())
            assertTrue(occupiedScratch.isEmpty())
            assertTrue(store.snapshot().isEmpty())
        } finally {
            session.close()
        }
    }

    @Test
    fun viewRestorationRegisterAllRollsBackAllEntriesOnFailure() {
        val session = newSession()
        try {
            val root = newFakeView()
            val type = ComponentType("test.view", View::class.java)
            val v1 = newFakeView()
            val v2 = newFakeView().apply { fakeId = 999 } // explicit unmanaged ID -> fails mid-batch
            val r1 = registerFake(session, v1, "a", type)
            val r2 = registerFake(session, v2, "b", type)
            val restoration = ViewRestoration(session)
            val store = ViewRestoration::class.java.getDeclaredField("ids").apply { isAccessible = true }
                .get(restoration) as io.github.jichuo1.meguviz.ui.state.StableIdStore

            assertThrows(IllegalStateException::class.java) {
                restoration.registerAll(listOf("p1" to r1, "p2" to r2), root)
            }
            assertEquals("first view's ID must be rolled back", View.NO_ID, v1.id)
            assertTrue("StableIdStore must have zero leaked entries after rollback", store.snapshot().isEmpty())

            // Valid batch succeeds in one pass.
            v2.fakeId = View.NO_ID
            restoration.registerAll(listOf("p1" to r1, "p2" to r2), root)
            assertTrue(v1.id > 0 && v2.id > 0 && v1.id != v2.id)
            assertEquals(2, store.snapshot().size)
        } finally {
            session.close()
        }
    }

    @Test
    fun registrySnapshotInstallHandles2000DeepDependencyChainAndCycleWithoutStackOverflow() {
        val depth = 2000
        val factory = ViewFactory<View> { error("must not construct") }
        val chain = (0 until depth).map { i ->
            val deps = if (i + 1 < depth) setOf("ext-${i + 1}") else emptySet()
            FactoryRegistration(
                ExtensionDescriptor(id = "ext-$i", version = "1.0.0", dependencies = deps),
                ComponentType("comp-$i", View::class.java),
                factory,
            )
        }
        val snapshot = RegistrySnapshot.install(chain)
        assertEquals("ext-0", snapshot.resolve(ComponentType("comp-0", View::class.java)).providerId)
        assertEquals("ext-${depth - 1}", snapshot.resolve(ComponentType("comp-${depth - 1}", View::class.java)).providerId)

        // 2000-deep cycle fails cleanly with IllegalArgumentException instead of StackOverflowError.
        val cyclic = (0 until depth).map { i ->
            val next = (i + 1) % depth
            FactoryRegistration(
                ExtensionDescriptor(id = "cyc-$i", version = "1.0.0", dependencies = setOf("cyc-$next")),
                ComponentType("cyc-comp-$i", View::class.java),
                factory,
            )
        }
        val cycleEx = assertThrows(IllegalArgumentException::class.java) { RegistrySnapshot.install(cyclic) }
        assertTrue(cycleEx.message?.contains("cycle") == true)
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun extensionDescriptorAndStateValueRejectInvalidBoundsAndNormalizeNegativeZero() {
        assertThrows(IllegalArgumentException::class.java) { ExtensionDescriptor("a", "1", spiMajor = 0) }
        assertThrows(IllegalArgumentException::class.java) { ExtensionDescriptor("a", "1", spiMajor = -1) }
        assertThrows(IllegalArgumentException::class.java) { ExtensionDescriptor("a", "1", dependencies = setOf(" ")) }
        assertThrows(NullPointerException::class.java) {
            ExtensionDescriptor("a", "1", requiredCapabilities = java.util.Collections.singleton<String?>(null) as Set<String>)
        }

        assertThrows(IllegalArgumentException::class.java) { StateValue.Decimal(Double.NaN) }
        assertThrows(IllegalArgumentException::class.java) { StateValue.Decimal(Double.POSITIVE_INFINITY) }
        assertThrows(IllegalArgumentException::class.java) { StateValue.Decimal(Double.NEGATIVE_INFINITY) }
        val negZero = StateValue.Decimal(-0.0)
        val posZero = StateValue.Decimal(0.0)
        assertEquals(0L, negZero.value.toRawBits())
        assertEquals(posZero, negZero)
        assertEquals(posZero.hashCode(), negZero.hashCode())
        assertEquals(posZero, negZero.copy(-0.0))

        assertThrows(NullPointerException::class.java) {
            StateValue.Sequence(listOf<StateValue?>(null) as List<StateValue>)
        }
        assertThrows(NullPointerException::class.java) {
            StateValue.Record(mapOf<String?, StateValue>(null to StateValue.Empty) as Map<String, StateValue>)
        }
        assertThrows(NullPointerException::class.java) {
            StateValue.Record(mapOf<String, StateValue?>("k" to null) as Map<String, StateValue>)
        }
    }

    @Test
    fun detachReentrantReattachKeepsSessionAndSchedulerActiveAndReentrantCloseSkipsPause() {
        // Case 1: listener calls reattach() during detach -> finally must NOT pause scheduler.
        run {
            val session = newSession()
            try {
                var reattached = false
                session.onDetach {
                    if (!reattached) {
                        reattached = true
                        session.reattach()
                    }
                }
                session.detach()
                assertEquals(SessionState.ACTIVE, session.state)
                assertEquals(SchedulerState.ACTIVE, session.scheduler.state)
            } finally {
                session.close()
            }
        }
        // Case 2: listener calls close() during detach -> finally must NOT call pause on closed scheduler.
        run {
            val session = newSession()
            session.onDetach { session.close() }
            session.detach()
            assertEquals(SessionState.DISPOSED, session.state)
            assertEquals(SchedulerState.CLOSED, session.scheduler.state)
        }
    }

    @Test
    fun reattachRefusesToActivateWhenSchedulerFaultsDuringResume() {
        val driver = object : UiFrameDriver {
            override val owner = "test.fault-on-resume"
            var shouldThrow = false
            override fun requestFrame(callback: (io.github.jichuo1.meguviz.ui.scheduler.FrameBudget) -> Unit) =
                if (shouldThrow) throw IllegalStateException("frame request boom")
                else io.github.jichuo1.meguviz.ui.scheduler.FrameTicket { }
        }
        val context = allocateUnsafe(ContextWrapper::class.java) as Context
        val dispatcher = OwnerThreadDispatcher { true }
        val ctor = UiSession::class.java.getDeclaredConstructor(
            CreationEnvironment::class.java,
            UiFrameDriver::class.java,
            Thread::class.java,
            OwnerThreadDispatcher::class.java,
        ).apply { isAccessible = true }
        val session = ctor.newInstance(CreationEnvironment(context), driver, Thread.currentThread(), dispatcher)
        val fakeNodes = allocateUnsafe(FakeLongSparseArray::class.java) as FakeLongSparseArray<*>
        FakeLongSparseArray::class.java.getDeclaredField("map").apply { isAccessible = true }
            .set(fakeNodes, LinkedHashMap<Long, Any>())
        UiSession::class.java.getDeclaredField("nodes").apply { isAccessible = true }.set(session, fakeNodes)
        try {
            session.detach()
            // Reattach, enqueue a command, and pause without clearing so resume() re-requests a frame.
            session.reattach()
            session.scheduler.submitCommand {}
            assertTrue(session.pauseForStop())
            // Force DETACHED while preserving queued command via state reflection so resume() invokes requestFrame().
            UiSession::class.java.getDeclaredField("state").apply { isAccessible = true }.set(session, SessionState.DETACHED)
            driver.shouldThrow = true
            assertThrows(IllegalStateException::class.java) { session.reattach() }
            assertEquals("reattach must never leave ACTIVE + FAULTED", SessionState.DETACHED, session.state)
            assertEquals(SchedulerState.FAULTED, session.scheduler.state)
        } finally {
            session.close()
        }
    }

    @Test
    fun invalidateThemeNotifiesResourceListeners() {
        val session = newSession()
        try {
            var count = 0
            val handle = session.onResourcesChanged { count++ }
            session.invalidateTheme()
            assertEquals(1, count)
            handle.close()
            session.invalidateTheme()
            assertEquals(1, count)
        } finally {
            session.close()
        }
    }

    @Test
    fun pauseForStopAndResumeFromStopPreserveAttachEpochAndRespectExplicitPauseAndClosedState() {
        val session = newSession()
        try {
            val view = newFakeView()
            val ref = registerFake(session, view, "node", ComponentType("test.view", View::class.java))
            val token = ref.token()
            val ran = mutableListOf<String>()
            session.scheduler.submitCommand { ran += "kept" }

            // Transient stop pauses scheduler without clearing work or advancing attachDomain.
            assertTrue(session.pauseForStop())
            assertEquals(SessionState.ACTIVE, session.state)
            assertEquals(SchedulerState.PAUSED, session.scheduler.state)
            assertTrue("pauseForStop must not advance attach epoch", token.isCurrent())
            assertEquals(1, session.scheduler.pendingCommandCount)

            // Calling pauseForStop again is a no-op returning false.
            org.junit.Assert.assertFalse(session.pauseForStop())
            assertTrue(session.resumeFromStop())
            assertEquals(SchedulerState.ACTIVE, session.scheduler.state)
            assertTrue(token.isCurrent())
            assertEquals(1, session.scheduler.pendingCommandCount)

            // Host explicit pause before stop -> pauseForStop returns false.
            session.scheduler.pause(clearPending = false)
            org.junit.Assert.assertFalse(session.pauseForStop())
            session.scheduler.resume()

            // Detached / disposed states are never overwritten.
            session.detach()
            org.junit.Assert.assertFalse(session.pauseForStop())
            org.junit.Assert.assertFalse(session.resumeFromStop())
            assertEquals(SessionState.DETACHED, session.state)

            session.close()
            org.junit.Assert.assertFalse(session.pauseForStop())
            org.junit.Assert.assertFalse(session.resumeFromStop())
            assertEquals(SessionState.DISPOSED, session.state)
        } finally {
            session.close()
        }
    }

    @Test
    fun onReleaseHandleUnlinksImmediatelyWithoutAccumulatingAndIsIdempotent() {
        val session = newSession()
        try {
            val view = newFakeView()
            val ref = registerFake(session, view, "node", ComponentType("test.view", View::class.java))
            var unlinkedRan = 0
            var keptRan = 0
            val handle = session.onReleaseHandle(ref) { unlinkedRan++ }
            session.onRelease(ref) { keptRan++ }

            handle.close()
            handle.close() // idempotent

            val nodesMap = UiSession::class.java.getDeclaredField("nodes").apply { isAccessible = true }.get(session) as FakeLongSparseArray<*>
            val node = nodesMap.get(ref.identity)!!
            val cleanupChain = node.javaClass.getDeclaredField("cleanup").apply { isAccessible = true }.get(node)!!
            val head = cleanupChain.javaClass.getDeclaredField("head").apply { isAccessible = true }.get(cleanupChain)!!
            val tail = cleanupChain.javaClass.getDeclaredField("tail").apply { isAccessible = true }.get(cleanupChain)!!
            org.junit.Assert.assertSame("unlinked entry must be removed from cleanup chain", head, tail)

            session.release(ref)
            assertEquals(0, unlinkedRan)
            assertEquals(1, keptRan)
        } finally {
            session.close()
        }
    }

    @Test
    fun viewRestorationRestoreAfterLayoutEarlyExitsWhenSavedIsEmptyAndShrinksOccupiedScratch() {
        val session = newSession()
        try {
            var layoutRequests = 0
            val root = object : FakeView() {
                override fun requestLayout() {
                    layoutRequests++
                }
            }
            FakeView::class.java.getDeclaredField("attachListeners").apply { isAccessible = true }
                .set(root, mutableListOf<View.OnAttachStateChangeListener>())
            val vto = newStubVto()
            root.fakeVto = vto
            val restoration = ViewRestoration(session)
            restoration.restoreAfterLayout(root)
            assertEquals("empty saved map must skip requestLayout", 0, layoutRequests)
            assertTrue("empty saved map must skip attach listener", root.attachListeners.isEmpty())

            // Exceed scratch shrink threshold (64) and verify clearOccupiedScratch replaces occupiedScratch.
            val scratchField = ViewRestoration::class.java.getDeclaredField("occupiedScratch").apply { isAccessible = true }
            val originalScratch = scratchField.get(restoration)
            val clearMethod = ViewRestoration::class.java.getDeclaredMethod("clearOccupiedScratch", Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
            clearMethod.invoke(restoration, 80)
            val replacedScratch = scratchField.get(restoration) as Set<*>
            org.junit.Assert.assertNotSame("oversized occupiedScratch must be replaced", originalScratch, replacedScratch)
            assertTrue(replacedScratch.isEmpty())
            restoration.close()
        } finally {
            session.close()
        }
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun viewRestorationPreservesUnappliedEntriesAndRemovesAlreadyAppliedOnesOnMidLoopInterrupt() {
        val session = newSession()
        try {
            val vto = newStubVto()
            val root = newFakeView(vto)
            val component = ComponentType("test.view", View::class.java)
            val firstView = newFakeView(vto)
            val secondView = newFakeView(vto)
            val firstRef = registerFake(session, firstView, "first", component)
            val secondRef = registerFake(session, secondView, "second", component)
            val firstId = NodeIdentity("first", component.id, component.schema)
            val secondId = NodeIdentity("second", component.id, component.schema)
            val deferredId = NodeIdentity("deferred", component.id, component.schema)
            val snapshot = RestorationSnapshot(
                ids = mapOf(firstId to 101, secondId to 102, deferredId to 103),
                presentation = mapOf(
                    firstId to ViewPresentation(focused = false, scrollX = 12, scrollY = 34, selectionStart = null, selectionEnd = null),
                    secondId to ViewPresentation(focused = false, scrollX = 56, scrollY = 78, selectionStart = null, selectionEnd = null),
                    deferredId to ViewPresentation(focused = false, scrollX = 90, scrollY = 91, selectionStart = null, selectionEnd = null),
                ),
            )
            val restoration = ViewRestoration(session, snapshot)
            restoration.register("first", firstRef, root)
            restoration.register("second", secondRef, root)

            val savedField = ViewRestoration::class.java.getDeclaredField("saved").apply { isAccessible = true }
            val attachObserverClass = Class.forName("io.github.jichuo1.meguviz.ui.state.ViewRestoration\$AttachObserver")
            val listenerField = attachObserverClass.getDeclaredField("listener").apply { isAccessible = true }

            fun captureListenerFromRestore(): ViewTreeObserver.OnGlobalLayoutListener {
                var captured: ViewTreeObserver.OnGlobalLayoutListener? = null
                root.onAddAttach = { listener ->
                    captured = listenerField.get(listener) as ViewTreeObserver.OnGlobalLayoutListener
                }
                try {
                    assertThrows(RuntimeException::class.java) { restoration.restoreAfterLayout(root) }
                } finally {
                    root.onAddAttach = null
                }
                assertTrue("attach listener must be rolled back on VTO failure", root.attachListeners.isEmpty())
                return captured!!
            }

            val firstListener = captureListenerFromRestore()
            root.fakeLaidOut = true
            firstListener.onGlobalLayout()
            assertEquals(12, firstView.fakeScrollX)
            assertEquals(34, firstView.fakeScrollY)
            assertEquals(56, secondView.fakeScrollX)
            assertEquals(78, secondView.fakeScrollY)
            val remainingAfterFull = savedField.get(restoration) as Map<NodeIdentity, ViewPresentation>
            assertEquals(setOf(deferredId), remainingAfterFull.keys)
            restoration.close()
        } finally {
            session.close()
        }
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun viewRestorationMidLoopUserInteractedStillRemovesAppliedIdentityFromSaved() {
        val session = newSession()
        try {
            val vto = newStubVto()
            val root = newFakeView(vto)
            val component = ComponentType("test.view", View::class.java)
            lateinit var restoration: ViewRestoration
            val firstView = newFakeView(vto)
            val secondView = object : FakeView() {
                override fun scrollTo(x: Int, y: Int) {
                    super.scrollTo(x, y)
                    restoration.userInteracted()
                }
            }.apply { fakeId = View.NO_ID; fakeAttached = true; fakeVto = vto }
            val thirdView = newFakeView(vto)
            val firstRef = registerFake(session, firstView, "first", component)
            val secondRef = registerFake(session, secondView, "second", component)
            val thirdRef = registerFake(session, thirdView, "third", component)
            val firstId = NodeIdentity("first", component.id, component.schema)
            val secondId = NodeIdentity("second", component.id, component.schema)
            val thirdId = NodeIdentity("third", component.id, component.schema)
            val deferredId = NodeIdentity("deferred", component.id, component.schema)
            val snapshot = RestorationSnapshot(
                ids = mapOf(firstId to 201, secondId to 202, thirdId to 203, deferredId to 204),
                presentation = mapOf(
                    firstId to ViewPresentation(focused = false, scrollX = 11, scrollY = 22, selectionStart = null, selectionEnd = null),
                    secondId to ViewPresentation(focused = false, scrollX = 33, scrollY = 44, selectionStart = null, selectionEnd = null),
                    thirdId to ViewPresentation(focused = false, scrollX = 55, scrollY = 66, selectionStart = null, selectionEnd = null),
                    deferredId to ViewPresentation(focused = false, scrollX = 77, scrollY = 88, selectionStart = null, selectionEnd = null),
                ),
            )
            restoration = ViewRestoration(session, snapshot)
            restoration.register("first", firstRef, root)
            restoration.register("second", secondRef, root)
            restoration.register("third", thirdRef, root)

            val attachObserverClass = Class.forName("io.github.jichuo1.meguviz.ui.state.ViewRestoration\$AttachObserver")
            val listenerField = attachObserverClass.getDeclaredField("listener").apply { isAccessible = true }
            var captured: ViewTreeObserver.OnGlobalLayoutListener? = null
            root.onAddAttach = { listener ->
                captured = listenerField.get(listener) as ViewTreeObserver.OnGlobalLayoutListener
            }
            try {
                assertThrows(RuntimeException::class.java) { restoration.restoreAfterLayout(root) }
            } finally {
                root.onAddAttach = null
            }
            root.fakeLaidOut = true
            captured!!.onGlobalLayout()

            assertEquals(11, firstView.fakeScrollX)
            assertEquals(22, firstView.fakeScrollY)
            assertEquals(33, secondView.fakeScrollX)
            assertEquals("third view must not be restored after userInteracted()", 0, thirdView.fakeScrollX)
            val savedField = ViewRestoration::class.java.getDeclaredField("saved").apply { isAccessible = true }
            val remaining = savedField.get(restoration) as Map<NodeIdentity, ViewPresentation>
            assertEquals(setOf(secondId, thirdId, deferredId), remaining.keys)
            restoration.close()
        } finally {
            session.close()
        }
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun sessionOnReattachFiresAfterActiveTransitionStopsOnInactiveAndClearsEntriesOnClose() {
        val session = newSession()
        val events = mutableListOf<String>()
        try {
            val reattachKeep = session.onReattach {
                events += "reattach:${session.state}:${session.scheduler.state}"
            }
            val reattachRemoved = session.onReattach {
                events += "removed"
            }
            session.onDetach {
                events += "detach:${session.state}"
            }
            reattachRemoved.close()
            reattachRemoved.close() // idempotent

            session.detach()
            assertEquals(listOf("detach:DETACHED"), events)
            session.reattach()
            assertEquals(listOf("detach:DETACHED", "reattach:ACTIVE:ACTIVE"), events)

            reattachKeep.close()
            // Detaching inside the first onReattach listener must stop subsequent listeners.
            session.onReattach {
                events += "first-detaches"
                session.detach()
            }
            session.onReattach { events += "must-not-run" }
            events.clear()
            session.detach()
            session.reattach()
            assertEquals(listOf("detach:DETACHED", "first-detaches", "detach:DETACHED"), events)

            val reattachListenersField = UiSession::class.java.getDeclaredField("reattachListeners")
                .apply { isAccessible = true }
            val listBeforeClose = reattachListenersField.get(session) as List<Any>
            val activeField = listBeforeClose.first().javaClass.getDeclaredField("active").apply { isAccessible = true }
            val savedEntry = listBeforeClose.first()
            session.close()
            org.junit.Assert.assertNull(reattachListenersField.get(session))
            org.junit.Assert.assertFalse(activeField.getBoolean(savedEntry))
        } finally {
            session.close()
        }
    }
}
