package io.github.kvmy666.duostatusbar.hook.v3.trace

import java.util.ArrayDeque
import java.util.Locale

/**
 * Bounded, off-by-default pull trace for the iOS v3 engine.
 *
 * The merge wired `IosV3Runtime.tracePull(...)` at `DuoHook.onPanelExpansionChanged`, and that call
 * reaches [frame]. The trace is only useful with the iOS v3 beta on, and it stays off unless the app
 * publishes `v3PullTrace` (see `DuoHook.settingsApply`).
 *
 * When off, [frame] returns before formatting or allocating anything. When on, each frame is
 * formatted once into a fixed ring of [MAX_FRAMES] lines; the lines are handed to a report by
 * [dumpLines] and are never logged per frame (that would flood the module log).
 *
 * A session auto-off after [AUTO_OFF_MS] (5 minutes) so a forgotten developer switch cannot record
 * forever. The user's request is tracked separately from the live window: repeating `enabled = true`
 * after the window closed does not re-arm, while a false -> true transition starts a fresh session
 * and clears the previous one. Turning the trace off keeps the buffer so the next report still carries
 * the last session.
 */
internal object PullTrace {

    /** Hard cap on retained frames; the oldest is dropped first. */
    private const val MAX_FRAMES = 2000

    /** Recording window after a false -> true transition: 5 minutes. */
    internal const val AUTO_OFF_MS = 5 * 60 * 1000L

    /** Longest free-text field (surface, bounds, ignored slots) kept on a line. */
    private const val MAX_TEXT = 120

    private val lock = Any()
    private val ring = ArrayDeque<String>(MAX_FRAMES)

    /** The latest request from the settings apply; kept after the window closes to block re-arming. */
    private var wanted = false

    /** Monotonic milliseconds at which the current session was armed. */
    private var armedAtMs = 0L

    /** Strictly increasing on each false -> true arm; guards a frame formatted across a re-arm. */
    private var sessionToken = 0L

    /**
     * True while the window is open. Volatile so [frame] can skip locking entirely when off, which is
     * the common case (the trace is a developer/report switch).
     */
    @Volatile
    private var recording = false

    /**
     * Test seam: a plain millisecond clock so JUnit does not need Robolectric or Android stubs.
     * Defaults to monotonic [System.nanoTime] milliseconds.
     */
    internal var clockForTest: (() -> Long)? = null

    /** Test seam: runs after formatting and before the token-guarded append. */
    internal var beforeAppendForTest: (() -> Unit)? = null

    private fun now(): Long = clockForTest?.invoke() ?: (System.nanoTime() / 1_000_000L)

    /**
     * Whether a frame would be recorded right now. The getter also closes an expired window, so it is
     * false after [AUTO_OFF_MS] even when the last settings apply said `true`.
     */
    var enabled: Boolean
        get() = recording && synchronized(lock) { stillActiveLocked() }
        set(value) {
            synchronized(lock) {
                if (!value) {
                    wanted = false
                    recording = false
                    return
                }
                if (wanted) {
                    // A repeated `true` is not a re-arm. If the window already closed, this stays off
                    // until the setting goes false and true again.
                    if (!stillActiveLocked()) recording = false
                    return
                }
                // false -> true: a fresh session. The old trace must not be mistaken for this one.
                wanted = true
                ring.clear()
                armedAtMs = now()
                sessionToken += 1
                recording = true
            }
        }

    /**
     * Records one pull frame when the trace is active. Formatting and allocation happen only after the
     * off check, so a disabled trace costs a volatile read and nothing else.
     */
    fun frame(
        surface: String,
        fraction: Float,
        blockVisible: Boolean,
        blockAlpha: Float,
        blockBounds: String,
        heldVisibleDescendants: Int,
        ignoredSlots: String,
        pieces: String,
        creations: Int,
        reasserts: Int,
        rowWidth: Int = -1,
        headerAlpha: Float = -1f,
        ancestorAlpha: Float = -1f
    ) {
        if (!recording) return
        val timestampMs: Long
        val token: Long
        synchronized(lock) {
            if (!stillActiveLocked()) return
            token = sessionToken
            timestampMs = (now() - armedAtMs).coerceAtLeast(0L)
        }
        val line = formatLine(
            timestampMs = timestampMs,
            surface = surface,
            fraction = fraction,
            blockVisible = blockVisible,
            blockAlpha = blockAlpha,
            blockBounds = blockBounds,
            heldVisibleDescendants = heldVisibleDescendants,
            ignoredSlots = ignoredSlots,
            pieces = pieces,
            creations = creations,
            reasserts = reasserts,
            rowWidth = rowWidth,
            headerAlpha = headerAlpha,
            ancestorAlpha = ancestorAlpha
        )
        beforeAppendForTest?.invoke()
        synchronized(lock) {
            // The window may have closed or a new session may have started while the line was
            // formatted; a re-arm changes the token, so the old frame can never enter the new ring.
            if (token != sessionToken) return
            if (!stillActiveLocked()) return
            if (ring.size >= MAX_FRAMES) ring.removeFirst()
            ring.addLast(line)
        }
    }

    /** A copy of the retained frames, oldest first. Reading never removes them. */
    fun dumpLines(): List<String> = synchronized(lock) { ring.toList() }

    /** Test-only: retained frame count, without copying the lines. */
    internal fun sizeForTest(): Int = synchronized(lock) { ring.size }

    /** Test-only: drop the session, the buffer and the injected clock. */
    internal fun resetForTest() {
        synchronized(lock) {
            wanted = false
            recording = false
            armedAtMs = 0L
            sessionToken = 0L
            ring.clear()
            clockForTest = null
            beforeAppendForTest = null
        }
    }

    private fun stillActiveLocked(): Boolean {
        if (!recording) return false
        if (now() - armedAtMs >= AUTO_OFF_MS) {
            recording = false
            return false
        }
        return true
    }

    private fun formatLine(
        timestampMs: Long,
        surface: String,
        fraction: Float,
        blockVisible: Boolean,
        blockAlpha: Float,
        blockBounds: String,
        heldVisibleDescendants: Int,
        ignoredSlots: String,
        pieces: String,
        creations: Int,
        reasserts: Int,
        rowWidth: Int,
        headerAlpha: Float,
        ancestorAlpha: Float
    ): String = buildString {
        append("v3 trace: t=+").append(timestampMs).append("ms")
        append(" surface=").append(text(surface))
        append(" fraction=").append(decimal(fraction, 3))
        append(" block=").append(if (blockVisible) "visible" else "hidden")
        append(" alpha=").append(decimal(blockAlpha, 2))
        append(" bounds=").append(text(blockBounds))
        append(" heldVisible=").append(heldVisibleDescendants)
        append(" ignored=").append(text(ignoredSlots))
        append(" pieces=").append(text(pieces))
        append(" creations=").append(creations)
        append(" reasserts=").append(reasserts)
        append(" rowWidth=").append(rowWidth)
        append(" headerAlpha=").append(alpha(headerAlpha))
        append(" ancAlpha=").append(alpha(ancestorAlpha))
    }

    /** Clamps to 0..1, treats NaN as 0, and formats with a fixed decimal point under [Locale.ROOT]. */
    private fun decimal(value: Float, places: Int): String {
        val safe = if (value.isNaN()) 0f else value.coerceIn(0f, 1f)
        return String.format(Locale.ROOT, "%.${places}f", safe)
    }

    /** A trace alpha: three decimals, or `-1` when the snapshot did not know it. */
    private fun alpha(value: Float): String =
        if (!value.isFinite() || value < 0f) "-1" else decimal(value, 3)

    /** One-line free text: line breaks/tabs become spaces, trimmed, capped, blank becomes `-`. */
    private fun text(raw: String): String {
        val cleaned = raw.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ').trim()
        val capped = if (cleaned.length > MAX_TEXT) cleaned.substring(0, MAX_TEXT) else cleaned
        return capped.ifBlank { "-" }
    }
}

/**
 * The report section for [frames], or an empty string when there is nothing to append.
 *
 * Kept as a pure function so the reporter's dump assembly is plain-JUnit testable.
 */
internal fun traceSection(frames: List<String>): String {
    if (frames.isEmpty()) return ""
    return "=== v3 pull trace (${frames.size} frames) ===\n" +
        frames.joinToString("\n") + "\n"
}
