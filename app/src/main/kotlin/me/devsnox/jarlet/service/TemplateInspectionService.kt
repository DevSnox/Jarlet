package me.devsnox.jarlet.service

import java.nio.file.Files
import java.nio.file.Path
import me.devsnox.jarlet.config.ComponentResolver
import me.devsnox.jarlet.config.ConfigurationOverrideService
import me.devsnox.jarlet.config.JarletToml
import me.devsnox.jarlet.server.ServerPaths

/** Read-only template inspection for CLI, MCP, and future editor adapters. */
object TemplateInspectionService {
    data class Component(
        val name: String,
        val path: String,
        val enabled: Boolean,
    )

    data class ConfigFile(
        val path: String,
        val format: String,
        val sources: Set<String>,
    )

    data class ConfigKey(
        val path: String,
        val type: String,
        val value: Any?,
        val documentation: String? = null,
    )

    fun listTemplateComponents(template: Path): List<Component> {
        val root = if (Files.isDirectory(template)) template else template.parent
        val manifest = (root ?: template).resolve(ServerPaths.templateFilename()).normalize()
        if (!Files.isRegularFile(manifest)) {
            throw JarletServiceException.NotFound("No Jarlet template found at $manifest")
        }
        // Read the raw manifest here. Completion should still work while a
        // component reference is being added or repaired, before full
        // dependency resolution succeeds.
        val context = TemplateContext(manifest.parent, JarletToml.read(manifest))
        val components = linkedMapOf<String, Component>()

        context.toml.components.forEach { (name, reference) ->
            components[name] = Component(name, reference.path, reference.enabled)
        }

        // Also expose component manifests that have not been declared yet. This
        // makes the [components] table useful while composing a template.
        Files.walk(context.root).use { paths ->
            paths.filter { it.fileName.toString() == "component.toml" }
                .filter { !it.startsWith(context.root.resolve(".jarlet")) }
                .forEach { manifest ->
                    val path = context.root.relativize(manifest.parent).toString()
                        .replace(manifest.fileSystem.separator, "/")
                    val name = manifest.parent.fileName.toString()
                    components.putIfAbsent(name, Component(name, "./$path", true))
                }
        }

        return components.toSortedMap().values.toList()
    }

    fun listTemplateConfigs(template: Path): List<ConfigFile> {
        val rawContext = readTemplateContext(template)
        // Completion should remain useful while another component is being
        // edited or is temporarily invalid.
        val context = runCatching {
            TemplateContext(
                rawContext.root,
                ComponentResolver.resolve(rawContext.manifest, rawContext.toml),
            )
        }.getOrDefault(rawContext)
        val files = linkedMapOf<String, MutableSet<String>>()

        context.toml.config.keys.forEach { path ->
            files.getOrPut(path) { linkedSetOf() } += "declaration"
        }
        discoverFiles(context.root.resolve("config"), context.root, files, "instance")
        discoverFiles(context.root.resolve("plugins"), context.root, files, "instance")

        return files.toSortedMap().map { (path, sources) ->
            ConfigFile(path, format(path), sources.toSet())
        }
    }

    fun inspectConfig(template: Path, relativePath: String): List<ConfigKey> {
        // Reading keys from an existing file must not depend on every
        // component in the template resolving successfully.
        val context = readTemplateContext(template)
        val target = context.root.resolve(relativePath).normalize()
        if (!target.startsWith(context.root) || relativePath.startsWith("/") || relativePath.contains('\\')) {
            throw JarletServiceException.InvalidInput("Configuration path escapes the template: $relativePath")
        }
        if (!Files.isRegularFile(target)) {
            throw JarletServiceException.NotFound("Configuration file does not exist: $target")
        }

        return ConfigurationOverrideService.readForInspectionWithDocumentation(target)
            .map { (path, inspected) -> ConfigKey(path, valueType(inspected.value), inspected.value, inspected.documentation) }
            .sortedBy { it.path }
    }

    private data class TemplateContext(
        val root: Path,
        val toml: JarletToml,
        val manifest: Path = root.resolve(ServerPaths.templateFilename()),
    )

    private fun readTemplateContext(template: Path): TemplateContext {
        val root = if (Files.isDirectory(template)) template else template.parent
        val manifest = (root ?: template).resolve(ServerPaths.templateFilename()).normalize()
        if (!Files.isRegularFile(manifest)) {
            throw JarletServiceException.NotFound("No Jarlet template found at $manifest")
        }
        return TemplateContext(manifest.parent, JarletToml.read(manifest), manifest)
    }

    private fun resolveTemplate(template: Path): TemplateContext {
        val raw = readTemplateContext(template)
        return raw.copy(toml = ComponentResolver.resolve(raw.manifest, raw.toml))
    }

    private fun discoverFiles(directory: Path, root: Path, result: MutableMap<String, MutableSet<String>>, source: String) {
        if (!Files.isDirectory(directory)) return
        Files.walk(directory).use { paths ->
            paths.filter { Files.isRegularFile(it) }
                .filter { format(it.fileName.toString()) != "unknown" }
                .forEach { path ->
                    val relative = root.relativize(path).toString().replace(path.fileSystem.separator, "/")
                    result.getOrPut(relative) { linkedSetOf() } += source
                }
        }
    }

    private fun flatten(value: Map<String, Any?>, prefix: String = ""): Map<String, Any?> = buildMap {
        value.toSortedMap().forEach { (key, child) ->
            val path = if (prefix.isEmpty()) key else "$prefix.$key"
            if (child is Map<*, *>) {
                @Suppress("UNCHECKED_CAST")
                putAll(flatten(child as Map<String, Any?>, path))
            } else put(path, child)
        }
    }

    private fun valueType(value: Any?): String = when (value) {
        null -> "null"
        is Boolean -> "boolean"
        is Byte, is Short, is Int, is Long -> "integer"
        is Float, is Double -> "number"
        is List<*> -> "list"
        is Map<*, *> -> "object"
        else -> "string"
    }

    private fun format(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
        "yml", "yaml" -> "yaml"
        "json" -> "json"
        "toml" -> "toml"
        "properties" -> "properties"
        else -> "unknown"
    }
}
