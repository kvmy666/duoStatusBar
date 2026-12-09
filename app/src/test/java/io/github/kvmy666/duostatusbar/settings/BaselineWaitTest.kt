package io.github.kvmy666.duostatusbar.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ITEM 5: the automatic baseline waits for first user-present, then a current-pid dump, then the
 * module settle, bounded for two minutes. Field tuples: u1210b/e locked at report time; u1210c
 * `status pid=25258` vs `dump stale pid=21544`.
 */
class BaselineWaitTest {

    private fun decide(
        userPresent: Boolean?,
        statusPid: String?,
        dumpPid: String?,
        settleReady: Boolean,
        settleReason: SettleReason = SettleReason.NONE,
        waitedMs: Long = 0L
    ) = BaselineWait.decide(
        userPresent = userPresent,
        statusPid = statusPid,
        dumpPid = dumpPid,
        settleReady = settleReady,
        settleReason = settleReason,
        waitedMs = waitedMs
    )

    @Test
    fun `locked waits for user present even when the settle is ready`() {
        val decision = decide(
            userPresent = false,
            statusPid = "25258",
            dumpPid = "25258",
            settleReady = true
        )
        assertFalse(decision.ready)
        assertEquals(SettleReason.USER_PRESENT, decision.reason)
    }

    @Test
    fun `a stale dump pid waits for the current pid`() {
        val decision = decide(
            userPresent = true,
            statusPid = "25258",
            dumpPid = "21544",
            settleReady = true
        )
        assertFalse(decision.ready)
        assertEquals(SettleReason.STALE_PID, decision.reason)
    }

    @Test
    fun `a current pid with an unsettled module keeps the module reason`() {
        val decision = decide(
            userPresent = true,
            statusPid = "25258",
            dumpPid = "25258",
            settleReady = false,
            settleReason = SettleReason.ATTACHED_PENDING
        )
        assertFalse(decision.ready)
        assertEquals(SettleReason.ATTACHED_PENDING, decision.reason)
    }

    @Test
    fun `unlocked current pid and settled module is ready`() {
        val decision = decide(
            userPresent = true,
            statusPid = "25258",
            dumpPid = "25258",
            settleReady = true
        )
        assertTrue(decision.ready)
        assertEquals(SettleReason.NONE, decision.reason)
    }

    @Test
    fun `the deadline while locked sends with user present`() {
        val decision = decide(
            userPresent = false,
            statusPid = "25258",
            dumpPid = "25258",
            settleReady = false,
            settleReason = SettleReason.ATTACHED_PENDING,
            waitedMs = BaselineWait.MAX_WAIT_MS
        )
        assertTrue(decision.ready)
        assertEquals(SettleReason.USER_PRESENT, decision.reason)
    }

    @Test
    fun `the deadline with a stale pid sends with stale pid`() {
        val decision = decide(
            userPresent = true,
            statusPid = "25258",
            dumpPid = "21544",
            settleReady = false,
            settleReason = SettleReason.SURFACE_NOT_OBSERVED,
            waitedMs = BaselineWait.MAX_WAIT_MS
        )
        assertTrue(decision.ready)
        assertEquals(SettleReason.STALE_PID, decision.reason)
    }

    @Test
    fun `the deadline with settled module sends with none`() {
        val decision = decide(
            userPresent = true,
            statusPid = "25258",
            dumpPid = "25258",
            settleReady = true,
            waitedMs = BaselineWait.MAX_WAIT_MS
        )
        assertTrue(decision.ready)
        assertEquals(SettleReason.NONE, decision.reason)
    }

    @Test
    fun `an unreadable keyguard and pid do not block`() {
        val decision = decide(
            userPresent = null,
            statusPid = null,
            dumpPid = null,
            settleReady = true
        )
        assertTrue(decision.ready)
        assertEquals(SettleReason.NONE, decision.reason)
    }

    @Test
    fun `the decision is deterministic over 100 replays`() {
        data class Tuple(
            val userPresent: Boolean?,
            val statusPid: String?,
            val dumpPid: String?,
            val settleReady: Boolean,
            val waitedMs: Long,
            val ready: Boolean
        )

        val tuples = listOf(
            Tuple(false, "25258", "25258", true, 0L, false),
            Tuple(true, "25258", "21544", true, 0L, false),
            Tuple(true, "25258", "25258", true, 0L, true),
            Tuple(false, "25258", "25258", false, BaselineWait.MAX_WAIT_MS, true)
        )
        repeat(100) {
            for (tuple in tuples) {
                val decision = decide(
                    userPresent = tuple.userPresent,
                    statusPid = tuple.statusPid,
                    dumpPid = tuple.dumpPid,
                    settleReady = tuple.settleReady,
                    settleReason = SettleReason.ATTACHED_PENDING,
                    waitedMs = tuple.waitedMs
                )
                assertEquals(tuple.ready, decision.ready)
            }
        }
    }
}
