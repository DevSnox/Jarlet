package me.devsnox.jarlet.adapter.plugin

import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SpigetAdapterTest {

    @Test
    fun `uses the resource reported version download path`() {
        val url = SpigetAdapter.versionDownloadUrl(
            "resources/ore-control-%E3%80%8E1-18-26-2%E3%80%8F.63621/download?version=650099",
            "63621",
            650099,
        )
        assertEquals(
            "https://api.spiget.org/v2/resources/ore-control-%E3%80%8E1-18-26-2%E3%80%8F.63621/download?version=650099",
            url,
        )
    }

    @Test
    fun `accepts a valid jar archive regardless of reported resource size`() {
        val file = Files.createTempFile("spiget-artifact-", ".jar")
        try {
            ZipOutputStream(Files.newOutputStream(file)).use { zip ->
                zip.putNextEntry(ZipEntry("plugin.yml"))
                zip.write("name: Example\n".toByteArray())
                zip.closeEntry()
            }

            SpigetAdapter.validateDownloadedArtifact(file, "Example 1.0.0")
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun `rejects a short non archive response body`() {
        val file = Files.createTempFile("spiget-error-", ".tmp")
        try {
            Files.writeString(file, "rate limited")

            assertFailsWith<SpigetAdapterException> {
                SpigetAdapter.validateDownloadedArtifact(file, "Example 1.0.0")
            }
        } finally {
            Files.deleteIfExists(file)
        }
    }
}
