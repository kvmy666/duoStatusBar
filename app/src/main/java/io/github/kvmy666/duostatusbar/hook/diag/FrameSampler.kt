package io.github.kvmy666.duostatusbar.hook.diag

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer

/**
 * R41-B1: a bounded sampler for SystemUI's main-thread frame intervals.
 *
 * R42: it is armed early (the module's first draw and every real screen-on), not only when the report
 * line is read, so a dump taken seconds later can carry real samples. One window of at most [WINDOW_MS]
 * keeps at most [MAX_SAMPLES] intervals, then removes its Choreographer callback; a current completed
 * window is reused and only a stale one is re-armed. The main thread is only read, so a dump can never
 * block or perturb the bar. A window with fewer than two intervals, a stale window or a missing main
 * looper prints `frames: unknown(...)`; a measured window prints `frames: samples=...`.
 */
internal object FrameSampler {

    const val WINDOW_MS = 5000L
    const val MAX_SAMPLES = 600

    /** A completed window older than this is history, not a live frame rate; the line says so. */
    const val STALE_AFTER_MS = 15_000L

    internal data class FrameStats(
        val samples: Int,
        val over16_7: Int,
        val over33: Int,
        val p50: Double,
        val p95: Double,
        val p99: Double
    )

    private val lock = Any()
    private var active = false
    private var noMainLooper = false
    private var intervals = ArrayList<Long>(64)
    private var lastFrameNanos = 0L
    private var windowStartNanos = 0L
    private var completed: FrameStats? = null

    /** When [completed] was produced; the line carries its age so a stale window is never "current". */
    private var completedAtElapsed = 0L

    private var clock: () -> Long = { SystemClock.elapsedRealtime() }

    /**
     * R43-B item 1: a seam over Choreographer so a test can drive the real callback posts. The
     * production ticker delegates to the one Choreographer; a test installs a recording ticker.
     */
    internal interface FrameTicker {
        fun post(cb: Choreographer.FrameCallback)
        fun remove(cb: Choreographer.FrameCallback)
    }

    private val defaultTicker = object : FrameTicker {
        override fun post(cb: Choreographer.FrameCallback) {
            Choreographer.getInstance().postFrameCallback(cb)
        }

        override fun remove(cb: Choreographer.FrameCallback) {
            Choreographer.getInstance().removeFrameCallback(cb)
        }
    }

    private var ticker: FrameTicker = defaultTicker

    private val callback = Choreographer.FrameCallback { frameTimeNanos -> onFrame(frameTimeNanos) }

    /** Starts a sampling window once; safe from any thread and safe to call on every dump. */
    fun arm() {
        synchronized(lock) {
            if (active) return
        }
        val main = runCatching { Looper.getMainLooper() }.getOrNull()
        if (main == null) {
            noMainLooper = true
            return
        }
        val start = Runnable { beginOnMain() }
        if (Looper.myLooper() == main) {
            start.run()
        } else {
            runCatching { Handler(main).post(start) }
        }
    }

    /** R42: idempotent early arm; the module calls this before a dump so a window is already live. */
    fun ensureArmed() = ensureArmedInternal(restart = false)

    /**
     * R42: a real screen-on starts a fresh window, so the first dump after unlock can carry samples
     * from this session rather than a completed window measured before the screen went off.
     */
    fun onScreenOn() = ensureArmedInternal(restart = true)

    /**
     * Arms at most one window. A completed window that is still current is reused, so a dump does not
     * throw away a fresh measurement and start an empty one; once it is stale the next call re-arms.
     */
    private fun ensureArmedInternal(restart: Boolean) {
        synchronized(lock) {
            if (restart) completed = null
            if (active) return
            val done = completed
            if (!restart && done != null &&
                (clock() - completedAtElapsed).coerceAtLeast(0L) <= STALE_AFTER_MS
            ) {
                return
            }
        }
        arm()
    }

    private fun beginOnMain() {
        synchronized(lock) {
            if (active) return
            active = true
            intervals = ArrayList(64)
            lastFrameNanos = 0L
            windowStartNanos = 0L
        }
        val ok = runCatching {
            ticker.post(callback)
        }.isSuccess
        if (!ok) {
            synchronized(lock) {
                active = false
                noMainLooper = true
            }
        }
    }

    private fun onFrame(frameTimeNanos: Long) {
        var stop = false
        var repost = false
        synchronized(lock) {
            if (!active) return
            if (windowStartNanos == 0L) {
                // The first frame opens the window and must keep the chain alive; the old code
                // returned here without a re-post, so `active` stayed true forever and no window
                // ever completed (every u1210 dump printed `frames: unknown(samples=0)`).
                windowStartNanos = frameTimeNanos
                lastFrameNanos = frameTimeNanos
                repost = true
            } else {
                val deltaNanos = frameTimeNanos - lastFrameNanos
                lastFrameNanos = frameTimeNanos
                if (deltaNanos > 0) {
                    intervals.add(deltaNanos / 1_000_000L)
                }
                val elapsedMs = (frameTimeNanos - windowStartNanos) / 1_000_000L
                if (elapsedMs >= WINDOW_MS || intervals.size >= MAX_SAMPLES) {
                    stop = true
                } else {
                    repost = true
                }
            }
        }
        if (stop) {
            runCatching { ticker.remove(callback) }
            synchronized(lock) {
                completed = statsOf(ArrayList(intervals))
                completedAtElapsed = clock()
                active = false
            }
        } else if (repost) {
            runCatching { ticker.post(callback) }
        }
    }

    /** The exact `frames:` line; a window with fewer than two intervals is `unknown`. */
    fun line(): String {
        val stats: FrameStats?
        val ageMs: Long?
        val noLooper: Boolean
        synchronized(lock) {
            val done = completed
            stats = done ?: if (intervals.isEmpty()) null else statsOf(ArrayList(intervals))
            ageMs = if (done != null) (clock() - completedAtElapsed).coerceAtLeast(0L) else null
            noLooper = noMainLooper
        }
        if (noLooper) return "frames: unknown(no_main_looper)"
        // A finished window is only current briefly. Past the stale bound, say so instead of reporting
        // an old frame rate as if it had just been measured.
        if (ageMs != null && ageMs > STALE_AFTER_MS) {
            return "frames: unknown(stale ageMs=$ageMs)"
        }
        if (stats == null || stats.samples < 2) {
            return "frames: unknown(samples=${stats?.samples ?: 0})"
        }
        return "frames: samples=${stats.samples} total=${stats.samples}" +
            " over16_7=${stats.over16_7} over33=${stats.over33}" +
            " p50=${fmt(stats.p50)}ms p95=${fmt(stats.p95)}ms p99=${fmt(stats.p99)}ms" +
            " ageMs=${ageMs ?: 0L} windowMs=$WINDOW_MS scope=systemui-main source=choreographer"
    }

    /** Pure interval statistics; [FrameStats.samples] is the interval count. */
    fun statsOf(intervals: List<Long>): FrameStats {
        if (intervals.isEmpty()) return FrameStats(0, 0, 0, 0.0, 0.0, 0.0)
        val sorted = intervals.sorted()
        return FrameStats(
            samples = sorted.size,
            over16_7 = sorted.count { it.toDouble() > 16.7 },
            over33 = sorted.count { it > 33L },
            p50 = percentile(sorted, 50),
            p95 = percentile(sorted, 95),
            p99 = percentile(sorted, 99)
        )
    }

    /** Nearest-rank percentile over an already sorted list. */
    private fun percentile(sorted: List<Long>, percent: Int): Double {
        if (sorted.isEmpty()) return 0.0
        val rank = Math.ceil(percent / 100.0 * sorted.size).toInt()
        val index = (rank - 1).coerceIn(0, sorted.size - 1)
        return sorted[index].toDouble()
    }

    private fun fmt(value: Double): String = String.format(java.util.Locale.US, "%.1f", value)

    /** Test isolation: drop the completed/current window; no callback is posted. */
    fun resetForTest() {
        synchronized(lock) {
            active = false
            noMainLooper = false
            intervals = ArrayList(64)
            lastFrameNanos = 0L
            windowStartNanos = 0L
            completed = null
            completedAtElapsed = 0L
            clock = { SystemClock.elapsedRealtime() }
            ticker = defaultTicker
        }
    }

    /** Test seam: replace the Choreographer posts with a recording ticker. */
    internal fun setTickerForTest(value: FrameTicker) {
        synchronized(lock) { ticker = value }
    }

    /** Test seam: inject a wall clock so the age/stale rule is provable without real time. */
    internal fun setClockForTest(value: () -> Long) {
        synchronized(lock) { clock = value }
    }

    /** Test seam: install a completed window as if the Choreographer callback had stopped. */
    internal fun completeWindowForTest(stats: FrameStats, atElapsed: Long) {
        synchronized(lock) {
            completed = stats
            completedAtElapsed = atElapsed
            active = false
        }
    }

    /** Test seam: deliver one frame timestamp exactly as the Choreographer callback would. */
    internal fun noteFrameForTest(frameTimeNanos: Long) = onFrame(frameTimeNanos)
}
