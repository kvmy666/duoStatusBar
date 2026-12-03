package io.github.kvmy666.duostatusbar.hook.diag

/**
 * The pure fact shapes of the R26 logging upgrade. The Android walker fills these in the next wave; the
 * formatters and the verdict consume them here, so every field is a plain value (no View, no Context)
 * and the whole dump path is unit-testable.
 */
internal data class IosSurfaceFact(val name: String, val attached: Boolean, val rootClass: String)

internal data class IosSlotFact(
    val surface: String,
    val slot: String,
    val role: String,
    val occ: Int,
    val view: String,
    val drawable: String,
    val compose: Boolean,
    val boxW: Int,
    val boxH: Int,
    val vis: Int,
    val slotSrc: String,
    val cd: String
)

internal data class IosStockFact(
    val surface: String,
    val slot: String,
    val occ: Int,
    val sub: String,
    val level: String,
    val max: String,
    val bars: String,
    val cd: String,
    val label: String,
    val res: String,
    val view: String,
    val drawable: String
)

internal data class IosHideFact(
    val surface: String,
    val slot: String,
    val occ: Int,
    val route: String,
    val state: String,
    val reason: String,
    val culprit: String,
    val reasserts: Int,
    val blacklist: String,
    val honored: String
)

internal data class IosBlacklistFact(
    val readable: Boolean,
    val keys: List<String>,
    val count: Int,
    val honored: String
)

internal data class IosTintFact(
    val surface: String,
    val source: String,
    val color: String,
    val intensity: String,
    val areas: String,
    val owner: String,
    val commits: Int
)

internal data class IosStateFact(
    val piece: String,
    val source: String,
    val api: String,
    val stock: String,
    val chosen: String,
    val disagree: Boolean,
    val reason: String
)

internal data class IosReadersFact(
    val wifi: String,
    val cell: String,
    val battery: String,
    val label: String,
    val subs: Int
)

internal data class IosSurfaceLineFact(
    val surface: String,
    val root: String,
    val attached: Boolean,
    val row: Boolean,
    val hide: String,
    val reason: String
)

internal data class IosComposeFact(
    val surface: String,
    val host: String,
    val slot: String,
    val whole: Boolean,
    val view: String
)

internal data class IosPieceFact(
    val piece: String,
    val resolved: Int,
    val total: Int,
    val visible: Boolean,
    val installed: Boolean,
    val installs: Int,
    val failures: Int
)

internal data class IosVerdictFacts(
    val family: String,
    val route: String,
    val iosRequested: Boolean,
    val supportedFamily: Boolean,
    val moduleLoaded: Boolean,
    val surfaces: Map<String, String>,
    val hide: String,
    val pieces: List<IosPieceFact>,
    val doubled: List<String>,
    val blanks: List<String>,
    val readers: IosReadersFact,
    val tint: String,
    val reason: String,
    /** R29: the persisted v3 beta opt-in, so the line says which engine path was requested. */
    val beta: Boolean = false,
    /** R31 fix 3: shade and QS share one header, so the one block is driven by QS settings. */
    val sharedShadeQs: Boolean = false,
    /** The opaque install id (random UUID) carried on the gated verdict line; blank omits the field. */
    val install: String = ""
)
