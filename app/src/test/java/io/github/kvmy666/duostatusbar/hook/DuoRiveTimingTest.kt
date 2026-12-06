package io.github.kvmy666.duostatusbar.hook

import io.github.kvmy666.duostatusbar.hook.events.LiveEventType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The burst-length contract behind the offscreen Rive renderer.
 *
 * Each mapping is the timeline length at 60 fps in `rive/duo/scene.rml`:
 * - ChargeIn 96 f + ChargeSettle 14 f = 1833 ms (`scene.rml:2378` / `:2290`)
 * - ChargeOut 70 f = 1167 ms (`scene.rml:2457`)
 * - EventAlarm 72 f = 1200 ms (`scene.rml:3488`)
 * - EventFlashlight 30 f = 500 ms (`scene.rml:3610`)
 * - EventScreenshot 60 f = 1000 ms (`scene.rml:3844`)
 * - EventUnlock 78 f = 1300 ms (`scene.rml:3734`)
 * - EventCall 150 f = 2500 ms (`scene.rml:3785`)
 *
 * Everything else is at most 533 ms, so it keeps the 750 ms quiet baseline.
 */
class DuoRiveTimingTest {

    private val quietMs = 750L

    private fun visual(
        charging: Boolean = false,
        animateCharge: Boolean = true,
        eventType: Int = 0,
        eventVisible: Boolean = false,
        percentText: String = "50",
        tint: Int = BarTint.WHITE,
        wifiLevel: Int = 2,
        middleMode: Int = 1
    ) = DuoVisual(
        trimLeftEnd = 0f,
        trimRightEnd = 0f,
        leftArc = 0f,
        rightArc = 0f,
        trackOpacity = 1f,
        percentText = percentText,
        percentOpacity = 1f,
        percentFontSize = 20f,
        percentY = 0f,
        networkText = "",
        boltOpacity = 0f,
        wifiOuterOpacity = 0f,
        wifiMidOpacity = 0f,
        cell1Opacity = 0f,
        cell2Opacity = 0f,
        cell3Opacity = 0f,
        cell4Opacity = 0f,
        moon1Opacity = 0f,
        moon2Opacity = 0f,
        moon3Opacity = 0f,
        moon4Opacity = 0f,
        centerMoonOpacity = 0f,
        tint = tint,
        fgColor = tint,
        middleMode = middleMode,
        wifiLevel = wifiLevel,
        cellLevel = 0,
        charging = charging,
        animateCharge = animateCharge,
        eventType = eventType,
        eventVisible = eventVisible
    )

    private fun event(type: LiveEventType, visible: Boolean = true) =
        visual(eventType = type.riveId, eventVisible = visible)

    // --------------------------------------------------------------------------- charging

    @Test
    fun `charge start plays ChargeIn and ChargeSettle`() {
        assertEquals(1_833L, DuoRiveTiming.animationMs(null, visual(charging = true)))
        assertEquals(1_833L, DuoRiveTiming.animationMs(visual(charging = false), visual(charging = true)))
    }

    @Test
    fun `charge start replays when the animation switch turns on`() {
        assertEquals(
            1_833L,
            DuoRiveTiming.animationMs(
                visual(charging = true, animateCharge = false),
                visual(charging = true)
            )
        )
    }

    @Test
    fun `already-charging tick starts no animation`() {
        assertEquals(0L, DuoRiveTiming.animationMs(visual(charging = true), visual(charging = true)))
    }

    @Test
    fun `charge start with the animation switched off starts nothing`() {
        assertEquals(
            0L,
            DuoRiveTiming.animationMs(
                visual(charging = false),
                visual(charging = true, animateCharge = false)
            )
        )
    }

    @Test
    fun `charge stop plays ChargeOut`() {
        assertEquals(1_167L, DuoRiveTiming.animationMs(visual(charging = true), visual(charging = false)))
    }

    @Test
    fun `charge stop with the animation switched off starts nothing`() {
        assertEquals(
            0L,
            DuoRiveTiming.animationMs(
                visual(charging = true),
                visual(charging = false, animateCharge = false)
            )
        )
    }

    // --------------------------------------------------------------------------- events

    @Test
    fun `each event plays its own timeline`() {
        assertEquals(1_200L, DuoRiveTiming.animationMs(null, event(LiveEventType.ALARM)))
        assertEquals(500L, DuoRiveTiming.animationMs(null, event(LiveEventType.FLASHLIGHT)))
        assertEquals(1_000L, DuoRiveTiming.animationMs(null, event(LiveEventType.SCREENSHOT)))
        assertEquals(1_300L, DuoRiveTiming.animationMs(null, event(LiveEventType.UNLOCK)))
        assertEquals(2_500L, DuoRiveTiming.animationMs(null, event(LiveEventType.CALL)))
    }

    @Test
    fun `an event type change preempts the old timeline with the new one`() {
        assertEquals(
            2_500L,
            DuoRiveTiming.animationMs(event(LiveEventType.ALARM), event(LiveEventType.CALL))
        )
    }

    @Test
    fun `the same visible event does not restart`() {
        assertEquals(
            0L,
            DuoRiveTiming.animationMs(event(LiveEventType.CALL), event(LiveEventType.CALL))
        )
    }

    @Test
    fun `a hidden event reshown replays its timeline`() {
        assertEquals(
            2_500L,
            DuoRiveTiming.animationMs(
                event(LiveEventType.CALL, visible = false),
                event(LiveEventType.CALL)
            )
        )
    }

    @Test
    fun `mic location volume and unknown ids have no timeline`() {
        assertEquals(0L, DuoRiveTiming.animationMs(null, event(LiveEventType.MIC)))
        assertEquals(0L, DuoRiveTiming.animationMs(null, event(LiveEventType.LOCATION)))
        assertEquals(0L, DuoRiveTiming.animationMs(null, event(LiveEventType.VOLUME)))
        assertEquals(
            0L,
            DuoRiveTiming.animationMs(null, visual(eventType = 99, eventVisible = true))
        )
    }

    @Test
    fun `an invisible event or type zero starts nothing`() {
        assertEquals(
            0L,
            DuoRiveTiming.animationMs(
                null,
                visual(eventType = LiveEventType.ALARM.riveId, eventVisible = false)
            )
        )
        assertEquals(0L, DuoRiveTiming.animationMs(null, visual(eventType = 0, eventVisible = true)))
    }

    // --------------------------------------------------------------------------- tunes only the baseline

    @Test
    fun `unrelated changes keep the quiet baseline`() {
        val base = visual()
        assertEquals(0L, DuoRiveTiming.animationMs(base, base.copy(percentText = "49")))
        assertEquals(
            0L,
            DuoRiveTiming.animationMs(
                base,
                base.copy(tint = BarTint.BLACK, fgColor = BarTint.BLACK)
            )
        )
        assertEquals(0L, DuoRiveTiming.animationMs(base, base.copy(downloadOpacity = 0.5f)))
        assertEquals(0L, DuoRiveTiming.animationMs(base, base.copy(wifiLevel = 1)))
        assertEquals(0L, DuoRiveTiming.animationMs(base, base.copy(middleMode = 2)))
        assertEquals("the first state with no timeline starts nothing", 0L, DuoRiveTiming.animationMs(null, base))
    }

    // --------------------------------------------------------------------------- event edges

    @Test
    fun `replacesEvent is true only when one visible event becomes another type`() {
        val alarm = event(LiveEventType.ALARM)
        val call = event(LiveEventType.CALL)
        assertTrue("alarm -> call", DuoRiveTiming.replacesEvent(alarm, call))
        assertFalse("first state", DuoRiveTiming.replacesEvent(null, call))
        assertFalse("same event", DuoRiveTiming.replacesEvent(call, call))
        assertFalse("no event before", DuoRiveTiming.replacesEvent(visual(), call))
        assertFalse("event ends", DuoRiveTiming.replacesEvent(alarm, visual()))
        assertFalse("event hidden after", DuoRiveTiming.replacesEvent(alarm, event(LiveEventType.CALL, visible = false)))
        assertFalse("event hidden before", DuoRiveTiming.replacesEvent(event(LiveEventType.ALARM, visible = false), call))
    }

    @Test
    fun `endsEvent is true only when a visible event disappears`() {
        val alarm = event(LiveEventType.ALARM)
        assertTrue("alarm -> idle", DuoRiveTiming.endsEvent(alarm, visual()))
        assertTrue("alarm -> hidden", DuoRiveTiming.endsEvent(alarm, event(LiveEventType.ALARM, visible = false)))
        assertFalse("first state", DuoRiveTiming.endsEvent(null, visual()))
        assertFalse("event replaced", DuoRiveTiming.endsEvent(alarm, event(LiveEventType.CALL)))
        assertFalse("no event before", DuoRiveTiming.endsEvent(visual(), visual()))
    }

    // --------------------------------------------------------------------------- deadline

    @Test
    fun `delay covers the animation while it is still ahead`() {
        val deadline = DuoRiveDeadline(quietMs)
        assertEquals("no animation committed: baseline", quietMs, deadline.delayMs(1_000L))
        deadline.onChange(1_000L, DuoRiveTiming.EVENT_CALL_MS)
        assertEquals(2_500L, deadline.delayMs(1_000L))
        assertEquals(2_000L, deadline.delayMs(1_500L))
    }

    @Test
    fun `a shorter animation never shrinks a committed end`() {
        val deadline = DuoRiveDeadline(quietMs)
        deadline.onChange(1_000L, DuoRiveTiming.CHARGE_START_MS) // ends at 2833
        deadline.onChange(1_100L, DuoRiveTiming.EVENT_FLASHLIGHT_MS) // would end at 1600
        assertEquals(1_733L, deadline.delayMs(1_100L))
    }

    @Test
    fun `a longer animation extends the committed end`() {
        val deadline = DuoRiveDeadline(quietMs)
        deadline.onChange(1_000L, DuoRiveTiming.EVENT_ALARM_MS) // ends at 2200
        deadline.onChange(1_500L, DuoRiveTiming.EVENT_UNLOCK_MS) // ends at 2800
        assertEquals(1_300L, deadline.delayMs(1_500L))
    }

    @Test
    fun `an unrelated tick does not extend the deadline`() {
        val deadline = DuoRiveDeadline(quietMs)
        deadline.onChange(1_000L, DuoRiveTiming.EVENT_ALARM_MS) // ends at 2200
        deadline.onChange(2_000L, 0L)
        assertEquals("past the committed end: baseline", quietMs, deadline.delayMs(2_000L))
        assertEquals("the end itself is unchanged", 1_200L, deadline.delayMs(1_000L))
    }

    @Test
    fun `after the end the delay is the quiet baseline`() {
        val deadline = DuoRiveDeadline(quietMs)
        deadline.onChange(1_000L, DuoRiveTiming.EVENT_SCREENSHOT_MS)
        assertEquals(quietMs, deadline.delayMs(5_000L))
    }

    @Test
    fun `reset returns to the quiet baseline`() {
        val deadline = DuoRiveDeadline(quietMs)
        deadline.onChange(1_000L, DuoRiveTiming.EVENT_CALL_MS)
        deadline.reset()
        assertEquals(quietMs, deadline.delayMs(1_000L))
    }

    @Test
    fun `replace shortens a preempted event timeline`() {
        val deadline = DuoRiveDeadline(quietMs)
        deadline.onChange(1_000L, DuoRiveTiming.EVENT_CALL_MS) // ends at 3500
        deadline.replace(1_100L, DuoRiveTiming.EVENT_SCREENSHOT_MS) // ends at 2100
        assertEquals("the new shorter end takes over", 1_000L, deadline.delayMs(1_100L))
        assertEquals("past the new end: baseline", quietMs, deadline.delayMs(2_500L))
    }

    @Test
    fun `clear returns to the quiet baseline`() {
        val deadline = DuoRiveDeadline(quietMs)
        deadline.onChange(1_000L, DuoRiveTiming.EVENT_CALL_MS)
        deadline.clear()
        assertEquals(quietMs, deadline.delayMs(1_000L))
    }

    @Test
    fun `a charge start still grows a deadline committed by an event`() {
        val deadline = DuoRiveDeadline(quietMs)
        deadline.onChange(1_000L, DuoRiveTiming.EVENT_FLASHLIGHT_MS) // ends at 1500
        deadline.onChange(1_100L, DuoRiveTiming.CHARGE_START_MS) // ends at 2933
        assertEquals(1_833L, deadline.delayMs(1_100L))
    }

    @Test
    fun `an unrelated tick neither extends nor clears`() {
        val deadline = DuoRiveDeadline(quietMs)
        deadline.onChange(1_000L, DuoRiveTiming.EVENT_CALL_MS) // ends at 3500
        deadline.onChange(1_500L, 0L)
        assertEquals("still the event end", 2_000L, deadline.delayMs(1_500L))
        assertEquals("the committed end itself is unchanged", 2_500L, deadline.delayMs(1_000L))
    }
}
