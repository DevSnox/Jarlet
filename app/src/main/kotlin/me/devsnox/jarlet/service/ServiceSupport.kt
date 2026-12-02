package me.devsnox.jarlet.service

import java.nio.file.Files
import java.nio.file.Path
import me.devsnox.jarlet.config.JarletToml
import me.devsnox.jarlet.config.ComponentResolver
import me.devsnox.jarlet.server.ServerPaths

/**
 * Shared "resolve a server by name, then load its jarlet.toml" preamble
 * needed by every service entry point that starts from a server name --
 * [PluginService]'s list/add/remove/update/track and [ServerService.track]
 * -- keeps the not-found/parse-failure messages consistent across all of
 * them, the service-layer counterpart of the CLI's former
 * `resolvePluginCommandContext`.
 */
internal data class ServerTomlContext(val serverDir: Path, val tomlFile: Path, val toml: JarletToml)

internal fun resolveServerToml(name: String?): ServerTomlContext {
    val serverDir = if (name == null) {
        java.nio.file.Paths.get("").toAbsolutePath().normalize()
    } else {
        ServerPaths.serverDir(name)
    }
    val displayName = name ?: "the current directory"
    if (!Files.isDirectory(serverDir)) {
        if (name == null) throw JarletServiceException.NotFound(noJarletMessage())
        throw JarletServiceException.NotFound("No server named '$displayName' found at $serverDir")
    }

    val tomlFile = serverDir.resolve(ServerPaths.templateFilename())
    if (!Files.isRegularFile(tomlFile)) {
        if (name == null) throw JarletServiceException.NotFound(noJarletMessage())
        throw JarletServiceException.NotFound("$tomlFile does not exist. Run setup (or start) for '$displayName' first to generate it.")
    }

    val toml = try {
        JarletToml.read(tomlFile)
    } catch (e: Exception) {
        if (name == null) throw JarletServiceException.NotFound(noJarletMessage())
        throw JarletServiceException.InvalidInput("Could not parse $tomlFile as TOML: ${e.message}")
    }

    return ServerTomlContext(serverDir, tomlFile, toml)
}

/**
 * Loads the effective manifest for read-only operations. Component paths are
 * always interpreted relative to the root jarlet.toml, never the caller's
 * working directory or the component directory.
 */
internal fun resolveEffectiveServerToml(name: String?): ServerTomlContext {
    val context = resolveServerToml(name)
    return context.copy(toml = ComponentResolver.resolve(context.tomlFile, context.toml))
}

private fun noJarletMessage(): String =
    "No Jarlet found in the current directory. Provide an instance name or path, for example: jarlet plugin list <name>"

/**
 * Renders a [JarletToml.Policy] as a short human-readable string --
 * `"pin: <version>"`, `"channel: <name>"`, `"track: minor"`/`"track:
 * patch"`, or `"-"` for no policy at all. Shared by [PluginService]'s
 * `list`/`track` results and [ServerService.track]'s result so all three
 * agree on one rendering instead of three near-identical `when` blocks.
 */
internal fun policyDisplay(policy: JarletToml.Policy): String = when {
    policy.pin != null -> "pin: ${policy.pin}"
    policy.channel != null -> "channel: ${policy.channel}"
    policy.track == "minor" || policy.track == "patch" -> "track: ${policy.track}"
    else -> "-"
}
