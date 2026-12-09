package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.os.Build
import android.os.Process
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import io.github.kvmy666.duostatusbar.BuildConfig
import io.github.kvmy666.duostatusbar.DeviceFacts
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.ProcessIdentity
import io.github.kvmy666.duostatusbar.hook.diag.BarTintDiag
import io.github.kvmy666.duostatusbar.hook.diag.FrameSampler
import io.github.kvmy666.duostatusbar.hook.diag.IosDiagBlock
import io.github.kvmy666.duostatusbar.hook.diag.SurfaceFacts
import io.github.kvmy666.duostatusbar.hook.rom.CapabilityLog
import io.github.kvmy666.duostatusbar.hook.rom.RomProfiles
import io.github.kvmy666.duostatusbar.hook.rom.RomResolver
import io.github.kvmy666.duostatusbar.hook.rom.RomResources
import io.github.kvmy666.duostatusbar.hook.rom.RomVersion
import io.github.kvmy666.duostatusbar.hook.surface.SurfaceSnapshot
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Status


/** One attached iOS surface that can describe what it did without another tree walk (R3 A5.3). */
internal interface IosDiagnosticSource {
    fun diagnosticLines(): List<String>
}

/**
 * The attached iOS surfaces, in attach order. [HookReporter] reads this once per dump; teardown
 * unregisters, so a report never names a surface that has already restored its stock icons.
 */
internal object IosDiagnostics {
    private val sources = ArrayList<IosDiagnosticSource>()

    @Synchronized
    fun register(source: IosDiagnosticSource) {
        if (sources.none { it === source }) sources.add(source)
    }

    @Synchronized
    fun unregister(source: IosDiagnosticSource) {
        sources.removeAll { it === source }
    }

    /** Live sources, deduplicated by exact text, never throwing. */
    @Synchronized
    fun lines(): List<String> {
        if (sources.isEmpty()) return emptyList()
        val out = ArrayList<String>()
        val seen = HashSet<String>()
        for (source in sources.toList()) {
            val lines = try {
                source.diagnosticLines()
            } catch (t: Throwable) {
                L.w("diag source: ${t.javaClass.simpleName}")
                emptyList()
            }
            for (line in lines) {
                if (line.isNotBlank() && seen.add(line)) out.add(line)
            }
        }
        return out
    }
}

/**
 * The debug-only evidence collector (issue: support Android 14 / ColorOS / One UI).
 *
 * A foreign ROM cannot be supported from a screenshot. This gathers, in one text block, everything needed
 * to add or correct a ROM adapter without another round-trip: the build identity, the resolved adapter, the
 * SystemUI package and uid, the window facts, **every candidate id** the module might use and whether it
 * resolves, the status bar's whole view tree with ids and bounds, and the live reader values.
 *
 * It is deliberately free of any state-changing call: it only reads. The result is written to both log
 * sinks through [L] (logcat, and LSPosed's log where the ROM filters logcat) and pushed to the settings app
 * over the provider, so the user's "Save status to a file" button ships the whole thing as a .txt.
 *
 * Gated by [BuildConfig.DEBUG] at the call site: release builds keep the compact status line only.
 */
internal object Diag {

    /** Every id any adapter mentions, plus the AOSP and OEM spellings worth probing on an unknown ROM. */
    private val CANDIDATE_IDS = listOf(
        "system_icons",
        "system_icons_container",
        "statusIcons",
        "status_icons",
        "status_bar",
        "status_bar_contents",
        "status_bar_end_side_content",
        "status_bar_end_side_container",
        "status_bar_start_side_content",
        // HyperOS / One UI spellings, so an adapter can be added from one report without a second round.
        "status_bar_icons",
        "system_icon_area",
        "systemIcons",
        "battery",
        "clock",
        "clock_for_fake",
        "shade_header_system_icons",
        "notificationIcons",
        "notification_icon_area",
        // HyperOS control-center strip (R9).
        "normal_control_center_status_bar",
        "control_center_status_bar",
        "status_bar_area",
        // vivo's live QS row and split variant (R10); vivo_split_status_container is a layout-name probe.
        "vivo_qs_status_icons",
        "vivo_qs_realbar_battery",
        "vivo_qs_status_icons_right",
        "vivo_split_qs_realbar_battery",
        "vivo_split_qs_status_icons_right",
        "vivo_split_status_container"
    )

    private const val MAX_TREE_DEPTH = 14
    private const val FLAG_HARDWARE_ACCELERATED = 0x01000000

    /**
     * Builds the dump. [root] is the status-bar window (may be null before it is found), [element] the
     * current drawing. Never throws: a diagnostic that dies is worse than no diagnostic.
     */
    fun collect(
        context: Context,
        root: View?,
        stage: Int,
        settings: ModuleSettings?,
        element: DuoElement?,
        /**
         * Other windows the module draws into (the shade/keyguard window, the shade header). Issue #1
         * ("the shade element jumps from right to left when Quick Settings expands") cannot be fixed
         * without their tree, and the status-bar walk above never reaches them.
         */
        extraRoots: List<Pair<String, View?>> = emptyList(),
        /** A previously captured tree (e.g. the shade header while it was open). */
        extraSnapshot: String = "",
        /**
         * R3 A5.3 self-diagnosis: one `ios surface=...` line per iOS icon, appended after the
         * existing `iosMode=...` line. Empty keeps the historical dump byte-identical.
         */
        iosLines: List<String> = emptyList(),
        /**
         * True while an attach is still queued/retrying. Appends exactly one `attachPending=true`
         * line inside `module:`; false keeps every existing dump byte-identical.
         */
        attachPending: Boolean = false,
        /**
         * R27: the hook's directly adopted keyguard root. Preferred over the shade-derived fallback;
         * null keeps the structural resolution and every existing dump byte-identical.
         */
        keyguardRoot: View? = null,
        /** R27: the hider's recorded facts for `ios hide` route/reasserts/culprit. */
        hideFacts: List<HideSlotFact> = emptyList(),
        /** R27: the hook-owned and host-owned surface registry snapshots (gated `ios surface registry`). */
        hookSurfaces: List<SurfaceSnapshot> = emptyList(),
        hostSurfaces: List<SurfaceSnapshot> = emptyList(),
        /** R37-A1: the StageTrace ledger; empty when the process is healthy. */
        stageTrace: List<String> = emptyList(),
        /** R37-A1: the owner frozen for this process; null until the first authoritative read. */
        frozenMode: String? = null,
        /** R37-A1: the owner a live settings change asked for. */
        requestedMode: String? = null,
        /** R37-A1: the Duo runtime's host/row facts; empty when Duo is not the owner. */
        duoRows: List<String> = emptyList(),
        /** R37-A1: why the element is on Canvas, when it reports one. */
        rendererReason: String? = null,
        /**
         * R37 B7: one bounded hook summary line (`hooks: boot=attempted ...`), supplied by the hook.
         * Empty keeps every existing dump byte-identical; the words are attempted/installed, never a
         * claim that an installed hook actually fired.
         */
        hookFacts: List<String> = emptyList()
    ): String = try {
        FrameSampler.ensureArmed()
        val profiles = RomProfiles.load(context)
        val rom = RomResolver.resolve(context)
        // R26 logging upgrade: the new readers/module lines live inside the existing sections only.
        // The gate is false on OxygenOS before any read, so the frozen dump stays byte-identical.
        val iosSettings = settings ?: DuoSettingsClient.lastRead()
        val iosEnabled = try {
            IosDiagBlock.enabled(context, iosSettings, rom)
        } catch (_: Throwable) {
            false
        }
        // R41-B1: resolve the surfaces once (through the block, which is the shared resolver) and
        // share them with the tint block and the surface facts.
        val surfaces = try {
            IosDiagBlock.surfaces(context, root, extraRoots, rom, keyguardRoot)
        } catch (_: Throwable) {
            emptyList()
        }
        val iosSurfaces = if (iosEnabled) surfaces else emptyList()
        val mode: String = when {
            frozenMode == "ios" -> "ios"
            frozenMode == "duo" -> "duo"
            IosV3Status.active -> "ios"
            element != null -> "duo"
            else -> "none"
        }
        val fromAsset = profiles.any { it == rom }
        buildString {
            appendLine("Duo Status Bar diagnostic dump")
            appendLine("version: ${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE}, debug=${BuildConfig.DEBUG})")

            appendLine("build:")
            appendLine("  MANUFACTURER=${Build.MANUFACTURER} BRAND=${Build.BRAND} MODEL=${Build.MODEL}")
            appendLine("  DEVICE=${Build.DEVICE} PRODUCT=${Build.PRODUCT} HARDWARE=${Build.HARDWARE}")
            appendLine("  DISPLAY=${Build.DISPLAY} ID=${Build.ID}")
            appendLine("  SDK_INT=${Build.VERSION.SDK_INT} RELEASE=${Build.VERSION.RELEASE} INCREMENTAL=${Build.VERSION.INCREMENTAL}")
            appendLine("  SELINUX=${DeviceFacts.selinux()} ABI=${DeviceFacts.abi()}")

            appendLine("rom adapter:")
            appendLine("  " + romIdLine(
                rom.id,
                rom.label,
                rom.measured,
                rom.marker,
                RomVersion.derived(rom.id, Build.VERSION.INCREMENTAL)
            ))
            appendLine("  systemUiPackage=${rom.systemUiPackage}")
            appendLine("  containerIds=${rom.containerIds}")
            appendLine("  batteryId=${rom.batteryId} clockId=${rom.clockId}")
            appendLine("  notes=${rom.notes}")
            // R37 B6: only an unmeasured id/shade strip writes a proof line; a measured profile adds none.
            adapterProofLine(rom.measured, rom.shadeMeasured)?.let { appendLine("  $it") }
            appendLine("  shadeMeasured=${rom.shadeMeasured} coverHook=${rom.coverHook} " +
                    "panelExpansionKind=${rom.panelExpansionKind} panelHookMeasured=${rom.panelHookMeasured} " +
                    "panelOwnerAvailable=${rom.panelOwnerAvailable}")
            appendLine("  source=${if (fromAsset) "asset-profile" else "code-default"}")
            CapabilityLog.romFamilyLine(rom.id, CapabilityLog.selectionFor(context, rom))?.let { appendLine("  $it") }

            appendLine("systemui:")
            appendLine(
                "  uid=${Process.myUid()} pid=${Process.myPid()} " +
                    "process=${ProcessIdentity.processName()}"
            )
            appendPackageInfo(context, this, "com.android.systemui")

            appendLine("window:")
            appendWindowFacts(context, this, root)

            // A dump taken while the bar window is detached (report: "status bar vanishes after unlock",
            // every probe "view not in this window") otherwise looks like a functioning ROM with a missing
            // strip. Say so loudly, and lean on the shade window dumped below for whatever evidence it has.
            val barAttached = root != null && root.isAttachedToWindow &&
                root.width > 0 && root.height > 0
            if (!barAttached) {
                appendLine()
                appendLine("!!! CAPTURE INCOMPLETE: the status bar window was not attached or measured")
                appendLine("!!! when this dump was taken. The container probes and the status-bar view tree")
                appendLine("!!! below are empty for that reason. Re-take the report with the bar on screen.")
                appendLine()
            }

            appendLine("container probes (id -> view):")
            for (name in CANDIDATE_IDS) {
                val id = RomResources.id(context, rom, name)
                if (id == 0) {
                    appendLine("  $name -> no such id")
                    continue
                }
                val found = root?.findViewById<View>(id)
                if (found == null) {
                    appendLine("  $name (0x${id.toString(16)}) -> id exists, view not in this window")
                } else {
                    appendLine("  $name (0x${id.toString(16)}) -> ${found.javaClass.name} " +
                            "${found.width}x${found.height} vis=${found.visibility}")
                }
            }

            // The role-based locator, run here so an unmeasured ROM's report already contains the strip
            // it resolved (and its id/class), which is what a new RomProfile is written from. Read-only.
            appendLine("role locator (unmeasured-ROM fallback):")
            if (root == null) {
                appendLine("  (no status bar window attached yet)")
            } else {
                val role = ContainerFinder(context, rom, LogOnce()).roleScan(root)
                if (role == null) {
                    appendLine("  no role-resolved strip")
                } else {
                    appendLine("  strip=${role.javaClass.name} id=${idName(role)} " +
                            "${role.width}x${role.height} vis=${role.visibility}")
                    appendLine("  parent=${role.parent?.javaClass?.name ?: "none"}")
                }
            }

            appendLine("view tree (status bar window):")
            if (root == null) {
                appendLine("  (no status bar window attached yet)")
            } else {
                dumpTree(root, this, 0)
            }

            // R37 B4 tree proof: the keyguard strip lives inside the shade window, so this dumps the
            // focused, bounded subtree the hook adopted from it. The shade-window tree below may also
            // contain that strip, so the same node can appear twice. Only a directly adopted root is
            // dumped, bounded to 200 nodes; a null root omits the section entirely.
            if (keyguardRoot != null) append(keyguardTreeText(keyguardRoot))

            // Other bars the module draws into - the shade/keyguard window and the shade header. They are
            // separate windows, so the status-bar walk never reaches them; the shade element's position is
            // only visible here (Issue #1).
            if (extraSnapshot.isNotBlank()) {
                append(extraSnapshot)
            }
            for ((name, extra) in extraRoots) {
                appendLine("view tree ($name):")
                if (extra == null) {
                    appendLine("  (not captured yet)")
                } else {
                    dumpTree(extra, this, 0)
                }
            }

            appendLine("readers:")
            appendReaders(context, this, settings)
            if (iosEnabled) {
                for (line in IosDiagBlock.readersLines(context, iosSettings, iosSurfaces, rom)) {
                    appendLine("  $line")
                }
            }

            appendLine("module:")
            appendLine("  stage=$stage attempts=${DuoGuard(context).attempts()}")
            // R37 B7: the bounded hook summary, immediately after the stage line. Empty keeps the
            // dump byte-identical; an installed hook is never described as working.
            for (line in hookFacts) appendLine("  $line")
            // Where the stage came from, and whether the app's provider actually answered. Without these a
            // "stage=0" report cannot be told apart from "the provider was unreachable" - the ColorOS/realme
            // failure mode - so the next fix would be a guess.
            val override = DuoGuard(context).override()
            appendLine(
                "  stageSource=" + when {
                    override != null -> "adb-override ($override)"
                    DuoSettingsClient.providerUnreachable -> "default (provider unreachable)"
                    else -> "app-settings"
                }
            )
            appendLine("  provider=${if (DuoSettingsClient.providerUnreachable) "unreachable" else "ok"}")
            // R37 B5: the crash breaker's read-only facts. Gated to a Rive stage or a recorded attempt
            // so a healthy stage-1 dump gains no line; reading never clears or logs a stop.
            val breaker = DuoGuard(context).riveBreakerFacts()
            if (stage == DuoGuard.RIVE || breaker.attempts > 0) {
                appendLine("  " + DuoGuard.riveBreakerLine(
                    breaker.allowed,
                    breaker.attempts,
                    breaker.ageMs,
                    breaker.attempted
                ))
            }
            // R37-A1: the frozen owner is non-null only after a real freeze, so a healthy pre-freeze
            // dump gains no line.
            if (frozenMode != null) {
                appendLine("  mode: frozen=$frozenMode requested=${requestedMode ?: frozenMode}")
            }
            appendLine("  renderer=${element?.rendererName ?: "none"} ready=${element?.isReady ?: false}")
            // R37-A1: only a real reason is written; a Rive/no-element bar adds nothing.
            rendererReason?.takeIf { it.isNotBlank() }?.let { appendLine("  rendererReason=$it") }
            if (attachPending) appendLine("  attachPending=true")
            // R37-A1: the stage ledger (empty when healthy) and the Duo host/row facts (Duo only).
            for (line in stageTrace) appendLine("  $line")
            for (line in duoRows) appendLine("  $line")
            // R37 B3: one read-only tint line per resolved surface (Duo and iOS alike). A missing root
            // writes nothing, and the list is bounded to home/keyguard/shade/qs. R41-B1 shares the
            // one-time resolved surfaces with the facts collector.
            val tintLines = BarTintDiag.lines(context, surfaces, rom)
            for (line in tintLines) {
                appendLine("  $line")
            }
            // R41-B1: additive screen/frames/surface facts, after the tint lines. Unmeasured fields
            // print `unknown`, never a fabricated 0/false/ok.
            val screenState = SurfaceFacts.screenState(context, surfaces)
            appendLine("  " + SurfaceFacts.screenLine(screenState))
            appendLine("  " + FrameSampler.line())
            for (line in SurfaceFacts.collect(
                context = context,
                mode = mode,
                surfaces = surfaces,
                settings = iosSettings,
                hideFacts = hideFacts,
                tintLines = tintLines,
                duoRows = duoRows,
                v3Status = IosV3Status.surfaces,
                screen = screenState
            )) {
                appendLine("  $line")
            }
            // R37-A1: an iOS refusal published as a non-attached surface must be visible even though
            // the runtime is not touched here. Only a live runtime's statuses may look current: a
            // stopped runtime's last published statuses must not be reported as a current stop.
            // Bounded to the map and never more than four lines.
            if (iosEnabled && IosV3Status.active) {
                var v3AttachLines = 0
                for ((name, status) in IosV3Status.surfaces) {
                    if (status.attached) continue
                    if (v3AttachLines++ >= 4) break
                    val reason = status.reason.takeIf { it.isNotBlank() } ?: "unknown"
                    appendLine("  attach: stage=v3_$name state=stop candidate=- size=- reason=$reason")
                }
            }
            // B3: one line, absent while Rive bound or before Rive is attempted. Stage gating keeps a
            // stage 0/1 dump from printing a stale failure from a stopped runtime.
            RiveBindReport.lastForStage(stage)?.let { appendLine("  " + riveBindDiagLine(it)) }
            // R22 rule 4: only a failed visibility proof writes here, so a healthy dump is unchanged.
            BoxProofReport.dumpLines().forEach { appendLine(it) }
            // Additive: the iOS Rive breaker is gone, so `iosAttempts` stays 0 for dump compatibility.
            // The mode comes from the settings resolved once above; never an extra provider read.
            appendLine("  iosMode=${iosSettings?.iosMode ?: false} iosAttempts=0")
            appendIosLines(this, iosLines)
            settings?.let {
                appendLine("  settings: enabled=${it.enabled} useRive=${it.useRive} showPercent=${it.showPercent}")
                appendLine("    size=${it.sizePercent}% offset=${it.offsetX}dp live=${it.liveApply} rev=${it.revision}")
                appendLine("    split=${it.splitIndicators} lock=${it.lockRing} iconsOffset=${it.indicatorsOffsetX}dp edge=${it.edgePadding}%")
                appendLine("    surfaces: qs=${it.showInQs} shade=${it.showInShade}")
                appendLine("    animations=${it.animationsEnabled} arrival=${it.arrivalEnabled} " +
                        "departure=${it.departureEnabled} charging=${it.chargingEnabled}")
                appendLine("    clockFont=${it.systemClockFont} revealMs=${it.revealMs} " +
                        "showAirplane=${it.showAirplane} dndMode=${it.dndMode} wifiDots=${it.wifiDots}")
            }
            if (iosEnabled) {
                for (line in IosDiagBlock.moduleLines(
                    context,
                    iosSettings,
                    iosSurfaces,
                    rom,
                    hideFacts,
                    hookSurfaces,
                    hostSurfaces
                )) {
                    appendLine("  $line")
                }
            }
        }
    } catch (t: Throwable) {
        "Duo Status Bar diagnostic dump failed: ${t.javaClass.simpleName}: ${t.message}"
    }

    /**
     * Appends the iOS self-diagnosis lines immediately after `iosMode=...`.
     *
     * Deduplicated per dump and byte-for-byte silent when the list is empty, so every existing dump
     * line (and every ROM contract comparison) stays unchanged unless a surface supplied facts.
     */
    private fun appendIosLines(sb: StringBuilder, lines: List<String>) {
        if (lines.isEmpty()) return
        val seen = HashSet<String>()
        for (line in lines) {
            if (line.isBlank() || !seen.add(line)) continue
            sb.appendLine("  $line")
        }
    }

    /** Logs the dump through [L] (both sinks) once, so a log capture has it too. */
    fun log(dump: String) {
        for (line in dump.lines()) L.diag(line)
    }

    /**
     * Renders one named view tree to text. Used to snapshot a window (the shade header) at the moment
     * it is laid out, because by the time the app asks for a report that window has been re-laid out.
     */
    fun treeText(name: String, view: View?): String = buildString {
        appendLine("view tree ($name):")
        if (view == null) {
            appendLine("  (not captured)")
        } else {
            dumpTree(view, this, 0)
        }
    }

    private fun appendPackageInfo(context: Context, sb: StringBuilder, pkg: String) {
        try {
            @Suppress("DEPRECATION")
            val info = context.packageManager.getPackageInfo(pkg, 0)
            sb.appendLine("  $pkg versionName=${info.versionName} versionCode=${info.longVersionCode} uid=${info.applicationInfo?.uid}")
            sb.appendLine("  sourceDir=${info.applicationInfo?.sourceDir}")
        } catch (t: Throwable) {
            sb.appendLine("  $pkg package info unavailable: ${t.javaClass.simpleName}")
        }
    }

    private fun appendWindowFacts(context: Context, sb: StringBuilder, root: View?) {
        try {
            sb.appendLine("  density=${context.resources.displayMetrics.density} " +
                    "densityDpi=${context.resources.displayMetrics.densityDpi}")
            if (root == null) {
                sb.appendLine("  status bar window: not attached")
                return
            }
            val lp = root.layoutParams
            val flags = if (lp is WindowManager.LayoutParams) lp.flags else 0
            sb.appendLine("  status bar window: ${root.javaClass.name}")
            sb.appendLine("  hardwareAccelerated=${root.isHardwareAccelerated} " +
                    "FLAG_HARDWARE_ACCELERATED=${flags and FLAG_HARDWARE_ACCELERATED != 0}")
            sb.appendLine("  attached=${root.isAttachedToWindow} size=${root.width}x${root.height}")
        } catch (t: Throwable) {
            sb.appendLine("  window facts unavailable: ${t.javaClass.simpleName}")
        }
    }

    private fun appendReaders(context: Context, sb: StringBuilder, settings: ModuleSettings?) {
        try {
            val airplane = SystemReaders.isAirplaneOn(context)
            val wifi = WifiReader.sample(context, 0, false, false, false)
            sb.appendLine("  wifiEnabled=${wifi.on} wifiActive=${wifi.active} " +
                    "wifiValidated=${wifi.validated} wifiLevel=${wifi.dots}")
            val cells = CellReader.read(context, airplane)
            val choice = settings?.simChoice ?: "auto"
            val picked = SignalMapping.selectCell(
                choice,
                cells.samples,
                cells.defaultDots,
                cells.defaultSub,
                cells.defaultSrc
            )
            sb.appendLine("  cellLevel=${picked.dots} " +
                    "generation=${SystemReaders.networkGeneration(context, airplane, "?")} " +
                    "mobileData=${SystemReaders.isMobileDataEnabled(context)} " +
                    "cellLevels=${cells.samples.map { it.dots }}")
            // Raw evidence: the old labels above stay for the frozen dump contract; these name the
            // values those labels cannot (the raw index, the count, the chosen slot/sub and source).
            sb.appendLine("  cellRaw=${cells.defaultRaw} cellCount=${cells.count} " +
                    "cellMaxIndex=${cells.defaultMaxIndex} cellSlots=${cells.slots} " +
                    "cellSubs=${cells.subs} cellPickedSub=${picked.subscriptionId} " +
                    "cellPickedSlot=${picked.slot} cellSource=${picked.src}")
            // L2-6: the dual-SIM label evidence lives in the module log; the dump lacked it. Null for a
            // single SIM, so the frozen OxygenOS dump is unchanged.
            cellLabelLine(cells, CellReader.lastGenerationDetail())?.let { sb.appendLine("  $it") }
            sb.appendLine("  wifiRssi=${wifi.rssi} wifiCalc5=${wifi.calc5} " +
                    "wifiStockBars=${wifi.stockBars} wifiDots=${wifi.dots} wifiSource=${wifi.source}")
            sb.appendLine("  airplane=$airplane saver=${SystemReaders.isPowerSaveOn(context)} " +
                    "dnd=${SystemReaders.isDndOn(context)}")
        } catch (t: Throwable) {
            sb.appendLine("  readers unavailable: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * The dual-SIM label line the dump adds after `cellRaw`, or null for a single active subscription.
     * Pure seam over [CellReader.labelLine] so the gating is testable without building a dump.
     */
    internal fun cellLabelLine(reading: CellReading, detail: GenerationDetail?): String? =
        CellReader.labelLine(reading, detail)

    /** The `id=` line the frozen parser reads; `measured` is appended without touching the id regexp. */
    internal fun romIdLine(
        id: String,
        label: String,
        measured: Boolean,
        marker: String,
        version: String? = null
    ): String = buildString {
        append("id=$id label=$label measured=$measured")
        if (marker.isNotBlank()) append(" marker=$marker")
        if (!version.isNullOrBlank()) append(" version=$version")
    }

    /**
     * R37 B6: a proof line only while the id set or shade strip was never measured on a device.
     * Measured means read off a device; anything else must stay visibly unverified.
     */
    internal fun adapterProofLine(measured: Boolean, shadeMeasured: Boolean): String? {
        if (measured && shadeMeasured) return null
        val ids = if (measured) "measured" else "unverified"
        val shade = if (shadeMeasured) "measured" else "unverified"
        return "adapter proof: ids=$ids shade=$shade"
    }

    /**
     * R37 B4: the focused, bounded keyguard-strip subtree that sits inside the shade window, as its own
     * section (the shade-window tree may also contain it). Bounded to 200 nodes. Null (no adopted
     * keyguard root) returns an empty string so [collect] omits the section instead of inventing one.
     */
    internal fun keyguardTreeText(view: View?): String {
        if (view == null) return ""
        return buildString {
            appendLine("view tree (keyguard status bar):")
            dumpTree(view, this, 0, intArrayOf(200))
        }
    }

    /** A depth-limited walk: enough to see the strip and its siblings, never the whole window. */
    private fun dumpTree(view: View, sb: StringBuilder, depth: Int) {
        // Unlimited (the historical behaviour): the budget array is never exhausted.
        dumpTree(view, sb, depth, intArrayOf(Int.MAX_VALUE))
    }

    /**
     * [dumpTree] with a node budget. The budget is an array cell so the recursion shares one counter;
     * callers that pass no budget keep the exact old output.
     */
    private fun dumpTree(view: View, sb: StringBuilder, depth: Int, budget: IntArray) {
        if (depth > MAX_TREE_DEPTH || budget[0] <= 0) return
        budget[0]--
        val indent = "  ".repeat(depth + 1)
        sb.append(indent)
            .append(view.javaClass.simpleName)
            .append(" id=").append(idName(view))
            .append(' ').append(view.width).append('x').append(view.height)
            .append(" vis=").append(view.visibility)
        val location = IntArray(2)
        try {
            view.getLocationInWindow(location)
            sb.append(" @").append(location[0]).append(',').append(location[1])
        } catch (_: Throwable) {
        }
        sb.appendLine()
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) dumpTree(view.getChildAt(i), sb, depth + 1, budget)
        }
    }

    private fun idName(view: View): String {
        if (view.id == View.NO_ID) return "-"
        return try {
            view.resources.getResourceEntryName(view.id)
        } catch (_: Throwable) {
            "0x${view.id.toString(16)}"
        }
    }
}