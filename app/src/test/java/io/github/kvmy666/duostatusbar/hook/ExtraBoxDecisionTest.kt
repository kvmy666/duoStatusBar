package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Finding 1: the extra ready gate must defer a not-shown slot, retry a shown failure for a bounded six
 * frames, and only then remove. This pure seam pins that decision without a context.
 */
class ExtraBoxDecisionTest {

    @Test
    fun `a proven box hides stock`() {
        assertEquals(BoxNext.HIDE, extraBoxNext(BoxFailure.OK, pending = false, frame = 0))
    }

    @Test
    fun `a pending or zero-alpha slot is deferred`() {
        assertEquals(BoxNext.DEFER, extraBoxNext(BoxFailure.ANCESTOR_GONE, pending = true, frame = 0))
        assertEquals(BoxNext.DEFER, extraBoxNext(BoxFailure.WINDOW_UNSIZED, pending = true, frame = 5))
        assertEquals(BoxNext.DEFER, extraBoxNext(BoxFailure.ALPHA0, pending = false, frame = 0))
    }

    @Test
    fun `a shown failure retries for six frames and then removes`() {
        assertEquals(BoxNext.RETRY, extraBoxNext(BoxFailure.ZERO_SIZE, pending = false, frame = 0))
        assertEquals(BoxNext.RETRY, extraBoxNext(BoxFailure.ZERO_SIZE, pending = false, frame = 5))
        assertEquals(BoxNext.REMOVE, extraBoxNext(BoxFailure.ZERO_SIZE, pending = false, frame = 6))
        assertEquals(BoxNext.REMOVE, extraBoxNext(BoxFailure.DETACHED, pending = false, frame = 6))
    }
}
