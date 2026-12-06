package io.github.kvmy666.duostatusbar.hook

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * R36b-F2: the app previews drew the ring's bottom dots outside their square box.
 *
 * The screenshot (`aa44fa29-image.jpg`) shows the Position strip and the Appear/Disappear rows with
 * the classic bottom dot row cut off. Those previews pass a square slot (32 dp position, 52 dp DND,
 * 56 dp rows) to [DuoPreview]'s Canvas fallback, but [DuoCanvasRing.drawElement] scaled by
 * `width / 120` as if the slot were always the 120:136 artboard; on a square the drawing is taller
 * than the box, so the bottom dots and the bottom of the arc are clipped.
 *
 * This renders the painter directly into a bitmap (the same call [DuoCanvasView.onDraw] makes, so it
 * is the exact preview pixels) and asserts every classic bottom dot and the ring ink are inside the
 * box. It is red against the width-only scale at 32/52/56/wide boxes and green with Fit.CONTAIN.
 *
 * It also asserts the CONTAIN rule reduces to the old mapping at the exact 120:136 ratio; the
 * independent pixel gate for that is [R36bGolden149Test] (240x272, byte-for-byte).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DuoPreviewRingClipTest {

    private companion object {
        /** Same dark surface the previews paint behind the element. */
        val BG = 0xFF101014.toInt()

        /** A fully lit classic ring: cellLevel 4 makes all four bottom dots opaque. */
        const val INK_LUM = 40

        /**
         * Every preview box the owner sees, plus device-pixel equivalents of the dp sizes at a
         * representative 3x density, and the wide factory fallback. All are drawn at the bitmap size
         * the Canvas receives.
         */
        val SIZES = listOf(
            56 to 56,    // Appear/Disappear rows (DuoRivePreview, 56 dp) — the screenshot
            52 to 52,    // DND row (DuoRiveStill, 52 dp)
            32 to 32,    // Position strip (DuoRiveStill, 32 dp)
            168 to 168,  // 56 dp at 3x
            156 to 156,  // 52 dp at 3x
            96 to 96,    // 32 dp at 3x
            132 to 132,  // event simulation preview
            264 to 164,  // wide inline factory fallback slot
            240 to 272,  // the exact 120:136 artboard (golden size)
        )

        /** The exact artboard ratios; CONTAIN must be identical to the legacy width-only mapping. */
        val ARTBOARD_RATIOS = listOf(120 to 136, 240 to 272, 360 to 408, 60 to 68)
    }

    @Test
    fun `classic bottom dots and ring ink stay inside every preview box`() {
        for ((w, h) in SIZES) {
            val bitmap = render(w, h, classic = true)
            try {
                val m = contain(w, h)
                for ((i, p) in RingGeometry.CLASSIC_CELL_DOT_POSITIONS.withIndex()) {
                    val x = m.cx + p[0] * m.scale
                    val y = m.cy + p[1] * m.scale
                    val r = RingGeometry.CLASSIC_DOT_RADIUS * m.scale
                    assertTrue(
                        "${w}x${h} classic dot $i at ($x, $y) r=$r has left ink at ${x - r}",
                        x - r >= -0.5f
                    )
                    assertTrue(
                        "${w}x${h} classic dot $i at ($x, $y) r=$r has right ink at ${x + r} > $w",
                        x + r <= w + 0.5f
                    )
                    assertTrue(
                        "${w}x${h} classic dot $i at ($x, $y) r=$r has top ink at ${y - r}",
                        y - r >= -0.5f
                    )
                    assertTrue(
                        "${w}x${h} classic dot $i at ($x, $y) r=$r is cut: bottom ${y + r} > $h",
                        y + r <= h + 0.5f
                    )

                    // The dot must actually be drawn at the CONTAIN seat. The width-only scale puts
                    // it lower and larger, so the expected centre lands on background: this is the
                    // direct red for the reported clipping.
                    val centerX = x.roundToInt().coerceIn(0, w - 1)
                    val centerY = y.roundToInt().coerceIn(0, h - 1)
                    assertTrue(
                        "${w}x${h} classic dot $i is not drawn at its CONTAIN seat " +
                            "($centerX, $centerY): the old width-only scale draws it lower",
                        ink(bitmap, centerX, centerY)
                    )

                    // The lowest row of the drawn dot must carry ink too, not just fit.
                    val sampleY = (y + r - 1f).toInt().coerceIn(0, h - 1)
                    val sampleX = x.roundToInt().coerceIn(0, w - 1)
                    assertTrue(
                        "${w}x${h} classic dot $i has no ink at its bottom row " +
                            "($sampleX, $sampleY); the row was clipped",
                        ink(bitmap, sampleX, sampleY)
                    )
                }

                val ringBottom = m.cy + RingGeometry.RING_INK_RADIUS * m.scale
                assertTrue(
                    "${w}x${h} ring ink bottom $ringBottom > $h",
                    ringBottom <= h + 0.5f
                )
            } finally {
                bitmap.recycle()
            }
        }
    }

    @Test
    fun `dual battery line stays inside the square preview box too`() {
        for (size in listOf(56, 52, 96, 168)) {
            val bitmap = render(size, size, classic = false)
            try {
                val m = contain(size, size)
                // The dual battery line is the lowest ink: radius 51.5 plus half its 9.4 stroke.
                val inkRadius = RingGeometry.BATTERY_LINE_RADIUS + RingGeometry.BATTERY_LINE_STROKE / 2f
                val bottom = m.cy + inkRadius * m.scale
                assertTrue(
                    "${size}x${size} dual ring ink bottom $bottom > $size",
                    bottom <= size + 0.5f
                )
                // One unit inside the stroke's inner edge, on the bottom arc. CONTAIN puts ink
                // there; the old width-only scale puts that row above the line (background).
                val sampleY = (m.cy +
                    (RingGeometry.BATTERY_LINE_RADIUS -
                        RingGeometry.BATTERY_LINE_STROKE / 2f + 1f) * m.scale).roundToInt()
                    .coerceIn(0, size - 1)
                val sampleX = m.cx.roundToInt().coerceIn(0, size - 1)
                assertTrue(
                    "${size}x${size} dual battery line is not drawn at its CONTAIN seat " +
                        "($sampleX, $sampleY)",
                    ink(bitmap, sampleX, sampleY)
                )
            } finally {
                bitmap.recycle()
            }
        }
    }

    @Test
    fun `at the exact artboard ratio CONTAIN reduces to the legacy mapping`() {
        for ((w, h) in ARTBOARD_RATIOS) {
            val m = contain(w, h)
            assertEquals(
                "${w}x${h} scale",
                w / RingGeometry.ARTBOARD_SIZE,
                m.scale,
                0.0001f
            )
            assertEquals("${w}x${h} cx", w / 2f, m.cx, 0.0001f)
            assertEquals(
                "${w}x${h} cy",
                h * RingGeometry.RING_CENTER_Y / RingGeometry.ARTBOARD_HEIGHT,
                m.cy,
                0.0001f
            )
        }
    }

    // ----------------------------------------------------------------------------- rendering

    private fun render(w: Int, h: Int, classic: Boolean): Bitmap {
        val ring = DuoCanvasRing(classic = classic, contain = true)
        val visual = DuoMapping.visual(
            level = 100,
            charging = false,
            saver = false,
            showPercent = true,
            wifiLevel = 3,
            cellLevel = 4,
            airplane = false
        )
        val stepped = ring.step(visual, DuoPart.ALL, 0L)
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(BG)
        ring.draw(canvas, w, h, stepped, stepped.fgColor, DuoPart.ALL, 0L)
        return bitmap
    }

    /** The Rive `Fit.CONTAIN` mapping of the 120x136 artboard into a [w] × [h] box. */
    private data class Mapping(val scale: Float, val cx: Float, val cy: Float)

    private fun contain(w: Int, h: Int): Mapping {
        val scale = min(w / RingGeometry.ARTBOARD_SIZE, h / RingGeometry.ARTBOARD_HEIGHT)
        val drawW = RingGeometry.ARTBOARD_SIZE * scale
        val drawH = RingGeometry.ARTBOARD_HEIGHT * scale
        return Mapping(
            scale = scale,
            cx = (w - drawW) / 2f + drawW / 2f,
            cy = (h - drawH) / 2f + RingGeometry.RING_CENTER_Y * scale
        )
    }

    private fun ink(bitmap: Bitmap, x: Int, y: Int): Boolean {
        val px = bitmap.getPixel(
            x.coerceIn(0, bitmap.width - 1),
            y.coerceIn(0, bitmap.height - 1)
        )
        val lum = (Color.red(px) * 299 + Color.green(px) * 587 + Color.blue(px) * 114) / 1000
        return lum > INK_LUM
    }
}
