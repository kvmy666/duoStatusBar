package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Finding 3: a stale right seat must be re-applied after the owner of `translationX` (ring hold or
 * charge shake) releases it. The decision is pure so the dirty set does not need a live view.
 */
class SeatDecisionTest {

    @Test
    fun `an unchanged seat has nothing to do`() {
        assertEquals(SeatDecision.NONE, seatDecision(holding = false, shaking = false, stale = false))
        assertEquals(SeatDecision.NONE, seatDecision(holding = true, shaking = false, stale = false))
        assertEquals(SeatDecision.NONE, seatDecision(holding = false, shaking = true, stale = false))
    }

    @Test
    fun `a stale seat is re-applied when nobody owns the translation`() {
        assertEquals(SeatDecision.RESEAT, seatDecision(holding = false, shaking = false, stale = true))
    }

    @Test
    fun `a stale seat is deferred while holding or shaking`() {
        assertEquals(SeatDecision.DEFER, seatDecision(holding = true, shaking = false, stale = true))
        assertEquals(SeatDecision.DEFER, seatDecision(holding = false, shaking = true, stale = true))
        assertEquals(SeatDecision.DEFER, seatDecision(holding = true, shaking = true, stale = true))
    }
}
