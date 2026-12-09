package io.github.kvmy666.duostatusbar.hook.diag

import android.os.Looper
import android.view.Choreographer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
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

    /**
     * R43-B item 1: the real Choreographer callback must re-post itself until the window ends. The
     * old code posted once from `beginOnMain`, then the first `onFrame` returned without re-posting,
     * so `active` stayed true forever, no window completed, and every u1210 report printed
     * `frames: unknown(samples=0)`.
     *
     * The fake ticker stores the callbacks the sampler posts; the test drives only those callbacks at
     * 16 ms steps. Repeating the whole scenario 100 times proves the loop is not timing/race dependent.
     */
    @Test
    fun `the posted callback re-posts until the window completes and then stops`() {
        val stepNanos = 16_000_000L
        val startNanos = 1_000_000_000L
        repeat(100) { run ->
            FrameSampler.resetForTest()
            // Freeze the age clock so the `frames:` text is stable after completion.
            FrameSampler.setClockForTest { 1_000_000L }
            val ticker = FakeTicker()
            FrameSampler.setTickerForTest(ticker)

            FrameSampler.arm()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("run $run: arm posts exactly one callback", 1, ticker.posts)

            val first = ticker.next()
            assertNotNull("run $run: arm must post a callback", first)
            first!!.doFrame(startNanos)

            var frames = 1
            var timeNanos = startNanos
            var callback = ticker.next()
            while (callback != null) {
                timeNanos += stepNanos
                callback.doFrame(timeNanos)
                frames++
                callback = ticker.next()
            }

            val line = FrameSampler.line()
            assertTrue(
                "run $run: the window must complete; got `$line` " +
                    "(on 18d079f only the first post happens, so it stays unknown(samples=0))",
                line.startsWith("frames: samples=")
            )
            val samples = Regex("""samples=(\d+)""").find(line)!!.groupValues[1].toInt()
            assertEquals("run $run: samples = frames - 1", frames - 1, samples)

            val elapsedMs = (timeNanos - startNanos) / 1_000_000L
            assertTrue(
                "run $run: the window must end near ${FrameSampler.WINDOW_MS} ms, was $elapsedMs",
                elapsedMs >= FrameSampler.WINDOW_MS && elapsedMs <= FrameSampler.WINDOW_MS + 16L
            )
            assertTrue("run $run: no callback may remain posted", ticker.isEmpty())

            // A manual frame after completion must not be counted or re-post anything.
            val before = FrameSampler.line()
            first.doFrame(timeNanos + stepNanos)
            assertEquals("run $run: a finished window must ignore a stray frame", before, FrameSampler.line())
            assertTrue("run $run: a finished window must not re-post", ticker.isEmpty())
        }
    }

    /** Test double: records the callbacks the sampler posts, like the Choreographer would run later. */
    private class FakeTicker : FrameSampler.FrameTicker {
        private val pending = ArrayDeque<Choreographer.FrameCallback>()
        var posts = 0
            private set

        override fun post(cb: Choreographer.FrameCallback) {
            posts++
            pending.addLast(cb)
        }

        override fun remove(cb: Choreographer.FrameCallback) {
            pending.remove(cb)
        }

        fun next(): Choreographer.FrameCallback? = pending.removeFirstOrNull()

        fun isEmpty(): Boolean = pending.isEmpty()
    }
}
