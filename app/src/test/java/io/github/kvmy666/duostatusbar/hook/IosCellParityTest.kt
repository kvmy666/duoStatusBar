package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * R4A item 2: the Duo path's [SignalMapping.cellDots] table must stay pinned unchanged.
 */
class IosCellParityTest {

    @Test
    fun `duo cellDots five-bar table is unchanged`() {
        // Duo's owner table still merges the two weakest bars: raw 3 of 5 -> 3 dots (unchanged).
        assertEquals(3, SignalMapping.cellDots(3, 5))
        assertEquals(listOf(1, 1, 2, 3, 4), (0..4).map { SignalMapping.cellDots(it, 5) })
    }
}
