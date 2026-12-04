package io.github.kvmy666.duostatusbar.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The manual send must refuse an unconfigured build and an in-cooldown tap before it touches the
 * network. This is pure JVM logic, so the ordering is pinned without Robolectric or BuildConfig.
 */
class TelegramLogPreflightTest {

    private val url = "https://relay.example"
    private val key = "test-key"

    @Test
    fun `a blank url is not configured`() {
        assertEquals(
            "not-configured",
            TelegramLog.preflightReason(relayUrl = "", relayKey = key, lastSentAt = 0L, now = 1_000L)
        )
    }

    @Test
    fun `a blank key is not configured`() {
        assertEquals(
            "not-configured",
            TelegramLog.preflightReason(relayUrl = url, relayKey = "", lastSentAt = 0L, now = 1_000L)
        )
    }

    @Test
    fun `configuration is checked before the cooldown`() {
        val now = 2_000_000L
        // A recent send would be rate-limited, but a missing key wins: the guard order is config first.
        assertEquals(
            "not-configured",
            TelegramLog.preflightReason(relayUrl = "", relayKey = "", lastSentAt = now - 1, now = now)
        )
    }

    @Test
    fun `an in-cooldown send is rate limited before any network call`() {
        val now = 2_000_000L
        assertEquals(
            "rate-limited",
            TelegramLog.preflightReason(url, key, lastSentAt = now, now = now)
        )
        assertEquals(
            "rate-limited",
            TelegramLog.preflightReason(url, key, lastSentAt = now - 1, now = now)
        )
        assertEquals(
            "rate-limited",
            TelegramLog.preflightReason(url, key, lastSentAt = now - 59_999, now = now)
        )
    }

    @Test
    fun `a configured send outside the cooldown proceeds`() {
        val now = 2_000_000L
        assertNull(TelegramLog.preflightReason(url, key, lastSentAt = now - 60_000, now = now))
        assertNull(TelegramLog.preflightReason(url, key, lastSentAt = 0L, now = now))
    }
}
