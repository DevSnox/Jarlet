package me.devsnox.jarlet.plugin

import java.nio.file.Files
import java.nio.file.Path
import me.devsnox.jarlet.Log
import me.devsnox.jarlet.config.PackageFailureStore
import me.devsnox.jarlet.config.PluginStateStore
import me.devsnox.jarlet.config.JarletToml

/**
 * Decides which registered [PluginSourceAdapter] a declared entry's
 * `source` maps to and calls it; owns the "process every declared plugin"
 * ([routeAll]) and "process one declared plugin" ([routeOne]) loops.
 * Adapter lookup itself is [AdapterRegistry]'s job. Full identifier
 * resolution for [routeOne] is [SourceResolver.resolveDeclaredIdentifier].
 */
object PluginRouter {

    /**
     * Routes a single declared entry ([source]/[id]/[policy]) to its
     * source adapter via [AdapterRegistry]. If no adapter is registered
     * for [source], prints a skip message via [Log.info] and returns
     * normally rather than treating it as an error -- a stale or
     * hand-edited `jarlet.toml` entry naming an unregistered source is an
     * expected, non-fatal case.
     */
    fun route(
        serverDir: Path,
        pluginsDir: Path,
        source: String,
        id: String,
        policy: JarletToml.Policy,
        trustRequested: Boolean = false,
        forceRetry: Boolean = false,
        localOnly: Boolean = false,
    ) {
        val adapter = AdapterRegistry.find(source)
        if (adapter == null) {
            Log.info("""Skipping "$id" ($source): no adapter is implemented for this source""")
            return
        }

        // Installed state is only valid while its verified cache artifact is
        // present. This also repairs state left behind by the old per-instance
        // cache layout: the adapter will take the normal download path again.
        val pluginCache = PluginCacheDirectory.forPlugin(pluginsDir, source, id)
        Files.createDirectories(pluginCache)

        val manuallyImported = source == "spiget" &&
            ManualPluginImporter.tryImportSpiget(serverDir, pluginsDir, id)
        if (manuallyImported && !forceRetry) {
            // A manually supplied artifact is the requested local fallback.
            // Normal startup/component reconciliation must not immediately
            // undo it with another remote download. Explicit `plugin update`
            // passes forceRetry and is still allowed to check Spiget.
            return
        }

        if (forceRetry) PackageFailureStore.clear(serverDir, source, id, policy)
        else PackageFailureStore.shouldSuppress(serverDir, source, id, policy)?.let { failure ->
            Log.warn("Skipping \"$id\": previous ${failure.category} failure (${failure.message}); run `jarlet plugin update $id` to retry")
            return
        }

        val installed = PluginStateStore.read(serverDir, source, id)
        if (installed != null) {
            val cached = pluginCache.resolve(installed.file)
            if (Files.isRegularFile(cached)) {
                if (localOnly) return
            } else {
                Log.warn("Installed package for \"$id\" ($source) is missing from the cache; downloading it again")
                PluginStateStore.remove(serverDir, source, id)
            }
        }

        if (localOnly) {
            Log.warn("Package \"$id\" ($source) is not available in local cache; run `jarlet plugin update $id` to retry")
            return
        }

        adapter.process(
            serverDir,
            pluginCache,
            id,
            policy,
            trustRequested,
        )
    }

    /**
     * Routes every entry in [declared], printing "No plugins declared" if
     * [declared] is empty.
     *
     * Each entry is routed independently: an adapter failure for one
     * (network failure, verification failure, an external-hosting gate,
     * etc.) is logged and skipped rather than propagated, so a single bad
     * plugin can't abort every entry after it in the bulk update -- the
     * same per-entry isolation [PluginDependencyChecker.checkAndResolve]
     * already applies to its own dependency-resolution loop.
     */
    fun routeAll(
        serverDir: Path,
        pluginsDir: Path,
        declared: List<JarletToml.Plugin>,
        trustRequested: Boolean = false,
        forceRetry: Boolean = false,
        localOnly: Boolean = false,
    ) {
        if (declared.isEmpty()) {
            Log.info("No plugins declared")
            return
        }

        for (entry in declared) {
            try {
                route(serverDir, pluginsDir, entry.source, entry.id, entry.policy, trustRequested, forceRetry, localOnly)
            } catch (e: Exception) {
                PackageFailureStore.record(serverDir, entry.source, entry.id, entry.policy, e)
                Log.info("""Failed to update "${entry.id}" (${entry.source}): ${e.message}, continuing""")
            }
        }
    }

    /**
     * Routes exactly one declared entry, identified by [identifier]
     * matched against [toml]'s declared entries by `id` alone (ids are
     * globally unique per server). [identifier] is resolved via
     * [SourceResolver.resolveDeclaredIdentifier], the same machinery
     * [me.devsnox.jarlet.command.RemoveCommand] uses.
     */
    fun routeOne(
        serverDir: Path,
        pluginsDir: Path,
        toml: JarletToml,
        identifier: String,
        trustRequested: Boolean = false,
        forceRetry: Boolean = false,
    ) {
        val resolved = SourceResolver.resolveDeclaredIdentifier(toml, identifier, "update")
        val entry = toml.plugins.first { it.source == resolved.source && it.id == resolved.id }

        try {
            route(serverDir, pluginsDir, entry.source, entry.id, entry.policy, trustRequested, forceRetry)
        } catch (e: Exception) {
            PackageFailureStore.record(serverDir, entry.source, entry.id, entry.policy, e)
            throw e
        }
    }
}
