package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Test

/** BUG-7: the Canvas removal names itself instead of leaving `attached=false` unexplained. */
class DetachLineTest {

    @Test
    fun `the detach line has the frozen shape`() {
        val culprit = Culprit("DuoCanvasView", "duo_canvas", 0, 0f, false)
        assertEquals(
            "detach: surface=main who=ensureCanvasBox reason=canvas-no-box " +
                "attached=true shown=false size=0x0 " +
                "culprit=DuoCanvasView#duo_canvas (left=0, translationX=0, clip=false)",
            BoxProof.detachLine(
                surface = "main",
                who = "ensureCanvasBox",
                reason = "canvas-no-box",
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
            "detach: surface=main who=ensureCanvasBox reason=canvas-no-box " +
                "attached=false shown=false size=0x0 culprit=none",
            BoxProof.detachLine(
                surface = "main",
                who = "ensureCanvasBox",
                reason = "canvas-no-box",
                attached = false,
                shown = false,
                width = 0,
                height = 0,
                culprit = null
            )
        )
    }
}
