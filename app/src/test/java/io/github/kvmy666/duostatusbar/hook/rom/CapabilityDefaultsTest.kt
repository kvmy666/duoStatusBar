package io.github.kvmy666.duostatusbar.hook.rom

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R20 Lane A/B1: the capability table's default gates are frozen data.
 *
 * Lane B1 replaced the old cross-check against `IosV2Profile` with these hardcoded sets before the
 * profile booleans became delegates, so the expected answer cannot follow the implementation it is
 * supposed to guard. This is deliberately a pure table test: a failing assertion means a default
 * changed, not that this host lacks a ROM.
 */
class CapabilityDefaultsTest {

    /**
     * The exact frozen legacy answer per piece: the families whose old `IosV2Profile` boolean was
     * true. `clock` is never gated (no family draws the iOS clock), and `type` is OxygenOS-only.
     */
    private val expectedFamilies: Map<String, Set<String>> = mapOf(
        "engine" to setOf("oxygenos", "coloros", "samsung"),
        "battery" to setOf("oxygenos", "coloros", "samsung"),
        "wifi" to setOf("oxygenos", "coloros", "samsung"),
        "cell" to setOf("oxygenos", "coloros", "samsung"),
        "label" to setOf("oxygenos", "coloros", "samsung"),
        "stacked" to setOf("oxygenos", "coloros"),
        "extras" to setOf("oxygenos", "coloros"),
        "type" to setOf("oxygenos"),
        "order" to setOf("oxygenos"),
        "clock" to emptySet()
    )

    @Test
    fun `legacy gates match the frozen expected set for every canonical id and piece`() {
        assertEquals("the nine canonical ids are the whole default surface", 9, RomFamilies.CANONICAL_IDS.size)

        RomFamilies.CANONICAL_IDS.forEach { id ->
            expectedFamilies.forEach { (piece, expected) ->
                assertEquals(
                    "legacyGate($id, $piece) must match the frozen legacy answer",
                    id in expected,
                    CapabilityTable.legacyGate(id, piece)
                )
            }
        }
    }

    @Test
    fun `aliases resolve through the same table and legacy gate`() {
        assertEquals("samsung", CapabilityTable.forFamily("oneui").family)
        assertEquals("coloros", CapabilityTable.forFamily("realme").family)
        assertEquals("oxygenos", CapabilityTable.forFamily("oneplus").family)

        assertTrue(CapabilityTable.legacyGate("oneui", "engine"))
        assertFalse(CapabilityTable.legacyGate("oneui", "stacked"))
        assertTrue(CapabilityTable.legacyGate("realme", "engine"))
        assertFalse(CapabilityTable.legacyGate("realme", "order"))
        assertTrue(CapabilityTable.legacyGate("oneplus", "order"))

        assertTrue(CapabilityTable.isFastPath("oneplus"))
        assertTrue(CapabilityTable.isFastPath("oxygen"))
        assertFalse(CapabilityTable.isFastPath("realme"))
    }

    @Test
    fun `oxygenos fast path returns the same prebuilt instance`() {
        assertTrue(CapabilityTable.isFastPath("oxygenos"))

        val first = CapabilityTable.forFamily("oxygenos")
        val second = CapabilityTable.forFamily("oxygenos")
        assertSame("oxygenos must not be rebuilt on every lookup", first, second)
        assertEquals("oxygenos", first.family)
    }

    @Test
    fun `unknown family falls back to aosp and unknown legacy gate stays false`() {
        val unknown = CapabilityTable.forFamily("not-a-real-family")

        assertEquals("aosp", unknown.family)
        assertFalse(CapabilityTable.isFastPath("not-a-real-family"))
        assertFalse(CapabilityTable.legacyGate("not-a-real-family", "engine"))
        assertFalse(CapabilityTable.legacyGate("not-a-real-family", "clock"))
    }
}
