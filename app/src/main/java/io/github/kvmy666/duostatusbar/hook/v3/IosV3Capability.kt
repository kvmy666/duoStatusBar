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
 * The v3 capability table. v3 is the only iOS engine now, so every family is served by it: OxygenOS is
 * the owner-verified build-131 image, the others run the same engine with `unverified` evidence (no
 * vendor gate anywhere else — the table is data only). The optional [enabled] override is retained for
 * tests; production calls pass `true`.
 */
internal object IosV3Capabilities {

    val TABLE: List<IosV3Capability> = listOf(
        IosV3Capability("oxygenos", true, "owner-verified build 131"),
        IosV3Capability("coloros", true, "v3 only; unverified"),
        IosV3Capability("samsung", true, "v3 only; unverified"),
        IosV3Capability("hyperos", true, "v3 only; unverified"),
        IosV3Capability("vivo", true, "v3 only; unverified"),
        IosV3Capability("honor", true, "v3 only; unverified"),
        IosV3Capability("motorola", true, "v3 only; unverified"),
        IosV3Capability("nothing", true, "v3 only; unverified"),
        IosV3Capability("aosp", true, "v3 only; unverified"),
        IosV3Capability("lineage", true, "v3 only; unverified")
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
     * Table value unless an explicit override is supplied. The override wins for any non-blank
     * normalized family, including one with no table row. Only a `null` override consults the table.
     */
    fun enabled(family: String, override: Boolean? = null): Boolean {
        val normalized = normalize(family)
        if (normalized.isNotBlank() && override != null) return override
        return byFamily[normalized]?.enabled ?: false
    }
}
