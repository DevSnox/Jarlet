package me.devsnox.jarlet.config

import java.nio.file.Files
import java.nio.file.Path
import org.tomlj.Toml
import org.tomlj.TomlTable
import me.devsnox.jarlet.Log
import me.devsnox.jarlet.service.JarletServiceException

data class ComponentManifest(
    val name: String,
    val description: String? = null,
    val depends: List<String> = emptyList(),
    val priority: Int = 0,
    val plugins: List<JarletToml.Plugin> = emptyList(),
    val config: Map<String, Map<String, Any?>> = emptyMap(),
)

/** Resolves enabled local components and composes their package/config declarations. */
object ComponentResolver {
    fun resolve(manifestPath: Path, template: JarletToml): JarletToml {
        if (template.components.isEmpty()) return template
        val root = manifestPath.toAbsolutePath().normalize().parent
            ?: throw JarletServiceException.InvalidInput("Could not resolve component root for $manifestPath")
        val manifests = template.components.mapValues { (name, ref) ->
            val directory = root.resolve(ref.path).normalize()
            if (!directory.startsWith(root) || !Files.isDirectory(directory)) {
                throw JarletServiceException.NotFound("Component '$name' does not exist at $directory")
            }
            read(directory.resolve("component.toml"), name)
        }
        val ordered = topologicalOrder(template.components, manifests)
        if (ordered.isNotEmpty()) {
            val label = if (ordered.size == 1) "component" else "components"
            Log.info("Loaded $label: ${ordered.joinToString(", ")}")
        }
        val mergedConfig = mergeConfig(template.config, ordered.map { manifests.getValue(it) })
        val mergedPlugins = mergePlugins(template.plugins, ordered.map { manifests.getValue(it) })
        return template.copy(config = mergedConfig, plugins = mergedPlugins)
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

    private fun read(path: Path, expectedName: String): ComponentManifest {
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
        return ComponentManifest(name, description, depends, priority, plugins, readConfig(root))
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

    private fun mergePlugins(base: List<JarletToml.Plugin>, components: List<ComponentManifest>): List<JarletToml.Plugin> {
        val result = base.toMutableList()
        for (component in components) for (plugin in component.plugins) {
            val existing = result.firstOrNull { it.id.equals(plugin.id, true) }
            if (existing == null) result += plugin
            else if (existing != plugin) throw JarletServiceException.InvalidInput("Conflicting plugin declaration for '${plugin.id}'")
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
