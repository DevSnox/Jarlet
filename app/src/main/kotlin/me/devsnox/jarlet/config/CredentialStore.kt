package me.devsnox.jarlet.config

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import me.devsnox.jarlet.server.ServerLayout
import org.tomlj.Toml
import org.tomlj.TomlTable

/**
 * Resolves named, per-instance credentials without putting secret values in a
 * template or component. The file is deliberately part of Jarlet state and
 * is never copied as instance content.
 *
 * Example `.jarlet/state/credentials.toml`:
 *
 * [rcon.local]
 * password = "..."
 */
object CredentialStore {
    const val FILENAME = "credentials.toml"

    fun path(instanceDir: Path): Path =
        ServerLayout.forInstance(instanceDir).stateDir.resolve(FILENAME)

    fun resolve(instanceDir: Path, selector: String): String {
        require(selector.isNotBlank()) { "Credential selector must not be empty" }
        val file = path(instanceDir)
        if (!Files.isRegularFile(file)) {
            throw IllegalArgumentException("Credential store does not exist: $file")
        }
        ensurePrivate(file)

        val document = Toml.parse(file)
        if (document.hasErrors()) {
            throw IllegalArgumentException("Could not parse credential store $file: ${document.errors().joinToString()}")
        }

        var value: Any? = document
        selector.split('.').forEach { part ->
            value = when (value) {
                is org.tomlj.TomlParseResult -> value.get(part)
                is TomlTable -> value.get(part)
                else -> null
            }
        }
        return value as? String
            ?: throw IllegalArgumentException("Credential '$selector' is missing or is not a string in $file")
    }

    private fun ensurePrivate(file: Path) {
        val permissions = runCatching { Files.getPosixFilePermissions(file) }.getOrNull() ?: return
        val unsafe = permissions.intersect(
            setOf(
                PosixFilePermission.GROUP_READ,
                PosixFilePermission.GROUP_WRITE,
                PosixFilePermission.GROUP_EXECUTE,
                PosixFilePermission.OTHERS_READ,
                PosixFilePermission.OTHERS_WRITE,
                PosixFilePermission.OTHERS_EXECUTE,
            ),
        )
        if (unsafe.isNotEmpty()) {
            throw IllegalArgumentException("Credential store must not be group- or world-accessible: $file (use chmod 600)")
        }
    }
}
