package io.github.kvmy666.duostatusbar.hook.rom

/**
 * R20 M0: the pure data model behind the capability table.
 *
 * A [CapabilityPiece] is one capability on one surface (Duo or iOS) for one family. The status is a
 * claim about that piece; the tier is where the claim came from. The two are deliberately separate:
 * a decoded vendor tree can prove a name without measuring a live route, and only a measured dump may
 * carry [CapabilityStatus.MEASURED]. Every piece must name its evidence so a future edit cannot add a
 * vendor row by guessing.
 */
internal enum class CapabilityStatus {
    MEASURED,
    VENDOR_STATIC,
    PARTIAL,
    UNVERIFIED,
    UNSUPPORTED
}

/** Who owns the pixels for a piece. Mirrors the owner codes in the design (b.1). */
internal enum class CapabilityOwner {
    RESOURCE,
    VIEW,
    DRAWABLE,
    IMAGE,
    TEXT,
    BINDER,
    LEVEL_LIST,
    PROGRESS,
    COMPOSE,
    NONE
}

/** How strong the evidence is. `M` = measured dump, `F` = field report, `V` = decoded tree. */
internal enum class CapabilityTier {
    MEASURED,
    FIELD,
    VENDOR_STATIC,
    UNVERIFIED
}

/**
 * One capability piece. [evidence] is required and nonblank by construction: a row without a source
 * is a guess, and guesses are what the no-guessing rule forbids.
 */
internal data class CapabilityPiece(
    val id: String,
    val status: CapabilityStatus,
    val owner: CapabilityOwner,
    val tier: CapabilityTier,
    val evidence: String,
    val legacyGate: Boolean,
    val classes: List<String> = emptyList(),
    val methods: List<String> = emptyList(),
    val ids: List<String> = emptyList(),
    val resources: List<String> = emptyList(),
    val surfaces: List<String> = emptyList(),
    val minResolved: Int = 0,
    val required: Boolean = false,
    val fallback: String = ""
) {
    init {
        require(evidence.isNotBlank()) { "capability piece $id must name its evidence" }
    }
}

/**
 * The capability table for one family. [measured] is a device fact (only the CPH2747 OxygenOS
 * reference is true); it is never inferred from a marker or a brand.
 */
internal data class RomCapability(
    val family: String,
    val aliases: List<String>,
    val measured: Boolean,
    val marker: String,
    val duo: Map<String, CapabilityPiece>,
    val ios: Map<String, CapabilityPiece>
) {
    fun iosPiece(id: String): CapabilityPiece? = ios[id]

    fun duoPiece(id: String): CapabilityPiece? = duo[id]
}
