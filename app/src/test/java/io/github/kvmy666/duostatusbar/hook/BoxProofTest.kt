package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rule 2/4: the closed visibility-proof model. The reason priority is:
 * detached -> wrong-parent -> visibility (self/ancestor) -> zero-size -> alpha0 ->
 * window-hidden -> offscreen -> clipped -> ok.
 */
class BoxProofTest {

    private fun facts(
        attached: Boolean = true,
        parentOk: Boolean = true,
        selfVisible: Boolean = true,
        ancestorVisible: Boolean = true,
        ancestorInvisible: Boolean = false,
        ancestorGone: Boolean = false,
        alpha: Float = 1f,
        width: Int = 53,
        height: Int = 60,
        windowVisible: Boolean = true,
        viewRect: Bounds = Bounds(0, 0, 53, 60),
        windowRect: Bounds = Bounds(0, 0, 1080, 2400),
        globalVisibleRect: Bounds = viewRect
    ): BoxFacts = BoxFacts(
        attached = attached,
        parentOk = parentOk,
        selfVisible = selfVisible,
        ancestorVisible = ancestorVisible,
        ancestorInvisible = ancestorInvisible,
        ancestorGone = ancestorGone,
        alpha = alpha,
        width = width,
        height = height,
        windowVisible = windowVisible,
        viewRect = viewRect,
        windowRect = windowRect,
        globalVisibleRect = globalVisibleRect
    )

    @Test
    fun `wire strings are stable`() {
        assertEquals("ok", BoxFailure.OK.wire)
        assertEquals("detached", BoxFailure.DETACHED.wire)
        assertEquals("wrong-parent", BoxFailure.WRONG_PARENT.wire)
        assertEquals("view-gone", BoxFailure.VIEW_GONE.wire)
        assertEquals("ancestor-gone", BoxFailure.ANCESTOR_GONE.wire)
        assertEquals("ancestor-invisible", BoxFailure.ANCESTOR_INVISIBLE.wire)
        assertEquals("alpha0", BoxFailure.ALPHA0.wire)
        assertEquals("window-hidden", BoxFailure.WINDOW_HIDDEN.wire)
        assertEquals("zero-size", BoxFailure.ZERO_SIZE.wire)
        assertEquals("clipped", BoxFailure.CLIPPED.wire)
        assertEquals("offscreen", BoxFailure.OFFSCREEN.wire)
    }

    @Test
    fun `a fully visible view is ok`() {
        assertEquals(BoxFailure.OK, BoxProof.evaluate(facts()))
    }

    @Test
    fun `detached wins over every other fact`() {
        assertEquals(
            BoxFailure.DETACHED,
            BoxProof.evaluate(facts(attached = false, width = 0, height = 0, alpha = 0f))
        )
    }

    @Test
    fun `wrong parent wins over visibility`() {
        assertEquals(
            BoxFailure.WRONG_PARENT,
            BoxProof.evaluate(facts(parentOk = false, selfVisible = false, width = 0, height = 0))
        )
    }

    @Test
    fun `a gone view is named before its ancestors`() {
        assertEquals(
            BoxFailure.VIEW_GONE,
            BoxProof.evaluate(
                facts(
                    selfVisible = false,
                    ancestorVisible = false,
                    ancestorGone = true,
                    width = 0,
                    height = 0
                )
            )
        )
    }

    @Test
    fun `an ancestor gone and an ancestor invisible are distinct`() {
        assertEquals(
            BoxFailure.ANCESTOR_GONE,
            BoxProof.evaluate(facts(ancestorVisible = false, ancestorGone = true))
        )
        assertEquals(
            BoxFailure.ANCESTOR_INVISIBLE,
            BoxProof.evaluate(facts(ancestorVisible = false, ancestorInvisible = true))
        )
    }

    @Test
    fun `zero size wins over alpha and window state`() {
        assertEquals(
            BoxFailure.ZERO_SIZE,
            BoxProof.evaluate(facts(width = 0, height = 0, alpha = 0f, windowVisible = false))
        )
    }

    @Test
    fun `alpha zero wins over window and geometry`() {
        assertEquals(
            BoxFailure.ALPHA0,
            BoxProof.evaluate(facts(alpha = 0f, windowVisible = false))
        )
    }

    @Test
    fun `a hidden window wins over offscreen`() {
        assertEquals(
            BoxFailure.WINDOW_HIDDEN,
            BoxProof.evaluate(
                facts(
                    windowVisible = false,
                    viewRect = Bounds(1112, 34, 1165, 94)
                )
            )
        )
    }

    @Test
    fun `the measured 1112 x on a 1080 window is offscreen`() {
        val outside = Bounds(1112, 34, 1165, 94)
        assertEquals(
            BoxFailure.OFFSCREEN,
            BoxProof.evaluate(facts(viewRect = outside, globalVisibleRect = outside))
        )
        assertEquals(
            BoxFailure.OK,
            BoxProof.evaluate(facts(viewRect = Bounds(963, 34, 1016, 94)))
        )
    }

    @Test
    fun `a clipped view is clipped, not offscreen`() {
        val view = Bounds(900, 34, 953, 94)
        assertEquals(
            BoxFailure.CLIPPED,
            BoxProof.evaluate(facts(viewRect = view, globalVisibleRect = Bounds(900, 34, 930, 94)))
        )
    }

    @Test
    fun `an attached but not shown view is pending, not a failure`() {
        // This is the BUG-3 rule: any renderer may defer while the bar it lives in is not shown.
        assertTrue(BoxProof.isPending(facts(selfVisible = false, width = 0, height = 0)))
        assertTrue(
            BoxProof.isPending(
                facts(ancestorVisible = false, ancestorGone = true, width = 0, height = 0)
            )
        )
        assertTrue(BoxProof.isPending(facts(windowVisible = false)))
        assertTrue("detached is never pending", !BoxProof.isPending(facts(attached = false)))
        assertTrue("wrong parent is never pending", !BoxProof.isPending(facts(parentOk = false)))
        assertTrue("a shown zero-size view is not pending", !BoxProof.isPending(facts(width = 0, height = 0)))
    }

    @Test
    fun `the culprit is the first responsible ancestor`() {
        val self = BoxNode(
            className = "DuoRiveView",
            idName = "duo_view",
            left = 86,
            translationX = 160f,
            clipChildren = false,
            visibility = 0,
            alpha = 1f,
            bounds = Bounds(1112, 34, 1165, 94)
        )
        val goneParent = BoxNode(
            className = "LinearLayout",
            idName = "system_icons",
            left = 0,
            translationX = 0f,
            clipChildren = true,
            visibility = 8,
            alpha = 1f,
            bounds = Bounds(866, 0, 1016, 60)
        )
        val chain = listOf(self, goneParent)

        val gone = BoxProof.firstCulprit(BoxFailure.ANCESTOR_GONE, chain)
        assertEquals("LinearLayout", gone?.className)
        assertEquals("system_icons", gone?.idName)
        assertEquals(0, gone?.left)
        assertTrue(gone?.clipChildren == true)

        val alpha = BoxProof.firstCulprit(BoxFailure.ALPHA0, chain)
        assertEquals("DuoRiveView", alpha?.className)
        assertNull(BoxProof.firstCulprit(BoxFailure.OK, chain))
    }

    @Test
    fun `the proof line has the frozen shape`() {
        val culprit = Culprit("DuoRiveView", "duo_view", 1112, 160f, false)
        assertEquals(
            "visibility proof failed surface=main reason=offscreen " +
                "rect=[1112,34,1165,94] window=1080x2400 " +
                "culprit=DuoRiveView#duo_view (left=1112, translationX=160, clip=false)",
            BoxProof.line(
                surface = "main",
                failure = BoxFailure.OFFSCREEN,
                rect = Bounds(1112, 34, 1165, 94),
                windowWidth = 1080,
                windowHeight = 2400,
                culprit = culprit
            )
        )
    }
}
