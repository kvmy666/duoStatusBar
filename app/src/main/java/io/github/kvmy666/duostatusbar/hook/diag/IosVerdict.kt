package io.github.kvmy666.duostatusbar.hook.diag

internal data class IosVerdictResult(val device: String, val reason: String, val line: String)

/**
 * The strict per-device verdict (design.md §13.1, lane brief D2/D13).
 *
 * `works` is true only when the v3 route's own proofs all pass. V3 is a measured row: home, keyguard and
 * shade (and QS when it is enabled) must be `ok`, the hide proof must be `proven`, every replaced piece
 * must be drawn with its hide proven, readers must be live and a tint must be captured. A V3 report taken
 * on the home bar alone is `degraded (surface_unmeasured)`, never `works`. The retired V2 route has no
 * evaluator: a dump that carries no v3 proof is degraded, never fabricated as success.
 *
 * Pure Kotlin: it uses only the already-bounded facts, its own closed enums and the formatter, so the
 * module and the report parser compute the same answer.
 */
internal object IosVerdict {

    /** The pieces v3 must draw; the label leaf is optional (an absent label is stock, not a failure). */
    private val V3_REQUIRED = listOf("wifi", "cell", "battery")

    /** The pieces the verdict inspects, in stable order. */
    private val PIECES = listOf("wifi", "cell", "label", "battery")

    fun evaluate(facts: IosVerdictFacts): IosVerdictResult {
        val route = IosDiagFormat.routeToken(facts.route)
        return when {
            // iOS was never requested (Duo mode): the verdict is not applicable regardless of whether
            // the module loaded, so a pre-load Duo dump must never read as `no_evidence`.
            !facts.iosRequested -> result(facts, "n/a", "not_observed")
            !facts.moduleLoaded -> result(facts, "no_evidence", "no_evidence")
            !facts.supportedFamily -> result(facts, "unsupported", "unsupported_family")
            route == "v3" -> v3(facts)
            // No v3 route (including a legacy v2 dump): never claim success without v3 proof.
            else -> result(facts, "degraded", "source_unavailable")
        }
    }

    private fun result(
        facts: IosVerdictFacts,
        device: String,
        reason: String
    ): IosVerdictResult {
        val line = IosDiagFormat.verdict(facts, IosVerdictResult(device, reason, ""))
        return IosVerdictResult(device, reason, line)
    }

    private fun pieces(facts: IosVerdictFacts): Map<String, IosPieceFact?> =
        PIECES.associateWith { name -> facts.pieces.firstOrNull { it.piece == name } }

    private fun v3(facts: IosVerdictFacts): IosVerdictResult {
        if (facts.doubled.isNotEmpty()) return result(facts, "broken", "duplicate")
        if (facts.blanks.isNotEmpty()) return result(facts, "broken", "proof_failed")
        // R41: a vendor fight is a named hide refusal, reported on its own reason (never the generic
        // `hide_failed`) so the report names the fight that stopped the hide.
        if (facts.hide == "vendor_fight") return result(facts, "broken", "hide_vendor_fight")
        if (facts.hide == "failed") return result(facts, "broken", "hide_failed")

        val surfaceNames = listOf("home", "keyguard", "shade", "qs")
        val surfaces = surfaceNames.associateWith { IosDiagFormat.surfaceValue(facts, it) }
        if (surfaces.values.any { it == "failed" }) return result(facts, "broken", "proof_failed")

        val required = if (surfaces["qs"] == "na") {
            listOf("home", "keyguard", "shade")
        } else {
            surfaceNames
        }
        val surfacesOk = required.all { surfaces[it] == "ok" }

        val byName = pieces(facts)
        val piecesOk = V3_REQUIRED.all { name ->
            val piece = byName[name]
            piece != null && IosDiagFormat.pieceValue(piece, false) == "ok"
        }
        // The label reader is only required while the label piece is actually drawn; an absent label
        // with a `none` reader is the stock state and must not block `works`.
        val labelDrawn = byName["label"]?.let {
            IosDiagFormat.pieceValue(it, false) == "ok"
        } == true
        val readersOk = if (labelDrawn) {
            IosDiagFormat.readersOk(facts.readers)
        } else {
            IosDiagFormat.readersOkCore(facts.readers)
        }
        val tintOk = IosDiagFormat.tintValue(facts) == "ok"

        if (surfacesOk && facts.hide == "proven" && piecesOk && readersOk && tintOk) {
            return result(facts, "works", "none")
        }

        if (surfaces.values.any { it == "unmeasured" }) {
            return result(facts, "degraded", "surface_unmeasured")
        }
        if (surfaces.values.any { it == "pending" }) {
            return result(facts, "degraded", "proof_not_ready")
        }
        if (!tintOk) return result(facts, "degraded", "tint_missing")
        val pieceFailed = V3_REQUIRED.any { name ->
            val piece = byName[name]
            piece == null || IosDiagFormat.pieceValue(piece, false) == "failed"
        }
        if (pieceFailed) return result(facts, "degraded", "proof_failed")
        val pieceStock = V3_REQUIRED.any { name ->
            val piece = byName[name]
            piece == null || IosDiagFormat.pieceValue(piece, false) == "stock"
        }
        if (pieceStock) return result(facts, "degraded", "stock_unreadable")
        if (!readersOk) return result(facts, "degraded", "reader_stale")
        if (facts.hide != "proven") return result(facts, "degraded", "proof_not_ready")
        return result(facts, "degraded", "surface_unmeasured")
    }
}
