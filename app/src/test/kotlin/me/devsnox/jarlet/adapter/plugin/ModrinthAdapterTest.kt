package me.devsnox.jarlet.adapter.plugin

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class ModrinthAdapterTest {
    @Test
    fun `extracts project and exact version from Modrinth page`() {
        val match = ModrinthAdapter.match("https://modrinth.com/plugin/realistic-plant-growth/version/qogyjKFj")
        assertNotNull(match)
        assertEquals("realistic-plant-growth", match.id)
        assertEquals("qogyjKFj", match.policy.pin)
    }

    @Test
    fun `treats latest page as an unpinned project`() {
        val match = ModrinthAdapter.match("https://modrinth.com/plugin/realistic-plant-growth/version/latest")
        assertNotNull(match)
        assertEquals("realistic-plant-growth", match.id)
        assertEquals(null, match.policy.pin)
        assertEquals("all", match.policy.channel)
    }

    @Test
    fun `extracts project and version from CDN URL`() {
        val match = ModrinthAdapter.match(
            "https://cdn.modrinth.com/data/TcGxLk2t/versions/qogyjKFj/RealisticPlantGrowth-BETA-0.9.7.jar",
        )
        assertNotNull(match)
        assertEquals("TcGxLk2t", match.id)
        assertEquals("qogyjKFj", match.policy.pin)
    }
}
