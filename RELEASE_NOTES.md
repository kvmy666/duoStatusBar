# Duo Status Bar 2.2.0

Version 2.2.0 (122) hardens the opt-in iOS v3 (beta) status-bar block with the owner-phone-test fixes and keeps the 2.1.9 diagnostic/logging improvements. This is a test build; results are not yet device-proven.

## Changes

- iOS v3 (beta) switch in the iOS section, off by default. When on, iOS mode uses the new block engine on any supported family; when off, the existing iOS drawing is unchanged.
- The new block draws battery, Wi-Fi and signal as one row-anchored element, hides the replaced stock battery/Wi-Fi/mobile icons per surface, and keeps airplane mode stock.
- Per-surface placement and size for home, lock screen, shade and Quick Settings, simple and advanced layouts, and a live draggable preview in the app.
- New diagnostic lines for the v3 attach proof and verdict, including the beta state; OxygenOS reports stay unchanged while the beta is off.
- iOS v3 (beta): the stock battery and its whole subtree are held on every surface, so it cannot draw over the block; if the hold cannot be proven the surface keeps its stock icons and no block is created. One block per row; when shade and Quick Settings share one header the block follows Quick Settings and the app locks the shade controls; Quick Settings is created once; one measured size source (home-bar stock ink) with no 70 px fallback.
- iOS v3 (beta): the seamless pull copy redraws the real held views, so battery, signal and Wi-Fi do not appear in the copy.
- A developer pull trace (Settings > About, off by default) can record pull frames into the diagnostic report; reports name the app and hook version codes.
- Existing diagnostic/logging improvements from 2.1.9 remain included.
- Restart the phone once after updating so System UI loads the new version.

# Duo Status Bar 2.1.9

Version 2.1.9 (119) makes diagnostic reports more complete and waits for the module to settle before sending one, keeps every bar attached after a window change, and reads the settings once.

## Changes

- Diagnostic reports wait, within a bounded time, until the module has settled: a report captured while the element is still attaching is held back and states why.
- Reports on interfaces other than OxygenOS now include the per-surface slot inventory, the stock state of each icon, the hide proof, the tint of each bar, the live readers, and one verdict. OxygenOS reports are unchanged.
- The lock screen, shade and Quick Settings re-attach after their window is replaced or re-inflated, and a rotation re-arms the attach budget.
- Every bar keeps its own icon colour; a bar never borrows another bar's tint.
- Settings are read once per apply, and an unreachable settings provider is no longer mistaken for the user switching the module off.
- Restart the phone once after updating so System UI loads the new version.

# Duo Status Bar 2.1.8

Version 2.1.8 (118) fixes the problems reported in the field diagnostics and makes the module behave the same across interfaces.

## Changes

- The replaced icons are hidden only after the drawn ring is confirmed to be inside the status bar, so the transparent margin no longer defeats the check, and only one element is attached per bar.
- Duo attaches without a System UI restart: a late settings change or a slow settings provider installs and attaches the element in the running System UI, and the status reads pending while the attach is queued instead of showing a failed state.
- On Android 17, a battery drawn by the new Compose status bar, including the lock screen and Quick Settings, is resolved by its structure and hidden, so the stock battery no longer shows over the element.
- On Samsung, iOS Wi-Fi, cellular and data-type icons refresh by their slot after the icon map loads, including icons the bar loaded before the map; turning iOS off restores the stock icons.
- Every element follows the icon colour of its own bar rather than one colour for the whole process, and a light/dark transition is committed once after a short quiet window instead of flapping.
- The 4G/5G label is read from the active data subscription, so using SIM 2 for data shows SIM 2's generation.
- The Rive view is built with the module's own package context, fixing the invalid Fit index crash on some interfaces; a failure report names the actual step and the latest detail, and a stale failure is no longer shown after the runtime stops.
- Reports no longer list the root module directory and only state whether known framework names are present; they also recover when external storage is unavailable and do not resend an upload that may have completed.
- Restart the phone once after updating so System UI loads the new version.

# Duo Status Bar 2.1.7

Automatic diagnostic reports are on by default and can be turned off in Settings. Version 2.1.7 (117) sends one diagnostic report after each update, so a healthy-looking device is also visible in the field.

## Changes

- Automatic reports send one diagnostic report after each update: once per version, after the new module has loaded and is running in System UI. A module that is not loaded yet, or that still runs the previous build, waits and is never reported from that state.
- Reports are still sent when a problem is detected, at most 3 reports a day, through the relay with no bot token in the app.
- The report caption starts with BASELINE when no problem was detected and PROBLEM when problems are listed, and the report states why it was sent.
- If System UI still runs the previous build, the baseline waits until the new module is loaded and reporting; a loaded current build with a missing diagnostic dump is refreshed on the next pulse, and a module that still runs the previous build waits for a System UI restart or reboot.
- Manual and automatic reports carry the same diagnostic sections; the only differences are your message and why the automatic report was sent. Every report includes an automatic-report section (consent, last pulse, last failure, reports sent today).
- When root or Shizuku is unavailable, the report names the exact reason (not granted, denied, timed out, or no root shell) instead of a generic message.
- Nothing is sent after you turn automatic reports off. If you chose No before this version, the app asks once more; choosing No keeps reports off. Manual reports remain available and now include the same diagnostic sections plus the automatic-report state and your message.
- A report whose upload response timed out after the phone finished sending it is recorded as delivered, so the same report is not sent again.
- Repeated occurrences of the same problem are counted, but the app does not upload the same report again.
- Devices without the optional shade/QS coverage hook use the attach-order fallback without raising a problem report; the hook is also found when the ROM declares it with a primitive boolean.
- A module that has just loaded has three minutes to write its first status before the app reports its state as unreadable.
- Duo stays in place on the first attach after a restart: the position is recomputed when the status bar lays out instead of leaving the element off-screen.
- The simple drawing (used when Rive cannot start) gets the same box and is drawn instead of disappearing and falling back to the stock icons.
- Setting the developer stage to 1 switches the live element to the simple drawing with no System UI restart.
- The app previews use the simple drawing instead of crashing when the Rive runtime is missing or too many previews would run at once.
- A failed visibility check now writes one line naming the reason and the responsible view, and a removed simple-drawing element names who detached it.
- Restart the phone once after updating so System UI loads the new version.

# Duo Status Bar 2.1.6

Version 2.1.6 (116) makes automatic problem reports accurate, explains an unloaded module more clearly, and fixes Rive binding and iOS mode on Samsung One UI. It also recognises realme and OPPO ColorOS as part of the Oplus family, and corrects iOS icon spacing in the shade and a misleading missing-piece report.

## Changes

- Automatic reports are sent only for a current, real failure. Stale attach history, a panel fallback, an iOS coverage miss, a crash counter below LSPosed's threshold and an unproven module load no longer trigger a report, and every report says why it was sent.
- "Module not loaded" guidance now names the likely cause and the next step: LSPosed missing, Duo not enabled, System UI outside Duo's scope, or a restart still needed.
- A temporarily hidden status bar (quick settings or keyguard) no longer replaces a bound Rive scene with the Canvas fallback. A real binding failure records the box state and reason, and one bounded late retry is attempted.
- iOS mode on Samsung One UI: Wi-Fi, cellular and data-type glyphs refresh even when Samsung loaded them before Duo's map, turning iOS off restores the stock icons, unknown names stay stock so the bar is never half-drawn, and the battery rebuilds at the new stock size after a density or font change. Samsung icon spacing and slot geometry, and unknown icon names, stay stock until a report names them.
- realme and OPPO ColorOS are recognised as the Oplus family, so Duo and iOS use the OnePlus path. The adapter is marked unverified until device reports confirm it.
- The iOS icons keep the same spacing in the shade and Quick Settings as in the main status bar: the 5G-to-battery gap is no longer widened by the Quick Settings layout.
- Problem reports no longer name a battery or stacked-SIM piece as missing when its owner is installed and working, and a battery view that stays hidden at 0x0 no longer retries indefinitely.
- The iOS icons in the shade header now sit on the same centre line as the battery, matching Quick Settings and the main status bar.
- The automatic problem reports switch is now at the top of the Report screen as well as in Settings > About; both control the same setting.
- A new install starts in Duo mode with the single-SIM design. Existing settings are not changed by the update.
- Restart the phone once after updating so System UI loads the new version.

# Duo Status Bar 2.1.3

Version 2.1.3 (113) improves how the module attaches to System UI, makes diagnostic reports complete and private, and adds optional automatic problem reports. It includes every change prepared for 2.1.2.

## Changes

- After updating, restart the phone once so System UI loads the new module; the app now says when a restart is still needed.
- Optional automatic problem reports: a consent choice after an update, with both buttons unlocked after 5 seconds. Reports are sent only when a problem is detected, each problem once and at most 3 reports a day, through the relay with no bot token in the app. Manual reports work whether or not automatic reports are enabled.
- Reports refresh the live module data, record the module's last steps, and read LSPosed and safe-mode logs from their real location. They no longer collect root-manager logs or the list of installed root modules.
- The module now installs only into the real System UI process, so full diagnostic reports are no longer overwritten by helper processes; this fixes the "module not running" and missing-report confusion.
- Every report section now states present, empty, unreadable or skipped with a reason, and reports include a persisted breadcrumb plus crash and framework logs.
- Re-ordering iOS icons no longer changes the live icon list inside the vendor call, fixing the System UI crash loop when iOS mode is enabled while System UI runs.
- The iOS mode switch is unavailable with a clear explanation on interfaces that cannot draw it; a saved iOS-on falls back to Duo instead of showing nothing, and the health screen reports "iOS active" instead of "disabled".
- Pixel and AOSP devices hide the Compose icon cluster correctly, and the module attaches when the stock icon strip is an empty stub.
- HyperOS keyguard and control centre icons, and the vivo quick settings and shade row, now attach correctly.
- Honor and ColorOS signal clusters are hidden, and the Motorola dual-SIM composite is kept.
- Removed an unused iOS drawing asset and dead legacy code, and updated outdated documentation.

# Duo Status Bar 2.1.1

This release adds an iOS 27 status bar mode alongside the existing Duo ring mode. It replaces 2.1.0, which was withdrawn.

## New

- iOS 27 status bar mode with stacked dual-SIM icons and the iPhone icon order.
- 5G placement options for the cellular indicators.
- A toggle to hide extra icons from the status bar.
- Icon sizes follow the host clock size by default.
- Per-icon size and offset sliders for finer adjustment.
- Charging colours for the battery indicator.

## Fixed

- Changing the Duo design or size no longer restarts System UI, so it can no longer put LSPosed into safe mode.
- Only one mode owns the status bar at a time (Off, Duo or iOS); switching fully removes the other mode.
- Turning iOS mode off turns Duo on, and the settings follow the active mode.
- Fixed a System UI crash in iOS mode when other status icons changed.
- Stock icons stay hidden next to Duo after locking and unlocking the phone.
- The manual System UI restart now warns that LSPosed enters safe mode after four restarts per boot.

## Improved

- Diagnostic output is more detailed, so reports can identify the cause faster.
- Removed the old iOS overlay code.
