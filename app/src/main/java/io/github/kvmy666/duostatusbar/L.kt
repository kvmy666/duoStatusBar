package io.github.kvmy666.duostatusbar

import android.util.Log
import de.robv.android.xposed.XposedBridge
import io.github.kvmy666.duostatusbar.hook.LogDedupe

/**
 * Minimal logger used everywhere in the module.
 *
 * Two sinks on purpose:
 *  - logcat (tag `DuoSB`)  → works on stock ROMs, `adb logcat -s DuoSB` while developing (FR-26).
 *  - XposedBridge.log       → the sink that always works: LSPosed routes it to
 *                             `/data/adb/lspd/log/modules_<boot>.log` (tag `LSPosedFramework`).
 *
 * **Use this, never `android.util.Log` directly.** Measured on the target device (OnePlus 15 /
 * OxygenOS 16): `android.util.Log` calls made from inside SystemUI do not reach logcat at all - the ROM
 * runs a filtered logd, and the tag is nowhere in the buffer even though the code ran. During Phase 3
 * verification that made a *working* module look completely dead: every stage "failed" because the only
 * sink the checks could read was empty. `tools/route-module-logs.py` keeps the sources on this path.
 *
 * The XposedBridge sink is wrapped because it only exists inside a hooked process - in the app itself it
 * throws and logging is logcat-only. Every method swallows its own errors: logging must never be the
 * reason SystemUI dies (FR-21).
 */
object L {

    const val TAG = "DuoSB"

    /** How many of the most recent lines the module keeps to hand to the app. Bounded, so no leak. */
    private const val MAX_RECENT_LINES = 600

    /** Byte bound for the recent log (2 MB of UTF-8), whichever hits first with the line bound. */
    private const val MAX_RECENT_BYTES = 2 * 1024 * 1024

    /** How many stack frames [stack] prints at most, so one caught exception cannot flood a report. */
    private const val MAX_STACK_FRAMES = 8

    private val ringLock = Any()

    /** Keys already reported by [stack]: `where|exceptionClass`, once per process (m2). */
    private val stackSeen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /**
     * Bounded, insertion-ordered fold of the recent log. The key is the line without its leading
     * epoch, so identical messages collapse instead of filling the ring (a field report was 82.3% one
     * repeated line). A value update keeps its insertion position, so the first occurrence never moves.
     */
    private val ring = LinkedHashMap<String, LogDedupe.Entry>(MAX_RECENT_LINES)

    /** Tracked UTF-8 byte size of the rendered recent log (lines plus their separators). */
    private var recentBytes = 0

    /**
     * `process=<name> pid=<pid> ` in front of every line. Cached once: the identity cannot change in a
     * process, and `record` runs for every line on the status-bar path.
     */
    @Volatile
    private var identityPrefix: String? = null

    private fun prefix(): String {
        val cached = identityPrefix
        if (cached != null) return cached
        return synchronized(ringLock) {
            identityPrefix ?: ProcessIdentity.prefix().also { identityPrefix = it }
        }
    }

    /**
     * One entry point for every level. The XposedBridge sink carries no level, so nothing is lost by
     * sending `w`/`d`/`v`/`e` through the same path - and keeping them visible is the whole point: a
     * warning that never arrives is worse than no warning, because it looks like silence.
     *
     * Every line carries the process/pid prefix, in both sinks *and* the in-memory ring, so a report
     * can tell a main-process line from a side-process one without relying on LSPosed's header.
     */
    private fun both(msg: String) {
        val line = prefix() + msg
        record(line)
        sinks(line)
    }

    /** Writes to both sinks without keeping the line (used for the bulky diagnostic dump). */
    fun diag(msg: String) = sinks(prefix() + msg)

    private fun sinks(msg: String) {
        try {
            Log.i(TAG, msg)
        } catch (_: Throwable) {
        }
        try {
            XposedBridge.log("$TAG | $msg")
        } catch (_: Throwable) {
        }
    }

    /**
     * Keeps the last [MAX_RECENT] lines in memory so the module can push its own log to the app through
     * the settings channel. This is what makes a report self-contained on a device where the app cannot
     * get root: reading LSPosed's log file needs `su`, and on a locked-bootloader root `su` is often not
     * runnable from the app at all ("Cannot run program su: error=2"). The module already has every line;
     * it just hands them over. Never throws, never blocks on a lock for long.
     */
    private fun record(msg: String) {
        try {
            val line = System.currentTimeMillis().toString() + " " + msg
            val key = LogDedupe.key(line)
            synchronized(ringLock) {
                val existing = ring[key]
                if (existing == null) {
                    val lineBytes = line.toByteArray(Charsets.UTF_8).size
                    val wasEmpty = ring.isEmpty()
                    val at = LogDedupe.epoch(line)
                    ring[key] = LogDedupe.Entry(line, 1, at, at)
                    recentBytes += lineBytes + if (wasEmpty) 0 else 1
                } else {
                    val before = LogDedupe.render(existing)
                    val updated = existing.copy(
                        count = existing.count + 1,
                        lastAt = LogDedupe.epoch(line)
                    )
                    ring[key] = updated
                    // A repeat only grows the rendered line by the new suffix.
                    recentBytes += LogDedupe.render(updated).toByteArray(Charsets.UTF_8).size -
                        before.toByteArray(Charsets.UTF_8).size
                }
                evict()
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * Enforces the line and byte bounds by dropping the oldest entry. Removing the key is deliberate:
     * a later occurrence of the same message then starts a fresh entry instead of reviving a stale one.
     */
    private fun evict() {
        val iterator = ring.entries.iterator()
        while (ring.isNotEmpty() &&
            (ring.size > MAX_RECENT_LINES || recentBytes > MAX_RECENT_BYTES) &&
            iterator.hasNext()
        ) {
            val removed = iterator.next().value
            iterator.remove()
            val removedBytes = LogDedupe.render(removed).toByteArray(Charsets.UTF_8).size
            recentBytes -= if (ring.isEmpty()) removedBytes else removedBytes + 1
            if (recentBytes < 0) recentBytes = 0
        }
    }

    /**
     * Writes a caught exception with its stack frames, once per [where] and exception class.
     *
     * A report must carry the module's own caught exceptions with frames, or the stage that failed and
     * the line that threw are invisible (m2). The summary line is always the same shape; up to
     * [MAX_STACK_FRAMES] frames follow. Repeats are dropped process-wide, and the whole method is
     * fail-silent so logging can never be the reason SystemUI dies (FR-21).
     */
    fun stack(where: String, t: Throwable?) {
        try {
            val key = "$where|${t?.javaClass?.name ?: "null"}"
            if (!stackSeen.add(key)) return
            both("$where FAILED(stack) -> ${t?.javaClass?.name}: ${t?.message}")
            val frames = t?.stackTrace ?: return
            for (frame in frames.take(MAX_STACK_FRAMES)) {
                both("  at $frame")
            }
        } catch (_: Throwable) {
        }
    }

    /** Runs [block]; on any Throwable it writes the bounded stack via [stack] and returns normally. */
    inline fun guardStack(where: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            stack(where, t)
        }
    }

    /** Test-only: clears the recent ring so retention tests start from a known empty state. */
    internal fun clearRecentForTest() {
        try {
            synchronized(ringLock) {
                ring.clear()
                recentBytes = 0
                identityPrefix = null
            }
        } catch (_: Throwable) {
        }
    }

    /** Test-only: forgets the [stack] keys so a stack can be emitted again. */
    internal fun clearStackForTest() {
        try {
            stackSeen.clear()
        } catch (_: Throwable) {
        }
    }

    /** The recent module log, oldest first, as one text block. Empty when nothing was logged yet. */
    fun recentText(): String = try {
        synchronized(ringLock) { ring.values.joinToString("\n") { LogDedupe.render(it) } }
    } catch (_: Throwable) {
        ""
    }

    fun i(msg: String) = both(msg)

    fun w(msg: String) = both(msg)

    fun d(msg: String) = both(msg)

    fun e(msg: String) = both(msg)

    fun e(where: String, t: Throwable?) {
        both("$where FAILED -> ${t?.javaClass?.name}: ${t?.message}")
    }

    /** Runs [block]; on any Throwable it logs and returns normally (fail-silent, FR-21). */
    inline fun guard(where: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            e(where, t)
        }
    }
}
