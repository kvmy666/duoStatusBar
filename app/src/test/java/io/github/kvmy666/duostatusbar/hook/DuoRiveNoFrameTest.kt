package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R38-B: a burst that hits the no-frame deadline is a miss, not death. The policy retries only on the
 * next real state change, bounded per process, then falls back exactly as before. Also pins the source
 * architecture: no timer-driven retry, the renderer is stopped after a miss (C8), the budget survives
 * sink recreation, and recovery is proven by a real published frame.
 */
class DuoRiveNoFrameTest {

    private fun facts(
        elapsedMs: Long = 1_500L,
        frames: Int = 0,
        surfaceWidth: Int = 84,
        surfaceHeight: Int = 95,
        surfaceValid: Boolean = true,
        surfaceDrawable: Boolean = true
    ) = NoFrameFacts(elapsedMs, frames, surfaceWidth, surfaceHeight, surfaceValid, surfaceDrawable)

    private fun pendingFacts() =
        facts(surfaceWidth = 1, surfaceHeight = 1, surfaceDrawable = false)

    @Test
    fun `one miss retries, then a published frame recovers`() {
        val policy = DuoRiveNoFramePolicy(3)

        policy.onBurstStart()
        assertEquals(NoFrameDecision.RETRY, policy.onMiss(facts()))
        assertEquals(1, policy.missCount)

        policy.onBurstStart()
        val line = policy.onFramePublished()
        assertNotNull("a frame after a miss proves the retry", line)
        assertTrue("the recovery line records the outcome", line!!.contains("outcome=recovered"))
        assertNull("recovery is not Canvas", policy.onFallback())
        assertEquals(1, policy.missCount)
    }

    @Test
    fun `the miss budget falls back on the third miss with the exact facts line`() {
        val policy = DuoRiveNoFramePolicy(3)

        policy.onBurstStart()
        assertEquals(NoFrameDecision.RETRY, policy.onMiss(facts()))
        policy.onBurstStart()
        assertEquals(NoFrameDecision.RETRY, policy.onMiss(facts()))
        policy.onBurstStart()
        assertEquals(NoFrameDecision.FALLBACK, policy.onMiss(facts()))

        assertEquals(
            "DuoRiveOff no_frame ms=1500 frames=0 surface=84x95 valid=true retry=3/3 outcome=canvas",
            policy.onFallback()
        )
    }

    @Test
    fun `a missed burst is closed and a stale deadline spends no budget`() {
        val policy = DuoRiveNoFramePolicy(3)

        policy.onBurstStart()
        assertEquals(NoFrameDecision.RETRY, policy.onMiss(facts()))

        repeat(10) {
            assertEquals("no open burst means a stale deadline", NoFrameDecision.IGNORED, policy.onMiss(facts()))
        }
        assertEquals("an idle/stale deadline never spends the budget", 1, policy.missCount)
    }

    @Test
    fun `a retry needs a real change, not repeated deadlines`() {
        val policy = DuoRiveNoFramePolicy(3)

        policy.onBurstStart()
        assertEquals(NoFrameDecision.RETRY, policy.onMiss(facts()))

        repeat(20) {
            assertEquals(NoFrameDecision.IGNORED, policy.onMiss(facts()))
        }
        assertEquals(1, policy.missCount)

        policy.onBurstStart()
        assertEquals(NoFrameDecision.RETRY, policy.onMiss(facts()))
        assertEquals("only a real change opens the next counted burst", 2, policy.missCount)
    }

    @Test
    fun `the budget survives recovery and is cleared only by the test reset`() {
        val policy = DuoRiveNoFramePolicy(3)

        policy.onBurstStart()
        assertEquals(NoFrameDecision.RETRY, policy.onMiss(facts()))
        policy.onBurstStart()
        assertNotNull("recovered", policy.onFramePublished())

        // Recovery does not refund the miss: the next real change can still fall back.
        policy.onBurstStart()
        assertEquals(NoFrameDecision.RETRY, policy.onMiss(facts()))
        assertEquals("the per-process count carries across sink recreation", 2, policy.missCount)

        DuoRiveState.resetForTest()
        assertEquals(0, DuoRiveState.noFrame.missCount)
        assertEquals(3, DuoRiveState.NO_FRAME_MISS_BUDGET)
    }

    @Test
    fun `the facts line is emitted once per process`() {
        val policy = DuoRiveNoFramePolicy(3)

        policy.onBurstStart()
        policy.onMiss(facts())
        assertNotNull("the first report wins", policy.onFramePublished())
        assertNull("the second report is suppressed", policy.onFramePublished())
    }

    // --------------------------------------------------------------------------- drawable surface

    @Test
    fun `the geometry minimum rejects a 1x1 surface and accepts the field sizes`() {
        assertEquals("smallest side whose 8/120 stroke covers a pixel", 15, DuoRiveSurface.minSidePx)
        assertEquals("the minimum side's element height", 17, DuoRiveSurface.minHeightPx)

        for ((w, h, valid) in listOf(
            Triple(1, 1, true),
            Triple(0, 0, true),
            Triple(84, 10, true),
            Triple(10, 95, true),
            Triple(84, 95, false)
        )) {
            assertFalse(
                "a ${w}x$h valid=$valid surface cannot draw",
                DuoRiveSurface.canDraw(w, h, valid)
            )
        }
        for ((w, h) in listOf(
            15 to 17,
            43 to 48,
            80 to 90,
            82 to 92,
            84 to 95,
            120 to 136
        )) {
            assertTrue(
                "a ${w}x$h surface can draw",
                DuoRiveSurface.canDraw(w, h, true)
            )
        }
    }

    @Test
    fun `a degenerate-surface miss is pending and spends no budget`() {
        val policy = DuoRiveNoFramePolicy(3)

        policy.onBurstStart()
        assertEquals(NoFrameDecision.PENDING, policy.onMiss(pendingFacts()))
        assertEquals("pending spends no budget", 0, policy.missCount)
        assertNull("pending is not Canvas", policy.onFallback())
        assertEquals(0, policy.missCount)
    }

    @Test
    fun `degenerate deadlines never fill the budget and valid misses still fall back on the third`() {
        val policy = DuoRiveNoFramePolicy(3)

        repeat(2) {
            policy.onBurstStart()
            assertEquals(NoFrameDecision.PENDING, policy.onMiss(pendingFacts()))
        }
        assertEquals("pending deadlines never fill the budget", 0, policy.missCount)

        policy.onBurstStart()
        assertEquals(NoFrameDecision.RETRY, policy.onMiss(facts()))
        policy.onBurstStart()
        assertEquals(NoFrameDecision.RETRY, policy.onMiss(facts()))
        policy.onBurstStart()
        assertEquals(NoFrameDecision.FALLBACK, policy.onMiss(facts()))

        val line = policy.onFallback()
        assertNotNull(line)
        assertTrue("only counted valid misses are reported", line!!.contains("retry=3/3"))
    }

    @Test
    fun `a degenerate surface that becomes valid draws and stays Rive`() {
        val policy = DuoRiveNoFramePolicy(3)

        policy.onBurstStart()
        assertEquals(NoFrameDecision.PENDING, policy.onMiss(pendingFacts()))

        policy.onBurstStart()
        assertNull("no miss yet, so nothing to report", policy.onFramePublished())
        assertEquals("pending is not a miss", 0, policy.missCount)
        assertNull("pending never falls back", policy.onFallback())

        policy.onBurstStart()
        assertEquals(NoFrameDecision.RETRY, policy.onMiss(facts()))
        policy.onBurstStart()
        val line = policy.onFramePublished()
        assertNotNull("a valid miss still recovers on a real frame", line)
        assertTrue(line!!.contains("outcome=recovered"))
    }

    @Test
    fun `pending facts are never logged`() {
        val policy = DuoRiveNoFramePolicy(3)

        policy.onBurstStart()
        assertEquals(NoFrameDecision.PENDING, policy.onMiss(pendingFacts()))
        policy.onBurstStart()
        assertEquals(NoFrameDecision.RETRY, policy.onMiss(facts()))
        policy.onBurstStart()

        val line = policy.onFramePublished()
        assertNotNull(line)
        assertTrue("the counted miss carries its real surface", line!!.contains("surface=84x95"))
        assertFalse("a pending surface is never logged", line.contains("surface=1x1"))
    }

    // --------------------------------------------------------------------------- source checks

    @Test
    fun `a frame-less burst stops the renderer and retries only on a real change`() {
        val code = stripComments(source("DuoRiveOffscreen.kt"))
        val noFrame = block(code, "private val noFrameRunnable", "private fun stopAfterNoFrameMiss")

        val retry = noFrame.indexOf("NoFrameDecision.RETRY")
        val fallback = noFrame.indexOf("NoFrameDecision.FALLBACK")
        assertTrue("RETRY is present", retry >= 0)
        assertTrue("RETRY comes before FALLBACK", retry < fallback)

        assertEquals(
            "IGNORED, PENDING, RETRY and FALLBACK all stop the renderer",
            4,
            count(noFrame, "stopAfterNoFrameMiss()")
        )
        assertEquals("the final miss falls back", 1, count(noFrame, "NoFrameDecision.FALLBACK"))
        assertFalse("no timer-driven retry", noFrame.contains("startNextBurst"))
        assertFalse("no timer-driven retry", noFrame.contains("postDelayed"))

        val pending = block(noFrame, "NoFrameDecision.PENDING", "NoFrameDecision.RETRY")
        assertFalse("pending does not log", pending.contains("L."))
        assertFalse("pending does not fall back", pending.contains("onFallback"))
        assertFalse("pending does not fail", pending.contains("fail("))
        assertFalse("pending does not kill the sink", pending.contains("onDead"))

        assertTrue(
            "the facts carry the drawable check, not a size literal",
            noFrame.contains("surfaceDrawable = surfaceCanDraw()")
        )

        val onState = block(code, "override fun onState(", "private fun startNextBurst")
        assertTrue("onState does not open a burst on a degenerate surface", onState.contains("!surfaceCanDraw()"))
        val startNext = block(code, "private fun startNextBurst", "private fun normalizeTints")
        assertTrue(
            "the finishOrNextTint path also refuses a degenerate surface",
            startNext.contains("!surfaceCanDraw()")
        )

        val surfaceCanDraw = block(code, "private fun surfaceCanDraw", "private fun finishOrNextTint")
        assertTrue(
            "the sink derives drawability from the geometry rule",
            surfaceCanDraw.contains("DuoRiveSurface.canDraw(")
        )

        assertEquals("onDead is emitted exactly once", 1, count(noFrame, "onDead(\"no_frame\")"))
        assertTrue("onDead only fires from the fallback branch", noFrame.indexOf("onDead(\"no_frame\")") > fallback)

        assertEquals("the one-arg fail is emitted exactly once", 1, count(noFrame, "fail(\"no_frame\")"))
        assertTrue("the failure only fires after FALLBACK", noFrame.indexOf("fail(\"no_frame\")") > fallback)
        assertTrue(
            "the IGNORED/PENDING/RETRY branches never kill or latch",
            noFrame.indexOf("fail(\"") > fallback
        )

        val stop = block(code, "private fun stopAfterNoFrameMiss", "private fun surfaceIsValid")
        assertTrue("C8: the renderer is stopped after a miss", stop.contains("renderer?.stop()"))
        assertTrue("C8: the burst window is closed after a miss", stop.contains("burst.stop()"))
    }

    @Test
    fun `the miss budget lives on the process state and survives sink recreation`() {
        val code = stripComments(source("DuoRiveOffscreen.kt"))

        assertTrue(
            "the policy is a process-wide field, not per sink",
            code.contains("val noFrame = DuoRiveNoFramePolicy")
        )
        assertEquals(
            "only the test reset clears the budget",
            1,
            Regex("noFrame\\.resetForTest\\(\\)").findAll(code).count()
        )

        val onImage = code.substring(code.indexOf("private fun onImageAvailable"))
        assertTrue(
            "recovery is proven by a real published frame",
            onImage.contains("DuoRiveState.noFrame.onFramePublished()")
        )
    }

    private fun block(text: String, startMarker: String, endMarker: String): String {
        val start = text.indexOf(startMarker)
        assertTrue("$startMarker present", start >= 0)
        val end = text.indexOf(endMarker, start)
        assertTrue("$endMarker after $startMarker", end >= 0)
        return text.substring(start, end)
    }

    private fun count(text: String, needle: String): Int {
        var found = 0
        var at = text.indexOf(needle)
        while (at >= 0) {
            found++
            at = text.indexOf(needle, at + needle.length)
        }
        return found
    }

    private fun source(name: String): String {
        val rel = "src/main/java/io/github/kvmy666/duostatusbar/hook/$name"
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("$rel not found from ${File(".").absolutePath}")
        return file.readText()
    }

    /** A comment that mentions a forbidden class is not a reference; strip both comment forms. */
    private fun stripComments(text: String): String =
        text.replace(Regex("/\\*[\\s\\S]*?\\*/"), "")
            .replace(Regex("//[^\\n]*"), "")
}
