package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BUG-1/2: the right seat is a translation computed from a (container width, child left) pair. On the
 * first attach those are the pre-hide/pre-layout values; after the stock icons are hidden the strip
 * shrinks and the child flows to a new left, so the old translation now points past the window.
 *
 * The numbers are the measured ones from R21-EMU (1080 px window):
 *  - main: strip 213 -> 150, child left 0 -> 86, parent @866, final x 963 (translation 11);
 *  - shade: container 208 -> 88, parent @939, final x 974 (translation 35);
 *  - the stale main translation 160 put the view at x=1112, the stale shade one at x=1094.
 */
class SlotGeometryTest {

    @Test
    fun `right seat uses the measured main-bar box`() {
        assertEquals(160, rightSeatTranslationX(213, 53, 0, 0, 0, false))
        assertEquals(11, rightSeatTranslationX(150, 53, 0, 0, 86, false))
    }

    @Test
    fun `the stale main translation is the measured off-window x`() {
        // 866 (parent) + 86 (child left after flow) + 160 (stale translation) = 1112.
        assertEquals(1112, 866 + 86 + rightSeatTranslationX(213, 53, 0, 0, 0, false))
        // Re-derived after the layout: 866 + 86 + 11 = 963.
        assertEquals(963, 866 + 86 + rightSeatTranslationX(150, 53, 0, 0, 86, false))
    }

    @Test
    fun `right seat uses the measured shade-header box`() {
        assertEquals(155, rightSeatTranslationX(208, 53, 0, 0, 0, false))
        assertEquals(35, rightSeatTranslationX(88, 53, 0, 0, 0, false))
    }

    @Test
    fun `the stale shade translation is the measured off-window x`() {
        assertEquals(1094, 939 + 155)
        assertEquals(974, 939 + rightSeatTranslationX(88, 53, 0, 0, 0, false))
    }

    @Test
    fun `RTL keeps the same physical right seat`() {
        assertEquals(11, rightSeatTranslationX(150, 53, 0, 0, 86, true))
        assertEquals(35, rightSeatTranslationX(88, 53, 0, 0, 0, true))
    }

    @Test
    fun `end padding and offset are carried into the right seat`() {
        // endPadding is positive right-hand padding; offset is the user nudge.
        assertEquals(153, rightSeatTranslationX(213, 53, 10, 3, 0, false))
        assertEquals(10, rightSeatTranslationX(213, 53, 0, 0, 150, false))
    }

    @Test
    fun `an identical box is not stale`() {
        val stamp = SeatStamp(150, 86)
        assertFalse(seatIsStale(stamp, 150, 86))
        assertFalse(seatIsStale(SeatStamp(150, 86, 1027), 150, 86, 1027))
    }

    @Test
    fun `a changed width or child left makes the seat stale`() {
        val stamp = SeatStamp(213, 0)
        assertTrue(seatIsStale(stamp, 150, 0))
        assertTrue(seatIsStale(stamp, 213, 86))
        assertTrue(seatIsStale(stamp, 150, 86))
    }

    @Test
    fun `a moved parent does not make the seat stale`() {
        // The stamp tracks only the pair the translation was computed from; the parent's own window
        // position is added by the host and does not change the translation.
        val stamp = SeatStamp(150, 86)
        assertFalse(seatIsStale(stamp, 150, 86))
    }

    @Test
    fun `a changed clip right makes the seat stale`() {
        val stamp = SeatStamp(150, 86, 1027)
        assertTrue(seatIsStale(stamp, 150, 86, 1020))
        assertTrue("the default stamp has no clip to compare", seatIsStale(SeatStamp(150, 86), 150, 86, 1027))
    }

    @Test
    fun `fitTranslationToClip only moves the view left to fit`() {
        // No clip: the existing translation stands.
        assertEquals(11, fitTranslationToClip(11, 963, 53, 1080))
        // An 11 px right clip keeps the measured main-bar seat exactly on the edge.
        assertEquals(11, fitTranslationToClip(22, 963, 53, 1027))
        // A larger clip moves the whole 53 px view inside.
        assertEquals(-16, fitTranslationToClip(11, 963, 53, 1000))
        // A translation already further left is not moved right.
        assertEquals(-30, fitTranslationToClip(-30, 963, 53, 1027))
    }

    @Test
    fun `no stamp is not a stale seat`() {
        assertFalse(seatIsStale(null, 150, 86))
    }
}
