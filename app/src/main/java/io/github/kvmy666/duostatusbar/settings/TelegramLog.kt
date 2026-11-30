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
 * Preferred route: a Cloudflare Worker relay ([BuildConfig.TELEGRAM_RELAY_URL]) holds the Telegram bot
 * token as a server secret, so the APK carries nothing secret; the app POSTs the report there and the
 * relay forwards it to the developer's chat. Fallback route: a directory bot token compiled from `.env`
 * ([BuildConfig.TELEGRAM_BOT_TOKEN]), used only for local/private builds. With neither configured the
 * caller falls back to the system share sheet.
 *
 * Everything is best-effort: no config, no network, or a rejection returns a non-SENT result. Never throws.
 */
internal object TelegramLog {

    /** What happened when a send was attempted. */
    enum class Result { SENT, RATE_LIMITED, FAILED }

    data class SendResult(val result: Result, val ticket: String? = null)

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

    private const val API = "https://api.telegram.org"

    /**
     * Hidden cooldown between successful sends. Repeated taps (or a stuck finger) cannot spam the bot,
     * and it survives an app restart because the last-sent time is persisted.
     */
    internal const val COOLDOWN_MS = 60_000L

    /** Whether a relay URL or a bot token was compiled in. False means the share sheet is used. */
    fun configured(): Boolean =
        BuildConfig.TELEGRAM_RELAY_URL.isNotBlank() || BuildConfig.TELEGRAM_BOT_TOKEN.isNotBlank()

    /**
     * True while [now] is inside the cooldown that started at [lastSentAt]. Pure, so the "the button
     * cannot spam" rule is pinned by a unit test rather than only exercised on a phone.
     */
    internal fun withinCooldown(lastSentAt: Long, now: Long): Boolean =
        (now - lastSentAt) in 0 until COOLDOWN_MS

    /** Uploads [file] and returns the sequential ticket assigned by the relay (if any). */
    fun sendWithTicket(context: Context, file: File, caption: String): SendResult {
        val relay = BuildConfig.TELEGRAM_RELAY_URL
        val token = BuildConfig.TELEGRAM_BOT_TOKEN
        val relayKey = BuildConfig.TELEGRAM_RELAY_KEY
        if (relay.isBlank() && token.isBlank()) return SendResult(Result.FAILED)

        val now = System.currentTimeMillis()
        if (withinCooldown(DuoPrefs.logSentAt(context), now)) {
            L.i("telegram: rate limited")
            return SendResult(Result.RATE_LIMITED)
        }

        val body = if (relay.isNotBlank() && relayKey.isNotBlank()) {
            // Preferred: the Worker holds the token, the app holds nothing secret. The Worker also
            // enforces its own per-IP cooldown, which a modified app cannot bypass. The relay is
            // secured: it rejects requests without a matching X-Duo-Key, so the key must be present.
            postMultipart(
                relay,
                file,
                caption,
                extraFields = emptyMap(),
                headers = mapOf("X-Duo-Key" to relayKey)
            )
        } else if (token.isNotBlank()) {
            val chatId = BuildConfig.TELEGRAM_CHAT_ID.ifBlank {
                discoverChatId(token) ?: return SendResult(Result.FAILED)
            }
            postMultipart(
                "$API/bot$token/sendDocument",
                file,
                caption,
                extraFields = mapOf("chat_id" to chatId)
            )
        } else {
            // Relay URL is configured but no key is baked in: do not send an unauthenticated
            // request. This is a configuration error, not a network failure.
            L.w("telegram: relay key missing; not sending unauthenticated request")
            null
        }
        if (body == null) return SendResult(Result.FAILED)
        DuoPrefs.writeLogSentAt(context, now)
        val ticket = try {
            JSONObject(body).optString("ticket").takeIf { it.isNotBlank() }
        } catch (t: Throwable) {
            null
        }
        return SendResult(Result.SENT, ticket)
    }

    /** Uploads [file] to the developer's chat, honouring the hidden client-side cooldown. */
    fun send(context: Context, file: File, caption: String): Result =
        sendWithTicket(context, file, caption).result

    /**
     * The automatic reporter's send path: relay only, never the direct bot-token route, and no manual
     * cooldown (the pulse owns its own daily cap). Returns a stable reason so a failure becomes a
     * `reporter_failure` fingerprint that the next pulse retries.
     */
    fun sendRelayOnly(file: File, caption: String): RelaySendResult {
        val relay = BuildConfig.TELEGRAM_RELAY_URL
        val relayKey = BuildConfig.TELEGRAM_RELAY_KEY
        if (relay.isBlank() || relayKey.isBlank()) return RelaySendResult(false, "not-configured")
        val outcome = postMultipartOutcome(
            relay,
            file,
            caption,
            extraFields = emptyMap(),
            headers = mapOf("X-Duo-Key" to relayKey)
        )
        return relayResult(outcome)
    }

    /** The chat id of the most recent message sent to the bot, or null. See the class note. */
    private fun discoverChatId(token: String): String? = try {
        val result = JSONObject(httpGet("$API/bot$token/getUpdates")).optJSONArray("result")
        var id: String? = null
        if (result != null) {
            for (i in 0 until result.length()) {
                val chat = result.getJSONObject(i).optJSONObject("message")?.optJSONObject("chat")
                if (chat != null && chat.has("id")) id = chat.getLong("id").toString()
            }
        }
        id
    } catch (t: Throwable) {
        L.w("telegram getUpdates: ${t.javaClass.simpleName}: ${t.message}")
        null
    }

    /**
     * POSTs the log as `multipart/form-data`. [extraFields] are added as form fields (the direct bot path
     * sends `chat_id`; the relay needs none). Returns whether the endpoint accepted it.
     *
     * Only [sendRelayOnly] maps delivery-unknown and 2xx-response-body-timeout outcomes to delivered;
     * the manual path needs a body/ticket, so it returns FAILED for those outcomes.
     */
    private fun postMultipart(
        url: String,
        file: File,
        caption: String,
        extraFields: Map<String, String>,
        headers: Map<String, String> = emptyMap()
    ): String? = postMultipartOutcome(url, file, caption, extraFields, headers).body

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

    private fun httpGet(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 15_000
        }
        return conn.inputStream.bufferedReader().use { it.readText() }
    }
}
