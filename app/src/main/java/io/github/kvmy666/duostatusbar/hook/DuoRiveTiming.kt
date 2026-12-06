package io.github.kvmy666.duostatusbar.hook

import io.github.kvmy666.duostatusbar.hook.events.LiveEventType

/**
 * How long the burst that a visual change starts must stay alive.
 *
 * The offscreen renderer is paused after a quiet window ([DuoRiveOffscreen.QUIET_MS], 750 ms) so idle
 * frames stay at zero (C8). That baseline is shorter than several Rive timelines, so a long animation
 * was frozen mid-flight and its last frame was cached and drawn forever (p152: `EventUnlock` 78 frames
 * settled at 754 ms, `duo-rive.log:594,605`). [animationMs] returns the real length of the timeline a
 * change starts; unrelated changes return 0 and keep the 750 ms baseline.
 *
 * Pure and free of the Android clock, so the mapping is unit-tested (`DuoRiveTimingTest`) instead of
 * being measured on a phone.
 */
internal object DuoRiveTiming {

    /** ChargeIn 96 frames + ChargeSettle 14 frames, 60 fps = 1833 ms (`scene.rml:2378`/`:2290`). */
    const val CHARGE_START_MS = 1_833L

    /** ChargeOut 70 frames, 60 fps = 1167 ms (`scene.rml:2457`). */
    const val CHARGE_STOP_MS = 1_167L

    /** EventAlarm 72 frames = 1200 ms (`scene.rml:3488`). */
    const val EVENT_ALARM_MS = 1_200L

    /** EventFlashlight 30 frames = 500 ms (`scene.rml:3610`). */
    const val EVENT_FLASHLIGHT_MS = 500L

    /** EventScreenshot 60 frames = 1000 ms (`scene.rml:3844`). */
    const val EVENT_SCREENSHOT_MS = 1_000L

    /** EventUnlock 78 frames = 1300 ms (`scene.rml:3734`). */
    const val EVENT_UNLOCK_MS = 1_300L

    /** EventCall 150 frames = 2500 ms (`scene.rml:3785`). */
    const val EVENT_CALL_MS = 2_500L

    /**
     * The animation length the change from [before] to [after] starts, or 0 when it starts none.
     *
     * `before == null` is the first state after init: it counts as a start for charging and events.
     */
    fun animationMs(before: DuoVisual?, after: DuoVisual): Long {
        // The charging journey is born in the middle slot and travels into the ring: ChargeIn then the
        // ChargeSettle pulse. Switched off, the bolt is shown instantly and there is no journey.
        val chargeStarts = after.charging && after.animateCharge &&
            (before == null || !before.charging || !before.animateCharge)
        if (chargeStarts) return CHARGE_START_MS

        // Unplugging plays ChargeOut (shrink + fade), not the celebratory arrival.
        if (before != null && before.charging && !after.charging && after.animateCharge) {
            return CHARGE_STOP_MS
        }

        // A live event that starts or changes type plays its own timeline; each value below is that
        // timeline's frame count at 60 fps.
        val eventStarts = after.eventVisible && after.eventType != 0 &&
            (before == null || !before.eventVisible || before.eventType != after.eventType)
        if (eventStarts) return eventMs(after.eventType)

        // Everything else (battery level, tint, download progress, Wi-Fi/cell level, middle mode) is
        // at most 533 ms and the 750 ms baseline already covers it.
        return 0L
    }

    /**
     * True when [after] is a different live event that preempts [before]'s timeline.
     *
     * Both states must show an event and the type must differ: an event ending is [endsEvent], and a
     * first event or an event reshown after hiding is a normal start that may only grow the window.
     */
    fun replacesEvent(before: DuoVisual?, after: DuoVisual): Boolean =
        before != null && before.eventVisible && after.eventVisible && before.eventType != after.eventType

    /** True when the live event visible in [before] is gone in [after]. */
    fun endsEvent(before: DuoVisual?, after: DuoVisual): Boolean =
        before != null && before.eventVisible && !after.eventVisible

    /** Event timeline length for the Rive id, or 0 for the id-less/source-tied actors. */
    private fun eventMs(riveId: Int): Long = when (riveId) {
        LiveEventType.ALARM.riveId -> EVENT_ALARM_MS
        LiveEventType.FLASHLIGHT.riveId -> EVENT_FLASHLIGHT_MS
        LiveEventType.SCREENSHOT.riveId -> EVENT_SCREENSHOT_MS
        LiveEventType.UNLOCK.riveId -> EVENT_UNLOCK_MS
        LiveEventType.CALL.riveId -> EVENT_CALL_MS
        // MIC/LOCATION/VOLUME have no Rive timeline, and an unknown id has no known length.
        else -> 0L
    }
}

/**
 * The monotonic end instant of one burst's animation, and the delay to schedule its settle.
 *
 * [onChange] may only grow: a new longer animation extends [endMs] to `nowMs + animationMs`, a shorter
 * one never shrinks an end already committed, and an unrelated change (animationMs = 0) never moves it.
 * Two explicit edges do replace the committed end: [replace] for an event preempted by a different
 * event (its own timeline, shorter or longer, takes over) and [clear] for an event that ended early.
 * A running charge animation is never trimmed by an event that starts (that path stays [onChange]).
 * Once the end has passed, [delayMs] falls back to the [quietMs] baseline.
 */
internal class DuoRiveDeadline(private val quietMs: Long) {

    private var endMs: Long = 0L

    /** Extends the window to the end of [animationMs] started at [nowMs]; 0 means "no animation". */
    fun onChange(nowMs: Long, animationMs: Long) {
        if (animationMs <= 0L) return
        val candidate = nowMs + animationMs
        if (candidate > endMs) endMs = candidate
    }

    /** Replaces the committed end with the timeline started at [nowMs]; 0 drops it to the baseline. */
    fun replace(nowMs: Long, animationMs: Long) {
        endMs = if (animationMs > 0L) nowMs + animationMs else 0L
    }

    /** Delay to the settle: the animation end while it is still ahead, otherwise the quiet baseline. */
    fun delayMs(nowMs: Long): Long = maxOf(quietMs, endMs - nowMs)

    /** Clears the committed end so the next sink starts from the baseline. */
    fun clear() {
        endMs = 0L
    }

    /** Clears the committed end so the next sink starts from the baseline. */
    fun reset() {
        clear()
    }
}
