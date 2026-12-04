package io.github.kvmy666.duostatusbar.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure preview-geometry model for the per-surface iOS live preview (R29 lane 2).
 *
 * The real dump format is copied from
 * `app/src/test/resources/replay/oxygenos-217-ios-full.txt:4393`
 * (`slots home: battery(...) wifi(...) cell(...)`).
 */
class IosV3GeometryTest {

    // replay/oxygenos-217-ios-full.txt:4393
    private val homeLine =
        "    slots home: battery(outer=89x63 leaf=72x35) wifi(outer=63x63 leaf=46x35) " +
            "cell(outer=124x63 leaf=50x35 label=41x33)"

    private val shadeLine =
        "    slots shade_window: cell(outer=124x63 leaf=50x35 label=41x33) " +
            "cell(outer=124x63 leaf=50x35 label=41x33) battery(outer=89x63 leaf=72x35) " +
            "wifi(outer=63x63 leaf=46x35) cell(outer=124x63 leaf=50x35 label=41x33) " +
            "battery(outer=89x63 leaf=72x35)"

    private val qsLine = "    slots OplusQSRootView: battery(outer=89x63 leaf=72x35)"

    private fun geometry(): Map<IosV3PreviewPiece, IosV3SlotGeometry> = mapOf(
        IosV3PreviewPiece.CELL to IosV3SlotGeometry(outerWidthPx = 124, leafWidthPx = 50),
        IosV3PreviewPiece.WIFI to IosV3SlotGeometry(outerWidthPx = 63, leafWidthPx = 46),
        IosV3PreviewPiece.BATTERY to IosV3SlotGeometry(outerWidthPx = 89, leafWidthPx = 72)
    )

    /**
     * Direction cases pin `basePx = 17` px, so every slot's own gap (`outer - leaf`) is 17 px:
     * cell 67 - 50, wifi 63 - 46, battery 89 - 72. That isolates the directional offset term.
     */
    private fun base17Geometry(): Map<IosV3PreviewPiece, IosV3SlotGeometry> = mapOf(
        IosV3PreviewPiece.CELL to IosV3SlotGeometry(outerWidthPx = 67, leafWidthPx = 50),
        IosV3PreviewPiece.WIFI to IosV3SlotGeometry(outerWidthPx = 63, leafWidthPx = 46),
        IosV3PreviewPiece.BATTERY to IosV3SlotGeometry(outerWidthPx = 89, leafWidthPx = 72)
    )

    @Test
    fun `real home dump parses outer and leaf widths`() {
        val parsed = parseIosSlotGeometry(homeLine, IosV3PreviewSurface.HOME)
        assertEquals(IosV3SlotGeometry(89, 72), parsed[IosV3PreviewPiece.BATTERY])
        assertEquals(IosV3SlotGeometry(63, 46), parsed[IosV3PreviewPiece.WIFI])
        assertEquals(IosV3SlotGeometry(124, 50), parsed[IosV3PreviewPiece.CELL])
    }

    @Test
    fun `surface selection picks shade_window and OplusQSRootView`() {
        val shade = parseIosSlotGeometry(shadeLine, IosV3PreviewSurface.SHADE)
        assertEquals(IosV3SlotGeometry(124, 50), shade[IosV3PreviewPiece.CELL])
        assertEquals(IosV3SlotGeometry(89, 72), shade[IosV3PreviewPiece.BATTERY])
        assertEquals(IosV3SlotGeometry(63, 46), shade[IosV3PreviewPiece.WIFI])

        // "qs" is matched case-insensitively, which covers OplusQSRootView.
        val qs = parseIosSlotGeometry(qsLine, IosV3PreviewSurface.QS)
        assertEquals(IosV3SlotGeometry(89, 72), qs[IosV3PreviewPiece.BATTERY])

        // No matching line for the requested surface -> empty, not an error.
        assertTrue(parseIosSlotGeometry(homeLine, IosV3PreviewSurface.KEYGUARD).isEmpty())
    }

    @Test
    fun `malformed dump text is skipped without throwing`() {
        val malformed = "    slots home: garbage(outer=axb) wifi(leaf=) battery(outer=89x63 leaf=72x35)"
        val parsed = parseIosSlotGeometry(malformed, IosV3PreviewSurface.HOME)
        // The garbage and leaf-less tokens are skipped; the well-formed battery token still parses.
        assertEquals(IosV3SlotGeometry(89, 72), parsed[IosV3PreviewPiece.BATTERY])
        assertNull(parsed[IosV3PreviewPiece.WIFI])
        assertNull(parsed[IosV3PreviewPiece.CELL])
    }

    // Q4's "gap between each piece and its neighbour" is directional: positive X is physically
    // right, so moving the RIGHT piece +X grows the gap and moving the LEFT piece +X shrinks it.
    @Test
    fun `moving the right piece right grows the cell to wifi gap`() {
        // CELL is left, WIFI is right. base = 17 px.
        // gapPx = 17 + (wifi.x 10 - cell.x 0) * 2.8125 = 45.125 px -> 16.044 dp (grows).
        val placements = listOf(
            IosV3PiecePlacement(IosV3PreviewPiece.CELL, xDp = 0),
            IosV3PiecePlacement(IosV3PreviewPiece.WIFI, xDp = 10),
            IosV3PiecePlacement(IosV3PreviewPiece.BATTERY)
        )
        val gaps = iosV3Gaps(placements, base17Geometry(), density = 2.8125f)
        assertEquals(16.044f, gaps[0].gapDp!!, 0.01f)
    }

    @Test
    fun `moving the right piece right shrinks the wifi to battery gap into overlap`() {
        // WIFI is left, BATTERY is right. base = 17 px.
        // gapPx = 17 + (battery.x 0 - wifi.x 10) * 2.8125 = -11.125 px -> -3.956 dp.
        // Negative is allowed: the pieces cross.
        val placements = listOf(
            IosV3PiecePlacement(IosV3PreviewPiece.CELL),
            IosV3PiecePlacement(IosV3PreviewPiece.WIFI, xDp = 10),
            IosV3PiecePlacement(IosV3PreviewPiece.BATTERY, xDp = 0)
        )
        val gaps = iosV3Gaps(placements, base17Geometry(), density = 2.8125f)
        assertEquals(-3.956f, gaps[1].gapDp!!, 0.01f)
    }

    @Test
    fun `scaling the right piece up eats the wifi to battery gap`() {
        // Battery at 150 % grows its leaf on both sides: 72 * (150 - 100) / 200 = 18 px.
        // gapPx = 17 - 18 = -1 px; -1 / 2.8125 = -0.356 dp.
        val placements = listOf(
            IosV3PiecePlacement(IosV3PreviewPiece.CELL),
            IosV3PiecePlacement(IosV3PreviewPiece.WIFI, xDp = 0),
            IosV3PiecePlacement(IosV3PreviewPiece.BATTERY, scalePercent = 150)
        )
        val gaps = iosV3Gaps(placements, base17Geometry(), density = 2.8125f)
        assertEquals(-0.356f, gaps[1].gapDp!!, 0.01f)
    }

    @Test
    fun `moving the left piece left grows the wifi to battery gap`() {
        // WIFI is left, BATTERY is right. base = 17 px.
        // gapPx = 17 + (battery.x 0 - wifi.x -10) * 2.8125 = 45.125 px -> 16.044 dp.
        val placements = listOf(
            IosV3PiecePlacement(IosV3PreviewPiece.CELL),
            IosV3PiecePlacement(IosV3PreviewPiece.WIFI, xDp = -10),
            IosV3PiecePlacement(IosV3PreviewPiece.BATTERY, xDp = 0)
        )
        val gaps = iosV3Gaps(placements, base17Geometry(), density = 2.8125f)
        assertEquals(16.044f, gaps[1].gapDp!!, 0.01f)
    }

    @Test
    fun `missing geometry yields null gaps with NONE source`() {
        val placements = listOf(
            IosV3PiecePlacement(IosV3PreviewPiece.CELL, xDp = 0),
            IosV3PiecePlacement(IosV3PreviewPiece.WIFI, xDp = 10),
            IosV3PiecePlacement(IosV3PreviewPiece.BATTERY, xDp = 0)
        )
        val missing = iosV3Gaps(placements, emptyMap(), density = 2.8125f)
        assertEquals(2, missing.size)
        for (gap in missing) {
            assertNull(gap.gapDp)
            assertEquals(IosV3GapSource.NONE, gap.source)
        }

        val measured = iosV3Gaps(placements, geometry(), density = 2.8125f)
        for (gap in measured) {
            assertTrue(gap.gapDp != null)
            assertEquals(IosV3GapSource.MODULE, gap.source)
        }
    }

    @Test
    fun `gap order is cell to wifi then wifi to battery`() {
        val placements = listOf(
            IosV3PiecePlacement(IosV3PreviewPiece.CELL),
            IosV3PiecePlacement(IosV3PreviewPiece.WIFI),
            IosV3PiecePlacement(IosV3PreviewPiece.BATTERY)
        )
        val gaps = iosV3Gaps(placements, geometry(), density = 2.8125f)
        assertEquals(
            listOf(
                IosV3PreviewPiece.CELL to IosV3PreviewPiece.WIFI,
                IosV3PreviewPiece.WIFI to IosV3PreviewPiece.BATTERY
            ),
            gaps.map { it.left to it.right }
        )
    }

    @Test
    fun `transform scales preview dp and converts drag px`() {
        val transform = IosV3PreviewTransform(previewWidthDp = 300f, screenWidthDp = 360f)
        assertEquals(0.8333f, transform.scale, 0.0001f)
        // 10 px at density 3 with scale 300/360 = 0.8333 -> 10 / (3 * 0.8333) = 4 dp
        assertEquals(4.0f, transform.dragPxToDp(10f, 3f), 0.0001f)
        assertEquals(8.333f, transform.dpToPreview(10f), 0.01f)

        val noScreen = IosV3PreviewTransform(previewWidthDp = 300f, screenWidthDp = 0f)
        assertEquals(0f, noScreen.scale, 0f)
        assertEquals(0f, noScreen.dragPxToDp(10f, 3f), 0f)
    }

    @Test
    fun `clamps are inclusive and tolerate inverted ranges`() {
        assertEquals(5, clampIosV3Offset(5, 0, 10))
        assertEquals(0, clampIosV3Offset(-5, 0, 10))
        assertEquals(10, clampIosV3Offset(15, 0, 10))
        // Inverted: min=10, max=0 is treated as 0..10.
        assertEquals(5, clampIosV3Offset(5, 10, 0))
        assertEquals(0, clampIosV3Offset(-5, 10, 0))
        assertEquals(10, clampIosV3Offset(15, 10, 0))

        assertEquals(100, clampIosV3Scale(100, 80, 120))
        assertEquals(80, clampIosV3Scale(50, 80, 120))
        assertEquals(120, clampIosV3Scale(150, 80, 120))
        assertEquals(100, clampIosV3Scale(100, 120, 80))
    }

    @Test
    fun `surface keys parse and unknown falls back to home`() {
        assertEquals(IosV3PreviewSurface.HOME, IosV3PreviewSurface.fromKey("home"))
        assertEquals(IosV3PreviewSurface.KEYGUARD, IosV3PreviewSurface.fromKey("keyguard"))
        // R35 item 2: the retired shade key resolves to the surface that owns the property.
        assertEquals(IosV3PreviewSurface.QS, IosV3PreviewSurface.fromKey("shade"))
        assertEquals(IosV3PreviewSurface.QS, IosV3PreviewSurface.fromKey("SHADE"))
        assertEquals(IosV3PreviewSurface.QS, IosV3PreviewSurface.fromKey("qs"))
        assertEquals(IosV3PreviewSurface.HOME, IosV3PreviewSurface.fromKey("unknown"))
        assertEquals(IosV3PreviewSurface.HOME, IosV3PreviewSurface.fromKey(null))
    }

    @Test
    fun `the shade enum still parses the shade dump line`() {
        // Back-compat only: dumps keep a shade line, but the editor never shows a shade tab.
        val shade = parseIosSlotGeometry(shadeLine, IosV3PreviewSurface.SHADE)
        assertEquals(IosV3SlotGeometry(124, 50), shade[IosV3PreviewPiece.CELL])
        assertTrue(IosV3PreviewSurface.SHADE !in IosV3PreviewSurface.uiSurfaces)
        assertEquals(
            listOf(
                IosV3PreviewSurface.HOME,
                IosV3PreviewSurface.KEYGUARD,
                IosV3PreviewSurface.QS
            ),
            IosV3PreviewSurface.uiSurfaces
        )
    }
}
