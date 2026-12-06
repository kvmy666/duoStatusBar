package io.github.kvmy666.duostatusbar.settings

import android.content.Context
import io.github.kvmy666.duostatusbar.BuildConfig
import io.github.kvmy666.duostatusbar.L
import java.io.File
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.UUID
import org.json.JSONObject

/**
 * One-tap bug-report delivery.
 *
 * Delivery goes through a Cloudflare Worker relay ([BuildConfig.TELEGRAM_RELAY_URL]); the Worker holds
 * the Telegram bot token as a server secret, so the APK carries nothing secret. The app authenticates
 * with the relay key ([BuildConfig.TELEGRAM_RELAY_KEY]) sent as `X-Duo-Key`. There is no direct
 * bot-token route.
 *
 * Everything is best-effort: no config, no network, or a rejection returns a non-SENT result with a
 * stable reason. Never throws.
 */
internal object TelegramLog {

    /** What happened when a send was attempted. */
    enum class Result { SENT, RATE_LIMITED, FAILED }

    /** A closed set of failure causes the manual report screen can explain. */
    enum class FailureGroup { NOT_CONFIGURED, RATE_LIMITED, NETWORK, SERVER, NO_TICKET, OTHER }

    /** What the manual report screen should show after a send attempt. */
    enum class ReportOutcome { SENT_WITH_TICKET, SENT_NO_TICKET, WRITE_FAILED, FAILED }

    data class SendResult(val result: Result, val ticket: String? = null, val reason: String = "")

    /** The automatic reporter's outcome, with a stable reason for the reporter-failure fingerprint. */
    data class RelaySendResult(val sent: Boolean, val error: String = "")

    /** How long a connection may take to open; a connect failure is a safe retry. */
    internal const val UPLOAD_CONNECT_TIMEOUT_MS = 15_000

    /** How long to wait for the response after the body was written; expiry there is delivery-unknown. */
    internal const val UPLOAD_READ_TIMEOUT_MS = 60_000

    /** The result of one multipart upload, including whether the outcome is delivery-unknown. */
    internal data class UploadOutcome(
        val body: String?,
        val delivered: Boolean,
        val error: String,
        val deliveryUnknown: Boolean = false
    )

    internal enum class UploadFailure { RETRY, DELIVERY_UNKNOWN, DELIVERED }

    /**
     * Classify an upload throw. A timeout while reading the response body after a known 2xx is a
     * delivered report, not a retry: the relay already accepted it. A timeout after the whole body was
     * written but before any response code was read is delivery-unknown (the relay may have accepted
     * it), so re-sending would duplicate the report. Anything else is a safe retry.
     */
    internal fun classifyUploadFailure(
        bodyWritten: Boolean,
        httpCode: Int?,
        error: Throwable
    ): UploadFailure = when {
        !bodyWritten || error !is SocketTimeoutException -> UploadFailure.RETRY
        httpCode == null -> UploadFailure.DELIVERY_UNKNOWN
        httpCode in 200..299 -> UploadFailure.DELIVERED
        else -> UploadFailure.RETRY
    }

    /** Map an automatic-path upload outcome to the reporter's stable result. */
    internal fun relayResult(outcome: UploadOutcome): RelaySendResult =
        if (outcome.delivered) {
            RelaySendResult(true)
        } else {
            RelaySendResult(false, outcome.error.ifBlank { "upload" })
        }

    /**
     * Where an upload failed, for the stable retry token: the response when a code was read, the body
     * when the whole body was handed over, else the connect/write phase. Pure, so the token is tested.
     */
    internal fun uploadPhase(bodyWritten: Boolean, httpCode: Int?): String = when {
        httpCode != null -> "response"
        bodyWritten -> "body"
        else -> "connect"
    }

    /** Stable reason for a report ZIP that could not be saved locally. */
    internal const val REASON_REPORT_WRITE = "report-write"

    /**
     * Classify a stable failure token into a closed set so the report screen can show a short,
     * plain-English reason. Pure, so the mapping is pinned by a unit test.
     */
    internal fun reasonGroup(reason: String): FailureGroup {
        val token = reason.trim()
        return when {
            token == "not-configured" -> FailureGroup.NOT_CONFIGURED
            token == "rate-limited" -> FailureGroup.RATE_LIMITED
            token == "no-ticket" -> FailureGroup.NO_TICKET
            token == REASON_REPORT_WRITE -> FailureGroup.OTHER
            token.matches(Regex("http-[45]\\d\\d")) -> FailureGroup.SERVER
            token.contains(":connect") || token.contains(":body") || token.contains(":response") ->
                FailureGroup.NETWORK
            token.contains("ConnectException") ||
                token.contains("SocketTimeoutException") ||
                token.contains("IOException") ||
                token.contains("UnknownHostException") -> FailureGroup.NETWORK
            else -> FailureGroup.OTHER
        }
    }

    /**
     * Hidden cooldown between successful sends. Repeated taps (or a stuck finger) cannot spam the bot,
     * and it survives an app restart because the last-sent time is persisted.
     */
    internal const val COOLDOWN_MS = 60_000L

    /** Whether both a relay URL and the relay key were compiled in. */
    fun configured(): Boolean =
        BuildConfig.TELEGRAM_RELAY_URL.isNotBlank() && BuildConfig.TELEGRAM_RELAY_KEY.isNotBlank()

    /**
     * True while [now] is inside the cooldown that started at [lastSentAt]. Pure, so the "the button
     * cannot spam" rule is pinned by a unit test rather than only exercised on a phone.
     */
    internal fun withinCooldown(lastSentAt: Long, now: Long): Boolean =
        (now - lastSentAt) in 0 until COOLDOWN_MS

    /**
     * The guard that runs before any network call: configuration first, then the cooldown. Pure, so the
     * ordering ("not configured" beats "rate limited") is pinned by JVM tests without touching
     * [BuildConfig].
     */
    internal fun preflightReason(
        relayUrl: String,
        relayKey: String,
        lastSentAt: Long,
        now: Long
    ): String? = when {
        relayUrl.isBlank() || relayKey.isBlank() -> "not-configured"
        withinCooldown(lastSentAt, now) -> "rate-limited"
        else -> null
    }

    /**
     * What the report screen should show. A missing ZIP is its own outcome, so the screen never claims
     * the report was saved when it was not. Pure, so the UI branch is pinned by a JVM test.
     */
    internal fun reportOutcome(result: SendResult, zipWritten: Boolean): ReportOutcome = when {
        !zipWritten -> ReportOutcome.WRITE_FAILED
        result.result == Result.SENT && !result.ticket.isNullOrBlank() ->
            ReportOutcome.SENT_WITH_TICKET
        result.result == Result.SENT -> ReportOutcome.SENT_NO_TICKET
        else -> ReportOutcome.FAILED
    }

    /** Uploads [file] to the relay and returns the sequential ticket assigned by it (if any). */
    fun sendWithTicket(
        context: Context,
        file: File,
        caption: String,
        connectionFactory: (String) -> HttpURLConnection = {
            URL(it).openConnection() as HttpURLConnection
        },
        relay: String = BuildConfig.TELEGRAM_RELAY_URL,
        relayKey: String = BuildConfig.TELEGRAM_RELAY_KEY
    ): SendResult {
        val now = System.currentTimeMillis()
        val preflight = preflightReason(relay, relayKey, DuoPrefs.logSentAt(context), now)
        if (preflight != null) {
            if (preflight == "rate-limited") {
                L.i("telegram: rate limited")
                return SendResult(Result.RATE_LIMITED, reason = preflight)
            }
            L.w("telegram: relay url or key missing; not sending")
            return SendResult(Result.FAILED, reason = preflight)
        }

        // The Worker holds the token, the app holds only the client key. The Worker also enforces its
        // own per-IP cooldown, which a modified app cannot bypass. It rejects requests without a
        // matching X-Duo-Key, so the key must be present.
        val outcome = postMultipartOutcome(
            relay,
            file,
            caption,
            extraFields = emptyMap(),
            headers = mapOf("X-Duo-Key" to relayKey),
            connectionFactory = connectionFactory
        )
        if (!outcome.delivered) {
            return SendResult(Result.FAILED, reason = outcome.error.ifBlank { "upload" })
        }
        // The relay accepted the report, so start the cooldown even if it returned no ticket; a
        // re-send would duplicate the upload.
        DuoPrefs.writeLogSentAt(context, now)
        val ticket = try {
            outcome.body
                ?.let { JSONObject(it).optString("ticket") }
                ?.takeIf { it.isNotBlank() }
        } catch (t: Throwable) {
            null
        }
        return if (ticket != null) {
            SendResult(Result.SENT, ticket)
        } else {
            // Delivered, so this is a success with a missing ticket, not an upload failure.
            SendResult(Result.SENT, ticket = null, reason = "no-ticket")
        }
    }

    /** Uploads [file] to the developer's chat, honouring the hidden client-side cooldown. */
    fun send(context: Context, file: File, caption: String): Result =
        sendWithTicket(context, file, caption).result

    /**
     * The automatic reporter's send path: relay only, never the direct bot-token route, and no manual
     * cooldown (the pulse owns its own daily cap). Returns a stable reason so a failure becomes a
     * `reporter_failure` fingerprint that the next pulse retries.
     */
    fun sendRelayOnly(
        file: File,
        caption: String,
        connectionFactory: (String) -> HttpURLConnection = {
            URL(it).openConnection() as HttpURLConnection
        },
        relay: String = BuildConfig.TELEGRAM_RELAY_URL,
        relayKey: String = BuildConfig.TELEGRAM_RELAY_KEY
    ): RelaySendResult {
        if (relay.isBlank() || relayKey.isBlank()) return RelaySendResult(false, "not-configured")
        val outcome = postMultipartOutcome(
            relay,
            file,
            caption,
            extraFields = emptyMap(),
            headers = mapOf("X-Duo-Key" to relayKey),
            connectionFactory = connectionFactory
        )
        return relayResult(outcome)
    }

    /**
     * The one multipart upload. [UploadOutcome.error] is a stable token (`not-configured`, `http-403`,
     * `<ExceptionClass>:<phase>` where phase is `connect`, `body` or `response`) that the automatic
     * reporter stores in its fingerprint.
     *
     * A throw after the body was written but before a response code was read is delivery-unknown: the
     * relay may have accepted the report, so the automatic path must stamp it rather than re-send it. A
     * timeout while reading the response body after a known 2xx is delivered for the same reason.
     * [connectionFactory] is injectable so that rule is pinned by a unit test.
     */
    internal fun postMultipartOutcome(
        url: String,
        file: File,
        caption: String,
        extraFields: Map<String, String>,
        headers: Map<String, String> = emptyMap(),
        connectionFactory: (String) -> HttpURLConnection = {
            URL(it).openConnection() as HttpURLConnection
        }
    ): UploadOutcome {
        var bodyWritten = false
        var httpCode: Int? = null
        return try {
            val boundary = "----duo" + UUID.randomUUID().toString().replace("-", "")
            val conn = connectionFactory(url).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = UPLOAD_CONNECT_TIMEOUT_MS
                readTimeout = UPLOAD_READ_TIMEOUT_MS
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                for ((name, value) in headers) setRequestProperty(name, value)
            }
            conn.outputStream.use { out ->
                for ((name, value) in extraFields) field(out, boundary, name, value)
                if (caption.isNotBlank()) field(out, boundary, "caption", caption)
                filePart(out, boundary, "document", file)
                out.write("--$boundary--\r\n".toByteArray())
                // The whole multipart body is now handed to the stream. Set this before close/flush so a
                // timeout there is a delivery we cannot confirm, not a pre-body retry.
                bodyWritten = true
            }
            val code = conn.responseCode
            httpCode = code
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }
            if (code !in 200..299) {
                L.w("log upload HTTP $code: ${body?.take(200)}")
            } else {
                L.i("log delivered (${file.length()} bytes)")
            }
            runCatching { conn.disconnect() }
            if (code in 200..299) {
                UploadOutcome(body, true, "")
            } else {
                UploadOutcome(null, false, "http-$code")
            }
        } catch (t: Throwable) {
            when (classifyUploadFailure(bodyWritten, httpCode, t)) {
                UploadFailure.DELIVERY_UNKNOWN -> {
                    L.w("log upload response timed out after the body was written; delivery unknown, treated as delivered")
                    UploadOutcome(null, true, "", deliveryUnknown = true)
                }
                UploadFailure.DELIVERED -> {
                    L.w("log upload response body timed out after HTTP $httpCode; treated as delivered")
                    UploadOutcome(null, true, "", deliveryUnknown = false)
                }
                UploadFailure.RETRY -> {
                    val phase = uploadPhase(bodyWritten, httpCode)
                    L.w("telegram send: ${t.javaClass.simpleName}: ${t.message}")
                    UploadOutcome(null, false, "${t.javaClass.simpleName}:$phase")
                }
            }
        }
    }

    private fun field(out: OutputStream, boundary: String, name: String, value: String) {
        out.write("--$boundary\r\n".toByteArray())
        out.write("Content-Disposition: form-data; name=\"$name\"\r\n\r\n".toByteArray())
        out.write(value.toByteArray())
        out.write("\r\n".toByteArray())
    }

    private fun filePart(out: OutputStream, boundary: String, name: String, file: File) {
        val contentType = if (file.name.endsWith(".zip", ignoreCase = true)) {
            "application/zip"
        } else {
            "text/plain"
        }
        out.write("--$boundary\r\n".toByteArray())
        out.write(
            "Content-Disposition: form-data; name=\"$name\"; filename=\"${file.name}\"\r\n".toByteArray()
        )
        out.write("Content-Type: $contentType\r\n\r\n".toByteArray())
        file.inputStream().use { it.copyTo(out) }
        out.write("\r\n".toByteArray())
    }
}
