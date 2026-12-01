package io.github.kvmy666.duostatusbar.hook

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * L2-2b: the hook records the `StatusBarIconView` that delivered a tint, while the element asks for a
 * colour from its own view. This is the bridge between the two, so a per-element consumer can resolve
 * the nearest recorded surface in its own bar instead of falling back to day/night.
 *
 * Report 20261130-122727 measured three independent bars in one process - main `system_icons` (black),
 * keyguard `system_icons_container` (white) and the shade header (`shade_header_system_icons`) - so a
 * cross-bar guess would paint the keyguard element with the main bar's colour.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BarTintViewSurfaceTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    // The test thread is Robolectric's main looper, which is the only thread the tree walk runs on.
    private val activity: Activity = Robolectric.buildActivity(Activity::class.java).setup().get()

    @Before
    fun setUp() {
        BarTint.reset()
    }

    @After
    fun tearDown() {
        BarTint.reset()
    }

    /** A separate window root: a detached top-level view has no shared ancestor with another root. */
    private fun root(): FrameLayout = FrameLayout(activity)

    @Test
    fun `a child of each bar resolves its own recorded colour`() {
        val rootA = root()
        val containerA = FrameLayout(activity).also { rootA.addView(it) }
        val recordedA = View(activity)
        val probeA = View(activity)
        containerA.addView(recordedA)
        containerA.addView(probeA)

        val rootB = root()
        val containerB = FrameLayout(activity).also { rootB.addView(it) }
        val recordedB = View(activity)
        val probeB = View(activity)
        containerB.addView(recordedB)
        containerB.addView(probeB)

        assertTrue(BarTint.update(BarTint.BLACK, recordedA, 0L))
        assertTrue(BarTint.update(BarTint.WHITE, recordedB, 0L))

        assertEquals(BarTint.BLACK, BarTint.fgColor(context, probeA))
        assertEquals(BarTint.WHITE, BarTint.fgColor(context, probeB))
        // The owner/surface update still leaves the global capture empty (day fallback is black).
        assertEquals(BarTint.BLACK, BarTint.fgColor(context))
    }

    @Test
    fun `the nearest surface in the element's own bar wins over a farther one`() {
        val root = root()
        val bar = FrameLayout(activity).also { root.addView(it) }
        val near = View(activity)
        val probe = View(activity)
        bar.addView(near)
        bar.addView(probe)
        // A disagreeing surface outside this bar, sharing only the window root.
        val far = View(activity).also { root.addView(it) }

        assertTrue(BarTint.update(BarTint.WHITE, near, 0L))
        assertTrue(BarTint.update(BarTint.BLACK, far, 0L))

        assertEquals(BarTint.WHITE, BarTint.fgColor(context, probe))
    }

    @Test
    fun `an exact owner still wins`() {
        val root = root()
        val exact = View(activity)
        val other = View(activity)
        root.addView(exact)
        root.addView(other)

        assertTrue(BarTint.update(BarTint.BLACK, exact, 0L))
        assertTrue(BarTint.update(BarTint.WHITE, other, 0L))

        assertEquals(BarTint.BLACK, BarTint.fgColor(context, exact))
    }

    @Test
    fun `two disagreeing surfaces at the window root are ambiguous`() {
        val root = root()
        val first = View(activity)
        val second = View(activity)
        val probe = View(activity)
        root.addView(first)
        root.addView(second)
        root.addView(probe)

        assertTrue(BarTint.update(BarTint.BLACK, first, 0L))
        assertTrue(BarTint.update(BarTint.WHITE, second, 0L))

        // Only the window root is common and the bar disagrees: the resolution returns 0 and the
        // caller keeps the existing global/day-night fallback.
        assertEquals(0, BarTint.resolveSurfaceForTest(probe))
        assertEquals(BarTint.fgColor(context), BarTint.fgColor(context, probe))
    }

    @Test
    fun `a lone surface in the window root is not another bar's colour`() {
        val root = root()
        val ownBar = FrameLayout(activity).also { root.addView(it) }
        val recorded = View(activity).also { ownBar.addView(it) }
        // The probe is in a different bar: only the window root is shared. This is the R7/D7 case
        // where a single recorded surface used to answer for every bar in the window.
        val otherBar = FrameLayout(activity).also { root.addView(it) }
        val probe = View(activity).also { otherBar.addView(it) }

        assertTrue(BarTint.update(BarTint.WHITE, recorded, 0L))

        assertEquals(
            "a surface in another bar must not be adopted through the window root",
            0,
            BarTint.resolveSurfaceForTest(probe)
        )
        assertEquals(BarTint.fgColor(context), BarTint.fgColor(context, probe))
    }

    @Test
    fun `a bar root accepts the surface below it`() {
        // `IosResourceEngine.primeTint` passes the status-bar window root; the recorded surface is a
        // descendant of that probe, not a sibling bar, so the seed must still resolve.
        val barRoot = root()
        val recorded = View(activity).also { barRoot.addView(it) }
        assertTrue(BarTint.update(BarTint.BLACK, recorded, 0L))

        assertEquals(BarTint.BLACK, BarTint.resolveSurfaceForTest(barRoot))
    }

    @Test
    fun `three bars keep three colours and an unrecorded bar inherits none`() {
        val root = root()
        fun bar(): Pair<FrameLayout, View> {
            val bar = FrameLayout(activity).also { root.addView(it) }
            val view = View(activity).also { bar.addView(it) }
            return bar to view
        }
        val (_, first) = bar()
        val (_, second) = bar()
        val (_, third) = bar()

        assertTrue(BarTint.update(BarTint.BLACK, first, 0L))
        assertTrue(BarTint.update(BarTint.WHITE, second, 0L))

        assertEquals(BarTint.BLACK, BarTint.fgColor(context, first))
        assertEquals(BarTint.WHITE, BarTint.fgColor(context, second))
        assertEquals(0, BarTint.resolveSurfaceForTest(third))
        assertEquals(BarTint.fgColor(context), BarTint.fgColor(context, third))
    }

    @Test
    fun `a string owner behaves exactly as before`() {
        assertTrue(BarTint.update(BarTint.WHITE, "keyguard", 0L))

        // A non-View owner cannot walk a tree: it keeps the global/day-night fallback (day = black).
        assertEquals(BarTint.BLACK, BarTint.fgColor(context, "unknown-surface"))
    }

    @Test
    fun `the keyguard element in another window sees its own seed never the home record`() {
        val homeRoot = root()
        val homeIcon = ImageView(activity).apply {
            imageTintList = ColorStateList.valueOf(BarTint.WHITE)
        }
        homeRoot.addView(homeIcon)
        val homeProbe = View(activity).also { homeRoot.addView(it) }

        val keyguardRoot = root()
        val keyguardIcon = ImageView(activity).apply {
            imageTintList = ColorStateList.valueOf(BarTint.BLACK)
        }
        keyguardRoot.addView(keyguardIcon)
        val keyguardProbe = View(activity).also { keyguardRoot.addView(it) }

        BarTint.registerSurface(homeRoot)
        BarTint.registerSurface(keyguardRoot)

        assertEquals(BarTint.WHITE, BarTint.fgColor(context, homeProbe))
        assertEquals(BarTint.BLACK, BarTint.fgColor(context, keyguardProbe))
        // The strict no-cross-bar rule still holds: a probe in an unrelated tree resolves nothing.
        assertEquals(0, BarTint.resolveSurfaceForTest(View(activity)))
    }
}
