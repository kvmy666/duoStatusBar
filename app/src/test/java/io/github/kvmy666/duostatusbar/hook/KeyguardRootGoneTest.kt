package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * C6: a keyguard root resolved from a GONE strip is a dead leftover (Android 17 AOSP keeps a GONE
 * `system_icons`, and the measured keyguard bar pairs it with a 0x0 stub). Attaching there hides the
 * icons with nothing drawn, so both the id path and the structural `findBar` fallback must reject a
 * GONE result. The method is private and needs a live [DuoHook] instance, so this pins the guard in
 * the source instead of constructing the whole hook.
 */
class KeyguardRootGoneTest {

    @Test
    fun `resolveKeyguardRoot rejects a GONE id match and a GONE structural fallback`() {
        val code = hookSource()
        val start = code.indexOf("private fun resolveKeyguardRoot(")
        assertTrue("resolveKeyguardRoot not found in DuoHook.kt", start >= 0)
        val nextDoc = code.indexOf("\n    /**", start + 1)
        val body = code.substring(start, if (nextDoc < 0) code.length else nextDoc)

        assertEquals(
            "both the id path and the findBar fallback must carry the GONE check",
            2,
            body.split("it.visibility != View.GONE").size - 1
        )
        assertTrue("the id match must use takeIf on GONE", body.contains("found?.takeIf {"))
        assertTrue("the structural fallback must keep the GONE check", body.contains("findBar(shade)"))
    }

    private fun hookSource(): String {
        val rel = "src/main/java/io/github/kvmy666/duostatusbar/hook/DuoHook.kt"
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("DuoHook.kt not found from ${File(".").absolutePath}")
        return file.readText()
    }
}
