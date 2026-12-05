package me.devsnox.jarlet.config

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.tomlj.Toml
import org.tomlj.TomlTable
import me.devsnox.jarlet.Log
import me.devsnox.jarlet.service.JarletServiceException
import me.devsnox.jarlet.server.ServerLayout

data class ComponentManifest(
    val name: String,
    val description: String? = null,
    val depends: List<String> = emptyList(),
    val priority: Int = 0,
    val plugins: List<JarletToml.Plugin> = emptyList(),
    val config: Map<String, Map<String, Any?>> = emptyMap(),
    val files: List<JarletToml.FileDeclaration> = emptyList(),
    val reloads: List<JarletToml.ReloadDeclaration> = emptyList(),
)

data class ResolvedAuthoredFile(
    val source: Path,
    val target: String,
    val owner: String,
)

data class ComponentPluginOwner(val name: String, val manifestPath: Path)

data class ResolvedComponent(
    val toml: JarletToml,
    val componentNames: Set<String>,
)

@Serializable
private data class AuthoredFileState(
    val target: String,
    val owner: String,
    val sourceHash: String,
    val appliedHash: String,
    val original: String? = null,
)

/** Resolves enabled local components and composes their package/config declarations. */
object ComponentResolver {
    /** Resolves a component directory relative to the declaring template manifest. */
    fun componentRoot(manifest: Path, name: String, relativePath: String): Path {
        val templateRoot = manifest.toAbsolutePath().normalize().parent
            ?: throw JarletServiceException.InvalidInput("Could not resolve template root for $manifest")
        val directory = templateRoot.resolve(relativePath).normalize()
        if (!directory.startsWith(templateRoot)) {
            throw JarletServiceException.InvalidInput("Component '$name' path escapes the template directory")
        }
        return directory
    }

    fun findPluginOwner(manifestPath: Path, template: JarletToml, source: String, id: String): ComponentPluginOwner? {
        val root = manifestPath.toAbsolutePath().normalize().parent ?: return null
        for ((name, ref) in template.components) {
            val componentManifest = root.resolve(ref.path).normalize().resolve("component.toml")
            if (!Files.isRegularFile(componentManifest)) continue
            val manifest = readManifest(componentManifest, name)
            if (manifest.plugins.any { it.source == source && it.id.equals(id, ignoreCase = true) }) {
                return ComponentPluginOwner(name, componentManifest)
            }
        }
        return null
    }

    /** Removes one component-owned plugin block while preserving the rest of the manifest text. */
    fun removePlugin(manifestPath: Path, source: String, id: String) {
        val text = Files.readString(manifestPath)
        val lines = text.split('\n').toMutableList()
        val starts = lines.indices.filter { lines[it].trim() == "[[plugins]]" }
        for (index in starts.asReversed()) {
            val end = ((index + 1)..<lines.size).firstOrNull { lines[it].trim().startsWith("[") } ?: lines.size
            val block = lines.subList(index, end).joinToString("\n")
            val parsed = Toml.parse(block)
            val plugins = parsed.getArray("plugins") ?: continue
            val matches = (0 until plugins.size()).any { entry ->
                val table = plugins.getTable(entry)
                table.getString("source") == source && table.getString("id")?.equals(id, ignoreCase = true) == true
            }
            if (matches) {
                lines.subList(index, end).clear()
                while (index < lines.size && lines[index].isBlank()) lines.removeAt(index)
                Files.writeString(manifestPath, lines.joinToString("\n"))
                return
            }
        }
        throw JarletServiceException.NotFound("Plugin '$id' is not declared in component manifest $manifestPath")
    }

    fun resolve(manifestPath: Path, template: JarletToml): JarletToml {
        if (template.components.isEmpty()) return template
        val root = manifestPath.toAbsolutePath().normalize().parent
            ?: throw JarletServiceException.InvalidInput("Could not resolve component root for $manifestPath")
        val manifests = template.components.mapValues { (name, ref) ->
            val directory = root.resolve(ref.path).normalize()
            if (!directory.startsWith(root) || !Files.isDirectory(directory)) {
                throw JarletServiceException.NotFound("Component '$name' does not exist at $directory")
            }
            readManifest(directory.resolve("component.toml"), name)
        }
        val ordered = topologicalOrder(template.components, manifests)
        if (ordered.isNotEmpty()) {
            val label = if (ordered.size == 1) "component" else "components"
            Log.info("Loaded $label: ${ordered.joinToString(", ")}")
        }
        val mergedConfig = mergeConfig(template.config, ordered.map { manifests.getValue(it) })
        val mergedPlugins = mergePlugins(template.plugins, ordered.map { manifests.getValue(it) })
        val mergedReloads = mergeReloads(template.reloads, ordered.map { manifests.getValue(it) })
        return template.copy(config = mergedConfig, plugins = mergedPlugins, reloads = mergedReloads)
    }

    /** Resolves one component and its enabled dependency closure only. */
    fun resolveComponent(manifestPath: Path, template: JarletToml, componentName: String): ResolvedComponent {
        val root = manifestPath.toAbsolutePath().normalize().parent
            ?: throw JarletServiceException.InvalidInput("Could not resolve component root for $manifestPath")
        val manifests = template.components.mapValues { (name, ref) ->
            val directory = root.resolve(ref.path).normalize()
            if (!directory.startsWith(root) || !Files.isDirectory(directory)) {
                throw JarletServiceException.NotFound("Component '$name' does not exist at $directory")
            }
            readManifest(directory.resolve("component.toml"), name)
        }
        val ordered = topologicalOrder(template.components, manifests)
        if (componentName !in manifests || !template.components.getValue(componentName).enabled) {
            throw JarletServiceException.NotFound("Component '$componentName' is not enabled")
        }
        val selected = dependencyClosure(componentName, manifests)
        val selectedManifests = ordered.filter { it in selected }.map { manifests.getValue(it) }
        return ResolvedComponent(
            template.copy(
                config = mergeConfig(emptyMap(), selectedManifests),
                plugins = mergePlugins(emptyList(), selectedManifests),
                reloads = mergeReloads(emptyList(), selectedManifests),
            ),
            selected,
        )
    }

    fun copyComponentDirectories(sourceManifest: Path, targetRoot: Path, template: JarletToml) {
        val sourceRoot = sourceManifest.toAbsolutePath().normalize().parent ?: return
        for (ref in template.components.values) {
            val source = sourceRoot.resolve(ref.path).normalize()
            val target = targetRoot.resolve(ref.path).normalize()
            if (!source.startsWith(sourceRoot) || !Files.isDirectory(source) || Files.exists(target)) continue
            Files.walk(source).use { paths ->
                paths.forEach { path ->
                    val destination = target.resolve(source.relativize(path))
                    if (Files.isDirectory(path)) Files.createDirectories(destination)
                    else {
                        Files.createDirectories(destination.parent)
                        Files.copy(path, destination)
                    }
                }
            }
        }
    }

    /** Copies explicitly declared complete files from the template/components. */
    fun materializeAuthoredFiles(
        sourceManifest: Path,
        targetRoot: Path,
        template: JarletToml,
        componentNames: Set<String>? = null,
    ) {
        val sourceRoot = sourceManifest.toAbsolutePath().normalize().parent
            ?: throw JarletServiceException.InvalidInput("Could not resolve authored-file root for $sourceManifest")
        val manifests = readComponentManifests(sourceRoot, template)
        val ordered = topologicalOrder(template.components, manifests)
        val declarations = buildList {
            if (componentNames == null) template.files.forEach {
                addAll(expandAuthoredFile(sourceRoot.resolveSource(it.source), it.target, "template"))
            }
            ordered.filter { componentNames == null || it in componentNames }.forEach { name ->
                val component = manifests.getValue(name)
                val componentRoot = sourceRoot.resolve(template.components.getValue(name).path).normalize()
                component.files.forEach {
                    addAll(expandAuthoredFile(componentRoot.resolveSource(it.source), it.target, name))
                }
            }
        }
        val targets = mutableMapOf<String, ResolvedAuthoredFile>()
        for (file in declarations) {
            val previous = targets[file.target]
            if (previous != null && previous.source != file.source) {
                throw JarletServiceException.InvalidInput(
                    "Conflicting authored files target '${file.target}' (${previous.owner} and ${file.owner})",
                )
            }
            targets[file.target] = file
        }
        val stateFile = ServerLayout.forInstance(targetRoot).stateDir.resolve("authored-files.json")
        val previous = readAuthoredState(stateFile).associateBy { it.target }
        val next = previous.toMutableMap()
        for (file in targets.values.sortedBy { it.target }) {
            if (!Files.isRegularFile(file.source)) {
                throw JarletServiceException.NotFound("Authored file source does not exist: ${file.source}")
            }
            val target = safeTarget(targetRoot, file.target)
            Files.createDirectories(target.parent)
            val sourceBytes = Files.readAllBytes(file.source)
            val sourceHash = sha256(sourceBytes)
            val old = previous[file.target]
            val original = old?.original ?: if (Files.isRegularFile(target)) {
                Base64.getEncoder().encodeToString(Files.readAllBytes(target))
            } else null
            val targetHash = if (Files.isRegularFile(target)) sha256(Files.readAllBytes(target)) else null
            if (targetHash != sourceHash) {
                if (old != null && targetHash != null && targetHash != old.appliedHash) {
                    Log.warn("Authored file ${file.target} was changed outside Jarlet; replacing it from ${file.owner}")
                }
                Files.write(target, sourceBytes)
                Log.info("Applied authored file ${file.target} (${file.owner})")
            }
            next[file.target] = AuthoredFileState(file.target, file.owner, sourceHash, sourceHash, original)
        }
        for ((targetName, old) in previous) {
            if (componentNames != null && old.owner !in componentNames) continue
            if (targetName in next) continue
            val target = safeTarget(targetRoot, targetName)
            val currentHash = if (Files.isRegularFile(target)) sha256(Files.readAllBytes(target)) else null
            if (currentHash != old.appliedHash) {
                Log.warn("Removed authored file $targetName was changed outside Jarlet; preserving it")
                continue
            }
            if (old.original == null) Files.deleteIfExists(target)
            else Files.write(target, Base64.getDecoder().decode(old.original))
            Log.info("Restored removed authored file $targetName")
            next.remove(targetName)
        }
        if (next.isEmpty()) Files.deleteIfExists(stateFile)
        else writeAuthoredState(stateFile, next.values.sortedBy { it.target })
    }

    private fun readAuthoredState(path: Path): List<AuthoredFileState> = try {
        if (Files.isRegularFile(path)) Json.decodeFromString(Files.readString(path)) else emptyList()
    } catch (_: Exception) { emptyList() }

    private fun writeAuthoredState(path: Path, values: List<AuthoredFileState>) {
        Files.createDirectories(path.parent)
        Files.writeString(path, Json { prettyPrint = true }.encodeToString(values))
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun readManifest(path: Path, expectedName: String): ComponentManifest {
        if (!Files.isRegularFile(path)) throw JarletServiceException.NotFound("Component manifest does not exist: $path")
        val root = Toml.parse(path)
        if (root.hasErrors()) throw JarletServiceException.InvalidInput("Could not parse component $expectedName: ${root.errors().joinToString()}")
        val component = root.getTable("component")
        val name = component?.getString("name") ?: expectedName
        if (name != expectedName) throw JarletServiceException.InvalidInput("Component manifest name '$name' does not match key '$expectedName'")
        val description = component?.getString("description")
        val dependsArray = component?.getArray("depends")
        val depends: List<String> = if (dependsArray == null) emptyList() else buildList {
            for (index in 0 until dependsArray.size()) add(dependsArray.get(index) as String)
        }
        val priority = component?.getLong("priority")?.toInt() ?: 0
        val pluginsArray = root.getArray("plugins")
        val plugins: List<JarletToml.Plugin> = if (pluginsArray == null) emptyList() else buildList {
            for (index in 0 until pluginsArray.size()) {
                val table = pluginsArray.getTable(index)
                val policyTable = table.getTable("policy")
                JarletToml.Plugin(
                    source = table.getString("source") ?: throw JarletServiceException.InvalidInput("$path plugin is missing source"),
                    id = table.getString("id") ?: throw JarletServiceException.InvalidInput("$path plugin is missing id"),
                    policy = if (policyTable == null) JarletToml.Policy()
                    else JarletToml.Policy(policyTable.getString("pin"), policyTable.getString("track"), policyTable.getString("channel")),
                ).also { add(it) }
            }
        }
        return ComponentManifest(name, description, depends, priority, plugins, readConfig(root), readFiles(root), readReloads(root))
    }

    private fun readComponentManifests(sourceRoot: Path, template: JarletToml): Map<String, ComponentManifest> =
        template.components.mapValues { (name, ref) ->
            val directory = sourceRoot.resolve(ref.path).normalize()
            if (!directory.startsWith(sourceRoot) || !Files.isDirectory(directory)) {
                throw JarletServiceException.NotFound("Component '$name' does not exist at $directory")
            }
            readManifest(directory.resolve("component.toml"), name)
        }

    private fun readFiles(root: org.tomlj.TomlParseResult): List<JarletToml.FileDeclaration> = buildList {
        val files = root.getArray("files") ?: return@buildList
        for (index in 0 until files.size()) {
            val table = files.getTable(index)
            add(
                JarletToml.FileDeclaration(
                    source = table.getString("source") ?: throw JarletServiceException.InvalidInput("component.toml [[files]] entry is missing source"),
                    target = table.getString("target") ?: throw JarletServiceException.InvalidInput("component.toml [[files]] entry is missing target"),
                ),
            )
        }
    }

    private fun readReloads(root: org.tomlj.TomlParseResult): List<JarletToml.ReloadDeclaration> = buildList {
        val reloads = root.getArray("reload") ?: return@buildList
        for (index in 0 until reloads.size()) {
            val table = reloads.getTable(index)
            add(
                JarletToml.ReloadDeclaration(
                    plugin = table.getString("plugin") ?: throw JarletServiceException.InvalidInput("component.toml [[reload]] entry is missing plugin"),
                    command = table.getString("command") ?: throw JarletServiceException.InvalidInput("component.toml [[reload]] entry is missing command"),
                ),
            )
        }
    }

    private fun Path.resolveSource(relative: String): Path {
        if (relative.startsWith("/") || relative.contains("\\")) {
            throw JarletServiceException.InvalidInput("Authored file source must be a relative path: $relative")
        }
        val resolved = resolve(relative).normalize()
        if (!resolved.startsWith(normalize())) {
            throw JarletServiceException.InvalidInput("Authored file source escapes its manifest directory: $relative")
        }
        return resolved
    }

    private fun expandAuthoredFile(source: Path, target: String, owner: String): List<ResolvedAuthoredFile> {
        if (Files.isRegularFile(source)) return listOf(ResolvedAuthoredFile(source, target, owner))
        if (!Files.isDirectory(source)) {
            throw JarletServiceException.NotFound("Authored file source does not exist: $source")
        }
        return Files.walk(source).use { paths ->
            paths.filter { Files.isRegularFile(it) }
                .map { path ->
                    val relative = source.relativize(path).toString().replace('\\', '/')
                    val directoryTarget = target.trimEnd('/')
                    ResolvedAuthoredFile(path, "$directoryTarget/$relative", owner)
                }
                .toList()
        }
    }

    private fun safeTarget(root: Path, relative: String): Path {
        if (relative.startsWith("/") || relative.contains("\\")) {
            throw JarletServiceException.InvalidInput("Authored file target must be a relative path: $relative")
        }
        val resolved = root.resolve(relative).normalize()
        if (!resolved.startsWith(root.normalize())) {
            throw JarletServiceException.InvalidInput("Authored file target escapes the instance: $relative")
        }
        return resolved
    }

    private fun readConfig(root: org.tomlj.TomlParseResult): Map<String, Map<String, Any?>> = buildMap {
        val table = root.getTable("config") ?: return@buildMap
        for (file in table.keySet()) {
            val fileTable = table.get(listOf(file)) as? TomlTable ?: continue
            put(file, fileTable.keySet().associateWith { key -> value(fileTable.get(key)) })
        }
    }

    private fun value(value: Any?): Any? = when (value) {
        is TomlTable -> value.keySet().associateWith { key -> value(value.get(key)) }
        is org.tomlj.TomlArray -> (0 until value.size()).map { value(value.get(it)) }
        else -> value
    }

    private fun topologicalOrder(refs: Map<String, JarletToml.ComponentRef>, manifests: Map<String, ComponentManifest>): List<String> {
        val result = mutableListOf<String>()
        val visiting = mutableSetOf<String>()
        val visited = mutableSetOf<String>()
        fun visit(name: String) {
            if (!refs.getValue(name).enabled) return
            if (name in visiting) throw JarletServiceException.InvalidInput("Circular component dependency involving '$name'")
            if (!visited.add(name)) return
            visiting += name
            for (dependency in manifests.getValue(name).depends) {
                if (refs[dependency] == null) throw JarletServiceException.NotFound("Component '$name' depends on missing component '$dependency'")
                if (!refs.getValue(dependency).enabled) throw JarletServiceException.InvalidInput("Component '$name' depends on disabled component '$dependency'")
                visit(dependency)
            }
            visiting -= name
            result += name
        }
        refs.keys.sorted().forEach(::visit)
        return result
    }

    private fun dependencyClosure(name: String, manifests: Map<String, ComponentManifest>): Set<String> {
        val result = linkedSetOf<String>()
        fun visit(current: String) {
            if (!result.add(current)) return
            manifests.getValue(current).depends.forEach(::visit)
        }
        visit(name)
        return result
    }

    private fun mergePlugins(base: List<JarletToml.Plugin>, components: List<ComponentManifest>): List<JarletToml.Plugin> {
        val result = base.toMutableList()
        for (component in components) for (plugin in component.plugins) {
            val existing = result.firstOrNull { it.id.equals(plugin.id, true) }
            if (existing == null) result += plugin
            else if (existing != plugin) throw JarletServiceException.InvalidInput("Conflicting plugin declaration for '${plugin.id}'")
        }
        return result
    }

    private fun mergeReloads(base: List<JarletToml.ReloadDeclaration>, components: List<ComponentManifest>): List<JarletToml.ReloadDeclaration> {
        val result = base.toMutableList()
        for (component in components) for (reload in component.reloads) {
            val existing = result.firstOrNull { it.plugin.equals(reload.plugin, true) }
            if (existing == null) result += reload
            else if (existing.command != reload.command) {
                throw JarletServiceException.InvalidInput("Conflicting reload command for '${reload.plugin}'")
            }
        }
        return result
    }

    private fun mergeConfig(base: Map<String, Map<String, Any?>>, components: List<ComponentManifest>): Map<String, Map<String, Any?>> {
        val values = mutableMapOf<String, MutableMap<String, Any?>>()
        val priorities = mutableMapOf<String, Int>()
        fun apply(config: Map<String, Map<String, Any?>>, priority: Int, owner: String) {
            for ((file, declaration) in config) {
                val target = values.getOrPut(file) { mutableMapOf() }
                flatten(declaration).forEach { (path, value) ->
                    val key = "$file:$path"
                    val previous = priorities[key]
                    if (previous != null && previous == priority && get(target, path) != value) {
                        throw JarletServiceException.InvalidInput("Conflicting configuration value for $key")
                    }
                    if (previous == null || priority >= previous) {
                        set(target, path, value)
                        priorities[key] = priority
                    }
                }
            }
        }
        apply(base, -1, "template")
        components.forEach { apply(it.config, it.priority, it.name) }
        return values.mapValues { it.value }
    }

    private fun flatten(map: Map<String, Any?>, prefix: String = ""): Map<String, Any?> = buildMap {
        map.forEach { (key, value) ->
            val path = if (prefix.isEmpty()) key else "$prefix.$key"
            if (value is Map<*, *>) {
                @Suppress("UNCHECKED_CAST")
                putAll(flatten(value as Map<String, Any?>, path))
            } else put(path, value)
        }
    }

    private fun get(map: Map<String, Any?>, path: String): Any? {
        var value: Any? = map
        for (part in path.split('.')) value = (value as? Map<*, *>)?.get(part)
        return value
    }

    private fun set(map: MutableMap<String, Any?>, path: String, value: Any?) {
        val parts = path.split('.'); var current = map
        parts.dropLast(1).forEach { part ->
            val next = current[part] as? MutableMap<String, Any?> ?: mutableMapOf<String, Any?>().also { current[part] = it }
            current = next
        }
        current[parts.last()] = value
    }
}
