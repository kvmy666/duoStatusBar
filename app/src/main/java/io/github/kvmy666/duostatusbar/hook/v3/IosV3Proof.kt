package io.github.kvmy666.duostatusbar.hook.v3

/**
 * The one attach proof line per creation (`.pm/R28-report.md` "What the v3 engine must implement" /
 * attach-points §10). Only class names, resource-entry ids and stable tokens are stored: no PII, no
 * vendor/model/SDK/pixel literal.
 *
 * [verdict] is strict: `ok` only when the block is attached, measured and has no hide failure.
 * An attached block that has not been measured yet is `pending:unmeasured`: unproven work is never
 * written as a failure and never as success. Everything else is `failed:<reason>`.
 */
internal data class IosV3ProofData(
    val surface: IosV3Surface,
    val rowClass: String,
    /** R30: `Class#id` of the structural header root the block was attached under (fix 4). */
    val header: String = "-",
    /** R30: `Class#id` of the nearest battery container, or `-` when the row is the header. */
    val container: String = "-",
    val batteryClass: String,
    val batteryId: String,
    val index: Int,
    val attachRoute: String,
    val attachReason: String,
    val hideRoutes: Map<String, String>,
    val hideReasons: Map<String, String> = emptyMap(),
    val hideFailures: List<String>,
    val tintSource: String,
    val capsuleFollow: String,
    val reasserts: Int,
    /** R29: whether the v3 beta opt-in produced this run, carried so a dump can tell the paths apart. */
    val beta: Boolean = false,
    /** R29: the number of blocks this engine created, proving a repeat attach did not rebuild one. */
    val creations: Int = 0,
    val verdict: String
)

internal object IosV3Proof {

    /** Stable piece order for the `hide=` and `hideReason=` fields. */
    private val PIECES = listOf("battery", "wifi", "mobile", "data")

    /** Strict verdict: no success without attachment, a measured block and a clean hide pass. */
    fun verdict(attached: Boolean, measured: Boolean, hideFailures: List<String>): String {
        if (!attached) return "failed:not_attached"
        // A named hide refusal is a real failure even before the first layout; pending is only for a
        // clean attach that has not been measured yet.
        if (hideFailures.isNotEmpty()) return "failed:" + hideFailures.joinToString(",")
        if (!measured) return "pending:unmeasured"
        return "ok"
    }

    /** `v3 attach: surface=… row=… battery=… id=… index=… route=… reason=… hide=… hideReason=… tint=… capsule=… reasserts=… verdict=…` */
    fun line(p: IosV3ProofData): String = buildString {
        append("v3 attach: surface=").append(p.surface.name.lowercase())
        append(" row=").append(p.rowClass)
        append(" header=").append(p.header)
        append(" container=").append(p.container)
        append(" battery=").append(p.batteryClass)
        append(" id=").append(p.batteryId)
        append(" index=").append(p.index)
        append(" route=").append(p.attachRoute)
        append(" reason=").append(p.attachReason)
        append(" hide=").append(field(PIECES, p.hideRoutes))
        append(" hideReason=").append(field(PIECES, p.hideReasons))
        append(" tint=").append(p.tintSource)
        append(" capsule=").append(p.capsuleFollow)
        append(" reasserts=").append(p.reasserts)
        append(" beta=").append(if (p.beta) "on" else "off")
        append(" creations=").append(p.creations)
        append(" verdict=").append(p.verdict)
    }

    private fun field(pieces: List<String>, values: Map<String, String>): String =
        pieces.joinToString(",") { "$it:${values[it] ?: "-"}" }
}
