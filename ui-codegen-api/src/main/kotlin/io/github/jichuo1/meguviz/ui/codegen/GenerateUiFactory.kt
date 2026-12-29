// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.codegen

/**
 * Declares a public top-level concrete non-generic [android.view.View] with a public single
 * non-null `Context` primary constructor for KSP generation of `<View>UiGenerated` and
 * `<View>ViewRef` via `meguviz-ui-codegen`.
 *
 * When consuming with `meguviz-bom`, declare the BOM on both `compileOnly` and `ksp`
 * configurations.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.SOURCE)
annotation class GenerateUiFactory(val id: String, val schema: Int = 1)
