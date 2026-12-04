package io.github.kvmy666.duostatusbar.ui

import io.github.kvmy666.duostatusbar.hook.IosBatteryState
import io.github.kvmy666.duostatusbar.hook.IosCellMode
import io.github.kvmy666.duostatusbar.hook.IosCellRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The live preview is data, not a screenshot: pin that it cycles every battery state and both bar
 * tints as ONE single-SIM row (never the stacked dual block), and that the charging frames match the
 * owner's reference colours.
 */
class IosPreviewTest {

    @Test
    fun `preview has six single-row frames covering both tints and all battery states`() {
        val states = iosPreviewStates()
        assertEquals(6, states.size)
        assertTrue(states.any { it.dark })
        assertTrue(states.any { !it.dark })
        assertEquals(
            IosBatteryState.values().toSet(),
            states.map { it.battery.batteryState }.toSet()
        )
        val tints = states.map { it.battery.tint }.toSet()
        assertEquals(setOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt()), tints)
        assertTrue(
            "the preview must never draw a stacked dual-SIM block",
            states.none { it.cell.cellMode == IosCellMode.DUAL }
        )
    }

    @Test
    fun `every frame carries the three glyphs on the frame tint`() {
        for (state in iosPreviewStates()) {
            assertTrue(state.cell.visible)
            assertTrue(state.wifi.visible)
            assertTrue(state.battery.visible)
            assertEquals(state.battery.tint, state.cell.tint)
            assertEquals(state.battery.tint, state.wifi.tint)
            assertEquals(3f, state.wifi.wifiLevel, 0.0001f)
        }
    }

    @Test
    fun `every frame is one single-SIM data row with four bars and no dots`() {
        for (state in iosPreviewStates()) {
            assertEquals(IosCellMode.SINGLE, state.cell.cellMode)
            assertEquals(IosCellRole.DATA, state.cell.cellRole)
            assertEquals(4f, state.cell.cellBars, 0.0001f)
            assertEquals(0f, state.cell.cellDots, 0.0001f)
        }
    }

    @Test
    fun `percent setting is carried into every battery frame`() {
        assertTrue(iosPreviewStates().all { !it.battery.percentInside })
        assertTrue(iosPreviewStates(percentInside = true).all { it.battery.percentInside })
    }

    @Test
    fun `charging frames carry green or yellow fills and a bolt`() {
        for (state in iosPreviewStates()) {
            when (state.battery.batteryState) {
                IosBatteryState.CHARGING -> {
                    assertEquals(0xFF34C759.toInt(), state.battery.batteryFillColor)
                    assertEquals(1f, state.battery.boltOpacity, 0.0001f)
                }
                IosBatteryState.CHARGING_SAVER -> {
                    assertEquals(0xFFFFCC00.toInt(), state.battery.batteryFillColor)
                    assertEquals(1f, state.battery.boltOpacity, 0.0001f)
                }
                IosBatteryState.PLUGGED_NOT_CHARGING -> {
                    assertEquals(0xFF8E8E93.toInt(), state.battery.batteryFillColor)
                    assertEquals(1f, state.battery.boltOpacity, 0.0001f)
                }
                IosBatteryState.LOW -> {
                    assertEquals(0xFFFF3B30.toInt(), state.battery.batteryFillColor)
                    assertEquals(0f, state.battery.boltOpacity, 0.0001f)
                }
                else -> Unit
            }
        }
    }
}
