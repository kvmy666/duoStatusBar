package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R29 lane 1 wiring gate: the master key is registered exactly once, at the top of `install()` right
 * after the install claim, and is never referenced anywhere else in DuoHook. The install body only runs
 * inside SystemUI, so this is a source-level check.
 */
class ModeKeyWiringTest {

    private val call = "ModeKeyController.attachLegacyDuo("

    @Test
    fun `mode key is referenced exactly once in DuoHook`() {
        assertEquals(1, countOccurrences(duoHookCode(), "ModeKey"))
    }

    @Test
    fun `the key is registered at the top of install after the install claim`() {
        val code = duoHookCode()
        val installAt = code.indexOf("fun install()")
        val claimAt = code.indexOf("installEntered.compareAndSet")
        val keyAt = code.indexOf(call)
        val beginAt = code.indexOf("Breadcrumb.step(\"install:begin\")")

        assertTrue("install() must exist", installAt >= 0)
        assertTrue("the install claim must exist", claimAt >= 0)
        assertTrue("the legacy Duo stop must be registered", keyAt >= 0)
        assertTrue("the key must live inside install()", keyAt > installAt)
        assertTrue("the key must come after the install claim", keyAt > claimAt)
        assertTrue("the key must be before the first install step", keyAt < beginAt)
        assertEquals("the registration must be this exact line", 1, countOccurrences(code, call))
    }

    @Test
    fun `the legacy duo wrap supplies the stop and the proof`() {
        val code = duoHookCode()
        assertTrue(
            "the stop must cache the stopped feature set",
            code.contains("stop = { stopDuoRuntime(features.stopped()) }")
        )
        assertTrue(
            "the proof must confirm host, monitor and the Duo feature are gone",
            code.contains("proof = { host == null && monitor == null && !features.duoRuntime }")
        )
    }

    @Test
    fun `the registration adds no logging and starts nothing`() {
        val code = duoHookCode()
        val line = code.lineSequence().first { it.contains("ModeKeyController.attachLegacyDuo") }
        assertTrue("the registration must not log", !line.contains("L."))
        assertTrue("the registration must not enter a mode", !line.contains(".enter("))
    }

    private fun countOccurrences(text: String, needle: String): Int {
        var count = 0
        var index = text.indexOf(needle)
        while (index >= 0) {
            count++
            index = text.indexOf(needle, index + needle.length)
        }
        return count
    }

    private fun duoHookCode(): String {
        val rel = "src/main/java/io/github/kvmy666/duostatusbar/hook/DuoHook.kt"
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("DuoHook.kt not found from ${File(".").absolutePath}")
        return file.readText()
    }
}
