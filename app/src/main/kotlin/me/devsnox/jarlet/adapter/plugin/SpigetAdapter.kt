package me.devsnox.jarlet.adapter.plugin

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import me.devsnox.jarlet.Log
import me.devsnox.jarlet.config.JarletToml
import me.devsnox.jarlet.config.SysConfig
import me.devsnox.jarlet.plugin.ExternalUrlRedirector
import me.devsnox.jarlet.config.InstalledVersion
import me.devsnox.jarlet.lib.SemVer
import me.devsnox.jarlet.lib.SharedHttp
import me.devsnox.jarlet.lib.pickHighestWithinBound
import me.devsnox.jarlet.plugin.PluginSourceAdapter
import me.devsnox.jarlet.config.PluginStateStore
import me.devsnox.jarlet.plugin.UntrustedExternalDownloader
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.zip.ZipFile

/** Thrown for Spiget request/parse/verification failures. */
class SpigetAdapterException(message: String) : Exception(message)

/**
 * Spiget (SpigotMC) plugin source adapter. Spiget
 * (`https://api.spiget.org/v2`) needs no API key/auth, unlike
 * [HangarAdapter] -- so there is no authenticate/JWT machinery here at all.
 *
 * Two API gaps this adapter works around:
 *
 *   1. No checksum of any kind is exposed anywhere in Spiget's API.
 *      No checksum is exposed. The downloaded file is therefore validated as
 *      a readable ZIP/JAR, while the resource-level `file.size` is treated as
 *      informational only: it is not version-specific and is often stale.
 *   2. A version's `uuid` (the authoritative, persisted identity) is NOT
 *      directly queryable in `/versions/{version}` -- only the numeric
 *      `id` (or the literal `"latest"`) resolves there; a uuid in that
 *      position 404s (per the swagger spec, which types `version` as
 *      "Version ID or 'latest'"). Resolving a pinned uuid back to a
 *      numeric id therefore requires a bounded scan of the versions list
 *      -- see [resolvePinnedVersion].
 *
 * Version downloads use Spiget's documented `.../download` endpoint. The
 * shared HTTP client follows its redirect to the stored CDN artifact. The
 * endpoint is rate-limited, so this adapter only downloads once a
 * version-uuid mismatch has already been established by a cheap
 * metadata-only check.
 */
object SpigetAdapter : PluginSourceAdapter {
    override val sourceName: String = "spiget"
    override val displayName: String = "SpigotMC"

    private val VALID_ID = Regex("^[0-9]+$")
    private val NUMERIC = Regex("^[0-9]+$")
    private val DASH_RUN = Regex("-+")

    private val json = Json { ignoreUnknownKeys = true }

    private val spigetApi: String by lazy { SysConfig.default().value("SPIGET_API") }
    private val versionListPageSize: Int by lazy { SysConfig.default().value("SPIGET_VERSION_LIST_PAGE_SIZE").toInt() }
    private val versionListMaxPages: Int by lazy { SysConfig.default().value("SPIGET_VERSION_LIST_MAX_PAGES").toInt() }
    private const val METADATA_CACHE = "spiget-resources.json"

    override fun status(): PluginSourceAdapter.Status = try {
        val response = SharedHttp.get("$spigetApi/status")
        if (response.status in 200..299) {
            PluginSourceAdapter.Status(sourceName, true, null, true, "connected; no credentials required")
        } else {
            PluginSourceAdapter.Status(sourceName, true, null, false, "HTTP ${response.status}")
        }
    } catch (exception: Exception) {
        PluginSourceAdapter.Status(sourceName, true, null, false, exception.message ?: "connection failed")
    }

    override fun displayNameFor(serverDir: Path, id: String): String? {
        if (!VALID_ID.matches(id)) return null
        return readMetadataCache(serverDir)[id]
    }

    private fun cacheResourceName(serverDir: Path, id: String, name: String?) {
        if (name.isNullOrBlank()) return
        val file = me.devsnox.jarlet.server.ServerLayout.forInstance(serverDir).stateDir.resolve(METADATA_CACHE)
        val names = readMetadataCache(serverDir).toMutableMap()
        names[id] = name
        runCatching {
            Files.createDirectories(file.parent)
            Files.writeString(file, json.encodeToString(SpigetMetadataCache.serializer(), SpigetMetadataCache(names)))
        }.onFailure { Log.debug("Could not cache Spiget resource name for $id: ${it.message}") }
    }

    private fun readMetadataCache(serverDir: Path): Map<String, String> {
        val file = me.devsnox.jarlet.server.ServerLayout.forInstance(serverDir).stateDir.resolve(METADATA_CACHE)
        return runCatching {
            if (!Files.isRegularFile(file)) emptyMap()
            else json.decodeFromString(SpigetMetadataCache.serializer(), Files.readString(file)).names
        }.getOrDefault(emptyMap())
    }

    /** Plain GET against `$SPIGET_API$path`. No auth header of any kind -- Spiget's API is fully anonymous. */
    private fun get(path: String): String {
        val response = try {
            SharedHttp.get("$spigetApi$path")
        } catch (e: IOException) {
            throw SpigetAdapterException("Spiget request failed: $path")
        }
        if (response.status !in 200..299) {
            throw SpigetAdapterException("Spiget request to $path failed with HTTP ${response.status}")
        }
        return response.body
    }

    /**
     * Resolves a pinned [pin] (version uuid) to its full version metadata
     * by scanning the versions list newest-first, bounded to 5 pages of
     * 100 (500 most recent versions) -- if a pin is older than that, this
     * throws with a clear message rather than scanning indefinitely
     * against a rate-limited API.
     */
    private fun resolvePinnedVersion(id: String, pin: String): SpigetVersionResponse {
        for (page in 1..5) {
            val pageJson = try {
                get("/resources/$id/versions?size=100&page=$page&sort=-releaseDate")
            } catch (e: SpigetAdapterException) {
                throw SpigetAdapterException("Could not list versions for '$id' while resolving pin '$pin'")
            }

            val versions = try {
                json.decodeFromString(ListSerializer(SpigetVersionResponse.serializer()), pageJson)
            } catch (e: Exception) {
                throw SpigetAdapterException("Could not list versions for '$id' while resolving pin '$pin'")
            }

            val match = versions.firstOrNull { it.uuid == pin }
            if (match != null) return match

            // Fewer than a full page means we've reached the end of the list.
            if (versions.size < 100) break
        }

        throw SpigetAdapterException(
            "Could not find pinned Spiget version '$pin' for resource '$id' (searched up to 500 most recent versions)",
        )
    }

    /**
     * Pages through `GET /resources/$id/versions` newest-first, bounded by
     * `SPIGET_VERSION_LIST_MAX_PAGES` pages of
     * `SPIGET_VERSION_LIST_PAGE_SIZE` each (per `jarlet-sys.conf`), and
     * picks the highest version within [track]'s bound of [baseline] via
     * [pickHighestWithinBound] (using each version's human-readable `name`
     * field). Returns null if none qualify. Follows the same bounded-page-
     * scan structure as [resolvePinnedVersion], but reads its page
     * size/page count from config instead of a fixed `100`/`5`.
     */
    private fun fetchVersionWithinBound(id: String, baseline: SemVer, track: String): SpigetVersionResponse? {
        val candidates = mutableListOf<SpigetVersionResponse>()

        for (page in 1..versionListMaxPages) {
            val pageJson = try {
                get("/resources/$id/versions?size=$versionListPageSize&page=$page&sort=-releaseDate")
            } catch (e: SpigetAdapterException) {
                throw SpigetAdapterException("Could not list versions for '$id' while resolving track=$track bound")
            }

            val versions = try {
                json.decodeFromString(ListSerializer(SpigetVersionResponse.serializer()), pageJson)
            } catch (e: Exception) {
                throw SpigetAdapterException("Could not list versions for '$id' while resolving track=$track bound")
            }

            candidates += versions

            // Fewer than a full page means we've reached the end of the list.
            if (versions.size < versionListPageSize) break
        }

        return pickHighestWithinBound(candidates, { it.name ?: "" }, baseline, track)
    }

    /**
     * Spiget does not expose an artifact checksum. Its resource-level size is
     * not reliable enough to reject a specific version, so validate the
     * actual download instead. A short JSON/text error body consequently
     * fails here before it can be installed as a plugin JAR.
     */
    internal fun validateDownloadedArtifact(path: Path, label: String) {
        val size = runCatching { Files.size(path) }.getOrDefault(0L)
        try {
            ZipFile(path.toFile()).use { }
        } catch (e: Exception) {
            throw SpigetAdapterException(
                "'$label' download is not a valid JAR/ZIP artifact ($size bytes)",
            )
        }
    }

    /**
     * Sanitizes an arbitrary Spiget resource name into a safe jar filename
     * component (mirrors [HangarAdapter]'s `"$slug.jar"` fallback, but
     * spiget's id is purely numeric and not human-readable, so the
     * resource name is preferred when available).
     */
    private fun sanitizeFilename(name: String): String {
        val replaced = name.map { c -> if (c.isLetterOrDigit() || c in "._-") c else '-' }.joinToString("").lowercase()
        return replaced.replace(DASH_RUN, "-").trim('-')
    }

    /**
     * Spiget publishes the real versioned download path in the resource's
     * `file.url`. It is usually relative to the v2 API and contains a
     * `version=<id>` query parameter. Prefer that path over synthesizing the
     * numeric `/resources/{id}/versions/{id}/download` endpoint, which can
     * return 403 for otherwise public resources.
     */
    internal fun versionDownloadUrl(fileUrl: String?, resourceId: String, versionId: Long): String {
        if (fileUrl.isNullOrBlank()) return "$spigetApi/resources/$resourceId/versions/$versionId/download"
        val absolute = if (fileUrl.startsWith("http://") || fileUrl.startsWith("https://")) {
            fileUrl
        } else {
            "$spigetApi/${fileUrl.trimStart('/')}"
        }
        return if (Regex("([?&]version=)[^&]*").containsMatchIn(absolute)) {
            absolute.replace(Regex("([?&]version=)[^&]*"), "\$1$versionId")
        } else {
            absolute + if ('?' in absolute) "&version=$versionId" else "?version=$versionId"
        }
    }

    override fun process(
        serverDir: Path,
        pluginsDir: Path,
        id: String,
        policy: JarletToml.Policy,
        trustRequested: Boolean,
    ) {
        if (!VALID_ID.matches(id)) {
            throw SpigetAdapterException("Invalid Spiget resource id: $id (must be numeric)")
        }

        val resource = try {
            json.decodeFromString(SpigetResourceResponse.serializer(), get("/resources/$id"))
        } catch (e: SpigetAdapterException) {
            throw e
        } catch (e: Exception) {
            throw SpigetAdapterException("Could not fetch Spiget resource '$id'")
        }

        val name = resource.name
        val label = name?.takeIf { it.isNotEmpty() } ?: id
        cacheResourceName(serverDir, id, name)

        if (resource.external == true) {
            val externalUrl = resource.file?.externalUrl

            if (!externalUrl.isNullOrEmpty()) {
                val redirect = ExternalUrlRedirector.tryResolve(externalUrl)
                if (redirect != null) {
                    Log.info(
                        "\"$label\" ($id) is hosted externally at $externalUrl -- redirecting to ${redirect.id} (${redirect.source})",
                    )
                    ExternalUrlRedirector.dispatch(redirect, serverDir, pluginsDir, trustRequested)
                    return
                }
            }

            if (externalUrl.isNullOrEmpty()) {
                Log.info("Skipping \"$label\" ($id): resource is hosted externally, install manually (no external URL was reported by Spiget)")
                return
            }

            UntrustedExternalDownloader.handle(
                serverDir = serverDir,
                pluginsDir = pluginsDir,
                source = sourceName,
                id = id,
                label = label,
                externalUrl = externalUrl,
                expectedHash = null,
                expectedSize = null,
                fallbackFilename = "spiget-$id.jar",
                trustRequested = trustRequested,
            )
            return
        }

        if (resource.premium == true) {
            Log.info("Skipping \"$label\" ($id): resource is premium/paid, install manually")
            return
        }

        val pin = policy.pin

        // Same gating as GithubAdapter: only pin.isNullOrEmpty() &&
        // track in {minor, patch} takes the version-bound path. Spiget
        // has no channel concept.
        val useTrackBound = pin.isNullOrEmpty() && (policy.track == "minor" || policy.track == "patch")
        val baseline = if (useTrackBound) {
            // The installed baseline's *human* version name -- versionName
            // in plugins-state.json is the version uuid, not a human name
            // (see the comment on that write() call below), so it isn't
            // semver-parseable directly. versionId (the numeric id) is also
            // recorded, so it's fetched back out here.
            val installedVersionId = PluginStateStore.read(serverDir, sourceName, id)?.versionId
            installedVersionId?.let { versionId ->
                try {
                    val installedMeta =
                        json.decodeFromString(SpigetVersionResponse.serializer(), get("/resources/$id/versions/$versionId"))
                    installedMeta.name?.let { SemVer.parse(it) }
                } catch (e: Exception) {
                    null
                }
            }
        } else {
            null
        }

        val targetVersion = when {
            !pin.isNullOrEmpty() && NUMERIC.matches(pin) -> try {
                json.decodeFromString(SpigetVersionResponse.serializer(), get("/resources/$id/versions/$pin"))
            } catch (e: SpigetAdapterException) {
                throw SpigetAdapterException("Could not fetch pinned version '$pin' for '$id'")
            }
            !pin.isNullOrEmpty() -> resolvePinnedVersion(id, pin)
            useTrackBound && baseline != null ->
                fetchVersionWithinBound(id, baseline, policy.track!!) ?: run {
                    Log.info("No $id version within the track=${policy.track} bound of the installed version was found")
                    return
                }
            else -> {
                if (useTrackBound) {
                    Log.debug("no semver baseline installed for \"$id\" yet; falling back to latest for track=${policy.track}")
                }
                try {
                    json.decodeFromString(SpigetVersionResponse.serializer(), get("/resources/$id/versions/latest"))
                } catch (e: SpigetAdapterException) {
                    throw SpigetAdapterException("Could not resolve latest version for '$id'")
                }
            }
        }

        val targetUuid = targetVersion.uuid
        val targetVersionId = targetVersion.id
        val targetName = targetVersion.name

        if (targetUuid.isNullOrEmpty() || targetVersionId == null) {
            throw SpigetAdapterException("Spiget returned no usable version for '$id'")
        }

        val displayVersion = targetName?.takeIf { it.isNotEmpty() } ?: targetUuid

        // versionName is what PluginStateStore.read() compares back --
        // uuid (not the human-readable name or the deprecated numeric id)
        // is the authoritative identity, so it's what's stored here.
        val installed = PluginStateStore.read(serverDir, sourceName, id)?.versionName
        if (installed == targetUuid) {
            Log.info("\"$label\" is already up to date ($displayVersion)")
            return
        }

        val sanitized = name?.let { sanitizeFilename(it) }?.takeIf { it.isNotEmpty() } ?: "spiget-$id"
        var fileName = "$sanitized.jar"
        var target = pluginsDir.resolve(fileName)

        val temporary = Files.createTempFile(pluginsDir, ".spiget-download-", ".tmp")
        try {
            Log.info("Downloading $label $displayVersion")

            // Use Spiget's documented version-download endpoint. The shared
            // client follows its redirect to the stored CDN file.
            val downloadUrl = versionDownloadUrl(resource.file?.url, id, targetVersionId)
            Log.debug("Spiget download URL for \"$label\": $downloadUrl")
            val download = try {
                SharedHttp.download(downloadUrl, temporary)
            } catch (e: IOException) {
                throw SpigetAdapterException("Download failed for '$id' $displayVersion: ${e.message}")
            }

            if (download.size <= 0) {
                throw SpigetAdapterException("'$id' $displayVersion downloaded as an empty file")
            }

            // Spiget's resource-level file size can describe another version
            // (or stale metadata), so it must not be used as an install gate.
            // Validate the bytes themselves instead; this also catches the
            // 17-byte error bodies returned by the old proxy path in some failures.
            validateDownloadedArtifact(temporary, "$label $displayVersion")

            Log.debug("Spiget provides no checksum for \"$label\" $displayVersion; accepted a valid JAR/ZIP artifact")

            // Prefer the real filename the CDN reports over the sanitized
            // guess, when present.
            if (!download.fileName.isNullOrEmpty()) {
                fileName = download.fileName
                target = pluginsDir.resolve(fileName)
            }

            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING)

            // The new version's filename may differ from what was
            // previously recorded (e.g. the CDN's reported filename
            // changes across versions) -- remove the now-stale jar only now
            // that the replacement is verified and on disk. Must run before
            // write() overwrites the old record.
            PluginStateStore.deleteStaleFile(serverDir, pluginsDir, sourceName, id, fileName)

            PluginStateStore.write(
                serverDir,
                InstalledVersion(
                    source = sourceName,
                    id = id,
                    versionName = targetUuid,
                    versionId = targetVersionId,
                    channelName = null,
                    sha256 = null,
                    size = download.size,
                    file = fileName,
                    external = false,
                    // Cached so `jarlet plugin list` can show the real
                    // plugin name instead of the bare numeric resource id
                    // -- no extra API call, `name` is already part of the
                    // resource response fetched above. Left null (not
                    // defaulted to `id`, unlike `label` above) when Spiget
                    // reports no name, so ListCommand can fall back to
                    // showing the bare id instead of a redundant "id (id)".
                    displayName = name?.takeIf { it.isNotEmpty() },
                ),
            )
        } finally {
            Files.deleteIfExists(temporary)
        }

        Log.info("Installed $label $displayVersion as $target")
        Log.debug("No cryptographic checksum available for this source; artifact format was verified")
    }

    @Serializable
    private data class SpigetMetadataCache(val names: Map<String, String> = emptyMap())

    @Serializable
    private data class SpigetResourceResponse(
        val external: Boolean? = false,
        val premium: Boolean? = false,
        val name: String? = null,
        val file: SpigetFile? = null,
    )

    @Serializable
    private data class SpigetFile(
        val size: Double? = null,
        val sizeUnit: String? = null,
        val url: String? = null,
        val externalUrl: String? = null,
    )

    @Serializable
    private data class SpigetVersionResponse(
        val uuid: String? = null,
        val id: Long? = null,
        val name: String? = null,
        val releaseDate: Long? = null,
    )
}
