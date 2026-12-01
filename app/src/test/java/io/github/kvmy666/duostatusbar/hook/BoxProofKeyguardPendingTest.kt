package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A6/u1202: an unlocked keyguard window leaves its bar above the window
 * (`rect=[0,-1144,...] visible=[0,0,0,0]`). That is pending, never an offscreen failure, but only
 * while the keyguard window itself is not shown/sized/visible. A visible keyguard window with a truly
 * offscreen box stays offscreen, and the home bar, the shade header and the QS header keep the exact
 * classification they had.
 */
class BoxProofKeyguardPendingTest {

    private fun facts(
        attached: Boolean = true,
        parentOk: Boolean = true,
        windowVisible: Boolean = true,
        windowSized: Boolean = true,
        viewRect: Bounds = Bounds(0, -1152, 111, -1027)
    ): BoxFacts = BoxFacts(
        attached = attached,
        parentOk = parentOk,
        selfVisible = true,
        ancestorVisible = true,
        ancestorInvisible = false,
        ancestorGone = false,
        alpha = 1f,
        width = viewRect.width,
        height = viewRect.height,
        windowVisible = windowVisible,
        windowSized = windowSized,
        viewRect = viewRect,
        windowRect = Bounds(0, 0, 1080, 2400),
        globalVisibleRect = Bounds(0, 0, 0, 0),
        clipped = false
    )

    private fun result(failure: BoxFailure, facts: BoxFacts): BoxProofResult =
        BoxProofResult(
            surface = "keyguard bar",
            failure = failure,
            facts = facts,
            viewRect = facts.viewRect,
            windowWidth = 1080,
            windowHeight = 2400,
            culprit = null,
            chain = emptyList()
        )

    @Test
    fun `an unlocked keyguard off-window box with a hidden window is pending`() {
        val facts = facts(windowVisible = false)
        val failure = BoxProof.evaluate(facts, "keyguard bar")
        assertEquals(BoxFailure.PENDING, failure)
        assertEquals("pending", failure.wire)
        val proof = result(failure, facts)
        assertTrue("a keyguard window that is not shown is pending", proof.pending)
        assertFalse("pending is not a proven box", proof.ok)
    }

    @Test
    fun `an unsized keyguard window is pending`() {
        assertEquals(BoxFailure.PENDING, BoxProof.evaluate(facts(windowSized = false), "keyguard bar"))
    }

    @Test
    fun `every keyguard surface spelling gets the rule`() {
        val hidden = facts(windowVisible = false)
        assertEquals(BoxFailure.PENDING, BoxProof.evaluate(hidden, "keyguard"))
        assertEquals(BoxFailure.PENDING, BoxProof.evaluate(hidden, "keyguard bar"))
        assertTrue(BoxProof.isKeyguardSurface("keyguard bar"))
    }

    @Test
    fun `a visible keyguard window with an offscreen box stays offscreen`() {
        // The window is shown and sized, so an off-window box is a real offscreen fault, not pending.
        assertEquals(BoxFailure.OFFSCREEN, BoxProof.evaluate(facts(), "keyguard bar"))
    }

    @Test
    fun `main shade and qs keep the old offscreen classification`() {
        for (surface in listOf("main", "shade header", "qs header")) {
            assertEquals(
                "$surface must stay offscreen",
                BoxFailure.OFFSCREEN,
                BoxProof.evaluate(facts(), surface)
            )
        }
        // The surface-free overload is the replay contract and must not change.
        assertEquals(BoxFailure.OFFSCREEN, BoxProof.evaluate(facts()))
    }

    @Test
    fun `a detached keyguard stays detached, not pending`() {
        val facts = facts(attached = false)
        assertEquals(BoxFailure.DETACHED, BoxProof.evaluate(facts, "keyguard bar"))
        assertFalse(result(BoxFailure.DETACHED, facts).pending)
    }
}
