# Copyright (c) 2026 jichuo1
# SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
#
# Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
# Access, use, training, evaluation, or feeding of this work by or into
# Anthropic, PBC or any Claude model/service is strictly prohibited under
# Part I of LICENSE. Part I controls absolutely over Part II.

# Prevent R8 full mode from horizontally merging API 27 LegacySource and API 33 VsyncSource
# callbacks/tickets or narrowing ChoreographerFrameSource.delegate to VsyncSource on API 27-32.
-keepclassmembers,allowobfuscation,allowshrinking class io.github.jichuo1.meguviz.ui.frames.ChoreographerFrameSource {
    private io.github.jichuo1.meguviz.ui.frames.FrameSource delegate;
}
-keep,allowobfuscation,allowshrinking class io.github.jichuo1.meguviz.ui.frames.ChoreographerFrameSource$VsyncSource {
    <init>(...);
    public void onVsync(android.view.Choreographer$FrameData);
    public io.github.jichuo1.meguviz.ui.scheduler.FrameTicket requestFrame(kotlin.jvm.functions.Function1);
}
-keep,allowobfuscation,allowshrinking class io.github.jichuo1.meguviz.ui.frames.ChoreographerFrameSource$VsyncSource$* {
    <methods>;
}
-keep,allowobfuscation,allowshrinking class io.github.jichuo1.meguviz.ui.frames.ChoreographerFrameSource$LegacySource {
    <init>(...);
    public void doFrame(long);
    public io.github.jichuo1.meguviz.ui.scheduler.FrameTicket requestFrame(kotlin.jvm.functions.Function1);
}
-keep,allowobfuscation,allowshrinking class io.github.jichuo1.meguviz.ui.frames.ChoreographerFrameSource$LegacySource$* {
    <methods>;
}
-keep,allowobfuscation,allowshrinking class io.github.jichuo1.meguviz.ui.frames.VsyncSourceDelivery {
    <methods>;
}
