package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The slow re-read schedule after the fast boot budget expired. It must keep going while the provider
 * is unreachable, but the wait is capped so the loop never becomes a battery drain.
 */
class GateRetryTest {

    @Test
    fun `the first re-read waits thirty seconds`() {
        assertEquals(30_000L, GateRetry.delayFor(0))
    }

    @Test
    fun `the second re-read waits sixty seconds`() {
        assertEquals(60_000L, GateRetry.delayFor(1))
    }

    @Test
    fun `the schedule is monotonic`() {
        var previous = 0L
        for (attempt in 0..8) {
            val delay = GateRetry.delayFor(attempt)
            assertTrue("attempt $attempt must not shrink", delay >= previous)
            previous = delay
        }
    }

    @Test
    fun `the delay is capped and never null`() {
        assertEquals(GateRetry.capMs, GateRetry.delayFor(3))
        assertEquals(GateRetry.capMs, GateRetry.delayFor(4))
        assertEquals(GateRetry.capMs, GateRetry.delayFor(100))
        assertTrue("a negative attempt still yields a usable delay", GateRetry.delayFor(-1) > 0L)
    }

    @Test
    fun `the cap stays at or below five minutes`() {
        assertTrue("the re-read must not cost more than one read every five minutes", GateRetry.capMs <= 300_000L)
    }
}
