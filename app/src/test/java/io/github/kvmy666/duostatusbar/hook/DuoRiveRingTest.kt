package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.events.LiveEventType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * [DuoRiveRing] is the host-facing adapter for Animated mode: it draws the one offscreen frame for the
 * row tint at the row's seat, and is byte-identical to the row's Canvas painter whenever no usable
 * frame exists. No native Rive is constructed here; a fake [DuoRiveSink] supplies the frames.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DuoRiveRingTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private lateinit var state: DuoState
    private lateinit var inner: DuoHostRenderer

    @Before
    fun setUp() {
        BarTint.reset()
        state = DuoState(context)
        inner = DuoHostRenderer(DuoCanvasRing(true), state, BarTint.WHITE)
        inner.onState(visual())
    }

    @After
    fun tearDown() {
        inner.close()
        state.stop()
        BarTint.reset()
    }

    private fun visual(
        level: Int = 50,
        eventType: Int = 0,
        eventVisible: Boolean = false
    ) = DuoMapping.visual(
        level = level,
        charging = false,
        saver = false,
        showPercent = true,
        wifiLevel = 2,
        cellLevel = 3,
        airplane = false,
        fgColor = BarTint.WHITE,
        eventType = eventType,
        eventVisible = eventVisible
    )

    private class FakeSink : DuoRiveSink {
        val frames = HashMap<Int, Bitmap>()

        override fun init(): String? = null
        override fun onState(v: DuoVisual, tints: Set<Int>) {}
        override fun frameFor(tint: Int): Bitmap? = frames[tint]
        override fun release() {}
    }

    private fun ring(sink: DuoRiveSink?) = DuoRiveRing(inner) { sink }

    private fun bitmap() = Bitmap.createBitmap(107, 121, Bitmap.Config.ARGB_8888)

    private fun solid(color: Int, width: Int = 107, height: Int = 121): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    private fun nonTransparent(bitmap: Bitmap): Int {
        var count = 0
        for (x in 0 until bitmap.width) {
            for (y in 0 until bitmap.height) {
                if ((bitmap.getPixel(x, y) ushr 24) != 0) count++
            }
        }
        return count
    }

    @Test
    fun `no frame falls back to the Canvas painter`() {
        val expected = bitmap()
        val actual = bitmap()
        inner.draw(Canvas(expected), 107, 121)
        ring(FakeSink()).draw(Canvas(actual), 107, 121)
        assertTrue("the Canvas painter is not blank", nonTransparent(expected) > 0)
        assertTrue("without a frame the ring is exactly the Canvas painter", expected.sameAs(actual))
        expected.recycle()
        actual.recycle()
    }

    @Test
    fun `a frame is drawn at the row seat`() {
        val sink = FakeSink()
        sink.frames[BarTint.WHITE] = solid(Color.MAGENTA)
        inner.configure(5f, 7f, false, 0f)
        val actual = bitmap()
        ring(sink).draw(Canvas(actual), 107, 121)
        assertEquals("the frame starts at the cached lock dx/dy", Color.MAGENTA, actual.getPixel(5, 7))
        assertEquals("the frame fills the seat", Color.MAGENTA, actual.getPixel(6, 8))
        assertEquals("nothing is drawn above/left of the seat", Color.TRANSPARENT, actual.getPixel(0, 0))
        actual.recycle()
    }

    @Test
    fun `an open panel skips the home host`() {
        val skipping = DuoHostRenderer(
            DuoCanvasRing(true),
            state,
            BarTint.WHITE,
            skipWhilePanelOpen = true
        )
        try {
            skipping.onState(visual())
            skipping.panelOpen = true
            val sink = FakeSink()
            sink.frames[BarTint.WHITE] = solid(Color.MAGENTA)
            val actual = bitmap()
            DuoRiveRing(skipping) { sink }.draw(Canvas(actual), 107, 121)
            assertEquals("a skipped host draws nothing", 0, nonTransparent(actual))
            actual.recycle()
        } finally {
            skipping.close()
        }
    }

    @Test
    fun `a wrong-size frame falls back to the Canvas painter`() {
        val sink = FakeSink()
        sink.frames[BarTint.WHITE] = solid(Color.MAGENTA, 50, 50)
        val expected = bitmap()
        val actual = bitmap()
        inner.draw(Canvas(expected), 107, 121)
        ring(sink).draw(Canvas(actual), 107, 121)
        assertTrue("a wrong-size frame is never drawn", expected.sameAs(actual))
        expected.recycle()
        actual.recycle()
    }

    @Test
    fun `a split row delegates to the Canvas painter`() {
        val sink = FakeSink()
        sink.frames[BarTint.WHITE] = solid(Color.MAGENTA)
        inner.configure(0f, 0f, true, 0f)
        val expected = bitmap()
        val actual = bitmap()
        inner.draw(Canvas(expected), 107, 121)
        ring(sink).draw(Canvas(actual), 107, 121)
        assertTrue(
            "split mode must draw the ring and indicators, never one Rive group",
            expected.sameAs(actual)
        )
        expected.recycle()
        actual.recycle()
    }

    @Test
    fun `a recycled frame falls back to the Canvas painter`() {
        val sink = FakeSink()
        val frame = solid(Color.MAGENTA)
        frame.recycle()
        sink.frames[BarTint.WHITE] = frame
        val expected = bitmap()
        val actual = bitmap()
        inner.draw(Canvas(expected), 107, 121)
        ring(sink).draw(Canvas(actual), 107, 121)
        assertTrue("a recycled frame is never drawn", expected.sameAs(actual))
        expected.recycle()
        actual.recycle()
    }

    /**
     * Opaque pixels inside the live-event slot (Rive's `eventGroup` rest seat). Zero means neither the
     * event art nor the normal middle occupant was painted there.
     */
    private fun inkInEventSlot(bitmap: Bitmap, visual: DuoVisual): Int {
        val k = 107f / RingGeometry.ARTBOARD_SIZE
        val s = visual.middleScale
        val cx = 107f / 2f + DuoEventArt.EVENT_SLOT_X * s * k
        val cy = 121f * RingGeometry.RING_CENTER_Y / RingGeometry.ARTBOARD_HEIGHT +
            (visual.middleY + DuoEventArt.EVENT_SLOT_Y * s) * k
        val left = (cx - 22f).toInt().coerceAtLeast(0)
        val right = (cx + 22f).toInt().coerceAtMost(bitmap.width - 1)
        val top = (cy - 22f).toInt().coerceAtLeast(0)
        val bottom = (cy + 22f).toInt().coerceAtMost(bitmap.height - 1)
        var count = 0
        for (x in left..right) {
            for (y in top..bottom) {
                if ((bitmap.getPixel(x, y) ushr 24) != 0) count++
            }
        }
        return count
    }

    @Test
    fun `an unlock event never lets the Canvas fallback paint the event art`() {
        // A live sink owns the Animated event: with no frame yet the Canvas fallback may keep the ring
        // alive, but it must leave the event slot empty (no static unlock pose).
        inner.onState(visual(eventType = LiveEventType.UNLOCK.riveId, eventVisible = true))
        val actual = bitmap()
        ring(FakeSink()).draw(Canvas(actual), 107, 121)

        assertEquals(
            "the Animated fallback must not paint the Canvas unlock pose into the slot",
            0,
            inkInEventSlot(actual, inner.visualForTest)
        )
        assertTrue("the ring still falls back so the host is never blank", nonTransparent(actual) > 0)
        actual.recycle()
    }

    @Test
    fun `a vanished Rive frame leaves the event slot empty until the next frame`() {
        inner.onState(visual(eventType = LiveEventType.UNLOCK.riveId, eventVisible = true))
        val sink = FakeSink()
        sink.frames[BarTint.WHITE] = solid(Color.MAGENTA)
        val adapter = ring(sink)
        val framed = bitmap()
        adapter.draw(Canvas(framed), 107, 121)
        assertTrue(
            "the Rive frame paints the event slot",
            inkInEventSlot(framed, inner.visualForTest) > 0
        )

        // A visual change empties the sink's frame cache. No stale bitmap may be reused: the slot is
        // empty until the next Rive frame, and no Canvas pose fills it.
        sink.frames.remove(BarTint.WHITE)
        val cleared = bitmap()
        adapter.draw(Canvas(cleared), 107, 121)
        assertEquals(
            "when the frame is gone the slot stays empty",
            0,
            inkInEventSlot(cleared, inner.visualForTest)
        )
        assertTrue("the ring still draws while the slot is empty", nonTransparent(cleared) > 0)
        framed.recycle()
        cleared.recycle()
    }
}
