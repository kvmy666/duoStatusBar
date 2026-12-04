package io.github.kvmy666.duostatusbar.settings

import io.github.kvmy666.duostatusbar.settings.TelegramLog.FailureGroup
import io.github.kvmy666.duostatusbar.settings.TelegramLog.ReportOutcome
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The report screen shows a short, plain-English reason for a failed upload. That copy is chosen from a
 * closed set, so an unknown token must never leak an internal string into the UI. This pure mapping is
 * pinned here instead of only being exercised on a device.
 */
class TelegramLogReasonTest {

    @Test
    fun `stable reason tokens map to their own group`() {
        assertEquals(FailureGroup.NOT_CONFIGURED, TelegramLog.reasonGroup("not-configured"))
        assertEquals(FailureGroup.RATE_LIMITED, TelegramLog.reasonGroup("rate-limited"))
        assertEquals(FailureGroup.NO_TICKET, TelegramLog.reasonGroup("no-ticket"))
    }

    @Test
    fun `http 4xx and 5xx are server failures`() {
        assertEquals(FailureGroup.SERVER, TelegramLog.reasonGroup("http-400"))
        assertEquals(FailureGroup.SERVER, TelegramLog.reasonGroup("http-403"))
        assertEquals(FailureGroup.SERVER, TelegramLog.reasonGroup("http-500"))
        assertEquals(FailureGroup.SERVER, TelegramLog.reasonGroup("http-503"))
    }

    @Test
    fun `an http status outside 4xx and 5xx is not a server failure`() {
        assertEquals(FailureGroup.OTHER, TelegramLog.reasonGroup("http-200"))
        assertEquals(FailureGroup.OTHER, TelegramLog.reasonGroup("http-302"))
    }

    @Test
    fun `upload phases are network failures`() {
        assertEquals(FailureGroup.NETWORK, TelegramLog.reasonGroup("ConnectException:connect"))
        assertEquals(FailureGroup.NETWORK, TelegramLog.reasonGroup("SocketTimeoutException:body"))
        assertEquals(FailureGroup.NETWORK, TelegramLog.reasonGroup("IOException:response"))
    }

    @Test
    fun `network exception classes without a phase are network failures`() {
        assertEquals(FailureGroup.NETWORK, TelegramLog.reasonGroup("ConnectException"))
        assertEquals(FailureGroup.NETWORK, TelegramLog.reasonGroup("SocketTimeoutException"))
        assertEquals(FailureGroup.NETWORK, TelegramLog.reasonGroup("IOException"))
        assertEquals(FailureGroup.NETWORK, TelegramLog.reasonGroup("UnknownHostException"))
    }

    @Test
    fun `anything else is other`() {
        assertEquals(FailureGroup.OTHER, TelegramLog.reasonGroup("upload"))
        assertEquals(FailureGroup.OTHER, TelegramLog.reasonGroup(""))
        assertEquals(FailureGroup.OTHER, TelegramLog.reasonGroup("something-unexpected"))
    }

    @Test
    fun `the write failure token never leaks an internal string`() {
        assertEquals(FailureGroup.OTHER, TelegramLog.reasonGroup(TelegramLog.REASON_REPORT_WRITE))
    }

    @Test
    fun `a missing zip is a write failure, not a claimed saved report`() {
        assertEquals(
            ReportOutcome.WRITE_FAILED,
            TelegramLog.reportOutcome(
                TelegramLog.SendResult(
                    TelegramLog.Result.FAILED,
                    reason = TelegramLog.REASON_REPORT_WRITE
                ),
                zipWritten = false
            )
        )
    }

    @Test
    fun `delivered without a ticket is sent without a ticket`() {
        assertEquals(
            ReportOutcome.SENT_NO_TICKET,
            TelegramLog.reportOutcome(
                TelegramLog.SendResult(TelegramLog.Result.SENT, ticket = null, reason = "no-ticket"),
                zipWritten = true
            )
        )
    }

    @Test
    fun `delivered with a ticket is the ticket success screen`() {
        assertEquals(
            ReportOutcome.SENT_WITH_TICKET,
            TelegramLog.reportOutcome(
                TelegramLog.SendResult(TelegramLog.Result.SENT, ticket = "D-42"),
                zipWritten = true
            )
        )
    }

    @Test
    fun `a failed upload with a saved zip is a plain failure`() {
        assertEquals(
            ReportOutcome.FAILED,
            TelegramLog.reportOutcome(
                TelegramLog.SendResult(TelegramLog.Result.FAILED, reason = "ConnectException:connect"),
                zipWritten = true
            )
        )
    }
}
