package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R41-B2: [LogDedupe] folds a repeated log line to one entry while leaving every unique message
 * byte-identical. The key strips only the leading epoch, so numbers and class ids stay significant.
 */
class LogDedupeTest {

    @Test
    fun `key strips only the leading 13 digit epoch`() {
        assertEquals(
            "process=com.android.systemui pid=7 hello",
            LogDedupe.key("1796726114399 process=com.android.systemui pid=7 hello")
        )
        // No timestamp: the whole line is the key.
        assertEquals("hello 123", LogDedupe.key("hello 123"))
        // A shorter numeric prefix is not an epoch and must stay.
        assertEquals("123 hello", LogDedupe.key("123 hello"))
    }

    @Test
    fun `collapse keeps the first occurrence in place and appends a suffix on repeats`() {
        val collapsed = LogDedupe.collapse(
            listOf(
                "1000000000001 a",
                "1000000000002 b",
                "1000000000003 a"
            )
        )
        assertEquals(2, collapsed.size)
        assertEquals("1000000000001 a ×2 first=1000000000001 last=1000000000003", collapsed[0])
        assertEquals("1000000000002 b", collapsed[1])
    }

    @Test
    fun `the first occurrence is preserved after many repeats`() {
        val collapsed = LogDedupe.collapse(
            listOf(
                "1000000000001 x",
                "1000000000002 x",
                "1000000000003 x"
            )
        )
        val only = collapsed.single()
        assertTrue(only, only.startsWith("1000000000001 x"))
        assertTrue(only, only.contains("×3 first=1000000000001 last=1000000000003"))
    }

    @Test
    fun `distinct numbers stay distinct`() {
        val collapsed = LogDedupe.collapse(
            listOf(
                "1000000000001 values=157",
                "1000000000002 values=158"
            )
        )
        assertEquals(2, collapsed.size)
    }

    @Test
    fun `a line without an epoch uses zero for its window`() {
        val collapsed = LogDedupe.collapse(listOf("no-epoch", "no-epoch"))
        assertEquals("no-epoch ×2 first=0 last=0", collapsed.single())
    }
}
