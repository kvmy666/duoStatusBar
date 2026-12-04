package io.github.kvmy666.duostatusbar.hook.v3

import io.github.kvmy666.duostatusbar.hook.ModuleSettings
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The 22 iOS v3 settings as the engine consumes them: per-surface block placement, simple block scale,
 * and advanced per-piece placement. Pure, so no Android runtime is needed.
 */
class IosV3SettingsMappingTest {

    @Test
    fun `a migrated home row maps its placement, block scale and advanced cell`() {
        val migrated = ModuleSettings.DEFAULT.copy(
            iosV3HomeX = 3,
            iosV3HomeY = 0,
            iosV3HomeScale = 150
        )
        assertEquals(IosV3Placement(3f, 0f), migrated.iosV3Placement(IosV3Surface.HOME))

        val simple = migrated.iosV3LayoutConfig(IosV3Surface.HOME)
        assertTrue(simple.simple)
        assertEquals(1.5f, simple.blockScale, 0f)
        assertTrue("simple mode overrides no piece", simple.pieces.isEmpty())

        val advanced = migrated.copy(
            iosV3Mode = DuoPrefs.IOS_V3_ADVANCED,
            iosV3CellX = -2,
            iosV3CellScale = 150
        )
        val config = advanced.iosV3LayoutConfig(IosV3Surface.HOME)
        assertFalse(config.simple)
        assertEquals(1f, config.blockScale, 0f)
        assertEquals(
            IosV3PieceConfig(dxDp = -2f, dyDp = 0f, scale = 1.5f),
            config.pieces[IosV3Piece.CELL]
        )
    }

    @Test
    fun `the shade surface follows quick settings and the other surfaces stay independent`() {
        val settings = ModuleSettings.DEFAULT.copy(
            iosV3HomeX = 1, iosV3HomeY = 2, iosV3HomeScale = 110,
            iosV3KeyguardX = 3, iosV3KeyguardY = 4, iosV3KeyguardScale = 120,
            iosV3ShadeX = 5, iosV3ShadeY = 6, iosV3ShadeScale = 130,
            iosV3QsX = 7, iosV3QsY = 8, iosV3QsScale = 140
        )
        assertEquals(IosV3Placement(1f, 2f), settings.iosV3Placement(IosV3Surface.HOME))
        assertEquals(IosV3Placement(3f, 4f), settings.iosV3Placement(IosV3Surface.KEYGUARD))
        // R35 item 2: the retired shade keys never drive drawing; QS owns the shade surface.
        assertEquals(IosV3Placement(7f, 8f), settings.iosV3Placement(IosV3Surface.SHADE))
        assertEquals(IosV3Placement(7f, 8f), settings.iosV3Placement(IosV3Surface.QS))
        assertEquals(1.1f, settings.iosV3LayoutConfig(IosV3Surface.HOME).blockScale, 0f)
        assertEquals(1.2f, settings.iosV3LayoutConfig(IosV3Surface.KEYGUARD).blockScale, 0f)
        assertEquals(1.4f, settings.iosV3LayoutConfig(IosV3Surface.SHADE).blockScale, 0f)
        assertEquals(1.4f, settings.iosV3LayoutConfig(IosV3Surface.QS).blockScale, 0f)
        assertFalse(
            "HOME must stay independent of the QS/shade owner",
            settings.iosV3Placement(IosV3Surface.HOME) == settings.iosV3Placement(IosV3Surface.QS)
        )
    }

    @Test
    fun `defaults are unchanged for a user who never touched shade`() {
        val defaults = ModuleSettings.DEFAULT
        // The old default was 0 dp / 100 %; a user who never touched the shade controls must keep the
        // exact same drawing on OxygenOS after the shade surface starts following QS.
        assertEquals(IosV3Placement(0f, 0f), defaults.iosV3Placement(IosV3Surface.SHADE))
        assertEquals(1f, defaults.iosV3LayoutConfig(IosV3Surface.SHADE).blockScale, 0f)
    }

    @Test
    fun `advanced mode maps all three pieces`() {
        val settings = ModuleSettings.DEFAULT.copy(
            iosV3Mode = DuoPrefs.IOS_V3_ADVANCED,
            iosV3CellX = -2, iosV3CellY = 3, iosV3CellScale = 150,
            iosV3WifiX = 4, iosV3WifiY = -5, iosV3WifiScale = 75,
            iosV3BatteryX = -6, iosV3BatteryY = 7, iosV3BatteryScale = 200
        )
        val pieces = settings.iosV3LayoutConfig(IosV3Surface.HOME).pieces
        assertEquals(IosV3PieceConfig(-2f, 3f, 1.5f), pieces[IosV3Piece.CELL])
        assertEquals(IosV3PieceConfig(4f, -5f, 0.75f), pieces[IosV3Piece.WIFI])
        assertEquals(IosV3PieceConfig(-6f, 7f, 2f), pieces[IosV3Piece.BATTERY])
    }

    @Test
    fun `only the exact advanced mode is advanced`() {
        val values = listOf("advanced", "Advanced", "ADVANCED", " advanced", "advanced ", "simple", "")
        for (mode in values) {
            val config = ModuleSettings.DEFAULT.copy(iosV3Mode = mode)
                .iosV3LayoutConfig(IosV3Surface.HOME)
            if (mode == DuoPrefs.IOS_V3_ADVANCED) {
                assertFalse("exact advanced must be advanced", config.simple)
            } else {
                assertTrue("'$mode' must stay simple", config.simple)
                assertTrue(config.pieces.isEmpty())
            }
        }
    }

    @Test
    fun `out of range values clamp to the published ranges and never go non-finite`() {
        val settings = ModuleSettings.DEFAULT.copy(
            iosV3HomeX = 9_999,
            iosV3HomeY = -9_999,
            iosV3HomeScale = 9_999,
            iosV3CellScale = 1
        )
        assertEquals(
            DuoPrefs.MAX_IOS_V3_OFFSET_DP.toFloat(),
            settings.iosV3Placement(IosV3Surface.HOME).xDp,
            0f
        )
        assertEquals(
            DuoPrefs.MIN_IOS_V3_OFFSET_DP.toFloat(),
            settings.iosV3Placement(IosV3Surface.HOME).yDp,
            0f
        )
        assertEquals(2f, settings.iosV3LayoutConfig(IosV3Surface.HOME).blockScale, 0f)
        val cell = settings.copy(iosV3Mode = DuoPrefs.IOS_V3_ADVANCED)
            .iosV3LayoutConfig(IosV3Surface.HOME)
            .pieces.getValue(IosV3Piece.CELL)
        assertEquals(0.5f, cell.scale, 0f)
    }
}
