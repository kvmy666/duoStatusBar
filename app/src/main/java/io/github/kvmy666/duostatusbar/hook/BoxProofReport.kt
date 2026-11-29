package io.github.kvmy666.duostatusbar.hook

import io.github.kvmy666.duostatusbar.L

/**
 * Process-wide, rate-limited proof report (R22 rule 4).
 *
 * The first failure per surface is kept; later failures for the same surface are ignored, so a layout
 * loop cannot flood the log. A passing proof records and logs nothing, which is what keeps a healthy
 * OxygenOS dump byte-identical. The retained ancestor chain is what lets a future report name the view
 * responsible without another round trip.
 */
internal object BoxProofReport {

    private data class Entry(val line: String, val chain: List<String>)

    private val entries = LinkedHashMap<String, Entry>()

    /** Records [result] once per surface; returns true only when it became the surface's line. */
    @Synchronized
    fun record(result: BoxProofResult): Boolean {
        if (result.ok) return false
        if (entries.containsKey(result.surface)) return false
        entries[result.surface] = Entry(result.line, result.chainLines)
        try {
            L.w(result.line)
        } catch (_: Throwable) {
            // Logging must never be the reason a status bar fails.
        }
        return true
    }

    /** The one retained line for [surface], or null. */
    @Synchronized
    fun line(surface: String): String? = entries[surface]?.line

    /**
     * The dump lines: the retained proof line (two-space indent, matching the `module:` section) and
     * its ancestor chain. Empty while every proof passed.
     */
    @Synchronized
    fun dumpLines(): List<String> {
        if (entries.isEmpty()) return emptyList()
        val out = ArrayList<String>(entries.size * 4)
        for (entry in entries.values) {
            out += "  " + entry.line
            for (node in entry.chain) out += "    " + node
        }
        return out
    }

    /** Test-only: forget every surface so a test starts from a known empty process. */
    @Synchronized
    fun resetForTest() {
        entries.clear()
    }
}
