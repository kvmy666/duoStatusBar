package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R34/B2 behaviour: the restored 2.0.2 [PanelHandoff] policy never leaves a blank or double frame.
 *
 * R32 (`ded0444`) replaced this cross-fade with `PanelSingleOwner`; R34 DROPs it for Duo and restores
 * the 2.0.2 alpha/hand-off policy (ledger §1 "PanelHandoff summary", §3 #178). These are pure-policy
 * checks; the host wires them through `setPanelOwner`, `onPanelCollapsed`, `coverOrder` and `swapOrder`.
 */
class DuoIconHostOneRingTest {

    @Test
    fun `the incoming copy replaces the outgoing one only when it can draw`() {
        assertEquals(PanelHandoff.SwapOrder.SWAP, PanelHandoff.swapOrder(incomingDrawable = true, waitedFrames = 0))
        assertEquals(
            "a non-drawable incoming copy holds the outgoing copy for one frame",
            PanelHandoff.SwapOrder.HOLD_ONE_FRAME,
            PanelHandoff.swapOrder(incomingDrawable = false, waitedFrames = 0)
        )
        assertEquals(
            "the guard fails silent and keeps the outgoing copy",
            PanelHandoff.SwapOrder.KEEP_OUTGOING,
            PanelHandoff.swapOrder(incomingDrawable = false, waitedFrames = 1)
        )
    }

    @Test
    fun `the cover requires an opaque incoming copy`() {
        assertEquals(
            "a 60% incoming copy is not a legal cover",
            PanelHandoff.SwapOrder.HOLD_ONE_FRAME,
            PanelHandoff.coverOrder(incomingDrawable = true, incomingAlpha = 0.6f, waitedFrames = 0)
        )
        assertEquals(
            PanelHandoff.SwapOrder.SWAP,
            PanelHandoff.coverOrder(incomingDrawable = true, incomingAlpha = PanelHandoff.OPAQUE, waitedFrames = 0)
        )
        assertEquals(
            PanelHandoff.SwapOrder.KEEP_OUTGOING,
            PanelHandoff.coverOrder(incomingDrawable = true, incomingAlpha = 0.6f, waitedFrames = 1)
        )
    }

    @Test
    fun `the main copy hides with a bounded fade and reveals opaque on a collapse hand-off`() {
        assertEquals(PanelHandoff.Change.Fade(0f, PanelHandoff.MAIN_HIDE_MS), PanelHandoff.main(false, false, 1f))
        assertEquals(PanelHandoff.Change.Set(0f), PanelHandoff.main(false, false, 0f))
        assertEquals(
            "the panel collapse reveals the main copy in the same frame",
            PanelHandoff.Change.Set(1f),
            PanelHandoff.main(true, immediateReveal = true, current = 0f)
        )
        assertEquals(
            "an already-opaque copy is not re-faded",
            PanelHandoff.Change.Set(1f),
            PanelHandoff.main(true, immediateReveal = false, current = 1f)
        )
        assertEquals(
            "the initial ROM reveal keeps its measured delay",
            PanelHandoff.Change.Fade(1f, PanelHandoff.MAIN_ALPHA_IN_MS, PanelHandoff.MAIN_ALPHA_IN_DELAY_MS),
            PanelHandoff.main(true, immediateReveal = false, current = 0f)
        )
    }

    @Test
    fun `an extra is hard-zero when disabled and never cross-fades alone`() {
        assertEquals(PanelHandoff.Change.Set(0f), PanelHandoff.extra(1f, enabled = false, current = 1f, coexist = true))
        assertEquals(PanelHandoff.Change.Set(1f), PanelHandoff.extra(1f, enabled = true, current = 0f, coexist = false))
        assertEquals(
            "a running fade to the same target is not restarted",
            PanelHandoff.Change.Keep,
            PanelHandoff.extra(1f, enabled = true, current = 0.3f, requested = 1f, coexist = true)
        )
        assertTrue(
            "with a visible copy the swap fades",
            PanelHandoff.extra(1f, enabled = true, current = 0f, coexist = true) is PanelHandoff.Change.Fade
        )
    }

    @Test
    fun `the collapse latch locks only a drawable outgoing copy`() {
        val latch = PanelHandoff.OutgoingLatch()
        assertFalse("no outgoing copy means nothing to lock", latch.onCollapse(null, mainReady = true))
        assertFalse("a main copy that cannot draw keeps the outgoing copy", latch.onCollapse("qs header", mainReady = false))
        assertTrue(latch.onCollapse("qs header", mainReady = true))
        assertEquals("a locked outgoing copy is hard-zero", 0f, latch.target("qs header", 0.7f), 0f)
        assertEquals("another surface is untouched", 0.7f, latch.target("shade header", 0.7f), 0f)
        latch.onExpand()
        assertEquals(0.7f, latch.target("qs header", 0.7f), 0f)
    }

    @Test
    fun `the horizontal hand-off is a small bounded slide or nothing`() {
        assertEquals("no-centre", (PanelHandoff.horizontalHandoff(null, 10f, true, 20f) as PanelHandoff.Handoff.Skip).reason)
        assertEquals("not-finite", (PanelHandoff.horizontalHandoff(Float.NaN, 10f, true, 20f) as PanelHandoff.Handoff.Skip).reason)
        assertEquals("base-unstable", (PanelHandoff.horizontalHandoff(0f, 10f, false, 20f) as PanelHandoff.Handoff.Skip).reason)
        assertEquals("too-far", (PanelHandoff.horizontalHandoff(100f, 0f, true, 20f) as PanelHandoff.Handoff.Skip).reason)
        assertEquals("already-aligned", (PanelHandoff.horizontalHandoff(0.2f, 0f, true, 20f) as PanelHandoff.Handoff.Skip).reason)
        val slide = PanelHandoff.horizontalHandoff(14f, 10f, true, 20f) as PanelHandoff.Handoff.Slide
        assertEquals(4f, slide.deltaPx, 0f)
        assertEquals(PanelHandoff.HANDOFF_MS, slide.durationMs)
    }
}
