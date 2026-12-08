package io.github.kvmy666.duostatusbar.hook.v3

import io.github.kvmy666.duostatusbar.hook.v3.HideReassertGuard.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R41-C U8: the pure bound on vendor re-shows. One window is measured from the first flip of the
 * window; three flips re-hide, the fourth fights, and a flip after the window elapses re-arms.
 */
class HideReassertGuardTest {

    private fun guard(max: Int = 3, windowMs: Long = 1000L) =
        HideReassertGuard(maxReasserts = max, windowMs = windowMs)

    @Test
    fun `three flips in one window are three reasserts`() {
        val guard = guard()
        assertEquals(Decision.Reassert(1), guard.onVendorReshow(0L))
        assertEquals(Decision.Reassert(2), guard.onVendorReshow(100L))
        assertEquals(Decision.Reassert(3), guard.onVendorReshow(200L))
        assertEquals("reasserts never exceeds the bound", 3, guard.reasserts)
    }

    @Test
    fun `the fourth flip inside the window is a vendor fight`() {
        val guard = guard()
        guard.onVendorReshow(0L)
        guard.onVendorReshow(100L)
        guard.onVendorReshow(200L)
        assertEquals(Decision.VendorFight(3), guard.onVendorReshow(300L))
        assertEquals("a fight keeps the capped count", 3, guard.reasserts)
        assertEquals("and stays fighting until reset", Decision.VendorFight(3), guard.onVendorReshow(900L))
    }

    @Test
    fun `twenty flips in one second are exactly three reasserts and seventeen fights`() {
        val guard = guard()
        val decisions = (0 until 20).map { index -> guard.onVendorReshow(index * 10L) }
        val reasserts = decisions.filterIsInstance<Decision.Reassert>()
        val fights = decisions.filterIsInstance<Decision.VendorFight>()
        assertEquals("exactly three reasserts", 3, reasserts.size)
        assertEquals(listOf(1, 2, 3), reasserts.map { it.count })
        assertEquals("the remaining seventeen flips fight", 17, fights.size)
        assertTrue(fights.all { it.count == 3 })
        assertEquals(3, guard.reasserts)
    }

    @Test
    fun `a flip after the window elapses re-arms a new window`() {
        val guard = guard()
        assertEquals(Decision.Reassert(1), guard.onVendorReshow(0L))
        assertEquals(Decision.Reassert(2), guard.onVendorReshow(500L))
        // 1601 ms from the first flip of the window: a new window starts here.
        assertEquals(Decision.Reassert(1), guard.onVendorReshow(1601L))
        assertEquals(1, guard.reasserts)
    }

    @Test
    fun `reset clears the fight latch so reasserts can start again`() {
        val guard = guard()
        guard.onVendorReshow(0L)
        guard.onVendorReshow(1L)
        guard.onVendorReshow(2L)
        assertEquals(Decision.VendorFight(3), guard.onVendorReshow(3L))

        guard.reset()

        assertEquals(0, guard.reasserts)
        assertEquals(Decision.Reassert(1), guard.onVendorReshow(100L))
    }

    @Test
    fun `a non-positive bound still fights after one reassert`() {
        val guard = guard(max = 0)
        assertEquals(Decision.Reassert(1), guard.onVendorReshow(0L))
        assertEquals(Decision.VendorFight(1), guard.onVendorReshow(1L))
    }

    /**
     * R41 owner-path safety: the owner's real iOS QS reasserts (3 flips spread over 6.583 s / 15.873 s
     * on CPH2747) are far outside the 1000 ms fight window. Each flip starts a fresh window, so the
     * normal owner cycle must never be reported as a vendor fight.
     */
    @Test
    fun `the owner three-flip cycle over seconds is three single reasserts never a fight`() {
        val guard = guard()
        val decisions = listOf(0L, 6583L, 15873L).map { guard.onVendorReshow(it) }
        assertEquals(
            listOf(Decision.Reassert(1), Decision.Reassert(1), Decision.Reassert(1)),
            decisions
        )
        assertTrue("the owner cycle never fights", decisions.none { it is Decision.VendorFight })
        assertEquals(1, guard.reasserts)
    }
}
