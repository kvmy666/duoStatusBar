package io.github.kvmy666.duostatusbar.hook.diag

/**
 * The once-per-process store behind the R26 logging upgrade (logging-upgrade.md §2.3).
 *
 * A line is recorded the first time a fact is observed and re-emitted from [snapshot] on every later
 * dump, so an expensive view walk or reflection read happens once and a report taken later still carries
 * the evidence. [note] is the updating variant for the hide proof: it records only when the text really
 * changed, so a per-touch boolean does not grow the dump.
 *
 * This store is pure Kotlin (no Android imports) and is the only owner of the bounded counters. It never
 * throws: a bad line is dropped and the previous state is kept, because a dump bug must not take System UI
 * down. Callers use the [MAX_*] bounds to stop a walk before it floods the report.
 */
internal object IosDiag {

    const val MAX_LINE = 240
    const val MAX_SLOTS_PER_SURFACE = 16
    const val MAX_TOTAL_SLOTS = 40
    const val MAX_SURFACES = 5

    /** Insertion order matters: the dump emits the lines in the order they were first observed. */
    private val lines = LinkedHashMap<String, String>()

    /** Stores [line] under [key] once. Returns true only on the first successful record. */
    @Synchronized
    fun record(key: String, line: String): Boolean = try {
        if (key.isBlank()) {
            false
        } else {
            val cleaned = clean(line)
            when {
                cleaned == null -> false
                lines.containsKey(key) -> false
                else -> {
                    lines[key] = cleaned
                    true
                }
            }
        }
    } catch (_: Throwable) {
        false
    }

    /** Inserts or updates [key]. Returns true only when the stored text changed. */
    @Synchronized
    fun note(key: String, line: String): Boolean = try {
        if (key.isBlank()) {
            false
        } else {
            val cleaned = clean(line)
            when {
                cleaned == null -> false
                lines[key] == cleaned -> false
                else -> {
                    lines[key] = cleaned
                    true
                }
            }
        }
    } catch (_: Throwable) {
        false
    }

    @Synchronized
    fun has(key: String): Boolean = try {
        lines.containsKey(key)
    } catch (_: Throwable) {
        false
    }

    /** The stored lines (not keys) in stable insertion order, limited to keys starting with [prefix]. */
    @Synchronized
    fun snapshot(prefix: String = ""): List<String> = try {
        if (prefix.isEmpty()) {
            lines.values.toList()
        } else {
            lines.entries.filter { it.key.startsWith(prefix) }.map { it.value }
        }
    } catch (_: Throwable) {
        emptyList()
    }

    @Synchronized
    fun count(prefix: String = ""): Int = try {
        if (prefix.isEmpty()) lines.size else lines.keys.count { it.startsWith(prefix) }
    } catch (_: Throwable) {
        0
    }

    @Synchronized
    fun resetForTest() {
        try {
            lines.clear()
        } catch (_: Throwable) {
            // Nothing to do: a store that cannot be cleared must still not throw.
        }
    }

    /** Newlines become spaces, the line is trimmed and capped at [MAX_LINE]; blank lines are rejected. */
    private fun clean(line: String): String? {
        val replaced = line.replace('\n', ' ').replace('\r', ' ')
        val trimmed = replaced.trim()
        if (trimmed.isEmpty()) return null
        return if (trimmed.length > MAX_LINE) trimmed.substring(0, MAX_LINE) else trimmed
    }
}
