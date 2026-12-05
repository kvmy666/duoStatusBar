package io.github.kvmy666.duostatusbar.hook

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * R36b-P1: the owner mode is decided once per process at the first *authoritative* settings read and
 * never changes until a SystemUI restart. An unreachable read is not off (C11), and a later request
 * for another owner is only pending.
 */
class ModeFreezeTest {

    private val freeze = ModeFreeze()

    @Before
    fun setUp() {
        freeze.resetForTest()
    }

    @After
    fun tearDown() {
        freeze.resetForTest()
    }

    @Test
    fun `the first authoritative read freezes duo`() {
        val decision = freeze.decide(BarOwner.DUO, authoritative = true, revision = 5L)
        assertEquals(BarOwner.DUO, decision.frozen)
        assertEquals(BarOwner.DUO, decision.requested)
        assertNull(decision.pending)
        assertTrue(decision.firstFreeze)
        assertFalse(decision.logPending)
        assertFalse(decision.unresolved)
        assertEquals(BarOwner.DUO, freeze.current())
    }

    @Test
    fun `the first authoritative read freezes ios`() {
        val decision = freeze.decide(BarOwner.IOS, authoritative = true, revision = 6L)
        assertEquals(BarOwner.IOS, decision.frozen)
        assertTrue(decision.firstFreeze)
        assertEquals(BarOwner.IOS, freeze.current())
    }

    @Test
    fun `the first authoritative read freezes off`() {
        val decision = freeze.decide(BarOwner.NONE, authoritative = true, revision = 7L)
        assertEquals(BarOwner.NONE, decision.frozen)
        assertTrue(decision.firstFreeze)
        assertEquals(BarOwner.NONE, freeze.current())
        assertEquals("off", ModeFreeze.modeName(BarOwner.NONE))
    }

    @Test
    fun `unreachable then a real read freezes only on the real read`() {
        val unreachable = freeze.decide(BarOwner.NONE, authoritative = false, revision = 1L)
        assertNull(unreachable.frozen)
        assertTrue(unreachable.unresolved)
        assertFalse(unreachable.firstFreeze)
        assertNull(freeze.current())

        val real = freeze.decide(BarOwner.DUO, authoritative = true, revision = 2L)
        assertEquals(BarOwner.DUO, real.frozen)
        assertTrue(real.firstFreeze)
        assertEquals(BarOwner.DUO, freeze.current())
    }

    @Test
    fun `a different owner after the freeze is pending and ownership stays`() {
        freeze.decide(BarOwner.DUO, authoritative = true, revision = 1L)
        val decision = freeze.decide(BarOwner.IOS, authoritative = true, revision = 2L)

        assertEquals(BarOwner.DUO, decision.frozen)
        assertEquals(BarOwner.IOS, decision.requested)
        assertEquals(BarOwner.IOS, decision.pending)
        assertFalse(decision.firstFreeze)
        assertTrue(decision.logPending)
        assertEquals(BarOwner.DUO, freeze.current())
    }

    @Test
    fun `the same owner after the freeze is accepted`() {
        freeze.decide(BarOwner.DUO, authoritative = true, revision = 1L)
        val decision = freeze.decide(BarOwner.DUO, authoritative = true, revision = 2L)

        assertEquals(BarOwner.DUO, decision.frozen)
        assertNull(decision.pending)
        assertFalse(decision.logPending)
        assertEquals(BarOwner.DUO, freeze.current())
    }

    @Test
    fun `a non-authoritative read after the freeze never changes the owner`() {
        freeze.decide(BarOwner.DUO, authoritative = true, revision = 1L)
        val decision = freeze.decide(BarOwner.IOS, authoritative = false, revision = 99L)

        assertEquals(BarOwner.DUO, decision.frozen)
        assertEquals(BarOwner.IOS, decision.requested)
        assertNull(decision.pending)
        assertFalse(decision.firstFreeze)
        assertFalse(decision.logPending)
        assertEquals(BarOwner.DUO, freeze.current())
    }

    @Test
    fun `a pending owner survives a non-authoritative read`() {
        freeze.decide(BarOwner.DUO, authoritative = true, revision = 1L)
        val pending = freeze.decide(BarOwner.IOS, authoritative = true, revision = 2L)
        assertEquals(BarOwner.IOS, pending.pending)

        // An outage (LAST_GOOD/NONE/REJECTED) is not a decision: the saved request keeps waiting.
        val outage = freeze.decide(BarOwner.NONE, authoritative = false, revision = 99L)
        assertEquals(BarOwner.DUO, outage.frozen)
        assertEquals(BarOwner.IOS, outage.pending)
        assertFalse(outage.logPending)
        assertEquals(BarOwner.DUO, freeze.current())

        // A repeated authoritative read at the same revision neither re-logs nor clears it.
        val repeated = freeze.decide(BarOwner.IOS, authoritative = true, revision = 2L)
        assertEquals(BarOwner.IOS, repeated.pending)
        assertFalse(repeated.logPending)
    }

    @Test
    fun `an authoritative read back to the frozen owner clears pending`() {
        freeze.decide(BarOwner.DUO, authoritative = true, revision = 1L)
        freeze.decide(BarOwner.IOS, authoritative = true, revision = 2L)

        val reverted = freeze.decide(BarOwner.DUO, authoritative = true, revision = 3L)
        assertEquals(BarOwner.DUO, reverted.frozen)
        assertNull(reverted.pending)
        assertFalse(reverted.logPending)

        val outage = freeze.decide(BarOwner.IOS, authoritative = false, revision = 100L)
        assertNull("a cleared pending request must not come back from an outage", outage.pending)
        assertEquals(BarOwner.DUO, outage.frozen)
    }

    @Test
    fun `the pending line is logged once per distinct revision`() {
        freeze.decide(BarOwner.DUO, authoritative = true, revision = 1L)

        val first = freeze.decide(BarOwner.IOS, authoritative = true, revision = 2L)
        assertTrue(first.logPending)

        val repeated = freeze.decide(BarOwner.IOS, authoritative = true, revision = 2L)
        assertTrue(repeated.logPending.not())
        assertEquals(BarOwner.IOS, repeated.pending)

        val nextRevision = freeze.decide(BarOwner.IOS, authoritative = true, revision = 3L)
        assertTrue(nextRevision.logPending)
    }

    @Test
    fun `force off overrides a frozen duo and clears pending`() {
        freeze.decide(BarOwner.DUO, authoritative = true, revision = 1L)
        freeze.decide(BarOwner.IOS, authoritative = true, revision = 2L)

        freeze.force(BarOwner.NONE)
        assertEquals(BarOwner.NONE, freeze.current())

        val outage = freeze.decide(BarOwner.IOS, authoritative = false, revision = 3L)
        assertEquals(BarOwner.NONE, outage.frozen)
        assertNull("force must drop the pending app request", outage.pending)
    }

    @Test
    fun `an authoritative read after force off becomes pending not a new freeze`() {
        freeze.decide(BarOwner.DUO, authoritative = true, revision = 1L)
        freeze.force(BarOwner.NONE)

        val requested = freeze.decide(BarOwner.DUO, authoritative = true, revision = 2L)
        assertEquals(BarOwner.NONE, requested.frozen)
        assertEquals(BarOwner.DUO, requested.pending)
        assertFalse(requested.firstFreeze)
        assertTrue(requested.logPending)
        assertEquals(BarOwner.NONE, freeze.current())
    }

    @Test
    fun `force is idempotent`() {
        freeze.decide(BarOwner.DUO, authoritative = true, revision = 1L)
        freeze.force(BarOwner.NONE)
        freeze.force(BarOwner.NONE)
        assertEquals(BarOwner.NONE, freeze.current())

        val repeated = freeze.decide(BarOwner.NONE, authoritative = true, revision = 2L)
        assertEquals(BarOwner.NONE, repeated.frozen)
        assertNull(repeated.pending)
        assertFalse(repeated.firstFreeze)
    }

    @Test
    fun `reset clears the frozen owner, pending request and pending log`() {
        freeze.decide(BarOwner.DUO, authoritative = true, revision = 1L)
        freeze.decide(BarOwner.IOS, authoritative = true, revision = 2L)
        freeze.resetForTest()

        assertNull(freeze.current())
        val decision = freeze.decide(BarOwner.IOS, authoritative = false, revision = 3L)
        assertTrue(decision.unresolved)
        assertNull(decision.frozen)
        assertNull("reset must drop the pending request", decision.pending)
    }
}
