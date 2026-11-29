package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BUG-7: the Canvas removal names itself instead of leaving `attached=false` unexplained. */
class DetachLineTest {

    @Test
    fun `the detach line uses the failure wire as its reason`() {
        val culprit = Culprit("DuoCanvasView", "duo_canvas", 0, 0f, false)
        assertEquals(
            "detach: surface=main who=ensureCanvasBox reason=zero-size " +
                "attached=true shown=false size=0x0 " +
                "culprit=DuoCanvasView#duo_canvas (left=0, translationX=0, clip=false)",
            BoxProof.detachLine(
                surface = "main",
                who = "ensureCanvasBox",
                reason = BoxFailure.ZERO_SIZE.wire,
                attached = true,
                shown = false,
                width = 0,
                height = 0,
                culprit = culprit
            )
        )
    }

    @Test
    fun `a missing culprit is named rather than omitted`() {
        assertEquals(
            "detach: surface=main who=ensureCanvasBox reason=clipped " +
                "attached=false shown=false size=0x0 culprit=none",
            BoxProof.detachLine(
                surface = "main",
                who = "ensureCanvasBox",
                reason = BoxFailure.CLIPPED.wire,
                attached = false,
                shown = false,
                width = 0,
                height = 0,
                culprit = null
            )
        )
    }

    @Test
    fun `the breadcrumb names the same reason wire`() {
        assertEquals("detach:main:alpha0", detachBreadcrumb("main", BoxFailure.ALPHA0))
        assertEquals("detach:main:window-unsized", detachBreadcrumb("main", BoxFailure.WINDOW_UNSIZED))
    }

    @Test
    fun `the detach gate runs once per surface per process`() {
        val gate = LogOnce()
        var lines = 0
        assertTrue(gate.once("detach:main") { lines++ })
        assertFalse(gate.once("detach:main") { lines++ })
        assertEquals("a second failure must not emit another detach line", 1, lines)
    }
}
