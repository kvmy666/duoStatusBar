package io.github.kvmy666.duostatusbar.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R23: automatic reports are on for an unanswered state, an explicit yes/no is final, a stored no is
 * re-asked once, and the five-second disabled window cannot be skipped.
 */
class ConsentGateTest {

    @Test
    fun `unanswered is enabled and needs no dialog by default`() {
        val state = AutoReportState()
        assertEquals(ConsentState.UNANSWERED, state.consent)
        assertTrue(ConsentGate.enabled(state.consent))
        assertFalse(ConsentGate.shouldShow(state.consent))
    }

    @Test
    fun `opt-in fallback disables unanswered and shows the dialog`() {
        assertFalse(ConsentGate.enabled(ConsentState.UNANSWERED, onByDefault = false))
        assertTrue(ConsentGate.shouldShow(ConsentState.UNANSWERED, onByDefault = false))
    }

    @Test
    fun `an answered yes or no is never asked again`() {
        assertFalse(ConsentGate.shouldShow(ConsentState.YES))
        assertFalse(ConsentGate.shouldShow(ConsentState.NO))
        assertFalse(ConsentGate.shouldShow(ConsentState.YES, onByDefault = false))
        assertFalse(ConsentGate.shouldShow(ConsentState.NO, onByDefault = false))
    }

    @Test
    fun `yes stays on and no stays off in both modes`() {
        assertTrue(ConsentGate.enabled(ConsentState.YES))
        assertFalse(ConsentGate.enabled(ConsentState.NO))
        assertTrue(ConsentGate.enabled(ConsentState.YES, onByDefault = false))
        assertFalse(ConsentGate.enabled(ConsentState.NO, onByDefault = false))
    }

    @Test
    fun `a stored no is re-asked once only while the default is on`() {
        assertTrue(ConsentGate.shouldReask(ConsentState.NO, reaskedVersion = 0))
        assertFalse(
            "the marker records that the re-ask was shown",
            ConsentGate.shouldReask(ConsentState.NO, reaskedVersion = 42)
        )
        assertFalse(ConsentGate.shouldReask(ConsentState.YES, reaskedVersion = 0))
        assertFalse(ConsentGate.shouldReask(ConsentState.UNANSWERED, reaskedVersion = 0))
        assertFalse(
            "the opt-in fallback has no no-re-ask",
            ConsentGate.shouldReask(ConsentState.NO, reaskedVersion = 0, onByDefault = false)
        )
    }

    @Test
    fun `the dialog is due for a first answer or the one re-ask`() {
        assertFalse(ConsentGate.shouldShowDialog(ConsentState.UNANSWERED, 0))
        assertTrue(ConsentGate.shouldShowDialog(ConsentState.UNANSWERED, 0, onByDefault = false))
        assertTrue(ConsentGate.shouldShowDialog(ConsentState.NO, 0))
        assertFalse(ConsentGate.shouldShowDialog(ConsentState.NO, 0, onByDefault = false))
        assertFalse(ConsentGate.shouldShowDialog(ConsentState.NO, 42))
        assertFalse(ConsentGate.shouldShowDialog(ConsentState.YES, 0))
    }

    @Test
    fun `countdown starts at five and the buttons enable at zero`() {
        assertEquals(5, ConsentGate.COUNTDOWN_SECONDS)
        assertEquals(5, ConsentGate.remaining(0))
        assertEquals(4, ConsentGate.remaining(1))
        assertEquals(1, ConsentGate.remaining(4))
        assertEquals(0, ConsentGate.remaining(5))
        assertFalse(ConsentGate.buttonsEnabled(0))
        assertFalse(ConsentGate.buttonsEnabled(4))
        assertTrue(ConsentGate.buttonsEnabled(5))
        assertTrue(ConsentGate.buttonsEnabled(99))
        assertEquals(0, ConsentGate.remaining(99))
    }
}
