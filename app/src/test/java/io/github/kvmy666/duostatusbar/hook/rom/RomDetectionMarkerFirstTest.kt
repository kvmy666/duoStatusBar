package io.github.kvmy666.duostatusbar.hook.rom

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R25 L3-2: the R20 M2 marker-first cutover.
 *
 * Once a context exists, `FamilyMarker.select` picks the family and `RomDetection.forThisRom` maps it
 * to the adapter. Brand is a tie-break only inside a proven Oplus group, and an unknown vector falls
 * through to AOSP by role. OxygenOS is the documented exception and keeps its unchanged adapter even
 * when the marker vector is partial or empty. Every identity below is copied from the measured corpus;
 * the vector is the same marker set the replay test reads from the dump.
 */
class RomDetectionMarkerFirstTest {

    private fun selection(
        classes: Set<String> = emptySet(),
        ids: Set<String> = emptySet(),
        facts: DeviceFacts = DeviceFacts()
    ): FamilySelection = FamilyMarker.select(MarkerVector(classes = classes, ids = ids), facts)

    /** The MiuiSystemUIApplication class that proves the HyperOS family (docs/rom-contract.md:24). */
    private val hyperOsMarkers =
        RomMarkers.of(systemUiApplicationClass = "com.android.systemui.MiuiSystemUIApplication")

    // ---------------------------------------------------------------- changed / edge reports

    @Test
    fun `rmx3301 identity with the stat battery marker selects coloros`() {
        // `.pm/evidence/u1130/duo-report-20261130-103421/diagnostics.txt:49` (app aosp), :72/:79
        // (module coloros, marker StatBatteryMeterView).
        val rom = RomDetection.forThisRom(
            "realme", "realme", "RMX3301EEA", "RMX3301_15.0.0.1410(EX01)", 35,
            selection = selection(classes = setOf("StatBatteryMeterView"), facts = DeviceFacts(brand = "realme", sdk = 35))
        )
        assertEquals("coloros", rom.id)
        assertEquals("class:StatBatteryMeterView", rom.marker)
        assertNotEquals("aosp", rom.id)
        assertFalse(rom.measured)
    }

    @Test
    fun `nx809j identity with an aosp vector selects aosp not honor`() {
        // `.pm/evidence/u1130/duo-report-20261130-090912/diagnostics.txt:67` (adapter honor),
        // :75 `DISPLAY=RedMagicOS9.0.9_NX769J_V1A` (the `magic` false-match), :98/:108 AOSP probes.
        val rom = RomDetection.forThisRom(
            "nubia", "nubia", "NX769J", "RedMagicOS9.0.9_NX769J_V1A", 34,
            selection = selection(
                classes = setOf("StatusIconContainer", "BatteryMeterView"),
                ids = setOf("system_icons"),
                facts = DeviceFacts(brand = "nubia", sdk = 34)
            )
        )
        assertEquals("aosp", rom.id)
        assertNotEquals("honor", rom.id)
        assertFalse(rom.measured)
    }

    @Test
    fun `moto g62 identity with an aosp vector selects aosp`() {
        // `.pm/evidence/u1130/duo-report-20261130-091850/diagnostics.txt:91` module motorola,
        // :98 `detected=aosp` (FamilyMarker already selected aosp).
        val rom = RomDetection.forThisRom(
            "motorola", "motorola", "rhodei_g", "BP4A.251205.006", 36,
            selection = selection(
                classes = setOf("StatusIconContainer", "BatteryMeterView"),
                ids = setOf("system_icons"),
                facts = DeviceFacts(brand = "motorola", product = "rhodei_g", sdk = 36)
            )
        )
        assertEquals("aosp", rom.id)
        assertFalse(rom.measured)
    }

    @Test
    fun `moto g84 dual ids select motorola`() {
        // `.pm/evidence/u1130/duo-report-20261130-090038/diagnostics.txt`:
        // `rom family: id=motorola marker=id:mobile_combo_dual score=100`.
        val rom = RomDetection.forThisRom(
            "motorola", "motorola", "bangkk_g", "V1TCS35H.88-16-9", 35,
            selection = selection(
                ids = setOf(
                    "mobile_combo_dual", "mobile_group_slot1", "mobile_group_slot2", "mobile_type_slot1"
                ),
                facts = DeviceFacts(brand = "motorola", product = "bangkk_g", sdk = 35)
            )
        )
        assertEquals("motorola", rom.id)
        assertEquals(listOf("mobile_combo_dual"), rom.dualSimCompositeIds)
        assertFalse(rom.measured)
    }

    @Test
    fun `r35 lineage identity with the measured holder ids selects lineage`() {
        // `.pm/evidence/u1129/duo-report-20261128-184522/diagnostics.txt:48` module motorola,
        // :129/:132/:136 LineageStatusBarItemHolder network_traffic_holder_*.
        val rom = RomDetection.forThisRom(
            "unknown", "motorola", "lineage_arm64_bgN",
            "lineage_arm64_bgN-userdebug 13 TQ3A.230901.001 eng.crossg.20250606.185104", 33,
            selection = selection(
                classes = setOf("StatusIconContainer", "BatteryMeterView"),
                ids = setOf("network_traffic_holder_start", "system_icons"),
                facts = DeviceFacts(brand = "motorola", product = "lineage_arm64_bgN", sdk = 33)
            )
        )
        assertEquals("lineage", rom.id)
        assertNotEquals("motorola", rom.id)
        assertEquals(
            listOf("system_icons", "system_icons_container", "status_bar_end_side_content"),
            rom.containerIds
        )
        assertEquals("battery", rom.batteryId)
        assertFalse("Lineage is not device-measured", rom.measured)
    }

    @Test
    fun `lge lineage identity with the measured holder ids selects lineage`() {
        // `.pm/evidence/u1130/duo-report-20261130-105014/diagnostics.txt:184,189,237`.
        val rom = RomDetection.forThisRom(
            "LGE", "lge", "lineage_timelm", "BP4A.251205.006", 36,
            selection = selection(
                classes = setOf("StatusIconContainer", "BatteryMeterView"),
                ids = setOf("network_traffic_holder_start", "system_icons"),
                facts = DeviceFacts(brand = "lge", product = "lineage_timelm", sdk = 36)
            )
        )
        assertEquals("lineage", rom.id)
        assertFalse(rom.measured)
    }

    // ---------------------------------------------------------------- OxygenOS exception

    @Test
    fun `cph2747 sdk36 stays oxygenos and measured`() {
        val rom = RomDetection.forThisRom(
            "OnePlus", "OnePlus", "CPH2747", "OnePlus/CPH2747/OP611FL1:16", 36,
            selection = selection(
                classes = setOf("StatusIconContainer", "BatteryMeterView"),
                ids = setOf("system_icons")
            )
        )
        assertEquals("oxygenos", rom.id)
        assertTrue("the CPH2747 identity inside SDK 36 is measured", rom.measured)
        assertTrue(rom.shadeMeasured)
    }

    @Test
    fun `plk110 sdk37 stays oxygenos and unmeasured`() {
        val rom = RomDetection.forThisRom(
            "OnePlus", "OnePlus", "PLK110", "PLK110_17.0.1.201(CN01)", 37,
            selection = selection(
                classes = setOf("StatusIconContainer", "BatteryMeterView"),
                ids = setOf("system_icons")
            )
        )
        assertEquals("oxygenos", rom.id)
        assertFalse("only CPH2747 inside SDK 36 is measured", rom.measured)
    }

    @Test
    fun `cph2749 and cph2613 stay oxygenos through the exception with a partial vector`() {
        // `.pm/evidence/u1130/duo-report-20261129-200423/diagnostics.txt:120` (CPH2749 has no Oplus
        // class and no battery id), `.pm/evidence/u1130/duo-report-20261130-095930` (CPH2613).
        val empty = selection()
        val cph2749 = RomDetection.forThisRom(
            "OnePlus", "OnePlus", "CPH2749", "CP2A.260605.016 release-keys", 37,
            selection = empty
        )
        assertEquals("oxygenos", cph2749.id)
        assertFalse(cph2749.measured)

        val cph2613 = RomDetection.forThisRom(
            "OnePlus", "OnePlus", "CPH2613", "CPH2613_16.0.5.1302(EX01)", 36,
            selection = empty
        )
        assertEquals("oxygenos", cph2613.id)
        assertFalse("CPH2613 is not the measured CPH2747 identity", cph2613.measured)
    }

    // ---------------------------------------------------------------- unchanged families

    @Test
    fun `hyperos 082846 sdk37 stays hyperos and measured`() {
        // `.pm/evidence/u1130/duo-report-20261130-082846/diagnostics.txt:68,98`.
        val rom = RomDetection.forThisRom(
            "Xiaomi", "Redmi", "ruby", "CP2A.260605.016", 37,
            markers = hyperOsMarkers,
            selection = selection(classes = setOf("MiuiStatusBatteryContainer"))
        )
        assertEquals("hyperos", rom.id)
        assertTrue("SDK 37 plus the Miui marker is the measured HyperOS build", rom.measured)
    }

    @Test
    fun `hyperos sdk36 and sdk33 stay hyperos and unmeasured`() {
        // `.pm/evidence/u1127/duo-report-20261127-010210/diagnostics.txt:49` (SDK 36) and
        // `.pm/evidence/u1130/duo-report-20261130-094828/diagnostics.txt:68` (SDK 33).
        val vector = setOf("MiuiStatusBatteryContainer")
        val sdk36 = RomDetection.forThisRom(
            "Xiaomi", "Xiaomi", "degas_global", "BP2A.250605.031.A3", 36,
            markers = hyperOsMarkers,
            selection = selection(classes = vector)
        )
        assertEquals("hyperos", sdk36.id)
        assertFalse(sdk36.measured)

        val sdk33 = RomDetection.forThisRom(
            "Xiaomi", "Redmi", "fleur_eea", "TP1A.220624.014", 33,
            markers = hyperOsMarkers,
            selection = selection(classes = vector)
        )
        assertEquals("hyperos", sdk33.id)
        assertFalse(sdk33.measured)
    }

    @Test
    fun `samsung sm f9710 with indicator garden stays samsung`() {
        // `.pm/evidence/u1130/duo-report-20261130-192045/diagnostics.txt`.
        val rom = RomDetection.forThisRom(
            "samsung", "samsung", "h8qzcx", "CP2A.260605.016.F9710ZCS4AZK7", 37,
            selection = selection(
                classes = setOf("IndicatorGardenMaxWidthLinearLayout"),
                ids = setOf("system_icon_area")
            )
        )
        assertEquals("samsung", rom.id)
        assertFalse(rom.measured)
    }

    @Test
    fun `vivo v2463a with the vivo marker stays vivo`() {
        // `.pm/evidence/u1130/duo-report-20261130-075923/diagnostics.txt`.
        val rom = RomDetection.forThisRom(
            "vivo", "vivo", "PD2463", "PD2463D_A_16.1.21.7.W10", 36,
            selection = selection(
                classes = setOf("VivoBatteryMeterView"),
                ids = setOf("vivo_qs_status_icons")
            )
        )
        assertEquals("vivo", rom.id)
        assertFalse(rom.measured)
    }

    @Test
    fun `nothing a065 with the nothing marker stays nothing`() {
        // `.pm/evidence/u1129/duo-report-20261128-222111/diagnostics.txt`.
        val rom = RomDetection.forThisRom(
            "Nothing", "Nothing", "Pong", "B4.1-260618-1026", 36,
            selection = selection(
                classes = setOf("NTStatusBarContentExt"),
                ids = setOf("system_icons")
            )
        )
        assertEquals("nothing", rom.id)
        assertFalse(rom.measured)
    }

    @Test
    fun `honor dny nx9 with the honor marker stays honor`() {
        // `.pm/evidence/u1130/duo-report-20261130-171124/diagnostics.txt`.
        val rom = RomDetection.forThisRom(
            "HONOR", "HONOR", "DNY-NX9", "DNY-N39 10.0.0.213(C636E4R3P2)", 36,
            selection = selection(
                classes = setOf("HwSystemIcons"),
                ids = setOf("system_icons")
            )
        )
        assertEquals("honor", rom.id)
        assertFalse(rom.measured)
    }

    // ---------------------------------------------------------------- default preservation

    @Test
    fun `a null selection keeps the legacy brand-first body`() {
        // The pre-context bootstrap path: no marker selection, so the brand rule still runs.
        assertEquals(
            "samsung",
            RomDetection.forThisRom("samsung", "samsung", "dm1q", "samsung/dm1q:14", 34).id
        )
        assertEquals(
            "hyperos",
            RomDetection.forThisRom("Xiaomi", "Redmi", "p", "d", 37).id
        )
    }
}
