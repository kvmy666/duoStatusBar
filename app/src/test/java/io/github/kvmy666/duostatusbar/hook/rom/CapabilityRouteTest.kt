package io.github.kvmy666.duostatusbar.hook.rom

import io.github.kvmy666.duostatusbar.hook.IosRoute
import io.github.kvmy666.duostatusbar.hook.IosV2Profile
import io.github.kvmy666.duostatusbar.hook.iosRoute
import io.github.kvmy666.duostatusbar.settings.IosCapability
import io.github.kvmy666.duostatusbar.settings.ModuleHealthCheck
import io.github.kvmy666.duostatusbar.settings.ModuleState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R20 Lane B1 (M1): the CapabilityTable is the one owner of the iOS route/install gates.
 *
 * The route must stay exactly where it was: a missing battery owner refuses the delivery route but
 * does not turn the independent engine/wifi/cell/label gates off. Per-piece UNSUPPORTED is a UI
 * limitation, not a module failure.
 */
class CapabilityRouteTest {

    @Test
    fun `samsung gates the pieces it owns and leaves the Oplus-only ones off`() {
        listOf("engine", "wifi", "cell", "label", "battery").forEach { piece ->
            assertTrue("samsung must gate $piece", CapabilityTable.legacyGate("samsung", piece))
        }
        listOf("stacked", "extras", "order", "type", "clock").forEach { piece ->
            assertFalse("samsung must not gate $piece", CapabilityTable.legacyGate("samsung", piece))
        }
    }

    @Test
    fun `ui pieces report per piece status and oxygenos has nothing unsupported`() {
        val samsung = CapabilityTable.uiPieces("samsung")

        assertEquals("UNSUPPORTED", samsung["stacked"])
        assertEquals("UNSUPPORTED", samsung["order"])
        assertEquals("UNSUPPORTED", samsung["extras"])
        assertEquals("PARTIAL", samsung["engine"])

        val oxygenos = CapabilityTable.uiPieces("oxygenos")
        assertFalse(
            "oxygenos has no unsupported piece: $oxygenos",
            oxygenos.values.any { it == "UNSUPPORTED" }
        )
    }

    @Test
    fun `a missing battery owner refuses the route without disabling the other pieces`() {
        // The independent content gates stay true even while the battery is not installed.
        listOf("engine", "wifi", "cell", "label").forEach { piece ->
            assertTrue(
                "samsung $piece gate is independent of the battery",
                CapabilityTable.legacyGate("samsung", piece)
            )
        }

        assertEquals(
            IosRoute.NONE,
            iosRoute(
                iosRuntime = true,
                familyId = "samsung",
                engineInstalled = true,
                batteryInstalled = false
            )
        )
        assertEquals(
            IosRoute.V2,
            iosRoute(
                iosRuntime = true,
                familyId = "samsung",
                engineInstalled = true,
                batteryInstalled = true
            )
        )
    }

    @Test
    fun `every profile boolean delegates to the table gate`() {
        val pieces: List<Pair<String, (String) -> Boolean>> = listOf(
            "engine" to { id -> IosV2Profile.engineFamily(id) },
            "battery" to { id -> IosV2Profile.batteryFamily(id) },
            "stacked" to { id -> IosV2Profile.stackedFamily(id) },
            "extras" to { id -> IosV2Profile.extrasFamily(id) },
            "type" to { id -> IosV2Profile.typePlacementFamily(id) },
            "order" to { id -> IosV2Profile.orderFamily(id) }
        )

        RomFamilies.CANONICAL_IDS.forEach { id ->
            pieces.forEach { (piece, legacy) ->
                assertEquals(
                    "IosV2Profile.$piece($id) must equal legacyGate($id, $piece)",
                    CapabilityTable.legacyGate(id, piece),
                    legacy(id)
                )
            }
        }
    }

    @Test
    fun `a supported capability report stays OK even with an unsupported piece`() {
        // B2 owns the per-piece ModuleHealth field; this pins the existing supported/route decision:
        // a per-piece UNSUPPORTED must never turn a supported report into DISABLED or IOS_UNSUPPORTED.
        val supported = IosCapability(
            owner = IosCapability.OWNER_IOS,
            family = "samsung",
            supported = true,
            route = IosCapability.ROUTE_NONE,
            revision = 1L,
            pid = 1,
            at = 2L,
            pieces = mapOf("engine" to "PARTIAL", "stacked" to "UNSUPPORTED")
        )

        assertEquals(
            ModuleState.OK,
            ModuleHealthCheck.decide(
                loadedAt = 100L,
                appUpdatedAt = 100L,
                statusBlank = false,
                heartbeatAt = 100L,
                nowMs = 100L,
                settingsEnabled = true,
                iosMode = true,
                capability = supported
            )
        )
    }
}
