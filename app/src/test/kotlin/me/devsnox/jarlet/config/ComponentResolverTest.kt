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
    fun `scoped component resolution excludes unrelated package declarations`() {
        root = Files.createTempDirectory("jarlet-components-")
        writeComponent("basics", """
            [[plugins]]
            source = "github"
            id = "owner/basics"
        """.trimIndent())
        writeComponent("seasonal", """
            [[plugins]]
            source = "github"
            id = "owner/seasonal"
        """.trimIndent())

        val template = baseTemplate(
            mapOf(
                "basics" to JarletToml.ComponentRef("components/basics"),
                "seasonal" to JarletToml.ComponentRef("components/seasonal"),
            ),
        )

        val scoped = ComponentResolver.resolveComponent(root.resolve("jarlet.toml"), template, "seasonal")

        assertEquals(listOf("owner/seasonal"), scoped.toml.plugins.map { it.id })
        assertEquals(2, ComponentResolver.resolve(root.resolve("jarlet.toml"), template).plugins.size)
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

    @Test
    fun `materializes complete files from template and enabled components`() {
        root = Files.createTempDirectory("jarlet-components-")
        Files.writeString(root.resolve("jarlet.toml"), "")
        Files.createDirectories(root.resolve("config"))
        Files.writeString(root.resolve("config/server.properties"), "motd=Template\n")
        writeComponent("christmas", """
            [[files]]
            source = "config/motd.txt"
            target = "config/motd.txt"
        """.trimIndent())
        Files.createDirectories(root.resolve("components/christmas/config"))
        Files.writeString(root.resolve("components/christmas/config/motd.txt"), "Christmas\n")

        val target = Files.createTempDirectory("jarlet-instance-")
        try {
            ComponentResolver.materializeAuthoredFiles(
                root.resolve("jarlet.toml"),
                target,
                baseTemplate(mapOf("christmas" to JarletToml.ComponentRef("components/christmas"))).copy(
                    files = listOf(JarletToml.FileDeclaration("config/server.properties", "config/server.properties")),
                ),
            )

            assertEquals("motd=Template\n", Files.readString(target.resolve("config/server.properties")))
            assertEquals("Christmas\n", Files.readString(target.resolve("config/motd.txt")))
        } finally {
            target.toFile().deleteRecursively()
        }
    }

    @Test
    fun `materializes authored directory trees for datapacks`() {
        root = Files.createTempDirectory("jarlet-components-")
        Files.writeString(root.resolve("jarlet.toml"), "")
        writeComponent("christmas", """
            [[files]]
            source = "datapacks/christmas"
            target = "world/datapacks/christmas"
        """.trimIndent())
        val source = Files.createDirectories(root.resolve("components/christmas/datapacks/christmas/data/example/functions"))
        Files.writeString(root.resolve("components/christmas/datapacks/christmas/pack.mcmeta"), "meta")
        Files.writeString(source.resolve("start.mcfunction"), "say Merry Christmas")

        val target = Files.createTempDirectory("jarlet-instance-")
        try {
            ComponentResolver.materializeAuthoredFiles(
                root.resolve("jarlet.toml"),
                target,
                baseTemplate(mapOf("christmas" to JarletToml.ComponentRef("components/christmas"))),
            )

            assertEquals("meta", Files.readString(target.resolve("world/datapacks/christmas/pack.mcmeta")))
            assertEquals(
                "say Merry Christmas",
                Files.readString(target.resolve("world/datapacks/christmas/data/example/functions/start.mcfunction")),
            )
        } finally {
            target.toFile().deleteRecursively()
        }
    }

    @Test
    fun `removes a declared plugin block from a component manifest`() {
        root = Files.createTempDirectory("jarlet-components-")
        val component = Files.createDirectories(root.resolve("components/basics"))
        val manifest = component.resolve("component.toml")
        Files.writeString(manifest, """
            [component]

            [[plugins]]
            source = "spiget"
            id = "48247"
            policy = { track = "channel", channel = "Release" }

            [[plugins]]
            source = "hangar"
            id = "other"
        """.trimIndent())

        ComponentResolver.removePlugin(manifest, "spiget", "48247")

        val remaining = Files.readString(manifest)
        kotlin.test.assertFalse(remaining.contains("48247"))
        kotlin.test.assertTrue(remaining.contains("id = \"other\""))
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
