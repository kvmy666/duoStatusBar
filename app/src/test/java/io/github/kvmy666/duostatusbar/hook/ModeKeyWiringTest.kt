package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R29 production wiring gate: inside `install()`, right after the install claim, the legacy Duo owner is
 * wrapped once and then the IOS factory is registered once. The factory is inert at install (it builds
 * the runtime only inside `create`), and DuoHook never constructs an engine directly. The install body
 * only runs inside SystemUI, so this is a source-level check.
 */
class ModeKeyWiringTest {

    private val register = "ModeKeyController.register(Mode.IOS"

    @Test
    fun `the ios factory is registered exactly once inside install after the install claim`() {
        val code = duoHookCode()
        val installAt = code.indexOf("fun install()")
        val claimAt = code.indexOf("installEntered.compareAndSet")
        val registerAt = code.indexOf(register)
        val beginAt = code.indexOf("Breadcrumb.step(\"install:begin\")")

        assertTrue("install() must exist", installAt >= 0)
        assertTrue("the install claim must exist", claimAt >= 0)
        assertTrue("the IOS factory must be registered", registerAt >= 0)
        assertTrue("the factory must live inside install()", registerAt > installAt)
        assertTrue("the factory must come after the install claim", registerAt > claimAt)
        assertTrue("the factory must be before the first install step", registerAt < beginAt)
        assertEquals("the factory must be registered once", 1, countOccurrences(code, register))
    }

    @Test
    fun `the install site registers one Duo runtime factory before the ios factory`() {
        val code = duoHookCode()
        val claimAt = code.indexOf("installEntered.compareAndSet")
        val registerAt = code.indexOf(register)
        val window = code.substring(claimAt, registerAt)

        assertEquals(
            "the install site registers the Duo runtime factory once",
            1,
            countOccurrences(window, "ModeKeyController.register(Mode.DUO")
        )
        assertTrue(
            "the factory constructs the host runtime",
            window.contains("DuoRuntime(")
        )
        assertTrue(
            "the Duo roots cover home/keyguard/shade/bar",
            window.contains("DuoRoots(")
        )
        assertTrue(
            "P2d adopts the HOME, KEYGUARD, SHADE and QS surfaces",
            window.contains("surfaces = setOf(") &&
                listOf(
                    "IosV3Surface.HOME",
                    "IosV3Surface.KEYGUARD",
                    "IosV3Surface.SHADE",
                    "IosV3Surface.QS"
                ).all { window.contains(it) }
        )
    }

    @Test
    fun `the factory constructs the runtime only on create and never the engine`() {
        val code = duoHookCode()
        assertTrue("the factory must construct the runtime", code.contains("IosV3Runtime("))
        assertFalse("DuoHook must not construct an engine", code.contains("IosV3Engine"))
        val registerAt = code.indexOf(register)
        val factoryWindow = code.substring(registerAt, code.indexOf("Breadcrumb.step(\"install:begin\")"))
        assertTrue(
            "the runtime must be built inside the ModeFactory lambda",
            factoryWindow.contains("ModeFactory { reg ->")
        )
    }

    @Test
    fun `the registration adds no logging and enters no mode at install`() {
        val code = duoHookCode()
        val registerAt = code.indexOf(register)
        val factoryWindow = code.substring(registerAt, code.indexOf("Breadcrumb.step(\"install:begin\")"))
        assertFalse("the factory registration must not log", factoryWindow.contains("L."))
        assertFalse("the factory registration must not enter a mode", factoryWindow.contains(".enter("))
    }

    @Test
    fun `a live duo switch releases the stock row before the ios enter`() {
        // R34/B4: on a live Duo->iOS switch the stock icons must be restored before v3 measures the
        // home host. The enter waits for the next pre-draw (bounded fallback) after stopDuoRuntime.
        val code = duoHookCode()
        assertTrue(
            "the live switch must remember the Duo owner before the teardown",
            code.contains(
                "val wasDuo = duoRuntime?.duo != null || host?.duo != null || " +
                    "ModeKeyController.current() == Mode.DUO"
            )
        )
        assertTrue(
            "the deferred start must wait for a pre-draw",
            code.contains("ViewTreeObserver.OnPreDrawListener")
        )
        assertTrue(
            "the deferred start must have a bounded fallback",
            code.contains("DEFERRED_IOS_START_MS")
        )
        val applyAt = code.indexOf("private val settingsApply = Runnable")
        assertTrue("settingsApply must exist", applyAt >= 0)
        val apply = code.substring(applyAt, code.indexOf("private fun scheduleGateRetry", applyAt))
        val wasDuoAt = apply.indexOf("val wasDuo")
        val stopAt = apply.indexOf("stopDuoRuntime()", wasDuoAt)
        val deferAt = apply.indexOf("scheduleDeferredIosStart", stopAt)
        assertTrue("the live branch must stop the Duo runtime", stopAt >= 0)
        assertTrue("the live branch must defer the iOS enter", deferAt >= 0)
        assertTrue(
            "the stock row must be restored before the deferred enter is scheduled",
            stopAt < deferAt
        )
    }

    @Test
    fun `a boot or off start stays synchronous`() {
        // R34/B4: only the live Duo->iOS switch defers. Boot/retry has no prior Duo owner and must
        // still enter IOS in the same enable() pass.
        val code = duoHookCode()
        val enableAt = code.indexOf("private fun enable(")
        assertTrue("enable() must exist", enableAt >= 0)
        val enable = code.substring(enableAt, code.indexOf("private fun ", enableAt + 10))
        assertTrue(
            "boot must enter IOS synchronously",
            enable.contains("ModeKeyController.enter(Mode.IOS)")
        )
        assertFalse(
            "boot must not use the live-switch deferred start",
            enable.contains("scheduleDeferredIosStart(")
        )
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
