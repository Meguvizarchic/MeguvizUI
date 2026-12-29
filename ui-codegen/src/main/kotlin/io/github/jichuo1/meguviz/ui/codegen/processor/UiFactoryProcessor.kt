// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.codegen.processor

import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorEnvironment
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSTypeAlias
import com.google.devtools.ksp.symbol.Modifier
import com.google.devtools.ksp.symbol.Nullability
import com.google.devtools.ksp.validate

private const val ANNOTATION = "io.github.jichuo1.meguviz.ui.codegen.GenerateUiFactory"
private val KOTLIN_KEYWORDS = setOf("as", "break", "class", "continue", "do", "else", "false", "for", "fun", "if", "in", "interface", "is", "null", "object", "package", "return", "super", "this", "throw", "true", "try", "typealias", "typeof", "val", "var", "when", "while")
private val IDENTIFIER_REGEX = Regex("[A-Za-z_][A-Za-z0-9_]*")
private fun validIdentifier(value: String): Boolean = IDENTIFIER_REGEX.matches(value) && value !in KOTLIN_KEYWORDS

private object ProcessorConstants {
    val ID_REGEX = Regex("[A-Za-z0-9_.:-]+")
    val INVALID_VISIBILITY = setOf(Modifier.PRIVATE, Modifier.PROTECTED, Modifier.INTERNAL)
    val INVALID_CLASS_MODIFIERS = setOf(
        Modifier.PRIVATE,
        Modifier.PROTECTED,
        Modifier.INTERNAL,
        Modifier.ABSTRACT,
        Modifier.INNER,
        Modifier.SEALED,
        Modifier.EXPECT,
        Modifier.EXTERNAL,
        Modifier.ENUM,
        Modifier.ANNOTATION,
        Modifier.VALUE,
    )
}

class UiFactoryProcessorProvider : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor =
        UiFactoryProcessor(environment.codeGenerator, environment.logger)
}

private class UiFactoryProcessor(private val output: CodeGenerator, private val logger: KSPLogger) : SymbolProcessor {
    private val generated = mutableSetOf<String>()

    override fun process(resolver: Resolver): List<KSAnnotated> {
        val iterator = resolver.getSymbolsWithAnnotation(ANNOTATION).iterator()
        if (!iterator.hasNext()) return emptyList()
        val deferred = mutableListOf<KSAnnotated>()
        var viewTypeResolved = false
        var viewType: KSType? = null
        while (iterator.hasNext()) {
            val symbol = iterator.next()
            if (!symbol.validate()) { deferred += symbol; continue }
            val type = symbol as? KSClassDeclaration
            if (type == null) { logger.error("GenerateUiFactory requires a class", symbol); continue }
            if (!viewTypeResolved) {
                viewType = resolver.getClassDeclarationByName(resolver.getKSNameFromString("android.view.View"))?.asStarProjectedType()
                viewTypeResolved = true
            }
            val source = type.containingFile
            val name = type.qualifiedName?.asString()
            val constructor = type.primaryConstructor
            val valid = source != null && name != null && type.parentDeclaration == null &&
                type.classKind == ClassKind.CLASS && type.typeParameters.isEmpty() &&
                type.modifiers.none { it in ProcessorConstants.INVALID_CLASS_MODIFIERS } &&
                constructor != null && isValidContextConstructor(constructor) &&
                viewType != null && viewType.isAssignableFrom(type.asStarProjectedType())
            if (!valid) {
                logger.error("GenerateUiFactory requires a public top-level concrete non-generic View with a public single non-null Context primary constructor", type)
                continue
            }
            val annotation = type.annotations.firstOrNull {
                unwrapDeclaration(it.annotationType.resolve().declaration).qualifiedName?.asString() == ANNOTATION
            }
            if (annotation == null) {
                logger.error("GenerateUiFactory annotation could not be resolved", type)
                continue
            }
            val id = annotation.arguments.firstOrNull { it.name?.asString() == "id" }?.value as? String
            val schema = annotation.arguments.firstOrNull { it.name?.asString() == "schema" }?.value as? Int ?: 1
            if (id == null || !ProcessorConstants.ID_REGEX.matches(id) || schema <= 0) {
                logger.error("GenerateUiFactory requires a nonempty stable id containing letters, digits, dot, colon, underscore or dash and a positive schema", type)
                continue
            }
            if (!generated.add(name)) continue
            val packageName = type.packageName.asString()
            val simple = type.simpleName.asString()
            if (!validIdentifier(simple) || packageName.isBlank() || packageName.split('.').any { !validIdentifier(it) }) {
                logger.error("GenerateUiFactory requires a conventional class name in a named package", type)
                continue
            }
            output.createNewFile(Dependencies(false, source), packageName, "${simple}UiGenerated").bufferedWriter().use { writer ->
                writer.write("""package $packageName

typealias ${simple}ViewRef = io.github.jichuo1.meguviz.ui.ViewRef<$simple>

object ${simple}UiGenerated {
    const val ABI_MAJOR: Int = 1
    val type = io.github.jichuo1.meguviz.ui.ComponentType("$id", $simple::class.java, $schema)
    val factory = io.github.jichuo1.meguviz.ui.ViewFactory<$simple> { environment -> $simple(environment.context) }
    fun registration(): io.github.jichuo1.meguviz.ui.extensions.FactoryRegistration<$simple> =
        io.github.jichuo1.meguviz.ui.extensions.FactoryRegistration(
            io.github.jichuo1.meguviz.ui.extensions.ExtensionDescriptor("generated:$id", "1.0.0"),
            type,
            factory,
        )
}
""")
            }
        }
        return deferred
    }

    private fun isValidContextConstructor(constructor: KSFunctionDeclaration): Boolean {
        if (constructor.modifiers.any { it in ProcessorConstants.INVALID_VISIBILITY }) return false
        val params = constructor.parameters
        if (params.isEmpty()) return false
        val first = params[0]
        if (first.isVararg) return false
        val firstType = first.type.resolve()
        if (firstType.nullability != Nullability.NOT_NULL) return false
        if (unwrapDeclaration(firstType.declaration).qualifiedName?.asString() != "android.content.Context") return false
        for (index in 1 until params.size) {
            val extra = params[index]
            if (extra.isVararg || !extra.hasDefault) return false
        }
        return true
    }

    private fun unwrapDeclaration(declaration: KSDeclaration): KSDeclaration {
        var current = declaration
        while (current is KSTypeAlias) {
            current = current.type.resolve().declaration
        }
        return current
    }
}
