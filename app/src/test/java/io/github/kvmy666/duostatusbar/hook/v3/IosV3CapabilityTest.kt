package io.github.kvmy666.duostatusbar.hook.v3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R33: capability gates are data, not brand checks. v3 is the only iOS engine, so every family is
 * enabled; the table evidence says which family is owner-verified and which is still unverified.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosV3CapabilityTest {

    @Test
    fun `every family is present and enabled`() {
        assertEquals(
            listOf(
                "oxygenos", "coloros", "samsung", "hyperos", "vivo",
                "honor", "motorola", "nothing", "aosp", "lineage"
            ),
            IosV3Capabilities.TABLE.map { it.family }
        )
        assertTrue(IosV3Capabilities.TABLE.all { it.enabled })
    }

    @Test
    fun `evidence text is honest about the measured and unverified families`() {
        assertEquals(
            "owner-verified build 131",
            IosV3Capabilities.TABLE.first { it.family == "oxygenos" }.evidence
        )
        assertTrue(
            IosV3Capabilities.TABLE
                .filter { it.family != "oxygenos" }
                .all { it.evidence == "v3 only; unverified" }
        )
    }

    @Test
    fun `enabled follows the table unless an override is given`() {
        assertTrue(IosV3Capabilities.enabled("samsung"))
        assertFalse(IosV3Capabilities.enabled("unknown"))
        assertTrue(IosV3Capabilities.enabled("lineage"))
        assertTrue(IosV3Capabilities.enabled("samsung", override = true))
        assertFalse(IosV3Capabilities.enabled("samsung", override = false))
        // The override wins for any non-blank family, even one with no row. Only a null override
        // consults the table.
        assertTrue(IosV3Capabilities.enabled("unknown", override = true))
        assertTrue(IosV3Capabilities.enabled("lineage", override = true))
        assertFalse(IosV3Capabilities.enabled("lineage", override = false))
    }

    @Test
    fun `family aliases resolve to a table row`() {
        assertEquals("oxygenos", IosV3Capabilities.normalize("oneplus"))
        assertEquals("oxygenos", IosV3Capabilities.normalize("oxygen"))
        assertEquals("hyperos", IosV3Capabilities.normalize("xiaomi"))
        assertEquals("hyperos", IosV3Capabilities.normalize("redmi"))
        assertEquals("hyperos", IosV3Capabilities.normalize("poco"))
        assertEquals("hyperos", IosV3Capabilities.normalize("miui"))
        assertEquals("coloros", IosV3Capabilities.normalize("realme"))
        assertEquals("coloros", IosV3Capabilities.normalize("oppo"))
        assertEquals("samsung", IosV3Capabilities.normalize("oneui"))
        assertEquals("aosp", IosV3Capabilities.normalize("pixel"))
        assertEquals("motorola", IosV3Capabilities.normalize("moto"))
        assertEquals("honor", IosV3Capabilities.normalize("huawei"))
        assertEquals("unknown", IosV3Capabilities.normalize("unknown"))
        assertTrue(IosV3Capabilities.enabled("oneplus"))
        assertTrue(IosV3Capabilities.enabled("oneplus", override = true))
    }
}
