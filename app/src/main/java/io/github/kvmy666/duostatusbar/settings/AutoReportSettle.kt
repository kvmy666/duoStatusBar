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
    SURFACE_NOT_OBSERVED("surface_not_observed"),
    TIMEOUT("timeout"),
    /** ITEM 5: the automatic baseline reached two minutes while the device was still locked. */
    USER_PRESENT("user_present"),
    /** ITEM 5: the dump still belongs to the previous System UI pid when the bound expires. */
    STALE_PID("stale_pid")
}

internal data class SettleFacts(
    val attached: String,
    val firstDraw: Boolean,
    val iosRequested: Boolean,
    val keyguard: Boolean,
    val shade: Boolean,
    val waitedMs: Long,
    /** R41-B3: the new `surface: surface=… verdict=…` facts, per surface. */
    val surfaceVerdicts: Map<String, String> = emptyMap(),
    /** The surfaces whose verdict this report must wait for. */
    val enabledSurfaces: Set<String> = emptySet(),
    /** True when the dump carries the new surface facts (not an old build). */
    val hasSurfaceFacts: Boolean = false,
    /** R42: the module's own `attachPending=true` line (post-settings attach still queued). */
    val attachPending: Boolean = false,
    /** R42: each surface's `reason=` token, so `pending reason=not_attached` can be told from a
     *  real observation like `pending reason=surface_hidden`. */
    val surfaceReasons: Map<String, String> = emptyMap()
)

internal data class SettleDecision(
    val ready: Boolean,
    val reason: SettleReason,
    val pendingSurfaces: List<String> = emptyList()
)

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

    /** R41-B3 surface facts: `surface: surface=home … verdict=visible reason=none`. */
    private val SURFACE_LINE = Regex("""(?m)^\s*surface: surface=(\S+)\b""")
    private val SURFACE_VERDICT = Regex("""\bverdict=(\S+)""")
    private val SURFACE_REASON = Regex("""\breason=(\S+)""")
    private val ATTACH_PENDING = Regex("""(?m)^\s*attachPending=(true|false)\b""")
    /** An attach attempt that has not reached the element yet (settings bridge retry, no answer). */
    private val SETTINGS_RETRY = Regex("""\bstage=settings\b.*\bstate=retry\b""")
    /** The current System UI pid: the status prefix, the dump's `systemui:` identity, or any pid. */
    private val PID = Regex("""\bpid=(\d+)""")
    private val SYSTEMUI_PROCESS = Regex("""process=com\.android\.systemui\b""")
    private val OWNER = Regex("""\bowner=(none|duo|ios)\b""")
    private val SHOW_IN_QS = Regex("""\bshowInQs=(true|false)\b""")
    private val SHOW_IN_SHADE = Regex("""\bshowInShade=(true|false)\b""")
    private val SURFACES_LINE = Regex("""(?m)^\s*surfaces: qs=(true|false) shade=(true|false)\b""")

    private val SURFACE_ORDER = listOf("home", "keyguard", "shade", "qs")

    /**
     * Parse the status (then the dump) into the settling facts. [history] is the stored status sequence
     * oldest-first; its newest attach token for **this** System UI pid can be newer than the snapshot
     * being reported (the module wrote the attach a moment after the dump), so it supersedes a stale
     * pending status/dump. A history line whose pid differs from the current process is an old session
     * and is ignored, so an old `attached=true` can neither settle a false report nor mask a real
     * detach. When no current pid is recoverable the snapshot wins. Missing values fail safe.
     */
    fun facts(status: String, dump: String, history: List<String> = emptyList()): SettleFacts {
        val snapshotAttached = ATTACHED.find(status)?.groupValues?.get(1)
            ?: ATTACHED.find(dump)?.groupValues?.get(1)
            ?: "unknown"
        val currentPid = currentSystemUiPid(status, dump)
        val attached = newestHistoryAttach(history, currentPid) ?: snapshotAttached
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
        val surfaceVerdicts = surfaceVerdicts(dump)
        val surfaceReasons = surfaceReasons(dump)
        val attachPending = ATTACH_PENDING.find(dump)?.groupValues?.get(1) == "true"
        val owner = OWNER.find(status)?.groupValues?.get(1)
            ?: OWNER.find(dump)?.groupValues?.get(1)
        val showInQs = SHOW_IN_QS.find(dump)?.groupValues?.get(1)?.toBooleanStrictOrNull()
            ?: SURFACES_LINE.find(dump)?.groupValues?.get(1)?.toBooleanStrictOrNull()
        val showInShade = SHOW_IN_SHADE.find(dump)?.groupValues?.get(1)?.toBooleanStrictOrNull()
            ?: SURFACES_LINE.find(dump)?.groupValues?.get(2)?.toBooleanStrictOrNull()
        val enabled = LinkedHashSet<String>()
        // `home`/`keyguard` follow the module owner, but an old dump without an `owner=` line must not
        // silently drop them: only a measured `owner=none` disables them (owner null => enabled).
        if (owner != "none") {
            enabled.add("home")
            enabled.add("keyguard")
        }
        if (showInShade != false) enabled.add("shade")
        if (showInQs != false) enabled.add("qs")
        return SettleFacts(
            attached = attached,
            firstDraw = firstDraw,
            iosRequested = iosRequested,
            keyguard = ROOTS_KEYGUARD.containsMatchIn(dump) ||
                SLOTS_KEYGUARD.containsMatchIn(dump),
            shade = ROOTS_SHADE.containsMatchIn(dump) ||
                SLOTS_SHADE.containsMatchIn(dump),
            waitedMs = 0L,
            surfaceVerdicts = surfaceVerdicts,
            enabledSurfaces = enabled,
            hasSurfaceFacts = surfaceVerdicts.isNotEmpty(),
            attachPending = attachPending,
            surfaceReasons = surfaceReasons
        )
    }

    private fun surfaceVerdicts(dump: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (line in dump.lineSequence()) {
            if (!SURFACE_LINE.containsMatchIn(line)) continue
            val surface = SURFACE_LINE.find(line)?.groupValues?.get(1) ?: continue
            val verdict = SURFACE_VERDICT.find(line)?.groupValues?.get(1) ?: continue
            out[surface] = verdict
        }
        return out
    }

    private fun surfaceReasons(dump: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (line in dump.lineSequence()) {
            if (!SURFACE_LINE.containsMatchIn(line)) continue
            val surface = SURFACE_LINE.find(line)?.groupValues?.get(1) ?: continue
            val reason = SURFACE_REASON.find(line)?.groupValues?.get(1) ?: continue
            out[surface] = reason
        }
        return out
    }

    /**
     * ITEM 5: the status-prefix pid (the current System UI identity). Reuses the same regex as
     * [currentSystemUiPid]; `null` when the status carries no pid.
     */
    internal fun statusPid(status: String): String? =
        PID.find(status)?.groupValues?.get(1)

    /**
     * ITEM 5: the stored dump's own System UI pid: the `process=com.android.systemui ... pid=` line,
     * never the status prefix. `null` when the dump does not name a live System UI process.
     */
    internal fun dumpPid(dump: String): String? {
        for (line in dump.lineSequence()) {
            if (!SYSTEMUI_PROCESS.containsMatchIn(line)) continue
            PID.find(line)?.groupValues?.get(1)?.let { return it }
        }
        return null
    }

    /**
     * The current StatusBar process identity. The status prefix is authoritative; otherwise the dump's
     * `systemui:` identity line (or its first `pid=`) is the fallback. `null` means no pid was
     * recoverable, so history cannot be attributed and the snapshot is used as-is.
     */
    private fun currentSystemUiPid(status: String, dump: String): String? {
        PID.find(status)?.groupValues?.get(1)?.let { return it }
        val lines = dump.lineSequence()
        for (line in lines) {
            if (SYSTEMUI_PROCESS.containsMatchIn(line)) {
                PID.find(line)?.groupValues?.get(1)?.let { return it }
            }
        }
        return PID.find(dump)?.groupValues?.get(1)
    }

    /**
     * The newest attach state in the stored history that belongs to [currentPid]: the last
     * `attached=` token wins, including `false`, and a later settings retry is `pending`. A line with
     * no pid, or a different pid, is another session and is ignored. With no [currentPid] nothing in
     * the history can be attributed, so no old `true` may override the snapshot.
     */
    private fun newestHistoryAttach(history: List<String>, currentPid: String?): String? {
        if (currentPid == null) return null
        var newest: String? = null
        for (line in history) {
            val pid = PID.find(line)?.groupValues?.get(1)
            if (pid != currentPid) continue
            val attached = ATTACHED.find(line)?.groupValues?.get(1)
            when {
                attached == "true" || attached == "false" || attached == "pending" ->
                    newest = attached
                SETTINGS_RETRY.containsMatchIn(line) -> newest = "pending"
            }
        }
        return newest
    }

    /**
     * Wait for attach, then the first draw, then a keyguard/shade sample. When the dump carries the
     * new per-surface facts, wait until every enabled surface has a real verdict (not `unknown`, and
     * not the pre-attach `pending reason=not_attached`); an in-progress wait reports
     * [SettleReason.SURFACE_NOT_OBSERVED], and only the deadline sends anyway with
     * [SettleReason.TIMEOUT]. `attachPending=true`/`attached=pending` always waits for a fresh dump.
     */
    fun decide(facts: SettleFacts): SettleDecision {
        // R42: `attached=pending`/`attachPending=true` means the post-settings attach is still queued.
        // A `surface: … verdict=pending reason=not_attached` line is that same pre-attach state, not an
        // observation, so it must not settle the report (the u1210 baselines did, ~2 s before attach).
        val attachPending = facts.attachPending || facts.attached == "pending"
        if (facts.hasSurfaceFacts) {
            val pending = SURFACE_ORDER.filter { surface ->
                if (surface !in facts.enabledSurfaces) return@filter false
                val verdict = facts.surfaceVerdicts[surface] ?: "unknown"
                verdict == "unknown" ||
                    (verdict == "pending" && facts.surfaceReasons[surface] == "not_attached")
            }
            if (attachPending) {
                val surfaces = pending.ifEmpty {
                    SURFACE_ORDER.filter { it in facts.enabledSurfaces }
                }
                return if (facts.waitedMs >= MAX_WAIT_MS) {
                    SettleDecision(ready = true, reason = SettleReason.TIMEOUT, pendingSurfaces = surfaces)
                } else {
                    SettleDecision(
                        ready = false,
                        reason = SettleReason.ATTACHED_PENDING,
                        pendingSurfaces = surfaces
                    )
                }
            }
            if (pending.isEmpty()) {
                return SettleDecision(ready = true, reason = SettleReason.NONE)
            }
            return if (facts.waitedMs >= MAX_WAIT_MS) {
                SettleDecision(ready = true, reason = SettleReason.TIMEOUT, pendingSurfaces = pending)
            } else {
                // An in-progress wait is not a timeout: the deadline is the only TIMEOUT producer.
                SettleDecision(
                    ready = false,
                    reason = SettleReason.SURFACE_NOT_OBSERVED,
                    pendingSurfaces = pending
                )
            }
        }
        val pending = when {
            attachPending -> SettleReason.ATTACHED_PENDING
            !facts.firstDraw -> SettleReason.FIRST_DRAW_PENDING
            facts.iosRequested && !facts.keyguard && !facts.shade ->
                SettleReason.SURFACE_NOT_OBSERVED
            else -> null
        } ?: return SettleDecision(ready = true, reason = SettleReason.NONE)
        return if (facts.waitedMs >= MAX_WAIT_MS) {
            SettleDecision(ready = true, reason = SettleReason.TIMEOUT)
        } else {
            SettleDecision(ready = false, reason = pending)
        }
    }

    /**
     * The one `report settle:` token. Empty when the report did not wait; `ready` when it sent with no
     * pending surface, else the reason token plus the surfaces still unknown.
     */
    fun reportSettle(waiting: Boolean, reason: String, pending: List<String>): String {
        if (!waiting) return ""
        val token = reason.trim()
        if (token.isEmpty() || token.equals("none", ignoreCase = true)) return "ready"
        if (pending.isNotEmpty()) return "$token surfaces=${pending.joinToString(",")}"
        // A timeout on an old dump has no per-surface list. Say the surfaces were never measured rather
        // than print a bare `timeout` that reads as if there were none to wait for.
        if (token.equals("timeout", ignoreCase = true)) return "$token surfaces=unknown"
        return token
    }
}
