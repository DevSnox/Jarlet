package me.devsnox.jarlet.adapter.plugin

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.devsnox.jarlet.Log
import me.devsnox.jarlet.config.InstalledVersion
import me.devsnox.jarlet.config.JarletToml
import me.devsnox.jarlet.config.PluginStateStore
import me.devsnox.jarlet.config.SysConfig
import me.devsnox.jarlet.lib.SharedHttp
import me.devsnox.jarlet.plugin.PluginSourceAdapter
import me.devsnox.jarlet.plugin.PluginUrlMatcher
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.zip.ZipFile

class ModrinthAdapterException(message: String) : Exception(message)

/** Modrinth adapter for server-compatible plugin versions. */
object ModrinthAdapter : PluginSourceAdapter, PluginUrlMatcher {
    override val sourceName = "modrinth"
    override val displayName = "Modrinth"

    private val json = Json { ignoreUnknownKeys = true }
    private val api by lazy { SysConfig.default().value("MODRINTH_API") }
    private val validId = Regex("^[0-9A-Za-z._-]+$")
    private val acceptedLoaders = setOf("paper", "spigot", "purpur")

    override fun status(): PluginSourceAdapter.Status = try {
        val response = SharedHttp.get("$api/tag/loader")
        if (response.status in 200..299) {
            PluginSourceAdapter.Status(sourceName, true, null, true, "connected; no credentials required")
        } else {
            PluginSourceAdapter.Status(sourceName, true, null, false, "HTTP ${response.status}")
        }
    } catch (e: Exception) {
        PluginSourceAdapter.Status(sourceName, true, null, false, e.message ?: "connection failed")
    }

    /** Recognizes Modrinth project/version pages and direct CDN artifact URLs. */
    override fun match(url: String): PluginUrlMatcher.Match? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val host = uri.host?.lowercase() ?: return null
        val segments = uri.path.split('/').filter { it.isNotEmpty() }

        if (host == "cdn.modrinth.com" && segments.size >= 4 && segments[0] == "data" && segments[2] == "versions") {
            return PluginUrlMatcher.Match(segments[1], JarletToml.Policy(pin = segments[3]))
        }
        if (host != "modrinth.com" && host != "www.modrinth.com") return null
        if (segments.size < 2 || segments[0] !in setOf("plugin", "project")) return null

        val project = segments[1]
        if (!validId.matches(project)) return null
        val versionIndex = segments.indexOf("version")
        val version = segments.getOrNull(versionIndex + 1)?.takeIf { it != "latest" }
        val policy = when {
            version != null -> JarletToml.Policy(pin = version)
            versionIndex >= 0 -> JarletToml.Policy(track = "latest", channel = "all")
            else -> JarletToml.Policy()
        }
        return PluginUrlMatcher.Match(project, policy)
    }

    override fun process(
        serverDir: Path,
        pluginsDir: Path,
        id: String,
        policy: JarletToml.Policy,
        trustRequested: Boolean,
    ) {
        if (!validId.matches(id)) throw ModrinthAdapterException("Invalid Modrinth project id or slug: $id")

        val version = if (!policy.pin.isNullOrBlank()) {
            getVersion(id, policy.pin!!)
        } else {
            latestVersion(id, policy.channel ?: "Release")
        }

        val compatible = version.loaders.map { it.lowercase() }.intersect(acceptedLoaders)
        if (compatible.isEmpty()) {
            throw ModrinthAdapterException(
                "Modrinth version '${version.versionNumber ?: version.id}' is not a Paper-compatible plugin " +
                    "(loaders: ${version.loaders.joinToString(", ")})",
            )
        }

        val file = version.files.firstOrNull { it.primary && it.filename.endsWith(".jar", true) }
            ?: version.files.singleOrNull { it.filename.endsWith(".jar", true) }
            ?: throw ModrinthAdapterException("Modrinth version '${version.id}' has no unambiguous primary JAR")
        val expectedSize = file.size
        val expectedHash = file.hashes.sha512
        if (expectedSize == null || expectedHash.isNullOrBlank()) {
            throw ModrinthAdapterException("Modrinth file '${file.filename}' has no SHA-512 and size metadata")
        }

        val installed = PluginStateStore.read(serverDir, sourceName, id)
        if (installed?.versionName == version.id) {
            Log.debug("\"$id\" is already up to date (${version.versionNumber ?: version.id})")
            return
        }

        Files.createDirectories(pluginsDir)
        val target = pluginsDir.resolve(file.filename)
        val temporary = Files.createTempFile(pluginsDir, ".modrinth-download-", ".tmp")
        try {
            Log.info("Downloading $id ${version.versionNumber ?: version.id}")
            val download = try {
                SharedHttp.download(file.url, temporary)
            } catch (e: IOException) {
                throw ModrinthAdapterException("Download failed for '$id' ${version.versionNumber ?: version.id}: ${e.message}")
            }
            if (download.size != expectedSize) {
                throw ModrinthAdapterException("'$id' downloaded size (${download.size}) does not match Modrinth metadata ($expectedSize)")
            }
            val actualHash = SharedHttp.sha512Hex(temporary)
            if (!actualHash.equals(expectedHash, ignoreCase = true)) {
                throw ModrinthAdapterException("'$id' SHA-512 verification failed")
            }
            try {
                ZipFile(temporary.toFile()).use { }
            } catch (e: Exception) {
                throw ModrinthAdapterException("'$id' download is not a valid JAR/ZIP artifact")
            }
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }

        PluginStateStore.deleteStaleFile(serverDir, pluginsDir, sourceName, id, file.filename)
        PluginStateStore.write(
            serverDir,
            InstalledVersion(
                source = sourceName,
                id = id,
                versionName = version.id,
                versionId = null,
                channelName = version.versionType,
                sha512 = expectedHash,
                size = expectedSize,
                file = file.filename,
            ),
        )
        Log.info("Installed $id ${version.versionNumber ?: version.id} as $target")
        Log.info("SHA-512: $expectedHash")
    }

    private fun getVersion(project: String, version: String): Version {
        return decode("/project/${encode(project)}/version/${encode(version)}")
    }

    private fun latestVersion(project: String, channel: String): Version {
        val type = when (channel.lowercase()) {
            "beta" -> "beta"
            "alpha" -> "alpha"
            else -> "release"
        }
        val loaders = encode("[\"paper\"]")
        val versionType = if (channel.equals("all", true)) "" else "&version_type=$type"
        val response = get("/project/${encode(project)}/version?loaders=$loaders$versionType&limit=1")
        val versions = try {
            json.decodeFromString<List<Version>>(response)
        } catch (e: Exception) {
            throw ModrinthAdapterException("Could not parse Modrinth versions for '$project'")
        }
        return versions.firstOrNull() ?: throw ModrinthAdapterException("No Modrinth $type version found for '$project'")
    }

    private fun decode(path: String): Version {
        return try {
            json.decodeFromString(Version.serializer(), get(path))
        } catch (e: ModrinthAdapterException) {
            throw e
        } catch (e: Exception) {
            throw ModrinthAdapterException("Could not parse Modrinth version metadata")
        }
    }

    private fun get(path: String): String {
        val response = try { SharedHttp.get("$api$path") } catch (e: IOException) {
            throw ModrinthAdapterException("Modrinth request failed: ${e.message}")
        }
        if (response.status !in 200..299) throw ModrinthAdapterException("Modrinth request $path failed with HTTP ${response.status}")
        return response.body
    }

    private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")

    @Serializable
    private data class Version(
        val id: String,
        @kotlinx.serialization.SerialName("version_number") val versionNumber: String? = null,
        val loaders: List<String> = emptyList(),
        @kotlinx.serialization.SerialName("version_type") val versionType: String? = null,
        val files: List<File> = emptyList(),
    )

    @Serializable
    private data class File(
        val hashes: Hashes = Hashes(),
        val url: String,
        val filename: String,
        val primary: Boolean = false,
        val size: Long? = null,
    )

    @Serializable
    private data class Hashes(val sha512: String? = null)
}
