package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R36b-P2c source pins: the Duo runtime is born from the existing Duo trigger branches without
 * touching the iOS retry wiring.
 *
 * `IosV3BirthWatcher` is gated on [io.github.kvmy666.duostatusbar.hook.v3.IosV3Status.active], so it
 * is inert in Duo mode. The keyguard/shade rows therefore need an explicit, coalesced
 * `requestAttach()` at the Duo branches of the icon-arrival, header-capture, shade-window adoption and
 * shade-settle callbacks. `requestAttach` is already guarded and coalesced, so every call is O(1).
 */
class DuoAttachTriggerWiringTest {

    private val hook: String by lazy { sourceCode("DuoHook.kt") }

    private fun sourceCode(name: String): String {
        val rel = "src/main/java/io/github/kvmy666/duostatusbar/hook/$name"
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("$name not found from ${File(".").absolutePath}")
        // Line comments stripped so a comment can never pass a source pin.
        return file.readText().lineSequence()
            .map { it.substringBefore("//") }
            .joinToString("\n")
    }

    /** The body of [signature] up to the next member, so an assertion cannot match a sibling. */
    private fun body(code: String, signature: String): String {
        val start = code.indexOf(signature)
        assertTrue("$signature not found", start >= 0)
        val rest = code.substring(start + signature.length)
        val end = listOf("\n    /**", "\n    private ", "\n    fun ", "\n    internal ", "\n    val ")
            .map { rest.indexOf(it) }
            .filter { it >= 0 }
            .minOrNull() ?: rest.length
        return rest.substring(0, end)
    }

    @Test
    fun `an icon arrival requests one coalesced Duo attach`() {
        val b = body(hook, "private fun hookStatusIconContainer()")
        assertTrue(
            "the Duo icon branch must request an attach",
            b.contains("duoRuntime?.requestAttach()")
        )
    }

    @Test
    fun `both header capture paths request a coalesced Duo attach`() {
        val b = body(hook, "private fun hookShadeHeader()")
        assertEquals(
            "the constructor and ViewStub paths both request an attach",
            2,
            b.split("duoRuntime?.requestAttach()").size - 1
        )
    }

    @Test
    fun `a new shade window and its settle request a coalesced Duo attach`() {
        assertTrue(
            "adoptShadeWindow requests an attach after the keyguard root is resolved",
            body(hook, "private fun adoptShadeWindow(").contains("duoRuntime?.requestAttach()")
        )
        assertTrue(
            "the shade layout settle requests one attach",
            body(hook, "private fun addShadeLayoutListener(").contains("duoRuntime?.requestAttach()")
        )
    }

    @Test
    fun `the iOS birth retry and STATUS_LAYOUT wiring are still present`() {
        assertTrue(
            "v3Attach must keep its iOS active gate",
            hook.contains("if (!IosV3Status.active || v3AttachRunning) return")
        )
        assertTrue(
            "the shade layout listener is still installed",
            hook.contains("addShadeLayoutListener(view)")
        )
        assertTrue(
            "both header paths still call the iOS v3Attach",
            body(hook, "private fun hookShadeHeader()").split("v3Attach()").size - 1 >= 2
        )
        assertTrue(
            "the shade settle still calls v3Attach",
            body(hook, "private fun addShadeLayoutListener(").contains("v3Attach()")
        )
    }
}
