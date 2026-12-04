# ROM contract — what the refactor must not change

Duo is a status-bar module that has to attach, hide icons and draw on ROMs we cannot test. Every
ROM-specific fix so far came from a user's **diagnostic dump**, so the probes, the hide logic and the log
strings are the product's contract. Refactors are **behavior-freezing**: they may move code, name things
better and add tests, but they must not change any of the following.

## Frozen surface

1. **Log strings and the `DuoSB` tag.** The diagnostic dump and the compact status line are what we fix
   ROMs from. No rewording, reordering, merging or removing. New lines may be added only inside the
   existing sections, and never on the attach/hide path.
2. **Container probe order.** `RomAdapter.containerIds` order (a measured profile from
   `assets/rom-profiles.json` is accepted first, but only when `measured`), then `stripAroundAnchors`
   (`batteryId`, `statusIcons`, `status_icons`, `system_icons`), then the additive `roleScan`
   (lowest common ancestor of the battery view and the `StatusIconContainer`), then
   `chooseElementParent`, `findComposeIconView`, `findBar`, `findShadeIconsArea`. `roleScan` runs
   only after the id and anchor paths fail, so a ROM that resolved before is unchanged.
3. **Reflection targets and their exact names/values.** `ActivityThread.mInitialApplication`,
   `mBoundApplication.appContext` (and **never** `mSystemContext` — its package is `android`, which the
   provider rejects), `WindowManagerGlobal.mViews` / `mView`, window types `2000`/`2040`,
   `TelephonyManager.createForSubscriptionId`, `StatusBarIconView.getSlot`/`getSlotTag`, and the v3
   icon-container ignore list (`mIgnoredSlots`/`ignoredSlots`, `addIgnoredSlot`/`addIgnoredSlots`,
   `removeIgnoredSlot`/`removeIgnoredSlots`, `setIgnoredSlots`, `visibleState`/`mVisibleState`).
4. **Hooked class names.** `android.app.Application`, `com.android.systemui.SystemUIApplication`,
   `com.android.systemui.MiuiSystemUIApplication`, `android.view.WindowManagerImpl.addView`,
   `com.android.systemui.statusbar.phone.StatusIconContainer`,
   `com.android.systemui.statusbar.views.MiuiStatusIconContainer`, `ShadeHeaderController`, `ViewStub`,
   `StatusBarIconView.onDarkChanged` / `setIconColor`.
5. **Hiding semantics.** `GONE` + 0×0 for replaced icons; `INVISIBLE` (keep layout) for the measured
   anchor; never hide a strip the element is not drawing in; `restore()` puts everything back exactly.
   v3: VIEW/COMPOSE hide the visible leaf with `GONE` and restore its exact visibility; IGNORED_SLOTS
   also `GONE`s the leaf as the immediate safety net but hides through the container's own ignore list so
   the container can reclaim width; HOLD keeps the battery `VISIBLE` and measures it 0×0, never `GONE`.
6. **Stage precedence.** `duo_statusbar_stage` (adb override) → app settings → off. Keys unchanged.
7. **Settings provider contract.** Authority `io.github.kvmy666.duostatusbar.settings`, and the column set
   and order in `DuoPrefs.COLUMNS` / `DuoSettingsProvider.rowFor`. `COLUMNS` is 155 columns: 77
   `PORTRAIT_COLUMNS` + 76 `LANDSCAPE_COLUMNS` (landscape repeats portrait under the `land_` prefix,
   except `COL_REVISION`, which is shared) + `wire_schema`/`install_id` appended at 153/154.
   `DuoPrefs.WIRE_SCHEMA = 2`. The bridge (`DuoPrefs.BRIDGE_COLUMNS`, `SettingsBridge`) keeps the wire
   metadata fixed at index 107/108 and appends the v3 portrait+landscape pairs at 109..154; an older
   module sees schema 2 at bridge index 107 and rejects the push. The app and module ship in one APK, so
   the order only changes when both sides change together, and the old `COL_NETWORK_ONLY` key is still
   written for backward compatibility. Portrait column order may not be reordered without a matching
   migration.
8. **Rive.** `DuoBinder` property names and `PROPERTY_COUNT`, `scene.rml` binds, and
   `app/src/main/res/raw/duo.riv` must equal the scene build (CI `cmp`). The baseline after PR #11 adds
   the split groups (`ringGroup`, `indicatorsGroup`, `cellGroup`), the raised-percentage bind
   (`percentY`), the DND-dot moons (`moon1..4Opacity/Scale`, `centerMoonOpacity/Scale`), and the
   download wash (`downloadLeftEnd`, `downloadLeftOffset`, `downloadRightEnd`, `downloadRightOffset`,
   `downloadOpacity`, `downloadColor` — opacity 0 is the idle ring). Its optional linear-gradient
   variant adds `downloadGradientOpacity`, five colour/stop pairs, and four start/end coordinates;
   Kotlin keeps the solid and gradient opacities mutually exclusive. While a download asks for its
   percentage label, `percentText` is that progress and the gap opens even if the battery percentage
   is off. The
   `DuoPart` enum (`ALL` / `RING` / `INDICATORS`) selects which groups a surface draws. A refactor must
   not rename these binds.
9. **Fallback order.** Rive → Canvas; attach retry count/timings; overlay-vs-strip placement. A split
   layout (`splitIndicators`, default **off**) creates a second surface for the icon cluster; each
   surface falls back to Canvas independently, and the ring's surface is never rebuilt just because the
   cluster is added. The element view is `RingGeometry.elementHeightPx(side)` tall (not square) so the
   percentage can rise: `ringAnchorShiftY` keeps the ring at its original position, and the default
   `percentHeight = 100` maps to the same absolute text seat as the pre-PR square view
   (`77.5 - 76 = 61.5 - 60`). Moving either constant moves what every user sees.
10. **iOS mode (IOS-B1).** The iOS mode is additive and leaves the Duo surface untouched:
    `DuoBinder`, `PROPERTY_COUNT` (59), `rive/duo/scene.rml`, `rive/duo/scene_old.rml`,
    `app/src/main/res/raw/duo.riv`, the `Duo` artboard/state machine and Duo's attach/hide paths are
    unchanged. The iOS bar is delivered only by the v3 engine (`hook/v3/`): one Canvas block per surface
    is attached by `IosV3Runtime` when the master key enters `Mode.IOS`, and each stock piece is hidden
    through a measured route. The v2 system-resource engine (`IosResourceEngine`, `IosBatteryV2`,
    `IosSlotLayout`) was removed in R33 and its contract is historical. `ios.riv` is not packaged and
    there is no `IosBinder`/`IosRiveView`; the retired property table is kept as historical design in
    `docs/ios-rive-contract.md`.
    One settings column is appended after `design_style`, in portrait and landscape: `ios_mode`
    (bool, default `0`). An older app omits it and the module falls back to that default; an older
    module ignores it. `rowFor` / `encoded()` stay positional, so the column is appended, never inserted.
    Gate: with `ios_mode = 1` and no adb override, `DuoGuard.stageFor(...)` resolves `OFF`, so the Duo
    element never draws. An explicit `duo_statusbar_stage` override (`0`/`1`/`2`) always wins (C10):
    override `2` means Duo draws and iOS stays suppressed; `duo_statusbar_stage 0` kills both. There is
    no iOS Rive breaker and no iOS attempt/stage key; `iosAttempts=0` and `guardAttempts=0` stay as
    frozen dump tokens for compatibility.
    The bar draws through the v3 Canvas renderer (`IosBlockRenderer`/`IosGlyphRenderer`); `ios.riv` is
    not packaged and the shipped gate verifies only the two Duo scenes. Suppression
    families and strategies are frozen by the measured device dumps (see docs/ios-geometry.md) §2.5;
    unknown or opaque families are skipped and the stock icon stays (fail silent). `Diag` adds one line to
    the `module:` section, `iosMode=... iosAttempts=...`; `iosAttempts` is a frozen compatibility field
    and is always `0`; no existing line changes.

### iOS v3 hide routes (R30)

The v3 engine is the only iOS path. On any Duo run no v3 block exists, so the Duo dump is unchanged.
The hide route tokens are fixed:

| Route | Meaning | Restore |
|---|---|---|
| `view` / `compose` | `GONE` the visible leaf; a visible `SingleBindableStatusBarComposeIconView` is one Compose unit | exact original visibility |
| `ignored_slots` | add the piece's `wifi`/`mobile` slot to the icon container's own ignore list and `GONE` the leaf as the immediate safety net; the container reclaims width on its next measure | remove only the slots this hider added |
| `hold` | keep the battery `VISIBLE` and measure it 0×0 (never `GONE`) | restore the original layout params |
| `blacklist` | in-memory complement only; no view is touched | none |
| `none` | absent piece or a named refusal | none |

`ignored_slots` is only Wi-Fi/mobile, never airplane, and only when the decoded corpus exposes the list
(`mIgnoredSlots`/`ignoredSlots`, `addIgnoredSlot(s)`, `removeIgnoredSlot(s)`, `setIgnoredSlots`). A
container without the list keeps the `view` route; a bare `BlockableLinearLayout` is not an ignored-slot
container. The proof reads `visibleState`/`mVisibleState`, the ignore list and the measured container
width (OOS16 home `statusIcons` 190 → 108). One UI 9 has no decoded tree and stays on view/compose.

The v3 log is additive and uses stable keys:
`v3 hide: surface=… piece=… route=view|compose|ignored_slots|hold|blacklist|none state=proven|narrowed|unmeasured|failed reason=…`
(with `slots=`, `widthBefore=`, `widthAfter=`, `heightBefore=`, `childState=`, `container=` where measured) and
`v3 attach: … hide=battery:hold,wifi:ignored_slots,mobile:ignored_slots,data:view … verdict=ok|failed:…`.
`state=narrowed` is the view fallback that did not use the ignore list; it is never a proven route. When
Duo owns the bar there is no `v3 attach:`/`v3 hide:` line; the historic `ios hide:` lines are read only
by the replay corpus.

## Safety procedure for every refactor phase

1. `./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug` — green.
2. CI guards green: `route-module-logs.py --check`, `check-rive-eases.py`, authority grep, Rive `cmp`.
3. Install on a device, restart System UI, and **diff the diagnostic dump** against the baseline captured
   before the refactor. Expect an empty diff (ignoring timestamps and pids).
4. The dump is the evidence. A refactor that changes the dump is not a refactor.

### Capturing and diffing the dump

```powershell
$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$log = (& $adb shell "su -c 'ls -t /data/adb/lspd/log/modules_*.log | head -1'").Trim()
& $adb shell su 0 cat $log | Set-Content .\modules.log
(Get-Content .\modules.log | Where-Object { $_ -match 'DuoSB \|' } |
    ForEach-Object { ($_ -replace '.*DuoSB \| ', '') }) |
    Set-Content .\diag-after.txt
Compare-Object (Get-Content .\diag-baseline.txt) (Get-Content .\diag-after.txt)
```

Timestamps and pids differ every run; filter them out before comparing (the dump body — build, adapter,
probes, view tree, readers — should be identical).
