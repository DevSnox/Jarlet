package me.devsnox.jarlet.plugin

import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import me.devsnox.jarlet.config.JarletHome
import me.devsnox.jarlet.config.PluginStateStore
import me.devsnox.jarlet.server.ServerLayout

class ManualPluginImporterTest {
    @Test
    fun `imports matching Spiget jar into global cache and records state`() {
        withFixture { instance, globalHome, layout ->
            writeSpigetMetadata(instance, "4510", "LightAPI | Dynamic lighting API")
            val intakeJar = globalHome.resolve("import/plugins/LightAPI.jar")
            writePluginJar(intakeJar, "LightAPI", "5.3.0")

            assertTrue(ManualPluginImporter.tryImportSpiget(instance, layout.pluginCacheDir, "4510"))

            val imported = PluginCacheDirectory.forPlugin(layout.pluginCacheDir, "spiget", "4510")
                .resolve("LightAPI.jar")
            assertTrue(Files.isRegularFile(imported))
            val state = PluginStateStore.read(instance, "spiget", "4510")
            assertNotNull(state)
            assertTrue(state.displayName == "LightAPI")
            assertTrue(state.versionName == "5.3.0")
            assertTrue(state.file == "LightAPI.jar")
        }
    }

    @Test
    fun `does not import a jar with a different plugin name`() {
        withFixture { instance, globalHome, layout ->
            writeSpigetMetadata(instance, "4510", "LightAPI")
            writePluginJar(globalHome.resolve("import/plugins/Other.jar"), "Other", "1.0.0")

            assertFalse(ManualPluginImporter.tryImportSpiget(instance, layout.pluginCacheDir, "4510"))
            assertTrue(PluginStateStore.read(instance, "spiget", "4510") == null)
        }
    }

    @Test
    fun `does not import when multiple jars match`() {
        withFixture { instance, globalHome, layout ->
            writeSpigetMetadata(instance, "4510", "LightAPI")
            writePluginJar(globalHome.resolve("import/plugins/LightAPI-one.jar"), "LightAPI", "5.3.0")
            writePluginJar(globalHome.resolve("import/plugins/LightAPI-two.jar"), "LightAPI", "5.3.0")

            assertFalse(ManualPluginImporter.tryImportSpiget(instance, layout.pluginCacheDir, "4510"))
            assertTrue(PluginStateStore.read(instance, "spiget", "4510") == null)
        }
    }

    private fun withFixture(block: (Path, Path, ServerLayout) -> Unit) {
        val instance = Files.createTempDirectory("jarlet-import-instance-")
        val globalHome = Files.createTempDirectory("jarlet-import-home-")
        val previousHome = System.getProperty(JarletHome.HOME_PROPERTY)
        System.setProperty(JarletHome.HOME_PROPERTY, globalHome.toString())
        try {
            val layout = ServerLayout.forInstance(instance)
            layout.ensure()
            block(instance, globalHome, layout)
        } finally {
            if (previousHome == null) System.clearProperty(JarletHome.HOME_PROPERTY)
            else System.setProperty(JarletHome.HOME_PROPERTY, previousHome)
            instance.toFile().deleteRecursively()
            globalHome.toFile().deleteRecursively()
        }
    }

    private fun writeSpigetMetadata(instance: Path, id: String, name: String) {
        val file = ServerLayout.forInstance(instance).stateDir.resolve("spiget-resources.json")
        Files.writeString(file, "{\"names\":{\"$id\":\"$name\"}}")
    }

    private fun writePluginJar(path: Path, name: String, version: String) {
        Files.createDirectories(path.parent)
        ZipOutputStream(Files.newOutputStream(path)).use { zip ->
            zip.putNextEntry(ZipEntry("plugin.yml"))
            zip.write("name: $name\nversion: $version\nmain: test.Main\n".toByteArray())
            zip.closeEntry()
        }
    }
}
