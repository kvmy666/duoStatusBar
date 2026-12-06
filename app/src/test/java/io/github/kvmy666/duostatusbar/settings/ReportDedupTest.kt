package io.github.kvmy666.duostatusbar.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R37: a dedup key is the first 16 hex characters of SHA-256 over stable inputs. It must be stable
 * across calls, independent of fingerprint order, and carry no model or problem text.
 */
class ReportDedupTest {

    private val hex = Regex("[0-9a-f]{16}")

    @Test
    fun `automatic keys are stable and order independent`() {
        val one = ReportDedup.automatic(
            versionName = "2.2.0",
            model = "SM-G991B",
            fingerprints = listOf("b|1|2|3", "a|1|2|3"),
            baselineVersion = 154
        )
        val two = ReportDedup.automatic(
            versionName = "2.2.0",
            model = "SM-G991B",
            fingerprints = listOf("a|1|2|3", "b|1|2|3"),
            baselineVersion = 154
        )
        assertEquals(one, two)
        assertTrue("automatic key must be 16 lowercase hex: $one", hex.matches(one))
        assertFalse("the model must not appear in the key", one.contains("SM-G991B"))
    }

    @Test
    fun `a different baseline version changes the automatic key`() {
        val one = ReportDedup.automatic("2.2.0", "SM-G991B", listOf("a|1|2|3"), 154)
        val two = ReportDedup.automatic("2.2.0", "SM-G991B", listOf("a|1|2|3"), 155)
        assertNotEquals(one, two)
    }

    @Test
    fun `manual keys are 16 hex and never carry the problem text`() {
        val key = ReportDedup.manual(
            versionName = "2.2.0",
            model = "SM-G991B",
            category = "Bug",
            problemText = "the ring does not draw"
        )
        assertTrue("manual key must be 16 lowercase hex: $key", hex.matches(key))
        assertFalse("the model must not appear in the key", key.contains("SM-G991B"))
        assertFalse("the problem text must not appear in the key", key.contains("ring"))
        assertEquals(
            "the trimmed problem text is the stable input",
            key,
            ReportDedup.manual("2.2.0", "SM-G991B", "Bug", "  the ring does not draw  ")
        )
        assertNotEquals(
            key,
            ReportDedup.manual("2.2.0", "SM-G991B", "Bug", "the ring is shifted")
        )
    }
}
