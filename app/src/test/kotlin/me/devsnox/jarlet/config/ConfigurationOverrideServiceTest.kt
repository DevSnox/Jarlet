package me.devsnox.jarlet.config

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConfigurationOverrideServiceTest {
    private lateinit var instance: Path

    @BeforeTest
    fun setUp() {
        instance = Files.createTempDirectory("jarlet-config-test-")
    }

    @AfterTest
    fun tearDown() {
        instance.toFile().deleteRecursively()
    }

    @Test
    fun `applies only declared properties and is idempotent`() {
        val file = instance.resolve("config/server.properties")
        Files.createDirectories(file.parent)
        Files.writeString(file, "motd=Old\nmax-players=10\ndifficulty=hard\n")
        val toml = configToml(mapOf("config/server.properties" to mapOf("motd" to "Lemon SkyBlock", "max-players" to 50)))

        val first = ConfigurationOverrideService.reconcile(instance, toml)
        val bytesAfterFirst = Files.readAllBytes(file)
        val second = ConfigurationOverrideService.reconcile(instance, toml)

        assertTrue(first.single().applied)
        assertTrue(second.single().skipped)
        assertTrue(Files.readAllBytes(file).contentEquals(bytesAfterFirst))
        assertTrue(Files.readString(file).contains("motd=Lemon SkyBlock"))
        assertTrue(Files.readString(file).contains("max-players=50"))
        assertTrue(Files.readString(file).contains("difficulty=hard"))
        assertTrue(Files.isRegularFile(instance.resolve(".jarlet/state/config-overrides.json")))
    }

    @Test
    fun `supports nested yaml values and lists`() {
        val file = instance.resolve("plugins/Essentials/config.yml")
        Files.createDirectories(file.parent)
        Files.writeString(file, "economy:\n  starting-balance: 25\n  ranks: [default]\nuntouched: true\n")
        val toml = configToml(
            mapOf(
                "plugins/Essentials/config.yml" to mapOf(
                    "economy" to mapOf("starting-balance" to 100, "ranks" to listOf("default", "vip")),
                ),
            ),
        )

        ConfigurationOverrideService.reconcile(instance, toml)
        val output = Files.readString(file)
        assertTrue(output.contains("starting-balance: 100"))
        assertTrue(output.contains("default"))
        assertTrue(output.contains("vip"))
        assertTrue(output.contains("untouched: true"))
    }

    @Test
    fun `adds missing nested yaml keys and preserves comments`() {
        val file = instance.resolve("plugins/AuraSkills/config.yml")
        Files.createDirectories(file.parent)
        Files.writeString(
            file,
            """
                # Keep this comment
                skills:
                  # Keep this nested comment
                  existing: true
            """.trimIndent() + "\n",
        )

        ConfigurationOverrideService.reconcile(
            instance,
            configToml(
                mapOf(
                    "plugins/AuraSkills/config.yml" to mapOf(
                        "skills" to mapOf("foraging/special" to false),
                    ),
                ),
            ),
        )

        val output = Files.readString(file)
        assertTrue(output.contains("Keep this comment"), output)
        assertTrue(output.contains("Keep this nested comment"), output)
        assertTrue(output.contains("existing: true"), output)
        assertTrue(output.contains("foraging/special: false"), output)
    }

    @Test
    fun `removing a nested override restores or deletes only managed values`() {
        val file = instance.resolve("config/server.yml")
        Files.createDirectories(file.parent)
        Files.writeString(
            file,
            """
                skills:
                  existing: true
                  original: 1
            """.trimIndent() + "\n",
        )
        val active = configToml(
            mapOf(
                "config/server.yml" to mapOf(
                    "skills" to mapOf("original" to 2, "created" to false),
                ),
            ),
        )

        ConfigurationOverrideService.reconcile(instance, active)
        ConfigurationOverrideService.reconcile(instance, configToml(emptyMap()))

        val output = Files.readString(file)
        assertTrue(output.contains("existing: true"), output)
        assertTrue(output.contains("original: 1"), output)
        assertTrue(!output.contains("created:"), output)
    }

    @Test
    fun `preserves yaml comments while applying overrides`() {
        val file = instance.resolve("config/server.yml")
        Files.createDirectories(file.parent)
        Files.writeString(
            file,
            """
                # Keep this header comment
                economy:
                  # Keep this nested comment
                  starting-balance: 25 # Keep this inline comment
                untouched: true
            """.trimIndent() + "\n",
        )
        val toml = configToml(mapOf("config/server.yml" to mapOf("economy" to mapOf("starting-balance" to 100))))

        ConfigurationOverrideService.reconcile(instance, toml)
        val output = Files.readString(file)

        assertTrue(output.contains("Keep this header comment"), output)
        assertTrue(output.contains("Keep this nested comment"), output)
        assertTrue(output.contains("Keep this inline comment"), output)
        assertTrue(output.contains("starting-balance: 100"), output)
        assertTrue(output.contains("untouched: true"), output)
    }

    @Test
    fun `returns yaml comments with inspected configuration keys`() {
        val file = instance.resolve("config/server.yml")
        Files.createDirectories(file.parent)
        Files.writeString(
            file,
            """
                # Whether the server UUID cache should be used.
                # This enables username-based commands.
                use-server-uuid-cache: false # Keep the cache disabled
                untouched: true
            """.trimIndent() + "\n",
        )

        val inspected = ConfigurationOverrideService.readForInspectionWithDocumentation(file)
        val key = inspected.getValue("use-server-uuid-cache")

        assertEquals(false, key.value)
        assertTrue(key.documentation!!.contains("Whether the server UUID cache should be used."))
        assertTrue(key.documentation.contains("This enables username-based commands."))
        assertTrue(key.documentation.contains("Keep the cache disabled"))
    }

    @Test
    fun `uses explicit template configuration when instance file is missing`() {
        val template = Files.createTempDirectory("jarlet-template-")
        try {
            val source = template.resolve("config/server.properties")
            Files.createDirectories(source.parent)
            Files.writeString(source, "motd=Template\nview-distance=10\n")
            val toml = configToml(mapOf("config/server.properties" to mapOf("motd" to "Lemon")))

            val result = ConfigurationOverrideService.reconcile(instance, toml, template)

            assertTrue(result.single().applied)
            assertEquals("motd=Lemon\nview-distance=10\n", Files.readString(instance.resolve("config/server.properties")))
        } finally {
            template.toFile().deleteRecursively()
        }
    }

    @Test
    fun `warns and skips when no configuration source exists`() {
        val toml = configToml(mapOf("config/server.properties" to mapOf("motd" to "Lemon")))

        val result = ConfigurationOverrideService.reconcile(instance, toml)

        assertTrue(result.single().skipped)
        assertFalse(result.single().applied)
        assertTrue(result.single().warning!!.contains("No configuration source"))
    }

    @Test
    fun `preserves an administrator change to a managed value`() {
        val file = instance.resolve("config/server.properties")
        Files.createDirectories(file.parent)
        Files.writeString(file, "motd=Original\n")
        val toml = configToml(mapOf("config/server.properties" to mapOf("motd" to "Jarlet")))

        ConfigurationOverrideService.reconcile(instance, toml)
        Files.writeString(file, "motd=Administrator\n")
        val result = ConfigurationOverrideService.reconcile(instance, toml)

        assertFalse(result.single().applied)
        assertTrue(result.single().warning!!.contains("changed outside Jarlet"))
        assertEquals("motd=Administrator\n", Files.readString(file))
    }

    @Test
    fun `does not rewrite when only unrelated file content changes`() {
        val file = instance.resolve("config/server.properties")
        Files.createDirectories(file.parent)
        Files.writeString(file, "motd=Original\nunchanged=true\n")
        val toml = configToml(mapOf("config/server.properties" to mapOf("motd" to "Jarlet")))

        ConfigurationOverrideService.reconcile(instance, toml)
        Files.writeString(file, "# administrator comment\nmotd=Jarlet\nunchanged=false\n")
        val before = Files.readAllBytes(file)
        val result = ConfigurationOverrideService.reconcile(instance, toml)

        assertTrue(result.single().skipped)
        assertTrue(Files.readAllBytes(file).contentEquals(before))
    }

    @Test
    fun `removing an override restores its original value`() {
        val file = instance.resolve("config/server.properties")
        Files.createDirectories(file.parent)
        Files.writeString(file, "motd=Original\n")
        val active = configToml(mapOf("config/server.properties" to mapOf("motd" to "Jarlet")))

        ConfigurationOverrideService.reconcile(instance, active)
        val result = ConfigurationOverrideService.reconcile(instance, configToml(emptyMap()))

        assertTrue(result.single().applied)
        assertEquals("motd=Original\n", Files.readString(file))
        assertFalse(Files.exists(instance.resolve(".jarlet/state/config-overrides.json")))
    }

    @Test
    fun `removing an override preserves an administrator change`() {
        val file = instance.resolve("config/server.properties")
        Files.createDirectories(file.parent)
        Files.writeString(file, "motd=Original\n")
        val active = configToml(mapOf("config/server.properties" to mapOf("motd" to "Jarlet")))

        ConfigurationOverrideService.reconcile(instance, active)
        Files.writeString(file, "motd=Administrator\n")
        val result = ConfigurationOverrideService.reconcile(instance, configToml(emptyMap()))

        assertFalse(result.single().applied)
        assertTrue(result.single().warning!!.contains("changed outside Jarlet"))
        assertEquals("motd=Administrator\n", Files.readString(file))
    }

    @Test
    fun `reads configuration override tables from jarlet toml`() {
        val manifest = instance.resolve("jarlet.toml")
        Files.writeString(
            manifest,
            """
            [template]
            name = "config-test"
            [server.package]
            name = "paper"
            version = "1.21.1"
            [server.runtime]
            memory = "2G"
            port = 25565
            online_mode = true
            [config."config/server.properties"]
            motd = "Lemon"
            max-players = 50
            [config."plugins/Essentials/config.yml"]
            economy = { starting-balance = 100, ranks = ["default", "vip"] }
            """.trimIndent(),
        )

        val config = JarletToml.read(manifest).config

        assertEquals("Lemon", config["config/server.properties"]?.get("motd"))
        assertEquals(50L, config["config/server.properties"]?.get("max-players"))
        assertEquals(100L, (config["plugins/Essentials/config.yml"]?.get("economy") as Map<*, *>) ["starting-balance"])
    }

    private fun configToml(config: Map<String, Map<String, Any?>>) = JarletToml(
        template = JarletToml.Template("config-test"),
        server = JarletToml.Server(
            packageInfo = JarletToml.ServerPackage("paper", "1.21.1"),
            runtime = JarletToml.ServerRuntime("2G", 25565, true),
        ),
        config = config,
    )
}
