package io.github.kvmy666.duostatusbar

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * R41-B2: `deaths`/`crashRecords` must be truthful. Without a privileged capture a missing or failed
 * read is unknown/unreadable, never a measured zero; a privileged capture may report a real zero.
 */
class RootLogsTruthTest {

    @Test
    fun `no privilege and no failure is unknown no-root for both counters`() {
        assertEquals(
            "unknown(no-root)",
            RootLogs.crashRecordSummary(
                privileged = false, failure = null, unreadable = false, currentCount = 0
            )
        )
        assertEquals("deaths=unknown(no-root)", RootLogs.deathSummary(null, null, noRoot = true))
        assertEquals("deaths=unknown(no-root)", RootLogs.deathSummary(null, null, true))
    }

    @Test
    fun `a privileged capture may report a measured zero only when the sections were read`() {
        assertEquals(
            "0",
            RootLogs.crashRecordSummary(
                privileged = true, failure = null, unreadable = false, currentCount = 0
            )
        )
        assertEquals("deaths=0", RootLogs.deathSummary(0, null, noRoot = false))
    }

    @Test
    fun `a privileged capture with unreadable crash sections is not a zero`() {
        assertEquals(
            "unknown(unreadable)",
            RootLogs.crashRecordSummary(
                privileged = true, failure = null, unreadable = true, currentCount = 0
            )
        )
    }

    @Test
    fun `a failed read is unreadable not zero`() {
        assertEquals(
            "unreadable:root shell timed out",
            RootLogs.crashRecordSummary(
                privileged = false,
                failure = "root shell timed out",
                unreadable = true,
                currentCount = 0
            )
        )
        assertEquals(
            "deaths=unreadable:root shell timed out",
            RootLogs.deathSummary(null, "root shell timed out", noRoot = true)
        )
    }

    @Test
    fun `the two-argument deathSummary keeps its old wording`() {
        assertEquals("deaths=3", RootLogs.deathSummary(3, null))
        assertEquals("deaths=0", RootLogs.deathSummary(0, null))
        assertEquals("deaths=unknown", RootLogs.deathSummary(null, null))
        assertEquals("deaths=unreadable:x", RootLogs.deathSummary(null, "x"))
    }
}
