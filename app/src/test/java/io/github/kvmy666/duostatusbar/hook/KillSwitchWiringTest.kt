package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R36b-P1 safety exception: `duo_statusbar_stage 0` is the developer kill switch and must tear a live
 * Duo/iOS runtime down immediately, even though an app mode change waits for a SystemUI restart
 * (settings/DuoPrefs.kt:27-29). These source-level pins protect that single immediate transition.
 */
class KillSwitchWiringTest {

    private val condition = "snap.source == SettingsSource.ADB_OVERRIDE"
    private val off = "snap.override == DuoGuard.OFF"
    private val force = "modeFreeze.force(BarOwner.NONE)"
    private val pendingReturn = "if (modePending != null && modeFreeze.current() == BarOwner.NONE)"

    @Test
    fun `settingsApply kills a live runtime on override zero before the pending path`() {
        val apply = settingsApplyBlock()
        val conditionAt = apply.indexOf(condition)
        val pendingAt = apply.indexOf(pendingReturn)
        assertTrue("the override-0 kill branch must exist", conditionAt >= 0)
        assertTrue("the kill branch must come before the pending return", conditionAt < pendingAt)

        val returnAt = apply.indexOf("return@guard", conditionAt)
        assertTrue("the kill branch must return early", returnAt > conditionAt)
        val kill = apply.substring(conditionAt, returnAt)
        assertTrue("the kill branch must pin override 0:\n$kill", kill.contains(off))
        assertTrue("the kill branch must force the frozen owner:\n$kill", kill.contains(force))
        assertTrue("the kill branch must stop a live iOS owner:\n$kill", kill.contains("leaveV3()"))
        assertTrue("the kill branch must tear Duo down:\n$kill", kill.contains("stopDuoRuntime()"))

        // The general v3 handling must only see a non-override read.
        val v3At = apply.indexOf("val v3Wanted = next.iosRuntime", conditionAt)
        assertTrue("the general v3 branch must follow the kill return", v3At > returnAt)
    }

    @Test
    fun `frozenFeatures forces override zero before the mode freeze decision`() {
        val block = functionBlock("private fun frozenFeatures")
        val conditionAt = block.indexOf(condition)
        val offAt = block.indexOf(off)
        val forceAt = block.indexOf(force)
        val decideAt = block.indexOf("modeFreeze.decide(")
        assertTrue("the override-0 branch must exist in frozenFeatures:\n$block", conditionAt >= 0)
        assertTrue("the branch must check override 0", offAt > conditionAt)
        assertTrue("the branch must force NONE", forceAt > offAt)
        assertTrue("the force must come before the freeze decision", decideAt > forceAt)
    }

    private fun settingsApplyBlock(): String {
        val code = hookSource()
        val start = code.indexOf("private val settingsApply = Runnable")
        assertTrue("settingsApply must exist", start >= 0)
        val end = code.indexOf("\n    private fun scheduleSettingsReread", start)
        assertTrue("settingsApply end must exist", end > start)
        return code.substring(start, end)
    }

    private fun functionBlock(signature: String): String {
        val code = hookSource()
        val start = code.indexOf(signature)
        assertTrue("$signature must exist", start >= 0)
        val end = code.indexOf("\n    private fun ", start + signature.length)
        return code.substring(start, if (end > start) end else code.length)
    }

    private fun hookSource(): String {
        val rel = "src/main/java/io/github/kvmy666/duostatusbar/hook/DuoHook.kt"
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("DuoHook.kt not found from ${File(".").absolutePath}")
        return file.readText()
    }
}
