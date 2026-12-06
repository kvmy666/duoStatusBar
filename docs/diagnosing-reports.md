# Diagnosing a Duo Status Bar report

**How to use this file:** take the exact log text from a user report, find the signature below, and follow it to the file and function that owns that decision. Paths are repo-relative; every signature is a literal excerpt (placeholders are `<...>`).

**Scope.** This documents the `r37/logs` branch, where R37-A1 is implemented (`hook/diag/StageTrace.kt`, `hook/diag/HostFacts.kt`). Build 152 reports lack the `(R37-A1)` lines; do not treat their absence as a failure. Where R37-A1 **replaced** a build-152 signature, the old form is noted next to the current one.

---

## 1. What a report is made of

| File | Content |
|---|---|
| `diagnostics.txt` | `Duo Status Bar diagnostics`, then `report completeness:`, `user message:`, `settings:`, `module load:`, `module: <status>`, `history:`, `=== per-piece status ===`, `=== app environment ===`, `=== auto report ===`, then the module's full diagnostic dump, then the `===== device capture =====` tail. |
| `diagnostics-dump.txt` | The module dump alone (same text embedded in `diagnostics.txt`). Present when the app has a dump. |
| `module-log.txt` | The module's own recent log (`L.recentText()`), copied out of the dump's `=== module log (from the module, no root needed) ===` section. Falls back to `[app-process log; module log not present]` when the dump has no module log. |
| `logcat.txt` | The app-side privileged capture (`RootCapture.render()`): the `=== logcat (DuoSB) ===`, `=== logcat (framework, module lines) ===`, LSPosed-log, safe-mode, crash/tombstone, `systemui view hierarchy` and `systemui windows` sections. The file name is historical; it is the whole capture, not only logcat. |
| `manifest.json` | `schema=duo-report/1`, `appVersion`, `buildType`, `installId`, `device`, `adapter` (id/measured/marker/...), `entries` (which files are present), `completeness` (section -> state). |
| `screenshot.png` | Optional; only when the caller attached one. |

**Where the module dump comes from.** `HookReporter.reportDiagnostics` (`hook/HookReporter.kt:reportDiagnostics`) calls `Diag.collect` (`hook/Diag.kt:collect`), appends the module ring as `=== module log (from the module, no root needed) ===` (`buildDiagnosticDump`), then sends it with `DuoSettingsClient.reportDump` (`hook/DuoSettingsClient.kt:reportDump`). The module log therefore rides inside the dump even on a device where the app cannot run `su` to read LSPosed's log file.

`Diag.collect` sections, in order: `build:`, `rom adapter:`, `systemui:`, `window:`, `container probes (id -> view):`, `role locator (unmeasured-ROM fallback):`, `view tree (status bar window):`, extra `view tree (<surface>):` blocks, `readers:`, `module:`. A detached bar prints `!!! CAPTURE INCOMPLETE ...` instead of pretending the probes are empty for another reason.

---

## 2. Report fields (read these first)

| Field | Literal | Where |
|---|---|---|
| ROM fingerprint | `build: fingerprint=<fp> display=<display> incremental=<inc> securityPatch=<patch>` | `ui/LogReporter.kt:appEnvironment`; the dump repeats `build:` / `DISPLAY=` / `INCREMENTAL=` |
| Module/app version | `versions: app=<code> hook=<code/unknown> match=<yes/no>` | `diagnostics/ReportCompleteness.kt:ReportFacts.perPieceStatus`; dump `version: <name> (code <n>, debug=<bool>)`; status `hookCode=<n>` |
| Frozen owner | `features: owner=<none/duo/ios> renderer=<rive/canvas> stage=<0/1/2> override=<none/0/1/2> rev=<n> active=... shared=...` + `modePending=<off/duo/ios>` + `mode change pending restart: frozen=<owner> requested=<owner> rev=<n>`; this branch also prints the dump `mode: frozen=<owner/off> requested=<owner/off>` and the module-log `mode frozen owner=<owner> rev=<n>` | `hook/FeatureSet.kt:featureLogLine`; `hook/HookReporter.kt:hookStatusText`; `hook/DuoHook.kt:frozenFeatures`; `hook/Diag.kt` |
| Renderer + reason | `... · renderer=<Rive/Canvas> · rendererReason=<token>` (status); `duo renderer=<rive/canvas> reason=<token>` (log); `rendererReason=<token>` (dump) | `hook/HookReporter.kt:hookStatusText`; `hook/DuoRuntime.kt:noteRenderer`; `hook/Diag.kt` |
| Stopping stage | `duo attach: attached=<true/false/pending> stage=<n> renderer=<...> owner=<...> root=<app-settings/adb-override (...)/default (provider unreachable)> provider=<ok/unreachable>` (per-piece); the dump lines `attach: stage=<stage> state=<stop/retry> candidate=<Class#id/-> size=<WxH/-> reason=<token>` and their per-piece copies under `attach stage:` (see §3I) | `hook/diag/StageTrace.kt`; `diagnostics/ReportCompleteness.kt:ReportFacts.perPieceStatus` |
| Per-row host | `v3 attach: surface=...` (iOS/v3 rows); `duo host: ...` / `duo row: ...` (dump) with per-piece `duo row:` copies | `hook/v3/IosV3Engine.kt:emitProof`; `hook/diag/HostFacts.kt`; `diagnostics/ReportCompleteness.kt:ReportFacts.perPieceStatus` |
| Surface trees | `=== systemui view hierarchy (raw) ===` / `systemui view hierarchy`; `=== systemui windows (raw) ===` / `systemui windows`. `SurfaceCapture.script` runs `dumpsys activity service <systemUi>/.SystemUIService`, with one bounded fallback to `dumpsys activity service <systemUi>` when the first prints no `View Hierarchy:` block; both are read-only and bounded. | `diagnostics/SurfaceCapture.kt`; fed by `RootLogs` |
| Module load | one of `module load: <ts>`, `never (...)`, `unknown (...)`, `<ts> (last load; module not running now)`, `<ts> (heartbeat)`, `update installed; System UI still runs <old>; restart ...` | `ui/LogReporter.kt:moduleLoadLine` |
| Completeness | `section=<name> state=<present/empty/unreadable/skipped/missing> reason=<why>` | `diagnostics/ReportCompleteness.kt` (`REQUIRED` list) |

The per-piece `duo attach:` line is the current report's stopping-stage summary. If `root=default (provider unreachable)`, read group B before anything else.

---

## 3. Failure signatures

### A. Process gate and install

| Signature | Meaning | Fix here |
|---|---|---|
| `skipped process=<process> pkg=<pkg>` | LSPosed loaded the module into a process that is not System UI. The module did nothing, by design. | `MainHook.kt:handleLoadPackage` + `SystemUiProcess.kt:isTarget` |
| `skipped duplicate process=<process> pkg=<pkg> (already installed pid=<pid>)` | A second class-loader load in the same process; the first load owns the install. | `MainHook.kt:handleLoadPackage` (`ProcessState.claimInstall`) |
| `MainHook step: target matched - installing DuoHook` | Process gate passed; install started. Absent means `skipped ...`. | `MainHook.kt:handleLoadPackage` |
| `MainHook step: DuoHook.install completed` | Install returned. Absent after "target matched" means an exception below. | `MainHook.kt:handleLoadPackage` |
| `MainHook.handleLoadPackage FAILED(stack) -> <Class>: <msg>` + `  at <frame>` | The top-level install threw; up to 8 frames follow, emitted once per `where`+exception class. `(R37-A1)`; build 152 printed `FAILED -> <Class>: <msg>` with no frames. | `MainHook.kt:handleLoadPackage` catch -> `L.stack` |
| `install step: <window-hook/app-hook/adopt-existing/start-existing/bootstrap/done>` | Last completed install step. The first missing step names where install stalled. | `hook/DuoHook.kt:install` |
| `Application.onCreate hook installed on <Class>` | The Application hook landed for that class. Absent for all three names means the late-adoption path must carry the attach. | `hook/DuoHook.kt:hookApplication` |
| `no Application context after <N> attempts - waiting for the status-bar window` | Bootstrap exhausted its context attempts; the module is waiting for the window hook. Not fatal, but nothing is installed yet. | `hook/DuoHook.kt:bootstrap` |

### B. Settings, provider and mode freeze

| Signature | Meaning | Fix here |
|---|---|---|
| `stage <0/1/2> (adb override)` | A developer `duo_statusbar_stage` override is in force; the provider was not read and the last good snapshot is untouched. | `hook/DuoGuard.kt:session` (override branch) |
| `settings unreachable - keeping last good snapshot (rev <N>)` | The provider/bridge did not answer; the previous authoritative snapshot is still in force. Not "off" (C11). | `hook/DuoGuard.kt:session` (`SettingsSource.LAST_GOOD`) |
| `no settings yet - waiting for the provider/bridge` | No authoritative answer has ever arrived in this process. | `hook/DuoGuard.kt:session` (`SettingsSource.NONE`) |
| `settings provider unreachable (attempt <n>/<N>) - retrying` | Boot gate is inside its bounded fast retry. | `hook/DuoHook.kt:enable` |
| `settings provider unreachable - not off; re-reading in <ms> ms (no System UI restart)` | The slow gate retry is queued; the module did not latch off. | `hook/DuoHook.kt:scheduleGateRetry` |
| `stage <N> (app settings rev <R>, enabled=<bool>, engine=<engine>)` | Authoritative app settings applied; the number is the applied stage and `rev` is the settings revision. | `hook/DuoGuard.kt:session` |
| `stage <N> (iOS mode on - Duo element off)` | iOS is the owner; the Duo element is intentionally suppressed. | `hook/DuoGuard.kt:session` |
| `mode change pending restart: frozen=<owner> requested=<owner> rev=<R>` | A new authoritative request differs from the owner frozen at process start; the runtime stays on `frozen` until System UI restarts. | `hook/DuoHook.kt:frozenFeatures` + `hook/ModeFreeze.kt:decide` |
| `mode frozen owner=<owner> rev=<R>` | `(R37-A1)` frozen-owner line, emitted once per real freeze (module log); the dump repeats it as `mode: frozen=<owner> requested=<owner>`. | `hook/DuoHook.kt:frozenFeatures`; `hook/Diag.kt` |
| `gated off by an authoritative settings answer - shared hooks stay installed; enable in the app (live, no System UI restart)` | An authoritative answer turned both owners off; no runtime starts, but the hooks remain so a live enable can work. | `hook/DuoHook.kt:enable` (`BootGate.LATCHED_OFF`) |
| `application ready: <pkg> (stage <N>)` + `ios mode on - Duo element suppressed` | The gate proceeded with that context and owner. Absent means the gate did not proceed. | `hook/DuoHook.kt:enable` |
| `attach: stage=settings state=retry candidate=- size=- reason=provider_unreachable` / `... reason=no_answer` / `attach: stage=settings state=stop candidate=- size=- reason=schema_rejected` | `(R37-A1)` settings stage. `provider_unreachable` = LAST_GOOD (last good snapshot kept), `no_answer` = NONE (no authoritative answer yet), `schema_rejected` = REJECTED. No View is passed, so candidate/size are always `-`. | `hook/DuoGuard.kt:session` -> `StageTrace.retry`/`stop` |

### C. Window and attach

| Signature | Meaning | Fix here |
|---|---|---|
| `status bar window found: <Class>` | The `WindowManagerImpl.addView` after-hook saw a `TYPE_STATUS_BAR` window; attach is scheduled. | `hook/DuoHook.kt:hookWindowManagerAddView` |
| `existing status bar window found: <Class>` | Late injection: the window existed before the module, read back from `WindowManagerGlobal.mViews`. | `hook/DuoHook.kt:adoptExistingWindows` |
| `existing status bar window adopted: <Class>` | The cached root was detached and a live status-bar window replaced it. | `hook/DuoHook.kt:liveStatusBarRoot` |
| `keyguard/shade window found: <Class> (FR-03b)` / `keyguard/shade window replaced: <Class> (FR-03b)` | The shade/keyguard window was captured for the first time, or a later window replaced the dead one. `replaced` must be followed by re-resolved keyguard/header roots. | `hook/DuoHook.kt:adoptShadeWindow` |
| `attach #<N>: status-bar window not attached yet - retrying` | The scheduled attach found no attached bar root; the bounded budget continues. Logged once per process to avoid flooding. | `hook/DuoHook.kt:scheduleAttach` |
| `Duo attached on attempt <N>` | The Duo runtime attached. If this is absent and no `giving up` follows, inspect the stage trace / provider. | `hook/DuoHook.kt:scheduleAttach` |
| `giving up after <N> attempts - status bar left untouched` | The attach budget is exhausted; the stock bar is intact and the failure dump is sent. | `hook/DuoHook.kt:scheduleAttach` |
| `attach: stage=window_hook state=stop candidate=- size=- reason=addview_hook_failed` | `(R37-A1)` the `addView` hook itself could not be installed; no View is passed. | `hook/DuoHook.kt:hookWindowManagerAddView` -> `StageTrace.stop`; `L.stack("DuoHook hook addView", ...)` |
| `attach: stage=attach state=stop candidate=- size=- reason=attempts_exhausted` | `(R37-A1)` structured form of `giving up after ...`; no View is passed. | `hook/DuoHook.kt:scheduleAttach` -> `StageTrace.stop` |
| `attach: stage=bootstrap state=stop candidate=- size=- reason=no_context` | `(R37-A1)` bootstrap exhausted its context attempts; no Application or status-bar context. | `hook/DuoHook.kt:bootstrap` -> `StageTrace.stop` |
| `attach: stage=duo_attach state=stop candidate=- size=- reason=attach_throw` | `(R37-A1)` `DuoRuntime.attachNow` threw; also emits `L.stack("DuoRuntime.attachNow", ...)`. | `hook/DuoRuntime.kt:attachNow` catch |

**Ledger recovery.** `StageTrace.clear(<stage>)` removes a recovered stage (size/gate/root/attach/bootstrap) from the ledger, so a `state=stop` line means it was still stopped at dump time. The once-per-`stage|state|reason` gate survives `clear`, so the same stop cannot re-flood the log.

### D. Host discovery, seat and size

| Signature | Meaning | Fix here |
|---|---|---|
| `container <id> -> <Class/null>` | A ROM-adapter container id probe; `null` means the id exists nowhere in this window. | `hook/ContainerFinder.kt:findStatusIconsHost` |
| `container <id> is GONE - skipping it (likely a legacy/Compose strip)` | The id resolved but is a dead legacy strip; the finder moved on. | `hook/ContainerFinder.kt:findStatusIconsHost` |
| `container id not found (tried <ids>) - using the strip around battery/status icons: <Class>` | No adapter id worked; the anchor walk found the strip. This is the unmeasured-ROM path. | `hook/ContainerFinder.kt:findStatusIconsHost` / `stripAroundAnchors` |
| `strip resolved by role: <Class> (adapter ids unresolved)` | Ids and anchors failed; the role scan found a battery/status-icon ancestor. | `hook/ContainerFinder.kt:findStatusIconsHost` / `roleScan` |
| `no container id resolved (tried <ids>) - status bar left untouched` | No strip at all; the module refuses to inject. The dump's `role locator` and surface tree are the evidence to add an adapter. | `hook/ContainerFinder.kt:findStatusIconsHost` |
| `duo host: stage=duo_host_<surface> state=<found/not_found> candidate=<Class#id> size=<WxH> row=<Class#id> reason=<root_missing/no_battery_row/none>` | `(R37-A1)` one line per surface: the host/row found (or why not). `not_found` + `no_battery_row` means row discovery; `root_missing` means the surface root was absent. | `hook/DuoRuntime.kt:discoverRows` / `adopt`; `hook/v3/IosV3RowDiscovery.kt` -> `HostFacts.hostLine` |
| `duo row: surface=<surface> host=<Class#id> size=<WxH> seat=<WxH> draw=<n> container=<Class#id>` | `(R37-A1)` the adopted row's host, pinned seat, draw count and container. `draw=0` after a visible frame points at the host gate/renderer. | `hook/DuoRuntime.kt:adopt`/`resizeAdoptedRows` -> `HostFacts.rowLine` |
| `duo size: stage=duo_size state=ready side=<px> height=<px> base=<px> cap=<px> owner=<home/provisional>` | `(R37-A1)` the one size owner: side/height derived from the home slot base and capped by the bar height. | `hook/DuoRuntime.kt:captureSizeOwner`/`recomputeSize` -> `HostFacts.sizeLine` |
| `attach: stage=duo_size state=retry candidate=<Class#id> size=<WxH> reason=base_zero` | `(R37-A1)` the home slot (or the provisional first row when there is no home row) measured 0 width/height; a View is passed, so candidate/size are real. | `hook/DuoRuntime.kt:captureSizeOwner` (home and provisional sites) -> `StageTrace.retry` |
| `attach: stage=duo_size state=stop candidate=<Class#id> size=<WxH> reason=no_side` | `(R37-A1)` no host could be sized (`sidePx <= 0`), so Duo will not adopt a row. | `hook/DuoRuntime.kt:adopt` -> `StageTrace.stop` |
| `attach: stage=duo_host_gate state=stop candidate=<Class#id> size=<WxH> reason=register_refused` | `(R37-A1)` `HostGateRegistry.register` returned false for this host (candidate is the host). | `hook/DuoRuntime.kt:adopt` -> `StageTrace.stop` |
| `attach: stage=host_gate state=stop candidate=<Class#id> size=<WxH> reason=unavailable` | `(R37-A1)` the process measure hooks are not installed, so the gate refuses every host; candidate is the refused view. | `hook/v3/HostGateRegistry.kt:register` -> `StageTrace.stop` |
| `attach: stage=host_gate state=stop candidate=- size=- reason=measure_failed` | `(R37-A1)` `setMeasuredDimension` threw; also emits `L.stack("HostGateRegistry.measure", ...)`. | `hook/v3/HostGateRegistry.kt:noteMeasureFailure` |
| `attach: stage=host_gate state=stop candidate=- size=- reason=install_failed` | `(R37-A1)` the measure/layout hooks did not install; also emits `L.stack("HostGateRuntime.install", ...)`. | `hook/v3/HostGateRegistry.kt` install path |
| `v3 host: unavailable` | Existing one-shot warning behind `reason=unavailable`: the process hooks are not installed, so the gate refuses every host. | `hook/v3/HostGateRegistry.kt:register` (`available()`) |
| `v3 host gate: install failed <Class>` | Existing one-shot warning behind `reason=install_failed`: the measure/layout hooks did not install. | `hook/v3/HostGateRegistry.kt` (install path) |
| `duo attach: <Class>: <msg>` | The attach pass threw; the stock bar stays. The stage trace names the step when present. | `hook/DuoRuntime.kt:attachNow` catch |
| `duo surfaces partial=unverified` | Row/surface discovery did not prove every expected surface; not a failure by itself, but the missing surface is the one to inspect. | `hook/DuoRuntime.kt` (surface registry check) |

### E. Draw and renderer

| Signature | Meaning | Fix here |
|---|---|---|
| `v3 host draw: surface=<label> calls=1 lastPx=<WxH>` | The first real draw of a registered host (not a registration). `lastPx` is the size the gate actually drew. | `hook/v3/HostGateRegistry.kt:recordDraw` |
| `duo renderer=rive reason=offscreen` | The offscreen Rive sink is the renderer; `offscreen` is the only Rive reason. | `hook/DuoRuntime.kt:noteRenderer` (`syncRive`) |
| `duo renderer=canvas reason=<token>` | Canvas fallback. Tokens: `engine_canvas` (engine setting), `split_indicators` (split mode), `init_failed` / a flattened `<Class>_<message>` (Rive creation/init threw), `failed` (latched `DuoRiveState` reason). | `hook/DuoRuntime.kt:noteRenderer`/`syncRive`/`latchRiveFailure`; `RiveInit.kt` |
| `Rive runtime ready: defaultRendererType=<n>` | Native bootstrap pinned the renderer type. Absent means `RiveInit` did not finish. | `RiveInit.kt:finishInitialisation` |
| `native loaded: <lib.so>` | Each native library loaded by absolute path. Absent with `native <lib>: ...` or `no .so files in ...` means packaging/ABI, not the scene. | `RiveInit.kt` (load loop) |
| `native <lib>: <Class>: <msg>` / `no .so files in <dir>` | A library failed to load, or the module's native dir has none. | `RiveInit.kt` |
| `Rive refused: <N> failed attempts recorded - clear with: adb shell settings put global duo_statusbar_rive_attempts 0` | The crash breaker latched; the process is on Canvas until the counter is cleared. | `hook/DuoGuard.kt:riveAllowed` |
| `Rive attempts stale (<s>s old) - clearing the breaker and trying Rive again` | A full counter was old enough to be stale; the breaker re-armed. | `hook/DuoGuard.kt:riveAllowed` |
| `attach: stage=rive state=stop candidate=- size=- reason=init_throw` and `... reason=breaker_<N>` | `(R37-A1)` `init_throw` = `RiveInit.ensure` threw (also `L.stack("RiveInit.ensure", ...)`); `breaker_<N>` = the crash breaker latched with N recorded attempts. No View is passed. `syncRive`/`latchRiveFailure` emit only `duo renderer=canvas reason=...`, not a StageTrace line. | `RiveInit.kt:ensure`; `hook/DuoGuard.kt:riveAllowed` |

### F. iOS v3 rows

| Signature | Meaning | Fix here |
|---|---|---|
| `v3 attach: surface=<home/keyguard/shade/qs> row=<Class> header=<Class#id> container=<Class#id> battery=<Class> id=<entry> index=<n> route=<host/view/...> reason=<token> hide=battery:<route>,wifi:<route>,mobile:<route>,data:<route> hideReason=battery:<token>,wifi:<token>,mobile:<token>,data:<token> tint=<receiver/...> capsule=<host/...> reasserts=<n> beta=<on/off> creations=<n> verdict=<ok/pending:unmeasured/failed:<reason>>` | One proof line per surface/creation. `verdict=ok` requires attached + measured + no hide failure; `pending:unmeasured` is not success and not failure; `failed:<reason>` names the real refusal. `creations>1` means a repeated attach rebuilt a block. | `hook/v3/IosV3Proof.kt:line`; emitted from `hook/v3/IosV3Engine.kt:emitProof` |
| `v3 attach: none surface=<surface> reason=<token>` | The surface refused to attach. Typical reasons: `no_battery_row`, `no_battery_node`, `no_keyguard_row`, `no_shade_battery`, `shared_with_shade`. | `hook/v3/IosV3Engine.kt:refuseAttach` |
| `v3 engine: refused reason=<token>` | Engine start/attach refusal before a surface exists. | `hook/v3/IosV3Engine.kt:refuse` |
| `attach: stage=v3_root_home state=stop candidate=- size=- reason=root_missing` | `(R37-A1)` the HOME root was not found; no v3 engine can start. | `hook/v3/IosV3Runtime.kt:attachPass` root loop -> `StageTrace.stop` |
| `attach: stage=v3_root_<surface> state=stop candidate=- size=- reason=no_window_root` / `... reason=root_lookup_throw` | `(R37-A1)` `DuoHook.v3Root` found no ViewGroup root (`no_window_root`) or the lookup threw (`root_lookup_throw`) for HOME/KEYGUARD/SHADE/QS. A different emitter from the runtime's `v3_root_home/root_missing`. | `hook/DuoHook.kt:v3Root` -> `StageTrace.stop` |
| `attach: stage=v3_rows_shade state=stop candidate=- size=- reason=no_shade_battery` / `attach: stage=v3_rows_qs state=stop candidate=- size=- reason=no_battery_row` | `(R37-A1)` the shade/QS battery rows were not found. | `hook/v3/IosV3Runtime.kt:attachShadeWindow` -> `StageTrace.stop` |
| `attach: stage=v3_host_<surface> state=stop candidate=- size=- reason=<engine snapshot reason|no_attach>` | `(R37-A1)` the legacy surface attach neither attached nor applied; the reason is the engine snapshot's `reason`, or `no_attach` when blank. | `hook/v3/IosV3Runtime.kt:attachSurfaceLegacy` -> `StageTrace.stop` |
| `attach: stage=v3_attach state=stop candidate=- size=- reason=attach_pass_throw` | `(R37-A1)` `IosV3Runtime.attachPass` threw; also emits `L.stack("IosV3Runtime.attachPass", ...)`. | `hook/v3/IosV3Runtime.kt:attachPass` catch |
| `attach: stage=v3_attach state=stop candidate=- size=- reason=attach_throw` | `(R37-A1)` `DuoHook.v3Attach` threw; also emits `L.stack("DuoHook.v3Attach", ...)`. | `hook/DuoHook.kt:v3Attach` catch |
| `v3 host create: row=<Class#id> surface=<surface> count=<n>` | A v3 block/host was created for that row; `count>1` is an honest reattach. | `hook/v3/IosV3Runtime.kt:noteHostCreated` |
| `v3 role: row=<Class#id> role=<home/keyguard/shade/qs> evidence=keyguard=<bool>,qs=<bool>,shade=<bool>,visible=<bool>` | The row's role changed; the evidence tokens say why. A row stuck on the wrong role attaches the block to the wrong surface. | `hook/v3/IosV3Runtime.kt:updateRole` |
| `v3 hide: surface=<surface> piece=<battery/wifi/mobile/data> route=<hold/ignored_slots/view/blacklist/compose> state=<proven/failed/narrowed> reason=<token> ...` | One hide decision. `state=narrowed` is a fallback note, never a proven hide; `failed` carries the refusal (`airplane_refused`, hold `not_zero`, ...). Extra fields vary by route (`slots=`, `widthBefore=`, `widthAfter=`, `container=`). | `hook/v3/IosV3HideRoute.kt` (route functions); `hook/v3/IosV3Hide.kt` (blacklist) |
| `v3 hide row: row=<Class#id> surface=<surface> slots=<slot,slot> applied=<yes/no> containerWidth=<n>` or `... applied=no reason=<token>` | The visibility-independent row hide. `applied=yes` with `containerWidth=0` is pending width, not a success; `applied=no` names the refusal. | `hook/v3/IosV3HideRoute.kt:IosV3RowIgnoreOutcome.line` |
| `ios verdict: family=<token> route=<v3/v2/n/a> beta=<on/off> v3SharedShadeQs=<true/false> device=<token> surfaces=<...> hide=<...> pieces=<...> doubled=<...> blanks=<...> readers=wifi:<...>,cell:<...>,battery:<...>,label:<...> tint=<ok/missing/na> reason=<token>` | One line per run. `device=no_evidence` / `reason=...` is the summary; `surfaces=` and `hide=` say which part failed. `install=<id>` may be appended. | `hook/diag/IosDiagFormat.kt:verdict` |

These StageTrace stops are failure-only; a healthy/replay run prints no `attach: stage=v3_*` line.

### G. Restart

| Signature | Meaning | Fix here |
|---|---|---|
| `restart requested by the app (reason=<reason>) - restarting System UI` | The module received the restart broadcast and will kill its own process. The reason is the button/screen that asked. | `hook/DuoHook.kt:hookSettingsChanges` |
| `restart ignored (debounced, <ms> ms since last request)` | A second request inside `RESTART_DEBOUNCE_MS`; it was dropped. Emitted by both the app and the module. | `hook/DuoHook.kt:hookSettingsChanges`; `ui/DuoSettingsScreen.kt:restartSystemUi` |
| `restart failed: <reason>` | The in-module kill threw, or the app's root route failed and no Shizuku fallback was available. | `hook/DuoHook.kt:hookSettingsChanges`; `ui/DuoSettingsScreen.kt:restartSystemUi` |
| `root restart failed: <reason>` / `root restart failed: <reason>; trying Shizuku` / `shizuku restart refused: <line>` | Root could not restart System UI; the app is trying Shizuku or naming its refusal. | `ui/DuoSettingsScreen.kt:restartSystemUi`; `RootLogs.kt:restartSystemUiDetailed` |

### H. Signal (A4 — after merge; not in this worktree)

The r37/signal lane (`62d2afe`) emits exactly one line per change from `CellReader.logMap`; it is not in this worktree (emitted by r37/signal after merge):

`cell map sim=<slot> stock=<b>/<N> src=<…> service=<bool> dots=<d>`

Concrete variant in that lane:

`cell map sim=<default|0|1> stock=<b>/<N> src=<platform-vendor|platform> service=<true|false> dots=<0..4>`

| Field | Meaning |
|---|---|
| `sim` | The line's label: `default` for the aggregate/default read, otherwise the SIM slot index (`0`, `1`). The user's `auto/sim1/sim2` choice is on the separate `cell pick sim=<choice>` line. |
| `stock` | `b` = the bar index the vendor/platform actually draws; `N` = that icon set's level count (4 or 5). |
| `src` | `platform-vendor` when the vendor level pair was used (four-bar icon, no inflate); `platform` when the AOSP mirror (`getLevel + carrier-config inflate`) was used. |
| `service` | Platform in-service boolean (`voice`/`data` registration state). |
| `dots` | The Duo/iOS dots drawn from that stock pair. |

A disagreement (`stock=4/4` but `dots=2`, or `service=false` with lit dots) is a mapping bug in `hook/CellReader.kt` / `hook/SignalMapping.kt` (`CellReader.logMap`, `SignalMapping.stockFromInputs`, `SignalMapping.dotsForStockBars`). Those files belong to r37/signal; do not edit them from a logs/parity/battery lane. Report the line, not a guess.

### I. Per-piece summary lines in `diagnostics.txt`

`ReportFacts.perPieceStatus` (`diagnostics/ReportCompleteness.kt`) prints these from a trusted dump:

| Summary line | Dump source / missing form |
|---|---|
| `renderer reason: <token>` | status `rendererReason=`, then dump `rendererReason=`; missing `renderer reason: missing:no renderer reason (not Canvas or old build)` |
| `mode freeze: frozen=<owner> requested=<owner>` | the dump's `mode: frozen=... requested=...`; missing `mode freeze: missing:no mode freeze line in dump (pre-freeze, off, or old build)` |
| each `attach: ...` line (max 8) | the StageTrace lines; none `attach stage: missing:no stopping stage recorded (module healthy or old build)`; overflow `attach stage: truncated:<n> more line(s)` |
| each `duo host:` / `duo row:` line (max 10) | the Duo host/row lines; none `duo row: missing:no duo host/row line in dump (Duo inactive or old build)`; overflow `duo row: truncated:<n> more line(s)` |

On `NEEDS_RESTART` or a stale dump, the report prints the live form instead: `renderer reason:` from the live status (missing `renderer reason: missing:no renderer reason in live status`), `mode freeze: frozen=<status owner> [requested=<modePending>] (live status)`, and `attach stage: missing:<why>` / `duo row: missing:<why>`. The `why` is exactly `stored dump is from the previous build; restart System UI to load this build` (`NEEDS_RESTART`) or `stored dump is from <build>; per-piece facts belong to that build` (stale dump). `duo size:` stays in the dump only, never the summary.

---

## 4. Read a report in 60 seconds

1. **Module load.** `module load:` and `module state:` in `diagnostics.txt`. `never (...)` / `module not running now` means stop: this is LSPosed enable/scope, not a drawing bug.
2. **Version.** `versions: ... match=no` means the app and the running module are different builds; read the dump's `version:` before trusting per-piece facts.
3. **Frozen owner.** `features: owner=...` (dump/module log), `modePending=...` (status), `mode change pending restart: ...`. `modePending` explains "I changed it and nothing happened".
4. **Stage source/provider.** `duo attach: ... root=... provider=...` or `module:` -> `stageSource=` / `provider=`. `default (provider unreachable)` sends you to group B, not to the host finder.
5. **Stopping stage.** `attach: stage=... state=stop ... reason=...` when present; the ledger is current at dump time, and `StageTrace.clear` drops a recovered stage. Otherwise the last `install step:` / `attach #N` / `giving up` line. That stage owns the next file to read.
6. **Per-surface hosts.** `v3 attach: ...` for iOS, `duo host: ...`/`duo row: ...` for Duo, `container ...` / `no container id resolved` for discovery. A missing surface names the surface, not "the module".
7. **Renderer.** `duo renderer=... reason=...`, `Rive refused: ...`, `Rive runtime ready: ...`, `native loaded: ...`. Canvas with a reason is a deliberate fallback, not a missing attach.
8. **Hide/verdict.** `v3 attach: ... verdict=...`, `v3 hide: ...`, `v3 hide row: ...`, `ios verdict: ...`. `pending:unmeasured` is not a failure; `failed:<reason>` is.
9. **Surface trees.** Only now read `systemui view hierarchy` / `systemui windows`. The capture runs `dumpsys activity service <systemUi>/.SystemUIService` and falls back once to the bare package. They are the vendor's own tree and exist even when the module never attached, when root or Shizuku can run `dumpsys`; if not, the completeness header says `state=unreadable` (or `skipped`) with the reason. Use the trees to write/fix a `RomAdapter`.

---

## 5. Privacy rules for anything added to this doc or the report

- Never print or ask for a phone number, IMSI/ICCID, SSID/BSSID, carrier/operator name, account name, email, MAC, serial, or notification text. `diagnostics/Redact.kt` removes labelled values (`ssid=`, `carrierName=`, `text=`, ...) and phone/IMEI/email/MAC shapes; labels survive as `[redacted]` so the reader still knows which field was removed.
- `contentDescription` is never copied raw. `hook/diag/IosSanitize.kt:contentDescription` keeps only the fixed status vocabulary (`mobile`, `signal`, `bars`, `wifi`, `battery`, `percent`, `charging`, `service`, `sim`, `roaming`, `airplane`, ...) and a 0..100 number next to `%`/`bars`; everything else becomes `none` or is dropped.
- View tokens are class + resource entry name (`Class#id`) or `Class#0x<hash>` (`hook/diag/HostFacts.kt:viewToken`); never a package path, view text, tag or description.
- `SurfaceCapture` prints a slot only as `slot='<lowercase/underscore token>'`; a package, URL or email-like value never matches. It names a custom class only when the line carries `slot=`, `visibleState=`, or `viewString=` evidence, so free text cannot become a class name.
- When a signature is missing from the report, write `UNVERIFIED` and name the probe needed; do not invent an emitter or infer a vendor from a model name.
