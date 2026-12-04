package io.github.kvmy666.duostatusbar.hook.v3

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.os.BatteryManager
import io.github.kvmy666.duostatusbar.hook.IosBatteryState
import io.github.kvmy666.duostatusbar.hook.IosGeometry
import io.github.kvmy666.duostatusbar.hook.IosLabelGlyphs
import io.github.kvmy666.duostatusbar.hook.IosMapping
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Robolectric NATIVE raster of [IosBlockRenderer]: every piece leaves ink in its own ink box, the
 * battery keeps the measured [IosMapping] state colours, the no-service X is drawn only over the
 * affected SIM row, percentage OFF adds no ink left of the battery and alpha 0 is silent.
 *
 * Backgrounds are white; bitmaps stay small (the geometry is ~250x60 at inkPx 40). The shapes and
 * colours are the existing [io.github.kvmy666.duostatusbar.hook.IosGlyphRenderer] output, so this test
 * verifies composition/placement, not a new glyph.
 *
 * UNVERIFIED: iPhone pixel parity of the composed block (no v3 device capture yet).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IosBlockRendererTest {

    private val tint = 0xFF000000.toInt()

    private fun sim(
        slot: Int,
        level: Int,
        service: IosV3Service = IosV3Service.IN_SERVICE
    ) = IosV3Sim(slot = slot, subId = slot, level = level, service = service, dataSub = slot == 1)

    private fun state(
        sims: List<IosV3Sim> = listOf(sim(1, 3)),
        level: Int = 60,
        charging: Boolean = false,
        plugged: Boolean = false,
        powerSave: Boolean = false,
        status: Int = 3,
        wifi: IosV3Wifi = IosV3Wifi(3, IosV3WifiState.VALIDATED)
    ) = IosV3BlockState(
        surface = IosV3Surface.HOME,
        battery = IosV3Battery(
            level = level,
            charging = charging,
            plugged = plugged,
            low = level <= 20,
            powerSave = powerSave,
            status = status
        ),
        sims = sims,
        wifi = wifi,
        dataLabel = "4G",
        airplane = false,
        tint = tint
    )

    private fun metrics(
        state: IosV3BlockState,
        percentInside: Boolean = true,
        inkPx: Float = 40f
    ) = IosBlockGeometry.measure(state, inkPx, 1f, IosV3LayoutConfig(), percentInside)

    private fun render(
        state: IosV3BlockState,
        metrics: IosV3Metrics,
        percentInside: Boolean = true,
        lowThreshold: Int = 20,
        alpha: Float = 1f
    ): Bitmap {
        val bitmap = Bitmap.createBitmap(
            metrics.drawWidth.coerceAtLeast(1),
            metrics.drawHeight.coerceAtLeast(1),
            Bitmap.Config.ARGB_8888
        )
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        IosBlockRenderer.draw(canvas, state, metrics, lowThreshold, percentInside, alpha)
        return bitmap
    }

    private fun ink(bitmap: Bitmap, rect: RectF): Int {
        val left = rect.left.toInt().coerceIn(0, bitmap.width)
        val top = rect.top.toInt().coerceIn(0, bitmap.height)
        val right = rect.right.toInt().coerceIn(0, bitmap.width)
        val bottom = rect.bottom.toInt().coerceIn(0, bitmap.height)
        var count = 0
        for (y in top until bottom) {
            for (x in left until right) {
                val c = bitmap.getPixel(x, y)
                val lum = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000
                if (lum < 240) count++
            }
        }
        return count
    }

    /** Tight drawn-ink bounds inside the [xFrom, xTo) columns, or null when nothing was drawn. */
    private data class InkBounds(val top: Int, val bottom: Int) {
        val height: Int get() = bottom - top + 1
    }

    private fun inkBounds(bitmap: Bitmap, xFrom: Float, xTo: Float): InkBounds? {
        val left = floor(xFrom).toInt().coerceIn(0, bitmap.width - 1)
        val right = ceil(xTo).toInt().coerceIn(left + 1, bitmap.width)
        var top = Int.MAX_VALUE
        var bottom = Int.MIN_VALUE
        for (y in 0 until bitmap.height) {
            for (x in left until right) {
                val c = bitmap.getPixel(x, y)
                val lum = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000
                if (lum < 240) {
                    if (y < top) top = y
                    if (y > bottom) bottom = y
                }
            }
        }
        return if (bottom < top) null else InkBounds(top, bottom)
    }

    /** Tight drawn-ink height of [label] in artboard units, from the same paths the renderer draws. */
    private fun tracedLabelInkHeight(label: String): Float {
        val union = android.graphics.Path()
        var pen = IosGeometry.Wifi.ARTBOARD_MARGIN
        for (ch in label) {
            val glyph = IosLabelGlyphs.glyph(ch) ?: continue
            union.addPath(IosLabelGlyphs.buildPath(glyph, pen, IosGeometry.DataLabel.TOP))
            pen += glyph.advance
        }
        val bounds = RectF()
        union.computeBounds(bounds, true)
        return bounds.height()
    }

    private fun hasColor(bitmap: Bitmap, rect: RectF, expected: Int, tolerance: Int = 30): Boolean {
        val left = rect.left.toInt().coerceIn(0, bitmap.width)
        val top = rect.top.toInt().coerceIn(0, bitmap.height)
        val right = rect.right.toInt().coerceIn(0, bitmap.width)
        val bottom = rect.bottom.toInt().coerceIn(0, bitmap.height)
        for (y in top until bottom) {
            for (x in left until right) {
                val c = bitmap.getPixel(x, y)
                if (abs(Color.red(c) - Color.red(expected)) <= tolerance &&
                    abs(Color.green(c) - Color.green(expected)) <= tolerance &&
                    abs(Color.blue(c) - Color.blue(expected)) <= tolerance
                ) {
                    return true
                }
            }
        }
        return false
    }

    @Test
    fun `every piece leaves ink inside its own ink box`() {
        val state = state(sims = listOf(sim(1, 3), sim(2, 2)))
        val metrics = metrics(state)
        val bitmap = render(state, metrics)
        for (piece in metrics.pieces) {
            assertTrue(
                "piece ${piece.piece} drew no ink in ${piece.inkRect}",
                ink(bitmap, piece.inkRect) > 100
            )
        }
    }

    @Test
    fun `data label pixel height follows the V2 cap over body ratio against the cell`() {
        val inkPx = 100f
        val state = state(wifi = IosV3Wifi(0, IosV3WifiState.OFF))
        val metrics = metrics(state, percentInside = true, inkPx = inkPx)
        val cellRect = metrics.pieces.first { it.piece == IosV3Piece.CELL }.inkRect
        val labelRect = metrics.pieces.first { it.piece == IosV3Piece.WIFI }.inkRect
        val bitmap = render(state, metrics)
        val cellInk = requireNotNull(inkBounds(bitmap, cellRect.left, cellRect.right))
        val labelInk = requireNotNull(inkBounds(bitmap, labelRect.left, labelRect.right))
        // Geometry sizes the label by V2: CAP_HEIGHT / BODY_H x base ink (IosSlotLayout.kt:451-455).
        val v2NominalRatio = IosGeometry.DataLabel.CAP_HEIGHT / IosGeometry.Battery.BODY_H
        assertEquals(inkPx * v2NominalRatio, labelRect.height(), 0.5f)
        // The V2 artboard scale is baseInkPx / BODY_H; the traced "5G" path overshoots its nominal cap
        // (5G = 75.06 units, cap = 71.4), so the drawn ink is the same V2 scale x the real path extent.
        val tracedLabelH = tracedLabelInkHeight("5G")
        val expectedLabelH = tracedLabelH * (inkPx / IosGeometry.Battery.BODY_H)
        val expectedRatio = expectedLabelH / cellInk.height
        val actualRatio = labelInk.height.toFloat() / cellInk.height
        println(
            "R31h label pixel: labelH=${labelInk.height} cellH=${cellInk.height} " +
                "ratio=$actualRatio expected=$expectedRatio nominal=${inkPx * v2NominalRatio} " +
                "(photo 19476d28-image.jpg)"
        )
        assertEquals(expectedRatio, actualRatio, 0.03f)
        assertEquals(expectedLabelH, labelInk.height.toFloat(), 2f)
        // The old Wi-Fi-sized label (0.944 x ink) would be much taller than this.
        val oldLabelH = tracedLabelH * 0.944f * inkPx / IosGeometry.DataLabel.CAP_HEIGHT
        assertTrue(
            "label is still Wi-Fi sized",
            actualRatio < oldLabelH / cellInk.height - 0.1f
        )
        bitmap.recycle()
    }

    @Test
    fun `normal wifi glyph pixel keeps the 0_944 ratio`() {
        val inkPx = 100f
        val state = state(wifi = IosV3Wifi(2, IosV3WifiState.VALIDATED))
        val metrics = metrics(state, percentInside = true, inkPx = inkPx)
        val cellRect = metrics.pieces.first { it.piece == IosV3Piece.CELL }.inkRect
        val wifiRect = metrics.pieces.first { it.piece == IosV3Piece.WIFI }.inkRect
        val bitmap = render(state, metrics)
        val cellInk = requireNotNull(inkBounds(bitmap, cellRect.left, cellRect.right))
        val wifiInk = requireNotNull(inkBounds(bitmap, wifiRect.left, wifiRect.right))
        val actualRatio = wifiInk.height.toFloat() / cellInk.height
        val expectedRatio = 0.944f * inkPx / cellInk.height
        println("R31h wifi pixel: wifiH=${wifiInk.height} cellH=${cellInk.height} ratio=$actualRatio")
        assertEquals(expectedRatio, actualRatio, 0.04f)
        bitmap.recycle()
    }

    @Test
    fun `charging battery draws the measured green`() {
        val state = state(level = 60, charging = true, plugged = true, status = 2)
        val metrics = metrics(state, percentInside = false)
        val battery = metrics.pieces.first { it.piece == IosV3Piece.BATTERY }.inkRect
        val fill = RectF(battery.left, battery.top, battery.left + battery.width() * 0.5f, battery.bottom)
        assertTrue(hasColor(render(state, metrics, percentInside = false), fill, IosMapping.COLOR_CHARGING))
    }

    @Test
    fun `power-save battery draws the measured yellow`() {
        val state = state(level = 60, powerSave = true, status = 3)
        val metrics = metrics(state, percentInside = false)
        val battery = metrics.pieces.first { it.piece == IosV3Piece.BATTERY }.inkRect
        val fill = RectF(battery.left, battery.top, battery.left + battery.width() * 0.5f, battery.bottom)
        assertTrue(hasColor(render(state, metrics, percentInside = false), fill, IosMapping.COLOR_SAVER))
    }

    @Test
    fun `low battery draws the measured red`() {
        val state = state(level = 10, status = 3)
        val metrics = metrics(state, percentInside = false)
        val battery = metrics.pieces.first { it.piece == IosV3Piece.BATTERY }.inkRect
        val fill = RectF(battery.left, battery.top, battery.left + battery.width() * 0.5f, battery.bottom)
        assertTrue(hasColor(render(state, metrics, percentInside = false), fill, IosMapping.COLOR_LOW))
    }

    @Test
    fun `a full plugged battery is neutral with no bolt`() {
        // Design §1 line 55: no bolt at full, however the platform reports it as plugged.
        val state = state(
            level = 100,
            plugged = true,
            status = BatteryManager.BATTERY_STATUS_FULL
        )
        val visual = IosBlockRenderer.batteryVisual(state, lowThreshold = 20, percentInside = true)
        assertEquals(IosBatteryState.NORMAL, visual.batteryState)
        assertEquals(tint, visual.batteryFillColor)
        assertEquals(0f, visual.boltOpacity, 0f)
    }

    @Test
    fun `charging below 100 is green with a bolt`() {
        val state = state(
            level = 50,
            charging = true,
            plugged = true,
            status = BatteryManager.BATTERY_STATUS_CHARGING
        )
        val visual = IosBlockRenderer.batteryVisual(state, lowThreshold = 20, percentInside = true)
        assertEquals(IosBatteryState.CHARGING, visual.batteryState)
        assertEquals(IosMapping.COLOR_CHARGING, visual.batteryFillColor)
        assertEquals(1f, visual.boltOpacity, 0f)
    }

    @Test
    fun `plugged but not charging below 100 stays grey with a bolt`() {
        val state = state(
            level = 50,
            plugged = true,
            status = BatteryManager.BATTERY_STATUS_NOT_CHARGING
        )
        val visual = IosBlockRenderer.batteryVisual(state, lowThreshold = 20, percentInside = true)
        assertEquals(IosBatteryState.PLUGGED_NOT_CHARGING, visual.batteryState)
        assertEquals(IosMapping.COLOR_PLUGGED_NOT_CHARGING, visual.batteryFillColor)
        assertEquals(1f, visual.boltOpacity, 0f)
    }

    @Test
    fun `low and power-save states are unchanged`() {
        val low = IosBlockRenderer.batteryVisual(
            state(level = 10, status = BatteryManager.BATTERY_STATUS_DISCHARGING),
            lowThreshold = 20,
            percentInside = true
        )
        assertEquals(IosBatteryState.LOW, low.batteryState)
        assertEquals(IosMapping.COLOR_LOW, low.batteryFillColor)
        val saver = IosBlockRenderer.batteryVisual(
            state(level = 60, powerSave = true),
            lowThreshold = 20,
            percentInside = true
        )
        assertEquals(IosBatteryState.SAVER, saver.batteryState)
        assertEquals(IosMapping.COLOR_SAVER, saver.batteryFillColor)
    }

    @Test
    fun `no-service X is drawn only over the no-service SIM row`() {
        val cellOnly: (IosV3BlockState) -> IosV3Metrics = { st ->
            val full = metrics(st, percentInside = true, inkPx = 60f)
            full.copy(pieces = listOf(full.pieces.first { it.piece == IosV3Piece.CELL }))
        }
        val noService = state(sims = listOf(sim(1, 3, IosV3Service.NO_SERVICE), sim(2, 2)))
        val inService = state(sims = listOf(sim(1, 3), sim(2, 2)))
        val a = cellOnly(noService)
        val b = cellOnly(inService)
        val inkRect = a.pieces[0].inkRect
        val unit = inkRect.height() / IosGeometry.Cell.DUAL_BLOCK_H
        val barRow = RectF(inkRect.left, inkRect.top, inkRect.right, inkRect.top + IosGeometry.Cell.DUAL_ROW_H * unit)
        val dotTop = inkRect.top + (IosGeometry.Cell.DOT_TOP - IosGeometry.Cell.TOP) * unit
        val dotRow = RectF(inkRect.left, dotTop, inkRect.right, inkRect.bottom)

        val bitmapA = render(noService, a)
        val bitmapB = render(inService, b)
        assertTrue(
            "SIM 1 bar row was not marked",
            ink(bitmapA, barRow) > ink(bitmapB, barRow) + 20
        )
        assertTrue(
            "SIM 2 dot row must stay unmarked",
            abs(ink(bitmapA, dotRow) - ink(bitmapB, dotRow)) <= 5
        )
    }

    @Test
    fun `unknown service never gets a no-service X`() {
        val cellOnly: (IosV3BlockState) -> IosV3Metrics = { st ->
            val full = metrics(st, percentInside = true, inkPx = 60f)
            full.copy(pieces = listOf(full.pieces.first { it.piece == IosV3Piece.CELL }))
        }
        val unknown = state(sims = listOf(sim(1, 3, IosV3Service.UNKNOWN)))
        val inService = state(sims = listOf(sim(1, 3)))
        val a = cellOnly(unknown)
        val b = cellOnly(inService)
        val bitmapA = render(unknown, a)
        val bitmapB = render(inService, b)
        assertTrue(abs(ink(bitmapA, a.pieces[0].inkRect) - ink(bitmapB, b.pieces[0].inkRect)) <= 2)
    }

    @Test
    fun `percentage off draws no level-dependent ink left of the battery`() {
        val high = state(level = 80)
        val low = state(level = 20)
        val highMetrics = metrics(high, percentInside = false)
        val lowMetrics = metrics(low, percentInside = false)
        assertEquals(highMetrics.drawWidth, lowMetrics.drawWidth)
        assertEquals(highMetrics.drawHeight, lowMetrics.drawHeight)
        val batteryLeft = floor(
            highMetrics.pieces.first { it.piece == IosV3Piece.BATTERY }.inkRect.left
        ).toInt().coerceAtLeast(0)
        val a = render(high, highMetrics, percentInside = false)
        val b = render(low, lowMetrics, percentInside = false)
        for (y in 0 until a.height) {
            for (x in 0 until batteryLeft) {
                assertEquals(
                    "pixel ($x,$y) left of the battery depends on the level",
                    a.getPixel(x, y),
                    b.getPixel(x, y)
                )
            }
        }
        a.recycle()
        b.recycle()
    }

    @Test
    fun `alpha zero draws nothing`() {
        val state = state(sims = listOf(sim(1, 3), sim(2, 2)))
        val bitmap = render(state, metrics(state), percentInside = true, alpha = 0f)
        assertEquals(0, ink(bitmap, RectF(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat())))
    }
}
