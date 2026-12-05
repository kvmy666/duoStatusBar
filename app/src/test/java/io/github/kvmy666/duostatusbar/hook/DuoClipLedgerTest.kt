package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.graphics.Rect
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R36b-P2b (home) proof for the Duo clip ledger: the pure ink box and clip extension, and the exact
 * save/restore of the vendor's clip flags/rect on registration and release.
 *
 * The R36-P2f overlap force is P2d work and stays disabled here (the ledger only clears the ancestor
 * clip flags in this phase), so the overlap assertions are not part of this phase.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DuoClipLedgerTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun headerWithHost(
        clip: Rect?,
        rowTop: Int = 30,
        rowLeft: Int = 0
    ): Triple<FrameLayout, FrameLayout, View> {
        val header = FrameLayout(context)
        header.clipBounds = clip
        val row = FrameLayout(context)
        val host = View(context)
        header.addView(row)
        row.addView(host)
        header.layout(0, 0, 1272, 141)
        row.layout(rowLeft, rowTop, 1272, rowTop + 121)
        host.layout(0, 0, 107, 121)
        return Triple(header, row, host)
    }

    @Test
    fun `ink box matches the ring constants and the host box`() {
        val box = RingGeometry.inkBoxPx(107, 121)
        assertEquals(4.0125f, box[0], 0.01f)
        assertEquals(19.4647f, box[1], 0.01f)
        assertEquals(102.9875f, box[2], 0.01f)
        assertEquals(118.4397f, box[3], 0.01f)
    }

    @Test
    fun `extension includes the ink and keeps the vendor top`() {
        val ink = RingGeometry.inkBoxPx(107, 121)
        assertEquals(
            Rect(0, 0, 1272, 149),
            DuoClipExtension.extend(Rect(0, 0, 1272, 141), ink, 1078, 30)
        )
        assertEquals(
            "the top stays 60 even though the ink starts at 49",
            Rect(0, 60, 1272, 149),
            DuoClipExtension.extend(Rect(0, 60, 1272, 141), ink, 1078, 30)
        )
        assertEquals(
            "a side overflow grows the right edge, never the top",
            Rect(0, 0, 1181, 149),
            DuoClipExtension.extend(Rect(0, 0, 1100, 141), ink, 1078, 30)
        )
        assertNull(
            "an empty rect is never extended",
            DuoClipExtension.extend(Rect(0, 0, 0, 0), ink, 1078, 30)
        )
        assertNull(
            "a rect that already contains the ink is left alone",
            DuoClipExtension.extend(Rect(-10, -10, 2000, 2000), ink, 0, 0)
        )
    }

    @Test
    fun `registration extends the current clip and release restores it exactly`() {
        val (header, _, host) = headerWithHost(Rect(0, 0, 1272, 141))
        header.clipChildren = true
        header.clipToPadding = true
        val ledger = DuoClipLedger()
        ledger.markHookActiveForTest()

        ledger.acquire(host, 107, 121)

        assertEquals(Rect(0, 0, 1272, 149), header.clipBounds)
        assertFalse("R-CLIP still clears clipChildren", header.clipChildren)
        assertFalse("R-CLIP still clears clipToPadding", header.clipToPadding)

        ledger.release(host)

        assertEquals("the vendor rect returns verbatim", Rect(0, 0, 1272, 141), header.clipBounds)
        assertTrue(header.clipChildren)
        assertTrue(header.clipToPadding)
    }

    @Test
    fun `a vendor update while live is extended and its own original restored on leave`() {
        val (header, _, host) = headerWithHost(Rect(0, 0, 1272, 141))
        val ledger = DuoClipLedger()
        ledger.markHookActiveForTest()
        ledger.acquire(host, 107, 121)

        val vendor = Rect(0, 0, 1272, 120)
        val extended = ledger.onVendorSetClipBounds(header, vendor)

        assertEquals(Rect(0, 0, 1272, 149), extended)
        ledger.release(host)

        assertEquals(
            "the vendor's LAST rect is restored, not the one at registration",
            Rect(0, 0, 1272, 120),
            header.clipBounds
        )
    }

    @Test
    fun `a null vendor clip while live is restored exactly`() {
        val (header, _, host) = headerWithHost(Rect(0, 0, 1272, 141))
        val ledger = DuoClipLedger()
        ledger.markHookActiveForTest()
        ledger.acquire(host, 107, 121)

        assertNull("a null vendor rect is not extended", ledger.onVendorSetClipBounds(header, null))
        ledger.release(host)

        assertNull("the ledger restores the vendor's null clip exactly", header.clipBounds)
    }

    @Test
    fun `ancestor offset and drawing translation shape the extended bottom`() {
        val (header, _, host) = headerWithHost(Rect(0, 0, 1272, 141), rowTop = 30, rowLeft = 10)
        val ledger = DuoClipLedger()
        ledger.markHookActiveForTest()

        ledger.acquire(host, 107, 121) { floatArrayOf(5f, -3f) }

        // ink bottom 118.4397 + ancestor offset 30 + dy -3 = 145.4397 -> ceil 146.
        assertEquals(Rect(0, 0, 1272, 146), header.clipBounds)
        assertEquals("the top is the vendor's 0", 0, header.clipBounds!!.top)
    }

    @Test
    fun `views outside the ledger are never touched`() {
        val ledger = DuoClipLedger()
        val other = View(context)
        other.clipBounds = Rect(1, 1, 5, 5)

        assertNull(ledger.onVendorSetClipBounds(other, Rect(0, 0, 9, 9)))
        assertEquals(Rect(1, 1, 5, 5), other.clipBounds)
    }

    @Test
    fun `shared ancestors restore when the last host leaves`() {
        val header = FrameLayout(context)
        header.clipBounds = Rect(0, 0, 1272, 141)
        val row1 = FrameLayout(context)
        val row2 = FrameLayout(context)
        val host1 = View(context)
        val host2 = View(context)
        header.addView(row1)
        header.addView(row2)
        row1.addView(host1)
        row2.addView(host2)
        header.layout(0, 0, 1272, 300)
        row1.layout(0, 30, 1272, 151)
        row2.layout(0, 30, 1272, 151)
        host1.layout(0, 0, 107, 121)
        host2.layout(0, 0, 107, 121)
        val ledger = DuoClipLedger()
        ledger.markHookActiveForTest()

        ledger.acquire(host1, 107, 121)
        ledger.acquire(host2, 107, 121)
        assertEquals(Rect(0, 0, 1272, 149), header.clipBounds)

        ledger.release(host1)
        assertEquals(
            "the shared ancestor stays extended for the remaining host",
            Rect(0, 0, 1272, 149),
            header.clipBounds
        )

        ledger.release(host2)
        assertEquals("the vendor rect returns with the last host", Rect(0, 0, 1272, 141), header.clipBounds)
    }

    @Test
    fun `F2 forces overlapping rendering off for an overflowing ancestor and restores it`() {
        val (header, _, host) = headerWithHost(Rect(0, 0, 1272, 141), rowTop = 30)
        header.forceHasOverlappingRendering(true)
        val other = FrameLayout(context)
        other.forceHasOverlappingRendering(true)
        other.layout(0, 0, 1272, 141)
        val ledger = DuoClipLedger()
        ledger.markHookActiveForTest()
        ledger.enableOverlap()

        ledger.acquire(host, 107, 121)

        assertFalse(
            "an overflowing registered ancestor opts out of the alpha bounds clip",
            header.hasOverlappingRendering
        )
        assertTrue("an unregistered ancestor is never touched", other.hasOverlappingRendering)

        ledger.release(host)

        assertTrue("the effective value is restored verbatim", header.hasOverlappingRendering)
        assertTrue(other.hasOverlappingRendering)
    }

    @Test
    fun `F2 leaves a fitting host's ancestor overlap flag alone`() {
        val header = FrameLayout(context)
        header.forceHasOverlappingRendering(true)
        val row = FrameLayout(context)
        val host = View(context)
        header.addView(row)
        row.addView(host)
        header.layout(0, 0, 1272, 400)
        row.layout(0, 30, 1272, 151)
        host.layout(0, 0, 107, 121)
        val ledger = DuoClipLedger()
        ledger.markHookActiveForTest()
        ledger.enableOverlap()

        ledger.acquire(host, 107, 121)
        assertTrue("no overflow -> no write", header.hasOverlappingRendering)

        ledger.release(host)
        assertTrue(header.hasOverlappingRendering)
    }

    @Test
    fun `F2 and D2 coexist on the same registered ancestor`() {
        val (header, _, host) = headerWithHost(Rect(0, 0, 1272, 141), rowTop = 30)
        header.forceHasOverlappingRendering(true)
        val ledger = DuoClipLedger()
        ledger.markHookActiveForTest()
        ledger.enableOverlap()

        ledger.acquire(host, 107, 121)
        assertEquals("D2 still extends the vendor clip", Rect(0, 0, 1272, 149), header.clipBounds)
        assertFalse("F2 still forces overlap off", header.hasOverlappingRendering)

        val vendor = Rect(0, 0, 1272, 120)
        assertEquals(
            "a live vendor clip update is still extended while F2 is on",
            Rect(0, 0, 1272, 149),
            ledger.onVendorSetClipBounds(header, vendor)
        )

        ledger.release(host)
        assertEquals("D2 restores the vendor's last original rect", Rect(0, 0, 1272, 120), header.clipBounds)
        assertTrue("F2 restores the saved overlap flag", header.hasOverlappingRendering)
    }

    @Test
    fun `without the hook active no clip is written`() {
        val (header, _, host) = headerWithHost(Rect(0, 0, 1272, 141))
        val ledger = DuoClipLedger()

        ledger.acquire(host, 107, 121)

        assertEquals(
            "the ledger must not touch clipBounds before the hook is live",
            Rect(0, 0, 1272, 141),
            header.clipBounds
        )
    }
}
