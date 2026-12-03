package io.github.kvmy666.duostatusbar.hook.v3

import io.github.kvmy666.duostatusbar.hook.IosCellMode
import io.github.kvmy666.duostatusbar.hook.IosCellRole
import io.github.kvmy666.duostatusbar.hook.IosGeometry
import io.github.kvmy666.duostatusbar.hook.IosIconKind
import io.github.kvmy666.duostatusbar.hook.IosWifiSlot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.ceil

/**
 * Pure geometry for the v3 block: order CELL -> WIFI/label -> BATTERY, one centre line, ink heights
 * from the contract (`.pm/out-r29/contract.md` §Rendering; `.pm/out-r26/design.md` §8) and the measured
 * gap constants [IosGeometry.Strip] scaled by the battery body (`IosSlotLayout` row 63 px / 44.4 ink
 * at 1272, `hook/IosSlotLayout.kt:60-71`).
 *
 * Robolectric only supplies the real `android.graphics.RectF` (the plain unit-test stub returns 0 for
 * every rect method); the geometry itself is pure and calls no Android API beyond `RectF`.
 *
 * UNVERIFIED: iPhone pixel parity of the composed block (no v3 device capture yet).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosBlockGeometryTest {

    private val tint = 0xFF000000.toInt()

    private fun sim(
        slot: Int,
        level: Int,
        service: IosV3Service = IosV3Service.IN_SERVICE
    ) = IosV3Sim(slot = slot, subId = slot, level = level, service = service, dataSub = slot == 1)

    private fun state(
        sims: List<IosV3Sim> = listOf(sim(1, 3)),
        wifi: IosV3Wifi = IosV3Wifi(0, IosV3WifiState.OFF),
        dataLabel: String? = "4G",
        level: Int = 80,
        powerSave: Boolean = false
    ) = IosV3BlockState(
        surface = IosV3Surface.HOME,
        battery = IosV3Battery(
            level = level,
            charging = false,
            plugged = false,
            low = level <= 20,
            powerSave = powerSave,
            status = 3
        ),
        sims = sims,
        wifi = wifi,
        dataLabel = dataLabel,
        airplane = false,
        tint = tint
    )

    private fun measure(
        block: IosV3BlockState = state(),
        inkPx: Float = 40f,
        density: Float = 2f,
        config: IosV3LayoutConfig = IosV3LayoutConfig(),
        percentInside: Boolean = false
    ) = IosBlockGeometry.measure(block, inkPx, density, config, percentInside)

    @Test
    fun `order is CELL then WIFI then BATTERY with positive ink gaps`() {
        val m = measure(state(wifi = IosV3Wifi(2, IosV3WifiState.VALIDATED)), percentInside = true)
        assertEquals(
            listOf(IosV3Piece.CELL, IosV3Piece.WIFI, IosV3Piece.BATTERY),
            m.pieces.map { it.piece }
        )
        assertEquals(
            listOf(IosIconKind.CELL, IosIconKind.WIFI, IosIconKind.BATTERY),
            m.pieces.map { it.kind }
        )
        val cell = m.pieces[0].inkRect
        val wifi = m.pieces[1].inkRect
        val battery = m.pieces[2].inkRect
        assertEquals(IosGeometry.Strip.CELL_WIFI_GAP * 0.4f, wifi.left - cell.right, 0.05f)
        assertEquals(IosGeometry.Strip.WIFI_BATTERY_GAP * 0.4f, battery.left - wifi.right, 0.05f)
        assertTrue(m.drawWidth > m.drawHeight)
        assertTrue(m.drawHeight >= battery.height())
    }

    @Test
    fun `battery ink height is exactly inkPx and every ink shares one centre line`() {
        val m = measure(state(wifi = IosV3Wifi(3, IosV3WifiState.VALIDATED)))
        assertEquals(40f, m.batteryBodyPx, 0.001f)
        val battery = m.pieces.first { it.piece == IosV3Piece.BATTERY }.inkRect
        assertEquals(40f, battery.height(), 0.001f)
        val centres = m.pieces.map { (it.inkRect.top + it.inkRect.bottom) / 2f }
        assertEquals(centres[0], centres[1], 0.001f)
        assertEquals(centres[0], centres[2], 0.001f)
        // Contract ink ratios: cell 1.033H, wifi/label 0.944H.
        assertEquals(40f * 1.033f, m.pieces[0].inkRect.height(), 0.01f)
        assertEquals(40f * 0.944f, m.pieces[1].inkRect.height(), 0.01f)
    }

    @Test
    fun `data label uses the V2 cap over body ratio not the wifi ratio`() {
        val inkPx = 40f
        val m = measure(
            state(wifi = IosV3Wifi(0, IosV3WifiState.OFF), dataLabel = "5G"),
            inkPx = inkPx,
            percentInside = true
        )
        val cell = m.pieces.first { it.piece == IosV3Piece.CELL }.inkRect
        val label = m.pieces.first { it.piece == IosV3Piece.WIFI }.inkRect
        // The V2 rule: label ink = CAP_HEIGHT / BODY_H x base ink (IosSlotLayout.kt:451-455).
        val v2Ratio = IosGeometry.DataLabel.CAP_HEIGHT / IosGeometry.Battery.BODY_H
        assertEquals(inkPx * v2Ratio, label.height(), 0.5f)
        val cellRatio = cell.height() / inkPx
        assertEquals(v2Ratio / cellRatio, label.height() / cell.height(), 0.001f)
        // Not the old Wi-Fi 0.944 ratio, which was ~32 % larger than V2.
        assertTrue(label.height() / cell.height() < 0.944f / cellRatio)
        // The smaller label still sits after the cell with no overlap; the height scales its width.
        assertTrue("label must not overlap the cell", label.left > cell.right)
        assertTrue("label ink height is below the old Wi-Fi size", label.height() < 0.944f * inkPx)
    }

    @Test
    fun `normal wifi glyph keeps the 0_944 ratio`() {
        val inkPx = 40f
        val m = measure(
            state(wifi = IosV3Wifi(2, IosV3WifiState.VALIDATED), dataLabel = "5G"),
            inkPx = inkPx,
            percentInside = true
        )
        val middle = m.pieces.first { it.piece == IosV3Piece.WIFI }
        assertEquals(0.944f, middle.inkRect.height() / inkPx, 0.001f)
    }

    @Test
    fun `dual SIM is one stacked cell with SIM1 bars and SIM2 dots`() {
        val m = measure(state(sims = listOf(sim(1, 3), sim(2, 1))))
        val cell = m.pieces.first { it.piece == IosV3Piece.CELL }
        assertEquals(IosIconKind.CELL, cell.kind)
        assertEquals(IosCellMode.DUAL, cell.visual.cellMode)
        assertEquals(IosCellRole.BOTH, cell.visual.cellRole)
        assertEquals(3f, cell.visual.cellBars, 0f)
        assertEquals(1f, cell.visual.cellDots, 0f)
    }

    @Test
    fun `single SIM is SINGLE DATA with SIM1 bars`() {
        val m = measure(state(sims = listOf(sim(1, 4))))
        val cell = m.pieces.first { it.piece == IosV3Piece.CELL }
        assertEquals(IosCellMode.SINGLE, cell.visual.cellMode)
        assertEquals(IosCellRole.DATA, cell.visual.cellRole)
        assertEquals(4f, cell.visual.cellBars, 0f)
        assertEquals(0f, cell.visual.cellDots, 0f)
    }

    @Test
    fun `validated Wi-Fi wins the middle slot`() {
        val m = measure(state(wifi = IosV3Wifi(2, IosV3WifiState.VALIDATED), dataLabel = "5G"))
        val middle = m.pieces[1]
        assertEquals(IosIconKind.WIFI, middle.kind)
        assertTrue(middle.visual.wifiSlot is IosWifiSlot.Wifi)
        assertEquals(2f, middle.visual.wifiLevel, 0f)
    }

    @Test
    fun `unvalidated Wi-Fi falls back to a supported data label`() {
        val m = measure(state(wifi = IosV3Wifi(3, IosV3WifiState.ON_UNVALIDATED), dataLabel = "5G"))
        val middle = m.pieces[1]
        assertEquals(IosV3Piece.WIFI, middle.piece)
        assertEquals(IosWifiSlot.DataType("5G"), middle.visual.wifiSlot)
    }

    @Test
    fun `label gaps are ink gaps from Strip`() {
        val m = measure(state(wifi = IosV3Wifi(0, IosV3WifiState.OFF), dataLabel = "5G"), percentInside = true)
        val cell = m.pieces[0].inkRect
        val label = m.pieces[1].inkRect
        val battery = m.pieces[2].inkRect
        assertEquals(IosGeometry.Strip.CELL_LABEL_GAP * 0.4f, label.left - cell.right, 0.05f)
        assertEquals(IosGeometry.Strip.LABEL_BATTERY_GAP * 0.4f, battery.left - label.right, 0.05f)
    }

    @Test
    fun `unsupported or absent data label omits the middle piece entirely`() {
        val unsupported = measure(
            state(wifi = IosV3Wifi(0, IosV3WifiState.OFF), dataLabel = "LTE+"),
            percentInside = true
        )
        assertEquals(listOf(IosV3Piece.CELL, IosV3Piece.BATTERY), unsupported.pieces.map { it.piece })
        val absent = measure(
            state(wifi = IosV3Wifi(0, IosV3WifiState.OFF), dataLabel = null),
            percentInside = true
        )
        assertEquals(listOf(IosV3Piece.CELL, IosV3Piece.BATTERY), absent.pieces.map { it.piece })
        // No hole: a single measured cell-battery gap remains.
        assertEquals(
            IosGeometry.Strip.CELL_WIFI_GAP * 0.4f,
            absent.pieces[1].inkRect.left - absent.pieces[0].inkRect.right,
            0.05f
        )
    }

    @Test
    fun `percentage inside reserves nothing`() {
        val m = measure(percentInside = true)
        assertNull(m.percentRect)
        assertNull(m.percentText)
    }

    @Test
    fun `percentage outside reserves a digit box left of the battery`() {
        val m = measure(state(level = 80), percentInside = false)
        assertEquals("80", m.percentText)
        val rect = requireNotNull(m.percentRect)
        val battery = m.pieces.first { it.piece == IosV3Piece.BATTERY }.inkRect
        // Cap 0.5H and gap 0.25H (contract §Rendering).
        assertEquals(0.5f * 40f, rect.height(), 0.01f)
        assertEquals(0.25f * 40f, battery.left - rect.right, 0.01f)
        assertTrue(rect.left >= 0f)
    }

    @Test
    fun `outside percentage is vertically centred on the battery ink`() {
        val m = measure(state(level = 80), inkPx = 40f, percentInside = false)
        val rect = requireNotNull(m.percentRect)
        val battery = m.pieces.first { it.piece == IosV3Piece.BATTERY }.inkRect
        assertEquals(battery.centerY(), rect.centerY(), 0.01f)
        assertEquals(0.25f * 40f, battery.left - rect.right, 0.01f)
        assertTrue(rect.right <= battery.left)
    }

    @Test
    fun `advanced per-piece offset moves only that piece`() {
        val base = measure(percentInside = true)
        val moved = measure(
            percentInside = true,
            density = 2f,
            config = IosV3LayoutConfig(
                simple = false,
                pieces = mapOf(IosV3Piece.WIFI to IosV3PieceConfig(dxDp = 4f, dyDp = 2f))
            )
        )
        val baseCell = base.pieces.first { it.piece == IosV3Piece.CELL }.inkRect
        val movedCell = moved.pieces.first { it.piece == IosV3Piece.CELL }.inkRect
        assertEquals(baseCell, movedCell)
        val baseBattery = base.pieces.first { it.piece == IosV3Piece.BATTERY }.inkRect
        val movedBattery = moved.pieces.first { it.piece == IosV3Piece.BATTERY }.inkRect
        assertEquals(baseBattery, movedBattery)
        val baseWifi = base.pieces.first { it.piece == IosV3Piece.WIFI }.inkRect
        val movedWifi = moved.pieces.first { it.piece == IosV3Piece.WIFI }.inkRect
        assertEquals(8f, movedWifi.left - baseWifi.left, 0.01f)
        assertEquals(4f, movedWifi.top - baseWifi.top, 0.01f)
    }

    @Test
    fun `advanced per-piece scale changes only that piece height`() {
        val base = measure(percentInside = true)
        val scaled = measure(
            percentInside = true,
            config = IosV3LayoutConfig(
                simple = false,
                pieces = mapOf(IosV3Piece.CELL to IosV3PieceConfig(scale = 2f))
            )
        )
        val baseCell = base.pieces.first { it.piece == IosV3Piece.CELL }.inkRect
        val scaledCell = scaled.pieces.first { it.piece == IosV3Piece.CELL }.inkRect
        assertEquals(baseCell.height() * 2f, scaledCell.height(), 0.01f)
        assertEquals(baseCell.width() * 2f, scaledCell.width(), 0.01f)
        assertEquals(
            base.pieces[1].inkRect.height(),
            scaled.pieces[1].inkRect.height(),
            0.01f
        )
        assertEquals(
            base.pieces[2].inkRect.height(),
            scaled.pieces[2].inkRect.height(),
            0.01f
        )
    }

    @Test
    fun `advanced negative dx is clamped to keep a 1 px gap and order`() {
        val m = measure(
            percentInside = true,
            density = 1f,
            config = IosV3LayoutConfig(
                simple = false,
                pieces = mapOf(
                    IosV3Piece.WIFI to IosV3PieceConfig(dxDp = -1000f),
                    IosV3Piece.BATTERY to IosV3PieceConfig(dxDp = -1000f)
                )
            )
        )
        val cell = m.pieces[0].inkRect
        val wifi = m.pieces[1].inkRect
        val battery = m.pieces[2].inkRect
        assertTrue("cell/wifi crossed", wifi.left >= cell.right + 0.99f)
        assertTrue("wifi/battery crossed", battery.left >= wifi.right + 0.99f)
    }

    @Test
    fun `negative advanced offsets keep all ink inside the canvas`() {
        val m = measure(
            percentInside = false,
            density = 2f,
            config = IosV3LayoutConfig(
                simple = false,
                pieces = mapOf(
                    IosV3Piece.CELL to IosV3PieceConfig(dxDp = -10f, dyDp = -10f),
                    IosV3Piece.WIFI to IosV3PieceConfig(dxDp = -10f, dyDp = -10f),
                    IosV3Piece.BATTERY to IosV3PieceConfig(dxDp = -10f, dyDp = -10f)
                )
            )
        )
        assertEquals(
            listOf(IosV3Piece.CELL, IosV3Piece.WIFI, IosV3Piece.BATTERY),
            m.pieces.map { it.piece }
        )
        val rects = m.pieces.flatMap { listOf(it.drawRect, it.inkRect) } +
            listOfNotNull(m.percentRect)
        for (rect in rects) {
            assertTrue("negative left: ${rect.left}", rect.left >= 0f)
            assertTrue("negative top: ${rect.top}", rect.top >= 0f)
            assertTrue("right past width: ${rect.right} > ${m.drawWidth}", rect.right <= m.drawWidth)
            assertTrue("bottom past height: ${rect.bottom} > ${m.drawHeight}", rect.bottom <= m.drawHeight)
        }
        assertEquals(ceil(rects.maxOf { it.right }).toInt(), m.drawWidth)
        assertEquals(ceil(rects.maxOf { it.bottom }).toInt(), m.drawHeight)
    }

    @Test
    fun `density converts dp offsets to rounded px`() {
        val base = measure(
            percentInside = true,
            density = 1f,
            config = IosV3LayoutConfig(simple = false)
        )
        val shifted = measure(
            percentInside = true,
            density = 2f,
            config = IosV3LayoutConfig(
                simple = false,
                pieces = mapOf(IosV3Piece.WIFI to IosV3PieceConfig(dxDp = 10f, dyDp = 5f))
            )
        )
        val baseWifi = base.pieces.first { it.piece == IosV3Piece.WIFI }.inkRect
        val shiftedWifi = shifted.pieces.first { it.piece == IosV3Piece.WIFI }.inkRect
        assertEquals(20f, shiftedWifi.left - baseWifi.left, 0.01f)
        assertEquals(10f, shiftedWifi.top - baseWifi.top, 0.01f)
    }

    @Test
    fun `simple block scale multiplies every ink height`() {
        val base = measure(percentInside = true)
        val scaled = measure(
            percentInside = true,
            config = IosV3LayoutConfig(simple = true, blockScale = 1.5f)
        )
        assertEquals(base.batteryBodyPx * 1.5f, scaled.batteryBodyPx, 0.01f)
        assertEquals(
            base.pieces[0].inkRect.height() * 1.5f,
            scaled.pieces[0].inkRect.height(),
            0.01f
        )
    }
}
