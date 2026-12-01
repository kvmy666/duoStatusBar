package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.view.View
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
 * [IosBlockView] is one Canvas view per surface (`.pm/out-r26/design.md` §9/§10): it exposes one
 * combined accessibility node, draws only on a real state change, measures to the geometry metrics and
 * clears on teardown. It never writes layout params and never runs a frame loop (AGENTS C2).
 *
 * UNVERIFIED: no v3 device capture yet; the composed block's iPhone parity is unproven.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosBlockViewTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val tint = 0xFF000000.toInt()

    private fun sim(slot: Int, level: Int, service: IosV3Service = IosV3Service.IN_SERVICE) =
        IosV3Sim(slot = slot, subId = slot, level = level, service = service, dataSub = slot == 1)

    private fun state(
        sims: List<IosV3Sim> = listOf(sim(1, 3), sim(2, 2)),
        level: Int = 80
    ) = IosV3BlockState(
        surface = IosV3Surface.HOME,
        battery = IosV3Battery(
            level = level,
            charging = false,
            plugged = false,
            low = level <= 20,
            powerSave = false,
            status = 3
        ),
        sims = sims,
        wifi = IosV3Wifi(3, IosV3WifiState.VALIDATED),
        dataLabel = "5G",
        airplane = false,
        tint = tint
    )

    private fun metrics(state: IosV3BlockState, percentInside: Boolean = false) =
        IosBlockGeometry.measure(state, 40f, 2f, IosV3LayoutConfig(), percentInside)

    private fun measure(view: View) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
    }

    @Test
    fun `accessibility description names both SIMs and the battery percent, never a phone number`() {
        val view = IosBlockView(context)
        val state = state()
        val description = IosV3Accessibility.combined(state, percentInside = false)
        view.setBlock(state, metrics(state), lowThreshold = 20, percentInside = false)
        assertEquals(description, view.contentDescription.toString())
        assertTrue(description.contains("SIM 1"))
        assertTrue(description.contains("SIM 2"))
        assertTrue(description.contains("80 percent"))
        assertFalse(Regex("\\d{5,}").containsMatchIn(description))
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_YES, view.importantForAccessibility)
        assertFalse(view.isClickable)
        assertFalse(view.isFocusable)
    }

    @Test
    fun `the same state twice keeps the description and measured size stable`() {
        val view = IosBlockView(context)
        val state = state()
        val metrics = metrics(state)
        view.setBlock(state, metrics, lowThreshold = 20, percentInside = false)
        measure(view)
        val firstDescription = view.contentDescription.toString()
        val firstWidth = view.measuredWidth
        val firstHeight = view.measuredHeight
        view.setBlock(state, metrics, lowThreshold = 20, percentInside = false)
        measure(view)
        assertEquals(firstDescription, view.contentDescription.toString())
        assertEquals(firstWidth, view.measuredWidth)
        assertEquals(firstHeight, view.measuredHeight)
    }

    @Test
    fun `measure follows the geometry metrics`() {
        val view = IosBlockView(context)
        val metrics = metrics(state())
        view.setBlock(state(), metrics, lowThreshold = 20, percentInside = false)
        measure(view)
        assertEquals(metrics.drawWidth, view.measuredWidth)
        assertEquals(metrics.drawHeight, view.measuredHeight)
    }

    @Test
    fun `teardown clears the state metrics and description`() {
        val view = IosBlockView(context)
        val state = state()
        view.setBlock(state, metrics(state), lowThreshold = 20, percentInside = false)
        measure(view)
        view.teardown()
        assertNull(view.contentDescription)
        measure(view)
        assertEquals(0, view.measuredWidth)
        assertEquals(0, view.measuredHeight)
    }
}
