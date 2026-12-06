package io.github.kvmy666.duostatusbar.settings

/**
 * R37: the stable token naming what made a report pulse run.
 *
 * The token is the one fact that was missing from the automatic report: today the auto block shows the
 * *previous* pulse, so a report could not say whether boot, app open, a package replace or the 24 h
 * periodic run caused it. Tokens are lowercase, normalised to `[a-z0-9:-]` and capped, so the same
 * trigger always renders the same way and the dedup key can be built from it.
 */
internal object ReportTrigger {

    /** The WorkManager input key carrying the token from the enqueue to the worker. */
    const val KEY = "report_trigger"

    const val BASELINE = "baseline"
    const val PERIODIC = "periodic"
    const val LEGACY = "legacy"

    /** The longest token the schema prints, so a cause can never grow the header unbounded. */
    const val MAX_LEN = 48

    /** `first:<cause>`, e.g. `first:app-open`, `first:boot`, `first:consent-toggle`. */
    fun first(cause: String): String = compose("first:", cause)

    /** `manual:<category>`, e.g. `manual:device-support`. */
    fun manual(category: String): String = compose("manual:", category)

    /**
     * The token a worker/header should print. A missing or blank stored key is [LEGACY], because old
     * queued work predates the key and must never crash or read as blank. A retry appends `:retryN`,
     * while the base token stays unchanged for the dedup key.
     */
    fun from(raw: String?, attempt: Int = 0): String {
        val base = normalize(raw.orEmpty()).ifBlank { LEGACY }
        if (attempt <= 0) return base
        // The final token must stay within the schema cap: truncate the base so the retry suffix fits.
        val suffix = ":retry$attempt"
        val room = (MAX_LEN - suffix.length).coerceAtLeast(0)
        return (base.take(room) + suffix).take(MAX_LEN)
    }

    /** Lowercase, keep `[a-z0-9:-]`, collapse other runs (and repeated dashes) to one dash, cap. */
    fun normalize(raw: String): String {
        val mapped = raw.trim().lowercase().map { ch ->
            if (ch in 'a'..'z' || ch in '0'..'9' || ch == ':' || ch == '-') ch else '-'
        }.joinToString("")
        return mapped.replace(Regex("-+"), "-").trim('-').take(MAX_LEN)
    }

    private fun compose(prefix: String, value: String): String {
        val token = prefix + normalize(value).ifBlank { "unknown" }
        return token.take(MAX_LEN)
    }
}
