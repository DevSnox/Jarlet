package me.devsnox.jarlet.server

import java.nio.file.Files
import java.nio.file.Path
import me.devsnox.jarlet.config.SysConfig
import me.devsnox.jarlet.config.JarletHome

/** Resolves the two supported on-disk layouts for an instance. */
data class ServerLayout(
    val instanceDir: Path,
    val vanilla: Boolean,
) {
    val stateDir: Path = if (vanilla) instanceDir.resolve(".jarlet") else instanceDir.resolve(".jarlet/state")
    val packagesDir: Path = if (vanilla) instanceDir else instanceDir.resolve(".jarlet/packages")
    val packagePluginsDir: Path = packagesDir.resolve("plugins")
    /** Download cache; never exposed to the Minecraft process. */
    val pluginCacheDir: Path = if (vanilla) packagePluginsDir else JarletHome.resolve().resolve("cache/plugins")
    val runtimeDir: Path = if (vanilla) instanceDir else instanceDir.resolve(".jarlet/runtime")
    val serverJar: Path = packagesDir.resolve("server.jar")
    val configDir: Path = if (vanilla) instanceDir else instanceDir.resolve("config")
    val pluginsDir: Path = instanceDir.resolve("plugins")
    val worldsDir: Path = if (vanilla) instanceDir else instanceDir.resolve("worlds")
    val logsDir: Path = if (vanilla) instanceDir.resolve("logs") else runtimeDir.resolve("logs")
    val eulaFile: Path = runtimeDir.resolve("eula.txt")
    val pidFile: Path = stateDir.resolve("server.pid")

    /** Creates the fixed Jarlet-owned and administrator-facing directories. */
    fun ensure() {
        Files.createDirectories(stateDir)
        Files.createDirectories(packagesDir)
        Files.createDirectories(packagePluginsDir)
        Files.createDirectories(pluginCacheDir)
        Files.createDirectories(runtimeDir)
        Files.createDirectories(configDir)
        if (!vanilla) {
            listOf("libraries", "versions", "cache", "crash-reports").forEach {
                Files.createDirectories(runtimeDir.resolve(it))
            }
            Files.createDirectories(configDir.resolve("paper"))
        }
        Files.createDirectories(pluginsDir)
        Files.createDirectories(worldsDir)
        Files.createDirectories(logsDir)

        if (!vanilla) {
            Files.createDirectories(instanceDir.resolve("data"))
            listOf("ops.json", "whitelist.json", "banned-players.json", "banned-ips.json").forEach {
                ensureLink(instanceDir.resolve("data").resolve(it), runtimeDir.resolve(it))
            }
            ensureLink(instanceDir.resolve("logs"), logsDir)
        }
    }

    /** Startup arguments for the selected layout. Paths are absolute in Jarlet mode. */
    fun startupCommand(memory: String, packageName: String, adapterArguments: List<String>): List<String> {
        val base = listOf(
            "java",
            "-Xms$memory",
            "-Xmx$memory",
            "-Dfile.encoding=UTF-8",
            "-jar",
            if (vanilla) "server.jar" else serverJar.toAbsolutePath().toString(),
        )
        if (vanilla || packageName != "paper") return base + adapterArguments

        return base + listOf(
            "--config", configDir.resolve("server.properties").toAbsolutePath().toString(),
            "--bukkit-settings", configDir.resolve("bukkit.yml").toAbsolutePath().toString(),
            "--spigot-settings", configDir.resolve("spigot.yml").toAbsolutePath().toString(),
            "--commands-settings", configDir.resolve("commands.yml").toAbsolutePath().toString(),
            "--paper-dir", configDir.resolve("paper").toAbsolutePath().toString(),
            "--plugins", pluginsDir.toAbsolutePath().toString(),
            "--add-plugin-dir", packagePluginsDir.toAbsolutePath().toString(),
            "--world-container", worldsDir.toAbsolutePath().toString(),
            "nogui",
        )
    }

    private fun ensureLink(link: Path, target: Path) {
        if (Files.isSymbolicLink(link)) {
            val current = link.parent.resolve(Files.readSymbolicLink(link)).normalize()
            if (current == target.normalize()) return
            Files.delete(link)
        } else if (Files.exists(link)) {
            return
        }
        Files.createSymbolicLink(link, link.parent.relativize(target))
    }

    companion object {
        fun forInstance(instanceDir: Path): ServerLayout {
            val raw = SysConfig.default().value("USE_VANILLA_LAYOUT").lowercase()
            val vanilla = when (raw) {
                "true", "yes" -> true
                "false", "no" -> false
                else -> error("USE_VANILLA_LAYOUT in jarlet-sys.conf must be yes/no")
            }
            return ServerLayout(instanceDir.toAbsolutePath().normalize(), vanilla)
        }
    }
}
