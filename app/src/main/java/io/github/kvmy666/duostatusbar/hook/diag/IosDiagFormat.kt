package io.github.kvmy666.duostatusbar.hook.diag

/**
 * Exact line formatters for the R26 logging upgrade (logging-upgrade.md §3.1-§3.12).
 *
 * Every field is a single token, every unknown value is `none`/`-`/`unmeasured` (never blank), and no
 * value contains a raw space because the report parser splits on spaces. Field values that come from the
 * outside are passed through [IosSanitize] and the closed enums here; a wrong enum word becomes the safe
 * fallback instead of leaking free text into the dump.
 */
internal object IosDiagFormat {

    private const val MAX_LINE = 240
    private const val MAX_VERDICT = 400

    private val SLOT_ROLES = setOf("wifi", "mobile", "data", "battery", "airplane", "other")
    private val SLOT_SOURCES = setOf("field", "getSlot", "tag", "id", "class", "none")
    private val HIDE_ROUTES = setOf("view", "blacklist", "both", "none")
    private val HIDE_STATES = setOf("proven", "stock")
    private val PRESENT_ABSENT_UNKNOWN = setOf("present", "absent", "unknown")
    private val YES_NO_UNKNOWN = setOf("yes", "no", "unknown")
    private val TINT_SOURCES = setOf("onDarkChanged", "setIconColor", "seed", "none")
    private val TINT_COLORS = setOf("BLACK", "WHITE", "none")
    private val STATE_PIECES = setOf("wifi", "cell", "label", "battery")
    private val STATE_SOURCES = setOf("stock", "api", "both", "none")
    private val CHOSEN = setOf("stock", "api", "none")
    private val READER_WIFI = setOf("live", "stale", "none")
    private val READER_CELL = setOf("live", "partial", "none")
    private val READER_BATTERY = setOf("live", "stale", "none")
    private val READER_LABEL = setOf("stock", "api", "none")
    private val SURFACE_HIDES = setOf("proven", "failed", "vendor_fight", "stock", "none")
    private val SURFACE_STATES = setOf("ok", "pending", "failed", "unmeasured", "na")
    /**
     * Route tokens. This build only emits `v3`/`none`; `v2` is a parser alias so an old dump from the
     * retired engine still parses (its verdict is degraded, never fabricated as `works`).
     */
    private val ROUTES = setOf("v2", "v3", "none")
    private val DEVICES = setOf("works", "degraded", "broken", "unsupported", "no_evidence", "n/a")
    private val REGISTRY_OWNERS = setOf("hook", "host")
    private val REGISTRY_SURFACES = setOf("home", "keyguard", "shade", "qs")
    private const val NA_SURFACES = "home:na,keyguard:na,shade:na,qs:na"

    /** design.md §12 plus the extra reason words the lane brief adds. */
    internal val REASONS = setOf(
        "source_unavailable", "stock_unreadable", "api_unreadable", "host_not_found", "slot_not_found",
        "surface_not_attached", "surface_disabled", "surface_unmeasured", "unsupported_family",
        "proof_not_ready", "proof_failed", "hide_failed", "hide_vendor_fight", "vendor_reshown",
        "blacklist_not_honoured", "compose_whole_cluster", "battery_structural",
        "tint_missing", "reader_stale", "vendor_override", "agree", "no_evidence",
        "installs_zero", "composite_uncovered", "not_observed", "duplicate", "none"
    )

    private fun pick(value: String?, allowed: Set<String>, fallback: String): String {
        val raw = value?.trim() ?: return fallback
        if (raw.isEmpty()) return fallback
        if (raw in allowed) return raw
        val lower = raw.lowercase()
        return if (lower in allowed) lower else fallback
    }

    private fun token(value: String?, fallback: String = "none", max: Int = 48): String =
        IosSanitize.token(value, fallback, max)

    private fun className(value: String?): String = IosSanitize.className(value)

    private fun dashed(value: String?): String = if (value.isNullOrBlank()) "-" else token(value, "-")

    private fun reasonToken(value: String?): String = pick(value, REASONS, "none")

    private fun bounded(line: String, max: Int): String =
        if (line.length <= max) line else line.substring(0, max)

    // ---- §3.1 surfaces ---------------------------------------------------------------------------

    fun surfaceRoot(surface: String, attached: Boolean, rootClass: String): String {
        val state = if (attached) "attached" else "missing"
        val klass = if (attached) className(rootClass) else "none"
        return "ios surface root: surface=${token(surface)} state=$state class=$klass"
    }

    fun surfaceRoots(surfaces: List<IosSurfaceFact>): String {
        val byName = surfaces.associateBy { it.name }
        val body = listOf("home", "keyguard", "shade", "header", "qs").joinToString(" ") { name ->
            val state = if (byName[name]?.attached == true) "attached" else "missing"
            "$name=$state"
        }
        return "ios surface roots: $body"
    }

    /**
     * §3.10a: one registry snapshot line per owner and surface.
     *
     * The registry's `shade` token is [io.github.kvmy666.duostatusbar.hook.surface.StatusSurface.SHADE_HEADER],
     * i.e. the **shade header** — not the shade window that `ios surface roots` calls `shade`. Keep the
     * two lines distinct when reading a report. [root] is already a bounded `Class#id` token or `none`.
     */
    fun surfaceRegistry(
        owner: String,
        surface: String,
        generation: Long,
        live: Boolean,
        element: Boolean,
        root: String
    ): String {
        val who = pick(owner, REGISTRY_OWNERS, "none")
        val name = pick(surface, REGISTRY_SURFACES, "none")
        val rootToken = if (root.isBlank()) "none" else token(root, "none", 64)
        val line = "ios surface registry: owner=$who surface=$name generation=$generation " +
            "live=${if (live) "yes" else "no"} element=${if (element) "yes" else "no"} root=$rootToken"
        return bounded(line, MAX_LINE)
    }

    // ---- §3.2/§3.3 slot inventory ----------------------------------------------------------------

    fun slotInventory(slot: IosSlotFact): String {
        val name = if (slot.slot.isBlank()) "-" else token(slot.slot, "-")
        val role = pick(slot.role, SLOT_ROLES, "other")
        val source = pick(slot.slotSrc, SLOT_SOURCES, "none")
        val compose = if (slot.compose) "yes" else "no"
        return "ios slot inventory: surface=${token(slot.surface)} slot=$name role=$role occ=${slot.occ} " +
            "view=${className(slot.view)} drawable=${className(slot.drawable)} compose=$compose " +
            "box=${slot.boxW}x${slot.boxH} vis=${slot.vis} slotSrc=$source cd=${token(slot.cd)}"
    }

    fun slotSummary(surface: String, total: Int, shown: Int, trunc: Boolean): String =
        "ios slot summary: surface=${token(surface)} total=$total shown=$shown " +
            "trunc=${if (trunc) "yes" else "no"}"

    // ---- §3.4 stock ------------------------------------------------------------------------------

    fun stock(s: IosStockFact): String =
        "ios stock: surface=${token(s.surface)} slot=${token(s.slot, "-")} occ=${s.occ} " +
            "sub=${dashed(s.sub)} level=${dashed(s.level)}/max=${dashed(s.max)} bars=${dashed(s.bars)} " +
            "cd=${token(s.cd)} label=${token(s.label)} res=${token(s.res, "none", 64)} " +
            "view=${className(s.view)} drawable=${className(s.drawable)}"

    // ---- §3.5 hide ---------------------------------------------------------------------------------

    fun hide(h: IosHideFact): String {
        val route = pick(h.route, HIDE_ROUTES, "none")
        val state = pick(h.state, HIDE_STATES, "stock")
        val culprit = if (h.culprit.isBlank()) "none" else token(h.culprit, "none", 64)
        val blacklist = pick(h.blacklist, PRESENT_ABSENT_UNKNOWN, "unknown")
        val honored = pick(h.honored, YES_NO_UNKNOWN, "unknown")
        return "ios hide: surface=${token(h.surface)} slot=${token(h.slot, "-")} occ=${h.occ} " +
            "route=$route state=$state reason=${reasonToken(h.reason)} culprit=$culprit " +
            "reasserts=${h.reasserts.coerceIn(0, 3)} blacklist=$blacklist honored=$honored"
    }

    fun hideFailed(surface: String, slot: String, reason: String, culprit: String): String =
        "hide failed slot=${token(slot, "-")} surface=${token(surface)} reason=${reasonToken(reason)} " +
            "culprit=${className(culprit)}"

    // ---- §3.6 blacklist --------------------------------------------------------------------------

    fun blacklist(b: IosBlacklistFact): String {
        val value = if (b.keys.isEmpty()) "none" else token(b.keys.joinToString(","), "none", 64)
        val owned = b.keys.size
        fun slot(name: String): String = if (name in b.keys) "yes" else "no"
        // `count` is the reported/owned keys so it always agrees with `value=` and the four booleans;
        // `total` keeps the raw parsed token count, making any unknown-token gap explicit without
        // ever printing an unknown token.
        return "ios blacklist: readable=${if (b.readable) "yes" else "no"} value=$value " +
            "count=$owned owned=$owned total=${b.count} battery=${slot("battery")} " +
            "wifi=${slot("wifi")} mobile=${slot("mobile")} airplane=${slot("airplane")} " +
            "honored=${pick(b.honored, YES_NO_UNKNOWN, "unknown")}"
    }

    // ---- §3.7 tint -------------------------------------------------------------------------------

    fun tint(fact: IosTintFact): String {
        val source = pick(fact.source, TINT_SOURCES, "none")
        val color = pick(fact.color, TINT_COLORS, "none")
        val owner = if (fact.owner.isBlank()) "none" else token(fact.owner, "none", 64)
        return "ios tint: surface=${token(fact.surface)} source=$source color=$color " +
            "intensity=${dashed(fact.intensity)} areas=${dashed(fact.areas)} owner=$owner " +
            "commits=${fact.commits}"
    }

    // ---- §3.8 state ------------------------------------------------------------------------------

    fun state(s: IosStateFact): String =
        "ios state: piece=${pick(s.piece, STATE_PIECES, "none")} " +
            "source=${pick(s.source, STATE_SOURCES, "none")} api=${token(s.api)} " +
            "stock=${token(s.stock)} chosen=${pick(s.chosen, CHOSEN, "none")} " +
            "disagree=${if (s.disagree) "1" else "0"} reason=${reasonToken(s.reason)}"

    // ---- §3.9 readers ----------------------------------------------------------------------------

    fun readers(r: IosReadersFact): String =
        "ios readers: wifi=${pick(r.wifi, READER_WIFI, "none")} " +
            "cell=${pick(r.cell, READER_CELL, "none")} " +
            "battery=${pick(r.battery, READER_BATTERY, "none")} " +
            "label=${pick(r.label, READER_LABEL, "none")} subs=${r.subs}"

    // ---- §3.10 surface ---------------------------------------------------------------------------

    fun surface(s: IosSurfaceLineFact): String =
        "ios surface: surface=${token(s.surface)} root=${className(s.root)} " +
            "attached=${if (s.attached) "yes" else "no"} row=${if (s.row) "yes" else "no"} " +
            "hide=${pick(s.hide, SURFACE_HIDES, "none")} reason=${reasonToken(s.reason)}"

    // ---- §3.12 compose ---------------------------------------------------------------------------

    fun compose(c: IosComposeFact): String {
        val slot = if (c.slot.isBlank()) "-" else token(c.slot, "-")
        return "ios compose: surface=${token(c.surface)} host=${className(c.host)} slot=$slot " +
            "whole=${if (c.whole) "yes" else "no"} view=${className(c.view)}"
    }

    // ---- §3.11 verdict ---------------------------------------------------------------------------

    internal fun routeToken(route: String?): String = pick(route, ROUTES, "none")

    internal fun surfaceValue(facts: IosVerdictFacts, name: String): String {
        return when (routeToken(facts.route)) {
            "v2" -> "na"
            "v3" -> pick(facts.surfaces[name], SURFACE_STATES, "unmeasured")
            else -> "unmeasured"
        }
    }

    internal fun surfacesField(facts: IosVerdictFacts): String =
        listOf("home", "keyguard", "shade", "qs").joinToString(",") { name ->
            "$name:${surfaceValue(facts, name)}"
        }

    /**
     * One replaced piece. `ok` = drawn (resolved == total and visible); `stock` = kept stock; `failed`
     * = drawn but the hide proof failed. The battery has its own owner rule: it is `ok` only when the
     * stock owner installed with a successful install and no failure.
     */
    internal fun pieceValue(p: IosPieceFact, hideFailed: Boolean): String {
        if (p.piece.equals("battery", ignoreCase = true)) {
            return when {
                p.failures > 0 -> "failed"
                hideFailed && p.visible -> "failed"
                p.visible && p.installed && p.installs > 0 -> "ok"
                else -> "stock"
            }
        }
        return when {
            hideFailed && p.visible -> "failed"
            p.visible && p.resolved == p.total -> "ok"
            else -> "stock"
        }
    }

    internal fun piecesField(facts: IosVerdictFacts): String {
        if (facts.pieces.isEmpty()) return "none"
        val hideFailed = facts.hide == "failed"
        return facts.pieces.joinToString(",") { p ->
            "${token(p.piece)}:${pieceValue(p, hideFailed)}"
        }
    }

    internal fun readerValue(kind: String, value: String?): String = when (kind) {
        "wifi" -> when (value) {
            "live" -> "ok"
            "stale" -> "stale"
            else -> "none"
        }
        "cell" -> when (value) {
            "live" -> "ok"
            "partial" -> "stale"
            else -> "none"
        }
        "battery" -> when (value) {
            "live" -> "ok"
            "stale" -> "stale"
            else -> "none"
        }
        "label" -> if (value == "stock" || value == "api") "ok" else "none"
        else -> "none"
    }

    internal fun readerValues(r: IosReadersFact): List<String> = listOf(
        readerValue("wifi", r.wifi),
        readerValue("cell", r.cell),
        readerValue("battery", r.battery),
        readerValue("label", r.label)
    )

    internal fun readersOk(r: IosReadersFact): Boolean = readerValues(r).all { it == "ok" }

    /** The three readers every v3 row needs; the optional label reader is checked separately. */
    internal fun readersOkCore(r: IosReadersFact): Boolean = listOf(
        readerValue("wifi", r.wifi),
        readerValue("cell", r.cell),
        readerValue("battery", r.battery)
    ).all { it == "ok" }

    internal fun readersField(r: IosReadersFact): String = listOf(
        "wifi" to r.wifi,
        "cell" to r.cell,
        "battery" to r.battery,
        "label" to r.label
    ).joinToString(",") { (name, value) -> "$name:${readerValue(name, value)}" }

    internal fun tintValue(facts: IosVerdictFacts): String = when (routeToken(facts.route)) {
        "v2" -> "na"
        "v3" -> if (facts.tint == "ok") "ok" else "missing"
        else -> "na"
    }

    private fun listField(items: List<String>): String =
        if (items.isEmpty()) "none" else token(items.joinToString(","), "none", 64)

    fun verdict(facts: IosVerdictFacts, result: IosVerdictResult): String {
        // In Duo mode iOS was never requested: the whole verdict is not applicable, so no field may
        // read as a failed iOS attempt (`hide=failed`, `device=no_evidence`).
        val na = result.device == "n/a"
        val route = if (na) "n/a" else routeToken(facts.route)
        val surfaces = if (na) NA_SURFACES else surfacesField(facts)
        val hide = if (na) "n/a" else pick(facts.hide, SURFACE_HIDES, "none")
        val pieces = if (na) "n/a" else piecesField(facts)
        val tint = if (na) "n/a" else tintValue(facts)
        val line = "ios verdict: family=${token(facts.family)} route=$route " +
            "beta=${if (facts.beta) "on" else "off"} " +
            "v3SharedShadeQs=${if (facts.sharedShadeQs) "true" else "false"} " +
            "device=${pick(result.device, DEVICES, "no_evidence")} surfaces=$surfaces " +
            "hide=$hide pieces=$pieces " +
            "doubled=${listField(facts.doubled)} blanks=${listField(facts.blanks)} " +
            "readers=${readersField(facts.readers)} tint=$tint " +
            "reason=${reasonToken(result.reason)}"
        // The install id is appended last so the reason is never pushed out of the bound; a blank id
        // (the default) keeps the exact historical line.
        val withInstall = if (facts.install.isBlank()) line else
            "$line install=${token(facts.install, "none", 64)}"
        return bounded(withInstall, MAX_VERDICT)
    }
}
