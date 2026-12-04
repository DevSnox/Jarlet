package me.devsnox.jarlet.config

import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CredentialStoreTest {
    private lateinit var instance: java.nio.file.Path

    @BeforeTest
    fun setUp() {
        instance = Files.createTempDirectory("jarlet-credentials-test-")
        val file = instance.resolve(".jarlet/state/credentials.toml")
        Files.createDirectories(file.parent)
        Files.writeString(file, """
            [rcon.local]
            password = "secret"

            [sql.economy]
            password = "db-secret"
        """.trimIndent() + "\n")
        runCatching {
            Files.setPosixFilePermissions(
                file,
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            )
        }
    }

    @AfterTest
    fun tearDown() {
        instance.toFile().deleteRecursively()
    }

    @Test
    fun `resolves nested credential selectors`() {
        assertEquals("secret", CredentialStore.resolve(instance, "rcon.local.password"))
        assertEquals("db-secret", CredentialStore.resolve(instance, "sql.economy.password"))
    }

    @Test
    fun `rejects missing credential selectors`() {
        assertFailsWith<IllegalArgumentException> {
            CredentialStore.resolve(instance, "rcon.missing.password")
        }
    }

    @Test
    fun `injects credentials into configuration overrides`() {
        val file = instance.resolve("config/server.properties")
        Files.createDirectories(file.parent)
        Files.writeString(file, "rcon.password=old\n")

        ConfigurationOverrideService.reconcile(
            instance,
            JarletToml(
                template = JarletToml.Template("credentials"),
                server = JarletToml.Server(
                    packageInfo = JarletToml.ServerPackage("paper", "26.3"),
                    runtime = JarletToml.ServerRuntime("2G", 25565, true),
                ),
                config = mapOf(
                    "config/server.properties" to mapOf(
                        "rcon.password" to "${'$'}{credential:rcon.local.password}",
                    ),
                ),
            ),
        )

        assertTrue(Files.readString(file).contains("rcon.password=secret"))
    }
}
