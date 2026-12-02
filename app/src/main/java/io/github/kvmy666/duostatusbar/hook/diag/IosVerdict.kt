package io.github.kvmy666.duostatusbar.hook.diag

internal data class IosVerdictResult(val device: String, val reason: String, val line: String)

/**
 * The strict per-device verdict (design.md §13.1, lane brief D2/D13).
 *
 * `works` is true only when the active route's own proofs all pass. V2 is the in-place resource engine:
 * every visible piece resolves on the device's resource table, the battery owner installed with zero
 * failures, readers are live and nothing is doubled or blank. V3 is a measured row: home, keyguard and
 * shade (and QS when it is enabled) must be `ok`, the hide proof must be `proven`, every replaced piece
 * must be drawn with its hide proven, readers must be live and a tint must be captured. A V3 report taken
 * on the home bar alone is `degraded (surface_unmeasured)`, never `works`.
 *
 * Pure Kotlin: it uses only the already-bounded facts, its own closed enums and the formatter, so the
 * module and the report parser compute the same answer.
 */
internal object IosVerdict {

    private val CORE = listOf("wifi", "cell", "label", "battery")

    /** The pieces v3 must draw; the label leaf is optional (an absent label is stock, not a failure). */
    private val V3_REQUIRED = listOf("wifi", "cell", "battery")

    fun evaluate(facts: IosVerdictFacts): IosVerdictResult {
        val route = IosDiagFormat.routeToken(facts.route)
        return when {
            // iOS was never requested (Duo mode): the verdict is not applicable regardless of whether
            // the module loaded, so a pre-load Duo dump must never read as `no_evidence`.
            !facts.iosRequested -> result(facts, "n/a", "not_observed")
            !facts.moduleLoaded -> result(facts, "no_evidence", "no_evidence")
            !facts.supportedFamily -> result(facts, "unsupported", "unsupported_family")
            route == "v2" -> v2(facts)
            route == "v3" -> v3(facts)
            else -> result(facts, "broken", "source_unavailable")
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
        CORE.associateWith { name -> facts.pieces.firstOrNull { it.piece == name } }

    private fun v2(facts: IosVerdictFacts): IosVerdictResult {
        // Broken outranks degraded: a doubled/blank piece or a failed hide is never "partly delivered".
        if (facts.doubled.isNotEmpty()) return result(facts, "broken", "duplicate")
        if (facts.blanks.isNotEmpty()) return result(facts, "broken", "proof_failed")
        if (facts.hide == "failed") return result(facts, "broken", "hide_failed")

        val byName = pieces(facts)
        val battery = byName["battery"]
        val allDrawn = byName.values.all { piece ->
            piece != null && piece.visible && piece.resolved == piece.total
        }
        val batteryOk = battery != null &&
            battery.installed && battery.installs > 0 && battery.failures == 0
        val readersOk = IosDiagFormat.readersOk(facts.readers)

        if (allDrawn && batteryOk && readersOk) return result(facts, "works", "none")

        val pieceStock = byName.values.any { piece ->
            piece == null || !piece.visible || piece.resolved < piece.total ||
                (piece.piece == "battery" && (!piece.installed || piece.installs == 0))
        }
        if (pieceStock) return result(facts, "degraded", "stock_unreadable")
        if (battery != null && battery.failures > 0) return result(facts, "degraded", "proof_failed")
        if (!readersOk) return result(facts, "degraded", "reader_stale")
        return result(facts, "degraded", "stock_unreadable")
    }

    private fun v3(facts: IosVerdictFacts): IosVerdictResult {
        if (facts.doubled.isNotEmpty()) return result(facts, "broken", "duplicate")
        if (facts.blanks.isNotEmpty()) return result(facts, "broken", "proof_failed")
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
