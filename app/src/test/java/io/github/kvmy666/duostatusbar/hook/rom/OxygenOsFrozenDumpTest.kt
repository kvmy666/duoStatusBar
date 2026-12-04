package io.github.kvmy666.duostatusbar.hook.rom

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * OxygenOS v3 baseline (OOS16, `vendor-sysui/oos16-live`): the measured `v3 hide:`/`v3 attach:` and
 * `ios verdict:` lines must stay present, and the OxygenOS path must add zero `rom family:`/
 * `capability:` lines to the dump.
 *
 * This replaces the old OxygenOS V2 freeze test. Its fixture was a CPH2747 2.1.4 dump carrying `iOS v2
 * resource map` / `iOS v2 active` / `ios v2 diag:` lines; that V2 dump was retired by owner decision.
 * The new fixture is a real v3 capture, so the test now locks the v3 tokens and asserts the V2 tokens
 * are gone.
 */
class OxygenOsFrozenDumpTest {

    private lateinit var frozen: String

    @Before
    fun setUp() {
        CapabilityLog.resetForTest()
        val stream = javaClass.classLoader?.getResourceAsStream("replay/r30/v3-ignored-hold.txt")
        assertNotNull("missing fixture: replay/r30/v3-ignored-hold.txt", stream)
        frozen = stream!!.bufferedReader().use { it.readText() }
    }

    @Test
    fun `oxygenos v3 dump keeps the measured baseline tokens`() {
        val firstLine = frozen.lineSequence().first()
        assertTrue("the fixture must name its source path", firstLine.startsWith("# source:"))
        assertTrue("the fixture must be the OOS16 live capture", firstLine.contains("OOS16"))
        assertTrue(firstLine.contains("vendor-sysui/oos16-live"))

        // The real v3 dump splits the adapter identity over two lines; both are present verbatim.
        assertTrue(frozen.contains("rom adapter:"))
        assertTrue(
            "rom adapter must resolve to oxygenos",
            Regex("(?m)^rom adapter:\\R\\s+id=oxygenos\\b").containsMatchIn(frozen)
        )

        listOf(
            "v3 hide: surface=home piece=wifi route=ignored_slots",
            "v3 hide: surface=home piece=battery route=hold",
            "v3 attach: surface=home",
            "verdict=ok",
            "ios verdict: family=oxygenos route=v3 device=works"
        ).forEach { token ->
            assertTrue("missing v3 baseline token: $token", frozen.contains(token))
        }

        // The V2 freeze dump was retired by owner decision; the fixture must not bring it back.
        assertFalse("the retired V2 dump must not return", frozen.contains("iOS v2"))
        assertFalse("the retired V2 dump must not return", frozen.contains("ios v2"))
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
