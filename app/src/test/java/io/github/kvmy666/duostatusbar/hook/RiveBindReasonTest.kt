package io.github.kvmy666.duostatusbar.hook

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * L3-3: a `Rive did not bind` report must name the step that failed.
 *
 * The measured RMX3301 failure was the Rive builder resolving the module's `riveFit` styleable against
 * SystemUI's resource table and reading a translucent white ARGB colour (0xE6FFFFFF) as the fit index:
 * `Invalid Fit index value -419430401`. That is a builder failure, not a start/render one.
 */
class RiveBindReasonTest {

    private val fitMessage =
        "Invalid Fit index value -419430401. It must be between 0 and 8"

    @Before
    fun setUp() {
        RiveBindReport.resetForTest()
    }

    @After
    fun tearDown() {
        RiveBindReport.resetForTest()
    }

    @Test
    fun `the measured fit exception is a builder-fit failure`() {
        assertEquals(
            "builder-fit",
            DuoRiveView.classifyStartFailure(IndexOutOfBoundsException(fitMessage))
        )
    }

    @Test
    fun `a generic failure while building the view is a builder failure`() {
        assertEquals(
            "builder",
            DuoRiveView.classifyStartFailure(
                IllegalStateException("RiveAnimationView could not be created"),
                duringBuild = true
            )
        )
    }

    @Test
    fun `a failure after the builder is a start failure`() {
        assertEquals(
            "start",
            DuoRiveView.classifyStartFailure(RuntimeException("addView failed"))
        )
    }

    @Test
    fun `the detail token keeps the bad fit index`() {
        val line = riveBindDiagLine(
            RiveBindFailure("builder-fit", "IndexOutOfBoundsException: $fitMessage")
        )
        assertTrue(line, line.contains("-419430401"))
    }

    @Test
    fun `the report records and clears a builder reason like any other`() {
        assertNull(RiveBindReport.last())

        RiveBindReport.record("builder-fit", "IndexOutOfBoundsException: $fitMessage")
        assertEquals("builder-fit", RiveBindReport.reason())
        assertTrue(riveBindDiagLine(RiveBindReport.last()!!).contains("reason=builder-fit"))

        RiveBindReport.clear()
        assertNull(RiveBindReport.last())
    }

    @Test
    fun `the Rive view is built with the module package context`() {
        // Comments name the old call on purpose, so read code only.
        val code = duoRiveViewSource().lineSequence()
            .map { it.substringBefore("//") }
            .joinToString("\n")
        assertTrue(
            "the module context must be created from the module package",
            code.contains("createPackageContext(MODULE_PACKAGE")
        )
        assertTrue(
            "the builder must use the module context (host only as fallback)",
            code.contains("RiveAnimationView.Builder(module ?: context)")
        )
        assertFalse(
            "the host-context builder call must be gone",
            code.contains("RiveAnimationView.Builder(context)")
        )
    }

    /** Reads DuoRiveView.kt from the test working directory (the app module) or its parents. */
    private fun duoRiveViewSource(): String {
        val rel = "src/main/java/io/github/kvmy666/duostatusbar/hook/DuoRiveView.kt"
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("DuoRiveView.kt not found from ${File(".").absolutePath}")
        return file.readText()
    }
}
