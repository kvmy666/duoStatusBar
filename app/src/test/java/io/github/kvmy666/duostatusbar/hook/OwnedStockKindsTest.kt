package io.github.kvmy666.duostatusbar.hook

import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R27: the airplane is hidden only while the live renderer on that surface actually draws the middle
 * airplane. Rive draws it; Canvas does not (C-10). A wrong answer here either leaves a doubled airplane
 * or blanks the indicator, so the ownership rules are pinned without a device.
 */
class OwnedStockKindsTest {

    private class FakeElement(
        override var part: DuoPart,
        override val isReady: Boolean,
        override val drawsMiddleAirplane: Boolean
    ) : DuoElement {
        // Never read by the ownership helpers; only the renderer facts matter here.
        override val ui: View get() = error("ui is not used by the ownership helpers")
        override val rendererName: String = "fake"
        override fun start(): Boolean = true
        override fun onReady(action: () -> Unit) = action()
        override fun onFailed(action: () -> Unit) {}
        override fun render(v: DuoVisual) {}
        override fun reveal(ms: Int) {}
        override fun teardown() {}
    }

    private fun rive(part: DuoPart = DuoPart.ALL, ready: Boolean = true) =
        FakeElement(part = part, isReady = ready, drawsMiddleAirplane = true)

    private fun canvas(part: DuoPart = DuoPart.ALL, ready: Boolean = true) =
        FakeElement(part = part, isReady = ready, drawsMiddleAirplane = false)

    @Test
    fun `an airplane middle on a drawing renderer owns the airplane`() {
        assertEquals(
            setOf(StockIconKind.AIRPLANE),
            ownedStockKinds(SignalMapping.MIDDLE_AIRPLANE, drawsAirplane = true)
        )
    }

    @Test
    fun `an airplane middle on Canvas owns nothing`() {
        assertTrue(
            ownedStockKinds(SignalMapping.MIDDLE_AIRPLANE, drawsAirplane = false).isEmpty()
        )
    }

    @Test
    fun `every other middle occupant owns nothing`() {
        val others = listOf(
            SignalMapping.MIDDLE_WIFI,
            SignalMapping.MIDDLE_DND,
            SignalMapping.MIDDLE_NETWORK,
            SignalMapping.MIDDLE_OFF
        )
        for (mode in others) {
            assertTrue("mode=$mode", ownedStockKinds(mode, drawsAirplane = true).isEmpty())
        }
    }

    @Test
    fun `a Rive element with part RING and no indicators does not draw the middle`() {
        assertFalse(surfaceDrawsMiddleAirplane(listOf(rive(DuoPart.RING))))
    }

    @Test
    fun `a split Rive surface draws the middle from its indicators view`() {
        val elements = listOf(rive(DuoPart.RING), rive(DuoPart.INDICATORS))
        assertTrue(surfaceDrawsMiddleAirplane(elements))
    }

    @Test
    fun `a non-ready element does not draw the middle`() {
        assertFalse(surfaceDrawsMiddleAirplane(listOf(rive(DuoPart.ALL, ready = false))))
    }

    @Test
    fun `a Canvas element never draws the middle airplane`() {
        assertFalse(surfaceDrawsMiddleAirplane(listOf(canvas(DuoPart.ALL))))
        assertFalse(surfaceDrawsMiddleAirplane(listOf(canvas(DuoPart.ALL), canvas(DuoPart.INDICATORS))))
    }
}
