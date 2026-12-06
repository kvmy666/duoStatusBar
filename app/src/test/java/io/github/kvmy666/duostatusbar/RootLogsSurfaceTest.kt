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
    fun `the anr script names the dropbox and data anr sources and is bounded`() {
        val script = RootLogs.anrScript()
        assertTrue(script.contains("=== anr records ==="))
        assertTrue(script.contains("dumpsys dropbox --print system_app_anr"))
        assertTrue(script.contains("grep -a -i -B8 -A10 'com.android.systemui'"))
        assertTrue("the dropbox tail must be bounded", script.contains("tail -n 120"))
        assertTrue(script.contains("/data/anr/anr_*"))
        assertTrue("the file scan must be bounded", script.contains("timeout 2"))
    }

    @Test
    fun `an anr fixture is present`() {
        val output = """
            === anr records ===
            -- dropbox system_app_anr --
            2026-12-06 10:00:00 system_app_anr (com.android.systemui)
            -- /data/anr newest --
            file=/data/anr/anr_2026-12-06
            Cmd line: com.android.systemui
        """.trimIndent()
        val sections = RootLogs.anrSections(output, "", null)
        assertEquals(listOf("anr records"), sections.map { it.title })
        assertEquals(SectionState.PRESENT, sections.single().state)
        assertTrue(sections.single().text.contains("Cmd line: com.android.systemui"))
    }

    @Test
    fun `an anr read with no route is skipped with the route reason`() {
        val sections = RootLogs.anrSections(null, "no root: not granted; Shizuku: not running", null)
        assertEquals(SectionState.SKIPPED, sections.single().state)
        assertTrue(sections.single().reason.contains("Shizuku: not running"))
    }

    @Test
    fun `a failed anr read is unreadable with the reason`() {
        val sections = RootLogs.anrSections(null, "", "no root: denied")
        assertEquals(SectionState.UNREADABLE, sections.single().state)
        assertEquals("no root: denied", sections.single().reason)
        val failedOutput = RootLogs.anrSections("root log collection failed: timed out", "", null)
        assertEquals(SectionState.UNREADABLE, failedOutput.single().state)
    }

    @Test
    fun `the completeness header lists the anr section`() {
        assertTrue("anr records" in ReportCompleteness.REQUIRED)
        val absent = ReportCompleteness.build(
            status = "",
            history = emptyList(),
            dump = "",
            moduleLoad = "never",
            capture = null,
            captureText = ""
        ).first { it.name == "anr records" }
        assertTrue(absent.reason.isNotBlank())
    }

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
