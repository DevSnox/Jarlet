package me.devsnox.jarlet.plugin

import java.nio.file.Path

/** Resolves collision-safe directories inside Jarlet's shared plugin cache. */
object PluginCacheDirectory {
    fun forPlugin(cacheRoot: Path, source: String, id: String): Path =
        cacheRoot.resolve(segment(source)).resolve(segment(id))

    private fun segment(value: String): String =
        value.replace(Regex("[^A-Za-z0-9._-]"), "_")
}
