package io.github.kvmy666.duostatusbar.hook.diag

import android.content.Context
import android.view.View
import io.github.kvmy666.duostatusbar.hook.ContainerFinder
import io.github.kvmy666.duostatusbar.hook.LogOnce
import io.github.kvmy666.duostatusbar.hook.rom.RomAdapter
import io.github.kvmy666.duostatusbar.hook.rom.RomResources

/**
 * The five status-bar surfaces the R26 dump names (logging-upgrade.md §3.1): `home`, `keyguard`,
 * `shade`, `header` and `qs`.
 *
 * This resolver only reads the view tree. The home root is passed in (the module already holds it);
 * the shade/header roots come from the extra-bar pair names; the keyguard and QS roots are looked up
 * below the shade root, read-only. Nothing is mutated, no layout is requested, and every step is
 * guarded: a ROM with an unexpected tree yields a null root (reported `missing`), never a throw.
 */
internal data class IosSurface(val name: String, val root: View?)

internal object IosSurfaceRoots {

    private const val HOME = "home"
    private const val KEYGUARD = "keyguard"
    private const val SHADE = "shade"
    private const val HEADER = "header"
    private const val QS = "qs"

    /**
     * Resolves the surfaces in the fixed order `home, keyguard, shade, header, qs`.
     *
     * [extras] are the extra-bar name/root pairs the host already holds; the shade is the pair whose
     * name contains `shade` and not `header` (the measured name is `shade window`), the header is the
     * pair whose name contains `header`. `qs` is never the header: it is the visible QS cluster, or the
     * visible shade area as a fallback.
     */
    fun resolve(
        context: Context,
        home: View?,
        extras: List<Pair<String, View?>>,
        rom: RomAdapter,
        /** R27: the hook's directly adopted keyguard root, preferred over the shade-derived fallback. */
        directKeyguard: View? = null
    ): List<IosSurface> = try {
        val shade = pick(extras, SHADE, exclude = HEADER)
        val header = pick(extras, HEADER)
        val finder = try {
            ContainerFinder(context, rom, LogOnce())
        } catch (_: Throwable) {
            null
        }
        // The direct root is authoritative; the GONE/unattached fact is kept by [facts] (an unlocked
        // keyguard may legitimately be GONE), so it is never replaced by a structural guess.
        val keyguard = directKeyguard ?: resolveKeyguard(context, rom, finder, shade)
        val qs = resolveQs(finder, shade)
        listOf(
            IosSurface(HOME, home),
            IosSurface(KEYGUARD, keyguard),
            IosSurface(SHADE, shade),
            IosSurface(HEADER, header),
            IosSurface(QS, qs)
        )
    } catch (_: Throwable) {
        listOf(
            IosSurface(HOME, home),
            IosSurface(KEYGUARD, null),
            IosSurface(SHADE, null),
            IosSurface(HEADER, null),
            IosSurface(QS, null)
        )
    }

    /**
     * The compact per-surface facts. A root counts as attached only when it exists, is attached to a
     * window and has been laid out with a real width; the class is reported only for an attached root,
     * so a missing/detached surface is `attached=false, class=none` exactly as §3.1 documents.
     */
    fun facts(surfaces: List<IosSurface>): List<IosSurfaceFact> = try {
        surfaces.map { surface -> factOf(surface) }
    } catch (_: Throwable) {
        emptyList()
    }

    private fun factOf(surface: IosSurface): IosSurfaceFact = try {
        val root = surface.root
        val attached = root != null && root.isAttachedToWindow && widthOf(root) > 0
        val rootClass = if (attached) {
            IosSanitize.className(root?.javaClass?.simpleName)
        } else {
            "none"
        }
        IosSurfaceFact(surface.name, attached, rootClass)
    } catch (_: Throwable) {
        IosSurfaceFact(surface.name, false, "none")
    }

    private fun pick(
        extras: List<Pair<String, View?>>,
        token: String,
        exclude: String? = null
    ): View? = try {
        extras.firstOrNull { (name, _) ->
            val lower = name.lowercase()
            lower.contains(token) && (exclude == null || !lower.contains(exclude))
        }?.second
    } catch (_: Throwable) {
        null
    }

    /**
     * The keyguard root, read only from the shade root: the adapter's keyguard container id, skipping a
     * GONE legacy stub, then the bar ancestor as the fallback. There is no new hook and no write.
     */
    private fun resolveKeyguard(
        context: Context,
        rom: RomAdapter,
        finder: ContainerFinder?,
        shade: View?
    ): View? {
        if (shade == null) return null
        return try {
            val id = RomResources.id(context, rom, rom.keyguardContainerId)
            val found = if (id != 0) shade.findViewById<View>(id) else null
            if (found != null && found.visibility != View.GONE) {
                found
            } else {
                finder?.findBar(shade)
            }
        } catch (_: Throwable) {
            try {
                finder?.findBar(shade)
            } catch (_: Throwable) {
                null
            }
        }
    }

    /** The QS cluster (or the visible shade area as a fallback); the header is never treated as QS. */
    private fun resolveQs(finder: ContainerFinder?, shade: View?): View? {
        if (shade == null || finder == null) return null
        return try {
            finder.findVisibleQuickQsCluster(shade) ?: finder.findVisibleShadeArea(shade)
        } catch (_: Throwable) {
            null
        }
    }

    private fun widthOf(view: View): Int = try {
        view.width
    } catch (_: Throwable) {
        0
    }
}
