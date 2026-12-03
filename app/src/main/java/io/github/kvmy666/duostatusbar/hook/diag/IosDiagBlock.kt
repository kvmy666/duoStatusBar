package io.github.kvmy666.duostatusbar.hook.diag

import android.content.Context
import android.graphics.Rect
import android.view.View
import io.github.kvmy666.duostatusbar.BuildConfig
import io.github.kvmy666.duostatusbar.ProcessIdentity
import io.github.kvmy666.duostatusbar.hook.CellReader
import io.github.kvmy666.duostatusbar.hook.DuoGuard
import io.github.kvmy666.duostatusbar.hook.HideSlotFact
import io.github.kvmy666.duostatusbar.hook.IosBatteryV2
import io.github.kvmy666.duostatusbar.hook.IosResourceEngine
import io.github.kvmy666.duostatusbar.hook.ModuleSettings
import io.github.kvmy666.duostatusbar.hook.SignalMapping
import io.github.kvmy666.duostatusbar.hook.SystemReaders
import io.github.kvmy666.duostatusbar.hook.WifiReader
import io.github.kvmy666.duostatusbar.hook.readStickyBattery
import io.github.kvmy666.duostatusbar.hook.rom.CapabilityTable
import io.github.kvmy666.duostatusbar.hook.rom.RomAdapter
import io.github.kvmy666.duostatusbar.hook.surface.SurfaceSnapshot
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Status
import io.github.kvmy666.duostatusbar.hook.v3.IosV3SurfaceStatus
import java.lang.ref.WeakReference

/** The live hide-proof facts for [view], or null when any property read throws (unreadable). */
internal fun iosHideFacts(view: View): IosHideFacts? = try {
    IosHideFacts(
        attached = view.isAttachedToWindow,
        visibility = view.visibility,
        alpha = view.alpha,
        width = view.width,
        height = view.height,
        isShown = view.isShown,
        globalVisible = view.getGlobalVisibleRect(Rect())
    )
} catch (_: Throwable) {
    null
}

/** The stable per-slot key the hide and blacklist evidence use inside one process. */
internal fun iosSlotKey(fact: IosSlotFact): String = "${fact.surface}:${fact.slot}#${fact.occ}"

/**
 * The R26 logging-upgrade assembler: the five-surface generation store, the readers/module line
 * builders and the state-line record keys (logging-upgrade.md §2-§3, R26-REV D4/D5/D7/D14). The
 * state-bearing lines are refreshed with [IosDiag.note] on every dump, so a report taken while a surface
 * is open carries that surface's current tint/hide/state instead of its first observation.
 *
 * Read-only by construction: the slot inventory is the same bounded walk as `StockIconKey`, the tint
 * snapshot only reads [BarTint]'s weak map, and the hide proof only reads view state. A surface that
 * is re-inflated gets a new generation and a fresh scan; the old scan is dropped from [IosDiagState]
 * so a detached view is not retained (D14). Nothing is written to settings, no layout is requested
 * and no line is emitted on a healthy OxygenOS dump, because [enabled] is false before any read.
 */
internal object IosDiagBlock {

    private val ORDER = listOf("home", "keyguard", "shade", "header", "qs")

    /** The surfaces the v3 verdict reports; the v3 status map uses the same names. */
    private val V3_SURFACES = listOf("home", "keyguard", "shade", "qs")

    /** The v3 surfaces whose block must be attached for the route to be proven. */
    private val V3_REQUIRED_SURFACES = listOf("home", "keyguard", "shade")

    /**
     * Hide routes that prove the stock piece was replaced rather than left as stock. R30 adds the
     * container ignore list (`ignored_slots`) and the visible 0x0 battery hold; without them a correctly
     * hidden v3 bar reported `stock_unreadable`.
     */
    private val V3_VISIBLE_ROUTES =
        setOf("view", "compose", "ignored_slots", "hold", "blacklist")

    /** One surface's generation state; the weak root reference is why a bar tree is never leaked. */
    private class SurfaceEntry {
        var rootRef: WeakReference<View>? = null
        var generation: Int = 0
        var attached: Boolean = false
    }

    private data class ScanResult(val generation: Int, val scan: IosScan?)

    /** The readers fact plus the API tokens the `ios state` lines compare against stock. */
    private data class ReaderData(
        val fact: IosReadersFact,
        val wifiApi: String?,
        val cellApi: String?,
        val batteryApi: String?,
        val labelApi: String?
    )

    private val lock = Any()
    private val entries = HashMap<String, SurfaceEntry>()

    @Volatile
    private var lastReaders: IosReadersFact? = null

    /**
     * The last real tint observed for each surface in this process. The reflection over [BarTint] runs
     * on every dump, so an open surface reports its current colour; the verdict reads this store, and a
     * `none` placeholder never overwrites a real fact.
     */
    private val lastTints = HashMap<String, IosTintFact>()

    // ---- gate / surfaces ------------------------------------------------------------------------

    fun enabled(context: Context, settings: ModuleSettings?, rom: RomAdapter): Boolean = try {
        IosDiagGate.enabled(
            rom.id,
            settings?.iosMode == true,
            settings?.hideOtherIcons == true,
            settings?.hiddenStockIcons.orEmpty(),
            settings?.hideExtras == true
        )
    } catch (_: Throwable) {
        false
    }

    fun surfaces(
        context: Context,
        home: View?,
        extras: List<Pair<String, View?>>,
        rom: RomAdapter,
        /** R27: the hook's directly adopted keyguard root, preferred over the structural fallback. */
        directKeyguard: View? = null
    ): List<IosSurface> = try {
        IosSurfaceRoots.resolve(context, home, extras, rom, directKeyguard)
    } catch (_: Throwable) {
        ordered(emptyList())
    }

    // ---- readers section ------------------------------------------------------------------------

    fun readersLines(
        context: Context,
        settings: ModuleSettings?,
        surfaces: List<IosSurface>,
        rom: RomAdapter
    ): List<String> = try {
        if (!enabled(context, settings, rom)) {
            emptyList()
        } else {
            val ordered = ordered(surfaces)
            val scans = ArrayList<IosScan>(ordered.size)
            val stocks = ArrayList<IosStockFact>(8)
            for (surface in ordered) {
                val result = ensureScan(surface)
                val scan = result.scan ?: continue
                scans.add(scan)
                recordInventory(scan, result.generation)
                for (stock in safeStockFacts(context, scan)) {
                    IosDiag.note(stockKey(stock), IosDiagFormat.stock(stock))
                    stocks.add(stock)
                }
            }
            val data = readerData(context, settings, scans, stocks)
            lastReaders = data.fact
            IosDiag.note("r:readers", IosDiagFormat.readers(data.fact))
            recordStates(scans, data, stocks)
            storedReaders()
        }
    } catch (_: Throwable) {
        storedReaders()
    }

    // ---- module section -------------------------------------------------------------------------

    fun moduleLines(
        context: Context,
        settings: ModuleSettings?,
        surfaces: List<IosSurface>,
        rom: RomAdapter,
        /** R27: the hider's recorded applied/reasserts/culprit facts (empty keeps the inference). */
        hideFacts: List<HideSlotFact> = emptyList(),
        /** R27: the hook-owned surface registry snapshot (`owner=hook`). */
        hookSurfaces: List<SurfaceSnapshot> = emptyList(),
        /** R27: the host-owned surface registry snapshot (`owner=host`). */
        hostSurfaces: List<SurfaceSnapshot> = emptyList()
    ): List<String> = try {
        if (!enabled(context, settings, rom)) {
            emptyList()
        } else {
            val ordered = ordered(surfaces)
            val surfaceFacts = IosSurfaceRoots.facts(ordered)
            val scans = ArrayList<IosScan>(ordered.size)
            for (surface in ordered) {
                val result = ensureScan(surface)
                result.scan?.let { scans.add(it) }
            }

            // §3.1: one root line per attached surface, updated in place so the current root/class is
            // reported (a surface that is adopted later is not frozen as `missing`).
            for (fact in surfaceFacts) {
                if (!fact.attached) continue
                IosDiag.note(
                    "m:root:${fact.name}",
                    IosDiagFormat.surfaceRoot(fact.name, true, fact.rootClass)
                )
            }
            IosDiag.note("m:roots", IosDiagFormat.surfaceRoots(surfaceFacts))

            // §3.10a: the registry snapshot, one line per owner/surface, updated each dump so the
            // current generation/live/element is reported. The hook and the host each own a registry;
            // both use distinct keys so neither hides the other.
            recordRegistries("hook", hookSurfaces)
            recordRegistries("host", hostSurfaces)

            // §3.12: one compose line per host.
            for (scan in scans) {
                for (compose in scan.compose) {
                    IosDiag.record(
                        "m:compose:${compose.surface}:${compose.host}",
                        IosDiagFormat.compose(compose)
                    )
                }
            }

            // §3.5/§3.6: one hide-request decision per slot, shared with the blacklist proof.
            val requested = HashMap<String, Boolean>(32)
            for (scan in scans) {
                for (slot in scan.slots) {
                    requested[iosSlotKey(slot.fact)] = hideRequestedFor(slot.fact, settings)
                }
            }
            val blacklistRead = IosBlacklistDiag.read(context)
            val honor = IosBlacklistDiag.honored(blacklistRead, scans) { key ->
                requested[key] == true
            }
            val blacklistFact = blacklistRead.copy(honored = honor)
            IosDiag.record("m:blacklist", IosDiagFormat.blacklist(blacklistFact))
            val blacklistField = when {
                !blacklistFact.readable -> "unknown"
                blacklistFact.keys.isNotEmpty() -> "present"
                else -> "absent"
            }

            val recordedHides = indexHideFacts(hideFacts)
            val perSurfaceCore = HashMap<String, MutableList<String>>()
            val coreStates = ArrayList<String>()
            for (scan in scans) {
                for (slot in scan.slots) {
                    val wantsHide = requested[iosSlotKey(slot.fact)] == true
                    // The live proof is the authority for state; a recorded hide can never override it.
                    val state = hideState(slot, wantsHide)
                    if (isCore(slot.fact.role)) {
                        perSurfaceCore.getOrPut(scan.surface) { ArrayList() }.add(state)
                        coreStates.add(state)
                    }
                    val blacklistPresent = blacklistContains(blacklistFact, slot.fact.role)
                    val recorded = recordedHideFor(recordedHides, slot.fact)
                    // The route is the recorded hide fact only: a request or a blacklist entry that no
                    // hider applied is not a route this process took. A hide fact present without a
                    // request is still the view route (the ownership hide), never `none`.
                    val route = if (recorded != null) {
                        recordedRoute(recorded, blacklistPresent)
                    } else {
                        "none"
                    }
                    // `vendor_reshown` needs both the DRAWN proof and a recorded applied hide; a
                    // recorded non-applied fact is not a vendor re-show and keeps `reason=none`.
                    val reason = when {
                        state != "failed" -> "none"
                        recorded != null -> if (recorded.applied) "vendor_reshown" else "none"
                        else -> "vendor_reshown"
                    }
                    val hideFact = IosHideFact(
                        surface = scan.surface,
                        slot = slot.fact.slot,
                        occ = slot.fact.occ,
                        route = route,
                        state = state,
                        reason = reason,
                        culprit = recorded?.culprit?.takeIf { it.isNotBlank() } ?: "none",
                        reasserts = recorded?.reasserts ?: 0,
                        blacklist = blacklistField,
                        honored = if (blacklistContains(blacklistFact, slot.fact.role)) {
                            honor
                        } else {
                            "unknown"
                        }
                    )
                    IosDiag.note(
                        "m:hide:${scan.surface}:${slot.fact.slot}:${slot.fact.occ}",
                        IosDiagFormat.hide(hideFact)
                    )
                    if (state == "failed") {
                        // With a recorded fact the culprit is the view the vendor re-showed; the slot's
                        // own view is only the inference when no fact exists.
                        val culprit = recorded?.culprit?.takeIf { it.isNotBlank() }
                            ?: if (recorded == null) culpritOf(slot.view) else "none"
                        IosDiag.record(
                            "m:failed:${scan.surface}:${slot.fact.slot}",
                            IosDiagFormat.hideFailed(scan.surface, slot.fact.slot, reason, culprit)
                        )
                    }
                }
            }

            // §3.7: a tint fact is computed for every surface on every dump. A real seed/callback fact
            // updates the line in place (a later colour change follows), and the `none` placeholder is
            // recorded once but never overwrites a real fact when a surface is momentarily unreadable.
            val freshTints = IosTintSnapshot.lines(ordered)
            for (tint in freshTints) {
                val key = "m:tint:${tint.surface}"
                if (tint.color != "none") {
                    IosDiag.note(key, IosDiagFormat.tint(tint))
                    synchronized(lock) { lastTints[tint.surface] = tint }
                } else if (!IosDiag.has(key)) {
                    IosDiag.note(key, IosDiagFormat.tint(tint))
                }
            }
            val tints = synchronized(lock) { ordered.mapNotNull { lastTints[it.name] } }

            // §3.10: one surface line per surface, updated so `attached`/`hide` are current.
            for (fact in surfaceFacts) {
                val hide = aggregate(perSurfaceCore[fact.name].orEmpty())
                val reason = when {
                    !fact.attached -> "surface_not_attached"
                    !CapabilityTable.legacyGate(rom.id, "engine") -> "unsupported_family"
                    else -> "none"
                }
                IosDiag.note(
                    "m:surface:${fact.name}",
                    IosDiagFormat.surface(
                        IosSurfaceLineFact(
                            surface = fact.name,
                            root = fact.rootClass,
                            attached = fact.attached,
                            row = false,
                            hide = hide,
                            reason = reason
                        )
                    )
                )
            }

            val verdict = buildVerdict(
                context = context,
                settings = settings,
                rom = rom,
                ordered = ordered,
                surfaceFacts = surfaceFacts,
                scans = scans,
                tints = tints,
                hideAggregate = aggregate(coreStates),
                perSurfaceCore = perSurfaceCore
            )

            // The verdict is the current report's summary (reason/hide/doubled move with the dump); the
            // epoch is the one immutable per-process line, so it is recorded once and re-emitted stable.
            IosDiag.note("m:verdict", verdict, IosDiag.MAX_VERDICT)
            IosDiag.record("m:epoch", epochLine(context))

            val out = ArrayList<String>()
            out.addAll(IosDiag.snapshot("m:root:"))
            out.addAll(IosDiag.snapshot("m:roots"))
            out.addAll(IosDiag.snapshot("m:registry:"))
            out.addAll(IosDiag.snapshot("m:compose:"))
            out.addAll(IosDiag.snapshot("m:blacklist"))
            out.addAll(IosDiag.snapshot("m:hide:"))
            out.addAll(IosDiag.snapshot("m:failed:"))
            out.addAll(IosDiag.snapshot("m:tint:"))
            out.addAll(IosDiag.snapshot("m:surface:"))
            // One gated epoch line, immediately before the verdict: the same session the counters use.
            out.addAll(IosDiag.snapshot("m:epoch"))
            out.addAll(IosDiag.snapshot("m:verdict"))
            out
        }
    } catch (_: Throwable) {
        storedModule()
    }

    /** Test seam: publish the readers fact the verdict should consume, without a live device read. */
    internal fun setReadersForTest(fact: IosReadersFact) {
        lastReaders = fact
    }

    fun resetForTest() {
        try {
            IosDiag.resetForTest()
            IosDiagState.resetForTest()
            synchronized(lock) {
                entries.clear()
                lastTints.clear()
            }
            lastReaders = null
        } catch (_: Throwable) {
            // A test reset that cannot clear must still not throw.
        }
    }

    // ---- generation store (D14) -----------------------------------------------------------------

    private fun ensureScan(surface: IosSurface): ScanResult = synchronized(lock) {
        val name = surface.name
        val root = surface.root
        val entry = entries.getOrPut(name) { SurfaceEntry() }
        if (root == null) {
            // No surface means nothing was measured this pass: hand back no scan so the live hide and
            // verdict builders cannot reuse the previous tree (D14). The recorded snapshot lines still
            // re-emit through storedReaders/storedModule, so a missing surface stays honestly unmeasured.
            entry.attached = false
            return@synchronized ScanResult(entry.generation, null)
        }
        val previous = entry.rootRef?.get()
        val attachedNow = try {
            root.isAttachedToWindow
        } catch (_: Throwable) {
            false
        }
        // A new root identity, or a re-attach after a detach, is a new generation (D14).
        val changed = previous !== root || (attachedNow && !entry.attached)
        if (changed) {
            entry.rootRef = WeakReference(root)
            entry.generation += 1
            // Drop the old scan so its views (and the tree behind them) are not retained.
            IosDiagState.remove(name)
        }
        entry.attached = attachedNow
        // R27-A2: re-scan on every dump so the inventory's vis/box reflect the live tree (the airplane
        // proof reads `vis=8` after a hide). The generation only keys the line; it is not a scan cache.
        val scan = IosSlotInventory.scan(name, root)
        IosDiagState.put(scan)
        ScanResult(entry.generation, scan)
    }

    // ---- inventory / stock / readers -----------------------------------------------------------

    private fun recordInventory(scan: IosScan, generation: Int) {
        var shown = 0
        var trunc = scan.truncated
        for (slot in scan.slots) {
            if (shown >= IosDiag.MAX_SLOTS_PER_SURFACE ||
                IosDiag.count("r:inv:") >= IosDiag.MAX_TOTAL_SLOTS) {
                trunc = true
                break
            }
            val key = "r:inv:${scan.surface}:$generation:${slot.fact.slot}:${slot.fact.occ}"
            if (IosDiag.note(key, IosDiagFormat.slotInventory(slot.fact)) || IosDiag.has(key)) {
                shown++
            }
        }
        IosDiag.note(
            "r:sum:${scan.surface}:$generation",
            IosDiagFormat.slotSummary(scan.surface, scan.total, shown, trunc)
        )
    }

    private fun stockKey(fact: IosStockFact): String =
        "r:stock:${fact.surface}:${fact.slot}:${fact.occ}"

    private fun safeStockFacts(context: Context, scan: IosScan): List<IosStockFact> = try {
        IosStockState.facts(context, scan)
    } catch (_: Throwable) {
        emptyList()
    }

    private fun readerData(
        context: Context,
        settings: ModuleSettings?,
        scans: List<IosScan>,
        stocks: List<IosStockFact>
    ): ReaderData {
        val wifi = try {
            WifiReader.sample(context, 0, false, false, false)
        } catch (_: Throwable) {
            null
        }
        val cells = try {
            CellReader.read(context, SystemReaders.isAirplaneOn(context))
        } catch (_: Throwable) {
            null
        }
        val battery = try {
            readStickyBattery(context)
        } catch (_: Throwable) {
            null
        }
        val generation = try {
            CellReader.lastGenerationDetail()?.gen
        } catch (_: Throwable) {
            null
        }
        val stockLabel = stocks.firstOrNull { it.label != "none" }?.label
        val wifiState = when (wifi?.source) {
            "active", "connectionInfo" -> "live"
            "stale" -> "stale"
            else -> "none"
        }
        val cellState = when {
            cells == null || cells.samples.isEmpty() -> "none"
            cells.samples.any { it.src == SignalMapping.SRC_UNAVAILABLE } -> "partial"
            else -> "live"
        }
        val batteryState = if (battery != null) "live" else "none"
        val labelState = when {
            stockLabel != null -> "stock"
            !generation.isNullOrBlank() -> "api"
            else -> "none"
        }
        val fact = IosReadersFact(
            wifi = wifiState,
            cell = cellState,
            battery = batteryState,
            label = labelState,
            subs = cells?.samples?.size ?: 0
        )
        val wifiApi = if (wifi != null && wifi.source != "off") wifi.dots.toString() else null
        val cellApi = if (cells != null && cells.samples.isNotEmpty()) {
            val choice = settings?.simChoice ?: "auto"
            try {
                SignalMapping.selectCell(
                    choice,
                    cells.samples,
                    cells.defaultDots,
                    cells.defaultSub,
                    cells.defaultSrc
                ).dots.toString()
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }
        return ReaderData(
            fact = fact,
            wifiApi = wifiApi,
            cellApi = cellApi,
            batteryApi = battery?.level?.toString(),
            labelApi = generation?.takeIf { it.isNotBlank() }
        )
    }

    private fun recordStates(scans: List<IosScan>, data: ReaderData, stocks: List<IosStockFact>) {
        val wifiStock = firstScanned(scans, "wifi")?.let { barsOf(it.view) }
        recordState("wifi", data.wifiApi, wifiStock, numeric = true)

        val mobileStock = firstScanned(scans, "mobile")?.let { barsOf(it.view) }
        recordState("cell", data.cellApi, mobileStock, numeric = true)

        val labelStock = stocks.firstOrNull { it.label != "none" }?.label
        recordState("label", data.labelApi, labelStock, numeric = false)

        val batteryStock = stocks.firstOrNull { it.slot.equals("battery", ignoreCase = true) }
            ?: stocks.firstOrNull { it.drawable.contains("Battery") }
        val batteryValue = batteryStock?.level?.takeIf { it != "-" }
            ?: firstScanned(scans, "battery")?.let { levelOf(it.view) }
        recordState("battery", data.batteryApi, batteryValue, numeric = true)
    }

    private fun recordState(piece: String, api: String?, stock: String?, numeric: Boolean) {
        val source = when {
            api != null && stock != null -> "both"
            api != null -> "api"
            stock != null -> "stock"
            else -> "none"
        }
        if (source == "none") return
        val disagree = api != null && stock != null && !sameValue(piece, api, stock)
        val chosen = if (numeric) {
            if (api != null) "api" else "none"
        } else {
            when {
                stock != null -> "stock"
                api != null -> "api"
                else -> "none"
            }
        }
        val reason = when {
            api == null || stock == null -> "none"
            disagree -> "vendor_override"
            else -> "agree"
        }
        IosDiag.note(
            "r:state:$piece",
            IosDiagFormat.state(
                IosStateFact(
                    piece = piece,
                    source = source,
                    api = api ?: "none",
                    stock = stock ?: "none",
                    chosen = chosen,
                    disagree = disagree,
                    reason = reason
                )
            )
        )
    }

    private fun sameValue(piece: String, api: String, stock: String): Boolean =
        if (piece == "label") {
            IosSanitize.label(api) == IosSanitize.label(stock)
        } else {
            api == stock
        }

    private fun firstScanned(scans: List<IosScan>, role: String): IosScannedSlot? =
        scans.firstNotNullOfOrNull { scan -> scan.slots.firstOrNull { it.fact.role == role } }

    private fun barsOf(view: View): String? = try {
        val raw = view.contentDescription
        IosStockState.parseBars(raw).third.takeIf { it != "-" }
    } catch (_: Throwable) {
        null
    }

    private fun levelOf(view: View): String? = try {
        val raw = view.contentDescription
        IosStockState.parseBars(raw).first.takeIf { it != "-" }
    } catch (_: Throwable) {
        null
    }

    // ---- hide -----------------------------------------------------------------------------------

    internal fun hideRequestedFor(fact: IosSlotFact, settings: ModuleSettings?): Boolean {
        val settingsHide = settings?.hideOtherIcons == true ||
            matchesHidden(settings?.hiddenStockIcons, fact)
        // v2 replaces the core icons in place and never view-hides them, so only a non-core role the
        // settings ask for counts. Duo hides the replaced core kinds itself, so they always count there.
        return if (settings?.iosMode == true) {
            !isCore(fact.role) && settingsHide
        } else {
            isCore(fact.role) || settingsHide
        }
    }

    private fun matchesHidden(csv: String?, fact: IosSlotFact): Boolean {
        if (csv.isNullOrBlank()) return false
        val wanted = setOf(fact.slot.lowercase(), fact.role.lowercase())
        return csv.split(',')
            .asSequence()
            .map { it.trim().lowercase() }
            .any { it.isNotEmpty() && it in wanted }
    }

    private fun hideState(
        slot: IosScannedSlot,
        requested: Boolean
    ): String {
        // The inventory's read of the SAME view is part of the live proof. A GONE view is not drawn,
        // even when a stale global rect still reports visible (D5): the two reads can disagree inside
        // one dump, and the hide line must never call a GONE slot `stock`.
        if (slot.fact.vis == View.GONE) return "proven"
        // Any hidden/detached proof means the stock is not drawn, so the slot is proven hidden
        // regardless of who asked. A drawn slot is a failure only when a hide was requested. A proof
        // that could not be read is never treated as proven: it falls back to stock.
        return when (proofOf(slot.view)) {
            IosHideState.HIDDEN, IosHideState.DETACHED -> "proven"
            IosHideState.DRAWN -> if (requested) "failed" else "stock"
            null -> "stock"
        }
    }

    private fun proofOf(view: View): IosHideState? {
        return try {
            val facts = iosHideFacts(view)
            if (facts == null) null else IosHideProof.evaluate(facts)
        } catch (_: Throwable) {
            null
        }
    }

    private fun blacklistContains(fact: IosBlacklistFact, role: String): Boolean {
        if (!fact.readable) return false
        val key = when (role) {
            "wifi" -> "wifi"
            "mobile" -> "mobile"
            "battery" -> "battery"
            else -> return false
        }
        return fact.keys.contains(key)
    }

    private fun isCore(role: String): Boolean =
        role == "wifi" || role == "mobile" || role == "battery"

    private fun aggregate(states: Collection<String>): String {
        if (states.isEmpty()) return "none"
        if (states.any { it == "failed" }) return "failed"
        if (states.all { it == "proven" }) return "proven"
        return "stock"
    }

    /**
     * Maps one published v3 surface status onto the verdict vocabulary. A missing status was never
     * published (unmeasured); a missing battery row/node or a row shared with the shade is an expected
     * refusal on the required surfaces (unmeasured) and on QS is not applicable at all, so `works`
     * stays reachable; every other refusal is a real failure.
     */
    private fun v3SurfaceState(name: String, status: IosV3SurfaceStatus?): String {
        if (status == null) return "unmeasured"
        // A proof that has not settled is never `ok`, even once the block is attached: the first ~8 s of
        // a fresh attach publish `pending:<reason>` and a report taken then must not claim the surface.
        if (status.proof.startsWith("pending")) return "pending"
        // A failed proof outranks attachment: the block may be attached while the hide/tint proof failed.
        if (status.proof.startsWith("failed")) return "failed"
        if (status.attached) return "ok"
        return when (status.reason) {
            "no_battery_row", "no_battery_node" ->
                if (name == "qs") "na" else "unmeasured"
            // R31 fix 3: one row shared by two surfaces is an expected refusal, never a failure.
            "shared_with_shade", "shared_row_proven", "shared_with_qs", "shared_with_keyguard" -> "na"
            else -> "failed"
        }
    }

    /** The v3 hide aggregate: a named hide refusal or a failed proof wins over a clean pass. */
    private fun v3Hide(statuses: List<IosV3SurfaceStatus>): String {
        if (statuses.isEmpty()) return "none"
        val failed = statuses.any { status ->
            status.hideFailures.isNotEmpty() || status.proof.startsWith("failed")
        }
        // A proof still settling (`pending:<reason>`) cannot prove the hide; only a settled clean pass
        // is `proven`. `pending` is not a proven token, so the verdict can never read hide=proven early.
        val pending = statuses.any { status -> status.proof.startsWith("pending") }
        return when {
            failed -> "failed"
            pending -> "pending"
            else -> "proven"
        }
    }

    /**
     * Builds the v3 pieces from the engine's own hide routes. A piece is visible when any attached
     * required surface routed its stock node away; an absent piece (`none`/`no_visible_node`) is stock,
     * not a failure. The battery carries the installed/installs contract the verdict requires.
     */
    private fun v3Pieces(statuses: List<IosV3SurfaceStatus>): List<IosPieceFact> {
        val mapping = listOf(
            "wifi" to "wifi",
            "cell" to "mobile",
            "label" to "data",
            "battery" to "battery"
        )
        return mapping.map { (piece, key) ->
            val visible = statuses.any { status -> status.hideRoutes[key] in V3_VISIBLE_ROUTES }
            if (piece == "battery") {
                val failures = if (statuses.any { status ->
                        status.hideFailures.any { it.startsWith("battery") }
                    }
                ) {
                    1
                } else {
                    0
                }
                IosPieceFact(
                    piece = piece,
                    resolved = 1,
                    total = 1,
                    visible = visible,
                    installed = visible,
                    installs = if (visible) 1 else 0,
                    failures = failures
                )
            } else {
                IosPieceFact(
                    piece = piece,
                    resolved = 1,
                    total = 1,
                    visible = visible,
                    installed = false,
                    installs = 0,
                    failures = 0
                )
            }
        }
    }

    /** `ok` only when at least one required surface attached and every attached one captured a tint. */
    private fun v3Tint(statuses: List<IosV3SurfaceStatus>): String =
        if (statuses.isNotEmpty() && statuses.all {
                it.tintSource.isNotBlank() && it.tintSource != "none"
            }
        ) {
            "ok"
        } else {
            "missing"
        }

    private fun culpritOf(view: View): String {
        val name = try {
            view.javaClass.simpleName
        } catch (_: Throwable) {
            ""
        }
        return "${name.ifBlank { "view" }}#${System.identityHashCode(view)}"
    }

    /**
     * R27: the recorded hider facts, indexed by `surface|slot` (the slot prefix is stripped so the
     * ledger's `slot:wifi` matches the inventory's `wifi`). A `header` slot falls back to the producer's
     * `shade` owner token, because `StatusSurface.SHADE_HEADER` labels the shade header as `shade`.
     * The last write wins; a duplicate is the same live view in a rebuilt hider.
     */
    private fun indexHideFacts(facts: List<HideSlotFact>): Map<String, HideSlotFact> {
        val index = HashMap<String, HideSlotFact>(facts.size * 2)
        for (fact in facts) {
            index[hideKey(fact.surface, fact.slot)] = fact
        }
        return index
    }

    private fun recordedHideFor(
        index: Map<String, HideSlotFact>,
        slot: IosSlotFact
    ): HideSlotFact? {
        val keys = listOf(slot.slot, slot.role)
        for (key in keys) {
            index[hideKey(slot.surface, key)]?.let { return it }
        }
        if (slot.surface == "header") {
            for (key in keys) {
                index[hideKey("shade", key)]?.let { return it }
            }
        }
        return null
    }

    private fun hideKey(surface: String, slot: String): String =
        "$surface|${normalizeHideSlot(slot)}"

    private fun normalizeHideSlot(slot: String): String =
        slot.substringAfter(':', slot).trim().lowercase()

    private fun recordedRoute(fact: HideSlotFact, blacklist: Boolean): String = when {
        fact.applied && blacklist -> "both"
        fact.applied -> "view"
        blacklist -> "blacklist"
        else -> "none"
    }

    /** R27 §3.10a: one registry line per owner/surface, updated so the current generation is reported. */
    private fun recordRegistries(owner: String, snapshots: List<SurfaceSnapshot>) {
        for (snapshot in snapshots) {
            val surface = try {
                snapshot.surface.wire
            } catch (_: Throwable) {
                continue
            }
            IosDiag.note(
                "m:registry:$owner:$surface",
                IosDiagFormat.surfaceRegistry(
                    owner = owner,
                    surface = surface,
                    generation = snapshot.generation,
                    live = snapshot.live,
                    element = snapshot.hasElement,
                    root = registryRoot(snapshot.root)
                )
            )
        }
    }

    /** A bounded `Class#idOrHash` token for a registry root, or `none`; never a package path. */
    private fun registryRoot(root: Any?): String {
        if (root == null) return "none"
        val view = root as? View
        val name = try {
            view?.javaClass?.simpleName ?: root.javaClass.simpleName
        } catch (_: Throwable) {
            ""
        }
        val id = try {
            if (view != null && view.id != View.NO_ID) {
                view.resources.getResourceEntryName(view.id)
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        }
        return "${name.ifBlank { "root" }}#${id ?: System.identityHashCode(root)}"
    }

    // ---- verdict --------------------------------------------------------------------------------

    /**
     * The gated `ios epoch:` line. Every field is closed and stable so the report parser can pair it
     * with the counters: the process, when the engine activated, its generation, the build, the shared
     * `pid:activatedAt:generation` epoch and the opaque install id. A value that could not be read
     * stays `-`, never blank, and the line is emitted only through [moduleLines]' already-gated path.
     */
    private fun epochLine(context: Context): String {
        val guard = try {
            DuoGuard(context)
        } catch (_: Throwable) {
            null
        }
        val activatedAt = try {
            IosResourceEngine.activatedAtForDiagnostics
        } catch (_: Throwable) {
            0L
        }
        val generation = try {
            IosResourceEngine.generationForDiagnostics
        } catch (_: Throwable) {
            0
        }
        val pid = try {
            ProcessIdentity.pid()
        } catch (_: Throwable) {
            -1
        }
        val build = try {
            BuildConfig.VERSION_NAME
        } catch (_: Throwable) {
            "unknown"
        }
        val epoch = try {
            guard?.epoch(activatedAt, generation)
        } catch (_: Throwable) {
            null
        } ?: "$pid:$activatedAt:$generation"
        val install = try {
            guard?.installId()
        } catch (_: Throwable) {
            null
        }
        val activatedField = if (activatedAt > 0L) activatedAt.toString() else "-"
        val generationField = if (generation > 0) generation.toString() else "-"
        return "ios epoch: pid=$pid activatedAt=$activatedField generation=$generationField " +
            "build=${IosSanitize.token(build, "unknown", 64)} epoch=$epoch " +
            "install=${IosSanitize.token(install, "-", 64)}"
    }

    private fun buildVerdict(
        context: Context,
        settings: ModuleSettings?,
        rom: RomAdapter,
        ordered: List<IosSurface>,
        surfaceFacts: List<IosSurfaceFact>,
        scans: List<IosScan>,
        tints: List<IosTintFact>,
        hideAggregate: String,
        perSurfaceCore: Map<String, List<String>>
    ): String {
        val family = rom.id
        val activeFamily = try {
            IosResourceEngine.activeFamilyForDiagnostics
        } catch (_: Throwable) {
            ""
        }
        val installed = try {
            IosBatteryV2.installedFor(family)
        } catch (_: Throwable) {
            false
        }
        val v3Active = try {
            IosV3Status.active
        } catch (_: Throwable) {
            false
        }
        val route = when {
            v3Active -> "v3"
            activeFamily.isNotEmpty() && installed -> "v2"
            else -> "none"
        }
        // The beta opt-in is the v3 capability override: once the v3 route is live, the frozen V2
        // capability table no longer decides whether the run is supported.
        val supported = if (route == "v3") {
            true
        } else {
            try {
                CapabilityTable.legacyGate(family, "engine")
            } catch (_: Throwable) {
                false
            }
        }
        val iosRequested = settings?.iosMode == true
        val readers = lastReaders ?: run {
            val stocks = if (scans.isEmpty()) {
                emptyList()
            } else {
                scans.flatMap { safeStockFacts(context, it) }
            }
            readerData(context, settings, scans, stocks).fact
        }

        // A v3 report must use the engine's own per-surface outcome, not the v2 inventory: a surface
        // that refused before attaching has no v2 core row to prove it either way.
        val v3SurfaceStatuses = if (route == "v3") {
            try {
                IosV3Status.surfaces
            } catch (_: Throwable) {
                emptyMap()
            }
        } else {
            emptyMap()
        }
        val v3Attached = if (route == "v3") {
            V3_REQUIRED_SURFACES.mapNotNull { name ->
                v3SurfaceStatuses[name]?.takeIf { it.attached }
            }
        } else {
            emptyList()
        }

        val coverage = try {
            IosResourceEngine.coverageForDiagnostics
        } catch (_: Throwable) {
            emptyList()
        }
        val byPiece = coverage.associateBy { it.piece }
        val visibleMobile = scans.sumOf { scan ->
            scan.slots.count { it.fact.role == "mobile" && it.fact.drawable.contains("Ios") }
        }
        val pieces = if (route == "v3") {
            v3Pieces(v3Attached)
        } else {
            listOf("wifi", "cell", "label", "battery").map { name ->
                val cov = byPiece[name]
                val visible = when (name) {
                    "wifi" -> anyIos(scans, "wifi")
                    "cell" -> visibleMobile > 0 && readers.subs <= visibleMobile
                    "label" -> anyIos(scans, "data")
                    "battery" -> anyIos(scans, "battery")
                    else -> false
                }
                val counts = if (name == "battery") batteryCounts() else 0 to 0
                IosPieceFact(
                    piece = name,
                    resolved = cov?.resolved ?: 0,
                    total = cov?.total ?: 0,
                    visible = visible,
                    installed = name == "battery" && installed,
                    installs = counts.first,
                    failures = counts.second
                )
            }
        }

        val doubled = ArrayList<String>(2)
        for (scan in scans) {
            for ((role, slots) in scan.slots.groupBy { it.fact.role }) {
                if (role !in setOf("wifi", "mobile", "data", "battery")) continue
                val visible = slots.filter { proofOf(it.view) == IosHideState.DRAWN }
                val ios = visible.count { it.fact.drawable.contains("Ios") }
                val stock = visible.count {
                    !it.fact.drawable.contains("Ios") && it.fact.drawable != "none"
                }
                if (ios > 0 && stock > 0) doubled.add(role)
            }
        }

        // Only the v2 in-place route can leave a blank: it hides a stock drawable it could not replace.
        // A future V3 row's hidden stock (with its stock drawable) is expected, so its facts own their
        // own blanks and this builder contributes none.
        val blanks = ArrayList<String>(2)
        if (route == "v2") {
            for (scan in scans) {
                for (slot in scan.slots) {
                    // Only the three replaced core pieces can leave a blank; a hidden `data` row is the
                    // intentionally absent label leaf, not a blank (kept as label evidence instead).
                    if (slot.fact.role !in setOf("wifi", "mobile", "battery")) continue
                    if (proofOf(slot.view) == IosHideState.HIDDEN &&
                        !slot.fact.drawable.contains("Ios")) {
                        blanks.add(slot.fact.role)
                    }
                }
            }
        }

        val tint = when (route) {
            "v2" -> "na"
            "v3" -> v3Tint(v3Attached)
            else -> "na"
        }

        val surfaceStates = if (route == "v3") {
            V3_SURFACES.associateWith { name -> v3SurfaceState(name, v3SurfaceStatuses[name]) }
        } else {
            surfaceFacts.associate { fact ->
                val coreStates = perSurfaceCore[fact.name].orEmpty()
                val value = when {
                    !fact.attached -> "unmeasured"
                    aggregate(coreStates) == "failed" -> "failed"
                    // Attached but no core row measured yet: the surface is not ready, never "ok".
                    coreStates.isEmpty() -> "pending"
                    else -> "ok"
                }
                fact.name to value
            }
        }

        // The verdict carries the same opaque install id as the epoch line. A read failure only omits
        // the field; it never drops the verdict.
        val install = try {
            DuoGuard(context).installId()
        } catch (_: Throwable) {
            ""
        }

        val facts = IosVerdictFacts(
            family = family,
            route = route,
            iosRequested = iosRequested,
            supportedFamily = supported,
            moduleLoaded = true,
            surfaces = surfaceStates,
            hide = if (route == "v3") v3Hide(v3Attached) else hideAggregate,
            pieces = pieces,
            doubled = doubled.distinct(),
            blanks = blanks.distinct(),
            readers = readers,
            tint = tint,
            reason = "none",
            beta = try {
                IosV3Status.beta
            } catch (_: Throwable) {
                false
            },
            sharedShadeQs = try {
                IosV3Status.sharedShadeQs
            } catch (_: Throwable) {
                false
            },
            install = install
        )
        return IosVerdict.evaluate(facts).line
    }

    private fun anyIos(scans: List<IosScan>, role: String): Boolean = scans.any { scan ->
        scan.slots.any { it.fact.role == role && it.fact.drawable.contains("Ios") }
    }

    /** The battery owner's own counters (R27): an int read, never a regex over diagnostic text. */
    internal fun batteryCounts(): Pair<Int, Int> = try {
        IosBatteryV2.installsForDiagnostics to IosBatteryV2.failuresForDiagnostics
    } catch (_: Throwable) {
        0 to 0
    }

    // ---- stored snapshots -----------------------------------------------------------------------

    private fun storedReaders(): List<String> {
        val out = ArrayList<String>()
        out.addAll(IosDiag.snapshot("r:inv:"))
        out.addAll(IosDiag.snapshot("r:sum:"))
        out.addAll(IosDiag.snapshot("r:stock:"))
        out.addAll(IosDiag.snapshot("r:readers"))
        out.addAll(IosDiag.snapshot("r:state:"))
        return out
    }

    private fun storedModule(): List<String> {
        val out = ArrayList<String>()
        out.addAll(IosDiag.snapshot("m:root:"))
        out.addAll(IosDiag.snapshot("m:roots"))
        out.addAll(IosDiag.snapshot("m:registry:"))
        out.addAll(IosDiag.snapshot("m:compose:"))
        out.addAll(IosDiag.snapshot("m:blacklist"))
        out.addAll(IosDiag.snapshot("m:hide:"))
        out.addAll(IosDiag.snapshot("m:failed:"))
        out.addAll(IosDiag.snapshot("m:tint:"))
        out.addAll(IosDiag.snapshot("m:surface:"))
        out.addAll(IosDiag.snapshot("m:epoch"))
        out.addAll(IosDiag.snapshot("m:verdict"))
        return out
    }

    /** The five surfaces in the documented order, with a missing name kept as a null root. */
    private fun ordered(surfaces: List<IosSurface>): List<IosSurface> {
        val byName = try {
            surfaces.associateBy { it.name }
        } catch (_: Throwable) {
            emptyMap()
        }
        return ORDER.map { name -> byName[name] ?: IosSurface(name, null) }
    }
}
