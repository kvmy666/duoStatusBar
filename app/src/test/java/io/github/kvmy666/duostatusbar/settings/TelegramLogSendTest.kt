package io.github.kvmy666.duostatusbar.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The manual report send through the injected connection seam: a failed upload must not delete the ZIP
 * that was already written, and a delivered report without a ticket is still a success.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TelegramLogSendTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun resetCooldown() {
        // The guard is configuration first, then the cooldown; start outside the cooldown.
        DuoPrefs.writeLogSentAt(context, 0L)
    }

    private fun reportZip(): File =
        File.createTempFile("duo-report", ".zip").apply { writeBytes(ByteArray(32)) }

    private fun send(file: File, connection: HttpURLConnection): TelegramLog.SendResult =
        TelegramLog.sendWithTicket(
            context = context,
            file = file,
            caption = "caption",
            connectionFactory = { connection },
            // Fixed test values: the build's relay secrets exist in the release job and on the
            // developer machine but not in plain CI, so the test must not read BuildConfig.
            relay = "https://relay.invalid/",
            relayKey = "test-relay-key"
        )

    @Test
    fun `a failed upload keeps the saved zip and reports the upload reason`() {
        val zip = reportZip()
        try {
            val result = send(zip, FakeConnection(writeFailure = ConnectException("refused")))
            assertTrue("the saved ZIP must survive a failed upload", zip.exists())
            assertEquals(TelegramLog.Result.FAILED, result.result)
            assertEquals("ConnectException:connect", result.reason)
            assertNull(result.ticket)
        } finally {
            zip.delete()
        }
    }

    @Test
    fun `a delivered report without a ticket is sent with a no-ticket reason`() {
        val zip = reportZip()
        try {
            val result = send(zip, FakeConnection(code = 200, body = "{\"ok\":true}"))
            assertEquals(TelegramLog.Result.SENT, result.result)
            assertNull(result.ticket)
            assertEquals("no-ticket", result.reason)
        } finally {
            zip.delete()
        }
    }

    @Test
    fun `a delivered report with a ticket is sent with the ticket`() {
        val zip = reportZip()
        try {
            val result = send(zip, FakeConnection(code = 200, body = "{\"ticket\":\"D-42\"}"))
            assertEquals(TelegramLog.Result.SENT, result.result)
            assertEquals("D-42", result.ticket)
            assertEquals("", result.reason)
        } finally {
            zip.delete()
        }
    }

    private class FakeConnection(
        private val code: Int = 200,
        private val body: String = "ok",
        private val writeFailure: Throwable? = null
    ) : HttpURLConnection(URL("http://127.0.0.1/upload")) {
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy(): Boolean = false

        override fun getOutputStream(): OutputStream {
            writeFailure?.let { throw it }
            return ByteArrayOutputStream()
        }

        override fun getResponseCode(): Int = code

        override fun getInputStream(): InputStream = ByteArrayInputStream(body.toByteArray())

        override fun getErrorStream(): InputStream = ByteArrayInputStream("error".toByteArray())
    }
}
