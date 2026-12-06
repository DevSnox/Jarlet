package me.devsnox.jarlet.service

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import me.devsnox.jarlet.Log
import me.devsnox.jarlet.config.ComponentManifest
import me.devsnox.jarlet.config.ComponentResolver
import me.devsnox.jarlet.config.ComponentStateStore
import me.devsnox.jarlet.config.ConfigurationOverrideService
import me.devsnox.jarlet.plugin.PluginDependencyChecker
import me.devsnox.jarlet.plugin.PluginRouter
import me.devsnox.jarlet.server.ServerLayout

data class ComponentSummary(
    val name: String,
    val path: String,
    val enabled: Boolean,
    val description: String?,
    val depends: List<String>,
)

/** Component inspection and reconciliation for the current instance. */
object ComponentService {
    fun list(name: String?): List<ComponentSummary> {
        val context = resolveServerToml(name)
        return context.toml.components.toSortedMap().map { (componentName, ref) ->
            val manifest = read(context.tomlFile, componentName, ref.path)
            ComponentSummary(componentName, ref.path, ref.enabled, manifest.description, manifest.depends)
        }
    }

    fun update(name: String?, componentName: String, dryRun: Boolean = false, diagnose: Boolean = false) {
        val context = resolveServerToml(name)
        val ref = context.toml.components[componentName]
            ?: throw JarletServiceException.NotFound("Component '$componentName' is not declared")
        if (!ref.enabled) throw JarletServiceException.InvalidInput("Component '$componentName' is disabled")
        val before = read(context.tomlFile, componentName, ref.path)
        val componentRoot = ComponentResolver.componentRoot(context.tomlFile, componentName, ref.path)
        val desiredFingerprint = fingerprint(componentRoot, before)
        val sourceChanged = ComponentStateStore.fingerprint(context.serverDir, componentName) != desiredFingerprint
        val targetChanged = authoredTargetsDiffer(context.serverDir, componentRoot, before)

        val allEffective = ComponentResolver.resolve(context.tomlFile, context.toml)
        val resolved = ComponentResolver.resolveComponent(context.tomlFile, context.toml, componentName)
        val effective = resolved.toml
        if (dryRun) {
            printPlan(context.serverDir, componentRoot, context.tomlFile, componentName, before, diagnose)
            return
        }
        ComponentResolver.materializeAuthoredFiles(
            context.tomlFile,
            context.serverDir,
            context.toml,
            resolved.componentNames,
        )

        val layout = ServerLayout.forInstance(context.serverDir)
        layout.ensure()
        // Remote reconciliation is scoped to the selected component and its
        // dependencies. Unrelated components stay offline during this update.
        PluginRouter.routeAll(context.serverDir, layout.pluginCacheDir, effective.plugins)
        var currentToml = effective
        for (entry in effective.plugins) {
            try {
                currentToml = PluginDependencyChecker.checkAndResolve(
                    context.serverDir,
                    layout.pluginCacheDir,
                    context.tomlFile,
                    currentToml,
                    entry.source,
                    entry.id,
                    resolveDependencies = false,
                    trustRequested = false,
                ).toml
            } catch (exception: Exception) {
                Log.info("Failed to check/resolve dependencies for \"${entry.id}\": ${exception.message}, continuing")
            }
        }
        // Activation still uses the complete enabled template so a scoped
        // update cannot deactivate packages owned by other components.
        PluginActivationService.sync(context.serverDir, allEffective)
        try {
            ConfigurationOverrideService.reconcile(context.serverDir, allEffective, context.serverDir)
        } catch (exception: Exception) {
            throw JarletServiceException.OperationFailed(
                "Component '$componentName' configuration reconciliation failed: ${exception.message}",
                exception,
            )
        }

        val after = read(context.tomlFile, componentName, ref.path)
        val changed = sourceChanged || targetChanged
        ComponentStateStore.record(context.serverDir, componentName, desiredFingerprint)
        if (isRunning(context.serverDir)) RconClient.execute(context.serverDir, after.reloads)
        else if (after.reloads.isNotEmpty()) Log.info("Server is not running; skipped ${after.reloads.size} reload command(s)")
        if (changed) Log.info("Component '$componentName' updated")
        else Log.info("Component '$componentName' is unchanged")
    }

    private fun read(manifest: Path, name: String, relativePath: String): ComponentManifest {
        return ComponentResolver.readManifest(ComponentResolver.componentRoot(manifest, name, relativePath).resolve("component.toml"), name)
    }

    private fun isRunning(serverDir: Path): Boolean {
        val pidFile = ServerLayout.forInstance(serverDir).pidFile
        if (!Files.isRegularFile(pidFile)) return false
        val pid = Files.readString(pidFile).trim().toLongOrNull()
        return pid != null && ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
    }

    private fun printPlan(serverDir: Path, componentRoot: Path, manifestFile: Path, componentName: String, manifest: ComponentManifest, diagnose: Boolean) {
        Log.info("Dry run: $componentName")
        val errors = mutableListOf<String>()
        if (manifest.plugins.isNotEmpty()) {
            manifest.plugins.forEach { Log.info("  plugin: ${it.source}:${it.id} (${policyDisplay(it.policy)})") }
        }
        manifest.config.toSortedMap().forEach { (file, values) ->
            val target = serverDir.resolve(file).normalize()
            val current = if (Files.isRegularFile(target)) {
                runCatching { ConfigurationOverrideService.readForInspection(target) }.getOrDefault(emptyMap())
            } else emptyMap()
            flattenValues(values).forEach { (key, desired) ->
                val old = valueAt(current, key)
                val renderedOld = old?.let(::displayValue) ?: "<missing>"
                val renderedNew = displayValue(desired)
                if (old != desired) Log.info("  config: $file.$key: $renderedOld -> $renderedNew")
                else if (diagnose) Log.info("  config: $file.$key: unchanged ($renderedNew)")
                if (old != null && !compatibleType(old, desired) && target.fileName.toString().substringAfterLast('.', "") != "properties") {
                    errors += "Component '$componentName' config type mismatch at $manifestFile: target $file, key $key (${typeName(old)} -> ${typeName(desired)})"
                }
            }
        }
        manifest.files.forEach { file ->
            val source = componentRoot.resolve(file.source).normalize()
            val target = serverDir.resolve(file.target).normalize()
            val status = when {
                !Files.exists(source) -> {
                    errors += "Component '$componentName' authored file source is missing: $manifestFile -> $source"
                    "missing source"
                }
                !Files.exists(target) -> "new"
                Files.isDirectory(source) -> "directory synchronized"
                !Files.isRegularFile(target) -> "changed"
                Files.readAllBytes(source).contentEquals(Files.readAllBytes(target)) -> "unchanged"
                else -> "changed"
            }
            Log.info("  file: ${file.target} [$status]")
        }
        if (manifest.reloads.isNotEmpty()) {
            manifest.reloads.forEach { Log.info("  reload: ${it.plugin} -> ${it.command}") }
        }
        Log.info("No files changed")
        if (errors.isNotEmpty()) throw JarletServiceException.InvalidInput(errors.joinToString(System.lineSeparator()))
    }

    private fun flattenValues(values: Map<String, Any?>, prefix: String = ""): Map<String, Any?> = buildMap {
        values.forEach { (key, value) ->
            val path = if (prefix.isEmpty()) key else "$prefix.$key"
            if (value is Map<*, *>) {
                @Suppress("UNCHECKED_CAST")
                putAll(flattenValues(value as Map<String, Any?>, path))
            } else put(path, value)
        }
    }

    private fun valueAt(values: Map<String, Any?>, path: String): Any? {
        var value: Any? = values
        for (part in path.split('.')) value = (value as? Map<*, *>)?.get(part) ?: return null
        return value
    }

    private fun displayValue(value: Any?): String = when (value) {
        is String -> if (value.startsWith("${'$'}{credential:")) "<credential>" else "\"$value\""
        null -> "<null>"
        else -> value.toString()
    }

    private fun typeName(value: Any?): String = when (value) {
        is Boolean -> "boolean"
        is Number -> "number"
        is List<*> -> "list"
        is Map<*, *> -> "mapping"
        null -> "missing"
        else -> "string"
    }

    private fun compatibleType(old: Any?, desired: Any?): Boolean = typeName(old) == typeName(desired)

    private fun fingerprint(root: Path, manifest: ComponentManifest): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(manifest.toString().toByteArray())
        manifest.files.sortedBy { it.target }.forEach { file ->
            val source = root.resolve(file.source).normalize()
            if (Files.isRegularFile(source)) digest.update(Files.readAllBytes(source))
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun authoredTargetsDiffer(serverDir: Path, root: Path, manifest: ComponentManifest): Boolean =
        manifest.files.any { file ->
            val source = root.resolve(file.source).normalize()
            val target = serverDir.resolve(file.target).normalize()
            if (!Files.isRegularFile(source) || !Files.isRegularFile(target)) {
                Files.isRegularFile(source) != Files.isRegularFile(target)
            } else {
                !Files.readAllBytes(source).contentEquals(Files.readAllBytes(target))
            }
        }
}
