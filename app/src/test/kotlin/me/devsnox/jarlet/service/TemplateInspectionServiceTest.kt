package me.devsnox.jarlet.service

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import me.devsnox.jarlet.config.JarletToml
import me.devsnox.jarlet.config.write

class TemplateInspectionServiceTest {
    private lateinit var root: Path

    @AfterTest
    fun tearDown() {
        if (::root.isInitialized) root.toFile().deleteRecursively()
    }

    @Test
    fun `lists declared and existing configs from enabled components`() {
        root = Files.createTempDirectory("jarlet-inspection-")
        val component = Files.createDirectories(root.resolve("components/economy"))
        Files.writeString(
            component.resolve("component.toml"),
            """
                [config."plugins/Economy/config.yml"]
                starting-balance = 100
            """.trimIndent(),
        )
        Files.createDirectories(root.resolve("config"))
        Files.writeString(root.resolve("config/server.properties"), "motd=Test\n")
        baseToml(mapOf("economy" to JarletToml.ComponentRef("components/economy"))).write(root.resolve("jarlet.toml"))

        val configs = TemplateInspectionService.listTemplateConfigs(root)

        assertEquals(listOf("config/server.properties", "plugins/Economy/config.yml"), configs.map { it.path })
        assertTrue(configs.single { it.path == "plugins/Economy/config.yml" }.sources.contains("declaration"))
    }

    @Test
    fun `inspects nested config keys and types`() {
        root = Files.createTempDirectory("jarlet-inspection-")
        Files.createDirectories(root.resolve("plugins/Economy"))
        Files.writeString(
            root.resolve("plugins/Economy/config.yml"),
            """
                economy:
                  starting-balance: 100
                  enabled: true
                  ranks: [default, vip]
            """.trimIndent(),
        )
        baseToml().write(root.resolve("jarlet.toml"))

        val keys = TemplateInspectionService.inspectConfig(root, "plugins/Economy/config.yml")

        assertEquals("integer", keys.single { it.path == "economy.starting-balance" }.type)
        assertEquals("boolean", keys.single { it.path == "economy.enabled" }.type)
        assertEquals("list", keys.single { it.path == "economy.ranks" }.type)
    }

    private fun baseToml(components: Map<String, JarletToml.ComponentRef> = emptyMap()) = JarletToml(
        template = JarletToml.Template("inspection"),
        server = JarletToml.Server(
            packageInfo = JarletToml.ServerPackage("paper", "1.21.1"),
            runtime = JarletToml.ServerRuntime("2G", 25565, true),
        ),
        components = components,
    )
}
