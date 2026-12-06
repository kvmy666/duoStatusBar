package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Looper
import android.provider.Settings
import android.view.Choreographer
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import io.github.kvmy666.duostatusbar.L
import java.util.IdentityHashMap
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * R36 P0 diagnostics. **Default off, no behaviour change when off.**
 *
 * The probe exists to answer the R36 questions U1-U5 on a device: where the stock battery pill in the
 * pull "fake copy" comes from, which views/rows move during a pull, how long the Rive snapshot takes,
 * whether the panel hand-off is still needed, and how slow an icon-arrival handler is. Every entry
 * point early-returns on [enabled] before allocating, registering or logging, and the only cost when
 * off is one `Settings.Global` read per process start / settings apply.
 *
 * All output goes through [L] (`DuoProbe ` prefix), never `android.util.Log` (AGENTS C4). Lines are
 * capped per pull ([MAX_PER_PULL]) and per process ([MAX_PER_PROCESS]); the isolation line owns the
 * last (reserved) slot of a pull. A probe must never crash System UI: every hook and callback is
 * guarded.
 */
internal object DuoProbe {

    const val KEY = "duo_statusbar_probe"

    /** Values of [KEY] that switch the probe on. 3 also disables the panel hand-off (U4). */
    private const val ON = 1
    private const val HANDOFF_OFF = 3

    private const val MAX_PER_PULL = 300
    private const val MAX_PER_PROCESS = 2000
    private const val SLOW_HANDLER_MS = 8.0

    /** Prefix of the real hook installer class and its anonymous hook objects. */
    private const val PROBE_HOOKS_PREFIX = "io.github.kvmy666.duostatusbar.hook.XposedProbeHooks"

    /** True while [KEY] is 1 or 3. Read once per start / settings apply, never per frame. */
    @Volatile
    var enabled: Boolean = false
        private set

    /** True when [KEY] is 3: the panel-driven hand-off calls are skipped and logged instead. */
    @Volatile
    var handoffOff: Boolean = false
        private set

    // ---------------------------------------------------------------------------------------------
    // Switch
    // ---------------------------------------------------------------------------------------------

    /** Test seam: replaces the Xposed installer so a unit test never touches Xposed. */
    internal interface ProbeHookInstaller {
        fun install(loader: ClassLoader): Int
        fun uninstall()
    }

    private var installerFactory: (() -> ProbeHookInstaller)? = null
    private var installer: ProbeHookInstaller? = null

    /**
     * Reads [KEY] and applies the transition. Idempotent and fail-silent. Called only from
     * [DuoHook.start] and [DuoHook.settingsApply], so the switch is never read on a hot path.
     */
    fun apply(context: Context, loader: ClassLoader = DuoProbe::class.java.classLoader!!) {
        L.guard("DuoProbe apply") {
            val value = try {
                Settings.Global.getInt(context.contentResolver, KEY, 0)
            } catch (_: Throwable) {
                0
            }
            val on = value == ON || value == HANDOFF_OFF
            val off = value == HANDOFF_OFF
            val was = enabled
            enabled = on
            handoffOff = off
            if (on && !was) {
                installProbeHooks(loader)
            } else if (!on && was) {
                uninstallProbeHooks()
                clearProbeState()
            } else if (!on) {
                // A repeated off apply is cheap; keep any half state from a previous failed teardown out.
                clearProbeState()
            }
        }
    }

    private fun installProbeHooks(loader: ClassLoader) {
        try {
            val created = installerFactory?.invoke() ?: XposedProbeHooks()
            installer = created
            created.install(loader)
        } catch (t: Throwable) {
            installer = null
            L.w("DuoProbe install failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun uninstallProbeHooks() {
        try {
            installer?.uninstall()
        } catch (t: Throwable) {
            L.w("DuoProbe uninstall failed: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            installer = null
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Logging and rate limits
    // ---------------------------------------------------------------------------------------------

    private val processLines = AtomicInteger(0)
    private val pullLines = AtomicInteger(0)

    @Volatile
    private var pullActive = false

    @Volatile
    private var handoffLogged = false

    private val stateLock = Any()

    /** Serialises the two budget claims so a rejected line never spends one of the budgets. */
    private val budgetLock = Any()

    /** Emits one probe line, subject to the process/pull budgets. */
    private fun emit(msg: String, isolation: Boolean = false, fullPullCap: Boolean = false) {
        if (!enabled) return
        val cap = when {
            isolation -> MAX_PER_PULL
            // Normal lines leave the last slot for the isolation line; emitForTest exercises the
            // full pull budget so the cap itself is testable.
            fullPullCap -> MAX_PER_PULL
            else -> MAX_PER_PULL - 1
        }
        // Claim both budgets together: a line that cannot be emitted must not consume either slot
        // (the process cap otherwise leaked the reserved isolation slot of the pull).
        synchronized(budgetLock) {
            if (processLines.get() >= MAX_PER_PROCESS) return
            if (pullActive && pullLines.get() >= cap) return
            processLines.incrementAndGet()
            if (pullActive) pullLines.incrementAndGet()
        }
        L.i("DuoProbe " + msg)
    }

    /**
     * The offscreen Rive renderer's own probe line. Goes through [emit], so the switch, the per-pull /
     * per-process budgets and the `DuoProbe ` prefix all apply; silent while the probe is off.
     */
    fun riveOff(message: String) {
        emit(message)
    }

    // ---------------------------------------------------------------------------------------------
    // Pull lifecycle (U1/U2 frame sampling, isolation)
    // ---------------------------------------------------------------------------------------------

    /**
     * Panel callback: starts a pull when an owner/fraction says the panel is open, ends it when the
     * panel is fully collapsed. Idempotent.
     */
    fun onPanel(owner: String?, fraction: Float) {
        if (!enabled) return
        val open = owner != null || fraction > 0f
        if (open) beginPull() else endPull()
    }

    private fun beginPull() {
        if (!enabled || pullActive) return
        pullActive = true
        pullLines.set(0)
        synchronized(stateLock) {
            isolationCounts.clear()
            handoffLogged = false
            // A pull is a fresh evidence window: the first frame logs the current draw/row tuple.
            batteries.values.forEach { it.lastDraw = null }
            rows.values.forEach { it.lastTuple = null }
            reportedHostDraws.clear()
        }
        startFrameLoop()
    }

    private fun endPull() {
        if (!pullActive) return
        val active = activeMode()
        var isolationLine: String? = null
        if (active != null) {
            val top: String
            val total: Int
            synchronized(stateLock) {
                total = isolationCounts.values.sum()
                top = isolationCounts.entries
                    .sortedByDescending { it.value }
                    .take(3)
                    .joinToString(",") { "${it.key}:${it.value}" }
                isolationCounts.clear()
            }
            isolationLine = "isolation mode=$active foreignCalls=$total top=$top"
        }
        // Emit while the pull is still active so the isolation line can take the reserved slot.
        isolationLine?.let { emit(it, isolation = true) }
        pullActive = false
        stopFrameLoop()
    }

    // ---------------------------------------------------------------------------------------------
    // Choreographer loop (U1 draw state, U2 row geometry)
    // ---------------------------------------------------------------------------------------------

    private var frameCallback: Choreographer.FrameCallback? = null

    private fun startFrameLoop() {
        if (frameCallback != null) return
        try {
            val callback = object : Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    if (!enabled || !pullActive) return
                    L.guard("DuoProbe frame") { sampleFrame() }
                    if (enabled && pullActive) {
                        try {
                            Choreographer.getInstance().postFrameCallback(this)
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
            frameCallback = callback
            Choreographer.getInstance().postFrameCallback(callback)
        } catch (t: Throwable) {
            frameCallback = null
            L.w("DuoProbe frame loop failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun stopFrameLoop() {
        val callback = frameCallback ?: return
        frameCallback = null
        try {
            Choreographer.getInstance().removeFrameCallback(callback)
        } catch (_: Throwable) {
        }
    }

    private fun sampleFrame() {
        if (!enabled || !pullActive) return
        val batterySnapshot: List<Pair<View, BatteryEntry>>
        val rowSnapshot: List<Pair<View, RowEntry>>
        synchronized(stateLock) {
            batterySnapshot = batteries.entries.map { it.key to it.value }
            rowSnapshot = rows.entries.map { it.key to it.value }
        }
        for ((view, entry) in batterySnapshot) {
            try {
                val draw = drawable(view)
                if (entry.lastDraw != draw) {
                    entry.lastDraw = draw
                    emit(
                        "battery-draw row=${entry.role} id=${idToken(view)} draw=${if (draw) 1 else 0} " +
                            "vis=${visToken(view.visibility)} alpha=${alphaToken(view.alpha)} " +
                            "w×h=${view.width}×${view.height}"
                    )
                }
            } catch (_: Throwable) {
            }
        }
        for ((container, row) in rowSnapshot) {
            try {
                if (!container.isAttachedToWindow) continue
                val element = row.element
                val elem = if (element != null && element.isAttachedToWindow) {
                    val containerLoc = IntArray(2)
                    val elementLoc = IntArray(2)
                    container.getLocationInWindow(containerLoc)
                    element.getLocationInWindow(elementLoc)
                    val l = elementLoc[0] - containerLoc[0]
                    val t = elementLoc[1] - containerLoc[1]
                    "$l,$t,${l + element.width},${t + element.height}"
                } else {
                    "none"
                }
                val tuple = "${container.width}|${container.left}|${container.right}|$elem"
                if (row.lastTuple == tuple) continue
                row.lastTuple = tuple
                emit(
                    "row role=${row.role} w=${container.width} l=${container.left} " +
                        "r=${container.right} elem=$elem"
                )
            } catch (_: Throwable) {
            }
        }
    }

    private fun drawable(view: View): Boolean {
        if (view.visibility != View.VISIBLE) return false
        if (view.alpha <= 0f) return false
        if (view.width <= 0 || view.height <= 0) return false
        var parent = view.parent
        while (parent is View) {
            if (parent.visibility != View.VISIBLE) return false
            if (parent.alpha <= 0f) return false
            parent = parent.parent
        }
        return true
    }

    // ---------------------------------------------------------------------------------------------
    // U1: stock battery registry and property hooks
    // ---------------------------------------------------------------------------------------------

    private class BatteryEntry(var role: String, val listener: View.OnLayoutChangeListener) {
        var last: BatteryState? = null
        var lastDraw: Boolean? = null
    }

    private data class BatteryState(
        val vis: Int,
        val alpha: Float,
        val tx: Float,
        val ty: Float,
        val w: Int,
        val h: Int
    )

    private val batteries = IdentityHashMap<View, BatteryEntry>()
    private val callerSignatures = HashSet<String>()

    /**
     * Registers [view] as the stock battery of [role] (`home`, `keyguard`, `shade`, `qs`). One layout
     * listener per view; a repeat registration only updates the role.
     */
    fun registerBattery(role: String, view: View?) {
        if (!enabled || view == null) return
        synchronized(stateLock) {
            val existing = batteries[view]
            if (existing != null) {
                existing.role = role
                return
            }
            val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                onBatteryBounds(view)
            }
            batteries[view] = BatteryEntry(role, listener)
            try {
                view.addOnLayoutChangeListener(listener)
            } catch (t: Throwable) {
                L.w("DuoProbe battery listener failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    /** Called by the probe-only `View` hooks after a visibility/alpha/translation write. */
    fun onBatteryProperty(view: View) {
        if (!enabled) return
        val entry = synchronized(stateLock) { batteries[view] } ?: return
        logBatteryChange(view, entry, "property")
    }

    private fun onBatteryBounds(view: View) {
        if (!enabled) return
        val entry = synchronized(stateLock) { batteries[view] } ?: return
        logBatteryChange(view, entry, "layout")
    }

    private fun logBatteryChange(view: View, entry: BatteryEntry, source: String) {
        val current = BatteryState(
            view.visibility,
            view.alpha,
            view.translationX,
            view.translationY,
            view.width,
            view.height
        )
        if (entry.last == current) return
        entry.last = current
        val caller = if (source == "layout") null else callerInfo()
        val byText = caller?.id ?: "layout"
        emit(
            "battery row=${entry.role} id=${idToken(view)} vis=${visToken(view.visibility)} " +
                "alpha=${alphaToken(view.alpha)} w×h=${view.width}×${view.height} by=$byText"
        )
        if (caller != null) {
            val first = synchronized(stateLock) { callerSignatures.add(caller.id) }
            if (first) {
                emit("battery-caller id=${idToken(view)} by=${caller.id} stack=${caller.stack}")
            }
        }
    }

    /** A caller signature and its up-to-8-frame stack, both with framework frames removed. */
    private class Caller(val id: String, val stack: String)

    private fun callerInfo(): Caller {
        val frames = try {
            Throwable().stackTrace.filter { includeFrame(it) }
        } catch (_: Throwable) {
            emptyList()
        }
        if (frames.isEmpty()) return Caller("unknown", "unknown")
        val tokens = frames.map { frameToken(it) }
        return Caller(tokens.take(4).joinToString(","), tokens.take(8).joinToString(","))
    }

    private val frameworkPrefixes = listOf(
        "java.",
        "javax.",
        "android.",
        "com.android.internal.",
        "de.robv.android.xposed.",
        "org.lsposed."
    )

    private fun includeFrame(frame: StackTraceElement): Boolean {
        val name = frame.className
        val probeName = DuoProbe::class.java.name
        if (name == probeName || name.startsWith("$probeName$")) return false
        // The real hook installer (and its anonymous hook objects) sit between the probe and the
        // caller; leaving them in makes every `by=` signature start with the same shim frames.
        if (name.startsWith(PROBE_HOOKS_PREFIX)) return false
        return frameworkPrefixes.none { name.startsWith(it) }
    }

    private fun frameToken(frame: StackTraceElement): String {
        val cls = frame.className.substringAfterLast('.')
        return "$cls.${frame.methodName}:${frame.lineNumber}"
    }

    private fun idToken(view: View): String = "0x" + Integer.toHexString(System.identityHashCode(view))

    private fun visToken(visibility: Int): String = when (visibility) {
        View.VISIBLE -> "V"
        View.INVISIBLE -> "I"
        View.GONE -> "G"
        else -> "?"
    }

    private fun alphaToken(alpha: Float): String = String.format(Locale.US, "%.2f", alpha)

    // ---------------------------------------------------------------------------------------------
    // U2: row geometry
    // ---------------------------------------------------------------------------------------------

    private class RowEntry(var role: String, var element: View?) {
        var lastTuple: String? = null
    }

    private val rows = IdentityHashMap<View, RowEntry>()

    /** Registers a row container; a repeat call updates the role/element. */
    fun registerRow(role: String, container: View?, element: View?) {
        if (!enabled || container == null) return
        synchronized(stateLock) {
            val existing = rows[container]
            if (existing == null) {
                rows[container] = RowEntry(role, element)
            } else {
                existing.role = role
                existing.element = element
                existing.lastTuple = null
            }
        }
    }

    fun unregisterRow(container: View?) {
        if (!enabled || container == null) return
        synchronized(stateLock) { rows.remove(container) }
    }

    // ---------------------------------------------------------------------------------------------
    // U3: renderer snapshot timing
    // ---------------------------------------------------------------------------------------------

    /** Measures one real ring-content change: `TextureView.getBitmap()` on the main thread. */
    fun snapshot(view: TextureView?) {
        if (!enabled || view == null) return
        if (Looper.myLooper() != Looper.getMainLooper()) return
        val start = nanoClock()
        try {
            view.getBitmap()?.recycle()
        } catch (_: Throwable) {
        } finally {
            val ms = (nanoClock() - start) / 1_000_000.0
            emit("snapshot ms=${formatMs(ms)} w×h=${view.width}×${view.height}")
        }
    }

    // ---------------------------------------------------------------------------------------------
    // U4: hand-off experiment
    // ---------------------------------------------------------------------------------------------

    /** Logs once per pull that the panel hand-off is disabled (`KEY` = 3). */
    fun noteHandoffOff() {
        if (!enabled || !handoffOff) return
        if (handoffLogged) return
        handoffLogged = true
        emit("handoff=off")
    }

    // ---------------------------------------------------------------------------------------------
    // U5: icon-arrival handler timing
    // ---------------------------------------------------------------------------------------------

    @Volatile
    private var nanoClock: () -> Long = { System.nanoTime() }

    private class Counters {
        var walked = 0
        var reflection = 0
    }

    private val counters = ThreadLocal.withInitial { Counters() }

    /** Wraps one handler body; only allocates/measures when the probe is on. */
    fun timeHandler(name: String, block: () -> Unit) {
        if (!enabled) {
            block()
            return
        }
        val local = counters.get()!!
        local.walked = 0
        local.reflection = 0
        val start = nanoClock()
        try {
            block()
        } finally {
            val ms = (nanoClock() - start) / 1_000_000.0
            if (ms > SLOW_HANDLER_MS) {
                emit(
                    "slow handler=$name ms=${formatMs(ms)} views=${local.walked} " +
                        "reflection=${local.reflection}"
                )
            }
        }
    }

    /** Counts one child visited by a stock-icon walk. No-op when off. */
    fun addWalked(count: Int = 1) {
        if (!enabled) return
        counters.get()!!.walked += count
    }

    /** Counts one attempted reflective lookup. No-op when off. */
    fun addReflection(count: Int = 1) {
        if (!enabled) return
        counters.get()!!.reflection += count
    }

    private fun formatMs(ms: Double): String = String.format(Locale.US, "%.2f", ms)

    // ---------------------------------------------------------------------------------------------
    // Isolation (constraint 13): count calls into the inactive mode's entry points.
    // ---------------------------------------------------------------------------------------------

    private val isolationCounts = HashMap<String, Int>()

    private fun activeMode(): String? = when (ModeKeyController.current()) {
        Mode.DUO -> "duo"
        Mode.IOS -> "ios"
        Mode.OFF -> null
    }

    /** Records an entry into [entryMode]; only a foreign entry while duo/ios owns the bar counts. */
    fun noteEntry(entryMode: String, label: String) {
        if (!enabled) return
        val active = activeMode() ?: return
        if (entryMode == active) return
        synchronized(stateLock) {
            isolationCounts[label] = (isolationCounts[label] ?: 0) + 1
        }
    }

    // ---------------------------------------------------------------------------------------------
    // R36-P2: host draw / clip / panel / visual diagnostics. Read-only, probe=1 only.
    // Each entry point early-returns on [enabled] before allocating, so probe off is zero cost.
    // ---------------------------------------------------------------------------------------------

    private const val MAX_CHAIN = 64

    /** One clipped draw per role, so a repeated identical line is never emitted. */
    private val hostDrawClips = HashMap<String, String>()

    /** Rows whose host draw was already reported in this process/pull window. */
    private val reportedHostDraws = HashSet<String>()

    /** Reused only while the probe is on; host draws run on the main thread. */
    private val hostDrawRect = Rect()

    /** Emits the host's clip chain once per registration: host first, then ancestors (cap 64). */
    fun clip(role: String, host: View) {
        if (!enabled) return
        val chain = StringBuilder()
        var view: View? = host
        var depth = 0
        while (view != null && depth < MAX_CHAIN) {
            if (depth > 0) chain.append(',')
            val name = view.javaClass.simpleName?.takeIf { it.isNotEmpty() } ?: "View"
            val group = view as? ViewGroup
            val cb = view.clipBounds?.let { "${it.left},${it.top},${it.right},${it.bottom}" } ?: "null"
            chain.append(name)
                .append(':').append(group?.clipChildren ?: false)
                .append('/').append(group?.clipToPadding ?: false)
                .append('/').append(cb)
                .append('/').append(view.clipToOutline)
            view = view.parent as? View
            depth++
        }
        emit("clip host=$role chain=$chain")
    }

    /**
     * P2e: reports the host's own draws instead of the stock battery's visibility. The runtime calls
     * this on a real state change (never per frame); probe off returns before allocating. One line per
     * row per process/pull, with the gate's draw count and last draw size.
     */
    fun batteryHost(role: String, host: View, drawCalls: Int, lastDrawSize: IntArray?) {
        if (!enabled) return
        if (drawCalls <= 0 || lastDrawSize == null) return
        val first = synchronized(stateLock) { reportedHostDraws.add(role) }
        if (!first) return
        emit(
            "battery row=$role draw=$drawCalls " +
                "lastPx=${lastDrawSize[0]}x${lastDrawSize[1]} host=${idToken(host)}"
        )
    }

    /** Logs a host draw whose canvas clip is smaller than the ring box, only when the line changes. */
    fun hostdraw(role: String, canvas: Canvas, width: Int, height: Int) {
        if (!enabled) return
        canvas.getClipBounds(hostDrawRect)
        noteHostDraw(
            role,
            hostDrawRect.left,
            hostDrawRect.top,
            hostDrawRect.right,
            hostDrawRect.bottom,
            width,
            height
        )
    }

    internal fun emitHostDrawForTest(
        role: String,
        l: Int,
        t: Int,
        r: Int,
        b: Int,
        width: Int,
        height: Int
    ) {
        if (!enabled) return
        noteHostDraw(role, l, t, r, b, width, height)
    }

    private fun noteHostDraw(role: String, l: Int, t: Int, r: Int, b: Int, width: Int, height: Int) {
        val clipped = l > 0 || t > 0 || r < width || b < height
        val clipToken = "$l,$t,$r,$b"
        val line = synchronized(stateLock) {
            if (clipped) {
                if (hostDrawClips[role] == clipToken) {
                    null
                } else {
                    hostDrawClips[role] = clipToken
                    "hostdraw role=$role foreign=1 clip=$clipToken"
                }
            } else {
                if (hostDrawClips.remove(role) == null) {
                    null
                } else {
                    "hostdraw role=$role foreign=0 clip=$clipToken"
                }
            }
        }
        line?.let { emit(it) }
    }

    /** Last panel-home decision; a repeat emits nothing. Guarded by [stateLock]. */
    private var lastPanelHome: Boolean? = null

    /** Last clip-extension token per ancestor view. Guarded by [stateLock]. */
    private val clipExtLines = IdentityHashMap<View, String>()

    /**
     * D1-A: the home draw decision, once per change. `open` means the panel is moving or open and the
     * home host draws nothing; closed means it draws. Early-returns before allocating when off.
     */
    fun panelHome(open: Boolean) {
        if (!enabled) return
        val line = synchronized(stateLock) {
            if (lastPanelHome == open) {
                null
            } else {
                lastPanelHome = open
                if (open) "panel home=skip" else "panel home=draw"
            }
        }
        line?.let { emit(it) }
    }

    /**
     * D2: one clip-bounds extension per ancestor view and rect pair. Emitted only when the ledger
     * actually changes the vendor clip. Early-returns before building tokens when off.
     */
    fun clipext(view: View, from: Rect, to: Rect) {
        if (!enabled) return
        val fromToken = "${from.left},${from.top},${from.right},${from.bottom}"
        val toToken = "${to.left},${to.top},${to.right},${to.bottom}"
        val line = synchronized(stateLock) {
            val token = "$fromToken->$toToken"
            if (clipExtLines[view] == token) {
                null
            } else {
                clipExtLines[view] = token
                val name = view.javaClass.simpleName?.takeIf { it.isNotEmpty() } ?: "View"
                "clipext view=$name from=$fromToken to=$toToken"
            }
        }
        line?.let { emit(it) }
    }

    /** R36-P2f F2 (P2d): an ancestor was newly forced to non-overlapping rendering. */
    fun overlap(view: View, saved: Boolean) {
        if (!enabled) return
        val name = view.javaClass.simpleName?.takeIf { it.isNotEmpty() } ?: "View"
        emit("overlap view=$name saved=$saved")
    }

    /** The last visual line; a repeated identical render emits nothing. Guarded by [stateLock]. */
    private var lastVisualToken: String? = null

    /**
     * Logs the single visual the monitor applied: `visual level=.. trimL=.. trimR=.. rows=..`, once per
     * real change. Only a frame whose trims have reached the level's target trims is a real state
     * change; in-flight fill frames return before building the line.
     */
    fun visual(level: Int, trimL: Float, trimR: Float, leftArc: Float, rightArc: Float, rows: Int) {
        if (!enabled) return
        val closed = rightArc <= 0f
        val l = level.coerceIn(0, 100)
        val targetL = if (closed) leftArc * l / 100f else leftArc * l.coerceAtMost(50) / 50f
        val targetR = if (closed) 0f else rightArc * (l.coerceIn(50, 100) - 50) / 50f
        if (abs(trimL - targetL) > 5e-4f || abs(trimR - targetR) > 5e-4f) return
        val line = "visual level=$level trimL=${formatTrim(trimL)} " +
            "trimR=${formatTrim(trimR)} rows=$rows"
        val changed = synchronized(stateLock) {
            if (lastVisualToken == line) {
                false
            } else {
                lastVisualToken = line
                true
            }
        }
        if (changed) emit(line)
    }

    private fun formatTrim(value: Float): String = String.format(Locale.US, "%.4f", value)

    // ---------------------------------------------------------------------------------------------
    // Teardown / test seams
    // ---------------------------------------------------------------------------------------------

    private fun clearProbeState() {
        pullActive = false
        stopFrameLoop()
        handoffLogged = false
        // The process budget deliberately survives an off apply: an off->on re-apply inside one
        // process must keep the 2000-line cap. Only resetForTest clears it.
        synchronized(stateLock) {
            for ((view, entry) in batteries) {
                try {
                    view.removeOnLayoutChangeListener(entry.listener)
                } catch (_: Throwable) {
                }
            }
            batteries.clear()
            rows.clear()
            callerSignatures.clear()
            isolationCounts.clear()
            hostDrawClips.clear()
            reportedHostDraws.clear()
            clipExtLines.clear()
            lastPanelHome = null
            lastVisualToken = null
        }
    }

    /** Test-only: clears every registry, listener, counter and hook. */
    internal fun resetForTest() {
        try {
            uninstallProbeHooks()
        } catch (_: Throwable) {
        }
        installerFactory = null
        enabled = false
        handoffOff = false
        nanoClock = { System.nanoTime() }
        clearProbeState()
        processLines.set(0)
        pullLines.set(0)
    }

    internal fun setInstallerForTest(factory: (() -> ProbeHookInstaller)?) {
        installerFactory = factory
    }

    internal fun emittedForTest(): Int = processLines.get()

    internal fun pullEmittedForTest(): Int = pullLines.get()

    internal fun emitForTest(msg: String) = emit(msg, fullPullCap = true)

    internal fun beginPullForTest() {
        if (!enabled) return
        beginPull()
    }

    internal fun endPullForTest() {
        endPull()
    }

    internal fun onBatteryPropertyForTest(view: View) = onBatteryProperty(view)

    internal fun onBatteryBoundsForTest(view: View) = onBatteryBounds(view)

    internal fun sampleFrameForTest() = sampleFrame()

    internal fun registerRowForTest(role: String, container: View?, element: View?) =
        registerRow(role, container, element)

    internal fun batteryHostForTest(
        role: String,
        host: View,
        drawCalls: Int,
        lastDrawSize: IntArray?
    ) = batteryHost(role, host, drawCalls, lastDrawSize)

    internal fun setNanoClockForTest(clock: () -> Long) {
        nanoClock = clock
    }
}

/**
 * The real probe hook installer. Referenced lazily from [DuoProbe.apply]'s default factory, so a unit
 * test that supplies a fake installer never initialises Xposed. Every hook is undone on disable.
 */
private class XposedProbeHooks : DuoProbe.ProbeHookInstaller {

    private val IOS_RUNTIME = "io.github.kvmy666.duostatusbar.hook.v3.IosV3Runtime"
    private val IOS_VIEW_HIDER = "io.github.kvmy666.duostatusbar.hook.v3.IosV3ViewHider"

    private val unhooks = ArrayList<XC_MethodHook.Unhook>()
    private val missingLogged = HashSet<String>()

    override fun install(loader: ClassLoader): Int {
        unhooks.clear()
        missingLogged.clear()
        val specs = listOf(
            HookSpec("ios", IOS_RUNTIME, listOf("attachPass", "onPanelState")),
            HookSpec("ios", IOS_VIEW_HIDER, listOf("rowHideIsCurrent"))
        )
        for (spec in specs) {
            val cls = try {
                XposedHelpers.findClass(spec.className, loader)
            } catch (t: Throwable) {
                logMissingOnce("class:${spec.className}", t)
                continue
            }
            for (method in spec.methods) {
                try {
                    val hooked = XposedBridge.hookAllMethods(cls, method, entryCallback(spec.mode, method))
                    if (hooked.isEmpty()) {
                        logMissingOnce("method:${spec.className}#$method", null)
                    } else {
                        unhooks.addAll(hooked)
                    }
                } catch (t: Throwable) {
                    logMissingOnce("method:${spec.className}#$method", t)
                }
            }
        }
        installViewHooks()
        return unhooks.size
    }

    private fun installViewHooks() {
        for (method in listOf("setVisibility", "setAlpha", "setTranslationX", "setTranslationY")) {
            try {
                val hooked = XposedBridge.hookAllMethods(
                    View::class.java,
                    method,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            try {
                                (param.thisObject as? View)?.let { DuoProbe.onBatteryProperty(it) }
                            } catch (_: Throwable) {
                            }
                        }
                    }
                )
                if (hooked.isEmpty()) {
                    logMissingOnce("view:$method", null)
                } else {
                    unhooks.addAll(hooked)
                }
            } catch (t: Throwable) {
                logMissingOnce("view:$method", t)
            }
        }
    }

    private fun entryCallback(mode: String, label: String) = object : XC_MethodHook() {
        override fun afterHookedMethod(param: MethodHookParam) {
            try {
                DuoProbe.noteEntry(mode, label)
            } catch (_: Throwable) {
            }
        }
    }

    private fun logMissingOnce(key: String, cause: Throwable?) {
        if (!missingLogged.add(key)) return
        val detail = cause?.let { ": ${it.javaClass.simpleName}: ${it.message}" }.orEmpty()
        L.w("DuoProbe probe hook absent $key$detail")
    }

    override fun uninstall() {
        for (unhook in unhooks) {
            try {
                unhook.unhook()
            } catch (_: Throwable) {
            }
        }
        unhooks.clear()
    }

    private class HookSpec(val mode: String, val className: String, val methods: List<String>)
}
