package me.devsnox.jarlet.service

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.devsnox.jarlet.Log
import me.devsnox.jarlet.config.JarletToml
import me.devsnox.jarlet.config.PluginStateStore
import me.devsnox.jarlet.plugin.PluginCacheDirectory
import me.devsnox.jarlet.server.ServerLayout

/** Materializes the effective package set into Jarlet's active package directory. */
object PluginActivationService {
    private const val STATE_FILENAME = "active-plugins.json"
    private val json = Json { prettyPrint = true }

    @Serializable
    private data class ActiveState(val files: Set<String> = emptySet())

    fun sync(serverDir: Path, toml: JarletToml) {
        val layout = ServerLayout.forInstance(serverDir)
        layout.ensure()
        if (layout.vanilla) return
        rejectRootPluginJars(layout.pluginsDir)
        val previous = readState(layout.stateDir.resolve(STATE_FILENAME)).files
        val active = mutableSetOf<String>()

        for (declaration in toml.plugins) {
            val installed = PluginStateStore.read(serverDir, declaration.source, declaration.id) ?: continue
            val fileName = safeFileName(installed.file)
            if (fileName == null) {
                Log.warn("Skipping unsafe installed plugin path for ${declaration.source}:${declaration.id}")
                continue
            }
            val cached = PluginCacheDirectory.forPlugin(layout.pluginCacheDir, declaration.source, declaration.id).resolve(fileName)
            if (!Files.isRegularFile(cached)) {
                Log.warn("Installed plugin package is missing for ${declaration.source}:${declaration.id}: $cached")
                continue
            }

            val activeTarget = layout.packagePluginsDir.resolve(fileName)
            val temporary = Files.createTempFile(layout.packagePluginsDir, ".jarlet-plugin-", ".tmp")
            try {
                Files.copy(cached, temporary, StandardCopyOption.REPLACE_EXISTING)
                Files.move(temporary, activeTarget, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temporary, activeTarget, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(temporary)
            }
            active += fileName
        }

        for (fileName in previous - active) {
            val target = layout.packagePluginsDir.resolve(fileName)
            if (Files.isRegularFile(target)) {
                Files.deleteIfExists(target)
                Log.info("Deactivated plugin package $fileName")
            }
        }

        val stateFile = layout.stateDir.resolve(STATE_FILENAME)
        if (active.isEmpty()) Files.deleteIfExists(stateFile)
        else {
            Files.createDirectories(stateFile.parent)
            Files.writeString(stateFile, json.encodeToString(ActiveState.serializer(), ActiveState(active)))
        }
    }

    private fun readState(path: Path): ActiveState = runCatching {
        if (Files.isRegularFile(path)) json.decodeFromString<ActiveState>(Files.readString(path)) else ActiveState()
    }.getOrDefault(ActiveState())

    private fun safeFileName(value: String): String? =
        value.takeIf { it.isNotBlank() && it != "." && it != ".." && !it.contains('/') && !it.contains('\\') }

    private fun rejectRootPluginJars(pluginsDir: Path) {
        val jars = Files.list(pluginsDir).use { paths ->
            paths.filter { Files.isRegularFile(it) && it.fileName.toString().lowercase().endsWith(".jar") }
                .map { it.fileName.toString() }
                .sorted()
                .toList()
        }
        if (jars.isNotEmpty()) {
            throw JarletServiceException.InvalidInput(
                "Plugin JARs must be managed through .jarlet/packages/plugins; move these files out of plugins/: ${jars.joinToString(", ")}",
            )
        }
    }
}
