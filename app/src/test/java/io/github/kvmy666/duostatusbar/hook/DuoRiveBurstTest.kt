package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The settle-window contract behind the offscreen Rive renderer: pure timing, no Android clock. */
class DuoRiveBurstTest {

    private val quietMs = 750L

    @Test
    fun `not active before a change and idle frames do not count`() {
        val burst = DuoRiveBurst(quietMs)
        assertFalse(burst.active)
        assertEquals(0, burst.frames)
        assertEquals("an idle frame never counts", 0, burst.onFrame())
        assertEquals(0, burst.frames)
    }

    @Test
    fun `onChange activates the burst and resets frames`() {
        val burst = DuoRiveBurst(quietMs)
        burst.onChange(1_000L)
        assertTrue(burst.active)
        assertEquals(0, burst.frames)
    }

    @Test
    fun `frames increment inside a burst`() {
        val burst = DuoRiveBurst(quietMs)
        burst.onChange(1_000L)
        assertEquals(1, burst.onFrame())
        assertEquals(2, burst.onFrame())
        assertEquals(3, burst.onFrame())
        assertEquals(3, burst.frames)
    }

    @Test
    fun `settled is false just before the quiet window and true at or after it`() {
        val burst = DuoRiveBurst(quietMs)
        burst.onChange(1_000L)
        assertFalse("one ms short is still settling", burst.settled(1_000L + quietMs - 1))
        assertTrue("exactly at the window is settled", burst.settled(1_000L + quietMs))
        assertTrue("past the window is settled", burst.settled(1_000L + quietMs + 5))
    }

    @Test
    fun `stop deactivates and resets the burst`() {
        val burst = DuoRiveBurst(quietMs)
        burst.onChange(1_000L)
        burst.onFrame()
        burst.onFrame()
        burst.stop()
        assertFalse(burst.active)
        assertEquals(0, burst.frames)
        assertFalse("a stopped burst is not settled", burst.settled(10_000L))
        assertEquals("frames no longer count after stop", 0, burst.onFrame())
    }

    @Test
    fun `a new burst starts from frame one`() {
        val burst = DuoRiveBurst(quietMs)
        burst.onChange(1_000L)
        assertEquals(1, burst.onFrame())
        burst.stop()
        burst.onChange(2_000L)
        assertEquals("the second burst restarts the count", 1, burst.onFrame())
        assertEquals(1, burst.frames)
    }

    @Test
    fun `a change inside an open burst keeps counting`() {
        val burst = DuoRiveBurst(quietMs)
        burst.onChange(1_000L)
        assertEquals(1, burst.onFrame())
        burst.onChange(1_100L)
        assertEquals("an open burst does not reset frames", 2, burst.onFrame())
        assertEquals(2, burst.frames)
    }
}
