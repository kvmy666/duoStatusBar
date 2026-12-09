# Duo Status Bar 2.2.5

- Fixed a freeze when opening Quick Settings with the iOS status bar (beta).
- Fixed Control Centre flicker on HyperOS 4 with the iOS status bar (beta).
- Bug reports are more accurate: frame timing, the real screen state and the ROM version are now correct, and automatic reports wait until the phone is unlocked.

## 2.2.4

- The ring size is now taken from your phone's battery icon and the real status bar, so it keeps a steady size and resizing works on phones where it was stuck, too big or too small.
- One element per surface: no doubled rings, and hidden or empty battery rows are ignored.
- Quick Settings is its own surface and only shares the shade element when both use the same row.
- iOS status bar (beta) is more stable: one element per row, stock icons stay hidden, and if the system keeps bringing them back the stock bar is restored cleanly instead of showing both.
- Icon colour now follows each surface's own status bar in light and dark.
- Bug reports are more accurate: they show what is really visible on each surface, include frame timing, and wait for the element to attach before sending.

## 2.2.2

- Fixes a System UI freeze with the iOS status bar (beta), mostly on Samsung phones: system listeners are now registered once and released correctly.
- iOS status bar (beta): no longer attaches to a hidden battery container in Quick Settings.
- iOS status bar (beta): the lock screen takes its size from the home screen clock when it has no clock of its own.
- Bug reports now always include the iOS status bar result when iOS mode is on.
