package io.github.kvmy666.duostatusbar.ui

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * BUG-5/6: the app preview may only build a live Rive view when the native runtime is up, the host
 * surface is ready and the resource budget has a free slot. Each condition is necessary; the budget
 * is a cap, not a device check.
 */
class RivePreviewGuardTest {

    @Before
    fun setUp() {
        rivePreviewBudget.resetForTest()
    }

    @After
    fun tearDown() {
        rivePreviewBudget.resetForTest()
    }

    @Test
    fun `the budget is the documented cap of two live previews`() {
        assertEquals(2, MAX_LIVE_RIVE_PREVIEWS)
    }

    @Test
    fun `rive is allowed only when native surface and budget are all ready`() {
        // Full truth table: every combination, and only all-true allows the live view.
        for (native in listOf(false, true)) {
            for (surface in listOf(false, true)) {
                for (budget in listOf(false, true)) {
                    val expected = native && surface && budget
                    assertEquals(
                        "native=$native surface=$surface budget=$budget",
                        expected,
                        shouldUseRivePreview(native, surface, budget)
                    )
                }
            }
        }
    }

    @Test
    fun `budget grants exactly the maximum and refuses the next request`() {
        val budget = RivePreviewBudget()
        repeat(MAX_LIVE_RIVE_PREVIEWS) { index ->
            assertTrue("acquire ${index + 1}", budget.tryAcquire())
        }
        assertEquals(MAX_LIVE_RIVE_PREVIEWS, budget.liveCount())
        assertFalse("one past the cap", budget.tryAcquire())
        assertEquals(MAX_LIVE_RIVE_PREVIEWS, budget.liveCount())
    }

    @Test
    fun `releasing a slot lets the next view acquire it`() {
        val budget = RivePreviewBudget()
        repeat(MAX_LIVE_RIVE_PREVIEWS) { assertTrue(budget.tryAcquire()) }
        assertFalse(budget.tryAcquire())

        budget.release()
        assertEquals(MAX_LIVE_RIVE_PREVIEWS - 1, budget.liveCount())
        assertTrue("the freed slot is reusable", budget.tryAcquire())
        assertFalse("the cap still holds", budget.tryAcquire())
    }

    @Test
    fun `release never takes the count below zero`() {
        val budget = RivePreviewBudget()
        budget.release()
        assertEquals(0, budget.liveCount())
        assertTrue(budget.tryAcquire())
    }

    @Test
    fun `resetForTest restores the whole budget`() {
        val budget = RivePreviewBudget()
        repeat(MAX_LIVE_RIVE_PREVIEWS) { assertTrue(budget.tryAcquire()) }
        assertFalse(budget.tryAcquire())

        budget.resetForTest()
        assertEquals(0, budget.liveCount())
        repeat(MAX_LIVE_RIVE_PREVIEWS) { index ->
            assertTrue("after reset, acquire ${index + 1}", budget.tryAcquire())
        }
        assertEquals(MAX_LIVE_RIVE_PREVIEWS, budget.liveCount())
    }

    @Test
    fun `the singleton is isolated from other budgets`() {
        val other = RivePreviewBudget()
        assertTrue(rivePreviewBudget.tryAcquire())
        assertTrue(other.tryAcquire())
        assertEquals(1, rivePreviewBudget.liveCount())
        assertEquals(1, other.liveCount())

        rivePreviewBudget.resetForTest()
        assertEquals(0, rivePreviewBudget.liveCount())
        assertEquals("resetForTest touches only its own instance", 1, other.liveCount())
    }
}
