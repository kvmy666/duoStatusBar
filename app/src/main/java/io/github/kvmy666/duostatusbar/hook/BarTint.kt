package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import io.github.kvmy666.duostatusbar.L
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** One tint callback exactly as it arrived: the hooked method and the values it carried. */
internal data class TintObservation(
    val source: String,
    val rawColor: Int,
    val intensity: String,
    val areas: Int
)

/**
 * The committed tint facts for one surface owner, for the diagnostics dump.
 *
 * [source]/[rawColor]/[intensity]/[areas] belong to the observation that produced the last commit;
 * [commits] is a real commit counter, not the number of owners with a captured colour.
 */
internal data class TintFact(
    val owner: Any,
    val source: String,
    val rawColor: Int,
    val color: Int,
    val intensity: String,
    val areas: Int,
    val commits: Int,
    val lastAtMs: Long,
    /**
     * R41-C U9: true only when this commit came from a surface with real bounds
     * ([seedSurfaceIfVisible] or a visible root's own callback). A seed taken from hidden icons is
     * not measured evidence, so a mismatch must not be computed from it.
     */
    val measured: Boolean = false
)

/**
 * What colour the status bar's own icons are right now, so the Duo element can match them like a
 * chameleon (black on a light bar, white on a dark one).
 *
 * SystemUI tints its icons through `StatusBarIconView.onDarkChanged(...)` / `setIconColor(...)` as the
 * window behind the bar changes; [install] captures that tint and [fgColor] answers with black or white.
 * The capture is best-effort and ROM-guarded: when it never fires the system day/night setting is the
 * fallback, and a manual black/white override in the app wins over both.
 *
 * One UI 9 runs at least three independent `StatusBarIconView` bars - the main strip, the shade header
 * and the keyguard container (report 20261130-122727) - so each surface keeps its own state. The
 * owner-less path stays the legacy single global capture, which is what OxygenOS was measured with.
 *
 * **Tint contract: monochrome.** The element draws in the nearer extreme of the colour its own surface
 * dispatcher delivered ([BLACK] or [WHITE]); semantic colours (charging green, saver yellow, critical
 * red) are separate piece states, never a bar tint. Evidence: the measured three-bar burst in
 * `u1130/duo-report-20261130-122727/module-log.txt:103,120,125-163` commits only `black`/`white` for
 * every surface, and every consumer ([DuoStateMonitor.fgColor], the iOS battery controller) already
 * branches on those two values. A non-black/white ARGB callback is reduced to the nearer extreme and is
 * not claimed as "mirrored"; v3's verdict must report `tint=missing` if that is ever observed.
 */
internal object BarTint {

    const val BLACK = DuoMapping.BLACK
    const val WHITE = DuoMapping.WHITE

    /** Bound on any view-tree walk, so a broken parent chain can never spin the main thread. */
    private const val MAX_TREE_DEPTH = 512

    /** Bounds on the seed reader's own walk (a status-bar surface is a shallow icon strip). */
    private const val MAX_SURFACE_DEPTH = 64
    private const val MAX_SURFACE_VIEWS = 128

    /**
     * The owner-less path. It keeps the pre-L2-2 two-reading rule exactly (no pairing gap, no quiet
     * settle), so the OxygenOS behaviour and the existing tests do not move. A surface passes an owner
     * and gets [TintStabilizer]'s measured rules.
     */
    private val global = TintStabilizer(minConfirmGapMs = 0L, quietMs = Long.MAX_VALUE)

    /**
     * One stabiliser per status-bar surface (the `StatusBarIconView` or its bar root). Weak keys: the
     * bar tree owns the view, so a detached bar must not be kept alive by this capture map. The backing
     * map is kept separately so [isWeakForTest] can prove the construction.
     */
    private val surfaceStore = WeakHashMap<Any, TintStabilizer>()
    private val surfaces: MutableMap<Any, TintStabilizer> = Collections.synchronizedMap(surfaceStore)

    /**
     * R27-A1: the roots that own a surface, kept separately from [surfaces] so a callback owner (a
     * `StatusBarIconView`) is never force-reseeded as if it were a surface. Weak keys for the same
     * reason as [surfaces].
     */
    private val surfaceRootStore = WeakHashMap<View, Boolean>()
    private val surfaceRoots: MutableSet<View> =
        Collections.synchronizedSet(Collections.newSetFromMap(surfaceRootStore))

    /**
     * R41-C U9: roots that have committed a seed while shown at least once in this process. Weak keys,
     * for the same reason as [surfaceRoots]. A panel-edge reseed may re-read such a root even when it is
     * momentarily INVISIBLE (the shade/keyguard root is often hidden at the edge of a pull); a root that
     * has never been shown stays PENDING. Never removed while the view lives.
     */
    private val everMeasuredStore = WeakHashMap<View, Boolean>()
    private val everMeasured: MutableSet<View> =
        Collections.synchronizedSet(Collections.newSetFromMap(everMeasuredStore))

    /**
     * R27: per-owner commit facts. Weak keys for the same reason as [surfaces]: a detached bar tree must
     * not be kept alive by diagnostics. The observation is the last one delivered, so a settle commit
     * (which has no callback of its own) reports the reading that produced it.
     */
    private val records = WeakHashMap<Any, TintRecord>()
    private val recordMap: MutableMap<Any, TintRecord> = Collections.synchronizedMap(records)

    private val logOnce = LogOnce()

    /**
     * `PorterDuffColorFilter.getColor()` is `@hide`; the captured colour is read from the framework's
     * private `mColor` field. A missing field disables only the drawable-filter probe and the seed
     * reader keeps its other getters.
     */
    private val porterDuffColorField: java.lang.reflect.Field? by lazy {
        try {
            PorterDuffColorFilter::class.java.getDeclaredField("mColor").apply { isAccessible = true }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * `getIconColor` is looked up once per concrete view class and cached, including the negative
     * result: `reseedRegisteredSurfaces` -> `readSurfaceTint` -> `iconColor` runs for every surface on
     * every reseed, and a fresh `getDeclaredMethod` per superclass made each miss a thrown
     * `NoSuchMethodException` (27% of the phone's pull trace). Class keys never retain a view.
     */
    private class IconColorLookup(val method: Method?)

    private val iconColorLookups = ConcurrentHashMap<Class<*>, IconColorLookup>()
    private val iconColorScans = AtomicInteger()

    private class TintRecord {
        /** The last callback delivered, kept for a settle commit that has no callback of its own. */
        var lastObservation = TintObservation("-", 0, "-", 0)

        /** The observation that produced the last commit; this is what [TintFact] reports. */
        var committedObservation = TintObservation("-", 0, "-", 0)
        var color = 0
        var commits = 0
        var lastAtMs = 0L

        /** R41-C U9: whether the last commit came from a measured (attached, shown, sized) surface. */
        var measured = false
    }

    /** Monotonic milliseconds; the settle handler and the callbacks share it. */
    @Volatile
    private var clock: () -> Long = { System.nanoTime() / 1_000_000L }

    @Volatile
    private var settleHandler: Handler? = null

    /** Whether the one-time warning for an unavailable handler has been logged. */
    @Volatile
    private var settleHandlerWarned = false

    /**
     * Called once after a settle pass actually applied a new colour. Lane 1 registers the redraw
     * (`monitor?.onBarAppearanceChanged()`) here, because a settle `Commit` is otherwise only logged.
     */
    @Volatile
    private var settledListener: (() -> Unit)? = null

    private val settleRunnable = Runnable { settleAll(clock()) }

    /** Registers the callback invoked once after a settle pass commits a colour; null clears it. */
    fun setSettledListener(listener: (() -> Unit)?) {
        settledListener = listener
    }

    /**
     * Records a tint SystemUI applied to its icons. Returns true only when the black/white decision has
     * **settled**, so a caller redraws once per real transition rather than per frame.
     *
     * [owner] is the surface that delivered the callback. When it is null the old global capture runs
     * unchanged; otherwise that surface gets its own stabiliser and the global colour is left alone.
     */
    fun update(
        color: Int,
        owner: Any? = null,
        nowMs: Long = clock(),
        observation: TintObservation? = null
    ): Boolean {
        if (color == 0) return false
        val next = monochrome(color)
        if (owner == null) {
            val decision = global.reading(next, nowMs)
            if (decision is TintStabilizer.TintDecision.Commit) {
                log(null, decision.color)
                return true
            }
            return false
        }
        val record = recordFor(owner)
        if (observation != null) record.lastObservation = observation
        val stabilizer = synchronized(surfaces) {
            surfaces[owner] ?: TintStabilizer().also { surfaces[owner] = it }
        }
        var committed = when (val decision = stabilizer.reading(next, nowMs)) {
            is TintStabilizer.TintDecision.Commit -> {
                log(owner, decision.color)
                commit(record, decision.color, nowMs, measured = ownerMeasured(owner))
                true
            }
            is TintStabilizer.TintDecision.Schedule -> {
                scheduleSettle(decision.delayMs)
                false
            }
            TintStabilizer.TintDecision.None -> false
        }
        // R27-A1: a callback on any icon under a registered surface also updates that surface's own
        // fact, so the element can follow a bar even when the callback landed on another icon copy.
        // The owner === root case was already fed above; never double-feed it.
        if (owner is View) {
            val root = nearestRegisteredRoot(owner)
            if (root != null && root !== owner) {
                val rootRecord = recordFor(root)
                if (observation != null) rootRecord.lastObservation = observation
                val rootStabilizer = synchronized(surfaces) {
                    surfaces[root] ?: TintStabilizer().also { surfaces[root] = it }
                }
                committed = when (val decision = rootStabilizer.reading(next, nowMs)) {
                    is TintStabilizer.TintDecision.Commit -> {
                        log(root, decision.color)
                        commit(rootRecord, decision.color, nowMs, measured = isMeasuredSurface(root))
                        true
                    }
                    is TintStabilizer.TintDecision.Schedule -> {
                        scheduleSettle(decision.delayMs)
                        false
                    }
                    TintStabilizer.TintDecision.None -> false
                } || committed
            }
        }
        return committed
    }

    /** Forgets every captured colour, surface and pending settle (teardown / tests). */
    fun reset() {
        global.reset()
        synchronized(surfaces) { surfaces.clear() }
        synchronized(surfaceRoots) { surfaceRoots.clear() }
        synchronized(everMeasured) { everMeasured.clear() }
        synchronized(recordMap) { recordMap.clear() }
        resetIconColorCacheForTest()
        settledListener = null
        try {
            settleHandler?.removeCallbacks(settleRunnable)
        } catch (t: Throwable) {
            L.w("bar tint reset: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * The resolved icon colour among a hook callback's arguments, or 0 when none can be one.
     *
     * `StatusBarIconView.onDarkChanged(areas, darkIntensity, tint)` is called as the bar's scrim
     * animates, and some OEM builds pass `darkIntensity` as an **int** rather than a float. Taking the
     * first int (the old code) read that 0..255 intensity as a colour, so the element flipped black and
     * white several times a second — exactly the HyperOS 3 report (`icon colour -> black`, then `white`,
     * then `black`, while the bar never changed). A resolved ARGB colour is opaque; an intensity is not,
     * so only ints with a non-zero alpha byte are accepted. The trailing int is the tint either way.
     */
    fun pickTint(arguments: Array<Any?>): Int {
        var color = 0
        for (argument in arguments) {
            if (argument is Int && (argument ushr 24) != 0) color = argument
        }
        return color
    }

    /**
     * R27: what a hook callback actually delivered, so diagnostics report the observed source instead
     * of inferring it. [source] is the hooked method name (`onDarkChanged` / `setIconColor`).
     *
     * The AOSP shape is `onDarkChanged(areas, darkIntensity, tint)`: areas is a Collection/array, the
     * intensity is a float (some OEMs pass an int), and the tint is the opaque int [pickTint] resolves.
     * Anything else yields `0` areas and `"-"` intensity rather than a guess.
     */
    internal fun observationOf(arguments: Array<Any?>, source: String): TintObservation {
        val first = arguments.getOrNull(0)
        val areas = when (first) {
            is Collection<*> -> first.size
            is Array<*> -> first.size
            else -> if (first != null && first.javaClass.isArray) {
                try {
                    java.lang.reflect.Array.getLength(first)
                } catch (_: Throwable) {
                    0
                }
            } else {
                0
            }
        }
        val intensity = when (val second = arguments.getOrNull(1)) {
            is Float -> second.toString()
            is Int -> second.toString()
            else -> "-"
        }
        return TintObservation(source, pickTint(arguments), intensity, areas)
    }

    /**
     * R27: a synchronized copy of the per-owner committed facts, for the diagnostics dump. It never
     * mutates the capture (the caller may modify the returned list), and it does not read private
     * fields by reflection.
     */
    internal fun diagnosticSnapshot(): List<TintFact> = synchronized(recordMap) {
        recordMap.entries.map { (owner, record) ->
            TintFact(
                owner = owner,
                source = record.committedObservation.source,
                rawColor = record.committedObservation.rawColor,
                color = record.color,
                intensity = record.committedObservation.intensity,
                areas = record.committedObservation.areas,
                commits = record.commits,
                lastAtMs = record.lastAtMs,
                measured = record.measured
            )
        }
    }

    /**
     * R27-A1: records [root] as a surface owner and seeds it from its own stock icons. Called on every
     * surface adoption, so a surface that never delivers a callback still gets its own fact.
     *
     * R41-C U9: this stays unconditional for the OxygenOS frozen path and existing callers. Production
     * adoption uses [registerSurfaceIfVisible] so a surface hidden at birth is not seeded from its own
     * hidden icons.
     */
    internal fun registerSurface(root: View) {
        synchronized(surfaceRoots) { surfaceRoots.add(root) }
        ensureSurface(root)
        seedSurface(root)
    }

    /**
     * R41-C U9: records [root] as a surface owner, but seeds it only when that surface is measured
     * (attached, shown and with real bounds). A hidden/unmeasured surface stays PENDING: it is still
     * discoverable through [nearestRegisteredRoot], but it has no tint fact and never borrows another
     * surface's colour. Returns whether the surface was seeded.
     */
    internal fun registerSurfaceIfVisible(root: View): Boolean {
        synchronized(surfaceRoots) { surfaceRoots.add(root) }
        return seedSurfaceIfVisible(root)
    }

    /**
     * R41-C U9: [seedSurface] behind a measured gate.
     *
     * A birth seed ([force] false) requires the surface to be measured (attached, shown, sized): a
     * hidden root is PENDING and gets no fact until it is shown. An edge reseed ([force] true, see
     * [reseedRegisteredSurfaces]) only requires the root to be attached and sized and to have been
     * shown at least once, so an R34 panel edge can still re-read the shade/keyguard root while it is
     * momentarily INVISIBLE. Returns whether the surface was seeded.
     */
    internal fun seedSurfaceIfVisible(root: View, force: Boolean = false): Boolean {
        val seedable = if (force) isEdgeReseedableSurface(root) else isMeasuredSurface(root)
        if (!seedable) return false
        return seedSurface(root, force)
    }

    /** R41-C U9: attached, shown and laid out with non-zero bounds. Guarded against a broken tree. */
    private fun isMeasuredSurface(root: View): Boolean = try {
        root.isAttachedToWindow && root.isShown && root.width > 0 && root.height > 0
    } catch (t: Throwable) {
        logSurfaceProbeFailure(t)
        false
    }

    /**
     * R41-C U9: the edge-reseed predicate. Attached and sized, and either currently shown or shown at
     * least once before (a real panel edge often leaves the shade/keyguard root INVISIBLE). A root that
     * was never shown has no evidence to re-read and stays PENDING.
     */
    private fun isEdgeReseedableSurface(root: View): Boolean = try {
        root.isAttachedToWindow && root.width > 0 && root.height > 0 &&
            (root.isShown || synchronized(everMeasured) { everMeasured.contains(root) })
    } catch (t: Throwable) {
        logSurfaceProbeFailure(t)
        false
    }

    /** One-shot warning: a broken tree must not turn every probe into another log line. */
    private fun logSurfaceProbeFailure(t: Throwable) {
        logOnce.once("surface-probe") {
            L.w("bar surface probe: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * R27-A1: sets [root]'s colour directly from the tint its own stock icon views carry, as a `seed`
     * commit (no 40 ms/150 ms delay). An already-seeded surface is left alone unless [force]; an
     * unreadable strip is left unseeded so [fgColor] keeps its day/night fallback. Returns whether a
     * seed commit was written.
     */
    internal fun seedSurface(root: View, force: Boolean = false): Boolean {
        // "If unregistered, register": the root becomes a surface owner even when it was only seeded.
        synchronized(surfaceRoots) { surfaceRoots.add(root) }
        val stabilizer = ensureSurface(root)
        if (!force && stabilizer.currentColor() != 0) return false
        val read = readSurfaceTint(root)
        if (read == 0) return false
        val now = clock()
        stabilizer.seed(read, now)
        val record = recordFor(root)
        record.lastObservation = TintObservation("seed", read, "-", 0)
        val measured = isMeasuredSurface(root)
        commit(record, read, now, measured = measured)
        if (measured) synchronized(everMeasured) { everMeasured.add(root) }
        return true
    }

    /**
     * R27-A1: force-seeds every registered surface (a panel edge can change the shade/QS tint).
     *
     * R34 A2: a real panel edge is the only caller, and the frequency is bounded by the DuoHook
     * edge check, so the read is always repeated. Skipping on a cached key froze a stale tint when
     * the vendor changed the stock icon colour without a commit the key could see.
     *
     * R41-C U9: an edge reseed uses the relaxed predicate in [isEdgeReseedableSurface] rather than the
     * birth gate: the root must be attached and sized and either shown now or shown at least once
     * before. That keeps the R34 "always re-read on a real edge" behaviour for a shade/keyguard root
     * that is momentarily INVISIBLE during the pull, while a root that was never shown stays PENDING
     * and never borrows a tint from its hidden icons.
     */
    internal fun reseedRegisteredSurfaces() {
        val roots = synchronized(surfaceRoots) { surfaceRoots.toList() }
        for (root in roots) seedSurfaceIfVisible(root, force = true)
    }

    /**
     * R41-C U9: an honest mismatch needs both sides measured: a real commit from a measured surface
     * and a measured stock tint. A day/night fallback or a seed taken while hidden is not a commit, so
     * it can never be reported as a mismatch.
     */
    internal fun measuredMismatch(commit: Int, stock: Int, commits: Int): Boolean =
        commits > 0 && commit != 0 && stock != 0 && commit != stock

    /**
     * R27-A1: the nearest registered surface root at or above [view], or null. Bounded, so a broken
     * parent chain can never spin the main thread.
     */
    internal fun nearestRegisteredRoot(view: View): View? {
        return try {
            var current: View? = view
            var steps = 0
            while (current != null && steps < MAX_TREE_DEPTH) {
                if (surfaceRoots.contains(current)) return current
                current = current.parent as? View
                steps++
            }
            null
        } catch (t: Throwable) {
            L.w("bar surface ancestor: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    /**
     * R27-A1: the tint carried by the stock icon views under [root], read with generic getters only.
     *
     * A hidden stock icon still carries the tint, so visibility is deliberately ignored. Opaque ARGB
     * values are reduced with [monochrome] and the majority wins (first readable on a tie); 0 means the
     * strip carries no readable tint and the caller keeps the day/night fallback.
     */
    internal fun readSurfaceTint(root: View): Int {
        val readable = ArrayList<Int>(4)
        val stack = ArrayDeque<Pair<View, Int>>()
        stack.addLast(root to 0)
        var visited = 0
        while (stack.isNotEmpty() && visited < MAX_SURFACE_VIEWS) {
            val (view, depth) = stack.removeLast()
            visited++
            readViewTint(view)?.let { readable.add(it) }
            if (depth >= MAX_SURFACE_DEPTH) continue
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) {
                    val child = view.getChildAt(index) ?: continue
                    stack.addLast(child to depth + 1)
                }
            }
        }
        if (readable.isEmpty()) return 0
        // Majority; a tie keeps the first readable colour (deterministic for one strip).
        var best = readable[0]
        var bestCount = 0
        val counts = HashMap<Int, Int>()
        for (color in readable) {
            val count = (counts[color] ?: 0) + 1
            counts[color] = count
            if (count > bestCount) {
                best = color
                bestCount = count
            }
        }
        return best
    }

    /** One view's readable tint, reduced to black/white, or null when it carries none. */
    private fun readViewTint(view: View): Int? {
        iconColor(view)?.let { if (isOpaque(it)) return monochrome(it) }
        if (view is ImageView) {
            tintListColor(view.imageTintList)?.let { return monochrome(it) }
            filterColor(view.drawable)?.let { return monochrome(it) }
        }
        if (view is TextView) {
            val text = view.currentTextColor
            if (isOpaque(text)) return monochrome(text)
        }
        filterColor(view.background)?.let { return monochrome(it) }
        return null
    }

    /** `StatusBarIconView.getIconColor()` (or any view's same-named getter), by reflection. */
    private fun iconColor(view: View): Int? {
        val lookup = iconColorLookups.computeIfAbsent(view.javaClass) { buildIconColorLookup(it) }
        val method = lookup.method ?: return null
        return try {
            method.invoke(view) as? Int
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Walks the class hierarchy once for a concrete class and scans each level's `declaredMethods`
     * (never `getDeclaredMethod`, so a missing getter cannot throw). The negative is cached too.
     */
    private fun buildIconColorLookup(type: Class<*>): IconColorLookup {
        var current: Class<*>? = type
        while (current != null && current != View::class.java) {
            iconColorScans.incrementAndGet()
            val methods = try {
                current.declaredMethods
            } catch (_: Throwable) {
                emptyArray()
            }
            for (method in methods) {
                if (method.name != "getIconColor" || method.parameterCount != 0) continue
                if (method.returnType != Int::class.javaPrimitiveType) continue
                val accessible = try {
                    method.isAccessible = true
                    method
                } catch (_: Throwable) {
                    null
                }
                return IconColorLookup(accessible)
            }
            current = current.superclass
        }
        return IconColorLookup(null)
    }

    private fun tintListColor(list: ColorStateList?): Int? {
        val color = try {
            list?.defaultColor
        } catch (_: Throwable) {
            null
        } ?: return null
        return color.takeIf { isOpaque(it) }
    }

    /** `Drawable.getColorFilter()` -> the `PorterDuffColorFilter`'s resolved ARGB colour. */
    private fun filterColor(drawable: Drawable?): Int? {
        val filter = try {
            drawable?.colorFilter
        } catch (_: Throwable) {
            null
        } as? PorterDuffColorFilter ?: return null
        val color = try {
            porterDuffColorField?.getInt(filter)
        } catch (_: Throwable) {
            null
        } ?: return null
        return color.takeIf { isOpaque(it) }
    }

    /** A resolved ARGB colour is opaque; a `darkIntensity` 0..255 is not (M17). */
    private fun isOpaque(color: Int): Boolean = (color ushr 24) != 0

    private fun ensureSurface(root: View): TintStabilizer = synchronized(surfaces) {
        surfaces[root] ?: TintStabilizer().also { surfaces[root] = it }
    }

    /**
     * Black or white to draw the element in. [owner]'s captured colour first, then the nearest
     * registered surface root, then the nearest recorded surface in the same bar (see
     * [resolveSurfaceColor]), then the global capture, then the system day/night setting.
     *
     * A view owner usually has no capture of its own: the hook records the `StatusBarIconView` that
     * delivered the callback, while the element asks from its own view. The tree walk bridges the two
     * without ever guessing a colour across bars.
     */
    fun fgColor(context: Context, owner: Any? = null): Int {
        if (owner != null) {
            val surface = synchronized(surfaces) { surfaces[owner]?.currentColor() } ?: 0
            if (surface != 0) return surface
        }
        if (owner is View) {
            val root = nearestRegisteredRoot(owner)
            if (root != null && root !== owner) {
                val seeded = synchronized(surfaces) { surfaces[root]?.currentColor() } ?: 0
                if (seeded != 0) return seeded
            }
            val resolved = resolveSurfaceColor(owner)
            if (resolved != 0) return resolved
        }
        val captured = global.currentColor()
        if (captured != 0) return captured
        return try {
            val night = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            if (night) WHITE else BLACK
        } catch (t: Throwable) {
            L.w("bar colour fallback: ${t.javaClass.simpleName}: ${t.message}")
            WHITE
        }
    }

    /**
     * The colour of the nearest recorded surface in [probe]'s own bar, or 0 when it is ambiguous.
     *
     * Report 20261130-122727 measured three independent bars in one process (main, keyguard, shade
     * header); the element's view lives in one of them while the callbacks name the strip's
     * `StatusBarIconView`s. For every recorded View in the same window, the nearest common ancestor
     * with [probe] is ranked: the deepest one is the surface closest to the element. When the only
     * common ancestor is the window root, the answer is accepted only if every recorded surface under
     * that root agrees - otherwise there is no safe colour and the caller falls back to day/night.
     *
     * View trees are only walked on the main looper; an off-main caller gets the exact match only.
     * Every view access is guarded, so a malformed tree yields 0 instead of a crash.
     */
    private fun resolveSurfaceColor(probe: View): Int {
        if (Looper.myLooper() != Looper.getMainLooper()) return 0
        // Snapshot under the lock: the weak map can drop a collected key while we walk the tree.
        val recorded = try {
            synchronized(surfaces) {
                surfaces.entries.mapNotNull { (key, stabilizer) ->
                    val view = key as? View ?: return@mapNotNull null
                    val color = stabilizer.currentColor()
                    if (color == 0) null else view to color
                }
            }
        } catch (t: Throwable) {
            L.w("bar colour snapshot: ${t.javaClass.simpleName}: ${t.message}")
            return 0
        }
        if (recorded.isEmpty()) return 0
        return try {
            val root = rootOf(probe) ?: return 0
            val sameRoot = recorded.filter { rootOf(it.first) === root }
            if (sameRoot.isEmpty()) return 0
            var bestDepth = -1
            val best = ArrayList<Pair<View, Int>>(sameRoot.size)
            for ((view, color) in sameRoot) {
                val nca = nearestCommonAncestor(probe, view) ?: continue
                val depth = depthBelow(root, nca) ?: continue
                when {
                    depth > bestDepth -> {
                        bestDepth = depth
                        best.clear()
                        best.add(view to color)
                    }
                    depth == bestDepth -> best.add(view to color)
                }
            }
            if (best.isEmpty()) return 0
            // R7/D7: only the window root is common. A sibling bar must never answer for the probe,
            // but a probe that IS the bar/window root owns every surface below it. Accept only those,
            // never the siblings.
            val candidates = if (bestDepth == 0) {
                best.filter { isDescendantOrSelf(it.first, probe) }
            } else {
                best
            }
            if (candidates.isEmpty()) return 0
            val colors = candidates.map { it.second }.toSet()
            if (colors.size == 1) colors.first() else 0
        } catch (t: Throwable) {
            L.w("bar colour resolve: ${t.javaClass.simpleName}: ${t.message}")
            0
        }
    }

    /** True when [view] is [ancestor] or one of its descendants; bounded against a broken tree. */
    private fun isDescendantOrSelf(view: View, ancestor: View): Boolean {
        var current: View? = view
        var steps = 0
        while (current != null && steps < MAX_TREE_DEPTH) {
            if (current === ancestor) return true
            current = current.parent as? View
            steps++
        }
        return false
    }

    /** The topmost ancestor of [view], bounded so a broken tree cannot loop forever. */
    private fun rootOf(view: View): View? {
        var current: View? = view
        var root: View? = view
        var steps = 0
        while (current != null && steps < MAX_TREE_DEPTH) {
            root = current
            current = current.parent as? View
            steps++
        }
        return root
    }

    /** [view]'s depth below [root], or null when [root] is not one of its ancestors. */
    private fun depthBelow(root: View, view: View): Int? {
        var current: View? = view
        var depth = 0
        while (current != null && depth <= MAX_TREE_DEPTH) {
            if (current === root) return depth
            current = current.parent as? View
            depth++
        }
        return null
    }

    /** The nearest ancestor [a] and [b] share, or null when they are in different trees. */
    private fun nearestCommonAncestor(a: View, b: View): View? {
        val ancestors = HashSet<View>()
        var current: View? = a
        var steps = 0
        while (current != null && steps < MAX_TREE_DEPTH) {
            ancestors.add(current)
            current = current.parent as? View
            steps++
        }
        current = b
        steps = 0
        while (current != null && steps < MAX_TREE_DEPTH) {
            if (current in ancestors) return current
            current = current.parent as? View
            steps++
        }
        return null
    }

    /** Test seam: replaces the monotonic clock used by [update] and the settle handler. */
    internal fun setClockForTest(now: () -> Long) {
        clock = now
    }

    /** Test seam: runs the settle pass without a main looper. */
    internal fun settleForTest(now: Long) {
        settleAll(now)
    }

    /** Test seam: true when the surface capture uses weak keys, so it cannot leak a bar tree. */
    internal fun isWeakForTest(): Boolean = WeakHashMap::class.java.isInstance(surfaceStore)

    /** Test seam: clears the per-class `getIconColor` cache and resets its scan counter. */
    internal fun resetIconColorCacheForTest() {
        iconColorLookups.clear()
        iconColorScans.set(0)
    }

    /** Test seam: how many `declaredMethods` arrays the icon-colour lookup has read. */
    internal fun iconColorScanCountForTest(): Int = iconColorScans.get()

    /** Test seam: the number of live surface entries (a weak map drops a collected key on access). */
    internal fun surfaceCountForTest(): Int = synchronized(surfaces) { surfaces.size }

    /** Test seam: the view-surface resolution alone, so the ambiguous "0 path" is observable. */
    internal fun resolveSurfaceForTest(probe: View): Int = resolveSurfaceColor(probe)

    private fun settleAll(now: Long) {
        var next = Long.MAX_VALUE
        var committed = false
        // Snapshot under the lock: a WeakHashMap may be mutated by the GC or another callback while
        // this pass runs, and its iterators are not safe against concurrent modification.
        val snapshot = synchronized(surfaces) { surfaces.entries.map { it.key to it.value } }
        for ((owner, stabilizer) in snapshot) {
            when (val decision = stabilizer.settle(now)) {
                is TintStabilizer.TintDecision.Commit -> {
                    log(owner, decision.color)
                    // A settle has no callback of its own: the record keeps the last observation
                    // delivered by that surface, which is the reading that produced this colour.
                    commit(recordFor(owner), decision.color, now)
                    committed = true
                }
                is TintStabilizer.TintDecision.Schedule ->
                    if (decision.delayMs < next) next = decision.delayMs
                TintStabilizer.TintDecision.None -> Unit
            }
        }
        if (committed) {
            try {
                settledListener?.invoke()
            } catch (t: Throwable) {
                L.w("bar tint settle listener: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        if (next != Long.MAX_VALUE) {
            val handler = mainHandler() ?: return
            handler.removeCallbacks(settleRunnable)
            handler.postDelayed(settleRunnable, next.coerceAtLeast(0L))
        }
    }

    /** One coalesced settle pass; a newer reading moves it to [delayMs] after itself. */
    private fun scheduleSettle(delayMs: Long) {
        val handler = mainHandler() ?: return
        try {
            handler.removeCallbacks(settleRunnable)
            handler.postDelayed(settleRunnable, delayMs.coerceAtLeast(0L))
        } catch (t: Throwable) {
            L.w("bar tint settle: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** Lazily, so a unit test that never settles never touches the Android looper. */
    private fun mainHandler(): Handler? {
        settleHandler?.let { return it }
        // Do not latch a failure: a missing main looper now may exist on a later call, so retry then.
        return try {
            Handler(Looper.getMainLooper()).also { settleHandler = it }
        } catch (t: Throwable) {
            if (!settleHandlerWarned) {
                settleHandlerWarned = true
                L.w("bar tint handler: ${t.javaClass.simpleName}: ${t.message}")
            }
            null
        }
    }

    /** The facts record for [owner]; synchronized so a callback and a settle cannot race the map. */
    private fun recordFor(owner: Any): TintRecord = synchronized(recordMap) {
        recordMap[owner] ?: TintRecord().also { recordMap[owner] = it }
    }

    /** One stabilizer Commit: the only place the per-owner commit counter moves. */
    private fun commit(record: TintRecord, color: Int, nowMs: Long, measured: Boolean? = null) {
        record.committedObservation = record.lastObservation
        record.color = color
        record.commits++
        record.lastAtMs = nowMs
        // A settle commit has no surface of its own; it keeps the provenance of the reading that
        // produced it. Callbacks and seeds pass the measured state of their surface explicitly.
        if (measured != null) record.measured = measured
    }

    /** R41-C U9: whether a callback's own surface (its registered root, else itself) is measured. */
    private fun ownerMeasured(owner: Any): Boolean {
        val view = owner as? View ?: return false
        val root = nearestRegisteredRoot(view)
        return isMeasuredSurface(root ?: view)
    }

    private fun log(owner: Any?, color: Int) {
        val key = if (owner == null) "bar" else "bar:${System.identityHashCode(owner)}"
        logOnce.once(key) {
            L.i("status bar icons are ${if (color == BLACK) "dark" else "light"} - matching them")
        }
    }

    /**
     * The element's monochrome tint for a resolved callback colour. A callback can be any opaque ARGB
     * value (a Samsung/Good Lock theme); the element contract is black/white, so the nearer extreme is
     * used. This is deliberately not "mirroring" an arbitrary theme colour (see the class KDoc).
     */
    fun monochrome(color: Int): Int = if (isDark(color)) BLACK else WHITE

    /** Perceived brightness, so a mid-grey tint still picks the better extreme. */
    private fun isDark(color: Int): Boolean {
        val r = (color shr 16) and 0xFF
        val g = (color shr 8) and 0xFF
        val b = color and 0xFF
        return (r * 299 + g * 587 + b * 114) / 1000 < 128
    }
}

/**
 * The black/white decision for one status-bar surface, driven by the timestamps measured in report
 * 20261130-122727. Pure Kotlin (no Android calls), so the whole burst replays in a unit test.
 *
 * A reading is one `StatusBarIconView` tint callback. The same transition reaches us twice (both
 * `onDarkChanged` and `setIconColor` are hooked) about 16 ms apart, and the shade/keyguard attach
 * delivers a 117 ms alternating burst; neither may repaint the element. A new colour therefore needs
 * two confirmations at least [MIN_CONFIRM_GAP_MS] apart, or [QUIET_MS] of quiet, whichever comes first.
 */
internal class TintStabilizer(
    private val minConfirmGapMs: Long = MIN_CONFIRM_GAP_MS,
    private val quietMs: Long = QUIET_MS,
) {

    internal sealed class TintDecision {
        object None : TintDecision()
        data class Commit(val color: Int) : TintDecision()
        data class Schedule(val delayMs: Long) : TintDecision()
    }

    /** Normalised to black or white; 0 until something is captured. */
    private var current = 0
    private var captured = false

    /** The candidate waiting for a second confirmation or the quiet window. */
    private var pending = 0
    private var pendingCount = 0

    private var lastReading = 0L
    private var lastColor = 0
    private var hasReading = false

    @Synchronized
    fun reading(color: Int, nowMs: Long): TintDecision {
        if (!captured) {
            captured = true
            current = color
            lastColor = color
            lastReading = nowMs
            hasReading = true
            return TintDecision.Commit(color)
        }
        val gap = if (hasReading) (nowMs - lastReading).coerceAtLeast(0L) else Long.MAX_VALUE
        lastReading = nowMs
        lastColor = color
        hasReading = true

        if (color == current) {
            // Back to the colour already on screen: a pending candidate is stale. Inside a burst this
            // is just the next reading, so the quiet settle below still resolves the last colour.
            pending = 0
            pendingCount = 0
            return TintDecision.None
        }
        if (color == pending) {
            if (gap >= minConfirmGapMs) {
                pendingCount++
                if (pendingCount >= STABLE_READINGS) {
                    current = color
                    pending = 0
                    pendingCount = 0
                    return TintDecision.Commit(color)
                }
            }
            return schedule()
        }
        pending = color
        pendingCount = 1
        return schedule()
    }

    @Synchronized
    fun settle(nowMs: Long): TintDecision {
        if (!captured || !hasReading) return TintDecision.None
        val quiet = (nowMs - lastReading).coerceAtLeast(0L)
        if (quiet < quietMs) {
            return if (pending != 0 || lastColor != current) {
                TintDecision.Schedule((quietMs - quiet).coerceAtLeast(0L))
            } else {
                TintDecision.None
            }
        }
        if (pending != 0) {
            val color = pending
            current = color
            pending = 0
            pendingCount = 0
            return TintDecision.Commit(color)
        }
        // The burst ended on the committed colour. Only a real difference is a commit: re-committing
        // `lastColor` on every quiet pass would make a quiescent surface redraw forever.
        return if (lastColor != current) TintDecision.Commit(lastColor) else TintDecision.None
    }

    @Synchronized
    fun currentColor(): Int = if (captured) current else 0

    /**
     * R27-A1: commits [color] immediately, without waiting for a second confirmation or the quiet
     * window. Used by the surface seeder, which reads the already-applied tint off the stock icons.
     */
    @Synchronized
    fun seed(color: Int, nowMs: Long): Int {
        current = color
        captured = true
        pending = 0
        pendingCount = 0
        lastColor = color
        lastReading = nowMs
        hasReading = true
        return color
    }

    @Synchronized
    fun reset() {
        current = 0
        captured = false
        pending = 0
        pendingCount = 0
        lastReading = 0L
        lastColor = 0
        hasReading = false
    }

    private fun schedule(): TintDecision =
        if (quietMs == Long.MAX_VALUE) TintDecision.None else TintDecision.Schedule(quietMs)

    internal companion object {
        /**
         * Evidence: report 20261130-122727 `module-log.txt:103,125-126,133-155,162-163`.
         * First reading 1796021695606; pairs 16 ms apart (1796021698142/1796021698158,
         * 1796021698957/1796021698958); the shade/keyguard attach gives 22 readings between
         * 1796021698957 and 1796021699074 (117 ms); the last reading is 1796021703089. A 16 ms pair is
         * one transition, so a second confirmation needs a larger gap (40 ms); the 117 ms burst is one
         * transition, so the quiet window is larger still (150 ms).
         */
        internal const val MIN_CONFIRM_GAP_MS = 40L
        internal const val QUIET_MS = 150L
        internal const val STABLE_READINGS = 2
    }
}
