// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

import com.sun.management.ThreadMXBean;
import io.github.jichuo1.meguviz.android.runtime.core.BindingLease;
import io.github.jichuo1.meguviz.android.runtime.core.BoundedMailbox;
import io.github.jichuo1.meguviz.android.runtime.core.FrameDriver;
import io.github.jichuo1.meguviz.android.runtime.core.FrameScheduler;
import io.github.jichuo1.meguviz.android.runtime.core.LifecycleScope;
import io.github.jichuo1.meguviz.android.runtime.core.OwnerDispatcher;
import io.github.jichuo1.meguviz.android.runtime.core.WorkToken;
import io.github.jichuo1.meguviz.android.runtime.resources.ResourceSnapshot;
import io.github.jichuo1.meguviz.android.runtime.resources.ResourceState;
import io.github.jichuo1.meguviz.drawable.binding.BindingScope;
import io.github.jichuo1.meguviz.drawable.binding.SlotBinding;
import io.github.jichuo1.meguviz.drawable.cache.FlightCache;
import io.github.jichuo1.meguviz.ui.ResourceAuthority;
import io.github.jichuo1.meguviz.ui.android.AndroidFrameDriver;
import io.github.jichuo1.meguviz.ui.android.AndroidResourceAuthorityKt;
import io.github.jichuo1.meguviz.ui.scheduler.FrameBudget;
import io.github.jichuo1.meguviz.ui.scheduler.FrameTicket;
import io.github.jichuo1.meguviz.ui.scheduler.OwnerThreadDispatcher;
import io.github.jichuo1.meguviz.ui.scheduler.StateSlot;
import io.github.jichuo1.meguviz.ui.scheduler.SubmitResult;
import io.github.jichuo1.meguviz.ui.scheduler.UiScheduler;
import java.io.File;
import java.lang.management.ManagementFactory;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import kotlin.Unit;
import kotlin.jvm.functions.Function0;

/**
 * 5-stage cross-repository host contract and steady-state allocation probe across
 * MeguvizAndroid (runtime), MeguvizDrawable (core + optional meguviz-android bridge),
 * and MeguvizUI (ui-core + ui-android-bridge).
 *
 * <p>Actual local library candidate classes only; host JVM only (no Android rendering or ART claim).
 */
public final class JointPipelineProbe {
    private static final int DEFAULT_WARMUP = 2_000;
    private static final int DEFAULT_ROUNDS = 4_000;
    private static final int STEADY_SLOTS = 8;

    private static final Function0<Boolean> ALWAYS_VALID = () -> Boolean.TRUE;
    private static final AtomicInteger STEADY_CONSUMED = new AtomicInteger();
    private static final Function0<Unit> STEADY_ACTION = () -> {
        STEADY_CONSUMED.incrementAndGet();
        return Unit.INSTANCE;
    };

    private static int checks;

    private static final class Clock implements OwnerDispatcher, FrameDriver {
        private final Thread owner = Thread.currentThread();
        private final ArrayDeque<Runnable> posts = new ArrayDeque<>();
        private FrameDriver.Callback frame;
        int frameRequests;
        int postCount;
        final List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());

        @Override public boolean isOwnerThread() { return Thread.currentThread() == owner; }

        @Override public synchronized boolean post(Runnable callback) {
            postCount++;
            posts.add(callback);
            return true;
        }

        @Override public synchronized void remove(Runnable callback) { posts.remove(callback); }

        @Override public boolean request(FrameDriver.Callback callback) {
            checkOwner();
            check(frame == null, "only one physical frame is outstanding");
            frame = callback;
            frameRequests++;
            return true;
        }

        @Override public void remove(FrameDriver.Callback callback) {
            checkOwner();
            if (frame == callback) frame = null;
        }

        void pump() {
            checkOwner();
            while (true) {
                Runnable next;
                synchronized (this) { next = posts.poll(); }
                if (next == null) return;
                next.run();
            }
        }

        void tick() {
            checkOwner();
            FrameDriver.Callback callback = frame;
            frame = null;
            check(callback != null, "a frame was requested");
            callback.onFrame(16_666_667L);
        }

        void tickWithDeadline(long frameTimeNanos, long deadlineNanos, long presentationNanos) {
            checkOwner();
            FrameDriver.Callback callback = frame;
            frame = null;
            check(callback != null, "a frame was requested");
            callback.onFrame(frameTimeNanos, deadlineNanos, presentationNanos);
        }
    }

    private static final class Workers implements Executor {
        final ArrayDeque<Runnable> tasks = new ArrayDeque<>();

        @Override public synchronized void execute(Runnable task) { tasks.add(task); }

        void runInBackground() throws InterruptedException {
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread worker = new Thread(() -> {
                try {
                    while (true) {
                        Runnable next;
                        synchronized (this) { next = tasks.poll(); }
                        if (next == null) return;
                        next.run();
                    }
                } catch (Throwable error) { failure.set(error); }
            }, "joint-pipeline-worker");
            worker.setDaemon(true);
            worker.start();
            worker.join(10_000L);
            check(!worker.isAlive(), "background preparation completed");
            if (failure.get() != null) throw new AssertionError("worker failed", failure.get());
        }
    }

    private static final class Prepared {
        final int generation;

        Prepared(int generation) { this.generation = generation; }
    }

    public static void main(String[] args) throws Exception {
        verifyCandidates();
        verifySingleFlightCoalescingAndCancel();
        System.out.println("stage1-single-flight-coalesce,ok");
        verifyDeadlineAndResourceAuthority();
        System.out.println("stage2-deadline-and-resources,ok");
        verifyMultiChannelAsyncBurstAndTrim();
        System.out.println("stage3-multichannel-async-trim,ok");
        boolean stage4Ran = verifyDrawableAndroidBridgeGating();
        System.out.println("stage4-drawable-bridge," + (stage4Ran ? "ok" : "skipped"));
        measureSteadyStateJointPipeline();
        System.out.println("JointPipelineProbe: " + checks + " checks passed (host only; no rendering or ART claim)");
    }

    /** Pins every loaded cross-repository class to the explicitly supplied local candidate artifact. */
    private static void verifyCandidates() throws Exception {
        verifyCandidate(FrameScheduler.class, "meguviz.runtime.candidate.uri");
        verifyCandidate(BoundedMailbox.class, "meguviz.runtime.candidate.uri");
        verifyCandidate(LifecycleScope.class, "meguviz.runtime.candidate.uri");
        verifyCandidate(ResourceState.class, "meguviz.runtime.candidate.uri");
        verifyCandidate(FlightCache.class, "meguviz.drawable.candidate.uri");
        verifyCandidate(BindingScope.class, "meguviz.drawable.candidate.uri");
        verifyLocalUiCandidate(UiScheduler.class, "meguviz.ui.root.uri");
        verifyLocalUiCandidate(AndroidFrameDriver.class, "meguviz.ui.root.uri");
    }

    /** Stage 1: Single-flight deduplication, UI slot coalescing, prebuilt ready Ticket reuse, and cancel isolation. */
    private static void verifySingleFlightCoalescingAndCancel() throws Exception {
        Clock clock = new Clock();
        Workers workers = new Workers();
        FrameScheduler runtime = new FrameScheduler(clock, clock, clock.failures::add, 64);
        AndroidFrameDriver driver = new AndroidFrameDriver(clock, runtime, new Object());
        UiScheduler ui = new UiScheduler(driver, () -> { clock.checkOwner(); return Unit.INSTANCE; },
                256, 256, 64, Long.MAX_VALUE, () -> 0L, null);
        FlightCache<String, Prepared> cache = FlightCache.<String, Prepared>builder(workers, clock::post).build();
        AtomicInteger preparations = new AtomicInteger();
        List<Prepared> ready = new ArrayList<>();
        List<Prepared> installed = new ArrayList<>();
        FlightCache.Producer<String, Prepared> producer = (key, cancellation) -> {
            check(!clock.isOwnerThread(), "preparation stays off the UI owner");
            return new Prepared(preparations.incrementAndGet());
        };
        FlightCache.Subscriber<Prepared> subscriber = new FlightCache.Subscriber<Prepared>() {
            @Override public boolean isCurrent() { return true; }

            @Override public void onReady(Prepared value) {
                clock.checkOwner();
                ready.add(value);
                ui.submitState("background", ALWAYS_VALID, () -> { installed.add(value); return Unit.INSTANCE; });
            }

            @Override public void onFailed(Throwable error) { clock.failures.add(error); }
        };
        try {
            FlightCache.Ticket<Prepared> first = cache.request("recipe", producer, subscriber);
            FlightCache.Ticket<Prepared> second = cache.request("recipe", producer, subscriber);
            check(first.status() == FlightCache.Status.STARTED, "first request starts production");
            check(second.status() == FlightCache.Status.JOINED, "same key joins production");
            workers.runInBackground();
            check(preparations.get() == 1, "shared preparation happens once");
            check(ready.isEmpty() && installed.isEmpty(), "workers do not deliver or install directly");
            clock.pump();
            check(ready.size() == 2 && ready.get(0) == ready.get(1), "subscribers share one immutable result");
            check(ui.getPendingStateCount() == 1, "same semantic slot has one pending state");
            check(clock.frameRequests == 1 && installed.isEmpty(), "one upstream frame, no eager setter");
            clock.tick();
            check(installed.size() == 1 && installed.get(0) == ready.get(0), "one owner-side commit in the upstream frame");
            check(clock.frame == null && ui.getCounters().getDrainedFrames() == 1L, "no extra frame or mailbox hop");

            int callbacks = ready.size();
            FlightCache.Ticket<Prepared> hit = cache.request("recipe", producer, subscriber);
            FlightCache.Ticket<Prepared> hit2 = cache.request("recipe", producer, subscriber);
            check(hit.status() == FlightCache.Status.READY, "cached preparation takes the ready path");
            check(hit == hit2, "ready cache hits reuse the immutable prebuilt ticket instance");
            check(ready.size() == callbacks, "ready hits do not promise another callback");
            subscriber.onReady(hit.value());
            clock.tick();
            check(preparations.get() == 1 && installed.size() == 2, "ready hit installs without another worker");

            FlightCache.Ticket<Prepared> cancelled = cache.request("cancelled", producer, subscriber);
            check(cancelled.cancel(), "owner can withdraw a subscription");
            workers.runInBackground();
            clock.pump();
            check(preparations.get() == 1 && ready.size() == callbacks + 1, "cancelled work never produces or delivers");
            check(clock.failures.isEmpty(), "no library or subscriber failures in stage 1");
        } finally {
            cache.close();
            ui.close();
            driver.close();
            runtime.close();
        }
        check(clock.frame == null && runtime.channelCount() == 0, "stage 1 releases all owned registrations");
    }

    /** Stage 2: API 33+ FrameTick deadline propagation, budgetSource string reuse, and AndroidResourceAuthority token reuse. */
    private static void verifyDeadlineAndResourceAuthority() {
        Clock clock = new Clock();
        final long[] now = { 10_000_000L };
        FrameScheduler runtime = new FrameScheduler(clock, clock, clock.failures::add, 64);
        AndroidFrameDriver driver = new AndroidFrameDriver(clock, runtime, new Object());
        UiScheduler ui = new UiScheduler(driver, () -> { clock.checkOwner(); return Unit.INSTANCE; },
                64, 64, 64, 2_000_000L, () -> now[0], null);
        List<String> executed = new ArrayList<>();
        try {
            ui.submitCommand(ALWAYS_VALID, () -> {
                executed.add("first");
                // Exceeds the 500_000 ns deadline-derived budget (1_500_000 - 1_000_000 tail),
                // while staying far below the 2_000_000 ns fixed fallback cap.
                now[0] += 600_000L;
                return Unit.INSTANCE;
            });
            ui.submitCommand(ALWAYS_VALID, () -> {
                executed.add("second");
                return Unit.INSTANCE;
            });
            clock.tickWithDeadline(10_000_000L, 11_500_000L, 16_666_667L);
            check(executed.equals(List.of("first")), "API 33+ deadline caps frame work before fixed 2ms limit");
            check(ui.getPendingCommandCount() == 1 && clock.frame != null, "remaining command re-arms for next frame");
            clock.tickWithDeadline(20_000_000L, 25_000_000L, 33_333_334L);
            check(executed.equals(List.of("first", "second")), "second frame completes deferred work");
            check(ui.getPendingCommandCount() == 0 && clock.frame == null, "deadline drain completes cleanly");
            check(clock.failures.isEmpty(), "no failures during deadline propagation");
        } finally {
            ui.close();
            driver.close();
        }

        // Verify FrameBudget.source string identity reuse across repeated frames on AndroidFrameDriver.
        AndroidFrameDriver sourceDriver = new AndroidFrameDriver(clock, runtime, new Object());
        List<FrameBudget> budgets = new ArrayList<>();
        try {
            for (boolean withDeadline : new boolean[] { false, false, true, true, false, true }) {
                FrameTicket ticket = sourceDriver.requestFrame(budget -> {
                    budgets.add(budget);
                    return Unit.INSTANCE;
                });
                check(ticket != null, "driver returned non-null FrameTicket");
                if (withDeadline) {
                    clock.tickWithDeadline(30_000_000L, 38_000_000L, 46_666_667L);
                } else {
                    clock.tick();
                }
            }
            check(budgets.size() == 6, "captured six consecutive frame budgets");
            check(budgets.get(0).getSource() == budgets.get(1).getSource(),
                    "unknown budget source string is reused by identity");
            check(budgets.get(2).getSource() == budgets.get(3).getSource(),
                    "platform-vsync budget source string is reused by identity");
            check(!budgets.get(0).getSource().equals(budgets.get(2).getSource()),
                    "source label transitions accurately between estimated and platform deadline frames");
        } finally {
            sourceDriver.close();
            runtime.close();
        }
        check(clock.frame == null && runtime.channelCount() == 0, "stage 2 releases frame registrations");

        // Verify AndroidResourceAuthority reuses identical ResourceState.Token until invalidation.
        ResourceSnapshot snapshot = new ResourceSnapshot(420, 1.0f, "en-US", 0, 16, 411, 915, 0, "cfg-v1");
        ResourceState resources = new ResourceState(clock, "joint.probe", snapshot, 8);
        try {
            ResourceAuthority authority = AndroidResourceAuthorityKt.androidResourceAuthority(resources);
            Object token1 = authority.getCapture().invoke();
            Object token2 = authority.getCapture().invoke();
            check(token1 == token2, "AndroidResourceAuthority reuses identical token while resources stay current");
            check(Boolean.TRUE.equals(authority.isCurrent().invoke(token1)), "captured token is current before invalidation");
            resources.invalidateTheme();
            check(Boolean.FALSE.equals(authority.isCurrent().invoke(token1)), "theme invalidation marks prior token stale");
            Object token3 = authority.getCapture().invoke();
            check(token3 != token1 && Boolean.TRUE.equals(authority.isCurrent().invoke(token3)),
                    "post-invalidation capture mints a fresh current token");
        } finally {
            resources.close();
        }
    }

    /**
     * Stage 3: 32-channel sparse bitmask FrameScheduler dispatch, concurrent FlightCache reads +
     * UiScheduler.submitStateAsync burst coalescing, FlightCache.trimToWeight/clear LRU eviction,
     * and upstream FrameScheduler close cascade.
     */
    private static void verifyMultiChannelAsyncBurstAndTrim() throws Exception {
        Clock clock = new Clock();
        Workers workers = new Workers();
        FrameScheduler runtime = new FrameScheduler(clock, clock, clock.failures::add, 64);
        LifecycleScope scope = new LifecycleScope(clock, clock.failures::add);
        scope.setAttached(true);
        scope.setStarted(true);
        scope.setVisible(true);
        BoundedMailbox mailbox = new BoundedMailbox(scope, runtime, clock.failures::add, 16, 64, 16);
        AndroidFrameDriver driver = new AndroidFrameDriver(clock, runtime, new Object());
        OwnerThreadDispatcher asyncDispatcher = clock::post;
        UiScheduler ui = new UiScheduler(driver, () -> { clock.checkOwner(); return Unit.INSTANCE; },
                256, 256, 64, Long.MAX_VALUE, () -> 0L, asyncDispatcher);

        // Open 30 idle channels alongside AndroidFrameDriver and BoundedMailbox (32 total channels).
        AtomicInteger idleChannelDrains = new AtomicInteger();
        List<FrameScheduler.FrameChannel> idleChannels = new ArrayList<>(30);
        for (int i = 0; i < 30; i++) {
            idleChannels.add(runtime.openChannel(new Object(), (tick, budget) -> {
                idleChannelDrains.incrementAndGet();
                return 0;
            }, 1));
        }
        check(runtime.channelCount() == 32, "32 channels registered on shared FrameScheduler");

        List<String> evictedKeys = Collections.synchronizedList(new ArrayList<>());
        List<FlightCache.EvictionReason> evictedReasons = Collections.synchronizedList(new ArrayList<>());
        FlightCache<String, Prepared> cache = FlightCache.<String, Prepared>builder(workers, clock::post)
                .weigher(v -> 1024L)
                .maxWeight(64L * 1024L)
                .evictionListener((key, value, reason) -> {
                    evictedKeys.add(key);
                    evictedReasons.add(reason);
                })
                .build();

        AtomicInteger produced = new AtomicInteger();
        FlightCache.Producer<String, Prepared> producer = (key, cancel) -> new Prepared(produced.incrementAndGet());
        FlightCache.Subscriber<Prepared> noopSubscriber = new FlightCache.Subscriber<Prepared>() {
            @Override public boolean isCurrent() { return true; }
            @Override public void onReady(Prepared value) { }
            @Override public void onFailed(Throwable error) { clock.failures.add(error); }
        };

        BindingLease mailboxLease = scope.lease(LifecycleScope.ALL);
        try {
            // Seed 8 entries k0..k7 (total weight 8 KiB).
            for (int i = 0; i < 8; i++) {
                cache.request("k" + i, producer, noopSubscriber);
            }
            workers.runInBackground();
            clock.pump();
            check(cache.stats().entries == 8 && cache.stats().weight == 8L * 1024L,
                    "seeded 8 weighted entries into FlightCache");

            // Concurrently read hot keys k0..k3 across 4 background threads while bursting 256 async UI updates.
            int threads = 4;
            int perThread = 64;
            CountDownLatch readyLatch = new CountDownLatch(threads);
            CountDownLatch goLatch = new CountDownLatch(1);
            CountDownLatch doneLatch = new CountDownLatch(threads);
            AtomicReference<Throwable> threadError = new AtomicReference<>();
            AtomicInteger appliedAsync = new AtomicInteger();
            AtomicInteger appliedMailbox = new AtomicInteger();
            StateSlot[] asyncSlots = new StateSlot[4];
            for (int s = 0; s < asyncSlots.length; s++) {
                asyncSlots[s] = new StateSlot("async-group", s);
            }
            Function0<Unit> asyncAction = () -> {
                appliedAsync.incrementAndGet();
                return Unit.INSTANCE;
            };
            BoundedMailbox.Slot mailboxSlot = mailbox.newSlot();
            WorkToken token = mailboxLease.token();

            int postsBeforeBurst = clock.postCount;
            int frameReqsBeforeBurst = clock.frameRequests;
            for (int t = 0; t < threads; t++) {
                final int tid = t;
                Thread worker = new Thread(() -> {
                    readyLatch.countDown();
                    try {
                        goLatch.await();
                        for (int i = 0; i < perThread; i++) {
                            String hotKey = "k" + ((tid + i) & 3);
                            FlightCache.Ticket<Prepared> ticket = cache.request(hotKey, producer, noopSubscriber);
                            if (ticket.status() != FlightCache.Status.READY || ticket.value() == null) {
                                throw new AssertionError("expected concurrent READY hit for " + hotKey);
                            }
                            SubmitResult res = ui.submitStateAsync(asyncSlots[i & 3], ALWAYS_VALID, asyncAction);
                            if (res instanceof SubmitResult.Rejected) {
                                throw new AssertionError("async submit unexpectedly rejected: " + res);
                            }
                        }
                        if (tid == 0) {
                            BoundedMailbox.Submission sub = mailbox.offerState(
                                    mailboxSlot, token, appliedMailbox::incrementAndGet);
                            if (!sub.accepted()) {
                                throw new AssertionError("mailbox offer rejected: " + sub.admission());
                            }
                        }
                    } catch (Throwable error) {
                        threadError.compareAndSet(null, error);
                    } finally {
                        doneLatch.countDown();
                    }
                }, "joint-burst-" + t);
                worker.setDaemon(true);
                worker.start();
            }
            check(readyLatch.await(10L, TimeUnit.SECONDS), "all burst threads ready");
            goLatch.countDown();
            check(doneLatch.await(10L, TimeUnit.SECONDS), "all burst threads finished");
            if (threadError.get() != null) throw new AssertionError("burst thread failed", threadError.get());

            int burstPosts = clock.postCount - postsBeforeBurst;
            check(burstPosts >= 1 && burstPosts <= 4,
                    "256 async UI updates + mailbox offer coalesced owner wakeups: " + burstPosts);
            clock.pump();
            check(ui.getPendingStateCount() == 4, "256 async updates coalesced to 4 unique slots");
            check(clock.frameRequests - frameReqsBeforeBurst == 1,
                    "UI scheduler and BoundedMailbox share one single physical frame request");
            clock.tick();
            check(appliedAsync.get() == 4, "all 4 coalesced async slots applied in one frame");
            check(appliedMailbox.get() == 1, "BoundedMailbox drained in the same single physical frame");
            check(idleChannelDrains.get() == 0, "30 silent channels were never touched during sparse dispatch");
            check(clock.frame == null, "physical frame cleared after full drain");

            // Deterministic hot promotion before trimToWeight verifies Dekker LRU ordering.
            for (int i = 0; i < 4; i++) {
                check(cache.peek("k" + i) != null, "hot key k" + i + " remains cached");
            }
            long reclaimed = cache.trimToWeight(4L * 1024L);
            check(reclaimed == 4L * 1024L, "trimToWeight(4 KiB) evicted exactly 4 KiB");
            check(cache.stats().entries == 4 && cache.stats().weight == 4L * 1024L,
                    "4 hot entries survive trimToWeight");
            for (int i = 0; i < 4; i++) {
                check(cache.peek("k" + i) != null, "hot key k" + i + " survived LRU trim");
                check(cache.peek("k" + (i + 4)) == null, "cold key k" + (i + 4) + " evicted by LRU trim");
            }
            check(evictedKeys.size() == 4, "eviction listener observed 4 trimmed entries");
            for (FlightCache.EvictionReason reason : evictedReasons) {
                check(reason == FlightCache.EvictionReason.CAPACITY, "trimToWeight reports CAPACITY eviction");
            }

            cache.clear();
            check(cache.stats().entries == 0 && cache.stats().weight == 0L, "clear() empties cache cleanly");
            check(evictedKeys.size() == 8, "clear() notified eviction listener for remaining 4 entries");
            FlightCache.Ticket<Prepared> rebuilt = cache.request("k0", producer, noopSubscriber);
            check(rebuilt.status() == FlightCache.Status.STARTED, "cache stays usable after clear()");
            workers.runInBackground();
            clock.pump();
            check(cache.peek("k0") != null, "rebuilt entry populated after clear()");

            // Close BoundedMailbox cleanly first (per MeguvizAndroid teardown order), then verify
            // upstream FrameScheduler.close() cascades cleanly to AndroidFrameDriver.
            mailboxLease.close();
            mailbox.close();
            scope.close();
            runtime.close();
            check(driver.isClosed(), "closing FrameScheduler cascades close to AndroidFrameDriver");
            check(clock.frame == null && runtime.channelCount() == 0,
                    "upstream close drops all 32 channels and pending frame");
            check(clock.failures.isEmpty(), "no failures in stage 3: " + clock.failures);
        } finally {
            if (!mailboxLease.isClosed()) mailboxLease.close();
            cache.close();
            ui.close();
            driver.close();
            if (!mailbox.isClosed()) mailbox.close();
            if (!scope.isClosed()) scope.close();
            for (FrameScheduler.FrameChannel channel : idleChannels) channel.close();
            runtime.close();
        }
    }

    /**
     * Stage 4 (opt-in when -PdrawableBridgeClasses is passed): exercises the real MeguvizBinding
     * double-gate pipeline (LifecycleScope + ResourceState + BoundedMailbox + MeguvizBinding)
     * without requiring compile-time presence of drawable-meguviz-android when omitted.
     */
    private static boolean verifyDrawableAndroidBridgeGating() throws Exception {
        String expectedBridgeUri = System.getProperty("meguviz.drawable.bridge.uri");
        if (expectedBridgeUri == null || expectedBridgeUri.isEmpty()) return false;

        Class<?> bindingClass = Class.forName("io.github.jichuo1.meguviz.drawable.meguviz.android.MeguvizBinding");
        verifyCandidate(bindingClass, "meguviz.drawable.bridge.uri");
        Class<?> registryInterface = Class.forName(
                "io.github.jichuo1.meguviz.drawable.meguviz.android.MeguvizBinding$RegistrySource");
        Class<?> listenerInterface = Class.forName(
                "io.github.jichuo1.meguviz.drawable.meguviz.android.MeguvizBinding$Listener");
        Class<?> requestClass = Class.forName(
                "io.github.jichuo1.meguviz.drawable.meguviz.android.MeguvizBinding$Request");
        Class<?> postingClass = Class.forName(
                "io.github.jichuo1.meguviz.drawable.meguviz.android.MeguvizBinding$Posting");

        Method createMethod = bindingClass.getMethod(
                "create", LifecycleScope.class, ResourceState.class, BoundedMailbox.class, registryInterface, long.class);
        Method beginMethod = bindingClass.getMethod("begin", String.class);
        Method postMethod = bindingClass.getMethod(
                "post", requestClass, Object.class, BindingScope.Installer.class, SlotBinding.Releaser.class, listenerInterface);
        Method commitMethod = bindingClass.getMethod(
                "commit", requestClass, Object.class, BindingScope.Installer.class, SlotBinding.Releaser.class);
        Method acceptedMethod = postingClass.getMethod("accepted");

        Clock clock = new Clock();
        LifecycleScope scope = new LifecycleScope(clock, clock.failures::add);
        scope.setAttached(true);
        scope.setStarted(true);
        scope.setVisible(true);
        ResourceSnapshot snapshot = new ResourceSnapshot(420, 1.0f, "en-US", 0, 16, 411, 915, 0, "bridge-v1");
        ResourceState resources = new ResourceState(clock, "joint.bridge", snapshot, 8);
        FrameScheduler scheduler = new FrameScheduler(clock, clock, clock.failures::add, 64);
        BoundedMailbox mailbox = new BoundedMailbox(scope, scheduler, clock.failures::add, 16, 64, 16);

        Object registry = Proxy.newProxyInstance(
                bindingClass.getClassLoader(),
                new Class<?>[] { registryInterface },
                (proxy, method, methodArgs) -> "revision".equals(method.getName()) ? Long.valueOf(0L) : null);
        List<String> listenerResults = new ArrayList<>();
        List<Throwable> listenerFailures = new ArrayList<>();
        Object listener = Proxy.newProxyInstance(
                bindingClass.getClassLoader(),
                new Class<?>[] { listenerInterface },
                (proxy, method, methodArgs) -> {
                    if ("onResult".equals(method.getName())) {
                        listenerResults.add(String.valueOf(methodArgs[0]));
                    } else if ("onFailure".equals(method.getName())) {
                        listenerFailures.add((Throwable) methodArgs[0]);
                    }
                    return null;
                });

        List<Prepared> installed = new ArrayList<>();
        List<Prepared> released = new ArrayList<>();
        BindingScope.Installer<Prepared> installer = value -> {
            installed.add(value);
            return true;
        };
        SlotBinding.Releaser<Prepared> releaser = released::add;

        AutoCloseable binding = null;
        try {
            binding = (AutoCloseable) invoke(createMethod, null, scope, resources, mailbox, registry, Long.valueOf(1L));
            Prepared p1 = new Prepared(1);
            Prepared p2 = new Prepared(2);
            Prepared p3 = new Prepared(3);
            Prepared p4 = new Prepared(4);

            // Replacement in same mailbox slot must release p1 and install p2 on single frame tick.
            Object req1 = invoke(beginMethod, binding, "bg");
            Object post1 = invoke(postMethod, binding, req1, p1, installer, releaser, listener);
            check(Boolean.TRUE.equals(invoke(acceptedMethod, post1)), "first MeguvizBinding.post accepted");
            check(installed.isEmpty() && released.isEmpty(), "posted update waits for frame drain");

            Object req2 = invoke(beginMethod, binding, "bg");
            Object post2 = invoke(postMethod, binding, req2, p2, installer, releaser, listener);
            check(Boolean.TRUE.equals(invoke(acceptedMethod, post2)), "superseding MeguvizBinding.post accepted");
            check(released.equals(List.of(p1)), "superseded payload p1 released immediately");

            clock.pump();
            clock.tick();
            check(installed.equals(List.of(p2)), "latest payload p2 committed in one upstream frame");
            check(listenerResults.equals(List.of("COMMITTED")), "listener received COMMITTED for p2");

            // Theme invalidation before frame tick must drop in-flight p3 and invoke releaser.
            Object req3 = invoke(beginMethod, binding, "bg");
            Object post3 = invoke(postMethod, binding, req3, p3, installer, releaser, listener);
            check(Boolean.TRUE.equals(invoke(acceptedMethod, post3)), "p3 accepted before theme invalidation");
            resources.invalidateTheme();
            clock.pump();
            clock.tick();
            check(installed.equals(List.of(p2)), "stale payload p3 never installed after theme invalidation");
            check(released.equals(List.of(p1, p3)), "stale payload p3 released cleanly");

            // Synchronous owner-thread commit after epoch refresh succeeds immediately.
            Object req4 = invoke(beginMethod, binding, "sync");
            Object syncOutcome = invoke(commitMethod, binding, req4, p4, installer, releaser);
            check("COMMITTED".equals(String.valueOf(syncOutcome)), "synchronous MeguvizBinding.commit returns COMMITTED");
            check(installed.equals(List.of(p2, p4)), "synchronous commit installed p4");
            check(listenerFailures.isEmpty() && clock.failures.isEmpty(), "no failures in stage 4");

            // Closing LifecycleScope cascades cleanly to MeguvizBinding and BoundedMailbox.
            scope.close();
            check(scope.isClosed() && mailbox.isClosed(), "scope.close() cascades cleanly to BoundedMailbox");
        } finally {
            if (binding != null && !scope.isClosed()) binding.close();
            if (!mailbox.isClosed()) mailbox.close();
            if (!scope.isClosed()) scope.close();
            scheduler.close();
            resources.close();
        }
        check(clock.frame == null && scheduler.channelCount() == 0, "stage 4 leaves no pending frame or channel");
        return true;
    }

    /** Stage 5: Steady-state cross-repository latency and ThreadMXBean allocation benchmark + regression guard. */
    private static void measureSteadyStateJointPipeline() throws Exception {
        int warmup = Integer.getInteger("meguviz.joint.warmup", DEFAULT_WARMUP);
        int rounds = Integer.getInteger("meguviz.joint.rounds", DEFAULT_ROUNDS);
        long maxBytesPerFrame = Long.getLong("meguviz.joint.maxBytesPerFrame", 2048L);
        check(warmup >= 1 && rounds >= 1, "positive steady-state warmup and round counts required");

        Clock clock = new Clock();
        Workers workers = new Workers();
        FrameScheduler runtime = new FrameScheduler(clock, clock, clock.failures::add, 64);
        AndroidFrameDriver driver = new AndroidFrameDriver(clock, runtime, new Object());
        UiScheduler ui = new UiScheduler(driver, () -> { clock.checkOwner(); return Unit.INSTANCE; },
                64, 64, 64, Long.MAX_VALUE, () -> 0L, null);
        FlightCache<String, Prepared> cache = FlightCache.<String, Prepared>builder(workers, clock::post).build();

        String[] keys = new String[STEADY_SLOTS];
        StateSlot[] slots = new StateSlot[STEADY_SLOTS];
        for (int i = 0; i < STEADY_SLOTS; i++) {
            keys[i] = "steady-" + i;
            slots[i] = new StateSlot("steady-group", i);
        }
        AtomicInteger produced = new AtomicInteger();
        FlightCache.Producer<String, Prepared> producer = (key, cancel) -> new Prepared(produced.incrementAndGet());
        FlightCache.Subscriber<Prepared> noopSubscriber = new FlightCache.Subscriber<Prepared>() {
            @Override public boolean isCurrent() { return true; }
            @Override public void onReady(Prepared value) { }
            @Override public void onFailed(Throwable error) { clock.failures.add(error); }
        };

        try {
            // Seed all 8 steady-state entries off-thread so steady loop exercises 100% READY hits.
            for (String key : keys) cache.request(key, producer, noopSubscriber);
            workers.runInBackground();
            clock.pump();
            check(produced.get() == STEADY_SLOTS, "all steady-state cache keys seeded once");

            long frameTime = 16_666_667L;
            for (int r = 0; r < warmup; r++) {
                frameTime += 16_666_667L;
                runSteadyRound(cache, keys, producer, noopSubscriber, ui, slots, clock, frameTime);
            }

            ThreadMXBean allocation = allocationBean();
            long[] elapsed = new long[rounds];
            int consumedBefore = STEADY_CONSUMED.get();
            long allocBefore = allocation == null ? 0L : allocation.getCurrentThreadAllocatedBytes();
            for (int r = 0; r < rounds; r++) {
                frameTime += 16_666_667L;
                long start = System.nanoTime();
                runSteadyRound(cache, keys, producer, noopSubscriber, ui, slots, clock, frameTime);
                elapsed[r] = System.nanoTime() - start;
            }
            long bytesPerFrame = allocation == null
                    ? -1L
                    : (allocation.getCurrentThreadAllocatedBytes() - allocBefore) / rounds;

            check(STEADY_CONSUMED.get() - consumedBefore == rounds * STEADY_SLOTS,
                    "every steady-state frame drained all 8 slots");
            check(produced.get() == STEADY_SLOTS, "steady-state hits never triggered extra background production");
            check(clock.failures.isEmpty(), "no failures during steady-state joint benchmark");
            if (bytesPerFrame >= 0L) {
                check(bytesPerFrame <= maxBytesPerFrame,
                        "steady-state joint allocation regression: " + bytesPerFrame
                                + " B/frame > ceiling " + maxBytesPerFrame + " B/frame");
            }

            Arrays.sort(elapsed);
            long median = elapsed[rounds / 2];
            long p95 = elapsed[(int) ((rounds - 1) * 0.95)];
            long p99 = elapsed[(int) ((rounds - 1) * 0.99)];
            System.out.println("scenario,slots,rounds,median_ns,p95_ns,p99_ns,bytes_per_frame");
            System.out.println("joint_steady," + STEADY_SLOTS + "," + rounds + ","
                    + median + "," + p95 + "," + p99 + "," + bytesPerFrame);
        } finally {
            cache.close();
            ui.close();
            driver.close();
            runtime.close();
        }
        check(clock.frame == null && runtime.channelCount() == 0, "stage 5 releases all registrations");
    }

    private static void runSteadyRound(
            FlightCache<String, Prepared> cache,
            String[] keys,
            FlightCache.Producer<String, Prepared> producer,
            FlightCache.Subscriber<Prepared> subscriber,
            UiScheduler ui,
            StateSlot[] slots,
            Clock clock,
            long frameTime
    ) {
        for (int i = 0; i < STEADY_SLOTS; i++) {
            FlightCache.Ticket<Prepared> hit = cache.request(keys[i], producer, subscriber);
            if (hit.status() != FlightCache.Status.READY) {
                throw new AssertionError("expected READY hit in steady loop for " + keys[i]);
            }
            ui.submitState(slots[i], ALWAYS_VALID, STEADY_ACTION);
        }
        clock.tickWithDeadline(frameTime, frameTime + 8_000_000L, frameTime + 16_666_667L);
        if (ui.getPendingStateCount() != 0 || clock.frame != null) {
            throw new AssertionError("steady round did not drain cleanly");
        }
    }

    private static ThreadMXBean allocationBean() {
        java.lang.management.ThreadMXBean generic = ManagementFactory.getThreadMXBean();
        if (generic instanceof ThreadMXBean && ((ThreadMXBean) generic).isThreadAllocatedMemorySupported()) {
            ((ThreadMXBean) generic).setThreadAllocatedMemoryEnabled(true);
            return (ThreadMXBean) generic;
        }
        return null;
    }

    private static Object invoke(Method method, Object target, Object... args) throws Exception {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException error) {
            Throwable cause = error.getCause();
            if (cause instanceof Error) throw (Error) cause;
            if (cause instanceof Exception) throw (Exception) cause;
            throw new AssertionError(cause);
        }
    }

    private static void verifyCandidate(Class<?> type, String property) throws Exception {
        String expectedUri = System.getProperty(property);
        check(expectedUri != null && !expectedUri.isEmpty(), "candidate identity is explicit: " + property);
        String actualUri = type.getProtectionDomain().getCodeSource().getLocation().toExternalForm();
        boolean matches = actualUri.equals(expectedUri);
        if (!matches && actualUri.startsWith("file:") && expectedUri.startsWith("file:")) {
            File actualFile = new File(URI.create(actualUri)).getCanonicalFile();
            File expectedFile = new File(URI.create(expectedUri)).getCanonicalFile();
            matches = actualFile.equals(expectedFile);
        }
        check(matches, type.getSimpleName() + " loads from the selected candidate (" + actualUri + " != " + expectedUri + ")");
    }

    private static void verifyLocalUiCandidate(Class<?> type, String rootProperty) throws Exception {
        String rootUri = System.getProperty(rootProperty);
        if (rootUri == null || rootUri.isEmpty()) return;
        String actualUri = type.getProtectionDomain().getCodeSource().getLocation().toExternalForm();
        check(actualUri.startsWith("file:"), type.getSimpleName() + " code source must be local file URI: " + actualUri);
        String rootPath = new File(URI.create(rootUri)).getCanonicalPath();
        String actualPath = new File(URI.create(actualUri)).getCanonicalPath();
        String prefix = rootPath.endsWith(File.separator) ? rootPath : rootPath + File.separator;
        check(actualPath.startsWith(prefix) || actualPath.equals(rootPath),
                type.getSimpleName() + " loads from local MeguvizUI worktree (" + actualPath + " outside " + rootPath + ")");
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
        checks++;
    }
}
