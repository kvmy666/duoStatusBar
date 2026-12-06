package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.view.View
import io.github.kvmy666.duostatusbar.BuildConfig
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.ProcessIdentity
import io.github.kvmy666.duostatusbar.hook.diag.StageTrace
import io.github.kvmy666.duostatusbar.hook.surface.SurfaceSnapshot
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Status
import io.github.kvmy666.duostatusbar.hook.v3.trace.PullTrace
import io.github.kvmy666.duostatusbar.hook.v3.trace.traceSection
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tells the app what the module is actually doing, so diagnostics shows facts, not intentions.
 *
 * One instance lives on the single [DuoHook] for the process, which keeps the one-shot diagnostic
 * dump per-process.
 */
internal class HookReporter(
    private val statusBarRoot: () -> View?,
    private val duo: () -> DuoElement?,
    /** Other windows the module draws into (shade/keyguard window, shade header), for the dump. */
    private val extraRoots: () -> List<Pair<String, View?>> = { emptyList() },
    /** True while an attach is still queued/retrying; a sampled status then says `pending`. */
    private val attachPending: () -> Boolean = { false },
    /** R27: the hook's direct keyguard root, preferred over the shade-derived fallback in the dump. */
    private val keyguardRoot: () -> View? = { null },
    /** R27: the hider's recorded applied/reasserts/culprit facts, for the gated `ios hide` line. */
    private val hideFacts: () -> List<HideSlotFact> = { emptyList() },
    /** R27: the hook-owned surface registry snapshot (`owner=hook`). */
    private val hookSurfaces: () -> List<SurfaceSnapshot> = { emptyList() },
    /** R27: the host-owned surface registry snapshot (`owner=host`). */
    private val hostSurfaces: () -> List<SurfaceSnapshot> = { emptyList() },
    /**
     * R36b-P1: the owner a live settings change asked for but this process keeps frozen until a
     * SystemUI restart; null when the live request matches the frozen owner.
     */
    private val modePending: () -> String? = { null },
    /** R37-A1: the owner frozen for this process; null until the first authoritative read. */
    private val frozenMode: () -> String? = { null },
    /** R37-A1: the Duo runtime's host/row facts, empty when Duo is not the owner. */
    private val duoRows: () -> List<String> = { emptyList() },
    /** R37 B7: the bounded hook summary line, supplied read-only by the hook. */
    private val hookFacts: () -> List<String> = { emptyList() }
) {

    /** The debug diagnostic dump is written to the log once per process, not on every settings change. */
    private val diagnosticsLogged = AtomicBoolean(false)

    /**
     * The shade header tree as it was last laid out (Issue #1). Snapshotted while the shade is open,
     * because by the time the app asks for a report the shade has closed and the bounds are gone.
     */
    @Volatile
    private var extrasSnapshot: String = ""

    /** Stores a rendered tree snapshot (see [Diag.treeText]) for the next diagnostic dump. */
    fun captureExtras(snapshot: String) {
        extrasSnapshot = snapshot
    }

    fun report(
        ctx: Context,
        stage: Int,
        settings: ModuleSettings?,
        /** The mode that owns the bar; a safe default keeps older callers/tests source-compatible. */
        owner: BarOwner = BarOwner.NONE
    ) {
        L.guard("DuoHook status report") {
            val element = duo()
            val renderer = element?.rendererName ?: "none"
            val rendererReason = rendererReasonFor(owner, renderer, element?.rendererReason)
            val pending = element == null && attachPending()
            val status = hookStatusText(
                owner = owner.tag,
                stage = stage,
                renderer = renderer,
                attached = element != null,
                settings = settings,
                riveAttempts = DuoGuard(ctx).attempts(),
                // Only a Rive-stage runtime may claim a bind failure; stage 0/1 is not attempting Rive.
                riveBind = RiveBindReport.reasonForStage(stage),
                attachPending = pending,
                v3SharedShadeQs = compactSharedShadeFlag(),
                modePending = modePending(),
                // F4: a Duo-owned Canvas bar reports why it is Canvas. The runtime's real reason wins
                // when it has one; the fixed phase reason is only the fallback, so the app never shows
                // a stored engine setting while Canvas draws.
                rendererReason = rendererReason
            )
            // L already prefixes process/pid; drop the status's own copy so the log line has one
            // identity while the app-facing status keeps it.
            L.i("status -> app: " + status.removePrefix(hookStatusPrefix(owner.tag)))
            DuoSettingsClient.report(ctx, status)
            reportDiagnostics(ctx, stage, settings, element)
        }
    }

    /**
     * Sends the full diagnostic dump to the app (so its "Save status to a file" button ships it) and
     * writes it to the log once per process. Always on — not debug-only — so any release user can pull a
     * complete bug report without a special build.
     *
     * [iosLines] defaults to the attached surfaces' self-diagnosis (R3 A5.3); passing an explicit list
     * keeps the reporter testable and the existing callers source-compatible.
     */
    fun reportDiagnostics(
        ctx: Context,
        stage: Int,
        settings: ModuleSettings?,
        element: DuoElement?,
        iosLines: List<String> = IosDiagnostics.lines()
    ) {
        val pending = element == null && attachPending()
        val tree = Diag.collect(
            ctx,
            statusBarRoot(),
            stage,
            settings,
            element,
            extraRoots(),
            extrasSnapshot,
            iosLines,
            attachPending = pending,
            keyguardRoot = keyguardRoot(),
            hideFacts = hideFacts(),
            hookSurfaces = hookSurfaces(),
            hostSurfaces = hostSurfaces(),
            stageTrace = StageTrace.lines(),
            frozenMode = frozenMode(),
            requestedMode = modePending(),
            duoRows = duoRows(),
            rendererReason = element?.rendererReason,
            hookFacts = hookFacts()
        )
        // The module's own log rides along, so the report carries the module's lines even on a device
        // where the app cannot run `su` to read LSPosed's log file. Read before logging the tree, so the
        // dump does not log itself into the buffer.
        val moduleLog = L.recentText()
        val dump = buildDiagnosticDump(tree, moduleLog, PullTrace.dumpLines())
        DuoSettingsClient.reportDump(ctx, dump)
        if (diagnosticsLogged.compareAndSet(false, true)) {
            L.i("--- diagnostic dump (debug build) ---")
            Diag.log(tree)
            L.i("--- end diagnostic dump ---")
        }
    }
}

/**
 * Assembles the dump sent to the app: the collected tree, the module log, then the buffered v3 pull
 * trace when one exists. The trace is appended only when frames are retained, so with none the dump is
 * byte-identical to the previous shape; a prior session persists by design until a re-arm clears it.
 */
internal fun buildDiagnosticDump(
    tree: String,
    moduleLog: String,
    traceFrames: List<String>
): String = tree +
    "\n=== module log (from the module, no root needed) ===\n" +
    moduleLog + (if (moduleLog.isBlank()) "" else "\n") +
    traceSection(traceFrames)

/**
 * F4: the fixed phase fallback for a Duo-owned Canvas bar whose element reports no reason of its own.
 * The runtime now reports its real token (`engine_canvas`, `init_failed`, ...); this constant keeps the
 * pre-Rive status shape for a caller/element that cannot supply one.
 */
internal object DuoRenderTruth {
    const val NO_RIVE = "p2_no_rive"
}

/**
 * F4: the reason appended to a status line. Only a Duo-owned Canvas bar has one: the element's real
 * reason (`engine_canvas`, `split_indicators`, `init_failed`, ...) when it reports one, otherwise the
 * fixed phase fallback [DuoRenderTruth.NO_RIVE]. A Rive bar, an iOS bar and an absent element are not
 * Canvas fallbacks, so they stay null and the status keeps its frozen shape.
 */
internal fun rendererReasonFor(
    owner: BarOwner,
    renderer: String,
    reportedReason: String? = null
): String? =
    if (owner == BarOwner.DUO && renderer == "Canvas") {
        reportedReason?.takeIf { it.isNotBlank() } ?: DuoRenderTruth.NO_RIVE
    } else {
        null
    }

/**
 * The identity every app-facing status starts with. One shape for the status text and for the other
 * status writes (load heartbeat, attach failure), so no report can claim a state without saying which
 * process and owner produced it.
 */
internal fun hookStatusPrefix(owner: String): String =
    "process=${ProcessIdentity.processName()} pid=${ProcessIdentity.pid()} · owner=$owner · "

/**
 * The app-visible status line: process identity first, then the owner and the facts the diagnostics
 * screen already showed. Deterministic once the process identity is pinned, so the exact shape is
 * tested without a Context.
 */
internal fun hookStatusText(
    owner: String,
    stage: Int,
    renderer: String,
    attached: Boolean,
    settings: ModuleSettings?,
    riveAttempts: Int,
    /** B3: the Rive bind reason code; appended only when Rive failed. */
    riveBind: String? = null,
    /** True while an attach is still queued: renders `attached=pending` instead of `attached=false`. */
    attachPending: Boolean = false,
    /**
     * R31: the v3 shared shade/QS header flag. Null (v3 inactive) keeps the status byte-identical to
     * the old shape; a value appends `v3SharedShadeQs=<true|false>` before [BuildConfig.VERSION_CODE].
     */
    v3SharedShadeQs: Boolean? = null,
    /**
     * R36b-P1: the owner a live settings change asked for but this process keeps frozen. Null keeps
     * the status byte-identical; a value appends `modePending=<off|duo|ios>` before the final hookCode.
     */
    modePending: String? = null,
    /**
     * F4: why the bar's renderer is Canvas. Null keeps the status byte-identical; a value appends
     * `rendererReason=<reason>` after `riveBind` so the app can explain a Canvas drawing.
     */
    rendererReason: String? = null
): String = buildString {
    append(hookStatusPrefix(owner))
    append("stage=").append(stage)
    append(" · renderer=").append(renderer)
    append(" · attached=").append(if (attachPending && !attached) "pending" else attached)
    settings?.let {
        append(" · size=").append(it.sizePercent).append('%')
        append(" · offset=").append(it.offsetX).append("dp")
        append(" · split=").append(it.splitIndicators)
        append(" · lock=").append(it.lockRing)
        append(" · icons=").append(it.indicatorsOffsetX).append("dp")
        append(" · edge=").append(it.edgePadding).append('%')
        append(" · percent=").append(it.showPercent)
        append(" · rev=").append(it.revision)
    }
    append(" · riveAttempts=").append(riveAttempts)
    if (riveBind != null) append(" · riveBind=").append(riveBind)
    // F4: the renderer's reason, only when the module has one; never invented.
    if (rendererReason != null) append(" · rendererReason=").append(rendererReason)
    // R31: only a live v3 runtime reports the shared-header flag; the app parser reads it here.
    if (v3SharedShadeQs != null) append(" · v3SharedShadeQs=").append(v3SharedShadeQs)
    // R36b-P1: a live settings change that needs a SystemUI restart to change the owner.
    if (modePending != null) append(" · modePending=").append(modePending)
    // R31: the hook's exact build, so the app can print `versions: app=… hook=… match=…`
    // without parsing the diagnostic dump.
    append(" · hookCode=").append(BuildConfig.VERSION_CODE)
}

/**
 * R31: the compact-status view of [IosV3Status.sharedShadeQs]. Null unless the v3 runtime is active,
 * so an inactive status keeps its frozen shape. The v3 route is the only engine now, so no beta flag
 * gates it. Guarded: a read failure is null, not a crash.
 */
internal fun compactSharedShadeFlag(): Boolean? = runCatching {
    if (IosV3Status.active) IosV3Status.sharedShadeQs else null
}.getOrNull()
