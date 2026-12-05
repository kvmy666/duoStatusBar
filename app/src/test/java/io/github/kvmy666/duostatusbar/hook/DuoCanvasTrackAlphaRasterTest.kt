package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * R36b-P1c raster guard: the Canvas ring's unfilled track must keep `trackOpacity`, not be reset to
 * opaque by `Paint.alpha = 255`.
 *
 * [DuoCanvasView] paints the track with `ring.color = withAlpha(fgColor, trackOpacity)` and then — in
 * the bug — sets `ring.alpha = 255`, which replaces the alpha `setColor` stored, so the 22 % track
 * draws solid and the whole ring looks filled. This test renders the real painter onto a transparent
 * ARGB_8888 bitmap at the artboard scale, samples the *unfilled* part of each track arc by angle, and
 * expects `Color.alpha(fgColor) * trackOpacity` (56 for the white bar). The filled part is sampled
 * separately and must be the opaque tint.
 *
 * The unfilled sample is the midpoint of the true gap between the fill's trim end and the track's trim
 * end, so a round stroke cap cannot bleed into it. The geometry mirrors the painter: one design unit
 * is `width / ARTBOARD_SIZE`, the ring centre is at `RING_CENTER_Y`, and the canvas angle for a trim
 * fraction is `270 + 360 * fraction` (fraction 0 is 12 o'clock).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DuoCanvasTrackAlphaRasterTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private companion object {
        const val W = 240
        const val H = 272
        val LEVELS = intArrayOf(10, 43, 50, 75, 100)

        /** Below this trim length a gap/fill is too short to sample with the round caps clear. */
        const val MIN_SAMPLE = 0.004f
    }

    @Test
    fun `classic ring track keeps track opacity alpha and fill is opaque tint`() {
        assertDesign("classic", DuoPrefs.DESIGN_OLD)
    }

    @Test
    fun `dual ring track keeps track opacity alpha and fill is opaque tint`() {
        assertDesign("dual", DuoPrefs.DESIGN_NEW)
    }

    private fun assertDesign(design: String, designStyle: String) {
        for (level in LEVELS) {
            val (bitmap, visual) = render(designStyle, level)
            try {
                val tracks = trackSamples(design, visual)
                val fills = fillSamples(design, visual)

                if (level < 100) {
                    assertTrue(
                        "$design level $level: no unfilled track sample found " +
                            "(leftArc=${visual.leftArc} trimLeft=${visual.trimLeftEnd} " +
                            "rightArc=${visual.rightArc} trimRight=${visual.trimRightEnd} " +
                            "batteryStart=${visual.batteryLineStart})",
                        tracks.isNotEmpty()
                    )
                }
                for ((kind, trim) in tracks) {
                    assertTrackAlpha(design, level, kind, trim, bitmap, visual)
                }
                for ((kind, trim) in fills) {
                    assertFill(design, level, kind, trim, bitmap, visual)
                }
            } finally {
                bitmap.recycle()
            }
        }
    }

    // ------------------------------------------------------------------------------- assertions

    private fun assertTrackAlpha(
        design: String,
        level: Int,
        kind: String,
        trim: Float,
        bitmap: Bitmap,
        visual: DuoVisual
    ) {
        val expected = expectedTrackAlpha(visual)
        val argb = sample(bitmap, trim)
        val actual = Color.alpha(argb)
        assertTrue(
            "$design level $level $kind track trim=$trim expected alpha=$expected but actual " +
                "alpha=$actual argb=${hex(argb)} (track must not be opaque 255)",
            actual != 255
        )
        assertTrue(
            "$design level $level $kind track trim=$trim expected alpha=$expected ±1 but actual " +
                "alpha=$actual argb=${hex(argb)}",
            abs(actual - expected) <= 1
        )
    }

    private fun assertFill(
        design: String,
        level: Int,
        kind: String,
        trim: Float,
        bitmap: Bitmap,
        visual: DuoVisual
    ) {
        val expectedArgb = visual.tint
        val argb = sample(bitmap, trim)
        assertEquals(
            "$design level $level $kind fill trim=$trim expected alpha=${Color.alpha(expectedArgb)} " +
                "but actual alpha=${Color.alpha(argb)} argb=${hex(argb)}",
            Color.alpha(expectedArgb),
            Color.alpha(argb)
        )
        assertEquals(
            "$design level $level $kind fill trim=$trim expected rgb=${hex(expectedArgb)} " +
                "but actual argb=${hex(argb)}",
            expectedArgb and 0x00FFFFFF,
            argb and 0x00FFFFFF
        )
    }

    /** The alpha the painter binds: `((Color.alpha(fgColor) * trackOpacity).toInt())`. */
    private fun expectedTrackAlpha(visual: DuoVisual): Int =
        ((Color.alpha(visual.fgColor) * visual.trackOpacity).toInt()).coerceIn(0, 255)

    // -------------------------------------------------------------------------------- sampling

    /**
     * The unfilled part of the track as (kind, trim fraction) pairs.
     *
     * classic: each half's gap is `arc - fill`; sample its midpoint, in the middle of the track.
     * dual: the fixed track is `[BATTERY_LINE_START, BATTERY_LINE_END]` and the fill starts at the
     * level-derived `batteryLineStart`; sample the uncovered span's midpoint.
     */
    private fun trackSamples(design: String, visual: DuoVisual): List<Pair<String, Float>> {
        val samples = ArrayList<Pair<String, Float>>()
        if (design == "classic") {
            val leftGap = visual.leftArc - visual.trimLeftEnd
            if (leftGap > MIN_SAMPLE) {
                samples.add("left" to (RingGeometry.LEFT_START + visual.trimLeftEnd + leftGap / 2f))
            }
            val rightGap = visual.rightArc - visual.trimRightEnd
            if (rightGap > MIN_SAMPLE) {
                samples.add(
                    "right" to (RingGeometry.RIGHT_START + visual.trimRightEnd + rightGap / 2f)
                )
            }
        } else {
            val fillStart = visual.batteryLineStart
            if (fillStart - RingGeometry.BATTERY_LINE_START > MIN_SAMPLE) {
                samples.add(
                    "line" to (RingGeometry.BATTERY_LINE_START + fillStart) / 2f
                )
            }
        }
        return samples
    }

    /** The midpoint of each painted fill longer than [MIN_SAMPLE]; always present at level 100. */
    private fun fillSamples(design: String, visual: DuoVisual): List<Pair<String, Float>> {
        val samples = ArrayList<Pair<String, Float>>()
        if (design == "classic") {
            if (visual.trimLeftEnd > MIN_SAMPLE) {
                samples.add(
                    "left" to (RingGeometry.LEFT_START + visual.trimLeftEnd / 2f)
                )
            }
            if (visual.trimRightEnd > MIN_SAMPLE) {
                samples.add(
                    "right" to (RingGeometry.RIGHT_START + visual.trimRightEnd / 2f)
                )
            }
        } else {
            if (RingGeometry.BATTERY_LINE_END - visual.batteryLineStart > MIN_SAMPLE) {
                samples.add(
                    "line" to (visual.batteryLineStart + RingGeometry.BATTERY_LINE_END) / 2f
                )
            }
        }
        return samples
    }

    /** Trim fraction -> pixel ARGB, on the ring's centre line. */
    private fun sample(bitmap: Bitmap, trim: Float): Int {
        val scale = W / RingGeometry.ARTBOARD_SIZE
        val cx = W / 2f
        val cy = H * RingGeometry.RING_CENTER_Y / RingGeometry.ARTBOARD_HEIGHT
        val radius = RingGeometry.RING_RADIUS * scale
        val radians = Math.toRadians((270f + 360f * trim).toDouble())
        val x = (cx + radius * cos(radians)).roundToInt().coerceIn(0, W - 1)
        val y = (cy + radius * sin(radians)).roundToInt().coerceIn(0, H - 1)
        return bitmap.getPixel(x, y)
    }

    // ------------------------------------------------------------------------------- rendering

    /**
     * Renders the real painter at [level] onto a TRANSPARENT bitmap, exactly as the status bar does
     * (measure/layout/draw). The visual fed to the painter is returned so the assertions read the
     * same trims the painter used.
     */
    private fun render(designStyle: String, level: Int): Pair<Bitmap, DuoVisual> {
        val visual = DuoMapping.visual(
            level = level,
            charging = false,
            saver = false,
            showPercent = true,
            wifiLevel = 3,
            cellLevel = 4,
            airplane = false
        )
        val view = DuoCanvasView(context, DuoPart.ALL, designStyle)
        view.start()
        view.render(visual)
        view.measure(
            View.MeasureSpec.makeMeasureSpec(W, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(H, View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, W, H)
        val bitmap = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        view.teardown()
        return bitmap to visual
    }

    private fun hex(color: Int): String = "0x" + Integer.toHexString(color)
}
