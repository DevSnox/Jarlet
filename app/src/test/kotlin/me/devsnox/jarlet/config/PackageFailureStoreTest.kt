package me.devsnox.jarlet.config

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class PackageFailureStoreTest {
    @Test
    fun `automatic failure is suppressed until explicit retry clears it`() {
        val instance = Files.createTempDirectory("jarlet-package-failure-")
        try {
            val policy = JarletToml.Policy(track = "channel", channel = "Release")
            PackageFailureStore.record(instance, "spiget", "4510", policy, IOExceptionForTest("HTTP 404"))

            assertNotNull(PackageFailureStore.shouldSuppress(instance, "spiget", "4510", policy))

            PackageFailureStore.clear(instance, "spiget", "4510", policy)

            assertNull(PackageFailureStore.shouldSuppress(instance, "spiget", "4510", policy))
        } finally {
            instance.toFile().deleteRecursively()
        }
    }

    private class IOExceptionForTest(message: String) : Exception(message)
}
