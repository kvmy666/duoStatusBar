package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P1: the visibility proof must judge the ring's *ink*, not the full element view rect. The element's
 * artboard carries transparent margin around the ring, so a view whose rect pokes past the window can
 * still have every drawn pixel on screen. These cases are the u1130 field rects.
 */
class BoxProofContentTest {

    private data class Measured(
        val name: String,
        val surface: String,
        val rect: Bounds,
        val windowWidth: Int,
        val windowHeight: Int,
        val expected: BoxFailure,
        val expectedPending: Boolean
    )

    private fun facts(
        rect: Bounds = Bounds(0, 0, 53, 60),
        windowWidth: Int = 1080,
        windowHeight: Int = 2400,
        drawnRect: Bounds = BoxProof.drawnContent(rect),
        windowSized: Boolean =
            windowWidth > 0 && windowHeight > 0 &&
                windowWidth >= drawnRect.width && windowHeight >= drawnRect.height,
        windowVisible: Boolean = true,
        clipped: Boolean = false
    ): BoxFacts = BoxFacts(
        attached = true,
        parentOk = true,
        selfVisible = true,
        ancestorVisible = true,
        ancestorInvisible = false,
        ancestorGone = false,
        alpha = 1f,
        width = rect.width,
        height = rect.height,
        windowVisible = windowVisible,
        windowSized = windowSized,
        viewRect = rect,
        windowRect = Bounds(0, 0, windowWidth, windowHeight),
        globalVisibleRect = rect,
        clipped = clipped,
        drawnRect = drawnRect
    )

    private fun measuredFacts(case: Measured): BoxFacts =
        facts(
            rect = case.rect,
            windowWidth = case.windowWidth,
            windowHeight = case.windowHeight
        )

    /**
     * The pre-fix verdict, reproduced from the removed line
     * `!windowRect.contains(viewRect) -> OFFSCREEN`: containment of the FULL view rect.
     * (Passing `drawnRect = viewRect` to today's [BoxProof.evaluate] is not the old rule: the
     * 0.75 fraction still passes at ~98.8 % for the 200021 fixture.)
     */
    private fun legacyVerdict(facts: BoxFacts): BoxFailure =
        if (!facts.windowRect.contains(facts.viewRect)) BoxFailure.OFFSCREEN
        else BoxProof.evaluate(facts)

    private val measured = listOf(
        Measured("200021 main", "main", Bounds(935, -1, 1008, 81), 1080, 89, BoxFailure.OK, false),
        Measured("222450 main", "main", Bounds(1027, -33, 1085, 32), 1080, 1, BoxFailure.WINDOW_UNSIZED, true),
        Measured("030809 main", "main", Bounds(955, -8, 1021, 66), 1080, 66, BoxFailure.OK, false),
        Measured("075739 main", "main", Bounds(1047, -39, 1116, 39), 1080, 1, BoxFailure.WINDOW_UNSIZED, true),
        Measured("082846 main", "main", Bounds(949, -16, 1060, 109), 1080, 111, BoxFailure.OK, false),
        Measured(
            "082846 keyguard",
            "keyguard",
            Bounds(0, -1152, 111, -1027),
            1080,
            2400,
            BoxFailure.OFFSCREEN,
            false
        ),
        Measured("105014 main", "main", Bounds(929, -10, 1010, 81), 1080, 81, BoxFailure.OK, false),
        Measured("122727 main", "main", Bounds(897, -4, 981, 91), 1080, 98, BoxFailure.OK, false),
        Measured("144227 main", "main", Bounds(939, -13, 1049, 111), 1080, 112, BoxFailure.OK, false),
        Measured("144227 keyguard", "keyguard", Bounds(936, -13, 1046, 111), 1080, 2340, BoxFailure.OK, false),
        Measured("200021 keyguard", "keyguard", Bounds(948, -1, 1021, 81), 1080, 2340, BoxFailure.OK, false),
        Measured("222450 shade header", "shade", Bounds(1022, -4, 1080, 61), 1080, 2340, BoxFailure.OK, false),
        Measured("105014 keyguard", "keyguard", Bounds(917, -10, 998, 81), 1080, 2460, BoxFailure.OK, false)
    )

    @Test
    fun `the u1130 measured rects are judged by their ink`() {
        for (case in measured) {
            val facts = measuredFacts(case)
            assertEquals(
                "${case.name} (${case.surface}) reason",
                case.expected,
                BoxProof.evaluate(facts)
            )
            assertEquals(
                "${case.name} (${case.surface}) pending",
                case.expectedPending,
                BoxProof.isPending(facts)
            )
        }
    }

    @Test
    fun `200021 main fails the old full-rect rule and passes by its ink`() {
        val rect = Bounds(935, -1, 1008, 81)
        // Old judgement: the full view rect (with its transparent artboard margin).
        val oldFacts = facts(rect = rect, windowWidth = 1080, windowHeight = 89, drawnRect = rect)
        assertEquals(BoxFailure.OFFSCREEN, legacyVerdict(oldFacts))

        // New judgement: only the ring ink has to fit.
        val inkFacts = facts(rect = rect, windowWidth = 1080, windowHeight = 89)
        assertEquals(BoxProof.drawnContent(rect), inkFacts.drawnRect)
        assertEquals(BoxFailure.OK, BoxProof.evaluate(inkFacts))
    }

    @Test
    fun `a view fully offscreen is still offscreen`() {
        val outside = Bounds(1112, 34, 1165, 94)
        val facts = facts(rect = outside)
        assertEquals(BoxFailure.OFFSCREEN, BoxProof.evaluate(facts))
        assertFalse("a fully offscreen element is not pending", BoxProof.isPending(facts))
    }

    @Test
    fun `a window shorter than the ink is unsized and pending`() {
        val facts = facts(rect = Bounds(900, 0, 1000, 100), windowWidth = 1080, windowHeight = 50)
        assertEquals(BoxFailure.WINDOW_UNSIZED, BoxProof.evaluate(facts))
        assertTrue(BoxProof.isPending(facts))
    }

    @Test
    fun `a window narrower than the ink is unsized and pending`() {
        val facts = facts(rect = Bounds(900, 0, 1000, 100), windowWidth = 40, windowHeight = 2400)
        assertEquals(BoxFailure.WINDOW_UNSIZED, BoxProof.evaluate(facts))
        assertTrue(BoxProof.isPending(facts))
    }

    @Test
    fun `a parent clipping only the transparent margin is not a clip`() {
        val rect = Bounds(935, -1, 1008, 81)
        val drawn = BoxProof.drawnContent(rect)
        val self = node(bounds = rect)
        // Excludes the view's transparent left/top margin, but keeps every drawn pixel.
        val marginOnly = node(
            className = "FrameLayout",
            idName = "margin_only",
            clipChildren = true,
            bounds = Bounds(936, 0, 1008, 89),
            measuredWidth = 72,
            measuredHeight = 89
        )
        assertNull(BoxProof.clipCulprit(listOf(self, marginOnly), drawn))

        val cutsInk = node(
            className = "FrameLayout",
            idName = "cuts_ink",
            clipChildren = true,
            bounds = Bounds(936, 0, 950, 89),
            measuredWidth = 14,
            measuredHeight = 89
        )
        assertNotNull("a parent that cuts the ink is still a clip", BoxProof.clipCulprit(listOf(self, cutsInk), drawn))
    }

    @Test
    fun `a 60 percent visible ink is offscreen and an 80 percent ink is ok`() {
        val view = Bounds(-200, 0, 200, 100)
        val sixty = facts(
            rect = view,
            windowWidth = 100,
            windowHeight = 100,
            drawnRect = Bounds(-40, 0, 60, 100)
        )
        assertEquals(0.6f, BoxProof.visibleFraction(Bounds(-40, 0, 60, 100), Bounds(0, 0, 100, 100)))
        assertEquals(BoxFailure.OFFSCREEN, BoxProof.evaluate(sixty))

        val eighty = facts(
            rect = view,
            windowWidth = 100,
            windowHeight = 100,
            drawnRect = Bounds(-20, 0, 80, 100)
        )
        assertEquals(0.8f, BoxProof.visibleFraction(Bounds(-20, 0, 80, 100), Bounds(0, 0, 100, 100)))
        assertEquals(BoxFailure.OK, BoxProof.evaluate(eighty))
    }

    @Test
    fun `visibleFraction handles empty and fully outside rects`() {
        val window = Bounds(0, 0, 100, 100)
        assertEquals(0f, BoxProof.visibleFraction(Bounds(5, 5, 5, 10), window))
        assertEquals(0f, BoxProof.visibleFraction(Bounds(200, 200, 300, 300), window))
        assertEquals(1f, BoxProof.visibleFraction(Bounds(10, 10, 30, 30), window))
    }

    @Test
    fun `drawnContent returns the view rect for a zero-size view`() {
        val widthZero = Bounds(10, 20, 10, 60)
        val heightZero = Bounds(10, 20, 50, 20)
        assertEquals(widthZero, BoxProof.drawnContent(widthZero))
        assertEquals(heightZero, BoxProof.drawnContent(heightZero))
    }

    @Test
    fun `drawnContent ink stays inside the element view`() {
        val rect = Bounds(935, -1, 1008, 81)
        val drawn = BoxProof.drawnContent(rect)
        assertTrue("$drawn inside $rect", rect.contains(drawn))
        assertTrue(drawn.width > 0 && drawn.height > 0)
    }

    private fun node(
        className: String = "DuoRiveView",
        idName: String = "duo_view",
        clipChildren: Boolean = false,
        bounds: Bounds = Bounds(935, -1, 1008, 81),
        measuredWidth: Int = 73,
        measuredHeight: Int = 82
    ): BoxNode = BoxNode(
        className = className,
        idName = idName,
        left = 0,
        translationX = 0f,
        clipChildren = clipChildren,
        visibility = 0,
        alpha = 1f,
        bounds = bounds,
        measuredWidth = measuredWidth,
        measuredHeight = measuredHeight,
        lpWidth = -1,
        lpHeight = -1,
        weight = 0f,
        clipToPadding = false,
        paddingLeft = 0,
        paddingRight = 0,
        paddingTop = 0,
        paddingBottom = 0,
        contentBounds = bounds
    )
}
