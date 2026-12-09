package io.github.kvmy666.duostatusbar.hook.diag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** R41-B1: the pure interval statistics and the unknown-first-dump line. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FrameSamplerTest {

    @Before
    fun setUp() {
        FrameSampler.resetForTest()
    }

    @Test
    fun `stats count over-threshold intervals and nearest-rank percentiles`() {
        val stats = FrameSampler.statsOf(listOf(10L, 20L, 40L, 50L))
        assertEquals(4, stats.samples)
        assertEquals(3, stats.over16_7)
        assertEquals(2, stats.over33)
        assertEquals(20.0, stats.p50, 0.001)
        assertEquals(50.0, stats.p95, 0.001)
        assertEquals(50.0, stats.p99, 0.001)
    }

    @Test
    fun `an empty interval set is all zeros`() {
        val stats = FrameSampler.statsOf(emptyList())
        assertEquals(0, stats.samples)
        assertEquals(0, stats.over16_7)
        assertEquals(0.0, stats.p50, 0.001)
    }

    @Test
    fun `a window with fewer than two samples prints a parseable unknown`() {
        val line = FrameSampler.line()
        assertTrue(line, line.startsWith("frames: unknown(samples="))
        FrameSampler.arm()
        // arm() starts an asynchronous window; no interval exists yet in this dump.
        assertTrue(FrameSampler.line().startsWith("frames: unknown(samples=0)"))
    }

    @Test
    fun `an early arm plus two real frames yields a parseable frames line`() {
        // The early seam is what the module uses at start/screen-on, so a dump seconds later already
        // has a live (or completed) window instead of arming at the instant the line is read.
        FrameSampler.ensureArmed()
        FrameSampler.noteFrameForTest(1_000_000_000L)
        FrameSampler.noteFrameForTest(1_016_000_000L)
        FrameSampler.noteFrameForTest(1_033_000_000L)

        val line = FrameSampler.line()
        assertTrue(line, line.startsWith("frames: samples=2"))
        assertTrue(line, line.contains("total=2"))
    }

    @Test
    fun `a completed window carries its age and turns stale after fifteen seconds`() {
        var now = 100_000L
        FrameSampler.setClockForTest { now }
        val stats = FrameSampler.statsOf(listOf(10L, 20L, 40L, 50L))

        FrameSampler.completeWindowForTest(stats, atElapsed = now - 1_000L)
        val fresh = FrameSampler.line()
        assertTrue(fresh, fresh.startsWith("frames: samples=4"))
        assertTrue(fresh, fresh.contains("ageMs=1000"))

        FrameSampler.completeWindowForTest(stats, atElapsed = now - 16_000L)
        val stale = FrameSampler.line()
        assertTrue(stale, stale.startsWith("frames: unknown(stale ageMs=16000)"))
    }
}
