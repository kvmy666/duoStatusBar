package io.github.kvmy666.duostatusbar.hook.v3

import android.os.SystemClock

/**
 * R43-A safety net: a surface whose host is re-created more than [limit] times inside [windowMs] is
 * stopped instead of being allowed to churn the tree forever. The guard is general (no vendor shape)
 * and independent of [HideReassertGuard].
 *
 * The rule is a sliding window per surface: the first [limit] creations are accepted; the next one
 * inside the window trips with [Trip.creates] = the number of creations in the window (limit + 1).
 */
internal class SurfaceChurnGuard(
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val limit: Int = DEFAULT_LIMIT,
    private val clock: () -> Long = { SystemClock.uptimeMillis() }
) {

    /** One trip: [surface] created [creates] hosts inside [windowMs]. */
    data class Trip(val surface: IosV3Surface, val creates: Int, val windowMs: Long)

    private val events: MutableMap<IosV3Surface, ArrayDeque<Long>> = HashMap()

    /** Records one host creation for [surface]; returns the trip when the window is exceeded. */
    fun onCreation(surface: IosV3Surface): Trip? {
        val now = clock()
        val times = events.getOrPut(surface) { ArrayDeque() }
        while (times.isNotEmpty() && now - times.first() > windowMs) times.removeFirst()
        times.addLast(now)
        return if (times.size > limit) Trip(surface, times.size, windowMs) else null
    }

    /** Clears every surface's history (start/stop). */
    fun reset() {
        events.clear()
    }

    internal companion object {
        const val DEFAULT_WINDOW_MS = 10_000L
        const val DEFAULT_LIMIT = 3
    }
}
