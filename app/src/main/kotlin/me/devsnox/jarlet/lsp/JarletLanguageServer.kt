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
                put("triggerCharacters", buildJsonArray { add(JsonPrimitive("\"")); add(JsonPrimitive(".")) })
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
            add(diagnostic("TOML_PARSE_ERROR", "Invalid TOML: ${parsed.errors().joinToString()}", 0, 0, "Error"))
            return@buildJsonArray
        }

        if (path.fileName.toString().equals("jarlet.toml", true) && Files.isRegularFile(path)) {
            try {
                val raw = JarletToml.read(path)
                ComponentResolver.resolve(path, raw)
            } catch (exception: Exception) {
                add(diagnostic("TEMPLATE_RESOLUTION_ERROR", exception.message ?: "Could not resolve template", 0, 0, "Error"))
            }
        }
    }

    private fun completion(params: JsonObject?): JsonObject = buildJsonObject {
        val uri = params?.get("textDocument")?.jsonObject?.get("uri")?.jsonPrimitive?.content
        val path = uri?.let(::filePath)
        val items = mutableListOf<JsonObject>()
        if (path != null) {
            val root = if (path.fileName.toString().equals("jarlet.toml", true)) path.parent else path.parent
            if (root != null) {
                runCatching {
                    TemplateInspectionService.listTemplateConfigs(root).forEach { config ->
                        items += buildJsonObject {
                            put("label", JsonPrimitive(config.path))
                            put("kind", JsonPrimitive(17))
                            put("detail", JsonPrimitive(config.format))
                        }
                    }
                }
            }
        }
        put("isIncomplete", JsonPrimitive(false))
        put("items", JsonArray(items.map { it as JsonElement }))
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
