package me.devsnox.jarlet.config

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipFile
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import me.devsnox.jarlet.Log
import me.devsnox.jarlet.server.ServerLayout
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.api.Dump
import org.snakeyaml.engine.v2.api.DumpSettings
import org.snakeyaml.engine.v2.api.lowlevel.Compose
import org.snakeyaml.engine.v2.common.FlowStyle
import org.snakeyaml.engine.v2.nodes.MappingNode
import org.snakeyaml.engine.v2.nodes.Node
import org.snakeyaml.engine.v2.nodes.NodeTuple
import org.snakeyaml.engine.v2.nodes.ScalarNode
import org.snakeyaml.engine.v2.nodes.SequenceNode
import org.snakeyaml.engine.v2.representer.StandardRepresenter
import org.tomlj.Toml
import org.tomlj.TomlArray
import org.tomlj.TomlTable

@Serializable
data class ManagedConfigurationFile(
    val path: String,
    val appliedHash: String,
    val desiredHash: String,
    val original: Map<String, JsonElement> = emptyMap(),
    val originalPresent: Set<String> = emptySet(),
    val applied: Map<String, JsonElement> = emptyMap(),
)

@Serializable
private data class ConfigurationState(val files: List<ManagedConfigurationFile> = emptyList())

data class ConfigurationReconcileResult(
    val path: Path,
    val applied: Boolean,
    val skipped: Boolean,
    val warning: String? = null,
)

/** Applies declarative config values without copying arbitrary configuration trees. */
object ConfigurationOverrideService {
    private const val STATE_FILENAME = "config-overrides.json"
    private const val MISSING = "<missing>"
    private val json = Json { prettyPrint = true; encodeDefaults = true; ignoreUnknownKeys = true }

    /** Read-only structured view used by template inspection frontends. */
    internal fun readForInspection(path: Path): MutableMap<String, Any?> =
        parse(path, Files.readAllBytes(path))

    internal data class InspectionValue(
        val value: Any?,
        val documentation: String? = null,
    )

    /** Reads flattened values and YAML comments for editor-facing inspection. */
    internal fun readForInspectionWithDocumentation(path: Path): Map<String, InspectionValue> {
        val bytes = Files.readAllBytes(path)
        val values = flatten(parse(path, bytes))
        val comments = if (extension(path) == "yml" || extension(path) == "yaml") {
            runCatching {
                composeYaml(path, bytes)?.let(::flattenYamlDocumentation).orEmpty()
            }.getOrDefault(emptyMap())
        } else emptyMap()
        return values.toSortedMap().mapValues { (key, value) -> InspectionValue(value, comments[key]) }
    }

    fun reconcile(
        instanceDir: Path,
        toml: JarletToml,
        templateRoot: Path? = null,
    ): List<ConfigurationReconcileResult> {
        val stateFile = ServerLayout.forInstance(instanceDir).stateDir.resolve(STATE_FILENAME)
        if (!Files.isRegularFile(stateFile) && toml.config.isEmpty()) return emptyList()
        Files.createDirectories(stateFile.parent)
        val state = readState(stateFile).associateBy { it.path }.toMutableMap()
        val results = toml.config.toSortedMap().map { (relative, overrides) ->
            reconcileFile(instanceDir, relative, overrides, templateRoot, state[relative]).also {
                if (it.result.warning == null) state[relative] = it.state
            }.result
        }.toMutableList()

        val removed = state.keys.filter { it !in toml.config.keys }.sorted()
        for (relative in removed) {
            val previous = state.getValue(relative)
            val deactivation = deactivateFile(instanceDir, previous)
            results += deactivation.result
            if (deactivation.removeState) state.remove(relative)
        }

        if (state.isEmpty()) Files.deleteIfExists(stateFile)
        else writeState(stateFile, state.values.sortedBy { it.path })
        return results
    }

    private fun resolveCredentials(instanceDir: Path, value: Any?): Any? = when (value) {
        is String -> {
            val match = CREDENTIAL_SELECTOR.matchEntire(value)
            if (match == null) value
            else CredentialStore.resolve(instanceDir, match.groupValues[1])
        }
        is Map<*, *> -> value.entries.associate { (key, child) ->
            key.toString() to resolveCredentials(instanceDir, child)
        }
        is List<*> -> value.map { resolveCredentials(instanceDir, it) }
        else -> value
    }

    private data class FileResult(val result: ConfigurationReconcileResult, val state: ManagedConfigurationFile)
    private data class DeactivationResult(val result: ConfigurationReconcileResult, val removeState: Boolean)

    private fun reconcileFile(
        instanceDir: Path,
        relative: String,
        overrides: Map<String, Any?>,
        templateRoot: Path?,
        previous: ManagedConfigurationFile?,
    ): FileResult {
        val target = safeTarget(instanceDir, relative)
        val source = when {
            Files.isRegularFile(target) -> target
            templateRoot != null && Files.isRegularFile(templateRoot.resolve(relative).normalize()) -> templateRoot.resolve(relative).normalize()
            else -> extractPluginDefault(instanceDir, relative, target)
        }
        if (source == null) {
            val message = "No configuration source found for $relative; skipping declared overrides"
            Log.warn(message)
            return FileResult(ConfigurationReconcileResult(target, false, true, message), previous ?: emptyState(relative, overrides))
        }
        if (source != target) {
            Files.createDirectories(target.parent)
            Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING)
        }

        @Suppress("UNCHECKED_CAST")
        val resolvedOverrides = resolveCredentials(instanceDir, overrides) as Map<String, Any?>

        val bytes = Files.readAllBytes(target)
        val fileHash = sha256(bytes)
        val flattened = flatten(resolvedOverrides).mapValues { (_, value) ->
            if (extension(target) == "properties") scalarString(value) else value
        }
        val desiredHash = sha256(canonical(flattened).toByteArray())
        if (previous != null && previous.appliedHash == fileHash && previous.desiredHash == desiredHash) {
            Log.debug("Skipping unchanged configuration $relative")
            return FileResult(ConfigurationReconcileResult(target, false, true), previous)
        }

        val document = try {
            parse(target, bytes)
        } catch (exception: Exception) {
            throw IllegalArgumentException(
                "Failed to parse configuration '$relative': ${exception.message}",
                exception,
            )
        }
        val yamlNode = try {
            composeYaml(target, bytes)
        } catch (exception: Exception) {
            throw IllegalArgumentException(
                "Failed to read comments from configuration '$relative': ${exception.message}",
                exception,
            )
        }
        val properties = extension(target) == "properties"
        val current = flattened.mapValues { (path, _) -> getPath(document, path, properties) }
        if (previous != null && previous.appliedHash != fileHash) {
            val externallyChanged = previous.applied.any { (path, applied) ->
                current[path] != applied
            }
            if (externallyChanged) {
                val message = "Managed values in $relative changed outside Jarlet; preserving administrator changes"
                Log.warn(message)
                return FileResult(
                    ConfigurationReconcileResult(target, false, false, message),
                    previous.copy(appliedHash = fileHash),
                )
            }
            if (previous.desiredHash == desiredHash) {
                return FileResult(
                    ConfigurationReconcileResult(target, false, true),
                    previous.copy(appliedHash = fileHash),
                )
            }
        }

        val original = previous?.original?.toMutableMap() ?: mutableMapOf()
        val originalPresent = previous?.originalPresent?.toMutableSet() ?: mutableSetOf()
        for ((path, _) in flattened) {
            if (!original.containsKey(path)) {
                getPath(document, path, properties)?.let {
                    original[path] = it
                    originalPresent += path
                } ?: run { original[path] = JsonNull }
            }
        }
        flattened.forEach { (path, value) ->
            try {
                setPath(document, path, value, properties)
                if (yamlNode != null) setYamlPath(yamlNode, path, value)
            } catch (exception: Exception) {
                throw IllegalArgumentException(
                    "Failed to apply configuration override '$relative.$path' (${extension(target)}): ${exception.message}",
                    exception,
                )
            }
        }
        val output = try {
            serialize(target, document, yamlNode)
        } catch (exception: Exception) {
            throw IllegalArgumentException(
                "Failed to serialize configuration '$relative': ${exception.message}",
                exception,
            )
        }
        try {
            atomicWrite(target, output)
        } catch (exception: Exception) {
            throw IllegalArgumentException(
                "Failed to write configuration '$relative': ${exception.message}",
                exception,
            )
        }
        val applied = flattened.mapValues { (_, value) -> toJson(value) }
        return FileResult(
            ConfigurationReconcileResult(target, true, false),
            ManagedConfigurationFile(relative, sha256(output), desiredHash, original, originalPresent, applied),
        )
    }

    private fun emptyState(relative: String, overrides: Map<String, Any?>) = ManagedConfigurationFile(
        relative, "", sha256(canonical(flatten(overrides)).toByteArray()), applied = emptyMap(),
    )

    private fun deactivateFile(instanceDir: Path, previous: ManagedConfigurationFile): DeactivationResult {
        val target = safeTarget(instanceDir, previous.path)
        if (!Files.isRegularFile(target)) {
            return DeactivationResult(ConfigurationReconcileResult(target, false, true), removeState = true)
        }

        val bytes = Files.readAllBytes(target)
        val document = try {
            parse(target, bytes)
        } catch (exception: Exception) {
            val message = "Could not restore removed configuration overrides in ${previous.path}: ${exception.message}"
            Log.warn(message)
            return DeactivationResult(ConfigurationReconcileResult(target, false, false, message), removeState = false)
        }

        val yamlNode = composeYaml(target, bytes)
        val properties = extension(target) == "properties"
        var changed = false
        var externallyChanged = false
        previous.applied.forEach { (path, applied) ->
            val current = getPath(document, path, properties)
            if (current != applied) {
                externallyChanged = true
                return@forEach
            }

            if (path in previous.originalPresent) {
                val value = fromJson(previous.original[path] ?: JsonNull)
                setPath(document, path, value, properties)
                if (yamlNode != null) setYamlPath(yamlNode, path, value)
            } else {
                deletePath(document, path, properties)
                if (yamlNode != null) deleteYamlPath(yamlNode, path)
            }
            changed = true
        }

        if (externallyChanged) {
            val message = "Managed values in removed configuration ${previous.path} changed outside Jarlet; preserving administrator changes"
            Log.warn(message)
            return DeactivationResult(ConfigurationReconcileResult(target, false, false, message), removeState = true)
        }
        if (changed) atomicWrite(target, serialize(target, document, yamlNode))
        return DeactivationResult(ConfigurationReconcileResult(target, changed, !changed), removeState = true)
    }

    private fun readState(path: Path): List<ManagedConfigurationFile> = try {
        if (Files.isRegularFile(path)) json.decodeFromString<ConfigurationState>(Files.readString(path)).files else emptyList()
    } catch (_: Exception) { emptyList() }

    private fun writeState(path: Path, files: List<ManagedConfigurationFile>) {
        val tmp = Files.createTempFile(path.parent, ".${path.fileName}", ".tmp")
        try {
            Files.writeString(tmp, json.encodeToString(ConfigurationState(files)))
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING)
        } finally { Files.deleteIfExists(tmp) }
    }

    private fun safeTarget(root: Path, relative: String): Path {
        val target = root.resolve(relative).normalize()
        if (!target.startsWith(root.normalize()) || relative.startsWith("/") || relative.contains("\\")) {
            throw IllegalArgumentException("Configuration path escapes the instance: $relative")
        }
        return target
    }

    private fun extractPluginDefault(instanceDir: Path, relative: String, target: Path): Path? {
        val parts = relative.replace('\\', '/').split('/')
        if (parts.size < 3 || parts[0] != "plugins") return null
        val plugin = parts[1]
        val packageDir = ServerLayout.forInstance(instanceDir).packagePluginsDir
        val jar = Files.list(packageDir).use { paths ->
            paths.filter { it.fileName.toString().endsWith(".jar") && it.fileName.toString().substringBeforeLast('.').equals(plugin, true) }
                .findFirst().orElse(null)
        } ?: return null
        val entryNames = listOf(parts.drop(2).joinToString("/"), "config.yml", "config.yaml", "configs/config.yml")
        ZipFile(jar.toFile()).use { zip ->
            val entry = entryNames.asSequence().mapNotNull { zip.getEntry(it) }.firstOrNull() ?: return null
            Files.createDirectories(target.parent)
            zip.getInputStream(entry).use { input -> Files.write(target, input.readAllBytes()) }
        }
        return target
    }

    private fun parse(path: Path, bytes: ByteArray): MutableMap<String, Any?> = when (extension(path)) {
        "properties" -> Properties().also { it.load(bytes.inputStream()) }.entries.associate { it.key.toString() to it.value.toString() }.toMutableMap()
        "json" -> fromJson(Json.parseToJsonElement(String(bytes, Charsets.UTF_8))) as MutableMap<String, Any?>
        "yml", "yaml" -> normalize(Load(LoadSettings.builder().build()).loadFromString(String(bytes, Charsets.UTF_8))) as? MutableMap<String, Any?>
            ?: mutableMapOf()
        "toml" -> fromToml(Toml.parse(path))
        else -> throw IllegalArgumentException("Unsupported configuration format: ${path.fileName}")
    }

    private fun serialize(path: Path, document: Map<String, Any?>, yamlNode: Node? = null): ByteArray = when (extension(path)) {
        "properties" -> document.entries.sortedBy { it.key }.joinToString("\n") { "${it.key}=${scalarString(it.value)}" }.plus("\n").toByteArray()
        "json" -> json.encodeToString(toJson(document)).plus("\n").toByteArray()
        "yml", "yaml" -> if (yamlNode != null) {
            Dump(DumpSettings.builder().setDumpComments(true).build()).let { dump ->
                val writer = StringBuilderWriter()
                dump.dumpNode(yamlNode, writer)
                writer.toString().toByteArray()
            }
        } else yaml(document).toByteArray()
        "toml" -> toml(document).toByteArray()
        else -> error("Unsupported configuration format: ${path.fileName}")
    }

    private fun extension(path: Path) = path.fileName.toString().substringAfterLast('.', "").lowercase()

    private fun flatten(value: Map<String, Any?>, prefix: String = ""): Map<String, Any?> = buildMap {
        value.toSortedMap().forEach { (key, child) ->
            val full = if (prefix.isEmpty()) key else "$prefix.$key"
            if (child is Map<*, *>) {
                @Suppress("UNCHECKED_CAST")
                putAll(flatten(child as Map<String, Any?>, full))
            } else put(full, child)
        }
    }

    private fun getPath(document: Map<String, Any?>, path: String, properties: Boolean = false): JsonElement? {
        if (properties) return document[path]?.let(::toJson)
        var current: Any? = document
        for (part in path.split('.')) current = (current as? Map<*, *>)?.get(part) ?: return null
        return toJson(current)
    }

    private fun setPath(document: MutableMap<String, Any?>, path: String, value: Any?, properties: Boolean = false) {
        if (properties) {
            document[path] = value
            return
        }
        val parts = path.split('.')
        var current = document
        parts.dropLast(1).forEach { part ->
            val next = current[part]
            if (next !is MutableMap<*, *>) {
                val replacement = mutableMapOf<String, Any?>()
                current[part] = replacement
                current = replacement
            } else {
                @Suppress("UNCHECKED_CAST")
                current = next as MutableMap<String, Any?>
            }
        }
        current[parts.last()] = value
    }

    private fun deletePath(document: MutableMap<String, Any?>, path: String, properties: Boolean = false) {
        if (properties) {
            document.remove(path)
            return
        }
        val parts = path.split('.')
        if (parts.size == 1) {
            document.remove(parts.single())
            return
        }
        val parents = mutableListOf<MutableMap<String, Any?>>()
        var current = document
        for (part in parts.dropLast(1)) {
            val next = current[part] as? MutableMap<*, *> ?: return
            @Suppress("UNCHECKED_CAST")
            current = next as MutableMap<String, Any?>
            parents += current
        }
        current.remove(parts.last())
        for (index in parents.indices.reversed()) {
            val map = parents[index]
            if (map.isNotEmpty()) break
            val parent = if (index == 0) document else parents[index - 1]
            parent.entries.removeIf { it.value === map }
        }
    }

    private fun canonical(values: Map<String, Any?>) = values.toSortedMap().entries.joinToString("\n") { "${it.key}=${json.encodeToString(toJson(it.value))}" }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun toJson(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is JsonElement -> value
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is String -> JsonPrimitive(value)
        is List<*> -> buildJsonArray { value.forEach { add(toJson(it)) } }
        is Map<*, *> -> buildJsonObject { value.entries.forEach { put(it.key.toString(), toJson(it.value)) } }
        else -> JsonPrimitive(value.toString())
    }

    private fun fromJson(value: JsonElement): Any? = when (value) {
        JsonNull -> null
        is JsonArray -> value.map(::fromJson)
        is JsonObject -> value.mapValues { fromJson(it.value) }.toMutableMap()
        else -> value.jsonPrimitive.longOrNull ?: value.jsonPrimitive.doubleOrNull ?: value.jsonPrimitive.booleanOrNull ?: value.jsonPrimitive.content
    }

    private fun fromToml(table: TomlTable): MutableMap<String, Any?> = table.keySet().associateWith { key -> fromTomlValue(table.get(key)) }.toMutableMap()

    private fun fromTomlValue(value: Any?): Any? = when (value) {
        is TomlTable -> fromToml(value)
        is TomlArray -> (0 until value.size()).map { fromTomlValue(value.get(it)) }
        else -> value
    }

    private fun normalize(value: Any?): Any? = when (value) {
        is Map<*, *> -> value.entries.associate { it.key.toString() to normalize(it.value) }.toMutableMap()
        is List<*> -> value.map(::normalize)
        else -> value
    }

    private fun scalarString(value: Any?) = when (value) {
        null -> ""
        is Boolean, is Number -> value.toString()
        else -> value.toString()
    }

    private fun yaml(document: Map<String, Any?>): String = yamlMap(document, 0)
    private fun yamlMap(document: Map<String, Any?>, indent: Int): String = buildString {
        document.toSortedMap().forEach { (key, value) ->
            val spaces = " ".repeat(indent)
            if (value is Map<*, *>) {
                appendLine("$spaces$key:")
                @Suppress("UNCHECKED_CAST")
                append(yamlMap(value as Map<String, Any?>, indent + 2))
            } else if (value is List<*>) {
                appendLine("$spaces$key:")
                value.forEach { appendLine("${" ".repeat(indent + 2)}- ${yamlScalar(it)}") }
            } else appendLine("$spaces$key: ${yamlScalar(value)}")
        }
    }

    private fun yamlScalar(value: Any?) = when (value) {
        null -> "null"
        is String -> if (value.matches(Regex("[A-Za-z0-9_./:@+-]+"))) value else "\"${value.replace("\"", "\\\"")}\""
        else -> value.toString()
    }

    private val yamlLoadSettings = LoadSettings.builder().setParseComments(true).build()
    private val yamlDumpSettings = DumpSettings.builder().setDumpComments(true).build()
    private val yamlRepresenter = StandardRepresenter(yamlDumpSettings)

    private fun composeYaml(path: Path, bytes: ByteArray): Node? {
        if (extension(path) != "yml" && extension(path) != "yaml") return null
        return Compose(yamlLoadSettings).composeString(String(bytes, Charsets.UTF_8)).orElse(null)?.also {
            makeYamlCollectionsMutable(it)
        }
    }

    /**
     * SnakeYAML's composed document may expose immutable collection lists.
     * The data model is mutable, but the comment-preserving node tree is not
     * necessarily so. Copy every collection list before applying additions or
     * removals, while retaining the original nodes and their comments.
     */
    private fun makeYamlCollectionsMutable(node: Node) {
        when (node) {
            is MappingNode -> {
                node.setValue(node.value.toMutableList())
                node.value.forEach {
                    makeYamlCollectionsMutable(it.keyNode)
                    makeYamlCollectionsMutable(it.valueNode)
                }
            }
            is SequenceNode -> {
                node.value.forEach(::makeYamlCollectionsMutable)
            }
            else -> Unit
        }
    }

    private fun flattenYamlDocumentation(root: Node): Map<String, String> = buildMap {
        fun visit(node: Node, prefix: String) {
            val mapping = node as? MappingNode ?: return
            for (entry in mapping.value) {
                val key = (entry.keyNode as? ScalarNode)?.value ?: continue
                val path = if (prefix.isEmpty()) key else "$prefix.$key"
                if (entry.valueNode is MappingNode) {
                    visit(entry.valueNode, path)
                } else {
                    val documentation = (entry.keyNode.comments() + entry.valueNode.comments())
                        .distinct()
                        .joinToString("\n")
                    if (documentation.isNotBlank()) put(path, documentation)
                }
            }
        }
        visit(root, "")
    }

    private fun Node.comments(): List<String> =
        ((blockComments ?: emptyList()) +
            (inLineComments ?: emptyList()) +
            (endComments ?: emptyList()))
            .map { it.value.trim() }
            .filter { it.isNotEmpty() }

    private fun setYamlPath(root: Node, path: String, value: Any?) {
        val parts = path.split('.')
        var current = root as? MappingNode ?: return
        parts.forEachIndexed { index, part ->
            val entry = current.getValue().firstOrNull { (it.keyNode as? ScalarNode)?.value == part }
            if (index == parts.lastIndex) {
                val replacement = yamlRepresenter.represent(value)
                if (entry == null) {
                    current.getValue().add(NodeTuple(yamlRepresenter.represent(part), replacement))
                } else {
                    copyYamlComments(entry.valueNode, replacement)
                    current.getValue()[current.getValue().indexOf(entry)] = NodeTuple(entry.keyNode, replacement)
                }
            } else {
                if (entry == null) {
                    val child = MappingNode(org.snakeyaml.engine.v2.nodes.Tag.MAP, emptyList(), FlowStyle.BLOCK)
                    current.getValue().add(NodeTuple(yamlRepresenter.represent(part), child))
                    current = child
                } else {
                    val child = entry.valueNode as? MappingNode ?: MappingNode(org.snakeyaml.engine.v2.nodes.Tag.MAP, emptyList(), FlowStyle.BLOCK)
                    if (child !== entry.valueNode) {
                        copyYamlComments(entry.valueNode, child)
                        current.getValue()[current.getValue().indexOf(entry)] = NodeTuple(entry.keyNode, child)
                    }
                    current = child
                }
            }
        }
    }

    private fun deleteYamlPath(root: Node, path: String) {
        val parts = path.split('.')
        var current = root as? MappingNode ?: return
        val parents = mutableListOf<Pair<MappingNode, NodeTuple>>()
        for ((index, part) in parts.withIndex()) {
            val entry = current.getValue().firstOrNull { (it.keyNode as? ScalarNode)?.value == part } ?: return
            if (index == parts.lastIndex) {
                current.getValue().remove(entry)
            } else {
                parents += current to entry
                current = entry.valueNode as? MappingNode ?: return
            }
        }
        for ((parent, entry) in parents.asReversed()) {
            val child = entry.valueNode as? MappingNode ?: continue
            if (child.getValue().isEmpty()) parent.getValue().remove(entry) else break
        }
    }

    private fun copyYamlComments(from: Node, to: Node) {
        to.blockComments = from.blockComments
        to.inLineComments = from.inLineComments
        to.endComments = from.endComments
    }

    private class StringBuilderWriter : org.snakeyaml.engine.v2.api.StreamDataWriter {
        private val value = StringBuilder()
        override fun write(str: String) { value.append(str) }
        override fun write(str: String, off: Int, len: Int) { value.append(str, off, off + len) }
        override fun toString(): String = value.toString()
    }

    private fun toml(document: Map<String, Any?>): String = buildString {
        document.filterValues { it !is Map<*, *> }.toSortedMap().forEach { (key, value) -> appendLine("$key = ${tomlScalar(value)}") }
        document.filterValues { it is Map<*, *> }.forEach { (key, value) ->
            appendLine("[$key]")
            @Suppress("UNCHECKED_CAST")
            append(toml(value as Map<String, Any?>))
        }
    }

    private fun tomlScalar(value: Any?): String = when (value) {
        is String -> "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""
        is List<*> -> value.joinToString(prefix = "[", postfix = "]") { item -> tomlScalar(item) }
        else -> value.toString()
    }

    private fun atomicWrite(path: Path, bytes: ByteArray) {
        val tmp = Files.createTempFile(path.parent, ".${path.fileName}", ".tmp")
        try {
            Files.write(tmp, bytes)
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING)
        } finally { Files.deleteIfExists(tmp) }
    }

    private val CREDENTIAL_SELECTOR = Regex("\\$\\{credential:([A-Za-z0-9_-]+(?:\\.[A-Za-z0-9_-]+)*)}")
}
