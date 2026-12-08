package io.github.kvmy666.duostatusbar.hook

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R27-A1: every surface seeds its own tint from the icons it actually shows.
 *
 * The emulator defect was that only `surface=home` carried a tint fact; keyguard/shade/QS reported
 * `source=none`. The rule is "Duo's foreground is the tint the system gives that surface's own icons,
 * observed per surface" - so a surface that never delivers a callback must still be seeded from its
 * stock icon views, and a callback on any of its icons must update its own fact.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BarTintSurfaceSeedTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val activity: Activity = Robolectric.buildActivity(Activity::class.java).setup().get()

    @Before
    fun setUp() {
        BarTint.reset()
        BarTint.setClockForTest { 0L }
    }

    @After
    fun tearDown() {
        BarTint.reset()
        BarTint.setClockForTest { System.nanoTime() / 1_000_000L }
    }

    private fun rootWithTint(color: Int): Pair<FrameLayout, ImageView> {
        val root = FrameLayout(activity)
        val icon = ImageView(activity).apply { imageTintList = ColorStateList.valueOf(color) }
        root.addView(icon)
        return root to icon
    }

    @Test
    fun `a white keyguard strip seeds white on a day configuration`() {
        val (root, _) = rootWithTint(BarTint.WHITE)
        val probe = View(activity).also { root.addView(it) }

        BarTint.seedSurface(root)

        assertEquals(BarTint.WHITE, BarTint.fgColor(context, probe))
        // The day configuration would otherwise choose black; the seed must win.
        assertNotEquals(BarTint.BLACK, BarTint.fgColor(context, probe))
    }

    @Test
    fun `home and keyguard keep different seeds`() {
        val (home, _) = rootWithTint(BarTint.BLACK)
        val (keyguard, _) = rootWithTint(BarTint.WHITE)
        val homeProbe = View(activity).also { home.addView(it) }
        val keyguardProbe = View(activity).also { keyguard.addView(it) }

        BarTint.registerSurface(home)
        BarTint.registerSurface(keyguard)

        assertEquals(BarTint.BLACK, BarTint.fgColor(context, homeProbe))
        assertEquals(BarTint.WHITE, BarTint.fgColor(context, keyguardProbe))
    }

    @Test
    fun `the seeder reads an image tint list`() {
        val (root, _) = rootWithTint(BarTint.WHITE)
        assertEquals(BarTint.WHITE, BarTint.readSurfaceTint(root))
    }

    @Test
    fun `the seeder reads a text view colour`() {
        val root = FrameLayout(activity)
        root.addView(TextView(activity).apply { setTextColor(BarTint.WHITE) })
        assertEquals(BarTint.WHITE, BarTint.readSurfaceTint(root))
    }

    @Test
    fun `the seeder reads a drawable colour filter`() {
        val root = FrameLayout(activity)
        val drawable = ColorDrawable(0x00000000).apply {
            colorFilter = PorterDuffColorFilter(BarTint.WHITE, PorterDuff.Mode.SRC_IN)
        }
        root.addView(ImageView(activity).apply { setImageDrawable(drawable) })
        assertEquals(BarTint.WHITE, BarTint.readSurfaceTint(root))
    }

    @Test
    fun `the seeder reads getIconColor by reflection`() {
        val root = FrameLayout(activity)
        root.addView(IconColorView(activity, BarTint.WHITE))
        assertEquals(BarTint.WHITE, BarTint.readSurfaceTint(root))
    }

    @Test
    fun `an unreadable strip keeps the day or night fallback`() {
        val root = FrameLayout(activity)
        root.addView(View(activity))
        val probe = View(activity).also { root.addView(it) }

        BarTint.seedSurface(root)

        assertEquals(0, BarTint.readSurfaceTint(root))
        assertEquals(BarTint.fgColor(context), BarTint.fgColor(context, probe))
        assertEquals(BarTint.BLACK, BarTint.fgColor(context, probe))
    }

    @Test
    fun `a registered surface resolves from its root when the element sits in an overlay parent`() {
        val (root, _) = rootWithTint(BarTint.WHITE)
        val overlay = FrameLayout(activity).also { root.addView(it) }
        val probe = View(activity).also { overlay.addView(it) }

        BarTint.registerSurface(root)

        assertEquals(BarTint.WHITE, BarTint.fgColor(context, probe))
    }

    @Test
    fun `a seeded surface still updates from a status icon callback`() {
        val (root, icon) = rootWithTint(BarTint.WHITE)
        val probe = View(activity).also { root.addView(it) }
        BarTint.registerSurface(root)
        assertEquals(BarTint.WHITE, BarTint.fgColor(context, probe))

        val observation = BarTint.observationOf(
            arrayOf<Any?>(arrayListOf<Any>(1), 0.5f, BarTint.BLACK),
            "onDarkChanged"
        )
        BarTint.update(BarTint.BLACK, icon, 0L, observation)
        BarTint.update(BarTint.BLACK, icon, 1000L, observation)

        assertEquals(BarTint.BLACK, BarTint.fgColor(context, probe))
    }

    @Test
    fun `a callback on an icon under a registered root updates the root fact`() {
        val (root, icon) = rootWithTint(BarTint.WHITE)
        BarTint.registerSurface(root)

        val observation = BarTint.observationOf(
            arrayOf<Any?>(arrayListOf<Any>(1), 0.5f, BarTint.BLACK),
            "onDarkChanged"
        )
        BarTint.update(BarTint.BLACK, icon, 0L, observation)
        BarTint.update(BarTint.BLACK, icon, 1000L, observation)

        val fact = BarTint.diagnosticSnapshot().firstOrNull { it.owner === root }
        assertNotNull("the registered root must have its own fact", fact)
        assertEquals(BarTint.BLACK, fact!!.color)
        assertEquals("onDarkChanged", fact.source)
    }

    @Test
    fun `a seed records a seed observation`() {
        val (root, _) = rootWithTint(BarTint.WHITE)
        BarTint.seedSurface(root)

        val fact = BarTint.diagnosticSnapshot().firstOrNull { it.owner === root }
        assertNotNull(fact)
        assertEquals("seed", fact!!.source)
        assertEquals(BarTint.WHITE, fact.rawColor)
        assertEquals("-", fact.intensity)
        assertEquals(0, fact.areas)
    }

    @Test
    fun `a panel edge reseed reads the new tint and the class lookup stays warm`() {
        // R34 fix 3: the reseed skip froze a stale tint when the vendor changed the stock icon colour
        // without a commit the key could see. A panel edge must always re-read the surface.
        // R41-C U9: the reseed is measured-gated, so the surface must be a measured (visible) root.
        val root = MeasuredRoot(activity)
        val leaf = MutableIconColorLeaf(activity, BarTint.WHITE)
        root.addView(leaf)
        val probe = View(activity).also { root.addView(it) }
        root.layoutTo(200, 40)
        BarTint.registerSurface(root)
        assertEquals(BarTint.WHITE, BarTint.fgColor(context, probe))

        // Warm the per-Class getIconColor lookup; repeated reads must not scan again.
        assertEquals(BarTint.WHITE, BarTint.readSurfaceTint(root))
        val warmScans = BarTint.iconColorScanCountForTest()
        repeat(20) { assertEquals(BarTint.WHITE, BarTint.readSurfaceTint(root)) }
        assertEquals(
            "a warm positive class must not scan again",
            warmScans,
            BarTint.iconColorScanCountForTest()
        )

        leaf.color = BarTint.BLACK
        BarTint.reseedRegisteredSurfaces()

        assertEquals(
            "a panel-edge reseed must read the committed colour",
            BarTint.BLACK,
            BarTint.fgColor(context, probe)
        )
        assertEquals(
            "the reseed reuses the cached Class lookup",
            warmScans,
            BarTint.iconColorScanCountForTest()
        )
    }

    private class IconColorView(context: Context, private val color: Int) : View(context) {
        @Suppress("unused")
        fun getIconColor(): Int = color
    }

    /** R41-C U9: a surface root reported as visible/measured, so the visible-gated reseed runs. */
    private class MeasuredRoot(context: Context) : FrameLayout(context) {
        override fun isAttachedToWindow(): Boolean = true

        override fun isShown(): Boolean = true

        fun layoutTo(width: Int, height: Int) {
            measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, width, height)
        }
    }

    /** A stock icon whose colour can change, for the panel-edge reseed proof. */
    private class MutableIconColorLeaf(context: Context, var color: Int) : View(context) {
        @Suppress("unused")
        fun getIconColor(): Int = color
    }

    /** The measured shape: the getter lives on a superclass, not the concrete view class. */
    private open class IconColorBase(context: Context, private val color: Int) : View(context) {
        @Suppress("unused")
        fun getIconColor(): Int = color
    }

    private class IconColorLeaf(context: Context, color: Int) : IconColorBase(context, color)

    // A2 proof: `reseedRegisteredSurfaces` -> `readSurfaceTint` -> `iconColor` used a fresh
    // `getDeclaredMethod` per superclass on every call; the positive and negative are now cached per
    // concrete Class, so a warm reseed makes no further `declaredMethods` reads and never throws.
    @Test
    fun `getIconColor reflection is cached per class after the first read`() {
        BarTint.reset()

        val root = FrameLayout(activity)
        root.addView(IconColorLeaf(activity, BarTint.WHITE))
        assertEquals(BarTint.WHITE, BarTint.readSurfaceTint(root))
        val warm = BarTint.iconColorScanCountForTest()
        assertTrue("the first read must walk the class hierarchy", warm > 0)
        repeat(50) { assertEquals(BarTint.WHITE, BarTint.readSurfaceTint(root)) }
        assertEquals(
            "a warm positive class must not scan again",
            warm,
            BarTint.iconColorScanCountForTest()
        )

        val plain = FrameLayout(activity)
        plain.addView(View(activity))
        assertEquals(0, BarTint.readSurfaceTint(plain))
        val afterPlainWarm = BarTint.iconColorScanCountForTest()
        repeat(50) {
            assertEquals(0, BarTint.readSurfaceTint(plain))
            assertEquals(BarTint.WHITE, BarTint.readSurfaceTint(root))
        }
        assertEquals(
            "a cached negative class must not scan again",
            afterPlainWarm,
            BarTint.iconColorScanCountForTest()
        )
    }
}
