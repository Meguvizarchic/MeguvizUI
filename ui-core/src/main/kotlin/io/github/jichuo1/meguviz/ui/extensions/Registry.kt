// Copyright (c) 2026 jichuo1
// SPDX-License-Identifier: LicenseRef-AGPLNC-3.0-Strict
//
// Licensed under the AGPL-3.0 + NO CLAUDE Strict License (AGPLNC-3.0-Strict).
// Access, use, training, evaluation, or feeding of this work by or into
// Anthropic, PBC or any Claude model/service is strictly prohibited under
// Part I of LICENSE. Part I controls absolutely over Part II.

package io.github.jichuo1.meguviz.ui.extensions

import android.view.View
import io.github.jichuo1.meguviz.ui.ComponentType
import io.github.jichuo1.meguviz.ui.CreationEnvironment
import io.github.jichuo1.meguviz.ui.ViewFactory
import java.util.ArrayDeque
import java.util.Objects

/**
 * Metadata declaring an extension provider's identity, SPI version (`1.0`), required capabilities,
 * dependencies, explicit [overrides], and [priority]. Must target `thread = "main"` and
 * `lifetime = "session"`.
 */
data class ExtensionDescriptor(
    val id: String,
    val version: String,
    val spiMajor: Int = 1,
    val spiMinor: Int = 0,
    val requiredCapabilities: Set<String> = emptySet(),
    val dependencies: Set<String> = emptySet(),
    val overrides: Set<String> = emptySet(),
    val priority: Int = 0,
    val thread: String = "main",
    val lifetime: String = "session",
) {
    init {
        require(id.isNotBlank()) { "ExtensionDescriptor id must not be blank" }
        require(version.isNotBlank()) { "ExtensionDescriptor version must not be blank for '$id'" }
        require(spiMajor > 0) { "ExtensionDescriptor spiMajor must be > 0, got $spiMajor for '$id'" }
        require(spiMinor >= 0) { "ExtensionDescriptor spiMinor must be >= 0, got $spiMinor for '$id'" }
        validateNonBlankSet("requiredCapabilities", requiredCapabilities)
        validateNonBlankSet("dependencies", dependencies)
        validateNonBlankSet("overrides", overrides)
    }

    private fun validateNonBlankSet(name: String, values: Set<String>) {
        for (raw in values) {
            val item = Objects.requireNonNull(
                raw,
                "ExtensionDescriptor '$id' $name must not contain null",
            )
            require(item.isNotBlank()) {
                "ExtensionDescriptor '$id' $name must not contain blank entries"
            }
        }
    }
}

/** Pairs an [ExtensionDescriptor] with a [ComponentType] and its direct [ViewFactory] for [RegistrySnapshot.install]. */
class FactoryRegistration<V : View>(val descriptor: ExtensionDescriptor, val type: ComponentType<V>, val factory: ViewFactory<V>)

/** Own this snapshot in a session, never in a process-global registry. */
class RegistrySnapshot private constructor(private val entries: Map<String, FactoryRegistration<*>>) {
    var candidateChecks: Long = 0; private set

    fun <V : View> resolve(type: ComponentType<V>): ResolvedBinding<V> {
        candidateChecks++
        val entry = requireNotNull(entries[type.id]) { "No provider for ${type.id}" }
        require(entry.type.schema == type.schema && entry.type.viewClass === type.viewClass) {
            "Component schema/type mismatch for '${type.id}': registered=(schema=${entry.type.schema}, type=${entry.type.viewClass.name}), requested=(schema=${type.schema}, type=${type.viewClass.name})"
        }
        @Suppress("UNCHECKED_CAST")
        return ResolvedBinding(type, entry.descriptor.id, entry.factory as ViewFactory<V>)
    }

    companion object {
        @JvmStatic
        fun install(registrations: List<FactoryRegistration<*>>, capabilities: Set<String> = emptySet()): RegistrySnapshot {
            val frozen = registrations.map { entry ->
                FactoryRegistration(entry.descriptor.copy(
                    requiredCapabilities = entry.descriptor.requiredCapabilities.toSet(),
                    dependencies = entry.descriptor.dependencies.toSet(), overrides = entry.descriptor.overrides.toSet(),
                ), entry.type, entry.factory)
            }
            val ids = frozen.map { it.descriptor.id }
            require(ids.distinct().size == ids.size) {
                val duplicates = ids.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
                "Duplicate provider id: $duplicates"
            }
            val byId = frozen.associateBy { it.descriptor.id }
            val done = HashSet<String>(frozen.size * 2)
            val visiting = HashSet<String>()
            val nodeStack = ArrayDeque<String>()
            val iterStack = ArrayDeque<Iterator<String>>()
            for (rootId in ids) {
                if (rootId in done) continue
                if (!visiting.add(rootId)) {
                    throw IllegalArgumentException("Extension dependency cycle involving '$rootId'")
                }
                val rootDescriptor = requireNotNull(byId[rootId]) { "Missing dependency: '$rootId'" }.descriptor
                validateDescriptor(rootDescriptor, capabilities, byId)
                nodeStack.addLast(rootId)
                iterStack.addLast(rootDescriptor.dependencies.iterator())
                while (nodeStack.isNotEmpty()) {
                    val iter = iterStack.peekLast()!!
                    if (iter.hasNext()) {
                        val depId = iter.next()
                        if (depId in done) continue
                        if (!visiting.add(depId)) {
                            throw IllegalArgumentException("Extension dependency cycle involving '$depId'")
                        }
                        val depDescriptor = requireNotNull(byId[depId]) {
                            "Missing dependency: '$depId' (required by '${nodeStack.peekLast()}')"
                        }.descriptor
                        validateDescriptor(depDescriptor, capabilities, byId)
                        nodeStack.addLast(depId)
                        iterStack.addLast(depDescriptor.dependencies.iterator())
                    } else {
                        iterStack.removeLast()
                        val finished = nodeStack.removeLast()
                        visiting.remove(finished)
                        done.add(finished)
                    }
                }
            }
            val selected = frozen.groupBy { it.type.id }.mapValues { (componentId, group) ->
                if (group.size == 1) group.single()
                else {
                    val winner = group.maxBy { it.descriptor.priority }
                    require(group.count { it.descriptor.priority == winner.descriptor.priority } == 1) {
                        "Ambiguous provider priority ${winner.descriptor.priority} for component '$componentId'"
                    }
                    require(winner.descriptor.overrides.containsAll(group.filter { it !== winner }.map { it.descriptor.id })) {
                        "Provider conflict for component '$componentId' requires explicit override from '${winner.descriptor.id}'"
                    }
                    require(group.all { it.type.schema == winner.type.schema && it.type.viewClass === winner.type.viewClass }) {
                        "Override changes component contract for '$componentId'"
                    }
                    winner
                }
            }
            return RegistrySnapshot(selected.toMap())
        }

        private fun validateDescriptor(
            descriptor: ExtensionDescriptor,
            capabilities: Set<String>,
            byId: Map<String, FactoryRegistration<*>>,
        ) {
            val id = descriptor.id
            require(descriptor.spiMajor == 1 && descriptor.spiMinor == 0) {
                "Unsupported SPI version ${descriptor.spiMajor}.${descriptor.spiMinor} for '$id'"
            }
            require(descriptor.thread == "main" && descriptor.lifetime == "session") {
                "Unsupported lifecycle/thread contract (thread='${descriptor.thread}', lifetime='${descriptor.lifetime}') for '$id'"
            }
            require(capabilities.containsAll(descriptor.requiredCapabilities)) {
                "Missing capabilities for '$id': required=${descriptor.requiredCapabilities}, provided=$capabilities"
            }
            require(descriptor.overrides.all { it in byId && it != id }) {
                "Invalid override: extension '$id' lists an override that is not a registered extension id, or lists itself. Overrides must name other registered extensions."
            }
        }
    }
}

/** Already resolved. Construction errors propagate once; there is no provider fallback. */
class ResolvedBinding<V : View> internal constructor(val type: ComponentType<V>, val providerId: String, private val factory: ViewFactory<V>) : ViewFactory<V> {
    override fun create(environment: CreationEnvironment): V = requireNotNull(type.viewClass.cast(factory.create(environment))) {
        "Factory '$providerId' returned null for component '${type.id}' (${type.viewClass.name})"
    }
}
