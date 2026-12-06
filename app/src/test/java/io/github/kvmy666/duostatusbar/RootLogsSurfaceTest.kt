package io.github.kvmy666.duostatusbar

import io.github.kvmy666.duostatusbar.diagnostics.ReportCompleteness
import io.github.kvmy666.duostatusbar.diagnostics.SectionState
import io.github.kvmy666.duostatusbar.diagnostics.SurfaceCapture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** R37: the surface sections and the framework logcat section of the root/Shizuku capture. */
class RootLogsSurfaceTest {

    @Test
    fun `a failed route makes both surface sections unreadable with the failure`() {
        val reason = "root log collection failed: root shell (/system/bin/su) timed out after 25s"
        val out = RootLogs.surfaceSections(null, "", reason)
        assertEquals(listOf(SurfaceCapture.VIEW_TITLE, SurfaceCapture.WINDOWS_TITLE), out.map { it.title })
        out.forEach {
            assertEquals(SectionState.UNREADABLE, it.state)
            assertEquals(reason, it.reason)
        }
    }

    @Test
    fun `no route makes both surface sections skipped with the route reason`() {
        val out = RootLogs.surfaceSections(null, "no root: not granted; Shizuku: not running", null)
        out.forEach {
            assertEquals(SectionState.SKIPPED, it.state)
            assertTrue(it.reason.contains("Shizuku: not running"))
        }
        val bare = RootLogs.surfaceSections(null, "", null)
        bare.forEach { assertTrue("a skip always has a reason", it.reason.isNotBlank()) }
    }

    @Test
    fun `a surface call that timed out is unreadable, never empty`() {
        val out = RootLogs.surfaceSections("(shizuku timed out after 20s)", "", null)
        out.forEach {
            assertEquals(SectionState.UNREADABLE, it.state)
            assertTrue(it.reason.contains("timed out"))
        }
    }

    @Test
    fun `the framework logcat section is in the script and in every capture`() {
        val script = RootLogs.rootScript()
        assertTrue(script.contains("=== ${RootLogs.FRAMEWORK_LOGCAT_TITLE} ==="))
        assertTrue("the section must be bounded", script.contains("tail -n 600"))
        assertTrue(script.contains("duoTaggedLines="))
        val titles = RootLogs.privilegedSections("", "no root", null).map { it.title }
        assertTrue(RootLogs.FRAMEWORK_LOGCAT_TITLE in titles)
    }

    @Test
    fun `a module line that says timed out does not make a log section unreadable`() {
        val evidence = """
            === logcat (DuoSB) ===
            12-06 07:38:55.315  8498  8498 I DuoSB   : process=com.android.systemui pid=8498 attach ok
            12-06 07:38:55.400  8498  8498 I DuoSB   : provider read timed out; retrying
            === ${RootLogs.FRAMEWORK_LOGCAT_TITLE} ===
            duoTaggedLines=0
            12-06 07:38:55.315  8498  8498 I LSPosedFramework: (com.android.systemui) DuoSB | FileNotFoundException: rom-profiles.json (No such file or directory)
        """.trimIndent()
        val sections = RootLogs.privilegedSections(evidence, "", null)
        val logcat = sections.first { it.title == "logcat (DuoSB)" }
        assertEquals(SectionState.PRESENT, logcat.state)
        val framework = sections.first { it.title == RootLogs.FRAMEWORK_LOGCAT_TITLE }
        assertEquals(SectionState.PRESENT, framework.state)
        assertTrue(framework.text.contains("LSPosedFramework"))
    }

    @Test
    fun `a denied logcat is still unreadable`() {
        val verdict = RootLogs.logVerdictFor("logcat: permission denied\nnothing else")
        assertEquals(SectionState.UNREADABLE, verdict.state)
        assertTrue(verdict.reason.contains("permission denied"))
        assertEquals(SectionState.EMPTY, RootLogs.logVerdictFor("").state)
        assertEquals(SectionState.PRESENT, RootLogs.logVerdictFor("duoTaggedLines=3").state)
    }

    @Test
    fun `the completeness header lists both surface sections`() {
        assertTrue(SurfaceCapture.VIEW_TITLE in ReportCompleteness.REQUIRED)
        assertTrue(SurfaceCapture.WINDOWS_TITLE in ReportCompleteness.REQUIRED)
        val absent = ReportCompleteness.build(
            status = "",
            history = emptyList(),
            dump = "",
            moduleLoad = "never",
            capture = null,
            captureText = ""
        ).associateBy { it.name }
        assertTrue(absent.getValue(SurfaceCapture.VIEW_TITLE).reason.isNotBlank())
    }
}
