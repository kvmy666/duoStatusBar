// evidence: u1130 20261130-010945 diagnostics-dump.txt: battery -> BatteryMeterView id=battery 0x0 vis=8 + ComposeView 64x36; emu17-r22/after2/B/01-home/last_dump.txt: system_icons -> StatusIconContainer + ComposeView id=battery_meter_composable_view 80x34, battery -> no such id
package io.github.kvmy666.duostatusbar.hook

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.rom.RomAdapter
import io.github.kvmy666.duostatusbar.hook.rom.RomDetection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * L1-3: Android 17 AOSP (and Samsung One UI 9) draw the stock battery with a generic `ComposeView`
 * that is a sibling of `statusIcons`, not a `battery` View. The hider must resolve that host and keep
 * it laid out (INVISIBLE), otherwise the stock battery stays visible over Duo.
 *
 * The trees below are the measured shape (`strip` holding a status-icons container and an end-side
 * ComposeView). Ids do not resolve under Robolectric (unknown ROM), which is exactly the "no adapter
 * id" state [ContainerFinder.findBatteryHost] must handle structurally.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StructuralBatteryTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val rom = RomDetection.forThisRom("unknown", "unknown", "unknown", "unknown")

    private fun finder(adapter: RomAdapter = rom) = ContainerFinder(context, adapter, LogOnce())

    private val activity: Activity =
        Robolectric.buildActivity(Activity::class.java).setup().get()

    private fun attachedRoot(): FrameLayout {
        val root = FrameLayout(activity)
        activity.setContentView(root)
        root.layout(0, 0, 1080, 200)
        return root
    }

    /** A status-icons container named like the ones every ROM keeps. */
    private class FakeStatusIconContainer(context: Context) : View(context)

    /** A battery view named like the AOSP/OEM battery meters. */
    private class FakeBatteryMeterView(context: Context) : View(context)

    /** A generic Compose host, as the A17 battery sibling is (simple name ends with `ComposeView`). */
    private class ComposeView(context: Context) : View(context)

    /**
     * A real [Resources] subclass so a generated id can answer with a production entry name under
     * Robolectric (`getResourceEntryName` would otherwise throw for the synthetic id).
     */
    @Suppress("DEPRECATION")
    private class NamedResources(base: Resources, private val names: Map<Int, String>) :
        Resources(base.assets, base.displayMetrics, base.configuration) {
        override fun getResourceEntryName(id: Int): String = names[id] ?: super.getResourceEntryName(id)
    }

    /** A view context whose [Resources] answer the names above, so `view.resources` sees them. */
    private class FixedResourcesContext(base: Context, private val fixed: Resources) : ContextWrapper(base) {
        override fun getResources(): Resources = fixed
    }

    /** The A17 strip: `StatusIconContainer` first, a generic `ComposeView` at the end side. */
    private fun a17Strip(): Triple<LinearLayout, View, View> {
        val root = attachedRoot()
        val strip = LinearLayout(activity)
        val icons = FakeStatusIconContainer(activity)
        val compose = ComposeView(activity)
        strip.addView(icons)
        strip.addView(compose)
        root.addView(strip)
        // Lay the strip out first: its onLayout would otherwise reset the children to 0x0, and the
        // end-side test depends on their real bounds.
        strip.layout(0, 0, 400, 40)
        icons.layout(0, 0, 60, 34)
        compose.layout(60, 0, 140, 34)
        return Triple(strip, icons, compose)
    }

    @Test
    fun `the A17 end-side ComposeView is the battery host`() {
        val (strip, _, compose) = a17Strip()

        assertSame(compose, finder().findBatteryHost(strip))
    }

    @Test
    fun `an id-less ComposeView before the icons is not the battery host`() {
        val root = attachedRoot()
        val strip = LinearLayout(activity)
        val compose = ComposeView(activity)
        val icons = FakeStatusIconContainer(activity)
        strip.addView(compose)
        strip.addView(icons)
        root.addView(strip)
        strip.layout(0, 0, 400, 40)
        compose.layout(0, 0, 80, 34)
        icons.layout(80, 0, 140, 34)

        assertNull(finder().findBatteryHost(strip))
    }

    @Test
    fun `a centre-clock ComposeView in another container is not the battery host`() {
        val root = attachedRoot()
        val strip = LinearLayout(activity)
        val icons = FakeStatusIconContainer(activity)
        strip.addView(icons)
        val centre = FrameLayout(activity)
        val clock = ComposeView(activity)
        centre.addView(clock)
        root.addView(strip)
        root.addView(centre)
        strip.layout(0, 0, 400, 40)
        icons.layout(0, 0, 60, 34)
        clock.layout(0, 0, 80, 34)

        assertNull(finder().findBatteryHost(strip))
    }

    @Test
    fun `a visible BatteryMeterView sibling is the battery host`() {
        val root = attachedRoot()
        val strip = LinearLayout(activity)
        val icons = FakeStatusIconContainer(activity)
        val battery = FakeBatteryMeterView(activity)
        strip.addView(icons)
        strip.addView(battery)
        root.addView(strip)
        strip.layout(0, 0, 400, 40)
        icons.layout(0, 0, 60, 34)
        battery.layout(60, 0, 100, 34)

        assertSame(battery, finder().findBatteryHost(strip))
    }

    /** A GONE battery leftover must never win over the visible Compose host (One UI 9 / A17). */
    @Test
    fun `a GONE battery is skipped in favour of the visible Compose host`() {
        val root = attachedRoot()
        val strip = LinearLayout(activity)
        val gone = FakeBatteryMeterView(activity).apply { visibility = View.GONE }
        val icons = FakeStatusIconContainer(activity)
        val compose = ComposeView(activity)
        strip.addView(gone)
        strip.addView(icons)
        strip.addView(compose)
        root.addView(strip)
        strip.layout(0, 0, 400, 40)
        gone.layout(0, 0, 60, 34)
        icons.layout(0, 0, 60, 34)
        compose.layout(60, 0, 140, 34)

        assertSame(compose, finder().findBatteryHost(strip))
    }

    /**
     * A VISIBLE but 0x0 battery stub must not shadow the real laid-out Compose host, or the stock
     * battery stays on screen doubled. The 0x0 stub is descended (a leaf, so ignored) and the
     * end-side ComposeView wins.
     */
    @Test
    fun `a visible 0x0 battery stub does not shadow the laid-out Compose host`() {
        val root = attachedRoot()
        val strip = LinearLayout(activity)
        val stub = FakeBatteryMeterView(activity)
        val icons = FakeStatusIconContainer(activity)
        val compose = ComposeView(activity)
        strip.addView(stub)
        strip.addView(icons)
        strip.addView(compose)
        root.addView(strip)
        strip.layout(0, 0, 400, 40)
        stub.layout(0, 0, 0, 0)
        icons.layout(0, 0, 60, 34)
        compose.layout(60, 0, 140, 34)

        assertSame(compose, finder().findBatteryHost(strip))
    }

    /**
     * Two end-side ComposeViews (the battery plus a privacy chip) must fail silent: the locator cannot
     * tell which one is the battery, and hiding the wrong chip is worse than leaving the battery.
     */
    @Test
    fun `two ComposeViews after the icons fail silent`() {
        val root = attachedRoot()
        val strip = LinearLayout(activity)
        val icons = FakeStatusIconContainer(activity)
        val battery = ComposeView(activity)
        val chip = ComposeView(activity)
        strip.addView(icons)
        strip.addView(battery)
        strip.addView(chip)
        root.addView(strip)
        strip.layout(0, 0, 400, 40)
        icons.layout(0, 0, 60, 34)
        battery.layout(60, 0, 140, 34)
        chip.layout(140, 0, 200, 34)

        assertNull(finder().findBatteryHost(strip))
    }

    /**
     * An id entry name that says `battery_container` is a host: the walk must descend to the visible
     * battery child, never return the container itself. The generated id is backed by [NamedResources]
     * because Robolectric has no production resource table for it.
     */
    @Test
    fun `a battery_container id descends to the visible battery child`() {
        val containerId = View.generateViewId()
        val named = FixedResourcesContext(
            context,
            NamedResources(context.resources, mapOf(containerId to "common_statusbar_battery_container"))
        )
        val root = FrameLayout(named)
        val container = LinearLayout(named).apply { id = containerId }
        val battery = FakeBatteryMeterView(named)
        container.addView(battery)
        root.addView(container)
        root.layout(0, 0, 400, 40)
        container.layout(0, 0, 100, 34)
        battery.layout(0, 0, 40, 34)

        assertSame(battery, finder().findBatteryHost(container))
    }
    @Test
    fun `the resolved Compose battery host is hidden with its layout kept`() {
        val (strip, icons, compose) = a17Strip()
        val host = finder().findBatteryHost(strip)
        assertSame(compose, host)

        StockIconHider().hideReplaced(strip, keep = null, composeAnchor = host)

        assertEquals(View.INVISIBLE, compose.visibility)
        assertNotEquals(View.GONE, icons.visibility)
        assertTrue("the icons container stays visible", icons.visibility == View.VISIBLE)
    }

    /**
     * UNVERIFIED: [DuoIconHost.hideStock] and [DuoIconHost]'s private adopt-live-slot path are not
     * called directly here: construction pulls in the ROM resolver, clock controller and gestures (a
     * SystemUI-sized object graph), so no host-level call is faked. The tests above pin the two halves
     * the hider joins - [ContainerFinder.findBatteryHost] resolving the Compose host (including the
     * container-id guard, the exactly-one-candidate rule and 0x0 shadowing) and [StockIconHider]
     * setting it INVISIBLE. The keyguard duplicate guard and adopt-live-slot have no Duo evidence in
     * the 010945 report (that device was in iOS mode).
     */
}
