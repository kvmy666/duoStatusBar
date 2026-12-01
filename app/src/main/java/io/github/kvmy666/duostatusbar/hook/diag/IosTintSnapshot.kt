package io.github.kvmy666.duostatusbar.hook.diag

import android.view.View
import io.github.kvmy666.duostatusbar.hook.BarTint
import io.github.kvmy666.duostatusbar.hook.TintFact

/**
 * The per-surface tint evidence behind `ios tint` (logging-upgrade.md §3.7).
 *
 * [BarTint] owns one committed record per `onDarkChanged`/`setIconColor` owner. This reads its
 * read-only [BarTint.diagnosticSnapshot] and, for each surface root, keeps only the owners **below
 * that root**. A surface can therefore never borrow another bar's colour (R26-REV D7), and no state
 * is mutated beyond the producer's own copy.
 *
 * The fact carries the producer's recorded `source`, `intensity`, `areas` and true commit counter, so
 * the dump reports the callback that actually delivered the colour instead of inferring `onDarkChanged`.
 *
 * When the producer cannot answer the snapshot degrades to the documented `none` fact for every
 * surface; a tint report must never be the reason a dump fails.
 */
internal object IosTintSnapshot {

    private const val MAX_PARENT_DEPTH = 64

    /** One fact per input surface, in the same order. */
    fun lines(surfaces: List<IosSurface>): List<IosTintFact> = try {
        val facts = BarTint.diagnosticSnapshot()
        surfaces.map { factFor(it, facts) }
    } catch (_: Throwable) {
        surfaces.map { none(it.name) }
    }

    private fun factFor(surface: IosSurface, facts: List<TintFact>): IosTintFact {
        val root = surface.root ?: return none(surface.name)
        var best: TintFact? = null
        var bestDepth = Int.MAX_VALUE
        for (fact in facts) {
            // An owner that never committed a colour is not evidence for this surface.
            if (fact.color == 0) continue
            val view = fact.owner as? View ?: continue
            val depth = depthFrom(root, view) ?: continue
            if (depth < bestDepth || (depth == bestDepth && (best == null ||
                    System.identityHashCode(fact.owner) < System.identityHashCode(best.owner)))) {
                best = fact
                bestDepth = depth
            }
        }
        val chosen = best ?: return none(surface.name)
        return IosTintFact(
            surface = surface.name,
            source = chosen.source,
            color = colorToken(chosen.color),
            intensity = chosen.intensity,
            areas = chosen.areas.toString(),
            owner = ownerToken(chosen.owner),
            commits = chosen.commits
        )
    }

    /** [view]'s depth below [root], or null when [root] is not one of its ancestors. */
    private fun depthFrom(root: View, view: View): Int? {
        var current: View? = view
        var depth = 0
        while (current != null && depth <= MAX_PARENT_DEPTH) {
            if (current === root) return depth
            val parent = try {
                current.parent
            } catch (_: Throwable) {
                null
            }
            current = parent as? View
            depth++
        }
        return null
    }

    private fun colorToken(color: Int): String = when (color) {
        BarTint.BLACK -> "BLACK"
        BarTint.WHITE -> "WHITE"
        else -> "none"
    }

    private fun ownerToken(owner: Any): String {
        val name = try {
            owner.javaClass.simpleName
        } catch (_: Throwable) {
            ""
        }
        return "${name.ifBlank { "owner" }}#${System.identityHashCode(owner)}"
    }

    private fun none(surface: String): IosTintFact =
        IosTintFact(surface, "none", "none", "-", "-", "none", 0)
}
