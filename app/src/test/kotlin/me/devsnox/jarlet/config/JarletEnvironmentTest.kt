package me.devsnox.jarlet.config

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class JarletEnvironmentTest {
    @Test
    fun `reads a quoted key from the Jarlet env file`() {
        val file = Files.createTempFile("jarlet-env-", ".env")
        try {
            Files.writeString(file, "# comment\nexport JARLET_TEST_ENV_FILE_KEY='test-key'\n")
            val value = JarletEnvironment.value("JARLET_TEST_ENV_FILE_KEY", file)
            assertEquals("test-key", value?.value)
            assertEquals(file.toString(), value?.source)
        } finally {
            Files.deleteIfExists(file)
        }
    }
}
