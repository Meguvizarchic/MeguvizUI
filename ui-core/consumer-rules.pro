# Copyright (c) 2026 jichuo1
# SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
#
# Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
# Access, use, training, evaluation, or feeding of this work by or into
# Anthropic, PBC or any Claude model/service is strictly prohibited under
# Part I of LICENSE. Part I controls absolutely over Part II.

# Prevent R8 full mode from horizontally merging API 27 legacy and API 33 VsyncCallback
# classes or narrowing ChoreographerFrameDriver.vsyncDriver to VsyncDriver on API 27-32 paths.
-keep,allowobfuscation,allowshrinking class io.github.jichuo1.meguviz.ui.scheduler.ChoreographerFrameDriver$VsyncDriver {
    <init>(...);
    public void onVsync(android.view.Choreographer$FrameData);
    public io.github.jichuo1.meguviz.ui.scheduler.FrameTicket requestFrame(kotlin.jvm.functions.Function1);
}
-keep,allowobfuscation,allowshrinking class io.github.jichuo1.meguviz.ui.scheduler.ChoreographerFrameDriver$VsyncDriver$OneShotVsync {
    <methods>;
}
-keep,allowobfuscation,allowshrinking class io.github.jichuo1.meguviz.ui.scheduler.ChoreographerFrameDriver$VsyncDriver$VsyncTicket {
    <methods>;
}
-keep,allowobfuscation,allowshrinking class io.github.jichuo1.meguviz.ui.scheduler.ChoreographerFrameDriver$LegacySlot {
    <init>(...);
    public void doFrame(long);
    public io.github.jichuo1.meguviz.ui.scheduler.FrameTicket requestFrame(kotlin.jvm.functions.Function1);
}
-keep,allowobfuscation,allowshrinking class io.github.jichuo1.meguviz.ui.scheduler.ChoreographerFrameDriver$LegacySlot$LegacyTicket {
    <methods>;
}
-keep,allowobfuscation,allowshrinking class io.github.jichuo1.meguviz.ui.scheduler.ChoreographerFrameDriver$OneShotLegacy {
    <methods>;
}
-keep,allowobfuscation,allowshrinking class io.github.jichuo1.meguviz.ui.scheduler.VsyncDelivery {
    <methods>;
}
-keepclassmembers,allowobfuscation,allowshrinking class io.github.jichuo1.meguviz.ui.scheduler.ChoreographerFrameDriver {
    private io.github.jichuo1.meguviz.ui.scheduler.UiFrameDriver vsyncDriver;
    private io.github.jichuo1.meguviz.ui.scheduler.ChoreographerFrameDriver$LegacySlot legacySlot;
}
