package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R37-A3 battery: the offscreen renderer's 10 s idle ticker only feeds the probe's `idle frames=`
 * line, so with the probe off (every user) it must never be posted, and a released sink never ticks.
 */
class DuoRiveIdleTickerTest {

    @Test
    fun `probe off never ticks`() {
        assertFalse(DuoRiveOffscreen.idleTickWanted(released = false, probeOn = false))
    }

    @Test
    fun `a released sink never ticks`() {
        assertFalse(DuoRiveOffscreen.idleTickWanted(released = true, probeOn = true))
        assertFalse(DuoRiveOffscreen.idleTickWanted(released = true, probeOn = false))
    }

    @Test
    fun `probe on keeps the idle line`() {
        assertTrue(DuoRiveOffscreen.idleTickWanted(released = false, probeOn = true))
    }
}
