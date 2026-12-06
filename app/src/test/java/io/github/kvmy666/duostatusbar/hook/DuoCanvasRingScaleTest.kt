package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * R36b-F2 follow-up: Fit.CONTAIN belongs to the app previews only.
 *
 * F2 changed [DuoCanvasRing.drawElement] to scale by the tighter axis for every caller. The status
 * bar's height comes from [RingGeometry.elementHeightPx], which truncates (`89 * 136 / 120 = 100`),
 * so Fit.CONTAIN shrank the bar's ring from `89 / 120 = 0.7417` to `100 / 136 = 0.7353` — a ~0.9%
 * pixel change the brief did not authorise (AGENTS rule 6).
 *
 * This pins the default (bar) painter to the historical width-only mapping and the opt-in `contain`
 * painter to the Fit.CONTAIN mapping. At the exact 120:136 artboard both must agree (golden gate).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DuoCanvasRingScaleTest {

    @Test
    fun `bar painter keeps the historical width-only scale`() {
        assertEquals(89f / 120f, ringScale(89, 100, contain = false), EPSILON)
        assertEquals(107f / 120f, ringScale(107, 121, contain = false), EPSILON)
        // The constructor default is what DuoRuntime's painter uses; do not regress it to CONTAIN.
        assertEquals(89f / 120f, DuoCanvasRing(classic = true).scaleForTest(89, 100), EPSILON)
        assertEquals(107f / 120f, DuoCanvasRing(classic = true).scaleForTest(107, 121), EPSILON)
    }

    @Test
    fun `preview contain scale uses the tighter axis`() {
        assertEquals(100f / 136f, ringScale(89, 100, contain = true), EPSILON)
        assertEquals(121f / 136f, ringScale(107, 121, contain = true), EPSILON)
    }

    @Test
    fun `exact artboard ratio is identical in both modes`() {
        assertEquals(2f, ringScale(240, 272, contain = false), EPSILON)
        assertEquals(
            ringScale(240, 272, contain = false),
            ringScale(240, 272, contain = true),
            EPSILON
        )
    }

    private companion object {
        const val EPSILON = 0.0001f
    }
}
