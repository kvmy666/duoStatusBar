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
        windowSized: Boolean = true,
        viewRect: Bounds = Bounds(0, 0, 53, 60),
        windowRect: Bounds = Bounds(0, 0, 1080, 2400),
        globalVisibleRect: Bounds = viewRect,
        clipped: Boolean = false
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
        windowSized = windowSized,
        viewRect = viewRect,
        windowRect = windowRect,
        globalVisibleRect = globalVisibleRect,
        clipped = clipped
    )

    private fun node(
        className: String = "DuoRiveView",
        idName: String = "duo_view",
        left: Int = 86,
        translationX: Float = 160f,
        clipChildren: Boolean = false,
        visibility: Int = 0,
        alpha: Float = 1f,
        bounds: Bounds = Bounds(1112, 34, 1165, 94),
        measuredWidth: Int = 53,
        measuredHeight: Int = 60,
        lpWidth: Int = -1,
        lpHeight: Int = -1,
        weight: Float = 0f,
        clipToPadding: Boolean = false,
        paddingLeft: Int = 0,
        paddingRight: Int = 0,
        paddingTop: Int = 0,
        paddingBottom: Int = 0,
        contentBounds: Bounds = bounds
    ): BoxNode = BoxNode(
        className = className,
        idName = idName,
        left = left,
        translationX = translationX,
        clipChildren = clipChildren,
        visibility = visibility,
        alpha = alpha,
        bounds = bounds,
        measuredWidth = measuredWidth,
        measuredHeight = measuredHeight,
        lpWidth = lpWidth,
        lpHeight = lpHeight,
        weight = weight,
        clipToPadding = clipToPadding,
        paddingLeft = paddingLeft,
        paddingRight = paddingRight,
        paddingTop = paddingTop,
        paddingBottom = paddingBottom,
        contentBounds = contentBounds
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
        assertEquals("window-unsized", BoxFailure.WINDOW_UNSIZED.wire)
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
    fun `an unsized window is pending, never a failure`() {
        assertEquals(
            BoxFailure.WINDOW_UNSIZED,
            BoxProof.evaluate(facts(windowSized = false, windowRect = Bounds(0, 0, 0, 0)))
        )
        assertTrue("a root that is not laid out yet is pending", BoxProof.isPending(facts(windowSized = false)))
    }

    @Test
    fun `zero size and alpha still win over an unsized window`() {
        assertEquals(
            BoxFailure.ZERO_SIZE,
            BoxProof.evaluate(facts(windowSized = false, width = 0, height = 0))
        )
        assertEquals(
            BoxFailure.ALPHA0,
            BoxProof.evaluate(facts(windowSized = false, alpha = 0f))
        )
    }

    @Test
    fun `an unsized window wins over offscreen`() {
        assertEquals(
            BoxFailure.WINDOW_UNSIZED,
            BoxProof.evaluate(
                facts(
                    windowSized = false,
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
    fun `the measured 1112 left edge of a 53 px view is offscreen`() {
        val outside = Bounds(1112, 34, 1165, 87)
        assertEquals(
            BoxFailure.OFFSCREEN,
            BoxProof.evaluate(facts(width = 53, height = 53, viewRect = outside, globalVisibleRect = outside))
        )
    }

    @Test
    fun `a window that does not start at the origin still contains its view`() {
        val view = Bounds(1112, 34, 1165, 87)
        assertEquals(
            BoxFailure.OK,
            BoxProof.evaluate(
                facts(
                    viewRect = view,
                    windowRect = Bounds(100, 0, 1180, 2400),
                    globalVisibleRect = view
                )
            )
        )
    }

    @Test
    fun `a clipped view is clipped, not offscreen`() {
        val view = Bounds(900, 34, 953, 94)
        assertEquals(
            BoxFailure.CLIPPED,
            BoxProof.evaluate(
                facts(
                    viewRect = view,
                    globalVisibleRect = Bounds(900, 34, 930, 94),
                    clipped = true
                )
            )
        )
    }

    @Test
    fun `a differing global rect without an ancestor clip is still ok`() {
        // getGlobalVisibleRect is fragile (padding, transient surface state); only a real chain clip
        // makes CLIPPED. The diagnostic rect may differ while the proof stays OK.
        val view = Bounds(963, 34, 1016, 94)
        assertEquals(
            BoxFailure.OK,
            BoxProof.evaluate(
                facts(
                    viewRect = view,
                    globalVisibleRect = Bounds(963, 34, 1016, 90),
                    clipped = false
                )
            )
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
        assertTrue(BoxProof.isPending(facts(windowSized = false)))
        assertTrue("detached is never pending", !BoxProof.isPending(facts(attached = false)))
        assertTrue("wrong parent is never pending", !BoxProof.isPending(facts(parentOk = false)))
        assertTrue("a shown zero-size view is not pending", !BoxProof.isPending(facts(width = 0, height = 0)))
    }

    @Test
    fun `the culprit is the first responsible ancestor`() {
        val self = node()
        val goneParent = node(
            className = "LinearLayout",
            idName = "system_icons",
            left = 0,
            translationX = 0f,
            clipChildren = true,
            visibility = 8,
            bounds = Bounds(866, 0, 1016, 60)
        )
        val chain = listOf(self, goneParent)
        val viewRect = Bounds(1112, 34, 1165, 94)

        val gone = BoxProof.firstCulprit(BoxFailure.ANCESTOR_GONE, chain, viewRect)
        assertEquals("LinearLayout", gone?.className)
        assertEquals("system_icons", gone?.idName)
        assertEquals(0, gone?.left)
        assertTrue(gone?.clipChildren == true)

        val alpha = BoxProof.firstCulprit(BoxFailure.ALPHA0, chain, viewRect)
        assertEquals("DuoRiveView", alpha?.className)
        assertNull(BoxProof.firstCulprit(BoxFailure.OK, chain, viewRect))
    }

    @Test
    fun `alpha zero names the first zero-alpha node`() {
        val self = node(alpha = 1f)
        val transparentParent = node(
            className = "FrameLayout",
            idName = "bar",
            alpha = 0f,
            bounds = Bounds(0, 0, 1080, 60),
            measuredWidth = 1080,
            measuredHeight = 60
        )
        val culprit = BoxProof.firstCulprit(
            BoxFailure.ALPHA0,
            listOf(self, transparentParent),
            Bounds(963, 34, 1016, 94)
        )
        assertEquals("FrameLayout", culprit?.className)
        assertEquals("bar", culprit?.idName)
    }

    @Test
    fun `zero size names the first zero-measured ancestor`() {
        val self = node(measuredWidth = 53, measuredHeight = 60)
        val zeroParent = node(
            className = "LinearLayout",
            idName = "system_icons",
            bounds = Bounds(866, 0, 866, 60),
            measuredWidth = 0,
            measuredHeight = 60
        )
        val culprit = BoxProof.firstCulprit(
            BoxFailure.ZERO_SIZE,
            listOf(self, zeroParent),
            Bounds(866, 0, 919, 60)
        )
        assertEquals("LinearLayout", culprit?.className)
        assertEquals("system_icons", culprit?.idName)
    }

    @Test
    fun `clipping names the first clipping ancestor that cuts the view`() {
        val self = node(bounds = Bounds(900, 34, 953, 94))
        val clippingParent = node(
            className = "FrameLayout",
            idName = "clipped_bar",
            clipChildren = true,
            bounds = Bounds(0, 0, 930, 60),
            measuredWidth = 1080,
            measuredHeight = 60
        )
        val culprit = BoxProof.firstCulprit(
            BoxFailure.CLIPPED,
            listOf(self, clippingParent),
            Bounds(900, 34, 953, 94)
        )
        assertEquals("FrameLayout", culprit?.className)
        assertEquals("clipped_bar", culprit?.idName)
    }

    @Test
    fun `clipCulprit names a parent bounds clip`() {
        val self = node(bounds = Bounds(963, 34, 1016, 94))
        val parent = node(
            className = "LinearLayout",
            idName = "system_icons",
            clipChildren = true,
            bounds = Bounds(866, 0, 1000, 136),
            measuredWidth = 213,
            measuredHeight = 136
        )
        val culprit = BoxProof.clipCulprit(listOf(self, parent), self.bounds)
        assertEquals("LinearLayout", culprit?.className)
        assertEquals("system_icons", culprit?.idName)
    }

    @Test
    fun `clipCulprit names a parent padding clip`() {
        val self = node(bounds = Bounds(990, 34, 1043, 94))
        val parent = node(
            className = "FrameLayout",
            idName = "padded_bar",
            clipToPadding = true,
            paddingLeft = 0,
            paddingRight = 50,
            paddingTop = 0,
            paddingBottom = 0,
            bounds = Bounds(0, 0, 1080, 136),
            contentBounds = Bounds(0, 0, 1030, 136),
            measuredWidth = 1080,
            measuredHeight = 136
        )
        val culprit = BoxProof.clipCulprit(listOf(self, parent), self.bounds)
        assertEquals("FrameLayout", culprit?.className)
        assertEquals("padded_bar", culprit?.idName)
    }

    @Test
    fun `clipCulprit is null when no ancestor clips the view`() {
        val self = node(bounds = Bounds(963, 34, 1016, 94))
        val parent = node(
            className = "FrameLayout",
            idName = "unclipped_bar",
            clipChildren = false,
            clipToPadding = false,
            bounds = Bounds(866, 0, 1000, 136),
            contentBounds = Bounds(866, 0, 1000, 136),
            measuredWidth = 213,
            measuredHeight = 136
        )
        assertNull(BoxProof.clipCulprit(listOf(self, parent), self.bounds))
    }

    @Test
    fun `offscreen and detached name the element itself`() {
        val self = node()
        val parent = node(className = "FrameLayout", idName = "bar")
        assertEquals(
            "DuoRiveView",
            BoxProof.firstCulprit(BoxFailure.OFFSCREEN, listOf(self, parent), self.bounds)?.className
        )
        assertEquals(
            "DuoRiveView",
            BoxProof.firstCulprit(BoxFailure.DETACHED, listOf(self), self.bounds)?.className
        )
    }

    @Test
    fun `the node line carries measured, layout params and weight`() {
        val line = BoxProof.nodeLine(
            node(
                className = "LinearLayout",
                idName = "system_icons",
                measuredWidth = 0,
                measuredHeight = 0,
                lpWidth = -1,
                lpHeight = -2,
                weight = 1.5f
            )
        )
        assertTrue(line, line.contains("measured=0x0 lp=matchxwrap weight=1.5"))
        assertTrue(line, line.contains("clipToPadding=false padding=[0,0,0,0] content=["))
    }

    @Test
    fun `the proof line has the frozen shape`() {
        val culprit = Culprit("DuoRiveView", "duo_view", 1112, 160f, false)
        assertEquals(
            "visibility proof failed surface=main reason=offscreen " +
                "rect=[1112,34,1165,94] window=1080x2400 visible=[1112,34,1080,94] " +
                "culprit=DuoRiveView#duo_view (left=1112, translationX=160, clip=false)",
            BoxProof.line(
                surface = "main",
                failure = BoxFailure.OFFSCREEN,
                rect = Bounds(1112, 34, 1165, 94),
                windowWidth = 1080,
                windowHeight = 2400,
                visible = Bounds(1112, 34, 1080, 94),
                culprit = culprit
            )
        )
    }
}
