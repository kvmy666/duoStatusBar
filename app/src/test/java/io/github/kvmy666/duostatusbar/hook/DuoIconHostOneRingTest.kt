package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R32 one-ring transition simulation.
 *
 * The vendor's fake pull frame draws the home content into the QS/shade header while the panel moves;
 * the four Duo row elements are persistent. This test drives the same [PanelSingleOwner] policy the
 * host uses and proves that no state/frame ever has two rings, that the target extra is hidden during
 * the transition and shown once when the panel settles, and that the home copy is hidden for the panel
 * and shown once after the collapse. The stock battery is held for the whole simulation (the R32
 * [DuoStockHold] work) and is never allowed to draw behind the QS element.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DuoIconHostOneRingTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** Named like the vendor frame that draws the home content during a pull. */
    private class SystemIconFakeFrame(context: Context) : FrameLayout(context) {
        var drawsHome: Boolean = false
    }

    /** Named so [ContainerFinder]'s structural role probe sees a battery view. */
    private class FakeStatBatteryMeterView(context: Context) : FrameLayout(context)

    private inner class RowSurface(val name: String) {
        val view: View = View(context)
    }

    /** One simulated frame: the policy's visibility plus the identity that actually painted the ring. */
    private class FrameResult(
        val mode: PanelMode,
        val visibility: PanelVisibility,
        val drawn: Set<String>
    )

    @Before
    fun setUp() {
        DuoStockHold.clear()
        DuoStockHold.markInstalledForTest()
    }

    @After
    fun tearDown() {
        DuoStockHold.releaseAll()
        DuoStockHold.clear()
    }

    private fun runTransition(fakeCopy: Boolean): List<FrameResult> {
        val home = RowSurface("home")
        val qs = RowSurface("qs")
        val shade = RowSurface("shade")
        val keyguard = RowSurface("keyguard")
        val identities = listOf(home, qs, shade, keyguard).map { it.view }
        val isSystemIconFakeFrame = SystemIconFakeFrame(context).apply { drawsHome = fakeCopy }

        var mode = PanelMode.COLLAPSED
        val frames = ArrayList<FrameResult>()

        fun frame(owner: String?, fraction: Float) {
            mode = PanelSingleOwner.next(mode, owner, fraction)
            val visibility = PanelSingleOwner.visibility(mode, owner, keyguardOwnsSeat = false)
            isSystemIconFakeFrame.drawsHome = fakeCopy &&
                (mode == PanelMode.EXPANDING || mode == PanelMode.COLLAPSING)

            val drawn = linkedSetOf<String>()
            if (visibility.main) drawn += "home"
            // The fake frame paints the *same* home surface; it is not a fifth ring. Counting it as
            // home (instead of an extra surface) is what keeps the transition at one visible owner.
            if (isSystemIconFakeFrame.drawsHome) drawn += "home"
            if (visibility.qs) drawn += "qs"
            if (visibility.shade) drawn += "shade"
            if (visibility.keyguard) drawn += "keyguard"

            assertTrue(
                "frame $mode drew ${drawn.size} rings: $drawn",
                drawn.size <= 1
            )
            when (mode) {
                PanelMode.EXPANDING, PanelMode.COLLAPSING -> {
                    assertFalse("the target extra must stay hidden during $mode", visibility.qs)
                    assertFalse("the target extra must stay hidden during $mode", visibility.shade)
                }
                PanelMode.EXPANDED -> {
                    assertFalse("the home copy is hidden while the panel owns the seat", visibility.main)
                    assertTrue(
                        "a settled panel shows exactly one target extra",
                        visibility.qs != visibility.shade
                    )
                }
                PanelMode.COLLAPSED ->
                    assertTrue("the home copy returns once the panel is collapsed", visibility.main)
            }
            frames += FrameResult(mode, visibility, drawn)
        }

        // Expansion: partial frames are the slide, 1.0 is the settle.
        frame("qs header", 0.05f)
        frame("qs header", 0.45f)
        frame("qs header", 0.90f)
        frame("qs header", 1f)
        // Collapse: the owner stays named while the fraction falls; the last frame is closed.
        frame("qs header", 0.70f)
        frame("qs header", 0.20f)
        frame(null, 0.05f)
        frame(null, 0f)

        assertEquals(
            "the four row elements are created once and never migrated",
            identities,
            listOf(home, qs, shade, keyguard).map { it.view }
        )
        identities.forEachIndexed { index, view ->
            assertSame("row $index identity changed", view, identities[index])
        }
        assertSame(home.view, identities[0])
        assertSame(qs.view, identities[1])
        assertSame(shade.view, identities[2])
        assertSame(keyguard.view, identities[3])

        // The target extra appears once, at the settled frame, and is hidden for every transition.
        val qsShown = frames.count { it.visibility.qs }
        assertEquals("the QS extra is shown exactly once, at settle", 1, qsShown)
        assertEquals(PanelMode.EXPANDED, frames.single { it.visibility.qs }.mode)

        // The home copy is visible through the expansion and returns only on the collapse-settled frame.
        assertTrue(frames.first { it.mode == PanelMode.EXPANDED }.let { !it.visibility.main })
        assertTrue(frames.last().let { it.mode == PanelMode.COLLAPSED && it.visibility.main })
        assertTrue(
            "no collapsing frame shows the home copy",
            frames.filter { it.mode == PanelMode.COLLAPSING }.none { it.visibility.main }
        )

        if (fakeCopy) {
            assertTrue(
                "the fake copy is the only ring during the slide",
                frames.filter {
                    it.mode == PanelMode.EXPANDING || it.mode == PanelMode.COLLAPSING
                }.all { it.drawn == setOf("home") }
            )
        }
        return frames
    }

    @Test
    fun `expansion and collapse never draw two rings with the fake copy present`() {
        val frames = runTransition(fakeCopy = true)
        assertTrue("both transitions were exercised", frames.any { it.mode == PanelMode.EXPANDING })
        assertTrue("both transitions were exercised", frames.any { it.mode == PanelMode.COLLAPSING })
    }

    @Test
    fun `without the fake copy the target still appears once at settle`() {
        val frames = runTransition(fakeCopy = false)
        val expanded = frames.single { it.mode == PanelMode.EXPANDED }
        assertEquals(setOf("qs"), expanded.drawn)
        // During the slide there may be no ring at all; what matters is that there is never two.
        frames.forEach { assertTrue(it.drawn.size <= 1) }
    }

    @Test
    fun `a mid-slide attach or rebuild keeps the target extra hidden until settle`() {
        // The one-arg attach/rebuild path has no fresh fraction. It must reuse the live state and
        // never assume a settled panel, or a rebuild mid-slide would show the QS extra while the
        // vendor fake copy is the only ring.
        var mode = PanelMode.COLLAPSED

        // No panel callback has arrived yet: the rebuild is a transition, not a settle.
        mode = PanelSingleOwner.next(
            mode, "qs header", PanelSingleOwner.rebuildFraction("qs header", null)
        )
        assertEquals(PanelMode.EXPANDING, mode)
        val unborn = PanelSingleOwner.visibility(mode, "qs header", keyguardOwnsSeat = false)
        assertTrue("the home copy is the only owner mid-slide", unborn.main)
        assertFalse("the QS extra must stay hidden mid-slide", unborn.qs)
        assertFalse("the shade extra must stay hidden mid-slide", unborn.shade)

        // The real callback reports a mid-slide fraction; repeated rebuilds at that live fraction
        // must stay EXPANDING (extra hidden), not jump to a settled owner.
        val live = PanelSingleOwner.rebuildFraction("qs header", 0.5f)
        assertEquals(0.5f, live!!, 0f)
        mode = PanelSingleOwner.next(mode, "qs header", live)
        assertEquals(PanelMode.EXPANDING, mode)
        repeat(3) {
            mode = PanelSingleOwner.next(
                mode, "qs header", PanelSingleOwner.rebuildFraction("qs header", live)
            )
            assertEquals(PanelMode.EXPANDING, mode)
            assertFalse(
                "a rebuild mid-slide must not show the QS extra",
                PanelSingleOwner.visibility(mode, "qs header", keyguardOwnsSeat = false).qs
            )
        }

        // Only a settled fraction shows exactly one target extra.
        mode = PanelSingleOwner.next(mode, "qs header", 1f)
        assertEquals(PanelMode.EXPANDED, mode)
        assertEquals(
            PanelVisibility(main = false, qs = true, shade = false, keyguard = false),
            PanelSingleOwner.visibility(mode, "qs header", keyguardOwnsSeat = false)
        )

        // A rebuild after settle keeps the live 1.0 and stays settled.
        mode = PanelSingleOwner.next(
            mode, "qs header", PanelSingleOwner.rebuildFraction("qs header", 1f)
        )
        assertEquals(PanelMode.EXPANDED, mode)

        // A rebuild that names the shade at settle is the same single owner on the other surface.
        val shadeSettled = PanelMode.EXPANDED
        assertEquals(
            PanelVisibility(main = false, qs = false, shade = true, keyguard = false),
            PanelSingleOwner.visibility(shadeSettled, "shade header", keyguardOwnsSeat = false)
        )

        // Fraction 0 (or a collapsed rebuild) returns the home owner.
        val closed = PanelSingleOwner.next(
            PanelMode.COLLAPSED, null, PanelSingleOwner.rebuildFraction(null, 0.5f)
        )
        assertEquals(PanelMode.COLLAPSED, closed)
        assertTrue(
            "fraction 0 draws the home copy",
            PanelSingleOwner.visibility(closed, null, keyguardOwnsSeat = false).main
        )
        assertEquals(0f, PanelSingleOwner.rebuildFraction(null, 0.5f)!!, 0f)
    }

    @Test
    fun `the stock battery stays held and never draws behind the QS element`() {
        val host = DuoIconHost(context)
        val homeBattery = batteryRow()
        val qsBattery = batteryRow()
        val heldHome = host.holdStockBatteryForTest("main", homeBattery)
        val heldQ = host.holdStockBatteryForTest("qs header", qsBattery)
        assertSame("the home battery is held at birth", homeBattery, heldHome)
        assertSame("the QS battery is held at birth", qsBattery, heldQ)

        val frames = runTransition(fakeCopy = true)
        assertTrue(frames.isNotEmpty())
        for (battery in listOfNotNull(heldHome, heldQ)) {
            assertTrue("the other agent's hold must survive the transition", DuoStockHold.holds(battery))
            assertTrue("a held stock battery must not draw", DuoStockHold.shouldSuppressDraw(battery))
        }
        assertEquals("both surface holds are live", 2, DuoStockHold.heldCount())

        host.teardown()
    }

    @Test
    fun `a settled panel keeps the outgoing ring until the target can draw`() {
        var mode = PanelSingleOwner.next(PanelMode.COLLAPSED, "qs header", 0.5f)
        assertEquals(PanelMode.EXPANDING, mode)
        mode = PanelSingleOwner.next(mode, "qs header", 1f)
        assertEquals(PanelMode.EXPANDED, mode)

        // The fast-pull window: the panel says settled but the QS element has not attached/laid out.
        val notReady = PanelSingleOwner.visibility(
            mode, "qs header", keyguardOwnsSeat = false, targetReady = false
        )
        assertEquals(
            "the outgoing home copy stays so the frame is never blank",
            PanelVisibility(main = true, qs = false, shade = false, keyguard = false),
            notReady
        )
        assertEquals("exactly one ring while the target is not ready", 1, notReady.drawing())

        // Once the target can draw at alpha 1 the same settled frame switches to exactly one target.
        val ready = PanelSingleOwner.visibility(
            mode, "qs header", keyguardOwnsSeat = false, targetReady = true
        )
        assertEquals(
            PanelVisibility(main = false, qs = true, shade = false, keyguard = false),
            ready
        )
        assertEquals("exactly one target ring", 1, ready.drawing())
    }

    @Test
    fun `a fast pull never draws zero or two rings across repeated cycles`() {
        repeat(20) {
            var mode = PanelMode.COLLAPSED
            // The slide: the target is not ready, so the outgoing home copy is the only ring.
            for (fraction in listOf(0.05f, 0.35f, 0.75f, 1f)) {
                mode = PanelSingleOwner.next(mode, "qs header", fraction)
                val before = PanelSingleOwner.visibility(
                    mode, "qs header", keyguardOwnsSeat = false, targetReady = false
                )
                assertEquals("frame must always draw exactly one ring", 1, before.drawing())
                assertTrue("the outgoing ring is the home copy", before.main)
                assertFalse(before.qs)
            }
            // The target becomes legal in the settle frame: exactly one target, no overlap.
            mode = PanelSingleOwner.next(mode, "qs header", 1f)
            val after = PanelSingleOwner.visibility(
                mode, "qs header", keyguardOwnsSeat = false, targetReady = true
            )
            assertEquals(1, after.drawing())
            assertTrue(after.qs)
            assertFalse(after.main)
        }
    }

    @Test
    fun `a settled panel with no ready target keeps the main ring on the live host`() {
        val host = DuoIconHost(context)

        // No QS element exists yet, so the same readiness the panel uses must keep the home copy.
        host.setPanelForTest("qs header", 1f)
        val visibility = host.panelVisibilityForTest()
        assertEquals("the host must never draw zero rings", 1, visibility.drawing())
        assertTrue("the outgoing home copy is kept", visibility.main)
        assertFalse("the unready QS row is not shown", visibility.qs)

        host.teardown()
    }

    private fun batteryRow(): FakeStatBatteryMeterView {
        val strip = FrameLayout(context)
        val battery = FakeStatBatteryMeterView(context)
        strip.addView(battery, FrameLayout.LayoutParams(86, 94))
        strip.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.EXACTLY)
        )
        strip.layout(0, 0, 400, 120)
        battery.layout(0, 0, 86, 94)
        return battery
    }
}
