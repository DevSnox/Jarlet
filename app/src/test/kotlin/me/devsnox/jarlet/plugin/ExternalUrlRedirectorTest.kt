package me.devsnox.jarlet.plugin

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import me.devsnox.jarlet.config.InstalledVersion
import me.devsnox.jarlet.config.JarletHome
import me.devsnox.jarlet.config.PluginStateStore
import me.devsnox.jarlet.server.ServerLayout

class ExternalUrlRedirectorTest {
    @Test
    fun `mirrors redirected package into declared source identity`() {
        val instance = Files.createTempDirectory("jarlet-redirect-instance-")
        val globalHome = Files.createTempDirectory("jarlet-redirect-home-")
        val previousHome = System.getProperty(JarletHome.HOME_PROPERTY)
        System.setProperty(JarletHome.HOME_PROPERTY, globalHome.toString())
        try {
            val layout = ServerLayout.forInstance(instance)
            layout.ensure()
            val target = PluginCacheDirectory.forPlugin(layout.pluginCacheDir, "github", "dmulloy2/ProtocolLib")
            Files.createDirectories(target)
            Files.writeString(target.resolve("ProtocolLib.jar"), "verified artifact")
            PluginStateStore.write(
                instance,
                InstalledVersion(
                    source = "github",
                    id = "dmulloy2/ProtocolLib",
                    versionName = "5.4.0",
                    file = "ProtocolLib.jar",
                    displayName = "ProtocolLib",
                ),
            )

            ExternalUrlRedirector.mirrorRedirectedPackage(
                redirect = ExternalUrlRedirector.Redirect(
                    source = "github",
                    id = "dmulloy2/ProtocolLib",
                    policy = me.devsnox.jarlet.config.JarletToml.Policy(pin = "5.4.0"),
                ),
                declaringSource = "hangar",
                declaringId = "protocollib",
                serverDir = instance,
                pluginsDir = layout.pluginCacheDir,
            )

            val alias = PluginCacheDirectory.forPlugin(layout.pluginCacheDir, "hangar", "protocollib")
                .resolve("ProtocolLib.jar")
            assertTrue(Files.isRegularFile(alias))
            assertEquals("hangar", PluginStateStore.read(instance, "hangar", "protocollib")?.source)
            assertEquals("protocollib", PluginStateStore.read(instance, "hangar", "protocollib")?.id)
            assertEquals("ProtocolLib.jar", PluginStateStore.read(instance, "hangar", "protocollib")?.file)
        } finally {
            if (previousHome == null) System.clearProperty(JarletHome.HOME_PROPERTY)
            else System.setProperty(JarletHome.HOME_PROPERTY, previousHome)
            instance.toFile().deleteRecursively()
            globalHome.toFile().deleteRecursively()
        }
    }
}
