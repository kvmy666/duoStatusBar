package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * L2: each Duo element must read the colour of the bar it lives in.
 *
 * Report 20261130-122727 measured the main `system_icons` bar black and the keyguard
 * `system_icons_container` bar white in the same process, with two Duo elements. One `DuoVisual`
 * built from an ownerless colour painted both the same; the monitor must pass each element's own view
 * to [BarTint.fgColor] and let [DuoIconHost.render] re-tint per element.
 *
 * A source-level check: constructing [DuoStateMonitor] needs the full SystemUI-sized [DuoIconHost],
 * so the body only runs inside System UI.
 */
class DuoStateMonitorTintTest {

    @Test
    fun `the monitor resolves the colour from the element's own bar surface`() {
        val code = monitorCode()
        assertTrue(
            "the owner must reach the per-surface resolver",
            code.contains("BarTint.fgColor(context, owner)")
        )
        assertFalse(
            "the ownerless call must be gone (report 20261130-122727)",
            Regex("""BarTint\.fgColor\(context\)""").containsMatchIn(code)
        )
    }

    @Test
    fun `the base visual uses the main element's surface probe`() {
        val code = monitorCode()
        assertTrue(
            "the base visual must be built from the main element's surface root",
            code.contains("host.tintProbeFor(it)")
        )
        assertTrue(
            "the base visual must fall back to the main element's own view",
            code.contains("host.duo?.let { host.tintProbeFor(it) } ?: host.duo?.ui")
        )
    }

    @Test
    fun `render supplies a per-element colour provider`() {
        val code = monitorCode()
        assertTrue(
            "every element must be tinted from its own surface root (report 20261130-122727)",
            Regex(
                """host\.render\(visual\)\s*\{\s*element\s*->\s*fgColor\(host\.tintProbeFor\(element\)\s*\?:\s*element\.ui\)\s*\}"""
            ).containsMatchIn(code)
        )
    }

    @Test
    fun `the manual black and white setting still wins`() {
        val code = monitorCode()
        assertTrue(
            "a manual black choice must still map to BarTint.BLACK",
            code.contains("\"black\" -> BarTint.BLACK")
        )
        assertTrue(
            "a manual white choice must still map to BarTint.WHITE",
            code.contains("\"white\" -> BarTint.WHITE")
        )
    }

    /** Reads DuoStateMonitor.kt with line comments stripped, so a comment naming an old call cannot pass. */
    private fun monitorCode(): String {
        val rel = "src/main/java/io/github/kvmy666/duostatusbar/hook/DuoStateMonitor.kt"
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("DuoStateMonitor.kt not found from ${File(".").absolutePath}")
        return file.readText().lineSequence()
            .map { it.substringBefore("//") }
            .joinToString("\n")
    }
}
