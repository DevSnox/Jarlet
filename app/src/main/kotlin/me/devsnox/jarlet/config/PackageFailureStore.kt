package me.devsnox.jarlet.config

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.devsnox.jarlet.server.ServerLayout

/** Persists automatic package-download suppression for one instance. */
object PackageFailureStore {
    private const val FILENAME = "package-failures.json"
    private const val RETRY_TRANSIENT_MS = 15 * 60 * 1000L
    private const val RETRY_RATE_LIMIT_MS = 60 * 60 * 1000L

    @Serializable
    data class Failure(
        val source: String,
        val id: String,
        val policy: String,
        val category: String,
        val message: String,
        val failedAt: Long,
        val retryAt: Long,
    )

    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    fun shouldSuppress(serverDir: Path, source: String, id: String, policy: JarletToml.Policy, now: Long = System.currentTimeMillis()): Failure? {
        val key = key(source, id, policy)
        return read(serverDir).firstOrNull { it.policy == key && it.retryAt > now }
    }

    fun clear(serverDir: Path, source: String, id: String, policy: JarletToml.Policy) {
        val key = key(source, id, policy)
        write(serverDir, read(serverDir).filterNot { it.policy == key })
    }

    fun record(serverDir: Path, source: String, id: String, policy: JarletToml.Policy, error: Throwable) {
        val message = error.message?.takeIf { it.isNotBlank() } ?: error::class.simpleName.orEmpty()
        val category = classify(message)
        val now = System.currentTimeMillis()
        val retryAt = when (category) {
            "permanent" -> Long.MAX_VALUE
            "rate-limit" -> now + RETRY_RATE_LIMIT_MS
            else -> now + RETRY_TRANSIENT_MS
        }
        val failure = Failure(source, id, key(source, id, policy), category, message, now, retryAt)
        write(serverDir, read(serverDir).filterNot { it.policy == failure.policy } + failure)
    }

    private fun classify(message: String): String {
        val lower = message.lowercase()
        return when {
            "rate limit" in lower || "http 429" in lower || "too many requests" in lower -> "rate-limit"
            listOf("cloudflare", "http 401", "http 403", "http 404", "not set", "trust", "no matching", "no jar", "invalid artifact", "unsupported").any(lower::contains) -> "permanent"
            else -> "transient"
        }
    }

    private fun key(source: String, id: String, policy: JarletToml.Policy): String =
        "$source:$id:${policy.pin.orEmpty()}:${policy.track.orEmpty()}:${policy.channel.orEmpty()}"

    private fun path(serverDir: Path): Path = ServerLayout.forInstance(serverDir).stateDir.resolve(FILENAME)

    private fun read(serverDir: Path): List<Failure> = runCatching {
        val file = path(serverDir)
        if (Files.isRegularFile(file)) json.decodeFromString<List<Failure>>(Files.readString(file)) else emptyList()
    }.getOrDefault(emptyList())

    private fun write(serverDir: Path, failures: List<Failure>) {
        val file = path(serverDir)
        if (failures.isEmpty()) {
            Files.deleteIfExists(file)
            return
        }
        Files.createDirectories(file.parent)
        Files.writeString(file, json.encodeToString(failures))
    }
}
