# Copyright (c) 2026 jichuo1
# SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
#
# Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
# Access, use, training, evaluation, or feeding of this work by or into
# Anthropic, PBC or any Claude model/service is strictly prohibited under
# Part I of LICENSE. Part I controls absolutely over Part II.

# Prevent R8 from merging or inlining the API 29+ Activity lifecycle registration helper
# into API 27-28 bytecode paths.
-keep,allowobfuscation,allowshrinking class io.github.jichuo1.meguviz.ui.widgets.ActivityCallbacksApi29 {
    <methods>;
}
