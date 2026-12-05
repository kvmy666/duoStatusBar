package io.github.kvmy666.duostatusbar.hook

import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Test

/**
 * R36b-L2: the pure 140 seat maths that design §4/§11/§12 (`R-SEAT`, `R-CENTRE`, `R-SPLIT`) fixes.
 *
 * Every number here is taken from the owner's own phone, not invented:
 * base 86 px, size 135 %, OLD design -> side 107, height 121
 * (`.pm/R36-P2-inventory.md` §C.1), and the per-surface host boxes in `.pm/R36-P2-report.md` §4.
 *
 * The size owner rule (§4/M15) is the point of `sizePx`: one side is computed from the home bar's
 * slot base and reused by every row. A shorter row does not shrink the ring; the box simply overflows
 * (design §12 R-CLIP). The only cap is the status-bar window height passed explicitly as
 * `barHeightCapPx` (P2 inventory A1: the 141 px window).
 */
class DuoSeatTest {

    private companion object {
        const val SLOT_BASE = 86
        const val OWNER_SIZE = 135
        const val SIDE = 107
        const val HEIGHT = 121
        const val DENSITY = 3f
        const val BAR_CAP = 141
    }

    private fun owner(
        sizePercent: Int = OWNER_SIZE,
        designStyle: String = DuoPrefs.DESIGN_OLD,
        offsetX: Int = 0,
        splitIndicators: Boolean = false,
        indicatorsOffsetX: Int = 0,
        lockRing: Boolean = false,
        burnInEnabled: Boolean = false
    ) = DuoSeat.Settings(
        sizePercent = sizePercent,
        designStyle = designStyle,
        offsetX = offsetX,
        splitIndicators = splitIndicators,
        indicatorsOffsetX = indicatorsOffsetX,
        lockRing = lockRing,
        burnInEnabled = burnInEnabled
    )

    @Test
    fun `owner capture side is 107 and height is 121`() {
        assertEquals(SIDE, DuoSeat.sidePx(SLOT_BASE, OWNER_SIZE, DuoPrefs.DESIGN_OLD))
        assertEquals(HEIGHT, DuoSeat.heightPx(SIDE))
    }

    @Test
    fun `home rest box is 88,-29,195,92`() {
        val box = DuoSeat.hostBox(195, 63, SLOT_BASE, owner(), DENSITY)
        assertEquals(DuoSeat.Box(88, -29, 195, 92), box)
        assertEquals(SIDE, box.width)
        assertEquals(HEIGHT, box.height)
    }

    @Test
    fun `duo1 probe box is the same 107x121 box 19 px higher`() {
        // Inventory C.1: the probe sample during the panel opening was -48, not -29.
        val box = DuoSeat.hostBox(195, 63, SLOT_BASE, owner(), DENSITY, rowTop = -19)
        assertEquals(DuoSeat.Box(88, -48, 195, 73), box)
        assertEquals(SIDE, box.width)
        assertEquals(HEIGHT, box.height)
    }

    @Test
    fun `every surface reuses the 107 side even when its row is shorter`() {
        val settings = owner()
        // P2 report §4. Each row's height is below the 121 px element, yet the box stays 107x121.
        val keyguard = DuoSeat.hostBox(193, 94, SLOT_BASE, settings, DENSITY)
        val shade = DuoSeat.hostBox(1170, 101, SLOT_BASE, settings, DENSITY)
        val qs = DuoSeat.hostBox(1272, 56, SLOT_BASE, settings, DENSITY)

        assertEquals(DuoSeat.Box(86, -13, 193, 108), keyguard)
        assertEquals(DuoSeat.Box(1063, -10, 1170, 111), shade)
        assertEquals(DuoSeat.Box(1165, -32, 1272, 89), qs)

        for (box in listOf(keyguard, shade, qs)) {
            assertEquals("every row must reuse the size owner's side", SIDE, box.width)
            assertEquals("every row must reuse the size owner's height", HEIGHT, box.height)
        }
    }

    @Test
    fun `lock translation centres the ring in a 141x141 bar`() {
        val settings = owner()
        val rest = DuoSeat.lockTranslation(141, 141, 88, -29, SIDE, settings, DENSITY)
        assertArrayEquals(floatArrayOf(-71f, 32f), rest, 0.001f)

        val shifted = DuoSeat.lockTranslation(
            141, 141, 88, -29, SIDE, owner(offsetX = -10), DENSITY
        )
        // offsetX -10 dp * density 3 = -30 px, moving the target 17 -> -13.
        assertArrayEquals(floatArrayOf(-101f, 32f), shifted, 0.001f)
    }

    @Test
    fun `split shifts only the indicators and burn-in follows wall-clock parity`() {
        val settings = owner(indicatorsOffsetX = 7, splitIndicators = true)
        // R-SPLIT (§11): indicators offset 7 dp * density 3 = 21 px; the ring never moves.
        assertEquals(21f, DuoSeat.partShift(DuoPart.INDICATORS, settings, DENSITY), 0.001f)
        assertEquals(0f, DuoSeat.partShift(DuoPart.RING, settings, DENSITY), 0.001f)
        assertEquals(0f, DuoSeat.partShift(DuoPart.ALL, settings, DENSITY), 0.001f)
        // The INDICATORS shift is the offset itself; the split switch does not scale it away.
        assertEquals(
            21f,
            DuoSeat.partShift(DuoPart.INDICATORS, owner(indicatorsOffsetX = 7), DENSITY),
            0.001f
        )

        // BurnIn.kt:16-17: odd wall-clock hour -> -1 px, even -> 0.
        assertEquals(-1f, DuoSeat.burnInShift(1L, enabled = true), 0.001f)
        assertEquals(-1f, DuoSeat.burnInShift(3L, enabled = true), 0.001f)
        assertEquals(0f, DuoSeat.burnInShift(2L, enabled = true), 0.001f)
        assertEquals(0f, DuoSeat.burnInShift(1L, enabled = false), 0.001f)
    }

    @Test
    fun `size matrix follows the slot geometry formula for both designs`() {
        // (86 * pct/100 * opticalScale).toInt(); OLD_OPTICAL_SCALE is 0.9286, NEW is 1.0.
        val old = mapOf(50 to 39, 100 to 79, 135 to 107, 220 to 175)
        val new = mapOf(50 to 43, 100 to 86, 135 to 116, 220 to 189)
        for ((percent, expected) in old) {
            assertEquals(
                "old design at $percent%", expected,
                DuoSeat.sidePx(SLOT_BASE, percent, DuoPrefs.DESIGN_OLD)
            )
        }
        for ((percent, expected) in new) {
            assertEquals(
                "new design at $percent%", expected,
                DuoSeat.sidePx(SLOT_BASE, percent, DuoPrefs.DESIGN_NEW)
            )
        }
    }

    @Test
    fun `only the status bar window height caps the side`() {
        // 141 px window (P2 inventory A1): 135 % fits, 220 % is clamped.
        assertEquals(107, DuoSeat.sidePx(SLOT_BASE, 135, DuoPrefs.DESIGN_OLD, BAR_CAP))
        assertEquals(141, DuoSeat.sidePx(SLOT_BASE, 220, DuoPrefs.DESIGN_OLD, BAR_CAP))
        assertEquals(141, DuoSeat.sidePx(SLOT_BASE, 220, DuoPrefs.DESIGN_NEW, BAR_CAP))
        // No cap when zero (the row height never caps it).
        assertEquals(175, DuoSeat.sidePx(SLOT_BASE, 220, DuoPrefs.DESIGN_OLD, 0))
        // A cap below the computed side wins, then the >= 1 floor still applies.
        assertEquals(100, DuoSeat.sidePx(SLOT_BASE, 135, DuoPrefs.DESIGN_OLD, 100))
        assertEquals(1, DuoSeat.sidePx(1, 1, DuoPrefs.DESIGN_OLD, 0))
    }
}
