package io.github.kvmy666.duostatusbar.hook.v3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Capability gates are data, not brand checks: every family is disabled in this lane and the override
 * is the only way to turn one on (`.pm/out-r28/attach-points.md` §10 "MasterKey"; `.pm/R28-report.md`
 * "What the v3 engine must implement"). OxygenOS stays frozen on v2, AOSP 17 proof is still pending.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosV3CapabilityTest {

    @Test
    fun `every family is present and disabled in this lane`() {
        assertEquals(
            listOf(
                "oxygenos", "coloros", "samsung", "hyperos", "vivo",
                "honor", "motorola", "nothing", "aosp", "lineage"
            ),
            IosV3Capabilities.TABLE.map { it.family }
        )
        assertTrue(IosV3Capabilities.TABLE.all { !it.enabled })
    }

    @Test
    fun `evidence text names the frozen or pending proof`() {
        assertEquals(
            "v2 frozen until image parity",
            IosV3Capabilities.TABLE.first { it.family == "oxygenos" }.evidence
        )
        assertEquals(
            "A17 emulator proof pending",
            IosV3Capabilities.TABLE.first { it.family == "aosp" }.evidence
        )
        assertTrue(
            IosV3Capabilities.TABLE
                .filter { it.family != "oxygenos" && it.family != "aosp" }
                .all { it.evidence == "no lane proof" }
        )
    }

    @Test
    fun `enabled follows the table unless an override is given`() {
        assertFalse(IosV3Capabilities.enabled("samsung"))
        assertFalse(IosV3Capabilities.enabled("unknown"))
        assertFalse(IosV3Capabilities.enabled("lineage"))
        assertTrue(IosV3Capabilities.enabled("samsung", override = true))
        assertFalse(IosV3Capabilities.enabled("samsung", override = false))
        // Owner decision: the explicit beta opt-in wins for any non-blank family, even one with no row
        // (or a family emitted as `lineage`). Only a null override consults the table.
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
        // An alias still cannot enable a disabled table row without an override.
        assertFalse(IosV3Capabilities.enabled("oneplus"))
        assertTrue(IosV3Capabilities.enabled("oneplus", override = true))
    }
}
