package io.github.kvmy666.duostatusbar.hook.diag

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.view.Display
import android.view.View
import android.view.ViewGroup
import io.github.kvmy666.duostatusbar.hook.HideSlotFact
import io.github.kvmy666.duostatusbar.hook.ModuleSettings
import io.github.kvmy666.duostatusbar.hook.v3.IosV3HostGate
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Identity
import io.github.kvmy666.duostatusbar.hook.v3.IosV3SurfaceStatus
import java.util.WeakHashMap

/**
 * R41-B1: one facts record per status-bar surface, rendered as one stable line.
 *
 * The record is deliberately additive: it names the seat, the live visibility, the draw evidence and
 * the tint once, so a report can tell "attached but never drawn" from "drawn", and "hidden because the
 * shade is closed" from "never attached". Every field that could not be measured prints `unknown`;
 * no evaluator branch ever turns an unmeasured read into `0`, `false` or `ok`.
 */
internal data class SurfaceFact(
    val surface: String,
    val mode: String,
    val pid: Int,
    val host: String?,
    val seatW: Int?,
    val seatH: Int?,
    val shown: Boolean?,
    val goneAncestor: Boolean?,
    val drawsSinceScreenOn: Int?,
    val lastDrawAgeMs: Long?,
    val stockHidden: String,
    val tint: String,
    val shared: String,
    val enabled: Boolean = true,
    val showing: Boolean = true,
    val screenOff: Boolean = false,
    /** Measured host views: 0 when none was found, never a fabricated 1. iOS fills `hosts.size`. */
    val hostCount: Int = 0,
    /** Why a host could not be found, when the published status already knew (iOS). */
    val hostReason: String? = null
)

internal data class SurfaceVerdict(val verdict: String, val reason: String)

/** The `screen:` line facts, computed once per dump so the collector does not re-read the platform. */
internal data class ScreenState(
    val interactive: Boolean?,
    val keyguardLocked: Boolean?,
    val shadeShown: Boolean?,
    val qsShown: Boolean?,
    val displayOn: Boolean?,
    /**
     * ITEM 3: the independent aggregate panel-expansion fact from [ScreenFacts]. `null` is unmeasured.
     * Only the printed `shade=` token reads it; [shadeShown] stays the root fact for `showingFor`.
     */
    val shadeExpanded: Boolean? = null
)

/**
 * R41-B1: surface facts, pure evaluator/renderer plus the process-wide draw and screen-on store.
 *
 * The evaluator rules are ordered exactly as the design states, so a `GONE` ancestor outranks a small
 * seat and a missing host is `pending`, never a failure. The store holds only weak view references and
 * one process-lifetime screen-on receiver; nothing is written back to the views or the settings.
 */
internal object SurfaceFacts {

    const val MIN_SEAT_W = 15
    const val MIN_SEAT_H = 17

    private const val WALK_LIMIT = 600

    /**
     * Last draw timestamp per element view, keyed weakly so a torn-down bar is not retained. R41: a
     * preallocated per-view holder is mutated in place, so a per-frame draw never boxes a `Long`; the
     * holder is allocated only on a view's first draw.
     */
    private val drawTimes = WeakHashMap<View, DrawStamp>()

    /** One mutable draw stamp; the map value is reused and only its [atMs] changes. */
    internal class DrawStamp(@Volatile var atMs: Long)

    /** Cumulative real draw counts per `surface|hostToken`, mirrored from the row/registry evidence. */
    private val cumulative = HashMap<String, Int>()

    /** Cumulative counts captured at the last screen-on, so a post-on draw can be proven. */
    private val screenOnBaseline = HashMap<String, Int>()

    @Volatile
    private var frameArmRequested: Boolean = false

    @Volatile
    private var screenOnAt: Long = 0L

    @Volatile
    private var monitorRegistered: Boolean = false

    private val screenOnReceiver by lazy {
        object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != Intent.ACTION_SCREEN_ON) return
                noteScreenOn(restartFrameWindow = true)
            }
        }
    }

    // ---- draw / screen-on store ----------------------------------------------------------------

    /** Records that [view] really drew. Additive: never throws, never touches the view. */
    fun noteDraw(view: View) {
        // R42: the first real draw is the module's start signal. Arm the frame sampler there so a dump
        // taken seconds later carries a live window; the flag keeps the per-frame path lock-free.
        if (!frameArmRequested) {
            frameArmRequested = true
            FrameSampler.ensureArmed()
        }
        try {
            val now = SystemClock.elapsedRealtime()
            synchronized(drawTimes) {
                val stamp = drawTimes[view]
                if (stamp != null) {
                    stamp.atMs = now
                } else {
                    drawTimes[view] = DrawStamp(now)
                }
            }
        } catch (_: Throwable) {
        }
    }

    /** Test seam: the live holder for [view], so a test can prove it is reused instead of re-boxed. */
    internal fun drawStampForTest(view: View): DrawStamp? =
        synchronized(drawTimes) { drawTimes[view] }

    /** Registers the screen-on receiver once for the process; safe to call from every dump. */
    fun ensureMonitor(context: Context) {
        if (!monitorRegistered) {
            synchronized(this) {
                if (!monitorRegistered) {
                    monitorRegistered = true
                    try {
                        val app = context.applicationContext ?: context
                        app.registerReceiver(screenOnReceiver, IntentFilter(Intent.ACTION_SCREEN_ON))
                    } catch (_: Throwable) {
                    }
                }
            }
        }
        if (screenOnAt == 0L) noteScreenOn()
    }

    private fun noteScreenOn(restartFrameWindow: Boolean = false) {
        synchronized(this) {
            screenOnAt = SystemClock.elapsedRealtime()
            screenOnBaseline.clear()
            screenOnBaseline.putAll(cumulative)
        }
        // A real screen-on restarts the frame window; the first monitor registration only makes sure
        // an early-arm window exists, so a fresh completed window is not discarded by a dump.
        if (restartFrameWindow) FrameSampler.onScreenOn() else FrameSampler.ensureArmed()
    }

    /**
     * Records the cumulative draw count for [surface]/[host] and returns draws since screen-on.
     *
     * A key with no screen-on baseline was never observed before screen-on: it stores that count as
     * the baseline and returns `null` (unknown), so the whole historical count is never reported as
     * "fresh after screen-on" and an unmeasured delta is never fabricated as 0. Only a later increase
     * over the stored baseline is a positive delta. A count that goes backwards (a re-created host)
     * re-arms the baseline at the new value and returns 0, never a negative delta.
     */
    private fun drawDelta(surface: String, host: String, count: Int): Int? {
        val key = "$surface|$host"
        return synchronized(this) {
            cumulative[key] = count
            if (screenOnAt == 0L) {
                null
            } else {
                val base = screenOnBaseline[key]
                when {
                    // A key with no baseline was never observed before screen-on. Its historical count
                    // cannot prove a post-on draw, so it is unknown (never a fabricated 0).
                    base == null -> {
                        screenOnBaseline[key] = count
                        null
                    }
                    count < base -> {
                        screenOnBaseline[key] = count
                        0
                    }
                    else -> count - base
                }
            }
        }
    }

    /** Test seam: expose the delta contract without a live screen-on broadcast. */
    internal fun drawDeltaForTest(surface: String, host: String, count: Int): Int? =
        drawDelta(surface, host, count)

    /** Test seam: arm the screen-on epoch (as the receiver would) without a Context. */
    internal fun noteScreenOnForTest() = noteScreenOn()

    /**
     * R41: whether Duo's shade and QS share one host row in this process. False until the Duo runtime
     * measures a shared row and calls [noteDuoShadeQsShared]; when false the QS surface is measured
     * from its own `duo row:` and keeps `shared=none`, never borrowing the shade's host.
     */
    @Volatile
    private var duoShadeQsSharedFlag: Boolean = false

    /** Records whether the Duo shade and QS are one shared row (called by the Duo runtime). */
    fun noteDuoShadeQsShared(shared: Boolean) {
        duoShadeQsSharedFlag = shared
    }

    /** The current share marker; read by [collect] for the Duo QS surface. */
    internal fun duoShadeQsShared(): Boolean = duoShadeQsSharedFlag

    /** Test isolation: forget the store. The screen-on receiver stays registered for the process. */
    fun resetForTest() {
        synchronized(this) {
            drawTimes.clear()
            cumulative.clear()
            screenOnBaseline.clear()
            screenOnAt = 0L
            frameArmRequested = false
            duoShadeQsSharedFlag = false
        }
    }

    // ---- pure evaluator / renderer -------------------------------------------------------------

    /** Pure verdict in the documented order; unmeasured inputs become `unknown`, never `visible`. */
    fun evaluate(fact: SurfaceFact): SurfaceVerdict {
        if (fact.mode == "none") return SurfaceVerdict("absent", "module_off")
        if (!fact.enabled) return SurfaceVerdict("absent", "disabled")
        if (fact.goneAncestor == true) return SurfaceVerdict("attached_not_visible", "gone_ancestor")
        if (fact.host == null) {
            return SurfaceVerdict(
                "pending",
                fact.hostReason?.takeIf { it.isNotBlank() } ?: "not_attached"
            )
        }
        if (fact.seatW == null || fact.seatH == null) {
            return SurfaceVerdict("unknown", "seat_unmeasured")
        }
        if (fact.seatW < MIN_SEAT_W || fact.seatH < MIN_SEAT_H) {
            return SurfaceVerdict("attached_not_visible", "seat<min")
        }
        if (!fact.showing) {
            return SurfaceVerdict(
                "pending",
                if (fact.screenOff && fact.surface == "home") "screen_off" else "surface_hidden"
            )
        }
        if (fact.shown == false) return SurfaceVerdict("attached_not_visible", "not_shown")
        if (fact.shown == null) return SurfaceVerdict("unknown", "shown_unmeasured")
        if (fact.drawsSinceScreenOn == null) return SurfaceVerdict("unknown", "draws_unmeasured")
        if (fact.drawsSinceScreenOn <= 0) {
            return SurfaceVerdict("attached_not_visible", "no_draw_after_screen_on")
        }
        return SurfaceVerdict("visible", "none")
    }

    /** Pure one-line render; every unknown field is the literal token `unknown`. */
    fun render(fact: SurfaceFact, verdict: SurfaceVerdict): String {
        val host = fact.host ?: "unknown"
        val seat = if (fact.seatW != null && fact.seatH != null) {
            "${fact.seatW}x${fact.seatH}"
        } else {
            "unknown"
        }
        val shown = when (fact.shown) {
            true -> "true"
            false -> "false"
            null -> "unknown"
        }
        val gone = when (fact.goneAncestor) {
            true -> "true"
            false -> "false"
            null -> "unknown"
        }
        val draws = fact.drawsSinceScreenOn?.toString() ?: "unknown"
        val age = fact.lastDrawAgeMs?.toString() ?: "unknown"
        val shared = fact.shared.ifBlank { "none" }
        return "surface: surface=${fact.surface} mode=${fact.mode} pid=${fact.pid}" +
            " host=$host seat=$seat shown=$shown goneAncestor=$gone" +
            " drawsSinceScreenOn=$draws lastDrawAgeMs=$age stockHidden=${fact.stockHidden}" +
            " tint=${fact.tint} shared=$shared hosts=${fact.hostCount}" +
            " verdict=${verdict.verdict} reason=${verdict.reason}"
    }

    fun line(fact: SurfaceFact): String = render(fact, evaluate(fact))

    // ---- screen state --------------------------------------------------------------------------

    /** Reads the interactive/keyguard/display/root facts once; null is `unknown`, never a guess. */
    fun screenState(context: Context, surfaces: List<IosSurface>): ScreenState {
        val power = runCatching {
            context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        }.getOrNull()
        val keyguard = runCatching {
            context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        }.getOrNull()
        val display = runCatching {
            (context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)
                ?.getDisplay(Display.DEFAULT_DISPLAY)
        }.getOrNull()
        val interactive = runCatching { power?.isInteractive }.getOrNull()
        val locked = runCatching { keyguard?.isKeyguardLocked }.getOrNull()
        val displayOn = runCatching { display?.state == Display.STATE_ON }.getOrNull()
        val shade = surfaces.firstOrNull { it.name == "shade" }?.root
        val qs = surfaces.firstOrNull { it.name == "qs" }?.root
        val shadeShown = shade?.let { safeIsShown(it) }
        // A null QS root is only unknown when the shade state is unknown or open. When the shade is
        // explicitly closed, the QS cluster (which lives in the shade) is closed too: derive it from
        // the shade instead of leaving `unknown` where the showing rule would read `null != false`.
        val qsShown = when {
            qs != null -> safeIsShown(qs)
            shadeShown == false -> false
            else -> null
        }
        return ScreenState(
            interactive = interactive,
            keyguardLocked = locked,
            shadeShown = shadeShown,
            qsShown = qsShown,
            displayOn = displayOn,
            shadeExpanded = ScreenFacts.shadeExpanded
        )
    }

    /** The exact `screen:` line; every unread field prints `unknown`. */
    fun screenLine(state: ScreenState): String {
        val interactive = when (state.interactive) {
            true -> "yes"
            false -> "no"
            null -> "unknown"
        }
        val keyguard = when (state.keyguardLocked) {
            true -> "shown"
            false -> "hidden"
            null -> "unknown"
        }
        // ITEM 3: the independent panel-expansion fact wins. When it is unmeasured on the keyguard the
        // shade root is NOT expansion proof (u1210b/u1210c printed `keyguard=shown shade=open`), so the
        // token is `unknown` there instead of borrowing the root. Off the keyguard (hidden/unknown) the
        // old root-based behaviour is kept, and it stays the sole fact for `showingFor`/`collect`.
        val shade = when {
            state.shadeExpanded == true -> "open"
            state.shadeExpanded == false -> "closed"
            state.keyguardLocked == true -> "unknown"
            state.shadeShown == true -> "open"
            state.shadeShown == false -> "closed"
            else -> "unknown"
        }
        val qs = when (state.qsShown) {
            true -> "open"
            false -> "closed"
            null -> "unknown"
        }
        val display = when (state.displayOn) {
            true -> "on"
            false -> "off"
            null -> "unknown"
        }
        return "screen: interactive=$interactive keyguard=$keyguard shade=$shade qs=$qs" +
            " display=$display source=power+keyguard+roots"
    }

    // ---- collector -----------------------------------------------------------------------------

    private data class DuoRow(
        val surface: String,
        val host: String?,
        val seatW: Int?,
        val seatH: Int?,
        val draw: Int?,
        /** R41: the runtime's additive `lastDrawAgeMs=<n|unknown>` token, when it publishes one. */
        val lastDrawAgeMs: Long? = null
    )

    /**
     * Builds exactly four lines (home/keyguard/shade/qs) from the already-resolved surfaces. Never
     * throws: a failed measurement degrades to the `absent`/`pending` fallback, still four lines.
     */
    fun collect(
        context: Context,
        mode: String,
        surfaces: List<IosSurface>,
        settings: ModuleSettings?,
        hideFacts: List<HideSlotFact>,
        tintLines: List<String>,
        duoRows: List<String>,
        v3Status: Map<String, IosV3SurfaceStatus>,
        screen: ScreenState
    ): List<String> {
        try {
            ensureMonitor(context)
            val shadeEnabled = settings?.showInShade != false
            val qsEnabled = settings?.showInQs != false
            val rows = parseDuoRows(duoRows)
            val roots = rootsOf(surfaces)
            val screenOff = screen.interactive == false || screen.displayOn == false
            val out = ArrayList<String>(4)
            var shadeFact: SurfaceFact? = null
            for (name in listOf("home", "keyguard", "shade", "qs")) {
                val enabled = when (name) {
                    "shade" -> shadeEnabled
                    "qs" -> qsEnabled
                    else -> true
                }
                val fact = when (mode) {
                    "duo" -> duoFact(
                        name, mode, rows, roots, hideFacts, tintLines, screen, enabled, screenOff
                    )
                    "ios" -> iosFact(
                        name, mode, surfaces.firstOrNull { it.name == name }?.root,
                        v3Status[name], tintLines, screen, enabled, screenOff
                    )
                    else -> baseFact(name, mode, enabled, screen, screenOff)
                }
                if (name == "shade") shadeFact = fact
                // R41: only copy the shade facts onto QS when the runtime measured one shared row.
                // Otherwise QS is measured from its own `duo row:` and keeps `shared=none`, so a
                // distinct QS host is never reported as the shade's host.
                val emit = if (name == "qs" && mode == "duo" && shadeFact != null &&
                    duoShadeQsShared()
                ) {
                    val shade = shadeFact!!
                    shade.copy(
                        surface = "qs",
                        shared = "shade",
                        enabled = qsEnabled && shadeEnabled,
                        // The shared host belongs to the shade, but a closed QS panel is pending, not
                        // visible: never inherit the shade's `showing` state for the QS copy.
                        showing = showingFor("qs", screen),
                        hostReason = shade.hostReason
                    )
                } else {
                    fact
                }
                out += line(emit)
            }
            return out
        } catch (_: Throwable) {
            val screenOff = screen.interactive == false || screen.displayOn == false
            return listOf("home", "keyguard", "shade", "qs").map {
                line(baseFact(it, mode, true, screen, screenOff))
            }
        }
    }

    private fun baseFact(
        name: String,
        mode: String,
        enabled: Boolean,
        screen: ScreenState,
        screenOff: Boolean
    ): SurfaceFact = SurfaceFact(
        surface = name,
        mode = mode,
        pid = Process.myPid(),
        host = null,
        seatW = null,
        seatH = null,
        shown = null,
        goneAncestor = null,
        drawsSinceScreenOn = null,
        lastDrawAgeMs = null,
        stockHidden = "unknown",
        tint = "unknown",
        shared = "none",
        enabled = enabled,
        showing = showingFor(name, screen),
        screenOff = screenOff
    )

    private fun duoFact(
        name: String,
        mode: String,
        rows: Map<String, DuoRow>,
        roots: List<View>,
        hideFacts: List<HideSlotFact>,
        tintLines: List<String>,
        screen: ScreenState,
        enabled: Boolean,
        screenOff: Boolean
    ): SurfaceFact {
        val row = rows[name]
        val hostToken = row?.host
        val hostView = hostToken?.let { findViewByToken(roots, it) }
        val token = if (hostView != null) hostToken else null
        val draw = row?.draw
        val draws = if (draw != null && hostToken != null) {
            drawDelta(name, hostToken, draw)
        } else {
            null
        }
        // R41: the runtime's own last-draw age wins when it published one; fall back to the child
        // scan for an older runtime that does not emit `lastDrawAgeMs`.
        val age = row?.lastDrawAgeMs ?: hostView?.let { latestDrawUnder(it) }?.let {
            (SystemClock.elapsedRealtime() - it).coerceAtLeast(0)
        }
        return SurfaceFact(
            surface = name,
            mode = mode,
            pid = Process.myPid(),
            host = token,
            seatW = row?.seatW,
            seatH = row?.seatH,
            shown = hostView?.let { safeIsShown(it) },
            goneAncestor = hostView?.let { hasGoneAncestor(it) },
            drawsSinceScreenOn = draws,
            lastDrawAgeMs = age,
            stockHidden = stockHidden(name, hideFacts),
            tint = tint(name, tintLines),
            shared = "none",
            enabled = enabled,
            showing = showingFor(name, screen),
            screenOff = screenOff,
            // A Duo row has exactly one host only when that host view was actually found.
            hostCount = if (token != null) 1 else 0
        )
    }

    private fun iosFact(
        name: String,
        mode: String,
        root: View?,
        status: IosV3SurfaceStatus?,
        tintLines: List<String>,
        screen: ScreenState,
        enabled: Boolean,
        screenOff: Boolean
    ): SurfaceFact {
        // Only this surface's own root is searched. A missing named root must stay pending, never
        // borrow another surface's host (the home host used to answer for keyguard/shade/qs).
        val hosts = findIosHosts(root)
        val host = hosts.firstOrNull()
        if (host == null) {
            val reason = if (status?.attached == true) {
                status.reason.takeIf { it.isNotBlank() } ?: "host_unfound"
            } else {
                null
            }
            return baseFact(name, mode, enabled, screen, screenOff).copy(
                stockHidden = iosStockHidden(status),
                tint = tint(name, tintLines),
                hostReason = reason,
                hostCount = hosts.size
            )
        }
        val spec = runCatching { IosV3HostGate.spec(host) }.getOrNull()
        val token = HostFacts.viewToken(host)
        val drawCalls = runCatching { IosV3HostGate.drawCalls(host) }.getOrDefault(0)
        // R41: the host's own draw stamp is the exact per-host evidence.
        val evidence = runCatching { IosV3HostGate.drawEvidence(host) }.getOrNull()
        val last = spec?.renderer?.let { renderer ->
            synchronized(drawTimes) { drawTimes[renderer]?.atMs }
        }
        // The registry's own host stamp and the renderer stamp are both real draws. Whichever is newer
        // proves the draw; a stale/hostile clock can only make it older, never invent a later one.
        val evidenceAt = evidence?.lastDrawElapsedMs?.takeIf { it > 0L }
        val lastDrawAt = when {
            evidenceAt != null && (last == null || evidenceAt >= last) -> evidenceAt
            else -> last
        }
        val freshStamp = lastDrawAt != null && screenOnAt > 0L && lastDrawAt >= screenOnAt
        val delta = drawDelta(name, token, drawCalls)
        // A real draw after screen-on is at least one draw, even when the count baseline is missing or
        // was re-armed. This is the truthful rescue for a host-mode draw that never hits onDraw.
        val draws = if (freshStamp) maxOf(delta ?: 0, 1) else delta
        val now = SystemClock.elapsedRealtime()
        // The host stamp is preferred; the renderer stamp and a child scan remain the fallbacks for a
        // host that has not drawn through the gate yet. `drawCalls` semantics are unchanged.
        var age: Long? = evidenceAt?.let { (now - it).coerceAtLeast(0) }
        if (age == null) {
            age = last?.let { (now - it).coerceAtLeast(0) }
        }
        if (age == null) {
            age = latestDrawUnder(host)?.let { (now - it).coerceAtLeast(0) }
        }
        return SurfaceFact(
            surface = name,
            mode = mode,
            pid = Process.myPid(),
            host = token,
            seatW = spec?.width,
            seatH = spec?.height,
            shown = safeIsShown(host),
            goneAncestor = hasGoneAncestor(host),
            drawsSinceScreenOn = draws,
            lastDrawAgeMs = age,
            stockHidden = iosStockHidden(status),
            tint = tint(name, tintLines),
            shared = "none",
            enabled = enabled,
            showing = showingFor(name, screen),
            screenOff = screenOff,
            hostCount = hosts.size
        )
    }

    /**
     * iOS stock-hidden evidence from the published v3 status. A visible hide route proves the stock
     * piece was routed away (`yes`, or `partial` when a named hide failure also exists); any published
     * route or a settled proof without a visible route is `no`; an unmeasured status stays `unknown`.
     */
    private fun iosStockHidden(status: IosV3SurfaceStatus?): String {
        if (status == null) return "unknown"
        if (status.reason == "vendor_fight" ||
            status.hideFailures.any { it.contains("vendor_fight") } ||
            status.proof.contains("vendor_fight")
        ) {
            return "vendor_fight"
        }
        val visibleRoutes = setOf("view", "compose", "ignored_slots", "hold", "blacklist", "host")
        val anyVisible = status.hideRoutes.values.any { it in visibleRoutes }
        if (anyVisible) {
            return if (status.hideFailures.isNotEmpty()) "partial" else "yes"
        }
        val settled = status.hideRoutes.isNotEmpty() || status.proof != "unavailable"
        return if (settled) "no" else "unknown"
    }

    /** Test seam: the iOS stock-hidden contract, without a live v3 status publication. */
    internal fun iosStockHiddenForTest(status: IosV3SurfaceStatus?): String = iosStockHidden(status)

    /** Test seam: the Duo stock-hidden contract, without a live hide-fact publication. */
    internal fun stockHiddenForTest(name: String, hideFacts: List<HideSlotFact>): String =
        stockHidden(name, hideFacts)

    // ---- parsing / walking ---------------------------------------------------------------------

    private fun parseDuoRows(lines: List<String>): Map<String, DuoRow> {
        val grouped = HashMap<String, MutableList<DuoRow>>()
        for (line in lines) {
            if (!line.contains("duo row:")) continue
            val surface = token(line, "surface") ?: continue
            val seat = sizeOf(token(line, "seat"))
            val row = DuoRow(
                surface = surface,
                host = token(line, "host"),
                seatW = seat?.first,
                seatH = seat?.second,
                draw = token(line, "draw")?.toIntOrNull(),
                lastDrawAgeMs = token(line, "lastDrawAgeMs")?.toLongOrNull()
            )
            grouped.getOrPut(surface) { ArrayList() }.add(row)
        }
        val out = HashMap<String, DuoRow>()
        for ((surface, rows) in grouped) out[surface] = chooseRow(rows)
        return out
    }

    /** Prefer a row that already drew, then the larger seat; a 0-draw fallback is still the row. */
    private fun chooseRow(rows: List<DuoRow>): DuoRow {
        val drawn = rows.filter { (it.draw ?: 0) > 0 }
        val pool = if (drawn.isNotEmpty()) drawn else rows
        return pool.maxByOrNull { (it.seatW ?: 0).toLong() * (it.seatH ?: 0) } ?: rows.first()
    }

    private fun token(line: String, name: String): String? =
        runCatching {
            Regex("""\b${Regex.escape(name)}=([^\s]+)""").find(line)?.groupValues?.getOrNull(1)
        }.getOrNull()

    private fun sizeOf(value: String?): Pair<Int, Int>? {
        if (value == null) return null
        val parts = value.split('x')
        if (parts.size != 2) return null
        val w = parts[0].toIntOrNull() ?: return null
        val h = parts[1].toIntOrNull() ?: return null
        return w to h
    }

    private fun tint(name: String, tintLines: List<String>): String {
        val line = tintLines.firstOrNull {
            Regex("""\bsurface=${Regex.escape(name)}(?:\s|$)""").containsMatchIn(it)
        } ?: return "unknown"
        val color = token(line, "color")
        val commit = token(line, "commit")
        val effective = when {
            color == "BLACK" || color == "WHITE" -> color
            commit == "BLACK" || commit == "WHITE" -> commit
            else -> null
        }
        if (effective != null) return effective
        return if (color == "none" || commit == "none") "none" else "unknown"
    }

    private fun stockHidden(name: String, hideFacts: List<HideSlotFact>): String {
        val facts = hideFacts.filter { fact ->
            fact.surface == name || (name == "header" && fact.surface == "shade")
        }
        if (facts.isEmpty()) return "unknown"
        if (facts.any { it.culprit == "vendor_fight" }) return "vendor_fight"
        val applied = facts.count { it.applied }
        return when {
            applied == facts.size -> "yes"
            applied == 0 -> "no"
            else -> "partial"
        }
    }

    private fun showingFor(name: String, screen: ScreenState): Boolean {
        val off = screen.interactive == false || screen.displayOn == false
        if (off) return false
        return when (name) {
            "home" -> screen.keyguardLocked != true
            "keyguard" -> screen.keyguardLocked != false
            "shade" -> screen.shadeShown != false
            // `null` is not "showing": only an explicit QS `true`, or an open shade when QS is
            // unmeasured, keeps the surface alive. A QS root absent beside a closed shade is hidden.
            "qs" -> when (screen.qsShown) {
                true -> true
                false -> false
                null -> screen.shadeShown != false
            }
            else -> true
        }
    }

    private fun rootsOf(surfaces: List<IosSurface>): List<View> {
        val roots = ArrayList<View>(surfaces.size)
        for (surface in surfaces) {
            val root = surface.root ?: continue
            if (roots.none { it === root }) roots.add(root)
        }
        return roots
    }

    private fun findViewByToken(roots: List<View>, token: String): View? {
        for (root in roots) {
            val found = walk(root) { view ->
                HostFacts.viewToken(view) == token ||
                    runCatching { IosV3Identity.of(view) == token }.getOrDefault(false)
            }
            if (found != null) return found
        }
        return null
    }

    /** Hosts registered under exactly [root]; a null root has no host (never another surface's). */
    private fun findIosHosts(root: View?): List<View> {
        if (root == null) return emptyList()
        val hosts = ArrayList<View>(1)
        walkAll(root) { view ->
            if (runCatching { IosV3HostGate.isHost(view) }.getOrDefault(false)) {
                if (hosts.none { it === view }) hosts.add(view)
            }
        }
        return hosts
    }

    private fun latestDrawUnder(root: View): Long? {
        var latest: Long? = null
        val stack = ArrayList<View>()
        stack.add(root)
        var budget = WALK_LIMIT
        while (stack.isNotEmpty() && budget-- > 0) {
            val view = stack.removeAt(stack.size - 1)
            val time = synchronized(drawTimes) { drawTimes[view]?.atMs }
            if (time != null && (latest == null || time > latest!!)) latest = time
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) stack.add(view.getChildAt(i))
            }
        }
        return latest
    }

    private fun walk(root: View, match: (View) -> Boolean): View? {
        var budget = WALK_LIMIT
        val stack = ArrayList<View>()
        stack.add(root)
        while (stack.isNotEmpty() && budget-- > 0) {
            val view = stack.removeAt(stack.size - 1)
            if (match(view)) return view
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) stack.add(view.getChildAt(i))
            }
        }
        return null
    }

    private fun walkAll(root: View, visit: (View) -> Unit) {
        var budget = WALK_LIMIT
        val stack = ArrayList<View>()
        stack.add(root)
        while (stack.isNotEmpty() && budget-- > 0) {
            val view = stack.removeAt(stack.size - 1)
            visit(view)
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) stack.add(view.getChildAt(i))
            }
        }
    }

    private fun safeIsShown(view: View): Boolean? =
        runCatching { view.isShown }.getOrNull()

    private fun hasGoneAncestor(view: View): Boolean? = runCatching {
        var parent = view.parent
        var gone = false
        while (parent is View) {
            if (parent.visibility == View.GONE) {
                gone = true
                break
            }
            parent = parent.parent
        }
        gone
    }.getOrNull()

}
