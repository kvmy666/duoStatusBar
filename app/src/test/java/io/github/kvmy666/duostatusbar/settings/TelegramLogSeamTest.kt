package io.github.kvmy666.duostatusbar.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R37: the relay URL, relay key and connection are injectable on both send paths, so the preflight and
 * the post can be proven without touching BuildConfig or the network. Production callers pass nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TelegramLogSeamTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun resetCooldown() {
        DuoPrefs.writeLogSentAt(context, 0L)
    }

    private fun reportZip(): File =
        File.createTempFile("duo-report", ".zip").apply { writeBytes(ByteArray(16)) }

    @Test
    fun `sendRelayOnly reports a delivered upload as sent`() {
        val zip = reportZip()
        try {
            val result = TelegramLog.sendRelayOnly(
                zip,
                "caption",
                connectionFactory = { FakeConnection(code = 200, body = "ok") },
                relay = "http://127.0.0.1/upload",
                relayKey = "test-key"
            )
            assertTrue(result.sent)
            assertEquals("", result.error)
        } finally {
            zip.delete()
        }
    }

    @Test
    fun `sendRelayOnly reports an HTTP 500 with the stable token`() {
        val zip = reportZip()
        try {
            val result = TelegramLog.sendRelayOnly(
                zip,
                "caption",
                connectionFactory = { FakeConnection(code = 500) },
                relay = "http://127.0.0.1/upload",
                relayKey = "test-key"
            )
            assertEquals(false, result.sent)
            assertEquals("http-500", result.error)
        } finally {
            zip.delete()
        }
    }

    @Test
    fun `sendWithTicket parses the ticket and stamps the cooldown`() {
        val zip = reportZip()
        try {
            val result = TelegramLog.sendWithTicket(
                context = context,
                file = zip,
                caption = "caption",
                connectionFactory = { FakeConnection(code = 200, body = "{\"ticket\":\"D-42\"}") },
                relay = "http://127.0.0.1/upload",
                relayKey = "test-key"
            )
            assertEquals(TelegramLog.Result.SENT, result.result)
            assertEquals("D-42", result.ticket)
            assertTrue("a delivered send must stamp the cooldown", DuoPrefs.logSentAt(context) > 0L)
        } finally {
            zip.delete()
        }
    }

    @Test
    fun `a second immediate sendWithTicket is rate limited before any connection`() {
        var connections = 0
        val factory: (String) -> HttpURLConnection = {
            connections++
            FakeConnection(code = 200, body = "{\"ticket\":\"D-42\"}")
        }
        val first = reportZip()
        val second = reportZip()
        try {
            val sent = TelegramLog.sendWithTicket(
                context = context,
                file = first,
                caption = "caption",
                connectionFactory = factory,
                relay = "http://127.0.0.1/upload",
                relayKey = "test-key"
            )
            assertEquals(TelegramLog.Result.SENT, sent.result)
            assertEquals(1, connections)

            val limited = TelegramLog.sendWithTicket(
                context = context,
                file = second,
                caption = "caption",
                connectionFactory = factory,
                relay = "http://127.0.0.1/upload",
                relayKey = "test-key"
            )
            assertEquals(TelegramLog.Result.RATE_LIMITED, limited.result)
            assertEquals("rate-limited", limited.reason)
            assertEquals("the cooldown must short-circuit before any connection", 1, connections)
        } finally {
            first.delete()
            second.delete()
        }
    }

    private class FakeConnection(
        private val code: Int = 200,
        private val body: String = "ok"
    ) : HttpURLConnection(URL("http://127.0.0.1/upload")) {
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy(): Boolean = false
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getResponseCode(): Int = code
        override fun getInputStream(): InputStream = ByteArrayInputStream(body.toByteArray())
        override fun getErrorStream(): InputStream = ByteArrayInputStream("error".toByteArray())
    }
}
