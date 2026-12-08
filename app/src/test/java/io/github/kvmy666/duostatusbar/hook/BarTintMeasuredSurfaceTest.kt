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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R41-C U9: a surface seeds its tint only from its own measured stock icons.
 *
 * Field evidence (2.2.2): S9380 seeded the keyguard from its own hidden icons (the keyguard host was
 * `BatteryMeterView#battery 0x0` with draw=0), and a day/night fallback was counted as a commit. The
 * rule is: a hidden/unmeasured surface is PENDING (no commit, no fact), and only a real commit on a
 * measured surface can produce a mismatch.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BarTintMeasuredSurfaceTest {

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

    /** A surface root whose measured state the test controls directly, like the other hook tests. */
    private class MeasuredRoot(context: Context) : FrameLayout(context) {
        var attached = true
        var shown = true

        override fun isAttachedToWindow(): Boolean = attached

        override fun isShown(): Boolean = shown

        fun layoutTo(width: Int, height: Int) {
            measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, width, height)
        }
    }

    private fun surface(color: Int, measured: Boolean = true): Pair<MeasuredRoot, ImageView> {
        val root = MeasuredRoot(activity).apply {
            attached = measured
            shown = measured
            layoutTo(200, 40)
        }
        val icon = ImageView(activity).apply { imageTintList = ColorStateList.valueOf(color) }
        root.addView(icon)
        return root to icon
    }

    private fun factFor(root: View): TintFact =
        BarTint.diagnosticSnapshot().first { it.owner === root }

    private fun snapshotHas(root: View): Boolean =
        BarTint.diagnosticSnapshot().any { it.owner === root }

    @Test
    fun `a hidden surface registers without a fact`() {
        // S9380: the keyguard was hidden at birth (0x0 host); it must stay PENDING, not seed.
        val (root, _) = surface(BarTint.WHITE, measured = false)

        assertFalse(BarTint.seedSurfaceIfVisible(root, force = true))
        assertFalse(BarTint.registerSurfaceIfVisible(root))
        assertFalse("a hidden surface must have no tint fact", snapshotHas(root))
    }

    @Test
    fun `a visible surface seeds one fact from its own stock`() {
        val (root, _) = surface(BarTint.WHITE)

        assertTrue(BarTint.registerSurfaceIfVisible(root))

        val fact = factFor(root)
        assertEquals("seed", fact.source)
        assertEquals(BarTint.WHITE, fact.color)
        assertEquals(BarTint.WHITE, fact.rawColor)
        assertTrue("a seed from a measured surface is measured", fact.measured)
    }

    @Test
    fun `home keyguard and shade keep their own facts and a callback changes only its own`() {
        val (home, homeIcon) = surface(BarTint.BLACK)
        val (keyguard, _) = surface(BarTint.WHITE)
        val (shade, _) = surface(BarTint.BLACK)

        assertTrue(BarTint.registerSurfaceIfVisible(home))
        assertTrue(BarTint.registerSurfaceIfVisible(keyguard))
        assertTrue(BarTint.registerSurfaceIfVisible(shade))

        assertEquals(BarTint.BLACK, factFor(home).color)
        assertEquals(BarTint.WHITE, factFor(keyguard).color)
        assertEquals(BarTint.BLACK, factFor(shade).color)

        val observation = BarTint.observationOf(
            arrayOf<Any?>(arrayListOf<Any>(1), 0.5f, BarTint.WHITE),
            "onDarkChanged"
        )
        BarTint.update(BarTint.WHITE, homeIcon, 0L, observation)
        BarTint.update(BarTint.WHITE, homeIcon, 1000L, observation)

        assertEquals("the home bar follows its own callback", BarTint.WHITE, factFor(home).color)
        assertEquals(2, factFor(home).commits)
        // The keyguard and shade keep their own seed and are never re-committed by the home callback.
        assertEquals(BarTint.WHITE, factFor(keyguard).color)
        assertEquals("seed", factFor(keyguard).source)
        assertEquals(1, factFor(keyguard).commits)
        assertEquals(BarTint.BLACK, factFor(shade).color)
        assertEquals("seed", factFor(shade).source)
        assertEquals(1, factFor(shade).commits)
    }

    @Test
    fun `a hidden home has no fact`() {
        // 2412: home draw=0 and source=none; it must not invent a fact from another surface.
        val (home, _) = surface(BarTint.BLACK, measured = false)

        assertFalse(BarTint.registerSurfaceIfVisible(home))
        assertFalse(snapshotHas(home))
        // fgColor keeps the day/night fallback rather than a committed colour.
        assertEquals(BarTint.BLACK, BarTint.fgColor(context))
        assertEquals(BarTint.fgColor(context), BarTint.fgColor(context, home))
    }

    @Test
    fun `a visible home seeds its own black and a matching stock is not a mismatch`() {
        // CPH2691: home draw=360, seeded BLACK against a BLACK stock.
        val (home, _) = surface(BarTint.BLACK)

        assertTrue(BarTint.registerSurfaceIfVisible(home))

        val fact = factFor(home)
        assertEquals(BarTint.BLACK, fact.color)
        assertTrue(fact.measured)
        val stock = BarTint.readSurfaceTint(home)
        assertEquals(BarTint.BLACK, stock)
        assertFalse(BarTint.measuredMismatch(fact.color, stock, fact.commits))
    }

    @Test
    fun `measuredMismatch requires a commit and a measured stock`() {
        // commits=0 -> no mismatch even when a fallback colour differs.
        assertFalse(BarTint.measuredMismatch(BarTint.WHITE, BarTint.BLACK, 0))
        // A real commit that differs from its own measured stock is a mismatch.
        assertTrue(BarTint.measuredMismatch(BarTint.WHITE, BarTint.BLACK, 1))
        // Equal, missing commit, or missing stock are not mismatches.
        assertFalse(BarTint.measuredMismatch(BarTint.WHITE, BarTint.WHITE, 1))
        assertFalse(BarTint.measuredMismatch(0, BarTint.WHITE, 1))
        assertFalse(BarTint.measuredMismatch(BarTint.WHITE, 0, 1))
    }

    @Test
    fun `the panel-edge reseed skips a hidden surface`() {
        val (root, _) = surface(BarTint.WHITE, measured = false)
        assertFalse(BarTint.registerSurfaceIfVisible(root))

        BarTint.reseedRegisteredSurfaces()

        assertFalse("a hidden surface stays pending across a panel edge", snapshotHas(root))
    }

    @Test
    fun `a hidden surface seeds on an explicit forced visible reseed`() {
        val (root, _) = surface(BarTint.WHITE, measured = false)
        assertFalse(BarTint.registerSurfaceIfVisible(root))
        assertFalse(snapshotHas(root))

        root.attached = true
        root.shown = true
        root.layoutTo(200, 40)

        assertTrue(BarTint.seedSurfaceIfVisible(root, force = true))

        val fact = factFor(root)
        assertEquals("seed", fact.source)
        assertEquals(BarTint.WHITE, fact.color)
        assertTrue(fact.measured)
    }

    @Test
    fun `a never-shown keyguard stays pending across a panel edge`() {
        // S9380: the keyguard host was attached but not shown. It has never been measured, so a panel
        // edge must not re-read its hidden icons and invent a fact.
        val (root, _) = surface(BarTint.WHITE, measured = false)
        root.attached = true
        root.shown = false
        root.layoutTo(200, 40)

        assertFalse(BarTint.registerSurfaceIfVisible(root))
        assertFalse(snapshotHas(root))

        BarTint.reseedRegisteredSurfaces()

        assertFalse("a never-shown surface must stay pending across a panel edge", snapshotHas(root))
    }

    @Test
    fun `a previously visible shade reseeds while invisible at a panel edge`() {
        // R34: the shade root is often INVISIBLE at the end of a pull, but a vendor tint change must
        // still be re-read because this root was visible before (it is attached and sized).
        val (shade, icon) = surface(BarTint.WHITE)
        assertTrue(BarTint.registerSurfaceIfVisible(shade))
        assertEquals(BarTint.WHITE, factFor(shade).color)

        shade.shown = false
        icon.imageTintList = ColorStateList.valueOf(BarTint.BLACK)

        BarTint.reseedRegisteredSurfaces()

        val fact = factFor(shade)
        assertEquals(
            "the edge reseed must re-read a previously visible surface",
            BarTint.BLACK,
            fact.color
        )
        assertEquals("seed", fact.source)
    }

    @Test
    fun `owner U9 home and shade seed the same WHITE as the 2_2_2 owner dump`() {
        // Owner 2.2.2 dump (157 / CPH2747 OxygenOS 16, report
        // duo-report-20261208-204203-2851261963566511309, diagnostics-dump.txt:1592-1594), dark bar:
        //   bar tint: surface=home source=none commit=none color=WHITE stock=WHITE shadeMeasured=false commits=0 mismatch=0
        //   bar tint: surface=keyguard source=seed commit=WHITE color=WHITE stock=WHITE shadeMeasured=false commits=1 mismatch=0
        //   bar tint: surface=shade source=none commit=none color=WHITE stock=WHITE shadeMeasured=false commits=0 mismatch=0
        //
        // 2.2.2 effective home/shade tint: commit=none, color=WHITE, stock=WHITE. That WHITE was the
        // day/night fallback on the dark bar, because HOME/SHADE were not registered there.
        // Post-U9: HOME/SHADE register and seed from their own measured stock at birth, so the
        // committed colour must still be WHITE: commit=WHITE, stock=WHITE, effective WHITE - the same
        // number 2.2.2 read.
        val (home, _) = surface(BarTint.WHITE)
        val (shade, _) = surface(BarTint.WHITE)
        assertTrue(BarTint.registerSurfaceIfVisible(home))
        assertTrue(BarTint.registerSurfaceIfVisible(shade))

        for ((name, root) in listOf("home" to home, "shade" to shade)) {
            val fact = factFor(root)
            val stock = BarTint.readSurfaceTint(root)
            assertEquals("$name: 2.2.2 effective WHITE", BarTint.WHITE, fact.color)
            assertEquals("$name: 2.2.2 stock WHITE", BarTint.WHITE, stock)
            assertEquals("$name: U9 seeds its own stock", "seed", fact.source)
            assertTrue("$name: a U9 seed commits at least once", fact.commits >= 1)
            assertFalse(
                "$name: WHITE seed against WHITE stock is not a mismatch",
                BarTint.measuredMismatch(fact.color, stock, fact.commits)
            )
        }
    }

    @Test
    fun `a home attached but invisible at birth seeds its own stock once shown`() {
        // 2412/CPH2691: home draw=0 at birth is PENDING even though it is attached and sized; once it is
        // shown an explicit forced seed commits its own stock tint.
        val (home, _) = surface(BarTint.BLACK, measured = false)
        home.attached = true
        home.shown = false
        home.layoutTo(200, 40)

        assertFalse(BarTint.registerSurfaceIfVisible(home))
        assertFalse("an invisible home at birth stays pending", snapshotHas(home))

        home.shown = true
        assertTrue(BarTint.seedSurfaceIfVisible(home, force = true))

        val fact = factFor(home)
        assertEquals("seed", fact.source)
        assertEquals(BarTint.BLACK, fact.color)
        assertEquals(BarTint.BLACK, fact.rawColor)
        assertTrue(fact.measured)
    }
}
