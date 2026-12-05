package me.devsnox.jarlet.config

import java.nio.file.Files
import java.nio.file.Path
import org.tomlj.Toml
import org.tomlj.TomlTable

/**
 * Data model for a `jarlet.toml` server template.
 *
 * Read/write goes through [tomlj](https://github.com/tomlj/tomlj) -- see
 * [read]/[write] below for what that means in practice.
 *
 * tomlj is a plain Java TOML parser, not a kotlinx.serialization format
 * module: it hands back an [TomlTable]/`TomlParseResult` object tree that
 * has to be navigated by hand (`getString`, `getTable`, `getArray`, ...),
 * so [read] and [write] map that tree to/from this data model explicitly
 * instead of relying on `@Serializable`/`decodeFromString`.
 */
data class JarletToml(
    val template: Template,
    val server: Server,
    val plugins: List<Plugin> = emptyList(),
    val config: Map<String, Map<String, Any?>> = emptyMap(),
    val components: Map<String, ComponentRef> = emptyMap(),
    val files: List<FileDeclaration> = emptyList(),
    val reloads: List<ReloadDeclaration> = emptyList(),
) {
    data class Template(
        val name: String,
        val description: String? = null,
    )

    data class Server(
        val packageInfo: ServerPackage,
        val policy: Policy = Policy(),
        val runtime: ServerRuntime,
    )

    data class ServerPackage(
        val name: String,
        val version: String,
    )

    data class ServerRuntime(
        val memory: String,
        val port: Int,
        val onlineMode: Boolean,
    )

    /**
     * `source`/`id` are the source-agnostic plugin identity pair; `policy`
     * follows one of three shapes -- `{ pin = "<version>" }`,
     * `{ track = "latest" }`, or `{ track = "channel", channel = "..." }`
     * -- collapsed into one nullable-field data class, since tomlj's
     * inline tables don't carry a fixed Kotlin type either and this shape
     * is simplest for callers (see [me.devsnox.jarlet.command.ListCommand]).
     */
    data class Plugin(
        val source: String,
        val id: String,
        val policy: Policy = Policy(),
    )

    /**
     * Version-selection policy shape shared by [Plugin] and [Server] --
     * `{ pin = "<version>" }`, `{ track = "latest" }`, or
     * `{ track = "channel", channel = "..." }` -- collapsed into one
     * nullable-field data class, since tomlj's inline tables don't carry a
     * fixed Kotlin type either and this shape is simplest for callers (see
     * [me.devsnox.jarlet.command.ListCommand]). Not nested under [Plugin]
     * since [Server] needs the same shape too (e.g. pinning a
     * server-software build).
     */
    data class Policy(
        val pin: String? = null,
        val track: String? = null,
        val channel: String? = null,
    )

    data class ComponentRef(
        val path: String,
        val enabled: Boolean = true,
    )

    data class FileDeclaration(
        val source: String,
        val target: String,
    )

    data class ReloadDeclaration(
        val plugin: String,
        val command: String,
    )

    companion object {
        /** Reads and parses a `jarlet.toml`-shaped file at [path]. */
        fun read(path: Path): JarletToml {
            val root = Toml.parse(path)
            if (root.hasErrors()) {
                val messages = root.errors().joinToString(System.lineSeparator()) { it.toString() }
                throw IllegalArgumentException("Failed to parse $path as TOML:$messages")
            }

            val templateTable = root.getTable("template")
                ?: throw IllegalArgumentException("$path is missing the [template] table")
            val serverTable = root.getTable("server")
                ?: throw IllegalArgumentException("$path is missing the [server] table")

            val template = Template(
                name = templateTable.getString("name")
                    ?: throw IllegalArgumentException("$path is missing template.name"),
                description = templateTable.getString("description"),
            )

            val packageTable = serverTable.getTable("package")
                ?: throw IllegalArgumentException("$path is missing the [server.package] table")
            val runtimeTable = serverTable.getTable("runtime")
                ?: throw IllegalArgumentException("$path is missing the [server.runtime] table")
            val server = Server(
                packageInfo = ServerPackage(
                    name = packageTable.getString("name")
                        ?: throw IllegalArgumentException("$path is missing server.package.name"),
                    version = packageTable.getString("version")
                        ?: throw IllegalArgumentException("$path is missing server.package.version"),
                ),
                policy = serverTable.getTable("policy")?.toPolicy() ?: Policy(),
                runtime = ServerRuntime(
                    memory = runtimeTable.getString("memory")
                        ?: throw IllegalArgumentException("$path is missing server.runtime.memory"),
                    port = runtimeTable.getLong("port")?.toInt()
                        ?: throw IllegalArgumentException("$path is missing server.runtime.port"),
                    onlineMode = runtimeTable.getBoolean("online_mode")
                        ?: throw IllegalArgumentException("$path is missing server.runtime.online_mode"),
                ),
            )

            val pluginsArray = root.getArray("plugins")
            val plugins = buildList {
                if (pluginsArray != null) {
                    for (i in 0 until pluginsArray.size()) {
                        add(pluginsArray.getTable(i).toPlugin(path))
                    }
                }
            }

            val config = buildMap {
                val configTable = root.getTable("config")
                if (configTable != null) {
                    for (file in configTable.keySet()) {
                        val fileTable = configTable.get(listOf(file)) as? TomlTable
                            ?: throw IllegalArgumentException("$path has an invalid [config.\"$file\"] table")
                        put(file, fileTable.keySet().associateWith { key -> tomlValue(fileTable.get(key)) })
                    }
                }
            }

            val components = buildMap {
                val componentsTable = root.getTable("components")
                if (componentsTable != null) {
                    for (name in componentsTable.keySet()) {
                        when (val value = componentsTable.get(listOf(name))) {
                            is String -> put(name, ComponentRef(value))
                            is TomlTable -> put(
                                name,
                                ComponentRef(
                                    path = value.getString("path")
                                        ?: throw IllegalArgumentException("$path component '$name' is missing path"),
                                    enabled = value.getBoolean("enabled") ?: true,
                                ),
                            )
                            else -> throw IllegalArgumentException("$path has an invalid component '$name'")
                        }
                    }
                }
            }

            val files = buildList {
                val filesArray = root.getArray("files")
                if (filesArray != null) {
                    for (index in 0 until filesArray.size()) {
                        val table = filesArray.getTable(index)
                        add(
                            FileDeclaration(
                                source = table.getString("source")
                                    ?: throw IllegalArgumentException("$path has a [[files]] entry missing source"),
                                target = table.getString("target")
                                    ?: throw IllegalArgumentException("$path has a [[files]] entry missing target"),
                            ),
                        )
                    }
                }
            }

            val reloads = buildList {
                val reloadArray = root.getArray("reload")
                if (reloadArray != null) {
                    for (index in 0 until reloadArray.size()) {
                        val table = reloadArray.getTable(index)
                        add(
                            ReloadDeclaration(
                                plugin = table.getString("plugin")
                                    ?: throw IllegalArgumentException("$path has a [[reload]] entry missing plugin"),
                                command = table.getString("command")
                                    ?: throw IllegalArgumentException("$path has a [[reload]] entry missing command"),
                            ),
                        )
                    }
                }
            }

            return JarletToml(template = template, server = server, plugins = plugins, config = config, components = components, files = files, reloads = reloads)
        }

        private fun tomlValue(value: Any?): Any? = when (value) {
            is TomlTable -> value.keySet().associateWith { key -> tomlValue(value.get(key)) }
            is org.tomlj.TomlArray -> (0 until value.size()).map { index -> tomlValue(value.get(index)) }
            else -> value
        }

        private fun TomlTable.toPlugin(path: Path): Plugin {
            val source = getString("source")
                ?: throw IllegalArgumentException("$path has a [[plugins]] entry missing source")
            val id = getString("id")
                ?: throw IllegalArgumentException("$path has a [[plugins]] entry missing id")
            val policy = getTable("policy")?.toPolicy() ?: Policy()
            return Plugin(source = source, id = id, policy = policy)
        }

        /** Shared `pin`/`track`/`channel` parsing, used for both `[plugins.policy]` and `[server.policy]`. */
        private fun TomlTable.toPolicy(): Policy = Policy(
            pin = getString("pin"),
            track = getString("track"),
            channel = getString("channel"),
        )
    }
}

/**
 * Serializes [toml] and writes it to [path], overwriting any existing
 * content.
 *
 * IMPORTANT: this is a full, lossy rewrite. tomlj has no public API for
 * building or mutating a TOML document in memory -- `Toml.parse` only
 * returns a read-only `TomlParseResult`, and the object types its
 * serializer (`TomlTable.toToml()`) walks
 * (`MutableTomlTable`/`MutableTomlArray`) are package-private, so there's
 * no supported way to construct one from outside `org.tomlj` and hand it
 * to that serializer. Comment/formatting round-tripping is not supported
 * either way: tomlj's writer only knows about the data it was given, not
 * source text, so writing back a file read via [JarletToml.read] drops
 * things like header comment blocks. This function therefore renders TOML
 * text directly rather than going through tomlj at all.
 */
fun JarletToml.write(path: Path) {
    val text = buildString {
        appendLine("[template]")
        appendLine("name = ${tomlString(template.name)}")
        template.description?.let { appendLine("description = ${tomlString(it)}") }
        appendLine()

        appendLine("[server.package]")
        appendLine("name = ${tomlString(server.packageInfo.name)}")
        appendLine("version = ${tomlString(server.packageInfo.version)}")
        appendLine()
        if (server.policy != JarletToml.Policy()) {
            appendLine("[server.policy]")
            server.policy.writeFields(this)
            appendLine()
        }
        appendLine("[server.runtime]")
        appendLine("memory = ${tomlString(server.runtime.memory)}")
        appendLine("port = ${server.runtime.port}")
        appendLine("online_mode = ${server.runtime.onlineMode}")

        for (plugin in plugins) {
            appendLine()
            appendLine("[[plugins]]")
            appendLine("source = ${tomlString(plugin.source)}")
            appendLine("id = ${tomlString(plugin.id)}")
            appendLine("policy = ${plugin.policy.toInlineToml()}")
        }

        for ((file, values) in config.toSortedMap()) {
            appendLine()
            writeConfigTable(this, listOf(file), values)
        }

        for (file in files) {
            appendLine()
            appendLine("[[files]]")
            appendLine("source = ${tomlString(file.source)}")
            appendLine("target = ${tomlString(file.target)}")
        }

        for (reload in reloads) {
            appendLine()
            appendLine("[[reload]]")
            appendLine("plugin = ${tomlString(reload.plugin)}")
            appendLine("command = ${tomlString(reload.command)}")
        }

        if (components.isNotEmpty()) {
            appendLine()
            appendLine("[components]")
            for ((name, component) in components.toSortedMap()) {
                if (component.enabled) appendLine("$name = ${tomlString(component.path)}")
                else appendLine("$name = { path = ${tomlString(component.path)}, enabled = false }")
            }
        }
    }
    Files.writeString(path, text)
}

private fun writeConfigTable(builder: StringBuilder, path: List<String>, values: Map<String, Any?>) {
    val scalars = values.filterValues { it !is Map<*, *> }
    if (scalars.isNotEmpty()) {
        builder.appendLine("[${path.joinToString(".") { tomlString(it) }}]")
        for ((key, value) in scalars.toSortedMap()) {
            builder.appendLine("$key = ${tomlValue(value)}")
        }
        builder.appendLine()
    }
    values.filterValues { it is Map<*, *> }.forEach { (key, value) ->
        @Suppress("UNCHECKED_CAST")
        writeConfigTable(builder, path + key, value as Map<String, Any?>)
    }
}

private fun tomlValue(value: Any?): String = when (value) {
    null -> "\"\""
    is String -> tomlString(value)
    is Boolean, is Number -> value.toString()
    is List<*> -> value.joinToString(prefix = "[", postfix = "]") { tomlValue(it) }
    is Map<*, *> -> "{}"
    else -> tomlString(value.toString())
}

/** Renders [value] as a double-quoted, escaped TOML basic string. */
private fun tomlString(value: String): String {
    val escaped = buildString {
        for (c in value) {
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\t' -> append("\\t")
                '\r' -> append("\\r")
                else -> append(c)
            }
        }
    }
    return "\"$escaped\""
}

/**
 * Renders a [JarletToml.Policy] as a TOML inline table: `{ pin = "..." }`,
 * `{ track = "latest" }`, or `{ track = "channel", channel = "..." }`.
 */
private fun JarletToml.Policy.toInlineToml(): String {
    val fields = buildList {
        pin?.let { add("pin = ${tomlString(it)}") }
        track?.let { add("track = ${tomlString(it)}") }
        channel?.let { add("channel = ${tomlString(it)}") }
    }
    return "{ ${fields.joinToString(", ")} }"
}

private fun JarletToml.Policy.writeFields(builder: StringBuilder) {
    pin?.let { builder.appendLine("pin = ${tomlString(it)}") }
    track?.let { builder.appendLine("track = ${tomlString(it)}") }
    channel?.let { builder.appendLine("channel = ${tomlString(it)}") }
}
