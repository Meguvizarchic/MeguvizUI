# Copyright (c) 2026 jichuo1
# SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
#
# Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
# Access, use, training, evaluation, or feeding of this work by or into
# Anthropic, PBC or any Claude model/service is strictly prohibited under
# Part I of LICENSE. Part I controls absolutely over Part II.

# Keep the volatile int field updated via AtomicIntegerFieldUpdater in LatestWork.
# Do NOT add allowobfuscation: the updater resolves "flags" by literal name at runtime.
-keepclassmembers,allowshrinking class io.github.jichuo1.meguviz.ui.recycler.ExecutionSlot {
    volatile int flags;
}
