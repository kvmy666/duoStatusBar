package io.github.kvmy666.duostatusbar.hook.rom

import io.github.kvmy666.duostatusbar.hook.IosV2Profile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R20 Lane A: the capability table's default gates must reproduce the legacy `IosV2Profile`
 * booleans exactly, for every canonical family id.
 *
 * This is deliberately a pure table test. It never probes a classloader or an id, so a failing
 * assertion means a default changed, not that this host lacks a ROM.
 */
class CapabilityDefaultsTest {

    private data class RoutePiece(val id: String, val legacy: (String) -> Boolean)

    private val routePieces = listOf(
        RoutePiece("engine") { IosV2Profile.engineFamily(it) },
        RoutePiece("battery") { IosV2Profile.batteryFamily(it) },
        RoutePiece("stacked") { IosV2Profile.stackedFamily(it) },
        RoutePiece("extras") { IosV2Profile.extrasFamily(it) },
        RoutePiece("type") { IosV2Profile.typePlacementFamily(it) },
        RoutePiece("order") { IosV2Profile.orderFamily(it) }
    )

    @Test
    fun `legacy gates match IosV2Profile for every canonical id and route piece`() {
        // Lane B: replace this cross-check against IosV2Profile with hardcoded expectations before
        // delegating. Lane A keeps it as the source-parity check until the route cutover.
        RomFamilies.CANONICAL_IDS.forEach { id ->
            routePieces.forEach { piece ->
                assertEquals(
                    "legacyGate($id, ${piece.id}) must equal the old IosV2Profile boolean",
                    piece.legacy.invoke(id),
                    CapabilityTable.legacyGate(id, piece.id)
                )
            }
        }
    }

    @Test
    fun `wifi cell and label follow the engine gate and clock is never gated`() {
        RomFamilies.CANONICAL_IDS.forEach { id ->
            val engine = IosV2Profile.engineFamily(id)
            listOf("wifi", "cell", "label").forEach { piece ->
                assertEquals(
                    "legacyGate($id, $piece) must follow the engine gate",
                    engine,
                    CapabilityTable.legacyGate(id, piece)
                )
            }
            assertFalse(
                "legacyGate($id, clock) must stay off: only OxygenOS has a measured clock path",
                CapabilityTable.legacyGate(id, "clock")
            )
        }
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
    fun `unknown family falls back to aosp`() {
        val unknown = CapabilityTable.forFamily("not-a-real-family")

        assertEquals("aosp", unknown.family)
        assertFalse(CapabilityTable.isFastPath("not-a-real-family"))
    }

    @Test
    fun `aliases resolve through the same table and unknown legacy gate stays false`() {
        assertEquals("samsung", CapabilityTable.forFamily("oneui").family)
        assertEquals("coloros", CapabilityTable.forFamily("realme").family)
        assertEquals("oxygenos", CapabilityTable.forFamily("oneplus").family)

        assertTrue(CapabilityTable.isFastPath("oneplus"))
        assertTrue(CapabilityTable.isFastPath("oxygen"))
        assertFalse(CapabilityTable.isFastPath("realme"))

        assertFalse(CapabilityTable.legacyGate("not-a-real-family", "engine"))
        assertFalse(CapabilityTable.legacyGate("not-a-real-family", "clock"))
    }
}
