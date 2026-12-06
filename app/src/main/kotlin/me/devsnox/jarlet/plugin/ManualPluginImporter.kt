package me.devsnox.jarlet.plugin

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import me.devsnox.jarlet.Log
import me.devsnox.jarlet.config.InstalledVersion
import me.devsnox.jarlet.config.JarletHome
import me.devsnox.jarlet.config.PluginStateStore
import me.devsnox.jarlet.io.PluginYamlReader
import me.devsnox.jarlet.lib.SharedHttp

/** Imports manually supplied plugin JARs into the normal global cache. */
object ManualPluginImporter {
    private const val INTAKE = "import/plugins"

    fun intakeDir(): Path = JarletHome.resolve().resolve(INTAKE)

    /** Imports a matching Spiget plugin, returning true when state was written. */
    fun tryImportSpiget(serverDir: Path, pluginsDir: Path, id: String): Boolean {
        val expectedName = AdapterRegistry.find("spiget")?.displayNameFor(serverDir, id) ?: return false
        Files.createDirectories(intakeDir())
        val candidates = Files.list(intakeDir()).use { paths ->
            paths.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".jar", true) }
                .map { path -> path to PluginYamlReader.read(path) }
                .filter { (_, info) -> info != null }
                .map { (path, info) -> path to info!! }
                .filter { (_, info) -> matchesDisplayName(info.name, expectedName) }
                .toList()
        }
        if (candidates.size != 1) {
            if (candidates.size > 1) Log.warn("Multiple imported JARs match Spiget plugin \"$expectedName\"; leaving them untouched")
            return false
        }

        val (source, info) = candidates.single()
        val targetDir = PluginCacheDirectory.forPlugin(pluginsDir, "spiget", id)
        Files.createDirectories(targetDir)
        val target = targetDir.resolve(source.fileName.toString())
        Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING)
        PluginStateStore.write(
            serverDir,
            InstalledVersion(
                source = "spiget",
                id = id,
                versionName = info.version,
                sha256 = SharedHttp.sha256Hex(target),
                size = Files.size(target),
                file = target.fileName.toString(),
                displayName = info.name,
            ),
        )
        Log.info("Imported ${info.name} ${info.version} from ${source.fileName}")
        return true
    }

    private fun normalize(value: String): String = value.lowercase().replace(Regex("[^a-z0-9]"), "")

    /** Spiget titles often append a description after the plugin's real name. */
    private fun matchesDisplayName(pluginName: String, spigetTitle: String): Boolean {
        val plugin = normalize(pluginName)
        val title = normalize(spigetTitle)
        return plugin == title || title.startsWith(plugin)
    }
}
