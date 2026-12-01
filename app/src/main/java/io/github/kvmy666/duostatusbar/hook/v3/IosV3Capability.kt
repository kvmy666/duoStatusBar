package io.github.kvmy666.duostatusbar.hook.v3

/**
 * One family capability row. [family] is the ROM-adapter family token, [enabled] is this lane's answer
 * and [evidence] is the reason. No other code may gate on a brand: callers ask this table.
 */
internal data class IosV3Capability(
    val family: String,
    val enabled: Boolean,
    val evidence: String
)

/**
 * The v3 capability table (`.pm/out-r28/attach-points.md` §10 "MasterKey"; `.pm/R28-report.md` "Bottom
 * line"). Every family is `false` in this lane: OxygenOS stays on the frozen v2 image until pixel parity,
 * AOSP 17 still needs the emulator proof, and the rest have no lane proof yet. The table is data; the
 * optional [enabled] override is the only way to turn a family on, and it does not introduce a vendor
 * gate anywhere else.
 */
internal object IosV3Capabilities {

    val TABLE: List<IosV3Capability> = listOf(
        IosV3Capability("oxygenos", false, "v2 frozen until image parity"),
        IosV3Capability("coloros", false, "no lane proof"),
        IosV3Capability("samsung", false, "no lane proof"),
        IosV3Capability("hyperos", false, "no lane proof"),
        IosV3Capability("vivo", false, "no lane proof"),
        IosV3Capability("honor", false, "no lane proof"),
        IosV3Capability("motorola", false, "no lane proof"),
        IosV3Capability("nothing", false, "no lane proof"),
        IosV3Capability("aosp", false, "A17 emulator proof pending"),
        IosV3Capability("lineage", false, "no lane proof")
    )

    private val byFamily: Map<String, IosV3Capability> = TABLE.associateBy { it.family }

    private val aliases: Map<String, String> = mapOf(
        "oneplus" to "oxygenos",
        "oxygen" to "oxygenos",
        "xiaomi" to "hyperos",
        "redmi" to "hyperos",
        "poco" to "hyperos",
        "miui" to "hyperos",
        "realme" to "coloros",
        "oppo" to "coloros",
        "oneui" to "samsung",
        "pixel" to "aosp",
        "moto" to "motorola",
        "huawei" to "honor"
    )

    /** Maps a known vendor alias to a table row; an unknown token is returned unchanged. */
    internal fun normalize(family: String): String {
        val token = family.trim().lowercase()
        return aliases[token] ?: token
    }

    /**
     * Table value unless an explicit override is supplied. The override is the owner's beta opt-in and
     * therefore wins for any non-blank normalized family, including one with no table row (the beta is
     * enabled on any family). Only a `null` override consults the table, and an unknown family without
     * an override stays disabled because there is no row to turn on.
     */
    fun enabled(family: String, override: Boolean? = null): Boolean {
        val normalized = normalize(family)
        if (normalized.isNotBlank() && override != null) return override
        return byFamily[normalized]?.enabled ?: false
    }
}
