package io.github.kvmy666.duostatusbar.hook.diag

/**
 * The privacy boundary of the new dump (logging-upgrade.md §6).
 *
 * A content description is reduced to a fixed status vocabulary before it can reach a report. Carrier
 * names, phone numbers, emails, SSIDs and account names are dropped because they are neither a known
 * status word nor a number adjacent to a `%`/`bars` value. A resource entry name is reduced to a closed
 * data-type token, and every other value becomes one bounded token with no whitespace.
 */
internal object IosSanitize {

    private const val MAX_CONTENT_DESCRIPTION = 48
    private const val MAX_TOKEN = 48
    private const val MAX_CLASS = 64

    /** Only these words may survive a content description; `carrier` is deliberately absent. */
    private val KNOWN_WORDS = setOf(
        "mobile", "network", "signal", "bars", "wifi", "wi-fi", "battery", "percent",
        "charging", "full", "no", "service", "sim", "roaming", "airplane"
    )

    private val WHITESPACE = Regex("\\s+")
    private val NON_LABEL = Regex("[^a-z0-9]+")

    /**
     * §6: letters/digits/space/%/+/-/._ are kept, everything else is a separator; only the fixed status
     * vocabulary and a 0..100 number next to `%`/`bars` survive; the result is 48 chars max with spaces
     * joined by `_`; empty becomes `none`.
     */
    fun contentDescription(text: CharSequence?): String {
        val raw = text?.toString() ?: return "none"
        if (raw.isEmpty()) return "none"
        val filtered = StringBuilder(raw.length)
        for (ch in raw) {
            when {
                ch.isLetterOrDigit() -> filtered.append(ch)
                ch == ' ' || ch == '%' || ch == '+' || ch == '-' || ch == '.' || ch == '_' ->
                    filtered.append(ch)
                else -> filtered.append(' ')
            }
        }
        val parts = filtered.toString().lowercase().split(WHITESPACE).filter { it.isNotEmpty() }
        if (parts.isEmpty()) return "none"
        val kept = ArrayList<String>(parts.size)
        for (index in parts.indices) {
            val word = parts[index].trim('.', ':', ';')
            if (word.isEmpty()) continue
            if (word in KNOWN_WORDS) {
                kept.add(word)
                continue
            }
            val numeric = numericPercent(word)
            if (numeric != null) {
                val hasPercent = numeric.second
                val adjacentBars =
                    (index + 1 < parts.size && parts[index + 1].trim('.', ':', ';') == "bars") ||
                        (index > 0 && parts[index - 1].trim('.', ':', ';') == "bars")
                if (hasPercent || adjacentBars) kept.add(numeric.first)
            }
        }
        if (kept.isEmpty()) return "none"
        val joined = kept.joinToString("_")
        return if (joined.length > MAX_CONTENT_DESCRIPTION) {
            joined.substring(0, MAX_CONTENT_DESCRIPTION)
        } else {
            joined
        }
    }

    /** Returns (token, hadPercent) when [word] is 0..100 numeric, else null. */
    private fun numericPercent(word: String): Pair<String, Boolean>? {
        val hasPercent = word.endsWith("%")
        val digits = if (hasPercent) word.dropLast(1) else word
        if (digits.isEmpty() || digits.length > 3) return null
        if (!digits.all { it.isDigit() }) return null
        val value = digits.toIntOrNull() ?: return null
        if (value < 0 || value > 100) return null
        return word to hasPercent
    }

    /**
     * Reduces a system resource entry name to one closed data-type token. A name that exists but names no
     * known technology is `other`; a missing name is `none`.
     */
    fun label(resEntryName: String?): String {
        val raw = resEntryName?.trim().orEmpty().lowercase()
        if (raw.isEmpty()) return "none"
        val parts = raw.split(NON_LABEL).filter { it.isNotEmpty() }
        if (parts.isEmpty()) return "none"
        val tokens = parts.toSet()
        val plus = "plus" in tokens
        return when {
            "5g" in tokens && plus -> "5g_plus"
            "lte" in tokens && plus -> "lte_plus"
            "h" in tokens && plus -> "h_plus"
            "5g" in tokens -> "5g"
            "lte" in tokens -> "lte"
            "4g" in tokens -> "4g"
            "3g" in tokens -> "3g"
            "2g" in tokens -> "2g"
            "1x" in tokens -> "1x"
            "evdo" in tokens -> "evdo"
            "nr" in tokens -> "nr"
            "umts" in tokens -> "umts"
            "hsdpa" in tokens -> "hsdpa"
            "hspa" in tokens -> "hspa"
            "gprs" in tokens -> "gprs"
            "dc" in tokens -> "dc"
            "h" in tokens -> "h"
            "e" in tokens -> "e"
            else -> "other"
        }
    }

    /** One token: whitespace becomes `_`, control characters are dropped, capped, never blank. */
    fun token(value: String?, fallback: String = "none", max: Int = MAX_TOKEN): String {
        val fallbackToken = fallback.ifBlank { "none" }
        val raw = value?.trim() ?: return fallbackToken
        if (raw.isEmpty()) return fallbackToken
        val builder = StringBuilder(raw.length)
        for (ch in raw) {
            when {
                ch.isWhitespace() -> builder.append('_')
                ch.isISOControl() -> Unit
                else -> builder.append(ch)
            }
        }
        val out = builder.toString()
        val cap = max.coerceAtLeast(0)
        val bounded = if (out.length > cap) out.substring(0, cap) else out
        return bounded.ifBlank { fallbackToken }
    }

    /** The simple class name only; a package path and any whitespace are dropped; never blank. */
    fun className(value: String?): String {
        val raw = value?.trim().orEmpty()
        if (raw.isEmpty()) return "none"
        val simple = raw.substringAfterLast('.')
        val builder = StringBuilder(simple.length)
        for (ch in simple) {
            if (!ch.isWhitespace() && !ch.isISOControl()) builder.append(ch)
        }
        val out = builder.toString()
        if (out.isBlank()) return "none"
        return if (out.length > MAX_CLASS) out.substring(0, MAX_CLASS) else out
    }
}
