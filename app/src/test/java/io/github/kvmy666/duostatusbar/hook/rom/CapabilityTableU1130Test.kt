package io.github.kvmy666.duostatusbar.hook.rom

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * L2-4: the capability rows refreshed from the u1130 field reports.
 *
 * These assertions pin the exact claims the new evidence supports. The point is not to promote a
 * family: A182617 still reported `enabled=false` and `hits=0`, so Samsung must stay PARTIAL/FIELD.
 * ColorOS/realme reached stage 2 with the Canvas renderer, which is enough for PARTIAL/FIELD on the
 * Duo container/battery, never for a measured row.
 */
class CapabilityTableU1130Test {

    private val a103421 = ".pm/evidence/u1130/duo-report-20261130-103421/diagnostics-dump.txt"

    @Test
    fun `coloros duo container and battery are partial field with realme evidence`() {
        val coloros = CapabilityTable.forFamily("coloros")

        val container = coloros.duo.getValue("container")
        assertEquals(CapabilityStatus.PARTIAL, container.status)
        assertEquals(CapabilityTier.FIELD, container.tier)
        assertTrue(
            "container evidence names A103421: ${container.evidence}",
            container.evidence.contains(a103421) && container.evidence.contains("406x80")
        )

        val battery = coloros.duo.getValue("battery")
        assertEquals(CapabilityStatus.PARTIAL, battery.status)
        assertEquals(CapabilityTier.FIELD, battery.tier)
        assertEquals(CapabilityOwner.PROGRESS, battery.owner)
        assertTrue(
            "battery evidence names the measured view: ${battery.evidence}",
            battery.evidence.contains("StatBatteryMeterView 154x80")
        )
        assertTrue(
            "battery evidence names the stage-2 Canvas fallback: ${battery.evidence}",
            battery.evidence.contains("stage=2 · renderer=Canvas · attached=true")
        )
    }

    @Test
    fun `coloros marker is the measured battery view class`() {
        assertEquals("class:StatBatteryMeterView", CapabilityTable.forFamily("coloros").marker)
    }

    @Test
    fun `samsung engine stays partial and names both map sizes and zero hits`() {
        val engine = CapabilityTable.forFamily("samsung").ios.getValue("engine")

        assertEquals(CapabilityStatus.PARTIAL, engine.status)
        assertTrue(
            "engine evidence names the full A182617 map: ${engine.evidence}",
            engine.evidence.contains("specs=178 resolved=178")
        )
        assertTrue(
            "engine evidence keeps the A182617 zero-hit result: ${engine.evidence}",
            engine.evidence.contains("hits=0")
        )
        assertTrue(
            "engine evidence names the A194635 miss map: ${engine.evidence}",
            engine.evidence.contains("map=149")
        )
    }

    @Test
    fun `hyperos marker is the measured battery container class`() {
        assertEquals(
            "class:MiuiStatusBatteryContainer",
            CapabilityTable.forFamily("hyperos").marker
        )
    }

    @Test
    fun `unmeasured engine rows keep their negative status`() {
        assertEquals(
            "ColorOS engine stays UNVERIFIED",
            CapabilityStatus.UNVERIFIED,
            CapabilityTable.forFamily("coloros").ios.getValue("engine").status
        )
        assertEquals(
            "HyperOS engine stays UNVERIFIED",
            CapabilityStatus.UNVERIFIED,
            CapabilityTable.forFamily("hyperos").ios.getValue("engine").status
        )
        assertEquals(
            "AOSP engine stays UNSUPPORTED",
            CapabilityStatus.UNSUPPORTED,
            CapabilityTable.forFamily("aosp").ios.getValue("engine").status
        )
    }

    /**
     * L2-4: pin every non-OxygenOS row, not only the PARTIAL ones, so a promotion to any other status
     * (VENDOR_STATIC, UNVERIFIED, ...) fails too. The only rows this lane changed are the two ColorOS
     * duo rows (VENDOR_STATIC -> PARTIAL/FIELD); everything else keeps its baseline status.
     */
    @Test
    fun `non oxygenos status map is frozen to the measured baseline`() {
        val actual = CapabilityTable.allFamilies()
            .filter { it.family != "oxygenos" }
            .flatMap { family ->
                family.duo.values.map { "${family.family}/duo/${it.id}" to it.status } +
                    family.ios.values.map { "${family.family}/ios/${it.id}" to it.status }
            }
            .toMap()

        assertEquals(
            "only coloros/duo/container and coloros/duo/battery are PARTIAL; every other row keeps " +
                "its baseline status",
            expectedNonOxygenosStatuses(),
            actual
        )
    }

    /** The frozen baseline: `family/kind/piece -> status` for every non-OxygenOS row. */
    private fun expectedNonOxygenosStatuses(): Map<String, CapabilityStatus> = buildMap {
        fun row(family: String, kind: String, vararg pieces: Pair<String, CapabilityStatus>) {
            pieces.forEach { (piece, status) -> put("$family/$kind/$piece", status) }
        }

        row(
            "coloros", "ios",
            "engine" to CapabilityStatus.UNVERIFIED,
            "wifi" to CapabilityStatus.VENDOR_STATIC,
            "cell" to CapabilityStatus.VENDOR_STATIC,
            "label" to CapabilityStatus.VENDOR_STATIC,
            "battery" to CapabilityStatus.VENDOR_STATIC,
            "stacked" to CapabilityStatus.UNVERIFIED,
            "order" to CapabilityStatus.UNSUPPORTED,
            "extras" to CapabilityStatus.VENDOR_STATIC,
            "clock" to CapabilityStatus.UNVERIFIED
        )
        row(
            "coloros", "duo",
            "container" to CapabilityStatus.PARTIAL,
            "battery" to CapabilityStatus.PARTIAL
        )

        row(
            "samsung", "ios",
            "engine" to CapabilityStatus.PARTIAL,
            "wifi" to CapabilityStatus.PARTIAL,
            "cell" to CapabilityStatus.PARTIAL,
            "label" to CapabilityStatus.PARTIAL,
            "battery" to CapabilityStatus.PARTIAL,
            "stacked" to CapabilityStatus.UNSUPPORTED,
            "order" to CapabilityStatus.UNSUPPORTED,
            "extras" to CapabilityStatus.UNSUPPORTED,
            "clock" to CapabilityStatus.PARTIAL
        )
        row(
            "samsung", "duo",
            "container" to CapabilityStatus.PARTIAL,
            "battery" to CapabilityStatus.PARTIAL
        )

        row(
            "hyperos", "ios",
            "engine" to CapabilityStatus.UNVERIFIED,
            "wifi" to CapabilityStatus.VENDOR_STATIC,
            "cell" to CapabilityStatus.VENDOR_STATIC,
            "label" to CapabilityStatus.VENDOR_STATIC,
            "battery" to CapabilityStatus.VENDOR_STATIC,
            "stacked" to CapabilityStatus.UNSUPPORTED,
            "order" to CapabilityStatus.VENDOR_STATIC,
            "extras" to CapabilityStatus.UNSUPPORTED,
            "clock" to CapabilityStatus.VENDOR_STATIC
        )
        row(
            "hyperos", "duo",
            "container" to CapabilityStatus.PARTIAL,
            "battery" to CapabilityStatus.PARTIAL
        )

        row(
            "vivo", "ios",
            "engine" to CapabilityStatus.UNVERIFIED,
            "wifi" to CapabilityStatus.VENDOR_STATIC,
            "cell" to CapabilityStatus.VENDOR_STATIC,
            "label" to CapabilityStatus.VENDOR_STATIC,
            "battery" to CapabilityStatus.VENDOR_STATIC,
            "stacked" to CapabilityStatus.UNSUPPORTED,
            "order" to CapabilityStatus.VENDOR_STATIC,
            "extras" to CapabilityStatus.UNSUPPORTED,
            "clock" to CapabilityStatus.VENDOR_STATIC
        )
        row(
            "vivo", "duo",
            "container" to CapabilityStatus.VENDOR_STATIC,
            "battery" to CapabilityStatus.VENDOR_STATIC
        )

        row(
            "honor", "ios",
            "engine" to CapabilityStatus.UNSUPPORTED,
            "wifi" to CapabilityStatus.VENDOR_STATIC,
            "cell" to CapabilityStatus.VENDOR_STATIC,
            "label" to CapabilityStatus.VENDOR_STATIC,
            "battery" to CapabilityStatus.UNSUPPORTED,
            "stacked" to CapabilityStatus.VENDOR_STATIC,
            "order" to CapabilityStatus.UNSUPPORTED,
            "extras" to CapabilityStatus.VENDOR_STATIC,
            "clock" to CapabilityStatus.VENDOR_STATIC
        )
        row(
            "honor", "duo",
            "container" to CapabilityStatus.VENDOR_STATIC,
            "battery" to CapabilityStatus.VENDOR_STATIC
        )

        row(
            "motorola", "ios",
            "engine" to CapabilityStatus.UNVERIFIED,
            "wifi" to CapabilityStatus.VENDOR_STATIC,
            "cell" to CapabilityStatus.VENDOR_STATIC,
            "label" to CapabilityStatus.VENDOR_STATIC,
            "battery" to CapabilityStatus.VENDOR_STATIC,
            "stacked" to CapabilityStatus.VENDOR_STATIC,
            "order" to CapabilityStatus.UNSUPPORTED,
            "extras" to CapabilityStatus.UNSUPPORTED,
            "clock" to CapabilityStatus.VENDOR_STATIC
        )
        row(
            "motorola", "duo",
            "container" to CapabilityStatus.PARTIAL,
            "battery" to CapabilityStatus.PARTIAL
        )

        row(
            "nothing", "ios",
            "engine" to CapabilityStatus.UNVERIFIED,
            "wifi" to CapabilityStatus.VENDOR_STATIC,
            "cell" to CapabilityStatus.UNSUPPORTED,
            "label" to CapabilityStatus.VENDOR_STATIC,
            "battery" to CapabilityStatus.VENDOR_STATIC,
            "stacked" to CapabilityStatus.UNSUPPORTED,
            "order" to CapabilityStatus.UNSUPPORTED,
            "extras" to CapabilityStatus.UNSUPPORTED,
            "clock" to CapabilityStatus.VENDOR_STATIC
        )
        row(
            "nothing", "duo",
            "container" to CapabilityStatus.PARTIAL,
            "battery" to CapabilityStatus.PARTIAL
        )

        row(
            "aosp", "ios",
            "engine" to CapabilityStatus.UNSUPPORTED,
            "wifi" to CapabilityStatus.UNSUPPORTED,
            "cell" to CapabilityStatus.UNSUPPORTED,
            "label" to CapabilityStatus.UNSUPPORTED,
            "battery" to CapabilityStatus.UNSUPPORTED,
            "stacked" to CapabilityStatus.UNSUPPORTED,
            "order" to CapabilityStatus.UNSUPPORTED,
            "extras" to CapabilityStatus.UNSUPPORTED,
            "clock" to CapabilityStatus.UNSUPPORTED
        )
        row(
            "aosp", "duo",
            "container" to CapabilityStatus.PARTIAL,
            "battery" to CapabilityStatus.PARTIAL
        )

        row(
            "lineage", "ios",
            "engine" to CapabilityStatus.UNSUPPORTED,
            "wifi" to CapabilityStatus.UNSUPPORTED,
            "cell" to CapabilityStatus.UNSUPPORTED,
            "label" to CapabilityStatus.UNSUPPORTED,
            "battery" to CapabilityStatus.UNSUPPORTED,
            "stacked" to CapabilityStatus.UNSUPPORTED,
            "order" to CapabilityStatus.UNSUPPORTED,
            "extras" to CapabilityStatus.UNSUPPORTED,
            "clock" to CapabilityStatus.UNSUPPORTED
        )
        row(
            "lineage", "duo",
            "container" to CapabilityStatus.PARTIAL,
            "battery" to CapabilityStatus.PARTIAL
        )
    }

    @Test
    fun `no non oxygenos row claims a measured tier`() {
        CapabilityTable.allFamilies()
            .filter { it.family != "oxygenos" }
            .forEach { family ->
                (family.duo.values + family.ios.values).forEach { piece ->
                    assertNotEquals(
                        "${family.family}/${piece.id} may not claim a measured tier",
                        CapabilityTier.MEASURED,
                        piece.tier
                    )
                }
            }
    }
}
