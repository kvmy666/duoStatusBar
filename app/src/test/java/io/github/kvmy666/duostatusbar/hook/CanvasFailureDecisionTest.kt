package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Finding 2: a failed Canvas is final. The host must never take the Rive→Canvas fallback from an
 * element that is already Canvas, which would create another Canvas on every failed proof.
 */
class CanvasFailureDecisionTest {

    @Test
    fun `a Canvas failure is final`() {
        assertTrue(DuoIconHost.canvasFailureIsFinal(isCanvas = true))
    }

    @Test
    fun `a Rive failure still reaches the Canvas fallback`() {
        assertFalse(DuoIconHost.canvasFailureIsFinal(isCanvas = false))
    }
}
