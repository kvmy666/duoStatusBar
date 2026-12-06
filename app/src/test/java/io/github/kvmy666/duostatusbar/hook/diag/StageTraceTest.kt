package io.github.kvmy666.duostatusbar.hook.diag

import io.github.kvmy666.duostatusbar.L
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * R37-A1: the process-wide stage ledger. The exact `attach: stage=...` line is the signature a report
 * greps to name the stage that stopped, the candidate view and its measured size.
 */
class StageTraceTest {

    @Before
    fun setUp() {
        L.clearRecentForTest()
        StageTrace.resetForTest()
    }

    @Test
    fun `the stop line has the exact shape with a null candidate`() {
        assertTrue(StageTrace.record("host_gate", "stop", "unavailable", candidate = null))
        val text = L.recentText()
        assertTrue(
            text,
            text.contains("attach: stage=host_gate state=stop candidate=- size=- reason=unavailable")
        )
    }

    @Test
    fun `the same stage state and reason is recorded once`() {
        assertTrue(StageTrace.record("host_gate", "stop", "unavailable"))
        assertFalse(StageTrace.record("host_gate", "stop", "unavailable"))
        val text = L.recentText()
        assertEquals(
                1,
                Regex(Regex.escape("attach: stage=host_gate state=stop candidate=- size=- reason=unavailable"))
                    .findAll(text).count()
        )
        assertEquals(1, StageTrace.lines().size)
    }

    @Test
    fun `a different state for the same stage logs and shows the latest line`() {
        assertTrue(StageTrace.stop("host_gate", "unavailable"))
        assertTrue(StageTrace.retry("host_gate", "unavailable"))
        val lines = StageTrace.lines()
        assertEquals("one entry per stage", 1, lines.size)
        assertTrue(lines.first(), lines.first().contains("state=retry"))
        assertTrue(L.recentText().contains("state=stop"))
    }

    @Test
    fun `lines are bounded to twelve distinct stages`() {
        for (i in 1..20) {
            assertTrue(StageTrace.info("stage-$i", "ok"))
        }
        val lines = StageTrace.lines()
        assertEquals(12, lines.size)
        assertTrue("the oldest stages are evicted", lines.none { it.contains("stage=stage-1 ") })
        assertTrue(lines.last(), lines.last().contains("stage=stage-20"))
    }

    @Test
    fun `resetForTest clears the ledger`() {
        StageTrace.info("host_gate", "ok")
        assertTrue(StageTrace.lines().isNotEmpty())
        StageTrace.resetForTest()
        assertTrue(StageTrace.lines().isEmpty())
    }

    @Test
    fun `clear drops a recovered stage and a later occurrence logs again`() {
        assertTrue(StageTrace.stop("duo_attach", "attach_throw"))
        StageTrace.clear("duo_attach")
        assertTrue(
            "a recovered stage must not be reported as a current stop",
            StageTrace.lines().none { it.contains("stage=duo_attach ") }
        )
        L.clearRecentForTest()
        // The once-gate only suppresses the identical fact; a later, distinct occurrence on the same
        // stage is new evidence and is logged again.
        assertTrue(StageTrace.stop("duo_attach", "attach_throw_again"))
        assertTrue(L.recentText().contains("stage=duo_attach state=stop"))
    }
}
