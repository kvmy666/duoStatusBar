package io.github.kvmy666.duostatusbar.settings

/**
 * R9/D11 report timing: the automatic baseline is only collected once the module has settled.
 *
 * Field evidence: u1201 baselines were built with `attached=pending` and no first draw, so the ZIP
 * described a bar that had not attached yet. This object parses the module's own status/dump into a
 * few facts and decides whether to send now or wait one more bounded step. Pure Kotlin: every rule is
 * unit-tested on the JVM; the caller owns the refresh loop and the wall clock.
 */
internal enum class SettleReason(val token: String) {
    NONE("none"),
    ATTACHED_PENDING("attached_pending"),
    FIRST_DRAW_PENDING("first_draw_pending"),
    SURFACE_NOT_OBSERVED("surface_not_observed")
}

internal data class SettleFacts(
    val attached: String,
    val firstDraw: Boolean,
    val iosRequested: Boolean,
    val keyguard: Boolean,
    val shade: Boolean,
    val waitedMs: Long
)

internal data class SettleDecision(val ready: Boolean, val reason: SettleReason)

internal object AutoReportSettle {

    const val MAX_WAIT_MS = 12_000L
    const val POLL_MS = 1_000L

    private val ATTACHED = Regex("""\battached=(true|false|pending)\b""")
    private val RENDERER_READY = Regex("""renderer=\S+\s+ready=(true|false)""")
    /**
     * v3 first-draw evidence. The runtime writes one `v3 attach:` line per surface (a refusal is
     * `v3 attach: none surface=…`), and the dump carries `ios surface roots: home=attached …`. Either
     * proves a block actually attached; the retired V2 `mapReadyAt`/`iOS v2 active:` markers are gone.
     */
    private val V3_ATTACH = Regex("""(?m)^\s*v3 attach: surface=\S""")
    private val V3_ROOTS_ATTACHED = Regex(
        """ios surface roots:.*(?:home|keyguard|shade|header|qs)=attached"""
    )
    private val SLOTS_HOME = Regex("""(?m)^\s*slots home:\s*\S""")
    private val ROOTS_KEYGUARD = Regex("""ios surface roots:.*keyguard=attached""")
    private val ROOTS_SHADE = Regex("""ios surface roots:.*shade=attached""")
    private val SLOTS_KEYGUARD = Regex("""(?m)^\s*slots keyguard:""")
    private val SLOTS_SHADE = Regex("""(?m)^\s*slots shade_window:""")

    /** Parse the status (then the dump) into the four settling facts. Missing values fail safe. */
    fun facts(status: String, dump: String): SettleFacts {
        val attached = ATTACHED.find(status)?.groupValues?.get(1)
            ?: ATTACHED.find(dump)?.groupValues?.get(1)
            ?: "unknown"
        val iosRequested = dump.contains("iosMode=true") ||
            dump.contains("features: owner=ios")
        val renderer = RENDERER_READY.find(dump)
        val firstDraw = when {
            renderer != null -> renderer.groupValues[1] == "true"
            iosRequested -> V3_ATTACH.containsMatchIn(dump) ||
                V3_ROOTS_ATTACHED.containsMatchIn(dump) ||
                SLOTS_HOME.containsMatchIn(dump)
            else -> true
        }
        return SettleFacts(
            attached = attached,
            firstDraw = firstDraw,
            iosRequested = iosRequested,
            keyguard = ROOTS_KEYGUARD.containsMatchIn(dump) ||
                SLOTS_KEYGUARD.containsMatchIn(dump),
            shade = ROOTS_SHADE.containsMatchIn(dump) ||
                SLOTS_SHADE.containsMatchIn(dump),
            waitedMs = 0L
        )
    }

    /**
     * Wait for attach, then the first draw, then a keyguard/shade sample. At the deadline the caller
     * sends anyway with the first pending reason, so a ROM that never shows a surface is not silenced.
     */
    fun decide(facts: SettleFacts): SettleDecision {
        val pending = when {
            facts.attached == "pending" -> SettleReason.ATTACHED_PENDING
            !facts.firstDraw -> SettleReason.FIRST_DRAW_PENDING
            facts.iosRequested && !facts.keyguard && !facts.shade ->
                SettleReason.SURFACE_NOT_OBSERVED
            else -> null
        } ?: return SettleDecision(ready = true, reason = SettleReason.NONE)
        return if (facts.waitedMs >= MAX_WAIT_MS) {
            SettleDecision(ready = true, reason = pending)
        } else {
            SettleDecision(ready = false, reason = pending)
        }
    }
}
