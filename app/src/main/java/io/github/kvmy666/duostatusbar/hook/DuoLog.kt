package io.github.kvmy666.duostatusbar.hook

import io.github.kvmy666.duostatusbar.BuildConfig
import io.github.kvmy666.duostatusbar.L

/**
 * Structured, single-line event logger for the hook/attach pipeline (T1a).
 *
 * Emits one stable line through [L.i] (no new sink) so the existing diag/report plumbing keeps working:
 *   ui=<v> surface=<v> stage=<v> class=<v> id=<v> hook=<v> result=<v> reason=<v> detail=<v> build=<v>
 *
 * Values are sanitised: single line, trimmed, control chars stripped/flattened, length-capped
 * (240 chars for `detail`, 160 for everything else) and obvious secrets redacted. This object never
 * accepts or logs TextView text - callers pass ids/bounds/reason codes only.
 */
internal object DuoLog {

    // Stable reason codes (current + future use).
    const val RESOLVE_NO_CANDIDATE = "RESOLVE_NO_CANDIDATE"
    const val HOOK_ABSENT = "HOOK_ABSENT"
    const val HOOK_INSTALL_FAILED = "HOOK_INSTALL_FAILED"
    const val ATTACH_ZERO_WIDTH = "ATTACH_ZERO_WIDTH"
    const val PANEL_HOOK_ABSENT = "PANEL_HOOK_ABSENT"
    const val PANEL_ALIAS_UNVERIFIED = "PANEL_ALIAS_UNVERIFIED"
    const val SURFACE_DISABLED = "SURFACE_DISABLED"
    const val RESTORE_FAILED = "RESTORE_FAILED"
    const val PROFILE_ASSET_MISSING = "PROFILE_ASSET_MISSING"

    private const val DETAIL_LIMIT = 240
    private const val FIELD_LIMIT = 160

    private val SECRET_KEYS = listOf(
        "ssid", "imei", "serial", "token", "password", "secret", "account", "email"
    )

    private val EMAIL_REGEX = Regex(
        "[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}"
    )

    fun event(
        ui: String,
        surface: String,
        stage: String,
        clazz: String = "-",
        id: String = "-",
        hook: String = "-",
        result: String,
        reason: String = "-",
        detail: String = "-",
        build: String = BuildConfig.VERSION_NAME
    ) {
        val line = buildString {
            append("ui=").append(sanitize(ui, FIELD_LIMIT))
            append(" surface=").append(sanitize(surface, FIELD_LIMIT))
            append(" stage=").append(sanitize(stage, FIELD_LIMIT))
            append(" class=").append(sanitize(clazz, FIELD_LIMIT))
            append(" id=").append(sanitize(id, FIELD_LIMIT))
            append(" hook=").append(sanitize(hook, FIELD_LIMIT))
            append(" result=").append(sanitize(result, FIELD_LIMIT))
            append(" reason=").append(sanitize(reason, FIELD_LIMIT))
            append(" detail=").append(sanitize(detail, DETAIL_LIMIT))
            append(" build=").append(sanitize(build, FIELD_LIMIT))
        }
        L.i(line)
    }

    internal fun sanitize(value: String, limit: Int): String {
        // Flatten to a single line and strip control chars.
        var s = value.replace("\r\n", " ").replace('\r', ' ').replace('\n', ' ')
        val sb = StringBuilder(s.length)
        for (c in s) {
            if (c.code < 0x20 || c.code == 0x7F) {
                // drop control chars other than the already-flattened newlines
                continue
            }
            sb.append(c)
        }
        s = sb.toString().trim()
        // Redact obvious secrets (case-insensitive).
        for (key in SECRET_KEYS) {
            val pattern = Regex(
                "(?i)(" + Regex.escape(key) + ")\\s*=\\s*(\"[^\"]*\"|'[^']*'|\\S+)"
            )
            s = pattern.replace(s) { m -> "${m.groupValues[1]}=[redacted]" }
        }
        // Redact email addresses.
        s = EMAIL_REGEX.replace(s, "[redacted]")
        if (s.length > limit) s = s.take(limit)
        if (s.isEmpty()) s = "-"
        return s
    }
}

/**
 * Folds repeated log lines so a flood of the same message consumes one rendered entry, not hundreds.
 *
 * A line's key is its text with only the leading 13-digit epoch (`^\d{13} `) removed; the process/pid
 * prefix and every number in the message are kept, so only genuinely identical messages collapse.
 * Pure and dependency-free so the in-memory ring and the report tests share exactly one rule.
 */
internal object LogDedupe {

    /** An insertion-ordered folded line: the first occurrence plus how often and when it was seen. */
    internal data class Entry(
        val first: String,
        val count: Int,
        val firstAt: Long,
        val lastAt: Long
    )

    /** Length of the epoch field plus its trailing space: `1796726114399 `. */
    private const val EPOCH_PREFIX_LENGTH = 14

    private fun hasEpoch(line: String): Boolean {
        if (line.length < EPOCH_PREFIX_LENGTH) return false
        if (line[13] != ' ') return false
        for (index in 0 until 13) {
            if (line[index] !in '0'..'9') return false
        }
        return true
    }

    /** The text used to decide whether two lines are the same message: strip only the epoch. */
    internal fun key(line: String): String =
        if (hasEpoch(line)) line.substring(EPOCH_PREFIX_LENGTH) else line

    /** The leading 13-digit epoch millis, or 0 when the line carries no timestamp. */
    internal fun epoch(line: String): Long =
        if (hasEpoch(line)) line.substring(0, 13).toLongOrNull() ?: 0L else 0L

    /** Renders one folded entry: an unrepeated line is byte-identical to its first occurrence. */
    internal fun render(entry: Entry): String =
        if (entry.count == 1) {
            entry.first
        } else {
            "${entry.first} ×${entry.count} first=${entry.firstAt} last=${entry.lastAt}"
        }

    /**
     * Collapses [lines] keeping each key's first occurrence in place and appending a count/window
     * suffix to repeats. Output order is the order of first appearance.
     */
    internal fun collapse(lines: List<String>): List<String> {
        val entries = LinkedHashMap<String, Entry>()
        for (line in lines) {
            val k = key(line)
            val at = epoch(line)
            val existing = entries[k]
            entries[k] = if (existing == null) {
                Entry(line, 1, at, at)
            } else {
                existing.copy(count = existing.count + 1, lastAt = at)
            }
        }
        return entries.values.map(::render)
    }
}