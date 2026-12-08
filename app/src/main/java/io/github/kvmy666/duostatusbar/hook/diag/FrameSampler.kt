package io.github.kvmy666.duostatusbar.hook.diag

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer

/**
 * R41-B1: a bounded sampler for SystemUI's main-thread frame intervals.
 *
 * It is armed at report time, never at boot: one window of at most [WINDOW_MS] keeps at most
 * [MAX_SAMPLES] intervals, then removes its Choreographer callback. The main thread is only read, so a
 * dump can never block or perturb the bar. The first dump after a fresh arm has no interval yet and
 * prints `frames=unknown(...)`; a later dump reads the completed window.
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

    private fun beginOnMain() {
        synchronized(lock) {
            if (active) return
            active = true
            intervals = ArrayList(64)
            lastFrameNanos = 0L
            windowStartNanos = 0L
        }
        val ok = runCatching {
            Choreographer.getInstance().postFrameCallback(callback)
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
        synchronized(lock) {
            if (!active) return
            if (windowStartNanos == 0L) {
                windowStartNanos = frameTimeNanos
                lastFrameNanos = frameTimeNanos
                return
            }
            val deltaNanos = frameTimeNanos - lastFrameNanos
            lastFrameNanos = frameTimeNanos
            if (deltaNanos > 0) {
                intervals.add(deltaNanos / 1_000_000L)
            }
            val elapsedMs = (frameTimeNanos - windowStartNanos) / 1_000_000L
            if (elapsedMs >= WINDOW_MS || intervals.size >= MAX_SAMPLES) stop = true
        }
        if (stop) {
            runCatching { Choreographer.getInstance().removeFrameCallback(callback) }
            synchronized(lock) {
                completed = statsOf(ArrayList(intervals))
                completedAtElapsed = clock()
                active = false
            }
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
        if (noLooper) return "frames=unknown(no_main_looper)"
        // A finished window is only current briefly. Past the stale bound, say so instead of reporting
        // an old frame rate as if it had just been measured.
        if (ageMs != null && ageMs > STALE_AFTER_MS) {
            return "frames=unknown(stale ageMs=$ageMs)"
        }
        if (stats == null || stats.samples < 2) {
            return "frames=unknown(samples=${stats?.samples ?: 0})"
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
        }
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
}
