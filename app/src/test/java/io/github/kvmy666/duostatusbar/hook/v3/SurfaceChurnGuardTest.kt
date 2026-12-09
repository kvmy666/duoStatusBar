package io.github.kvmy666.duostatusbar.hook.v3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test

/** R43-A: the per-surface sliding-window churn guard. Pure fake clock, no Android. */
class SurfaceChurnGuardTest {

    private var now: Long = 1_000L

    private fun guard(): SurfaceChurnGuard = SurfaceChurnGuard(clock = { now })

    @Test
    fun `three creations inside the window do not trip`() {
        val guard = guard()
        repeat(3) { assertNull(guard.onCreation(IosV3Surface.QS)) }
    }

    @Test
    fun `the fourth creation inside the window trips with creates 4`() {
        val guard = guard()
        repeat(3) { guard.onCreation(IosV3Surface.QS) }
        now += 9_999
        val trip = guard.onCreation(IosV3Surface.QS)
        assertNotNull(trip)
        assertEquals(IosV3Surface.QS, trip!!.surface)
        assertEquals(4, trip.creates)
        assertEquals(10_000L, trip.windowMs)
    }

    @Test
    fun `events older than the window expire`() {
        val guard = guard()
        repeat(3) { guard.onCreation(IosV3Surface.QS) }
        now += 10_001
        assertNull("the three old creations must have aged out", guard.onCreation(IosV3Surface.QS))
        repeat(2) { assertNull(guard.onCreation(IosV3Surface.QS)) }
        val trip = guard.onCreation(IosV3Surface.QS)
        assertNotNull("four fresh creations trip", trip)
        assertEquals(4, trip!!.creates)
    }

    @Test
    fun `surfaces are independent`() {
        val guard = guard()
        repeat(3) { guard.onCreation(IosV3Surface.QS) }
        repeat(3) { assertNull("SHADE at three must not trip", guard.onCreation(IosV3Surface.SHADE)) }
        val trip = guard.onCreation(IosV3Surface.QS)
        assertNotNull("QS alone reaches its fourth", trip)
        assertEquals(IosV3Surface.QS, trip!!.surface)
        assertEquals(4, trip.creates)
    }

    @Test
    fun `reset forgets every surface`() {
        val guard = guard()
        repeat(4) { guard.onCreation(IosV3Surface.QS) }
        guard.reset()
        repeat(3) { assertNull(guard.onCreation(IosV3Surface.QS)) }
        repeat(3) { assertNull(guard.onCreation(IosV3Surface.SHADE)) }
    }
}
