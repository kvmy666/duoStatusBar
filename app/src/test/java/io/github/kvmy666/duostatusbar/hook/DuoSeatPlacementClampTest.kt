package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * R36b-F1: the pure vertical-overflow guard on the host top.
 *
 * Each case is taken from the p151 OOS evidence: the home window is 141 px, the host parent
 * (`system_icons`) sits 48 px down the home root, and at size 135 % (base 96, OLD) the host is
 * 120x136 with `centredTop = -33` (host abs y 15..151). The unclamped -33 is the reported cut; the
 * guard returns -43 (abs y 5..141), 10 px higher. The keyguard/shade/QS roots are full-screen, so the
 * same arithmetic leaves their tops untouched.
 */
class DuoSeatPlacementClampTest {

    @Test
    fun `default size already fits and is unchanged`() {
        // Home at 100 %: host 89x100, centred on the 70 px row -> top -15, parent y 48, root 141.
        assertEquals(-15, DuoSeat.clampTop(-15, 141, 48, 100))
        // And the owner's 140 rest top on the 63 px test row with the 107x121 host.
        assertEquals(-29, DuoSeat.clampTop(-29, 141, 0, 121))
    }

    @Test
    fun `135 percent home clamps up by 10 px`() {
        // maxTop = 141 - 48 - 136 = -43. The p151 host top -33 overflows by 10 px.
        assertEquals(-43, DuoSeat.clampTop(-33, 141, 48, 136))
    }

    @Test
    fun `host taller than the window is bottom-aligned`() {
        // 200 px host in a 100 px root: maxTop = -100; centredTop 0 must become -100.
        assertEquals(-100, DuoSeat.clampTop(0, 100, 0, 200))
    }

    @Test
    fun `unknown or zero root keeps the old top`() {
        assertEquals(-33, DuoSeat.clampTop(-33, 0, 48, 136))
        assertEquals(-33, DuoSeat.clampTop(-33, -1, 48, 136))
        assertEquals("a negative parent y is unknown", -33, DuoSeat.clampTop(-33, 141, -1, 136))
    }

    @Test
    fun `full-screen root keeps the old top`() {
        // Keyguard: root 1272x2772, parent y 0, host 120x136 at -16.
        assertEquals(-16, DuoSeat.clampTop(-16, 2772, 0, 136))
        // Shade/QS rows share the same full-screen window at their own tops.
        assertEquals(-36, DuoSeat.clampTop(-36, 2772, 0, 136))
        assertEquals(-12, DuoSeat.clampTop(-12, 2772, 0, 136))
    }

    @Test
    fun `a host that exactly touches the bottom is unchanged`() {
        // maxTop == centredTop is not an overflow; the top must stay byte-identical.
        assertEquals(-5, DuoSeat.clampTop(-5, 141, 10, 136))
    }
}
