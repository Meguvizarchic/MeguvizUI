// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.android;

import io.github.jichuo1.meguviz.android.runtime.core.FrameTick;
import io.github.jichuo1.meguviz.android.runtime.core.OwnerDispatcher;
import io.github.jichuo1.meguviz.ui.scheduler.FrameBudget;
import io.github.jichuo1.meguviz.ui.scheduler.FrameTicket;
import java.util.Objects;
import kotlin.Unit;
import kotlin.jvm.functions.Function1;

/**
 * Package-private shared single-pending frame request slot and budget source cache for
 * {@link AndroidFrameDriver} and {@link AndroidWindowFrameDriver}. Package-private visibility keeps
 * it out of the published JVM public API surface while eliminating duplication across both drivers.
 */
final class FrameRequestSlot {
    private final OwnerDispatcher dispatcher;
    private final String owner;
    private Function1<? super FrameBudget, Unit> pendingCallback;
    private long requestGeneration;
    // Invariant: source == owner + ":" + upstreamSource; rebuilt only when the upstream label changes.
    private String upstreamSource = "unknown";
    private String source;

    FrameRequestSlot(OwnerDispatcher dispatcher, String owner) {
        this.dispatcher = dispatcher;
        this.owner = owner;
        this.source = owner + ":unknown";
    }

    boolean hasPending() {
        return pendingCallback != null;
    }

    long beginRequest(Function1<? super FrameBudget, Unit> callback) {
        long generation = ++requestGeneration;
        if (generation == 0L) generation = ++requestGeneration;
        pendingCallback = callback;
        return generation;
    }

    void rollbackRequest(long generation) {
        if (requestGeneration == generation) {
            pendingCallback = null;
        }
    }

    Function1<? super FrameBudget, Unit> takePending() {
        Function1<? super FrameBudget, Unit> callback = pendingCallback;
        pendingCallback = null;
        return callback;
    }

    void clear() {
        pendingCallback = null;
    }

    FrameTicket createTicket(long generation, Runnable onCancel) {
        return new GenerationTicket(this, generation, onCancel);
    }

    String sourceOf(FrameTick tick) {
        String upstream = tick.budgetSource();
        if (!Objects.equals(upstream, upstreamSource)) {
            source = owner + ":" + upstream;
            upstreamSource = upstream;
        }
        return source;
    }

    private boolean cancelIfCurrent(long generation) {
        dispatcher.checkOwner();
        if (generation != 0L && requestGeneration == generation && pendingCallback != null) {
            pendingCallback = null;
            return true;
        }
        return false;
    }

    private static final class GenerationTicket implements FrameTicket {
        private final FrameRequestSlot slot;
        private final long generation;
        private final Runnable onCancel;

        GenerationTicket(FrameRequestSlot slot, long generation, Runnable onCancel) {
            this.slot = slot;
            this.generation = generation;
            this.onCancel = onCancel;
        }

        @Override
        public void cancel() {
            if (slot.cancelIfCurrent(generation)) {
                onCancel.run();
            }
        }
    }

    @SuppressWarnings("deprecation")
    static boolean isFatal(Throwable error) {
        return error instanceof VirtualMachineError
                || error instanceof ThreadDeath
                || error instanceof LinkageError;
    }

    static Throwable combineFailure(Throwable current, Throwable next) {
        if (current == null) return next;
        if (current == next) return current;
        if (!isFatal(current) && isFatal(next)) {
            next.addSuppressed(current);
            return next;
        }
        current.addSuppressed(next);
        return current;
    }
}
