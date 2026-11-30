package io.github.kvmy666.duostatusbar.hook

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * L3-3: the persisted fallback report must carry the bind detail, not only the reason.
 *
 * Measured: SM-S948B dump `:2968` was `reason=box par` while the host box was 0x0, and moto g04s
 * 20261130-011500 lost the `start` detail because the report named only `reason`.
 */
class RiveFallbackDetailTest {

    @Before
    fun setUp() {
        RiveBindReport.resetForTest()
    }

    @After
    fun tearDown() {
        RiveBindReport.resetForTest()
    }

    @Test
    fun `a box failure carries its measured detail`() {
        val text = fallbackReportText(
            boxFailure = true,
            model = "SM-S948B",
            failure = RiveBindFailure("box", "box 0x0 shown=true")
        )
        assertEquals(
            "Rive did not draw on SM-S948B (reason=box detail=box_0x0_shown=true); " +
                "using the simple drawing",
            text
        )
    }

    @Test
    fun `a start failure names the reason and the detail`() {
        val text = fallbackReportText(
            boxFailure = false,
            model = "moto g04s",
            failure = RiveBindFailure("start", "IllegalStateException: addView failed")
        )
        assertTrue("start detail lost: $text", text.contains("reason=start detail="))
        assertTrue(text, text.contains("IllegalStateException"))
        assertEquals(
            "Rive did not bind on moto g04s " +
                "(reason=start detail=IllegalStateException:_addView_failed); using the simple drawing",
            text
        )
    }

    @Test
    fun `newlines in the detail are flattened to one line`() {
        val text = fallbackReportText(
            boxFailure = false,
            model = "M",
            failure = RiveBindFailure("poll", "no view model\ninstance after 25 polls")
        )
        assertEquals(1, text.lines().size)
        assertTrue(text, text.contains("detail=no_view_model_instance_after_25_polls"))
    }

    @Test
    fun `a null failure keeps the historical wording`() {
        assertEquals(
            "Rive did not draw on M (reason=box); using the simple drawing",
            fallbackReportText(boxFailure = true, model = "M", failure = null)
        )
        assertEquals(
            "Rive did not bind on M (reason=bind); using the simple drawing",
            fallbackReportText(boxFailure = false, model = "M", failure = null)
        )
    }
}
