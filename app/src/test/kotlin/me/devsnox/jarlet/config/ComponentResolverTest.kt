package me.devsnox.jarlet.config

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import me.devsnox.jarlet.service.JarletServiceException

class ComponentResolverTest {
    private lateinit var root: Path

    @AfterTest
    fun tearDown() {
        if (::root.isInitialized) root.toFile().deleteRecursively()
    }

    @Test
    fun `resolves enabled components by dependency and priority`() {
        root = Files.createTempDirectory("jarlet-components-")
        writeComponent("economy", """
            [component]
            [config."config/server.properties"]
            motd = "Economy"
        """.trimIndent())
        writeComponent("christmas", """
            [component]
            depends = ["economy"]
            priority = 1
            [config."config/server.properties"]
            motd = "Christmas"
        """.trimIndent())
        val template = baseTemplate(
            components = mapOf(
                "economy" to JarletToml.ComponentRef("components/economy"),
                "christmas" to JarletToml.ComponentRef("components/christmas"),
            ),
        )

        val resolved = ComponentResolver.resolve(root.resolve("jarlet.toml"), template)

        assertEquals("Christmas", resolved.config["config/server.properties"]?.get("motd"))
    }

    @Test
    fun `disabled component contributes nothing`() {
        root = Files.createTempDirectory("jarlet-components-")
        writeComponent("christmas", """
            [config."config/server.properties"]
            motd = "Christmas"
        """.trimIndent())
        val resolved = ComponentResolver.resolve(
            root.resolve("jarlet.toml"),
            baseTemplate(mapOf("christmas" to JarletToml.ComponentRef("components/christmas", enabled = false))),
        )

        assertEquals(emptyMap(), resolved.config)
    }

    @Test
    fun `rejects disabled dependencies`() {
        root = Files.createTempDirectory("jarlet-components-")
        writeComponent("economy", "[component]")
        writeComponent("shops", """
            [component]
            depends = ["economy"]
        """.trimIndent())

        assertFailsWith<JarletServiceException.InvalidInput> {
            ComponentResolver.resolve(
                root.resolve("jarlet.toml"),
                baseTemplate(
                    mapOf(
                        "economy" to JarletToml.ComponentRef("components/economy", enabled = false),
                        "shops" to JarletToml.ComponentRef("components/shops"),
                    ),
                ),
            )
        }
    }

    private fun writeComponent(name: String, text: String) {
        val directory = Files.createDirectories(root.resolve("components/$name"))
        Files.writeString(directory.resolve("component.toml"), text)
    }

    private fun baseTemplate(components: Map<String, JarletToml.ComponentRef>) = JarletToml(
        template = JarletToml.Template("component-test"),
        server = JarletToml.Server(
            packageInfo = JarletToml.ServerPackage("paper", "1.21.1"),
            runtime = JarletToml.ServerRuntime("2G", 25565, true),
        ),
        components = components,
    )
}
