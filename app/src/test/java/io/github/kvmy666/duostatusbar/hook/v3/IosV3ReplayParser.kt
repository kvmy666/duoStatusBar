package io.github.kvmy666.duostatusbar.hook.v3

/**
 * The R30 v3 replay parser (test-only). It reads the `v3 hide:` and `v3 attach:` lines the runtime
 * engine emits and leaves the legacy `ios hide:` path in [IosHideReplay] untouched, so an older beta-on
 * dump with `route=view`/`route=compose` still parses exactly as before.
 *
 * The accepted routes are the R30 runtime tokens: `view`, `compose`, `ignored_slots`, `hold`,
 * `blacklist` and `none`. `state=narrowed` is the log state of a view fallback that did not prove the
 * ignored-slot route; it is parsed as a real observation but never treated as a proven hide.
 */
internal data class IosV3HideLine(
    val surface: String,
    val piece: String,
    val route: String,
    val state: String,
    val reason: String,
    val slots: List<String>,
    val widthBefore: Int?,
    val widthAfter: Int?,
    val heightBefore: Int?,
    val container: String?,
    /** The reason tokens of a failed hide, split on `;`; empty when the route proved. */
    val failures: List<String>
)

internal data class IosV3AttachLine(
    val surface: String,
    val hide: Map<String, String>,
    val hideReason: Map<String, String>,
    val verdict: String,
    val beta: String
)

internal data class IosV3Replay(
    val family: String,
    val hides: List<IosV3HideLine>,
    val attaches: List<IosV3AttachLine>
)

internal object IosV3ReplayParser {

    val ROUTES = setOf("view", "compose", "ignored_slots", "hold", "blacklist", "none")

    fun parse(text: String): IosV3Replay {
        val family = Regex("(?m)^rom adapter:\\R\\s+id=(\\S+)")
            .find(text)?.groupValues?.get(1)?.lowercase() ?: "unknown"
        val hides = ArrayList<IosV3HideLine>()
        val attaches = ArrayList<IosV3AttachLine>()
        for (raw in text.lineSequence()) {
            when {
                raw.contains("v3 hide:") -> {
                    val body = raw.substringAfter("v3 hide:")
                    val piece = field(body, "piece") ?: continue
                    val state = field(body, "state") ?: "stock"
                    val reason = field(body, "reason") ?: "none"
                    hides += IosV3HideLine(
                        surface = field(body, "surface") ?: "unknown",
                        piece = piece,
                        route = field(body, "route") ?: "none",
                        state = state,
                        reason = reason,
                        slots = field(body, "slots")?.split(',')
                            ?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList(),
                        widthBefore = field(body, "widthBefore")?.toIntOrNull(),
                        widthAfter = field(body, "widthAfter")?.toIntOrNull(),
                        heightBefore = field(body, "heightBefore")?.toIntOrNull(),
                        container = field(body, "container"),
                        failures = if (state == "failed") {
                            reason.split(';').map { it.trim() }.filter { it.isNotEmpty() }
                        } else {
                            emptyList()
                        }
                    )
                }
                raw.contains("v3 attach:") -> {
                    val body = raw.substringAfter("v3 attach:")
                    attaches += IosV3AttachLine(
                        surface = field(body, "surface") ?: "unknown",
                        hide = pairs(field(body, "hide")),
                        hideReason = pairs(field(body, "hideReason")),
                        verdict = field(body, "verdict") ?: "unknown",
                        beta = field(body, "beta") ?: "off"
                    )
                }
            }
        }
        return IosV3Replay(family, hides, attaches)
    }

    private fun pairs(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (entry in raw.split(',')) {
            val key = entry.substringBefore(':', "").trim()
            if (key.isEmpty()) continue
            out[key] = entry.substringAfter(':', "none").trim()
        }
        return out
    }

    private fun field(line: String, name: String): String? =
        Regex("(?:^|\\s)" + Regex.escape(name) + "=(\\S+)").find(line)?.groupValues?.get(1)
}
