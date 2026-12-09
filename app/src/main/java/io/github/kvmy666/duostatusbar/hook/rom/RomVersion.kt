package io.github.kvmy666.duostatusbar.hook.rom

/**
 * R43-B item 4: the attached OS build names its own major version.
 *
 * A measured profile's [RomAdapter.notes] is a historical fact ("measured on HyperOS 3"), so on a
 * later `OS4.x` build it printed `HyperOS 3` next to `INCREMENTAL=OS4.0.4.0.XOJCNXM`. This object keeps
 * the adapter id and the display base in one data table and derives the major from the incremental.
 *
 * Evidence for the HyperOS row: `/home/abdulkarim/duoStatusBar/.pm/evidence/u1210c/r/
 * 20261210-000914-7119175037669701358/diagnostics.txt:103` (`INCREMENTAL=OS4.0.4.0.XOJCNXM`) and
 * `:110` (the frozen `notes=...HyperOS 3...`); the same pair is in u1210e `diagnostics.txt:88,95`
 * and u1210d `diagnostics.txt:124,131`. The label base is the same measured profile label's first
 * word.
 */
internal object RomVersion {

    private data class Rule(
        val adapterId: String,
        val labelBase: String,
        /** The increment prefix the major is parsed after, e.g. `OS` in `OS4.0.4.0.XOJCNXM`. */
        val prefix: String,
        val evidence: String
    )

    /** The only adapter whose incremental encodes a marketing major today. */
    private val RULES = listOf(
        Rule(
            adapterId = "hyperos",
            labelBase = "HyperOS",
            prefix = "OS",
            evidence = ".pm/evidence/u1210c/r/20261210-000914-7119175037669701358/" +
                "diagnostics.txt:103,110"
        )
    )

    /**
     * `<labelBase> <major>` for [adapterId] when [incremental] starts with that rule's prefix and a
     * major, else `null`. Pure: the caller supplies `Build.VERSION.INCREMENTAL`.
     */
    fun derived(adapterId: String, incremental: String): String? {
        val rule = RULES.firstOrNull { it.adapterId == adapterId } ?: return null
        val major = majorOf(incremental, rule.prefix) ?: return null
        return "${rule.labelBase} $major"
    }

    private fun majorOf(incremental: String, prefix: String): String? {
        if (prefix.isEmpty()) return null
        val match = Regex("^" + Regex.escape(prefix) + "(\\d+)\\.").find(incremental) ?: return null
        return match.groupValues[1]
    }
}
