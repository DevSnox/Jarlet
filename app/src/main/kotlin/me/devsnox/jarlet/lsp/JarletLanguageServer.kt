package me.devsnox.jarlet.lsp

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import me.devsnox.jarlet.config.ComponentResolver
import me.devsnox.jarlet.config.JarletToml
import me.devsnox.jarlet.service.TemplateInspectionService
import org.tomlj.Toml

/** Minimal stdio LSP transport for Jarlet-aware diagnostics and completion. */
class JarletLanguageServer(
    input: BufferedInputStream = BufferedInputStream(System.`in`),
    output: BufferedOutputStream = BufferedOutputStream(System.out),
) {
    private data class ConfigContext(
        val file: String,
        val prefix: String = "",
    )

    private val reader = LspReader(input)
    private val writer = LspWriter(output)
    private val documents = mutableMapOf<String, String>()
    private val json = Json { ignoreUnknownKeys = true }

    fun run() {
        while (true) {
            val request = reader.next() ?: break
            val method = request["method"]?.jsonPrimitive?.content ?: continue
            val id = request["id"]
            when (method) {
                "initialize" -> writer.reply(id, initializeResult())
                "initialized" -> Unit
                "shutdown" -> writer.reply(id, JsonNull)
                "exit" -> return
                "textDocument/didOpen" -> {
                    val params = request["params"]?.jsonObject ?: continue
                    val document = params["textDocument"]?.jsonObject ?: continue
                    val uri = document["uri"]?.jsonPrimitive?.content ?: continue
                    documents[uri] = document["text"]?.jsonPrimitive?.content ?: ""
                    publishDiagnostics(uri)
                }
                "textDocument/didChange" -> {
                    val params = request["params"]?.jsonObject ?: continue
                    val document = params["textDocument"]?.jsonObject ?: continue
                    val uri = document["uri"]?.jsonPrimitive?.content ?: continue
                    val changes = params["contentChanges"]?.jsonArray ?: continue
                    changes.lastOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.content?.let { documents[uri] = it }
                    publishDiagnostics(uri)
                }
                "textDocument/didClose" -> {
                    val uri = request["params"]?.jsonObject?.get("textDocument")?.jsonObject?.get("uri")?.jsonPrimitive?.content
                    if (uri != null) documents.remove(uri)
                }
                "textDocument/completion" -> writer.reply(id, completion(request["params"]?.jsonObject))
                else -> if (id != null) writer.reply(id, JsonNull)
            }
        }
    }

    private fun initializeResult(): JsonObject = buildJsonObject {
        put("capabilities", buildJsonObject {
            put("textDocumentSync", JsonPrimitive(1))
            put("completionProvider", buildJsonObject {
                put("resolveProvider", JsonPrimitive(false))
                put("triggerCharacters", buildJsonArray {
                    add(JsonPrimitive("\""))
                    add(JsonPrimitive("."))
                    add(JsonPrimitive("\n"))
                })
            })
        })
        put("serverInfo", buildJsonObject {
            put("name", JsonPrimitive("jarlet"))
            put("version", JsonPrimitive("template-inspection"))
        })
    }

    private fun publishDiagnostics(uri: String) {
        val diagnostics = diagnostics(uri)
        writer.notify("textDocument/publishDiagnostics", buildJsonObject {
            put("uri", JsonPrimitive(uri))
            put("diagnostics", diagnostics)
        })
    }

    private fun diagnostics(uri: String): JsonArray = buildJsonArray {
        val path = filePath(uri) ?: return@buildJsonArray
        val text = documents[uri] ?: return@buildJsonArray
        if (!path.fileName.toString().equals("jarlet.toml", true) &&
            !path.fileName.toString().equals("component.toml", true)
        ) return@buildJsonArray

        val parsed = Toml.parse(text)
        if (parsed.hasErrors()) {
            val error = parsed.errors().firstOrNull()
            val position = error?.position()
            add(
                diagnostic(
                    "TOML_PARSE_ERROR",
                    "Invalid TOML: ${parsed.errors().joinToString()}",
                    (position?.line() ?: 1) - 1,
                    (position?.column() ?: 1) - 1,
                    "Error",
                ),
            )
            return@buildJsonArray
        }

        if ((path.fileName.toString().equals("jarlet.toml", true) ||
                path.fileName.toString().equals("component.toml", true)) &&
            Files.isRegularFile(path)
        ) {
            try {
                val manifest = templateManifest(path)
                if (manifest != null) {
                    val raw = JarletToml.read(manifest)
                    ComponentResolver.resolve(manifest, raw)
                }
            } catch (exception: Exception) {
                val (line, character) = resolutionPosition(path, text, exception.message.orEmpty())
                add(diagnostic("TEMPLATE_RESOLUTION_ERROR", exception.message ?: "Could not resolve template", line, character, "Error"))
            }
        }
    }

    private fun resolutionPosition(path: Path, text: String, message: String): Pair<Int, Int> {
        val lines = text.lines()
        val component = Regex("component '([^']+)'").find(message)?.groupValues?.get(1)
        if (component != null) {
            val line = lines.indexOfFirst {
                Regex("^\\s*\\\"?${Regex.escape(component)}\\\"?\\s*=").containsMatchIn(it)
            }
            if (line >= 0) return line to lines[line].indexOf(component).coerceAtLeast(0)
        }

        val plugin = Regex("Conflicting plugin declaration for '([^']+)'").find(message)?.groupValues?.get(1)
        if (plugin != null) {
            val line = lines.indexOfFirst { it.contains("id") && it.contains(plugin) }
            if (line >= 0) return line to lines[line].indexOf(plugin).coerceAtLeast(0)
        }

        if (path.fileName.toString().equals("component.toml", true)) {
            val field = listOf("source", "id", "depends", "name", "priority")
                .firstOrNull { message.contains("missing $it") || message.contains("invalid $it") }
            if (field != null) {
                val line = lines.indexOfFirst { it.trimStart().startsWith(field) || it.trim() == "[[plugins]]" }
                if (line >= 0) return line to lines[line].indexOf(field).coerceAtLeast(0)
            }
        }

        return 0 to 0
    }

    private fun completion(params: JsonObject?): JsonObject = buildJsonObject {
        val uri = params?.get("textDocument")?.jsonObject?.get("uri")?.jsonPrimitive?.content
        val path = uri?.let(::filePath)
        val text = uri?.let(documents::get)
        val position = params?.get("position")?.jsonObject
        val line = position?.get("line")?.jsonPrimitive?.intOrNull ?: 0
        val character = position?.get("character")?.jsonPrimitive?.intOrNull ?: 0
        val items = mutableListOf<JsonObject>()
        if (path != null) {
            val root = templateManifest(path)?.parent
            if (root != null) {
                runCatching {
                    val inlinePolicy = text?.let { inlinePolicyCompletions(it, line, character) }
                    val inlineObject = text?.let { inlineObjectCompletions(it, line, character) }
                    if (inlinePolicy != null) {
                        inlinePolicy.forEach { (label, detail) ->
                            items += buildJsonObject {
                                put("label", JsonPrimitive(label))
                                put("kind", JsonPrimitive(12))
                                put("detail", JsonPrimitive(detail))
                                put("insertText", JsonPrimitive(label))
                            }
                        }
                    }
                    val configContext = text?.let { configContextAt(it, line, character) }
                    if (inlinePolicy != null || inlineObject != null) {
                        // Policy completion has already handled this location.
                        inlineObject?.forEach { (label, detail) ->
                            items += buildJsonObject {
                                put("label", JsonPrimitive(label))
                                put("kind", JsonPrimitive(10))
                                put("detail", JsonPrimitive(detail))
                                put("insertText", JsonPrimitive(label))
                            }
                        }
                    } else if (configContext != null) {
                        TemplateInspectionService.inspectConfig(root, configContext.file)
                            .filter { key ->
                                configContext.prefix.isEmpty() ||
                                    key.path == configContext.prefix ||
                                    key.path.startsWith("${configContext.prefix}.")
                            }
                            .forEach { key ->
                            val label = key.path.removePrefix(configContext.prefix).removePrefix(".")
                            items += buildJsonObject {
                                put("label", JsonPrimitive(label))
                                put("kind", JsonPrimitive(10))
                                put("detail", JsonPrimitive("${key.type}: ${key.value}"))
                                put("insertText", JsonPrimitive(label))
                                key.documentation?.let { put("documentation", JsonPrimitive(it)) }
                            }
                        }
                    } else if (path.fileName.toString().equals("jarlet.toml", true) &&
                        text != null && tableAt(text, line, character) == "components"
                    ) {
                        TemplateInspectionService.listTemplateComponents(root).forEach { component ->
                            items += buildJsonObject {
                                put("label", JsonPrimitive(component.name))
                                put("kind", JsonPrimitive(10))
                                put("detail", JsonPrimitive("component: ${component.path}"))
                                val path = component.path.replace("\\", "\\\\").replace("\"", "\\\"")
                                val declaration = if (component.enabled) {
                                    "${component.name} = \"$path\""
                                } else {
                                    "${component.name} = { path = \"$path\", enabled = false }"
                                }
                                put("insertText", JsonPrimitive(declaration))
                            }
                        }
                    } else if (text != null && configFileContext(text, line, character)) {
                        TemplateInspectionService.listTemplateConfigs(root).forEach { config ->
                            items += buildJsonObject {
                                put("label", JsonPrimitive(config.path))
                                put("kind", JsonPrimitive(17))
                                put("detail", JsonPrimitive(config.format))
                                put("insertText", JsonPrimitive(configFileInsertText(text, line, character, config.path)))
                            }
                        }
                    } else if (text != null) {
                        val suggestions = sectionCompletions(path, text, line, character).ifEmpty {
                            schemaCompletions(path, tableAt(text, line, character))
                        }
                        suggestions.forEach { (label, detail) ->
                            items += buildJsonObject {
                                put("label", JsonPrimitive(label))
                                put("kind", JsonPrimitive(10))
                                put("detail", JsonPrimitive(detail))
                                put("insertText", JsonPrimitive(label))
                            }
                        }
                    }
                }
            }
        }
        put("isIncomplete", JsonPrimitive(false))
        put("items", JsonArray(items.map { it as JsonElement }))
    }

    private fun configContextAt(text: String, line: Int, character: Int): ConfigContext? {
        val currentLine = text.lines().getOrNull(line) ?: return null
        val prefix = currentLine.take(character.coerceAtMost(currentLine.length))
        val header = Regex("^\\s*\\[config\\.\\\"([^\\\"]+)\\\"(?:\\.([A-Za-z0-9_.-]*))?\\]?")
            .find(prefix)
        if (header != null) {
            return ConfigContext(header.groupValues[1], header.groupValues.getOrNull(2).orEmpty())
        }

        // An incomplete new table header must not inherit the previous TOML
        // table from above. This is important while typing `[config.`.
        if (prefix.trimStart().startsWith("[")) return null

        val table = tableAt(text, line, character) ?: return null
        return Regex("^config\\.\\\"([^\\\"]+)\\\"(?:\\.(.+))?$")
            .matchEntire(table)
            ?.let { ConfigContext(it.groupValues[1], it.groupValues.getOrNull(2).orEmpty()) }
    }

    private fun configFileContext(text: String, line: Int, character: Int): Boolean {
        val currentLine = text.lines().getOrNull(line) ?: return false
        val prefix = currentLine.take(character.coerceAtMost(currentLine.length))
        return Regex("^\\s*\\[config\\.(?:\\\"[^\\\"]*)?$").matches(prefix)
    }

    private fun configFileInsertText(text: String, line: Int, character: Int, path: String): String {
        val currentLine = text.lines().getOrNull(line) ?: return "\"$path\""
        val prefix = currentLine.take(character.coerceAtMost(currentLine.length))
        return if (prefix.contains("[config.\"")) path else "\"$path\""
    }

    private fun inlinePolicyCompletions(text: String, line: Int, character: Int): List<Pair<String, String>>? {
        val currentLine = text.lines().getOrNull(line) ?: return null
        val prefix = currentLine.take(character.coerceAtMost(currentLine.length))
        if (!Regex(".*\\bpolicy\\s*=\\s*\\{.*").matches(prefix)) return null

        if (Regex(".*\\btrack\\s*=\\s*\\\"[^\\\"]*$").matches(prefix)) {
            return listOf(
                "latest" to "track the latest version",
                "minor" to "track minor-version updates",
                "patch" to "track patch-version updates",
                "channel" to "track a release channel",
            )
        }
        if (Regex(".*\\bchannel\\s*=\\s*\\\"[^\\\"]*$").matches(prefix)) {
            return listOf(
                "Release" to "common release channel",
                "Beta" to "common beta channel",
                "Alpha" to "common alpha channel",
                "Snapshot" to "common snapshot channel",
            )
        }
        return listOf(
            "pin" to "exact version pin",
            "track" to "version tracking policy",
            "channel" to "release channel",
        )
    }

    private fun inlineObjectCompletions(text: String, line: Int, character: Int): List<Pair<String, String>>? {
        val currentLine = text.lines().getOrNull(line) ?: return null
        val prefix = currentLine.take(character.coerceAtMost(currentLine.length))
        if (!Regex(".*=\\s*\\{.*").matches(prefix) || prefix.contains("policy")) return null
        if (Regex(".*\\benabled\\s*=\\s*$").matches(prefix)) {
            return listOf("true" to "enable component", "false" to "disable component")
        }
        return listOf(
            "path" to "component manifest path",
            "enabled" to "enable or disable component",
        )
    }

    private fun schemaCompletions(path: Path, table: String?): List<Pair<String, String>> {
        val isComponent = path.fileName.toString().equals("component.toml", true)
        return when (table) {
            "template" -> listOf("name" to "template name", "description" to "template description")
            "component" -> if (isComponent) listOf(
                "name" to "component name",
                "description" to "component description",
                "priority" to "component priority",
                "depends" to "component dependencies",
            ) else emptyList()
            "server.package" -> if (!isComponent) listOf(
                "name" to "server package name",
                "version" to "server package version",
            ) else emptyList()
            "server.runtime" -> if (!isComponent) listOf(
                "memory" to "server memory",
                "port" to "server port",
                "online_mode" to "server online mode",
            ) else emptyList()
            "server.policy", "policy" -> listOf(
                "pin" to "exact version pin",
                "track" to "version tracking policy",
                "channel" to "release channel",
            )
            "plugins" -> listOf(
                "source" to "plugin source",
                "id" to "plugin identifier",
                "policy" to "plugin version policy",
            )
            "files" -> listOf(
                "source" to "authored source file relative to this manifest",
                "target" to "instance-relative destination path",
            )
            "reload" -> listOf(
                "plugin" to "plugin name to reload",
                "command" to "plugin-specific console command",
            )
            else -> emptyList()
        }
    }

    private fun sectionCompletions(path: Path, text: String, line: Int, character: Int): List<Pair<String, String>> {
        val currentLine = text.lines().getOrNull(line) ?: return emptyList()
        val prefix = currentLine.take(character.coerceAtMost(currentLine.length))
        val opening = Regex("^\\s*(\\[\\[?)((?:[A-Za-z0-9_.-])*)$").matchEntire(prefix) ?: return emptyList()
        val brackets = opening.groupValues[1]
        val typed = opening.groupValues[2]
        val isComponent = path.fileName.toString().equals("component.toml", true)
        val sections = if (brackets == "[[") {
            listOf(
                "plugins" to "plugin declaration",
                "files" to "complete authored file",
                "reload" to "plugin-specific reload command",
            )
        } else if (isComponent) {
            listOf("component" to "component metadata", "config.\"" to "configuration overrides")
        } else {
            listOf(
                "template" to "template metadata",
                "server.package" to "server package",
                "server.runtime" to "server runtime",
                "server.policy" to "server version policy",
                "components" to "component declarations",
                "config.\"" to "configuration overrides",
            )
        }
        return sections.filter { (label, _) -> label.startsWith(typed) }
    }

    private fun templateManifest(path: Path): Path? {
        var directory: Path? = if (Files.isDirectory(path)) path else path.parent
        while (directory != null) {
            val manifest = directory.resolve("jarlet.toml")
            if (Files.isRegularFile(manifest)) return manifest
            directory = directory.parent
        }
        return null
    }

    private fun tableAt(text: String, line: Int, character: Int): String? {
        val lines = text.lines()
        if (line !in lines.indices) return null
        val end = lines.take(line).sumOf { it.length + 1 } + character.coerceAtMost(lines[line].length)
        val prefix = text.substring(0, end)
        return prefix.lineSequence().mapNotNull { current ->
            Regex("^\\s*\\[\\[?([^]]+)\\]\\]?\\s*(?:#.*)?$")
                .matchEntire(current)?.groupValues?.get(1)
        }.lastOrNull()?.trim()
    }

    private fun diagnostic(code: String, message: String, line: Int, character: Int, severity: String): JsonObject = buildJsonObject {
        put("range", buildJsonObject {
            put("start", position(line, character))
            put("end", position(line, character + 1))
        })
        put("severity", JsonPrimitive(if (severity == "Warning") 2 else 1))
        put("code", JsonPrimitive(code))
        put("source", JsonPrimitive("jarlet"))
        put("message", JsonPrimitive(message))
    }

    private fun position(line: Int, character: Int) = buildJsonObject {
        put("line", JsonPrimitive(line))
        put("character", JsonPrimitive(character))
    }

    private fun filePath(uri: String): Path? = runCatching {
        if (uri.startsWith("file:")) Paths.get(URI(uri)) else Paths.get(uri)
    }.getOrNull()

    private class LspReader(private val input: BufferedInputStream) {
        fun next(): JsonObject? {
            var contentLength = -1
            while (true) {
                val line = readLine() ?: return null
                if (line.isEmpty()) break
                val separator = line.indexOf(':')
                if (separator > 0 && line.substring(0, separator).equals("Content-Length", true)) {
                    contentLength = line.substring(separator + 1).trim().toInt()
                }
            }
            if (contentLength < 0) return null
            val bytes = ByteArray(contentLength)
            var offset = 0
            while (offset < contentLength) {
                val count = input.read(bytes, offset, contentLength - offset)
                if (count < 0) return null
                offset += count
            }
            return Json.parseToJsonElement(String(bytes, Charsets.UTF_8)).jsonObject
        }

        private fun readLine(): String? {
            val bytes = mutableListOf<Byte>()
            while (true) {
                val value = input.read()
                if (value < 0) return if (bytes.isEmpty()) null else String(bytes.toByteArray(), Charsets.UTF_8)
                if (value == '\n'.code) return String(bytes.toByteArray(), Charsets.UTF_8).removeSuffix("\r")
                bytes += value.toByte()
            }
        }
    }

    private class LspWriter(private val output: BufferedOutputStream) {
        private val json = Json { encodeDefaults = false }

        fun reply(id: JsonElement?, result: JsonElement) {
            write(buildJsonObject {
                put("jsonrpc", JsonPrimitive("2.0"))
                if (id != null) put("id", id) else put("id", JsonNull)
                put("result", result)
            })
        }

        fun notify(method: String, params: JsonObject) {
            write(buildJsonObject {
                put("jsonrpc", JsonPrimitive("2.0"))
                put("method", JsonPrimitive(method))
                put("params", params)
            })
        }

        private fun write(message: JsonObject) {
            val bytes = json.encodeToString(JsonObject.serializer(), message).toByteArray(Charsets.UTF_8)
            output.write("Content-Length: ${bytes.size}\r\n\r\n".toByteArray(Charsets.US_ASCII))
            output.write(bytes)
            output.flush()
        }
    }
}
