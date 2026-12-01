package io.github.kvmy666.duostatusbar.hook.diag

import android.content.Context
import android.provider.Settings
import io.github.kvmy666.duostatusbar.settings.IconBlacklist

/**
 * The read-only `icon_blacklist` evidence behind `ios blacklist` (logging-upgrade.md §3.6).
 *
 * The vendor's secure setting is read once and never written: the module only reports what it found.
 * [read] parses through [IconBlacklist] so the dump uses the same rules the app uses when it edits the
 * list; unknown tokens are counted but never printed, because only the slot names the module reports can
 * be named (`battery`/`wifi`/`mobile`/`airplane`). [honored] is the tri-state proof: `yes` only when a
 * keyed slot is gone and no view hide ran, `no` when the keyed slot is still drawn, `unknown` when it
 * cannot be measured.
 */
internal object IosBlacklistDiag {

    private const val SETTING = "icon_blacklist"

    /** The only slot names a report may print (privacy: never echo an unknown token). */
    private val REPORTED = listOf("battery", "wifi", "mobile", "airplane")

    /** The slots the hide proof owns; `airplane` is reported but is never the system's blacklist test. */
    private val HONORED = setOf("wifi", "mobile", "battery")

    /** The current setting. A missing value is a readable, empty list; an unreadable one is `unknown`. */
    fun read(context: Context): IosBlacklistFact = try {
        val raw = Settings.Secure.getString(context.contentResolver, SETTING)
        val parsed = IconBlacklist.parse(raw)
        IosBlacklistFact(
            readable = true,
            keys = parsed.filter { it in REPORTED },
            count = parsed.size,
            honored = "unknown"
        )
    } catch (_: Throwable) {
        IosBlacklistFact(readable = false, keys = emptyList(), count = 0, honored = "unknown")
    }

    /**
     * `yes` when every keyed, measured slot is hidden without a view hide, `no` when one is still
     * drawn, `unknown` when the value is unreadable or nothing matches. A key only speaks for the role
     * it names (`wifi`/`mobile`/`battery`); `airplane` and any other tokens are reported/counted by
     * [read] but ignored here.
     */
    fun honored(
        fact: IosBlacklistFact,
        scans: List<IosScan>,
        hideRequested: (String) -> Boolean
    ): String = try {
        if (!fact.readable) {
            "unknown"
        } else {
            val results = ArrayList<String>(fact.keys.size)
            for (key in fact.keys) {
                if (key !in HONORED) continue
                val role = roleOf(key)
                val matched = scans.flatMap { scan ->
                    scan.slots.filter { it.fact.role == role }
                }
                results.add(evaluateKey(matched, hideRequested))
            }
            when {
                results.any { it == "no" } -> "no"
                results.isNotEmpty() && results.all { it == "yes" } -> "yes"
                else -> "unknown"
            }
        }
    } catch (_: Throwable) {
        "unknown"
    }

    /** One key's verdict: drawn any -> `no`; all hidden with no view hide -> `yes`; else `unknown`. */
    private fun evaluateKey(
        matched: List<IosScannedSlot>,
        hideRequested: (String) -> Boolean
    ): String {
        if (matched.isEmpty()) return "unknown"
        var drawn = false
        var unknown = false
        var allHiddenWithoutHide = true
        for (slot in matched) {
            try {
                val facts = iosHideFacts(slot.view)
                if (facts == null) {
                    unknown = true
                } else {
                    when (IosHideProof.evaluate(facts)) {
                        IosHideState.DRAWN -> drawn = true
                        IosHideState.HIDDEN -> if (hideRequested(iosSlotKey(slot.fact))) {
                            allHiddenWithoutHide = false
                        }
                        IosHideState.DETACHED -> unknown = true
                    }
                }
            } catch (_: Throwable) {
                unknown = true
            }
        }
        return when {
            drawn -> "no"
            unknown -> "unknown"
            allHiddenWithoutHide -> "yes"
            else -> "unknown"
        }
    }

    /** The scan role a blacklist key names. Only the module's own three slots are meaningful. */
    private fun roleOf(key: String): String = when (key) {
        "mobile" -> "mobile"
        else -> key
    }
}
