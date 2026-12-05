package me.devsnox.jarlet.config

import java.nio.file.Files
import java.nio.file.Path

data class ResolvedEnvironmentValue(val value: String, val source: String)

/** Resolves process variables first, then the installed Jarlet env file. */
object JarletEnvironment {
    fun value(name: String, envFile: Path): ResolvedEnvironmentValue? {
        System.getenv(name)?.takeIf { it.isNotEmpty() }?.let {
            return ResolvedEnvironmentValue(it, "process environment")
        }
        if (!Files.isRegularFile(envFile)) return null

        return runCatching {
            Files.readAllLines(envFile).asSequence()
                .map(String::trim)
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .map { it.removePrefix("export ").trim() }
                .mapNotNull { line ->
                    val separator = line.indexOf('=')
                    if (separator <= 0 || line.substring(0, separator).trim() != name) return@mapNotNull null
                    val raw = line.substring(separator + 1).trim()
                    raw.removeSurrounding("\"").removeSurrounding("'").takeIf { it.isNotEmpty() }
                }
                .firstOrNull()
                ?.let { ResolvedEnvironmentValue(it, envFile.toString()) }
        }.getOrNull()
    }
}
