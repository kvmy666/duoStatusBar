package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R33 merge review: wiring regressions around the v3 guard refusal and the flashlight callback.
 *
 * A refused iOS request commits a `stopped()` feature set. When a Duo owner is still live from the
 * previous apply, only `stopDuoRuntime()` tears down the host/monitor/registrations; `leaveV3()`
 * cannot, because the mode key reports DUO at that point. The refusal path needs the real singleton,
 * so these assert the source wiring rather than instantiating it.
 */
class IosV3GuardRefusalWiringTest {

    @Test
    fun `live guard refusal stops a live Duo owner before the stopped commit`() {
        val block = refusalBlock("settings-ios-v3-guard", "the live guard refusal")
        assertStopsDuoBeforeStoppedCommit(block)
    }

    @Test
    fun `boot guard refusal stops a live Duo owner before the stopped commit`() {
        val block = refusalBlock("boot-ios-v3-guard", "the boot guard refusal")
        assertStopsDuoBeforeStoppedCommit(block)
    }

    @Test
    fun `flashlight dispatch is marshalled to the main thread`() {
        val code = hookSource()
        val start = code.indexOf("private fun hookFlashlight()")
        assertTrue("hookFlashlight must exist", start >= 0)
        val block = code.substring(start, nextFunction(code, start))
        assertTrue(
            "the flashlight callback must run runtime state changes through onMain:\n$block",
            block.contains("onMain { duoRuntime?.onFlashlightChanged(state) }")
        )
    }

    private fun refusalBlock(marker: String, what: String): String {
        val code = hookSource()
        val start = code.indexOf("logOnce.once(\"$marker\")")
        assertTrue("$what marker must exist", start >= 0)
        val end = code.indexOf("return@guard", start)
        assertTrue("$what must return after the refusal", end > start)
        return code.substring(start, end)
    }

    private fun assertStopsDuoBeforeStoppedCommit(block: String) {
        val stop = block.indexOf("stopDuoRuntime(")
        val commit = block.indexOf("commitFeatures(")
        assertTrue("refusal must tear down the live Duo owner:\n$block", stop >= 0)
        assertTrue("refusal must commit the stopped feature set:\n$block", commit >= 0)
        assertTrue("stopDuoRuntime must run before the stopped() commit:\n$block", stop < commit)
        val leave = block.indexOf("leaveV3()")
        if (leave >= 0) {
            assertTrue("leaveV3 must run before the Duo teardown:\n$block", leave < stop)
        }
        assertTrue(
            "the stopped set must be resolved before the commit:\n$block",
            block.substring(0, commit).contains(".stopped()")
        )
        val stopLine = lineAt(block, stop)
        val commitLine = lineAt(block, commit)
        assertTrue(
            "stopDuoRuntime must receive the stopped set: $stopLine",
            stopLine.contains("refused") || stopLine.contains("stopped()")
        )
        assertTrue(
            "commitFeatures must receive the stopped set: $commitLine",
            commitLine.contains("refused") || commitLine.contains("stopped()")
        )
    }

    private fun lineAt(text: String, index: Int): String {
        val end = text.indexOf('\n', index)
        return text.substring(index, if (end >= 0) end else text.length)
    }

    private fun nextFunction(code: String, from: Int): Int {
        val next = code.indexOf("\n    private fun ", from + 1)
        return if (next >= 0) next else code.length
    }

    private fun hookSource(): String {
        val rel = "src/main/java/io/github/kvmy666/duostatusbar/hook/DuoHook.kt"
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("DuoHook.kt not found from ${File(".").absolutePath}")
        return file.readText()
    }
}
