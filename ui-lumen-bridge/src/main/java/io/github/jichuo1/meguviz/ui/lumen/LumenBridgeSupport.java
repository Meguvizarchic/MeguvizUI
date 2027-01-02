// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.lumen;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import kotlin.Unit;
import kotlin.jvm.functions.Function1;

/**
 * Package-private failure-combining and managed cleanup helpers for {@link LumenUiBridge}.
 * Kept package-private so it stays out of the published JVM public API surface.
 */
final class LumenBridgeSupport {
    static final Set<String> BACKGROUND_PROPERTIES = Collections.singleton("background");

    private LumenBridgeSupport() { }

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

    static Throwable rollbackCloseable(Throwable primary, AutoCloseable resource) {
        Throwable combined = primary;
        if (resource != null) {
            try {
                resource.close();
            } catch (Throwable cleanup) {
                combined = combineFailure(combined, cleanup);
            }
        }
        return combined;
    }

    static Throwable closeRegistrationParts(AutoCloseable target, AutoCloseable lease, Runnable onClosed) {
        Throwable failure = null;
        if (target != null) {
            try {
                target.close();
            } catch (Throwable error) {
                failure = combineFailure(failure, error);
            }
        }
        if (lease != null) {
            try {
                lease.close();
            } catch (Throwable error) {
                failure = combineFailure(failure, error);
            }
        }
        if (onClosed != null) {
            try {
                onClosed.run();
            } catch (Throwable error) {
                failure = combineFailure(failure, error);
            }
        }
        return failure;
    }

    static <T> Throwable closeRegistrationParts(
            AutoCloseable target,
            AutoCloseable lease,
            Function1<? super T, Unit> onClosed,
            T registration) {
        Throwable failure = null;
        if (target != null) {
            try {
                target.close();
            } catch (Throwable error) {
                failure = combineFailure(failure, error);
            }
        }
        if (lease != null) {
            try {
                lease.close();
            } catch (Throwable error) {
                failure = combineFailure(failure, error);
            }
        }
        if (onClosed != null) {
            try {
                onClosed.invoke(registration);
            } catch (Throwable error) {
                failure = combineFailure(failure, error);
            }
        }
        return failure;
    }

    static Throwable closeAllReversed(List<? extends AutoCloseable> items, AutoCloseable ownedSession) {
        Throwable failure = null;
        for (int i = items.size() - 1; i >= 0; i--) {
            try {
                items.get(i).close();
            } catch (Throwable error) {
                failure = combineFailure(failure, error);
            }
        }
        if (ownedSession != null) {
            try {
                ownedSession.close();
            } catch (Throwable error) {
                failure = combineFailure(failure, error);
            }
        }
        return failure;
    }
}
