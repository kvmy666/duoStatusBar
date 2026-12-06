package io.github.kvmy666.duostatusbar.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** R37: the report trigger token is stable, normalised and never grows past the schema cap. */
class ReportTriggerTest {

    @Test
    fun `a missing or blank key is the legacy token`() {
        assertEquals(ReportTrigger.LEGACY, ReportTrigger.from(null))
        assertEquals(ReportTrigger.LEGACY, ReportTrigger.from(""))
        assertEquals(ReportTrigger.LEGACY, ReportTrigger.from("   "))
    }

    @Test
    fun `first and manual tokens keep their prefix and normalise the cause`() {
        assertEquals("first:app-open", ReportTrigger.first("app-open"))
        assertEquals("first:consent-toggle", ReportTrigger.first("consent-toggle"))
        assertEquals("manual:device-support", ReportTrigger.manual("Device support"))
        assertEquals("manual:bug", ReportTrigger.manual(" Bug "))
    }

    @Test
    fun `normalisation keeps only lowercase letters digits colon and dash`() {
        assertEquals("first:a-b-c", ReportTrigger.first("A/B_C"))
        assertEquals("manual:feature-request", ReportTrigger.manual("Feature  request!"))
        assertEquals("first:app-open", ReportTrigger.from("FIRST:APP -- OPEN"))
    }

    @Test
    fun `the token is capped at forty eight characters`() {
        val raw = "first:" + "a".repeat(100)
        assertTrue(ReportTrigger.from(raw).length <= 48)
        assertTrue(ReportTrigger.first("b".repeat(100)).length <= 48)
    }

    @Test
    fun `a retry suffix never grows a full length base past the cap`() {
        val base = "a".repeat(48)
        val token = ReportTrigger.from(base, attempt = 1)
        assertTrue("the retry token must stay within the cap: ${token.length}", token.length <= 48)
        assertTrue(token, token.endsWith(":retry1"))
        assertEquals("the base is truncated before the suffix", 41, token.removeSuffix(":retry1").length)
        assertTrue(ReportTrigger.from(base, attempt = 3).length <= 48)
    }

    @Test
    fun `a retry suffix names the attempt but the base token is unchanged`() {
        assertEquals("first:app-open:retry1", ReportTrigger.from("first:app-open", attempt = 1))
        assertEquals("first:app-open:retry3", ReportTrigger.from("first:app-open", attempt = 3))
        assertEquals(
            "the base used for dedup must not carry the retry suffix",
            "first:app-open",
            ReportTrigger.from("first:app-open", attempt = 0)
        )
        assertEquals("legacy:retry2", ReportTrigger.from(null, attempt = 2))
    }
}
