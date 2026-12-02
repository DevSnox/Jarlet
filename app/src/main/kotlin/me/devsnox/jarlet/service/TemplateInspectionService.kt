package me.devsnox.jarlet.service

import java.nio.file.Files
import java.nio.file.Path
import me.devsnox.jarlet.config.ComponentResolver
import me.devsnox.jarlet.config.ConfigurationOverrideService
import me.devsnox.jarlet.config.JarletToml
import me.devsnox.jarlet.server.ServerPaths

/** Read-only template inspection for CLI, MCP, and future editor adapters. */
object TemplateInspectionService {
    data class ConfigFile(
        val path: String,
        val format: String,
        val sources: Set<String>,
    )

    data class ConfigKey(
        val path: String,
        val type: String,
        val value: Any?,
    )

    fun listTemplateConfigs(template: Path): List<ConfigFile> {
        val context = resolveTemplate(template)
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
        val context = resolveTemplate(template)
        val target = context.root.resolve(relativePath).normalize()
        if (!target.startsWith(context.root) || relativePath.startsWith("/") || relativePath.contains('\\')) {
            throw JarletServiceException.InvalidInput("Configuration path escapes the template: $relativePath")
        }
        if (!Files.isRegularFile(target)) {
            throw JarletServiceException.NotFound("Configuration file does not exist: $target")
        }

        return flatten(ConfigurationOverrideService.readForInspection(target))
            .toSortedMap()
            .map { (path, value) -> ConfigKey(path, valueType(value), value) }
    }

    private data class TemplateContext(val root: Path, val toml: JarletToml)

    private fun resolveTemplate(template: Path): TemplateContext {
        val root = if (Files.isDirectory(template)) template else template.parent
        val manifest = (root ?: template).resolve(ServerPaths.templateFilename()).normalize()
        if (!Files.isRegularFile(manifest)) {
            throw JarletServiceException.NotFound("No Jarlet template found at $manifest")
        }
        val raw = JarletToml.read(manifest)
        return TemplateContext(manifest.parent, ComponentResolver.resolve(manifest, raw))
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
