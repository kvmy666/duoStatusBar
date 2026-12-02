package io.github.kvmy666.duostatusbar.hook.v3

/**
 * One cell of the hide-test matrix (design.md §3 A.2b:164-198, R30 hide routes).
 *
 * [route] is the planned hide route (`stock`, `view`, `compose`, `ignored_slots`, `hold`),
 * [fallback] is the route used when [route] is not supported on the live tree (`view` for an
 * ignored-slot cell; `none` when there is no fallback), [expected] is the result the harness expects
 * (`stock`, `hidden` or `unverified`), [tier] is the family's evidence tier, and [reason] cites the
 * corpus directory under the relative `vendor-sysui/` tree plus the API shape found there. The matrix
 * says what is planned; the tier says whether the corpus proved it.
 */
internal data class IosHideCell(
    val family: String,
    val surface: String,
    val piece: String,
    val route: String,
    val expected: String,
    val tier: String,
    val reason: String,
    val fallback: String = "none"
)

/**
 * The family x surface x piece table behind the hide replay (design.md §3 A.2b).
 *
 * OxygenOS stays on the frozen V2 path with beta off, so every piece is `stock` there. The battery is
 * held at 0x0 (VISIBLE, never GONE) on every family; the data label is a leaf view; Wi-Fi and mobile use
 * the icon container's own ignore list on the families whose decoded corpus has one (ColorOS/realme,
 * Samsung One UI 7/8.5, HyperOS, vivo OriginOS, AOSP/Pixel, Flyme) and fall back to the view route.
 * Honor/Motorola/Nothing keep the view route. A bare `BlockableLinearLayout` (vivo) and an undecoded One
 * UI 9 tree are not promoted: the view/Compose route stays and the cell is `unverified`. An iOS airplane
 * is always the system's own icon, on every family and surface. Keyguard, shade and QS remain
 * `unverified` everywhere because no report covers them yet.
 *
 * Corpus paths below are relative to the read-only `vendor-sysui/` evidence tree, never absolute.
 */
internal object IosHideMatrix {

    val FAMILIES = listOf(
        "oxygenos", "coloros", "samsung", "hyperos", "vivo",
        "honor", "motorola", "nothing", "aosp", "flyme", "oneui9"
    )
    val SURFACES = listOf("home", "keyguard", "shade", "qs")
    val PIECES = listOf("wifi", "mobile", "data", "battery", "airplane")
    val ROUTES = setOf("stock", "view", "compose", "ignored_slots", "hold")

    /** Families whose decoded corpus exposes the icon container ignore list for Wi-Fi/mobile. */
    private val IGNORED_SLOT_FAMILIES = setOf(
        "coloros", "samsung", "hyperos", "vivo", "aosp", "flyme"
    )

    private val corpus = mapOf(
        "oxygenos" to "vendor-sysui/oneplus-oos15-a15,vendor-sysui/oos16-live",
        "coloros" to "vendor-sysui/oppo-coloros15-a15,vendor-sysui/realme-coloros17-a17," +
            "vendor-sysui/realme-ui6-a15",
        "samsung" to "vendor-sysui/samsung-oneui7-a15,vendor-sysui/samsung-oneui85-a16",
        "hyperos" to "vendor-sysui/xiaomi-hyperos2-a15",
        "vivo" to "vendor-sysui/vivo-originos6-a16",
        "honor" to "vendor-sysui/honor-magicos9-a15,vendor-sysui/honor-magicos10-a16",
        "motorola" to "vendor-sysui/motorola-a15,vendor-sysui/motorola-a16",
        "nothing" to "vendor-sysui/nothing-os3-a15,vendor-sysui/nothing-os4-a16",
        "aosp" to "vendor-sysui/google-pixel-a15,vendor-sysui/google-pixel-a16",
        "flyme" to "vendor-sysui/meizu-flyme-a15",
        "oneui9" to "vendor-sysui (One UI 9 tree not decoded; UNVERIFIED)"
    )

    private val homeTier = mapOf(
        "oxygenos" to "measured",
        "coloros" to "vendor-static",
        "samsung" to "vendor-static+field",
        "hyperos" to "vendor-static",
        "vivo" to "vendor-static",
        "honor" to "vendor-static",
        "motorola" to "vendor-static",
        "nothing" to "vendor-static",
        "aosp" to "emulator",
        "flyme" to "vendor-static",
        "oneui9" to "unverified"
    )

    private val cells: List<IosHideCell> = buildList {
        for (family in FAMILIES) {
            for (surface in SURFACES) {
                for (piece in PIECES) {
                    val route = routeOf(family, piece)
                    val tier = if (surface == "home") homeTier.getValue(family) else "unverified"
                    add(
                        IosHideCell(
                            family = family,
                            surface = surface,
                            piece = piece,
                            route = route,
                            fallback = if (route == "ignored_slots") "view" else "none",
                            expected = when {
                                tier == "unverified" -> "unverified"
                                route == "stock" -> "stock"
                                else -> "hidden"
                            },
                            tier = tier,
                            reason = reasonOf(family, surface)
                        )
                    )
                }
            }
        }
    }

    /** Every cell, in family/surface/piece order. */
    fun coverage(): List<IosHideCell> = cells

    /** The cell for a family/surface/piece, or null when any token is unknown. */
    fun expected(family: String, surface: String, piece: String): IosHideCell? =
        cells.firstOrNull {
            it.family == family && it.surface == surface && it.piece == piece
        }

    private fun routeOf(family: String, piece: String): String = when {
        // OxygenOS is frozen on the v2 path while the v3 beta is off: every piece stays stock.
        family == "oxygenos" || piece == "airplane" -> "stock"
        piece == "battery" -> "hold"
        piece == "data" -> "view"
        family in IGNORED_SLOT_FAMILIES -> "ignored_slots"
        else -> "view"
    }

    private fun reasonOf(family: String, surface: String): String {
        val path = corpus.getValue(family)
        val detail = when (family) {
            "oxygenos" -> "v2 freeze (beta off)"
            "coloros" -> "Set/ArrayList mIgnoredSlots + plural add/remove"
            "samsung" -> "ArrayList mIgnoredSlots + add/remove (One UI 9 not decoded)"
            "hyperos" -> "setIgnoredSlots/Set mIgnoredSlots"
            "vivo" -> "blockable list; a bare BlockableLinearLayout falls back to view"
            "honor", "motorola", "nothing" -> "no corpus ignore list; view route"
            "aosp" -> "Set mIgnoredSlots field-only; live beta-on add/remove"
            "flyme" -> "Set mIgnoredSlots + plural add/remove"
            "oneui9" -> "no decoded tree; keep the view/compose route"
            else -> "corpus"
        }
        val caveat = if (surface == "home") "" else " ($surface unverified, no report)"
        return "$path: $detail$caveat"
    }
}

/** One observed `ios hide:` line, with the slot already mapped to a matrix piece when it names one. */
internal data class IosHideLine(
    val surface: String,
    val slot: String,
    val route: String,
    val state: String,
    val piece: String?
)

/** One observed `ios slot inventory:` line, used to corroborate a hide by role. */
internal data class IosSlotLine(
    val surface: String,
    val slot: String,
    val role: String,
    val piece: String?
)

/** The `device=`, `doubled=`/`blanks=` fields of one `ios verdict:` line. */
internal data class IosVerdictLine(
    val device: String,
    val doubled: String,
    val blanks: String
)

/** Everything the replay harness reads from one diagnostics dump. */
internal data class IosReplay(
    val family: String,
    /** `iosMode=true` in the dump. Duo-mode `ios hide` rows are Duo hides, not iOS evidence. */
    val iosActive: Boolean,
    val hides: List<IosHideLine>,
    val slots: List<IosSlotLine>,
    val blacklists: List<String>,
    val verdicts: List<IosVerdictLine>
)

/**
 * The line parser for the hide harness (design.md §12 logging contract). It reads only the stable
 * `key=value` tokens, normalises the ROM adapter id to a matrix family, and maps the stock slot names
 * (`mobile_type`, `stacked_mobile`, `mobile_carrier_shade_group`) to the matrix pieces. Unknown slots
 * stay `piece = null` so they cannot fail the table check.
 */
internal object IosHideReplay {

    private val adapter = Regex("(?m)^rom adapter:\\R\\s+id=(\\S+)")
    private val iosMode = Regex("(?m)\\biosMode=(true|false)")

    fun parse(text: String): IosReplay {
        val family = normalizeFamily(adapter.find(text)?.groupValues?.get(1))
        // Older iOS dumps predate the line; they are iOS evidence, so default to active.
        val iosActive = iosMode.find(text)?.groupValues?.get(1)?.toBooleanStrictOrNull() ?: true
        val hides = ArrayList<IosHideLine>()
        val slots = ArrayList<IosSlotLine>()
        val blacklists = ArrayList<String>()
        val verdicts = ArrayList<IosVerdictLine>()

        for (raw in text.lineSequence()) {
            when {
                raw.contains("ios hide:") -> {
                    val body = raw.substringAfter("ios hide:")
                    val slot = field(body, "slot") ?: continue
                    hides += IosHideLine(
                        surface = surfaceOf(field(body, "surface")),
                        slot = slot,
                        route = field(body, "route") ?: "none",
                        state = field(body, "state") ?: "stock",
                        piece = pieceOfSlot(slot)
                    )
                }
                raw.contains("ios slot inventory:") -> {
                    val body = raw.substringAfter("ios slot inventory:")
                    val slot = field(body, "slot") ?: continue
                    val role = field(body, "role") ?: "other"
                    slots += IosSlotLine(
                        surface = field(body, "surface") ?: "unknown",
                        slot = slot,
                        role = role,
                        piece = pieceOfRole(role) ?: pieceOfSlot(slot)
                    )
                }
                raw.contains("ios blacklist:") -> {
                    val body = raw.substringAfter("ios blacklist:")
                    val value = field(body, "value") ?: "none"
                    if (value != "none" && value != "null") {
                        blacklists += value.split(',').filter { it.isNotBlank() }
                    }
                }
                raw.contains("ios verdict:") -> {
                    val body = raw.substringAfter("ios verdict:")
                    verdicts += IosVerdictLine(
                        device = field(body, "device") ?: "unknown",
                        doubled = field(body, "doubled") ?: "none",
                        blanks = field(body, "blanks") ?: "none"
                    )
                }
            }
        }
        return IosReplay(family, iosActive, hides, slots, blacklists, verdicts)
    }

    private fun field(line: String, name: String): String? =
        Regex("(?:^|\\s)" + Regex.escape(name) + "=(\\S+)").find(line)?.groupValues?.get(1)

    private fun pieceOfRole(role: String): String? = when (role) {
        "wifi", "mobile", "data", "battery", "airplane" -> role
        else -> null
    }

    /**
     * The hide ledger names the shade header `header`; the matrix owns it under the shade surface.
     * Canonicalise the token so the table stays unchanged and the observation is still checked.
     */
    private fun surfaceOf(raw: String?): String = when (raw) {
        null -> "unknown"
        "header" -> "shade"
        else -> raw
    }

    private fun pieceOfSlot(slot: String): String? = when {
        slot == "wifi" || slot == "wifi_combo" -> "wifi"
        slot == "mobile" || slot == "stacked_mobile" || slot == "mobile_carrier_shade_group" ||
            slot == "mobile_combo" || slot == "mobile_group" || slot == "mobile_signal" -> "mobile"
        slot == "mobile_type" || slot == "data" || slot == "data_type" -> "data"
        slot == "battery" || slot == "battery_type" || slot == "battery_combo" -> "battery"
        slot == "airplane" -> "airplane"
        else -> null
    }

    private fun normalizeFamily(raw: String?): String {
        val token = raw?.trim()?.lowercase() ?: return "unknown"
        return when (token) {
            "oxygenos", "oneplus", "oxygen" -> "oxygenos"
            "coloros", "realme", "oppo" -> "coloros"
            "samsung", "oneui" -> "samsung"
            "hyperos", "xiaomi", "redmi", "poco", "miui" -> "hyperos"
            "vivo" -> "vivo"
            "honor", "huawei" -> "honor"
            "motorola", "moto" -> "motorola"
            "nothing" -> "nothing"
            "aosp", "pixel" -> "aosp"
            else -> token
        }
    }
}
