package io.github.kvmy666.duostatusbar.hook.locate

import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R41-A: the one Duo size rule. The owner numbers are frozen (ink 86, 135 %, OLD, cap 141 -> 107x121);
 * the floor stops a tiny ink from collapsing the host, and a cap below the minimum side means "no cap".
 */
class HostSizeTest {

    @Test
    fun `owner ink gives the frozen seat`() {
        assertEquals(107, HostSize.sidePx(86, 135, DuoPrefs.DESIGN_OLD, 141))
        assertEquals(121, HostSize.heightPx(107))
    }

    @Test
    fun `tiny ink is floored to 15x17`() {
        assertEquals(15, HostSize.sidePx(1, 100, DuoPrefs.DESIGN_NEW, 0))
        assertEquals(17, HostSize.heightPx(15))
        assertEquals(15, HostSize.sidePx(1, 100, DuoPrefs.DESIGN_NEW, 10))
    }

    @Test
    fun `size percent increases until the cap`() {
        val cap = 100
        val at50 = HostSize.sidePx(86, 50, DuoPrefs.DESIGN_OLD, cap)
        val at100 = HostSize.sidePx(86, 100, DuoPrefs.DESIGN_OLD, cap)
        val at200 = HostSize.sidePx(86, 200, DuoPrefs.DESIGN_OLD, cap)
        assertTrue("50 % ($at50) < 100 % ($at100)", at50 < at100)
        assertTrue("100 % ($at100) < 200 % ($at200)", at100 < at200)
        assertEquals(cap, at200)
    }

    @Test
    fun `cap zero means no cap`() {
        val uncapped = HostSize.sidePx(86, 100, DuoPrefs.DESIGN_OLD, 0)
        assertEquals(79, uncapped)
        assertEquals(uncapped, HostSize.sidePx(86, 100, DuoPrefs.DESIGN_OLD, 1000))
        // A cap below the minimum side is treated exactly like zero (no cap).
        assertEquals(uncapped, HostSize.sidePx(86, 100, DuoPrefs.DESIGN_OLD, 10))
    }

    @Test
    fun `zero or negative ink is pending`() {
        assertEquals(0, HostSize.sidePx(0, 135, DuoPrefs.DESIGN_OLD, 141))
        assertEquals(0, HostSize.sidePx(-7, 135, DuoPrefs.DESIGN_OLD, 141))
    }
}
