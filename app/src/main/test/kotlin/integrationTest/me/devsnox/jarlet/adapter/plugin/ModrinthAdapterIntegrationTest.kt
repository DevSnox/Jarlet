package me.devsnox.jarlet.adapter.plugin

import me.devsnox.jarlet.config.JarletToml
import java.nio.file.Files
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Live Modrinth smoke test. It is deliberately under the separate
 * integrationTest source set and never runs as part of the normal test task.
 */
class ModrinthAdapterIntegrationTest {
    @Test
    fun `downloads a Paper-compatible Modrinth version and verifies its hash`() {
        val serverDir = Files.createTempDirectory("jarlet-modrinth-it-server-")
        val pluginsDir = Files.createTempDirectory("jarlet-modrinth-it-plugins-")
        try {
            ModrinthAdapter.process(
                serverDir = serverDir,
                pluginsDir = pluginsDir,
                id = "TcGxLk2t",
                policy = JarletToml.Policy(pin = "qogyjKFj"),
                trustRequested = false,
            )
            assertTrue(Files.list(pluginsDir).use { paths -> paths.anyMatch { Files.size(it) > 0 } })
        } finally {
            serverDir.deleteRecursively()
            pluginsDir.deleteRecursively()
        }
    }
}

private fun java.nio.file.Path.deleteRecursively() {
    if (!exists()) return
    Files.walk(this).use { paths ->
        paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
    }
}
