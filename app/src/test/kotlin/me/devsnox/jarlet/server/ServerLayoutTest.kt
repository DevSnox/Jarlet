package me.devsnox.jarlet.server

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ServerLayoutTest {
    @Test
    fun `default Jarlet layout separates runtime packages and state`() {
        val instance = Files.createTempDirectory("jarlet-layout-test-")
        try {
            val layout = ServerLayout.forInstance(instance)
            layout.ensure()

            assertEquals(instance.resolve(".jarlet/packages/server.jar"), layout.serverJar)
            assertEquals(instance.resolve(".jarlet/runtime"), layout.runtimeDir)
            assertEquals(instance.resolve(".jarlet/cache/plugins"), layout.pluginCacheDir)
            assertEquals(instance.resolve(".jarlet/packages/plugins"), layout.packagePluginsDir)
            assertTrue(layout.pluginCacheDir != layout.packagePluginsDir)
            assertEquals(instance.resolve(".jarlet/state/server.pid"), layout.pidFile)
            assertTrue(Files.isSymbolicLink(instance.resolve("logs")))
            assertTrue(Files.isSymbolicLink(instance.resolve("data/ops.json")))

            val command = layout.startupCommand("2G", "paper", listOf("nogui"))
            assertTrue(command.contains(layout.serverJar.toAbsolutePath().toString()))
            assertTrue(command.contains(layout.configDir.resolve("server.properties").toAbsolutePath().toString()))
            assertTrue(command.contains(layout.packagePluginsDir.toAbsolutePath().toString()))
            assertTrue(command.contains("nogui"))
        } finally {
            instance.toFile().deleteRecursively()
        }
    }
}
