package io.github.kvmy666.duostatusbar.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The slider's filled track must be one flat burgundy, the exact colour of the toggle's checked track.
 *
 * The checked Material3 track is `primary`; the observed theme sets `primary = DuoColors.Wine`
 * (DuoTheme.kt:16-17) and `DuoColors.Wine = Color(0xFF7B1E3A)` (DuoDesign.kt:23). The glass switch
 * uses the same token (GlassControls.kt:137). So the slider fill is a solid `DuoColors.Wine`, no
 * gradient.
 */
class SliderTrackColorTest {

    /** Literal from DuoDesign.kt:23 — the materialised #7B1E3A. */
    private val toggleCheckedTrack = Color(0xFF7B1E3A)

    @Test
    fun `slider fill colour is the exact toggle checked-track burgundy`() {
        assertEquals(toggleCheckedTrack, SliderFillColor)
        assertEquals(toggleCheckedTrack, DuoColors.Wine)
        assertEquals(DuoColors.Wine, SliderFillColor)
    }

    @Test
    fun `slider fill brush is a solid colour, not a gradient`() {
        val brush = sliderFillBrush()
        assertTrue(
            "slider fill must be a SolidColor brush, was ${brush::class.simpleName}",
            brush is SolidColor
        )
        assertEquals(SliderFillColor, (brush as SolidColor).value)
    }
}
