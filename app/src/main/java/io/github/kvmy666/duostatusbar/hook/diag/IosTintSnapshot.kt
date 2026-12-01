package io.github.kvmy666.duostatusbar.hook.diag

import android.view.View
import io.github.kvmy666.duostatusbar.hook.BarTint
import io.github.kvmy666.duostatusbar.hook.TintStabilizer

/**
 * The per-surface tint evidence behind `ios tint` (logging-upgrade.md §3.7).
 *
 * [BarTint] already keeps one stabiliser per `onDarkChanged` owner in a weak map. This reads that map
 * through a guarded reflection and, for each surface root, keeps only the owners **below that root**.
 * A surface can therefore never borrow another bar's colour (R26-REV D7), and no state is mutated:
 * the map is copied under its own lock and only `currentColor()` is called.
 *
 * When the field cannot be read the snapshot degrades to the documented `none` fact for every surface;
 * a tint report must never be the reason a dump fails.
 */
internal object IosTintSnapshot {

    private const val FIELD = "surfaces"
    private const val MAX_PARENT_DEPTH = 64

    /** One fact per input surface, in the same order. */
    fun lines(surfaces: List<IosSurface>): List<IosTintFact> = try {
        val map = readSurfaces()
        if (map == null) surfaces.map { none(it.name) } else surfaces.map { factFor(it, map) }
    } catch (_: Throwable) {
        surfaces.map { none(it.name) }
    }

    /** A guarded copy of [BarTint]'s private surface map, or null when the field cannot be read. */
    @Suppress("UNCHECKED_CAST")
    private fun readSurfaces(): Map<Any, TintStabilizer>? {
        val field = BarTint::class.java.getDeclaredField(FIELD)
        field.isAccessible = true
        val map = field.get(BarTint) as? Map<Any, TintStabilizer> ?: return null
        return try {
            // Collections.synchronizedMap is locked on the wrapper itself for iteration.
            synchronized(map) { HashMap(map) }
        } catch (_: Throwable) {
            null
        }
    }

    private fun factFor(surface: IosSurface, map: Map<Any, TintStabilizer>): IosTintFact {
        val root = surface.root ?: return none(surface.name)
        var bestOwner: Any? = null
        var bestColor = 0
        var bestDepth = Int.MAX_VALUE
        var commits = 0
        for ((owner, stabilizer) in map) {
            val view = owner as? View ?: continue
            val depth = depthFrom(root, view) ?: continue
            val color = try {
                stabilizer.currentColor()
            } catch (_: Throwable) {
                0
            }
            if (color == 0) continue
            commits++
            if (depth < bestDepth || (depth == bestDepth && (bestOwner == null ||
                    System.identityHashCode(owner) < System.identityHashCode(bestOwner)))) {
                bestOwner = owner
                bestColor = color
                bestDepth = depth
            }
        }
        if (bestOwner == null || bestColor == 0) return none(surface.name)
        return IosTintFact(
            surface = surface.name,
            source = "onDarkChanged",
            color = colorToken(bestColor),
            intensity = "-",
            areas = "-",
            owner = ownerToken(bestOwner),
            commits = commits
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
