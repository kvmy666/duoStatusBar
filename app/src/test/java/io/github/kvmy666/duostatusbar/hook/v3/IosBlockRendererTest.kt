package io.github.kvmy666.duostatusbar.hook.v3

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.os.BatteryManager
import io.github.kvmy666.duostatusbar.hook.IosBatteryState
import io.github.kvmy666.duostatusbar.hook.IosGeometry
import io.github.kvmy666.duostatusbar.hook.IosMapping
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/**
 * Robolectric NATIVE raster of [IosBlockRenderer]: every piece leaves ink in its own ink box, the
 * battery keeps the measured [IosMapping] state colours, the no-service X is drawn only over the
 * affected SIM row, the outside percentage adds digit ink left of the battery and alpha 0 is silent.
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
    fun `outside percentage adds digit ink left of the battery`() {
        val state = state(level = 80)
        val outside = metrics(state, percentInside = false)
        val inside = metrics(state, percentInside = true)
        assertNull(inside.percentRect)
        val rect = requireNotNull(outside.percentRect)
        assertEquals("80", outside.percentText)
        val bitmap = render(state, outside, percentInside = false)
        assertTrue("percentage box is blank", ink(bitmap, rect) > 20)
    }

    @Test
    fun `alpha zero draws nothing`() {
        val state = state(sims = listOf(sim(1, 3), sim(2, 2)))
        val bitmap = render(state, metrics(state), percentInside = true, alpha = 0f)
        assertEquals(0, ink(bitmap, RectF(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat())))
    }
}
