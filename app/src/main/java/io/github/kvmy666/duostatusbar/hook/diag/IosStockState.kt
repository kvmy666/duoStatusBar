package io.github.kvmy666.duostatusbar.hook.diag

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import io.github.kvmy666.duostatusbar.hook.CellReader
import io.github.kvmy666.duostatusbar.hook.SystemReaders

/**
 * The stock-side reads behind `ios stock` (logging-upgrade.md §3.4).
 *
 * One line per mobile composite and per battery. The level/bars come from the raw content description
 * *before* sanitising (the sanitised token is still emitted as `cd`), the data-type label comes from the
 * composite's `mobile_type` leaf (recorded resource id, else its content description), and `sub` is the
 * occurrence-th active subscription's id. Nothing is mutated; every read is guarded, so an unreadable
 * piece degrades to `-`/`none` instead of throwing inside System UI.
 */
internal object IosStockState {

    private const val MAX_MOBILE_DEPTH = 8

    private val PERCENT = Regex("(\\d{1,3})\\s*percent", RegexOption.IGNORE_CASE)
    private val BARS_OF = Regex("(\\d)\\s*of\\s*(\\d+)\\s*bars", RegexOption.IGNORE_CASE)
    private val BARS = Regex("bars\\s*(\\d+)", RegexOption.IGNORE_CASE)

    /** Ordered longest-first so `5G+`/`LTE+`/`H+` are never read as their plus-less base. */
    private val GENERATIONS = listOf(
        "5G+" to "5g_plus",
        "LTE+" to "lte_plus",
        "H+" to "h_plus",
        "5G" to "5g",
        "LTE" to "lte",
        "4G" to "4g",
        "3G" to "3g",
        "H" to "h",
        "E" to "e"
    )

    /** One `ios stock` fact per mobile composite and per battery found by [scan]. */
    fun facts(context: Context, scan: IosScan): List<IosStockFact> = try {
        val subs = cellSubs(context)
        scan.slots
            .filter { it.fact.role == "mobile" || it.fact.role == "battery" }
            .map { scanned -> factOf(scanned, subs) }
    } catch (_: Throwable) {
        emptyList()
    }

    /**
     * Parses the raw content description into (level, max, bars). `Battery 80 percent` -> (`80`,`100`,
     * `-`); `… 3 of 3 bars` -> (`-`,`3`,`3`); `… bars 4` -> (`-`,`4`,`4`); absent -> (`-`,`-`,`-`).
     */
    fun parseBars(raw: CharSequence?): Triple<String, String, String> {
        if (raw == null) return Triple("-", "-", "-")
        val text = try {
            raw.toString()
        } catch (_: Throwable) {
            return Triple("-", "-", "-")
        }
        var level = "-"
        var max = "-"
        var bars = "-"
        try {
            PERCENT.find(text)?.let {
                level = it.groupValues[1]
                max = "100"
            }
        } catch (_: Throwable) {
            // Keep the dash.
        }
        try {
            val of = BARS_OF.find(text)
            if (of != null) {
                bars = of.groupValues[1]
                max = of.groupValues[2]
            } else {
                BARS.find(text)?.let {
                    bars = it.groupValues[1]
                    max = it.groupValues[1]
                }
            }
        } catch (_: Throwable) {
            // Keep the dashes.
        }
        return Triple(level, max, bars)
    }

    /**
     * The stock data-type label of [composite]: the `mobile_type` leaf's recorded resource entry name,
     * else its content description's generation token. Returns (label, res); unreadable is
     * (`none`, `none`).
     */
    fun readLabel(composite: View): Pair<String, String> {
        val leaf = try {
            findMobileType(composite, depth = 0)
        } catch (_: Throwable) {
            null
        } ?: return "none" to "none"
        val res = try {
            val id = lastDrawableId(leaf)
            if (id > 0) leaf.resources.getResourceEntryName(id) else null
        } catch (_: Throwable) {
            null
        }
        val resolved = if (!res.isNullOrBlank()) res else generationOf(leaf)
        if (resolved.isNullOrBlank()) return "none" to "none"
        val label = try {
            IosSanitize.label(resolved)
        } catch (_: Throwable) {
            "none"
        }
        return if (label == "none") "none" to "none" else label to resolved
    }

    /**
     * The last drawable resource id an `ImageView` bound. The V2 bind recorder is gone, so this reads
     * the framework's private `mDrawableId` directly (the same measured field) and fails to 0.
     */
    private fun lastDrawableId(view: View): Int = try {
        val field = view.javaClass.getDeclaredField("mDrawableId")
        field.isAccessible = true
        field.getInt(view)
    } catch (_: Throwable) {
        0
    }

    private fun factOf(scanned: IosScannedSlot, subs: List<Int>): IosStockFact {
        val fact = scanned.fact
        val raw = try {
            scanned.view.contentDescription
        } catch (_: Throwable) {
            null
        }
        val (parsedLevel, max, bars) = parseBars(raw)
        val level = if (parsedLevel != "-") parsedLevel else drawableLevel(scanned.view)
        val sub = if (fact.role == "mobile") {
            try {
                subs.getOrNull(fact.occ - 1)?.toString() ?: "-"
            } catch (_: Throwable) {
                "-"
            }
        } else {
            "-"
        }
        val label: String
        val res: String
        if (fact.role == "mobile") {
            val pair = readLabel(scanned.view)
            label = pair.first
            res = pair.second
        } else {
            label = "none"
            res = "none"
        }
        return IosStockFact(
            surface = fact.surface,
            slot = fact.slot,
            occ = fact.occ,
            sub = sub,
            level = level,
            max = max,
            bars = bars,
            cd = try {
                IosSanitize.contentDescription(raw)
            } catch (_: Throwable) {
                "none"
            },
            label = label,
            res = res,
            view = fact.view,
            drawable = fact.drawable
        )
    }

    private fun cellSubs(context: Context): List<Int> = try {
        CellReader.read(context, SystemReaders.isAirplaneOn(context))
            .samples
            .sortedBy { it.slot }
            .map { it.subscriptionId }
    } catch (_: Throwable) {
        emptyList()
    }

    private fun drawableLevel(view: View): String = try {
        val drawable = (view as? ImageView)?.drawable
        val level = drawable?.level
        if (level != null && level >= 0) level.toString() else "-"
    } catch (_: Throwable) {
        "-"
    }

    private fun findMobileType(view: View, depth: Int): View? {
        if (depth > MAX_MOBILE_DEPTH) return null
        if (view !is ViewGroup) return null
        val childCount = try {
            view.childCount
        } catch (_: Throwable) {
            0
        }
        for (index in 0 until childCount) {
            val child = try {
                view.getChildAt(index)
            } catch (_: Throwable) {
                null
            } ?: continue
            if (isMobileType(child)) return child
            val nested = findMobileType(child, depth + 1)
            if (nested != null) return nested
        }
        return null
    }

    private fun isMobileType(view: View): Boolean = try {
        idName(view) == "mobile_type" || view.javaClass.simpleName.contains("mobile_type")
    } catch (_: Throwable) {
        false
    }

    private fun idName(view: View): String? {
        val id = try {
            view.id
        } catch (_: Throwable) {
            View.NO_ID
        }
        if (id == View.NO_ID) return null
        return try {
            view.resources.getResourceEntryName(id)
        } catch (_: Throwable) {
            null
        }
    }

    private fun generationOf(view: View): String? = try {
        val text = view.contentDescription?.toString()
        if (text.isNullOrBlank()) {
            null
        } else {
            GENERATIONS.firstOrNull { (token, _) -> hasToken(text, token) }?.second
        }
    } catch (_: Throwable) {
        null
    }

    /** A standalone token only: `E` must not match inside `SERVICE`, `LTE` must win over `E`. */
    private fun hasToken(text: String, token: String): Boolean = try {
        Regex("(?<![A-Za-z0-9])${Regex.escape(token)}(?![A-Za-z0-9])").containsMatchIn(text)
    } catch (_: Throwable) {
        false
    }
}
