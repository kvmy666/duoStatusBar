package io.github.kvmy666.duostatusbar.hook.rom

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * R20 Lane A: OxygenOS M0/M1/M2 must add zero lines to the frozen CPH2747 baseline.
 *
 * The fixture is a short real excerpt of
 * `.pm/evidence/u1129/duo-report-20261127-201948/diagnostics-dump.txt` (CPH2747 2.1.4); its first
 * line names the source path and the copied line ranges. The new `rom family:`/`capability:` logs
 * are suppressed for `oxygenos`, so both stay absent from the baseline and both appear on any other
 * family.
 */
class OxygenOsFrozenDumpTest {

    private lateinit var frozen: String

    @Before
    fun setUp() {
        CapabilityLog.resetForTest()
        val stream = javaClass.classLoader?.getResourceAsStream("replay/oxygenos-frozen.txt")
        assertNotNull("missing fixture: replay/oxygenos-frozen.txt", stream)
        frozen = stream!!.bufferedReader().use { it.readText() }
    }

    @Test
    fun `frozen oxygenos dump keeps the baseline tokens`() {
        val firstLine = frozen.lineSequence().first()
        assertTrue("the fixture must name its source path", firstLine.startsWith("# source:"))
        assertTrue(firstLine.contains("diagnostics-dump.txt"))
        assertTrue("the fixture must name its line ranges", firstLine.contains("lines 9-10"))

        // The real dump splits the adapter identity over two lines; both are present verbatim.
        assertTrue(frozen.contains("rom adapter:"))
        assertTrue(
            "rom adapter must resolve to oxygenos",
            Regex("(?m)^rom adapter:\\R\\s+id=oxygenos\\b").containsMatchIn(frozen)
        )

        listOf(
            "features: owner=ios renderer=none",
            "iOS v2 resource map: family=oxygenos specs=113 resolved=111",
            "iOS v2 active: family=oxygenos",
            "ios v2 diag:"
        ).forEach { token ->
            assertTrue("missing frozen token: $token", frozen.contains(token))
        }
    }

    @Test
    fun `oxygenos emits no capability lines`() {
        val selection = FamilySelection("oxygenos", "class:StatBatteryMeterView", 100)

        assertNull(CapabilityLog.romFamilyLine("oxygenos", selection))
        assertNull(CapabilityLog.capabilityLine("oxygenos"))
        assertTrue(CapabilityLog.logLines("oxygenos", selection).isEmpty())
    }

    @Test
    fun `non oxygenos emits exactly two additive lines`() {
        val selection = FamilySelection("samsung", "class:IndicatorGardenPresenter", 1)

        val lines = CapabilityLog.logLines("samsung", selection)

        assertEquals("a non-OxygenOS family adds exactly two lines", 2, lines.size)
        assertEquals(1, lines.count { it.contains("rom family:") })
        assertEquals(1, lines.count { it.contains("capability:") })
    }

    @Test
    fun `frozen baseline contains no capability log lines`() {
        val logLine = Regex("(?m)^\\s*(rom family:|capability:)")

        assertFalse(
            "the OxygenOS baseline must stay byte-identical: no new log line may appear",
            logLine.containsMatchIn(frozen)
        )
    }

    @Test
    fun `rom family line names the selected family and keeps detected only on disagreement`() {
        // 091850 printed `id=motorola ... detected=aosp` because Diag passed the legacy adapter id.
        // After M2 Diag passes the selected id (aosp), so the line is `id=aosp` with no `detected`.
        val aosp = FamilySelection("aosp", "class:StatusIconContainer", 101)
        assertEquals(
            "rom family: id=aosp marker=class:StatusIconContainer score=101",
            CapabilityLog.romFamilyLine("aosp", aosp)
        )
        assertTrue(
            "a caller that still passes the legacy id keeps the disagreement visible",
            CapabilityLog.romFamilyLine("motorola", aosp)!!.endsWith(" detected=aosp")
        )
    }

    @Test
    fun `oxygenos adapter is byte-identical with and without a marker selection`() {
        val display = "OnePlus/CPH2747/OP611FL1:16"
        val without = RomDetection.forThisRom("OnePlus", "OnePlus", "CPH2747", display, 36)
        val withSelection = RomDetection.forThisRom(
            "OnePlus", "OnePlus", "CPH2747", display, 36,
            selection = FamilySelection("aosp", "class:StatusIconContainer", 100)
        )

        assertEquals("oxygenos", withSelection.id)
        assertEquals(
            "the OxygenOS exception must ignore a marker selection: the frozen adapter is unchanged",
            without,
            withSelection
        )
    }
}
