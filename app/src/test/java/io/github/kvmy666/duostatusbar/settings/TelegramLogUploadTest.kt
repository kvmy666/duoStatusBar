package io.github.kvmy666.duostatusbar.settings

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R19 addendum item 8: a response timeout after the request body was written is a delivery we cannot
 * confirm, not a failed upload. Treating it as failed re-sent the same report up to five times on
 * SM-G991B; treating it as delivered stamps the fingerprint and uses the daily cap. A connect/write
 * failure or an HTTP 4xx-5xx stays a real failure.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TelegramLogUploadTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun reportFile(): java.io.File =
        tmp.newFile("report.zip").apply { writeBytes(ByteArray(16)) }

    private fun upload(connection: HttpURLConnection): TelegramLog.UploadOutcome =
        TelegramLog.postMultipartOutcome(
            url = "http://127.0.0.1/upload",
            file = reportFile(),
            caption = "caption",
            extraFields = emptyMap(),
            connectionFactory = { connection }
        )

    @Test
    fun `a read timeout after the body is delivery-unknown and not retried`() {
        val outcome = upload(FakeConnection(responseFailure = SocketTimeoutException("timeout")))
        assertTrue(outcome.delivered)
        assertTrue(outcome.deliveryUnknown)
        assertEquals("", outcome.error)
        assertTrue(
            "a delivery-unknown upload must map to sent for the automatic path",
            TelegramLog.relayResult(outcome).sent
        )
    }

    @Test
    fun `a connect or write failure stays a retry`() {
        val outcome = upload(FakeConnection(writeFailure = ConnectException("refused")))
        assertFalse(outcome.delivered)
        assertFalse(outcome.deliveryUnknown)
        assertEquals("ConnectException:connect", outcome.error)
        assertFalse(TelegramLog.relayResult(outcome).sent)
    }

    @Test
    fun `a close timeout after the final boundary is delivery-unknown`() {
        // The whole multipart body was handed over; the close/flush timed out. This is a delivery we
        // cannot confirm, not a pre-body retry, so the automatic path must never re-send it.
        val outcome = upload(FakeConnection(closeFailure = SocketTimeoutException("close")))
        assertTrue(outcome.delivered)
        assertTrue(outcome.deliveryUnknown)
        assertEquals("", outcome.error)
        assertEquals("body", TelegramLog.uploadPhase(bodyWritten = true, httpCode = null))
        assertTrue(TelegramLog.relayResult(outcome).sent)
    }

    @Test
    fun `a failure after a response code carries the response phase`() {
        val outcome = upload(
            FakeConnection(code = 200, bodyFailure = java.io.IOException("reset"))
        )
        assertFalse(outcome.delivered)
        assertEquals("IOException:response", outcome.error)
        assertFalse(TelegramLog.relayResult(outcome).sent)
    }

    @Test
    fun `an HTTP 500 stays a retry`() {
        val outcome = upload(FakeConnection(code = 500))
        assertFalse(outcome.delivered)
        assertEquals("http-500", outcome.error)
        assertFalse(TelegramLog.relayResult(outcome).sent)
    }

    @Test
    fun `an HTTP 429 stays a retry`() {
        val outcome = upload(FakeConnection(code = 429))
        assertFalse(outcome.delivered)
        assertEquals("http-429", outcome.error)
    }

    @Test
    fun `an HTTP 200 is delivered`() {
        val outcome = upload(FakeConnection(code = 200))
        assertTrue(outcome.delivered)
        assertFalse(outcome.deliveryUnknown)
        assertTrue(TelegramLog.relayResult(outcome).sent)
    }

    @Test
    fun `a known HTTP 500 response body timeout is a retry`() {
        assertEquals(
            TelegramLog.UploadFailure.RETRY,
            TelegramLog.classifyUploadFailure(
                bodyWritten = true,
                httpCode = 500,
                error = SocketTimeoutException("body")
            )
        )
    }

    @Test
    fun `a known HTTP 200 response body timeout is delivered`() {
        assertEquals(
            TelegramLog.UploadFailure.DELIVERED,
            TelegramLog.classifyUploadFailure(
                bodyWritten = true,
                httpCode = 200,
                error = SocketTimeoutException("body")
            )
        )
    }

    @Test
    fun `a response-body timeout after HTTP 200 is delivered`() {
        val outcome = upload(FakeConnection(code = 200, bodyFailure = SocketTimeoutException("body")))
        assertTrue(outcome.delivered)
        assertFalse(outcome.deliveryUnknown)
        assertTrue(
            "a 2xx body timeout is already delivered for the automatic path",
            TelegramLog.relayResult(outcome).sent
        )
    }

    @Test
    fun `a response-body timeout after HTTP 500 stays a retry`() {
        val outcome = upload(FakeConnection(code = 500, errorFailure = SocketTimeoutException("body")))
        assertFalse(outcome.delivered)
        assertFalse(TelegramLog.relayResult(outcome).sent)
    }

    @Test
    fun `the read timeout is sixty seconds`() {
        assertEquals(60_000, TelegramLog.UPLOAD_READ_TIMEOUT_MS)
    }

    private class FakeConnection(
        private val code: Int = 200,
        private val responseFailure: Throwable? = null,
        private val writeFailure: Throwable? = null,
        private val bodyFailure: Throwable? = null,
        private val errorFailure: Throwable? = null,
        private val closeFailure: Throwable? = null
    ) : HttpURLConnection(URL("http://127.0.0.1/upload")) {
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy(): Boolean = false
        override fun getOutputStream(): OutputStream {
            writeFailure?.let { throw it }
            return CloseThrowingStream(closeFailure)
        }
        override fun getResponseCode(): Int {
            responseFailure?.let { throw it }
            return code
        }
        override fun getInputStream(): InputStream {
            bodyFailure?.let { throw it }
            return ByteArrayInputStream("ok".toByteArray())
        }
        override fun getErrorStream(): InputStream {
            errorFailure?.let { throw it }
            return ByteArrayInputStream("error".toByteArray())
        }
    }

    /** Buffers the body; a configured close failure is thrown from `close()` after the body is written. */
    private class CloseThrowingStream(private val closeFailure: Throwable?) : OutputStream() {
        private val delegate = ByteArrayOutputStream()
        override fun write(b: Int) = delegate.write(b)
        override fun write(b: ByteArray, off: Int, len: Int) = delegate.write(b, off, len)
        override fun flush() = delegate.flush()
        override fun close() {
            closeFailure?.let { throw it }
            delegate.close()
        }
    }
}
