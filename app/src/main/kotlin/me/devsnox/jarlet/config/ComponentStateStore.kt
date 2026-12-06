package me.devsnox.jarlet.config

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.devsnox.jarlet.server.ServerLayout

/** Stores the last desired fingerprint applied for each component. */
object ComponentStateStore {
    private const val FILENAME = "components-state.json"
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    @Serializable
    private data class State(val fingerprints: Map<String, String> = emptyMap())

    fun fingerprint(serverDir: Path, component: String): String? = read(serverDir)[component]

    fun record(serverDir: Path, component: String, fingerprint: String) {
        val updated = read(serverDir).toMutableMap()
        updated[component] = fingerprint
        val file = path(serverDir)
        Files.createDirectories(file.parent)
        Files.writeString(file, json.encodeToString(State(updated)))
    }

    private fun path(serverDir: Path): Path = ServerLayout.forInstance(serverDir).stateDir.resolve(FILENAME)

    private fun read(serverDir: Path): Map<String, String> = runCatching {
        val file = path(serverDir)
        if (Files.isRegularFile(file)) json.decodeFromString<State>(Files.readString(file)).fingerprints else emptyMap()
    }.getOrDefault(emptyMap())
}
