package io.github.kvmy666.duostatusbar.hook.diag

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * R26-REV D5: a retained drawable is not represented at all; the proof is attachment + size/alpha +
 * the global visible rect. GONE with a non-empty global rect is the failure state (DRAWN), not hidden.
 */
class IosHideProofTest {

    private fun facts(
        attached: Boolean = true,
        visibility: Int = 0,
        alpha: Float = 1f,
        width: Int = 10,
        height: Int = 10,
        isShown: Boolean = true,
        globalVisible: Boolean = false
    ) = IosHideFacts(attached, visibility, alpha, width, height, isShown, globalVisible)

    @Test
    fun `gone with no global rect is hidden`() {
        assertEquals(
            IosHideState.HIDDEN,
            IosHideProof.evaluate(facts(visibility = 8, isShown = false, globalVisible = false))
        )
    }

    @Test
    fun `gone but a non-empty global rect is drawn`() {
        assertEquals(
            IosHideState.DRAWN,
            IosHideProof.evaluate(facts(visibility = 8, isShown = false, globalVisible = true))
        )
    }

    @Test
    fun `invisible battery is hidden`() {
        assertEquals(
            IosHideState.HIDDEN,
            IosHideProof.evaluate(facts(visibility = 4, isShown = false, globalVisible = false))
        )
    }

    @Test
    fun `visible laid-out view is drawn`() {
        assertEquals(
            IosHideState.DRAWN,
            IosHideProof.evaluate(facts(visibility = 0, isShown = true, globalVisible = true))
        )
    }

    @Test
    fun `detached view is detached`() {
        assertEquals(
            IosHideState.DETACHED,
            IosHideProof.evaluate(facts(attached = false, isShown = false, globalVisible = false))
        )
    }

    @Test
    fun `zero size or transparent is hidden even with a global rect`() {
        assertEquals(
            IosHideState.HIDDEN,
            IosHideProof.evaluate(facts(width = 0, height = 0, globalVisible = true))
        )
        assertEquals(
            IosHideState.HIDDEN,
            IosHideProof.evaluate(facts(alpha = 0f, globalVisible = true))
        )
    }
}
