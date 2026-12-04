package io.github.kvmy666.duostatusbar.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class LiquidGlassSliderTest {
    @Test
    fun `slider value maps pointer position across the travel`() {
        val thumb = 28f
        val width = 128
        assertEquals(0f, sliderValueAt(0f, width, thumb, 0f, 100f, 0), 0.001f)
        assertEquals(100f, sliderValueAt(width - thumb, width, thumb, 0f, 100f, 0), 0.001f)
        assertEquals(50f, sliderValueAt((width - thumb) / 2f, width, thumb, 0f, 100f, 0), 0.001f)
    }

    @Test
    fun `slider value snaps to steps`() {
        assertEquals(33.333f, sliderValueAt(40f, 120, 20f, 0f, 100f, 2), 0.01f)
    }

    @Test
    fun `slider value clamps out of range`() {
        assertEquals(0f, sliderValueAt(-10f, 120, 20f, 0f, 100f, 0), 0.001f)
        assertEquals(100f, sliderValueAt(1000f, 120, 20f, 0f, 100f, 0), 0.001f)
    }

    @Test
    fun `slider value snaps at both ends of a stepped range`() {
        // 3 steps -> 4 divisions -> 25, 50, 75. The ends must stay exactly on the range bounds.
        assertEquals(0f, sliderValueAt(0f, 120, 20f, 0f, 100f, 3), 0.001f)
        assertEquals(100f, sliderValueAt(120f, 120, 20f, 0f, 100f, 3), 0.001f)
        assertEquals(25f, sliderValueAt(30f, 120, 20f, 0f, 100f, 3), 0.01f)
    }

    @Test
    fun `render mode falls back from material to static glass to live glass`() {
        assertEquals(
            LiquidSliderRender.Material,
            liquidSliderRender(hasBackdrop = false, liveControls = true)
        )
        assertEquals(
            LiquidSliderRender.StaticGlass,
            liquidSliderRender(hasBackdrop = true, liveControls = false)
        )
        assertEquals(
            LiquidSliderRender.LiveGlass,
            liquidSliderRender(hasBackdrop = true, liveControls = true)
        )
    }
}
