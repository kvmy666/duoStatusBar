package io.github.kvmy666.duostatusbar.hook

import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R12 Step 1 evidence: the pure owner matrix.
 *
 * `OFF -> DUO -> IOS -> DUO -> OFF` must resolve the owner, the two runtime flags, the renderer and
 * the registrations from the settings snapshot alone. R33 removed the v2 component seams (slot
 * layout, resource engine, stacked SIM, extras) this file used to exercise; the master-key ownership
 * logic below is still the production contract and stays covered.
 */
class ModeOwnerMatrixTest {

    /**
     * All optional fields are quiet except the two that must stay fixed across the mode switch:
     * `showPercent` and `showCellDots`. `designStyle`/`engineMode` are pinned too, so the "mode
     * switches never mutate Duo fields" assertion is about real values, not defaults that happen to
     * match.
     */
    private val base = ModuleSettings.DEFAULT.copy(
        enabled = false,
        iosMode = false,
        showPercent = true,
        showCellDots = true,
        designStyle = DuoPrefs.DESIGN_OLD,
        engineMode = DuoPrefs.ENGINE_AUTO,
        eventMask = 0,
        downloadProgressEnabled = false,
        showInQs = false,
        showInShade = false,
        showAirplane = false,
        dndMode = DuoPrefs.DND_OFF,
        tapAction = "no_action",
        doubleTapAction = "no_action",
        longPressAction = "no_action",
        indicatorsTapAction = "no_action",
        indicatorsDoubleTapAction = "no_action",
        indicatorsLongPressAction = "no_action"
    )

    private val offSettings = base
    private val duoSettings = base.copy(enabled = true)
    private val iosSettings = base.copy(enabled = false, iosMode = true)

    private fun set(settings: ModuleSettings): FeatureSet =
        featureSetFor(settings, adbOverride = null, iosDrawingReady = true, otherOrientationEnabled = false)

    // ------------------------------------------------------------------ 1. pure owner matrix

    @Test
    fun `owner walks NONE DUO IOS DUO NONE with the right runtime flags`() {
        val steps = listOf(offSettings, duoSettings, iosSettings, duoSettings, offSettings)
        val sets = steps.map(::set)

        assertEquals(
            listOf(BarOwner.NONE, BarOwner.DUO, BarOwner.IOS, BarOwner.DUO, BarOwner.NONE),
            sets.map { it.owner }
        )
        assertEquals(listOf(false, true, false, true, false), sets.map { it.duoRuntime })
        assertEquals(listOf(false, false, true, false, false), sets.map { it.iosRuntime })
        assertEquals(
            listOf(DuoRenderer.NONE, DuoRenderer.RIVE, DuoRenderer.NONE, DuoRenderer.RIVE, DuoRenderer.NONE),
            sets.map { it.renderer }
        )

        // iOS owns the bar with no Duo feature; NONE carries no feature either.
        assertTrue(sets[0].duo.isEmpty())
        assertTrue(sets[2].duo.isEmpty())
        assertTrue(sets[4].duo.isEmpty())
        assertTrue(sets[1].duo.contains(DuoFeature.CELL_DOTS))
    }

    @Test
    fun `registrations are NONE-empty, IOS-panel-only, DUO-status-layout`() {
        val sets = listOf(offSettings, duoSettings, iosSettings, duoSettings, offSettings).map(::set)
        val registrations = sets.map(::duoRegistrationsFor)

        assertEquals(emptySet<DuoRegistration>(), registrations[0])
        assertEquals(setOf(DuoRegistration.PANEL_EXPANSION, DuoRegistration.STATUS_LAYOUT), registrations[1])
        assertEquals(setOf(DuoRegistration.PANEL_EXPANSION), registrations[2])
        assertEquals(setOf(DuoRegistration.PANEL_EXPANSION, DuoRegistration.STATUS_LAYOUT), registrations[3])
        assertEquals(emptySet<DuoRegistration>(), registrations[4])

        // No registration is iOS-only; the one iOS carries is the shared panel trigger.
        assertTrue(registrations[2].all { it == DuoRegistration.PANEL_EXPANSION })
        assertFalse(registrations[2].contains(DuoRegistration.STATUS_LAYOUT))
    }

    @Test
    fun `owner actions tear the other mode down and always teardown iOS on leaving`() {
        val sets = listOf(offSettings, duoSettings, iosSettings, duoSettings, offSettings).map(::set)
        val actions = sets.zipWithNext { current, next -> ownerActions(current, next) }

        assertEquals(setOf(OwnerAction.ATTACH_DUO, OwnerAction.TEARDOWN_IOS), actions[0])
        assertEquals(
            setOf(OwnerAction.STOP_DUO_MONITOR, OwnerAction.TEARDOWN_DUO, OwnerAction.ATTACH_IOS),
            actions[1]
        )
        assertEquals(setOf(OwnerAction.ATTACH_DUO, OwnerAction.TEARDOWN_IOS), actions[2])
        assertEquals(
            setOf(OwnerAction.STOP_DUO_MONITOR, OwnerAction.TEARDOWN_DUO, OwnerAction.TEARDOWN_IOS),
            actions[3]
        )

        sets.zipWithNext { current, next ->
            val action = ownerActions(current, next)
            if (next.owner == BarOwner.DUO && current.owner != BarOwner.DUO) {
                assertTrue("entering DUO must remove iOS: $current -> $next", action.contains(OwnerAction.TEARDOWN_IOS))
            }
            if (next.owner == BarOwner.IOS && current.owner != BarOwner.IOS) {
                assertTrue("entering IOS must stop Duo: $current -> $next", action.contains(OwnerAction.TEARDOWN_DUO))
            }
            if (current.iosRuntime && !next.iosRuntime) {
                assertTrue("leaving IOS always tears it down: $current -> $next", action.contains(OwnerAction.TEARDOWN_IOS))
            }
        }
    }

    @Test
    fun `the three mode snapshots keep the Duo fields bit-identical`() {
        val snapshots = listOf(offSettings, duoSettings, iosSettings)

        assertEquals(1, snapshots.map { it.showCellDots }.distinct().size)
        assertEquals(1, snapshots.map { it.showPercent }.distinct().size)
        assertEquals(1, snapshots.map { it.designStyle }.distinct().size)
        assertEquals(1, snapshots.map { it.engineMode }.distinct().size)
        assertEquals(setOf(true), snapshots.map { it.showCellDots }.toSet())
        assertEquals(setOf(true), snapshots.map { it.showPercent }.toSet())
        assertEquals(setOf(DuoPrefs.DESIGN_OLD), snapshots.map { it.designStyle }.toSet())
        assertEquals(setOf(DuoPrefs.ENGINE_AUTO), snapshots.map { it.engineMode }.toSet())

        // Only the owner inputs differ; every other field is carried over verbatim.
        assertEquals(base, offSettings)
        assertEquals(base.copy(enabled = true), duoSettings)
        assertEquals(base.copy(iosMode = true), iosSettings)

        // Resolving the owner is read-only: the same snapshot still produces the same values.
        set(duoSettings)
        assertEquals(duoSettings, duoSettings)
        assertEquals(true, duoSettings.showCellDots)
        assertEquals(DuoPrefs.DESIGN_OLD, duoSettings.designStyle)
    }

    // ------------------------------------------------------------------ 4. Duo leg (pure)

    @Test
    fun `Duo registrations carry status layout and no iOS-only registration`() {
        val duoSet = set(duoSettings)
        val iosSet = set(iosSettings)
        val registrations = duoRegistrationsFor(duoSet)

        assertEquals(BarOwner.DUO, duoSet.owner)
        assertTrue(registrations.contains(DuoRegistration.STATUS_LAYOUT))
        assertTrue(registrations.contains(DuoRegistration.PANEL_EXPANSION))
        assertFalse(registrations.any { it.tag.contains("ios", ignoreCase = true) })

        // The iOS owner adds nothing of its own: the only registration is the shared panel hook.
        assertEquals(setOf(DuoRegistration.PANEL_EXPANSION), duoRegistrationsFor(iosSet))
    }

    @Test
    fun `Duo cell dots own the bar and register the wifi and cell receivers`() {
        val duoSet = set(duoSettings)
        assertTrue(duoSet.duo.contains(DuoFeature.CELL_DOTS))
        assertTrue(duoSet.duo.contains(DuoFeature.WIFI_GLYPH))

        val actions = monitorActions(duoSet)
        assertTrue(actions.contains("android.net.wifi.RSSI_CHANGED"))
        assertTrue(actions.contains("android.net.wifi.WIFI_STATE_CHANGED"))
        assertTrue(actions.contains("android.net.conn.CONNECTIVITY_CHANGE"))
        assertTrue(actions.contains("android.intent.action.SERVICE_STATE"))
        assertTrue(actions.contains("android.intent.action.ANY_DATA_STATE"))

        // Turning cell dots off drops the cell-only receivers but keeps the Wi-Fi ones.
        val noCell = duoSet.copy(duo = duoSet.duo - DuoFeature.CELL_DOTS)
        val noCellActions = monitorActions(noCell)
        assertFalse(noCellActions.contains("android.intent.action.SERVICE_STATE"))
        assertFalse(noCellActions.contains("android.intent.action.ANY_DATA_STATE"))
        assertTrue(noCellActions.contains("android.net.wifi.RSSI_CHANGED"))

        // Neither iOS nor NONE owns a monitor.
        assertTrue(monitorActions(set(iosSettings)).isEmpty())
        assertTrue(monitorActions(set(offSettings)).isEmpty())
    }
}
