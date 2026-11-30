package io.github.kvmy666.duostatusbar.hook

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * B3: the structured Rive bind failure. A HyperOS/Vector report must name the reason code and the
 * surface/device facts, not just "Rive did not bind".
 */
class RiveBindReportTest {

    @Before
    fun setUp() {
        RiveBindReport.resetForTest()
    }

    @After
    fun tearDown() {
        RiveBindReport.resetForTest()
    }

    @Test
    fun `the last failure is kept as reason and detail`() {
        assertNull(RiveBindReport.last())

        RiveBindReport.record("runtime", "RiveInit.ensure=false")
        assertEquals(RiveBindFailure("runtime", "RiveInit.ensure=false"), RiveBindReport.last())

        RiveBindReport.record("poll", "no view model instance after 25 polls")
        assertEquals("poll", RiveBindReport.last()?.reason)
        assertEquals("no view model instance after 25 polls", RiveBindReport.last()?.detail)
        assertEquals("poll", RiveBindReport.reason())
    }

    @Test
    fun `recordIfAbsent keeps the first reason`() {
        RiveBindReport.recordIfAbsent("asset", "raw unreadable")
        RiveBindReport.recordIfAbsent("bind", "element not bound")
        assertEquals("asset", RiveBindReport.reason())
    }

    @Test
    fun `the diag line is one line with reason and a tokenised detail`() {
        val line = riveBindDiagLine(
            RiveBindFailure("poll", "no view model\ninstance after 25 polls")
        )
        assertEquals(
            "rive bind: reason=poll detail=no_view_model_instance_after_25_polls",
            line
        )
    }

    @Test
    fun `a successful bind clears an older failure`() {
        RiveBindReport.record("poll", "no view model instance")
        assertEquals("poll", RiveBindReport.reason())

        RiveBindReport.clear()
        assertNull(RiveBindReport.last())

        RiveBindReport.record("render", "new failure")
        assertEquals("render", RiveBindReport.reason())
    }

    @Test
    fun `the one-shot log line carries every measured fact`() {
        val line = riveFailureLogLine(
            RiveBindFailure("runtime", "RiveInit.ensure=false"),
            polls = 0,
            attached = true,
            hardware = true,
            width = 49,
            height = 61,
            fallbackRenderer = "Canvas",
            selinux = "enforcing",
            stage = 2
        )
        assertEquals(
            "rive bind failed: reason=runtime detail=RiveInit.ensure=false polls=0 " +
                "attached=true hardware=true size=49x61 fallbackRenderer=Canvas " +
                "selinux=enforcing stage=2",
            line
        )
    }

    @Test
    fun `a missing detail still renders a readable token`() {
        assertEquals(
            "rive bind: reason=render detail=none",
            riveBindDiagLine(RiveBindFailure("render", "  "))
        )
    }

    @Test
    fun `a recorded failure survives beginAttempt and is still the last`() {
        // A main-bar failure must not be erased when the keyguard bar starts its own Rive attempt;
        // the fallback report still names the real reason.
        RiveBindReport.record("box", "box 0x0 shown=true")
        assertEquals("box", RiveBindReport.reason())

        RiveBindReport.beginAttempt()
        assertEquals("box", RiveBindReport.last()?.reason)
        assertEquals("box 0x0 shown=true", RiveBindReport.last()?.detail)

        RiveBindReport.record("poll", "no view model instance after 25 polls")
        assertEquals("poll", RiveBindReport.last()?.reason)
        assertEquals("no view model instance after 25 polls", RiveBindReport.last()?.detail)
    }

    @Test
    fun `a new failure after beginAttempt is visible`() {
        RiveBindReport.record("poll", "old failure")
        RiveBindReport.beginAttempt()

        RiveBindReport.record("start", "IllegalStateException: addView failed")
        assertEquals("start", RiveBindReport.reason())
        assertEquals("IllegalStateException: addView failed", RiveBindReport.last()?.detail)
    }

    @Test
    fun `recordIfAbsent after begin keeps the real reason`() {
        RiveBindReport.record("poll", "old failure")
        RiveBindReport.beginAttempt()

        RiveBindReport.recordIfAbsent("box", "box 49x61 shown=true")
        assertEquals("poll", RiveBindReport.reason())
        assertEquals("old failure", RiveBindReport.last()?.detail)
    }

    @Test
    fun `clear and invalidate both drop the current failure`() {
        RiveBindReport.beginAttempt()
        RiveBindReport.record("render", "one")
        RiveBindReport.clear()
        assertNull(RiveBindReport.last())

        RiveBindReport.record("render", "two")
        RiveBindReport.invalidate()
        assertNull(RiveBindReport.last())
    }

    @Test
    fun `stage gating hides a carried failure below Rive and keeps it at stage 2`() {
        RiveBindReport.beginAttempt()
        RiveBindReport.record("box", "box 0x0 shown=true")
        RiveBindReport.beginAttempt() // a second bar's attempt carries the failure into its generation

        assertNull("stage 0 is not a Rive runtime", RiveBindReport.lastForStage(0))
        assertNull(RiveBindReport.reasonForStage(1))
        assertEquals("box", RiveBindReport.lastForStage(2)?.reason)
        assertEquals("box", RiveBindReport.reasonForStage(2))
    }

    @Test
    fun `the host begins an attempt only before building the Rive view and clears on teardown`() {
        val code = hostSource()
        val riveElement = code.substring(
            code.indexOf("private fun riveElement("),
            code.indexOf("DuoRiveView(context, part, appliedDesignStyle)")
        )
        assertTrue(
            "riveElement must start an attempt before constructing the Rive view",
            riveElement.contains("RiveBindReport.beginAttempt()")
        )

        val teardownStart = code.indexOf("fun teardown(")
        val nextFun = Regex("""\n    (?:private |internal |public |override )?fun """)
            .find(code, teardownStart + 1)
            ?: throw AssertionError("no function after teardown")
        val teardown = code.substring(teardownStart, nextFun.range.first)
        assertTrue(
            "teardown must clear a stopped runtime's failure",
            teardown.contains("RiveBindReport.clear()")
        )
    }

    /** Reads DuoIconHost.kt from the test working directory (the app module) or its parents. */
    private fun hostSource(): String {
        val rel = "src/main/java/io/github/kvmy666/duostatusbar/hook/DuoIconHost.kt"
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("DuoIconHost.kt not found from ${File(".").absolutePath}")
        return file.readText()
    }
}
