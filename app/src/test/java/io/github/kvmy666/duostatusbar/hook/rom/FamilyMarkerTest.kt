package io.github.kvmy666.duostatusbar.hook.rom

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * R20 Lane A: family selection is marker-first, never brand-first.
 *
 * The vectors below are minimal unit inputs built from the probe literals named in
 * `.pm/out-r20/design.md` a.2; they are not device dumps and carry no FQCN packages. They exist to pin
 * the decision order (hyperos -> vivo -> honor -> nothing -> samsung -> Oplus group -> motorola ->
 * lineage -> aosp), required-vs-negative markers, and the two special cases (Lineage GSI on a Motorola
 * brand, PLK110 SDK 37). A failure here is a selection regression, not a device result.
 */
class FamilyMarkerTest {

    private fun select(
        classes: Set<String> = emptySet(),
        ids: Set<String> = emptySet(),
        signatures: Set<String> = emptySet(),
        facts: DeviceFacts = DeviceFacts()
    ): FamilySelection = FamilyMarker.select(
        MarkerVector(classes = classes, ids = ids, signatures = signatures),
        facts
    )

    @Test
    fun `lineage gsi on motorola brand selects lineage not motorola`() {
        // R25: the measured proof is the traffic-holder id group (R35
        // `.pm/evidence/u1129/duo-report-20261128-184522/diagnostics.txt:129` and LGE
        // `u1130/duo-report-20261130-105014/diagnostics.txt:184`), not an invented FQCN.
        val selection = select(
            classes = setOf("StatusIconContainer", "BatteryMeterView"),
            ids = setOf("network_traffic_holder_start", "system_icons"),
            facts = DeviceFacts(
                brand = "motorola",
                product = "lineage_arm64_bgN",
                model = "tdgsi_arm64_ab",
                sdk = 33
            )
        )

        assertEquals("lineage", selection.family)
        assertNotEquals("motorola", selection.family)
    }

    @Test
    fun `plk110 sdk37 selects oxygenos`() {
        val selection = select(
            classes = setOf(
                "StatBatteryMeterView",
                "StatClock",
                "EndSideContentLayout",
                "OplusSplitShadeHeaderControllerExImpl",
                "KeyguardEndSideContentLayout"
            ),
            ids = setOf("oplus_fake_clock_container"),
            facts = DeviceFacts(brand = "OnePlus", model = "PLK110", sdk = 37)
        )

        assertEquals("oxygenos", selection.family)
        // A second OnePlus generation is not a measured identity: only CPH2747 is the measured device.
    }

    @Test
    fun `g991b oneui6 selects samsung`() {
        val selection = select(
            classes = setOf("IndicatorGardenMaxWidthLinearLayout"),
            ids = setOf("system_icon_area"),
            facts = DeviceFacts(brand = "samsung", model = "SM-G991B", sdk = 34)
        )

        assertEquals("samsung", selection.family)
    }

    @Test
    fun `rmx5011 oplus classes select coloros not aosp`() {
        val selection = select(
            classes = setOf("OplusDarkIconDispatcherExImpl", "StatBatteryMeterView"),
            ids = setOf("oplus_background_mask"),
            facts = DeviceFacts(brand = "realme", model = "RMX5011", sdk = 37)
        )

        assertEquals("coloros", selection.family)
        assertNotEquals("aosp", selection.family)
    }

    @Test
    fun `a065 selects nothing`() {
        val selection = select(
            classes = setOf("NTStatusBarContentExt"),
            ids = setOf("system_icons"),
            facts = DeviceFacts(model = "A065", sdk = 36)
        )

        assertEquals("nothing", selection.family)
    }

    @Test
    fun `2406apnfag selects hyperos`() {
        val selection = select(
            classes = setOf("MiuiStatusBatteryContainer"),
            facts = DeviceFacts(model = "2406APNFAG", sdk = 36)
        )

        assertEquals("hyperos", selection.family)
    }

    @Test
    fun `vivo markers select vivo`() {
        val selection = select(
            classes = setOf("VivoBatteryMeterView"),
            ids = setOf("vivo_qs_status_icons")
        )

        assertEquals("vivo", selection.family)
    }

    @Test
    fun `honor markers select honor`() {
        val selection = select(
            classes = setOf("HwSystemIcons"),
            ids = setOf("system_icons")
        )

        assertEquals("honor", selection.family)
    }

    @Test
    fun `motorola dual id signature selects motorola`() {
        val selection = select(
            ids = setOf(
                "mobile_combo_dual",
                "mobile_group_slot1",
                "mobile_group_slot2",
                "mobile_type_slot1"
            )
        )

        assertEquals("motorola", selection.family)
    }

    @Test
    fun `unknown vector falls through to aosp`() {
        val selection = select()

        assertEquals("aosp", selection.family)
    }

    @Test
    fun `brand-only facts never select a vendor family`() {
        assertEquals("aosp", select(facts = DeviceFacts(brand = "samsung", sdk = 34)).family)
        assertEquals(
            "aosp",
            select(facts = DeviceFacts(brand = "Motorola", model = "moto g", sdk = 33)).family
        )
    }

    @Test
    fun `unseen oxygenos build without the measured header is still oxygenos`() {
        val selection = select(
            classes = setOf(
                "StatBatteryMeterView",
                "StatClock",
                "EndSideContentLayout",
                "OplusQSSimpleHeader",
                "KeyguardEndSideContentLayout"
            ),
            ids = setOf("oplus_background_mask")
        )

        assertEquals("oxygenos", selection.family)
    }

    @Test
    fun `unseen samsung build with indicator garden presenter is still samsung`() {
        val selection = select(
            classes = setOf("IndicatorGardenPresenter"),
            ids = setOf("battery")
        )

        assertEquals("samsung", selection.family)
    }

    @Test
    fun `negative marker wins over a cross-vendor hyperos vector`() {
        val selection = select(
            classes = setOf("MiuiStatusBatteryContainer", "StatBatteryMeterView"),
            ids = setOf("system_icons")
        )

        assertEquals("aosp", selection.family)
    }

    @Test
    fun `brandless partial oplus falls back to aosp`() {
        val selection = select(classes = setOf("StatBatteryMeterView"))

        assertEquals("aosp", selection.family)
    }

    @Test
    fun `oneplus brand alone cannot create oxygenos from one partial oplus id`() {
        val selection = select(
            ids = setOf("oplus_background_mask"),
            facts = DeviceFacts(brand = "OnePlus", sdk = 37)
        )

        assertEquals("aosp", selection.family)
    }

    @Test
    fun `complete oxygenos markers win over a realme brand tie-break`() {
        val selection = select(
            classes = setOf(
                "StatBatteryMeterView",
                "StatClock",
                "EndSideContentLayout",
                "OplusQSSimpleHeader",
                "KeyguardEndSideContentLayout"
            ),
            ids = setOf("oplus_background_mask"),
            facts = DeviceFacts(brand = "realme", sdk = 37)
        )

        assertEquals("oxygenos", selection.family)
    }
}
