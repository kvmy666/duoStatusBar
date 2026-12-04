package io.github.kvmy666.duostatusbar.ui

import io.github.kvmy666.duostatusbar.hook.IosCellMode
import io.github.kvmy666.duostatusbar.hook.IosCellRole
import io.github.kvmy666.duostatusbar.hook.IosIconKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The v3 live preview glyphs are plain data, so this is a JVM test (no Compose, no Robolectric):
 * CELL is one single-SIM data row, WIFI is level three, and BATTERY reflects the percent setting.
 */
class IosV3PreviewVisualTest {

    @Test
    fun `cell preview is one single-SIM data row`() {
        val cell = previewVisual(IosIconKind.CELL)
        assertEquals(IosCellMode.SINGLE, cell.cellMode)
        assertEquals(IosCellRole.DATA, cell.cellRole)
        assertEquals(4f, cell.cellBars, 0.0001f)
        assertEquals(0f, cell.cellDots, 0.0001f)
    }

    @Test
    fun `wifi preview is level three`() {
        assertEquals(3f, previewVisual(IosIconKind.WIFI).wifiLevel, 0.0001f)
    }

    @Test
    fun `battery preview follows the percent setting`() {
        assertFalse(previewVisual(IosIconKind.BATTERY).percentInside)
        assertFalse(previewVisual(IosIconKind.BATTERY, percentInside = false).percentInside)
        assertTrue(previewVisual(IosIconKind.BATTERY, percentInside = true).percentInside)
    }
}
