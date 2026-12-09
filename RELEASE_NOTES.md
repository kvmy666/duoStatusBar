# Duo Status Bar 2.2.4

- Automatic reports and the per-version baseline now wait for the status bar element to finish its post-settings attach before the snapshot is sent. A dump written before the attach timer is refreshed instead of being reported as `attached=pending`.
- The first automatic pulse after an update follows the same rule, so it no longer describes a bar that attaches a moment later.
- If the bar still has not attached when the wait ends, the report is sent with an explicit `report settle: timeout surfaces=…` note; it is not dropped and does not silently claim the bar is pending.

## 2.2.3

- The element size is now measured from the battery icon and the real bar layout, so the ring no longer collapses to a dot when the status bar is briefly 1 px high.
- One element per surface: no doubled rings when several battery rows exist (home, lock screen, shade, Quick Settings).
- Quick Settings is its own surface and shares the shade row only when the same row serves both.
- iOS status bar (beta) is more stable: one host per row, bounded recovery when the vendor re-shows stock icons, and the stock row is restored instead of fighting.
- Tint is seeded per surface from that surface's own icons, so the element keeps the right colour in light and dark.
- Reports are more truthful: per-surface visibility and draw evidence, frame timing, and bounded deduplicated logs.

## 2.2.2

- Fixes a System UI freeze with the iOS status bar (beta), mostly on Samsung phones: system listeners are now registered once and released correctly.
- iOS status bar (beta): no longer attaches to a hidden battery container in Quick Settings.
- iOS status bar (beta): the lock screen takes its size from the home screen clock when it has no clock of its own.
- Bug reports now always include the iOS status bar result when iOS mode is on.
