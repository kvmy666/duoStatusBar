package io.github.kvmy666.duostatusbar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * R37-A1: [L.stack] is the bounded, once-per-fact exception writer a report greps for the frames of an
 * exception the module caught itself.
 */
class LStackTest {

    @Before
    fun setUp() {
        L.clearRecentForTest()
        L.clearStackForTest()
    }

    private fun frameLines(): List<String> =
        L.recentText().lines().filter { it.contains("  at ") }

    @Test
    fun `stack writes the summary and a bounded set of frames`() {
        L.stack("where", RuntimeException("boom"))
        val text = L.recentText()
        assertTrue(text, text.contains("where FAILED(stack) -> java.lang.RuntimeException: boom"))
        val frames = frameLines()
        assertTrue("at least one frame: $text", frames.size >= 1)
        assertTrue("at most eight frames: ${frames.size}", frames.size <= 8)
        val summary = text.lines().count { it.contains("FAILED(stack)") }
        assertEquals(1, summary)
    }

    @Test
    fun `the same where and class is written once`() {
        L.stack("where", RuntimeException("one"))
        L.stack("where", RuntimeException("two"))
        val text = L.recentText()
        assertEquals("only one summary total", 1, text.lines().count { it.contains("FAILED(stack)") })
        assertTrue(text.contains("where FAILED(stack) -> java.lang.RuntimeException: one"))
    }

    @Test
    fun `clearStackForTest allows the same fact to be written again`() {
        L.stack("where", RuntimeException("one"))
        assertEquals(1, L.recentText().lines().count { it.contains("FAILED(stack)") })
        L.clearStackForTest()
        L.stack("where", RuntimeException("two"))
        assertEquals(2, L.recentText().lines().count { it.contains("FAILED(stack)") })
    }

    @Test
    fun `guardStack catches and logs without throwing`() {
        L.guardStack("guard") {
            throw IllegalStateException("boom")
        }
        val text = L.recentText()
        assertTrue(text, text.contains("guard FAILED(stack) -> java.lang.IllegalStateException: boom"))
        assertTrue("the stack carries frames: $text", frameLines().isNotEmpty())
    }
}
