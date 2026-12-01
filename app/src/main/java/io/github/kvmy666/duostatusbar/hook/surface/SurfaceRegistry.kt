package io.github.kvmy666.duostatusbar.hook.surface

import java.util.EnumMap

/**
 * The status-bar surfaces this module can own.
 *
 * Evidence for four independent surfaces in one process: report 20261130-122727 measured the main
 * `system_icons` strip, the keyguard `system_icons_container` and the shade header
 * `shade_header_system_icons` (`diagnostics-dump.txt:123-130,364-388,478-502`); the QS cluster is the
 * fourth surface the existing route names "qs header" (`DuoIconHost.shadeSlotName`). The shade window is
 * the container the keyguard and shade surfaces live in, not a surface of its own.
 *
 * [wire] is the token used by diagnostics (`ios surface roots: home=... keyguard=... shade=... qs=...`).
 */
internal enum class StatusSurface(val wire: String) {
    HOME("home"),
    KEYGUARD("keyguard"),
    SHADE_HEADER("shade"),
    QS("qs")
}

/**
 * A read-only copy of one adopted surface, for the diagnostics dump.
 *
 * [live] is the liveness the caller recorded at the last [SurfaceRegistry.adopt]; it is deliberately
 * not a fresh measurement of the view (the registry stays pure Kotlin and never imports a View).
 */
internal data class SurfaceSnapshot(
    val surface: StatusSurface,
    val generation: Long,
    val live: Boolean,
    val root: Any?,
    val hasElement: Boolean
)

/**
 * One owner for every surface root and its one element.
 *
 * R4/D8/A1/A2: the old code cached `statusBarRoot`, `shadeRoot` and `keyguardRoot` for the process
 * (`DuoHook.kt:1196-1210,1693`), so a rotation, a second shade window or a re-inflated keyguard strip
 * kept drawing into a dead tree while the dump still said "attached". This registry records the root
 * identity per surface, bumps a generation whenever the root is replaced or re-armed, and keeps exactly
 * one element per surface. It is pure Kotlin (no Android imports), so the rotation / second-window /
 * keyguard re-inflate / QS cases replay in a unit test without a SystemUI process.
 *
 * Actions:
 * - [Action.FIRST]  the surface was never seen; the caller may adopt the root and build its element.
 * - [Action.SAME]   the same root is still live; nothing changed (no rebuild, no re-assert).
 * - [Action.CHANGED] a different root replaced the old one (rotation, second window, re-inflate).
 * - [Action.RENEWED] the same root object changed liveness (detached/wrong window, or came back); the
 *   surface was re-adopted and its hide/re-assert budget must be re-armed.
 */
internal class SurfaceRegistry {

    internal enum class Action { FIRST, SAME, CHANGED, RENEWED }

    internal data class Adoption(val action: Action, val generation: Long, val previous: Any?)

    private class Entry(var root: Any, var generation: Long, var live: Boolean)

    private val roots = EnumMap<StatusSurface, Entry>(StatusSurface::class.java)
    private val elements = EnumMap<StatusSurface, Any>(StatusSurface::class.java)

    /**
     * Records [root] as the current root of [surface]. [live] is the caller's proof that the root is
     * still attached and belongs to the current window; a same-object root that is no longer live is
     * [Action.RENEWED] and re-arms the surface budget.
     */
    @Synchronized
    fun adopt(surface: StatusSurface, root: Any, live: Boolean = true): Adoption {
        val entry = roots[surface]
        if (entry == null) {
            roots[surface] = Entry(root, 1L, live)
            return Adoption(Action.FIRST, 1L, null)
        }
        if (entry.root === root) {
            // Only a transition of the liveness fact is news. A root that is still waiting for layout
            // (a header before the shade opens) must not bump the generation on every pass.
            if (live == entry.live) return Adoption(Action.SAME, entry.generation, root)
            entry.live = live
            entry.generation++
            return Adoption(Action.RENEWED, entry.generation, root)
        }
        val previous = entry.root
        entry.root = root
        entry.live = live
        entry.generation++
        return Adoption(Action.CHANGED, entry.generation, previous)
    }

    @Synchronized
    fun root(surface: StatusSurface): Any? = roots[surface]?.root

    @Synchronized
    fun generation(surface: StatusSurface): Long = roots[surface]?.generation ?: 0L

    /** Forgets a surface completely (teardown / a window that is gone). */
    @Synchronized
    fun release(surface: StatusSurface) {
        roots.remove(surface)
        elements.remove(surface)
    }

    /**
     * Claims the single element for [surface]. Returns the element that must be dropped because another
     * element already owned the surface, or null when this is the first/current element.
     */
    @Synchronized
    fun claim(surface: StatusSurface, element: Any): Any? {
        val previous = elements[surface]
        if (previous === element) return null
        elements[surface] = element
        return previous
    }

    @Synchronized
    fun releaseElement(surface: StatusSurface, element: Any) {
        if (elements[surface] === element) elements.remove(surface)
    }

    /** Drops every element claim without forgetting the roots (a Duo rebuild keeps the windows). */
    @Synchronized
    fun releaseAllElements() {
        elements.clear()
    }

    @Synchronized
    fun element(surface: StatusSurface): Any? = elements[surface]

    /**
     * A copy of every adopted surface for diagnostics: root identity, generation, the liveness recorded
     * at the last adopt, and whether an element is currently claimed. The list is a new snapshot, so a
     * caller cannot mutate the registry through it.
     */
    @Synchronized
    fun snapshot(): List<SurfaceSnapshot> = StatusSurface.entries.mapNotNull { surface ->
        val entry = roots[surface] ?: return@mapNotNull null
        SurfaceSnapshot(
            surface = surface,
            generation = entry.generation,
            live = entry.live,
            root = entry.root,
            hasElement = elements.containsKey(surface)
        )
    }

    @Synchronized
    fun clear() {
        roots.clear()
        elements.clear()
    }
}

/**
 * The surface an extra slot name owns. This is the one mapping between the existing wire names
 * ("keyguard bar", "shade header", "qs header") and [StatusSurface]; a slot can therefore never claim
 * another surface's element. Pure, so the QS root definition is tested without a view.
 */
internal fun surfaceForSlot(name: String): StatusSurface = when (name) {
    "qs header" -> StatusSurface.QS
    "keyguard bar" -> StatusSurface.KEYGUARD
    else -> StatusSurface.SHADE_HEADER
}
