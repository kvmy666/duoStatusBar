package io.github.kvmy666.duostatusbar.hook.diag

import android.content.Context
import android.view.View
import io.github.kvmy666.duostatusbar.hook.BarTint
import io.github.kvmy666.duostatusbar.hook.rom.RomAdapter

/**
 * R37 B3: per-surface tint facts for the report.
 *
 * The element follows the stock icons by colour; a surface whose committed tint differs from the tint
 * its own stock strip carries is the one case where the element looks right on one bar and wrong on
 * another (the measured keyguard-white/shade-black leak). This is a dump-time, read-only view: it
 * reads [BarTint.diagnosticSnapshot], [BarTint.fgColor] and [BarTint.readSurfaceTint] - nothing that
 * writes, clears, reseeds or logs - and names only BLACK/WHITE, never a raw ARGB value.
 */
internal object BarTintDiag {

    const val MAX_LINE = 240

    private val SURFACES = listOf("home", "keyguard", "shade", "qs")

    /** The exact bounded line; [commit]/[color]/[stock] are `BarTint.BLACK`/`WHITE` or 0 for none. */
    fun line(
        surface: String,
        source: String,
        commit: Int,
        color: Int,
        stock: Int,
        shadeMeasured: Boolean,
        commits: Int
    ): String {
        // R41: an honest mismatch needs a measured commit on both sides (the C-lane rule). The old
        // fallback-to-commit comparison reported a false mismatch whenever no tint was ever committed.
        val mismatch = BarTint.measuredMismatch(commit, stock, commits)
        val out = "bar tint: surface=$surface source=${sourceToken(source)}" +
            " commit=${colorToken(commit)} color=${colorToken(color)} stock=${colorToken(stock)}" +
            " shadeMeasured=$shadeMeasured commits=$commits mismatch=${if (mismatch) 1 else 0}"
        return if (out.length <= MAX_LINE) out else out.take(MAX_LINE)
    }

    /**
     * One line per resolved home/keyguard/shade/qs root that is present. A missing root writes nothing,
     * and the list is bounded to the four surfaces. Read-only; safe from the diagnostics thread.
     */
    fun lines(
        context: Context,
        home: View?,
        extras: List<Pair<String, View?>>,
        keyguardRoot: View?,
        rom: RomAdapter
    ): List<String> = try {
        lines(context, IosSurfaceRoots.resolve(context, home, extras, rom, keyguardRoot), rom)
    } catch (_: Throwable) {
        emptyList()
    }

    /**
     * R41-B1 overload: the same bounded tint lines from surfaces the caller already resolved once, so
     * the dump does not walk the tree twice. Output is identical to the resolver overload.
     */
    fun lines(
        context: Context,
        surfaces: List<IosSurface>,
        rom: RomAdapter
    ): List<String> = try {
        val facts = BarTint.diagnosticSnapshot()
        val out = ArrayList<String>(SURFACES.size)
        for (name in SURFACES) {
            val root = surfaces.firstOrNull { it.name == name }?.root ?: continue
            val fact = facts.firstOrNull { it.owner === root }
            val commit = fact?.color ?: 0
            val color = runCatching { BarTint.fgColor(context, root) }.getOrDefault(0)
            val stock = runCatching { BarTint.readSurfaceTint(root) }.getOrDefault(0)
            out += line(
                surface = name,
                source = fact?.source ?: "-",
                commit = commit,
                color = color,
                stock = stock,
                shadeMeasured = rom.shadeMeasured,
                commits = fact?.commits ?: 0
            )
            if (out.size >= SURFACES.size) break
        }
        out
    } catch (_: Throwable) {
        emptyList()
    }

    /** A privacy-safe source token: the hooked method name lower-cased, or `none`. */
    private fun sourceToken(source: String): String {
        val cleaned = source.lowercase().filter { it.isLetterOrDigit() || it == '_' }
        return cleaned.ifEmpty { "none" }
    }

    private fun colorToken(color: Int): String = when (color) {
        BarTint.BLACK -> "BLACK"
        BarTint.WHITE -> "WHITE"
        else -> "none"
    }
}
