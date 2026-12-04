package io.github.kvmy666.duostatusbar.hook

import android.app.Activity
import android.content.Context
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * R34/B3 behaviour: a QS-style tree (a laid-out `quick_qs_status_icons` not under `header_container`)
 * attaches exactly one "qs header" ring inside its header row, keeps the stock icons until that ring
 * proves its box, and follows the panel owner. Ids do not resolve under Robolectric, so the host's
 * test seam supplies the structural ids the same way production [io.github.kvmy666.duostatusbar.hook.rom.RomResources]
 * does.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DuoIconHostQsHeaderRingTest {

    private class FakeStatusIconContainer(context: Context) : FrameLayout(context)
    private class FakeBatteryMeterView(context: Context) : View(context)
    private class FakeWifiSignal(context: Context) : View(context)

    private class FakeRiveElement(override val ui: View) : DuoElement {
        override var part: DuoPart = DuoPart.ALL
        override val rendererName: String = "Rive"
        override val isReady: Boolean = true
        override val drawsMiddleAirplane: Boolean = false
        override fun start(): Boolean = true
        override fun onReady(action: () -> Unit) = action()
        override fun onFailed(action: () -> Unit) {}
        override fun render(v: DuoVisual) {}
        override fun reveal(ms: Int) {}
        override fun teardown() {}
    }

    /** Ids resolved by name; an unset name is 0, exactly like production `RomResources.id`. */
    private class FakeIds {
        private val values = HashMap<String, Int>()
        fun set(name: String, id: Int) {
            values[name] = id
        }
        fun id(name: String): Int = values[name] ?: 0
    }

    private inner class Fixture(context: Context) {
        val ids = FakeIds()
        val root = FrameLayout(context)
        val window = FrameLayout(context)
        val header = FrameLayout(context)
        val qsHost = LinearLayout(context)
        val cluster = FrameLayout(context)
        val headerContainer = FrameLayout(context)
        val shadeCluster = FrameLayout(context)
        val statusIcons = FakeStatusIconContainer(context)
        val stockIcon = FakeWifiSignal(context)
        val battery = FakeBatteryMeterView(context)
        val mainStrip = FrameLayout(context)
        val mainView = View(context)

        val width = context.resources.displayMetrics.widthPixels
        val height = context.resources.displayMetrics.heightPixels

        fun build(host: DuoIconHost, settings: ModuleSettings) {
            root.addView(window, FrameLayout.LayoutParams(width, height))
            window.addView(header, FrameLayout.LayoutParams(width, 300))
            header.addView(qsHost, FrameLayout.LayoutParams(300, 250))
            qsHost.addView(cluster, LinearLayout.LayoutParams(280, 80))
            // R34 fix 5: only the measured structural id is set; every other name must resolve to 0.
            ids.set("quick_qs_status_icons", View.generateViewId())
            cluster.id = ids.id("quick_qs_status_icons")
            cluster.addView(statusIcons, FrameLayout.LayoutParams(100, 80))
            statusIcons.addView(stockIcon, FrameLayout.LayoutParams(20, 20))
            cluster.addView(battery, FrameLayout.LayoutParams(60, 80))
            root.addView(mainStrip, FrameLayout.LayoutParams(100, 60))
            mainView.alpha = 0f
            mainStrip.addView(mainView, FrameLayout.LayoutParams(40, 40))
            root.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
            )
            root.layout(0, 0, width, height)
            host.idResolver = { name -> ids.id(name) }
            setField(host, "root", root)
            setField(host, "host", mainStrip)
            setField(host, "flowHost", mainStrip)
            setField(host, "hideStrip", mainStrip)
            setField(host, "settings", settings)
            setField(host, "element", FakeRiveElement(mainView))
            setField(host, "appliedStage", 1)
            (field(host, "geometry") as SlotGeometry).capture(100, 120)
        }

        /**
         * The measured 2.0.2 b102 shade tree:
         * `qs_frame > OplusQSSimpleHeader > simple_qs_container > header_container`, with the status
         * cluster under the header row. `headerContainer` (300x160) is the standard-layout, wider
         * ancestor [ContainerFinder.usableShadeHost] must choose, and `shadeCluster` (280x101) is the
         * wide shade surface (width > height), so the slot name is "shade header".
         */
        fun buildShade(host: DuoIconHost, settings: ModuleSettings) {
            root.addView(window, FrameLayout.LayoutParams(width, height))
            window.addView(header, FrameLayout.LayoutParams(width, 300))
            header.addView(qsHost, FrameLayout.LayoutParams(300, 250))
            qsHost.addView(headerContainer, LinearLayout.LayoutParams(300, 160))
            ids.set("header_container", View.generateViewId())
            ids.set("quick_qs_status_icons", View.generateViewId())
            headerContainer.id = ids.id("header_container")
            headerContainer.addView(shadeCluster, FrameLayout.LayoutParams(280, 101))
            shadeCluster.id = ids.id("quick_qs_status_icons")
            shadeCluster.addView(statusIcons, FrameLayout.LayoutParams(100, 101))
            statusIcons.addView(stockIcon, FrameLayout.LayoutParams(20, 20))
            shadeCluster.addView(battery, FrameLayout.LayoutParams(60, 101))
            root.addView(mainStrip, FrameLayout.LayoutParams(100, 60))
            mainView.alpha = 0f
            mainStrip.addView(mainView, FrameLayout.LayoutParams(40, 40))
            root.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
            )
            root.layout(0, 0, width, height)
            host.idResolver = { name -> ids.id(name) }
            setField(host, "root", root)
            setField(host, "host", mainStrip)
            setField(host, "flowHost", mainStrip)
            setField(host, "hideStrip", mainStrip)
            setField(host, "settings", settings)
            setField(host, "element", FakeRiveElement(mainView))
            setField(host, "appliedStage", 1)
            (field(host, "geometry") as SlotGeometry).capture(100, 120)
        }
    }

    private fun setField(target: Any, name: String, value: Any?) {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        field.set(target, value)
    }

    private fun field(target: Any, name: String): Any? {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        return field.get(target)
    }

    private fun extras(host: DuoIconHost): List<Any> =
        (field(host, "extras") as List<*>).filterNotNull()

    private fun slotName(slot: Any): String = field(slot, "name") as String

    private fun slotView(slot: Any): View? =
        (field(slot, "element") as? DuoElement)?.ui

    private fun baseSettings() = ModuleSettings.DEFAULT.copy(
        enabled = true,
        useRive = true,
        liveApply = false,
        systemClockFont = false,
        showInQs = true,
        showInShade = true
    )

    private fun settle(root: FrameLayout) {
        val width = root.width.takeIf { it > 0 } ?: 320
        val height = root.height.takeIf { it > 0 } ?: 470
        root.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        root.layout(0, 0, width, height)
        shadowOf(Looper.getMainLooper()).idle()
    }

    /**
     * The measured vendor route for the QS cluster (the split-shade hook hands it over as
     * `OplusSplitShade`), so the test never depends on a `header_container` id being invented.
     */
    private fun attachQs(host: DuoIconHost, fixture: Fixture): Boolean =
        host.attachShadeCluster(fixture.cluster, fixture.battery, "OplusSplitShade")

    @Test
    fun `a QS cluster not under header_container attaches one qs header ring`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val fixture = Fixture(activity)
        activity.setContentView(fixture.root)
        val host = DuoIconHost(activity)
        fixture.build(host, baseSettings())

        assertTrue("the QS header attach must succeed", attachQs(host, fixture))

        val slots = extras(host)
        assertEquals("exactly one ring on the QS surface", 1, slots.size)
        assertEquals("qs header", slotName(slots.single()))
    }

    @Test
    fun `the stock QS icons stay visible until the ring proves its box`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val fixture = Fixture(activity)
        activity.setContentView(fixture.root)
        val host = DuoIconHost(activity)
        fixture.build(host, baseSettings())

        attachQs(host, fixture)

        assertEquals(
            "the stock battery must not be hidden before the ring is ready",
            View.VISIBLE,
            fixture.battery.visibility
        )
        assertEquals(
            "the stock icons must not be hidden before the ring is ready",
            View.VISIBLE,
            fixture.stockIcon.visibility
        )

        settle(fixture.root)

        // Production path: attachShadeCluster (vendor OplusSplitShade route) -> the host's own proof
        // pass hides the stock icons once the ring's box proves; the test never calls the read-only
        // BoxProofCollector itself.
        assertEquals(
            View.INVISIBLE,
            fixture.battery.visibility
        )
        assertEquals(
            "the stock icons are hidden only after the ring is proven",
            View.GONE,
            fixture.stockIcon.visibility
        )
    }

    @Test
    fun `the panel owner drives the QS copy alpha and a second attach adds no ring`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val fixture = Fixture(activity)
        activity.setContentView(fixture.root)
        val host = DuoIconHost(activity)
        fixture.build(host, baseSettings())
        attachQs(host, fixture)
        settle(fixture.root)

        host.setPanelOwner("qs header")
        assertEquals(1f, slotView(extras(host).single())!!.alpha, 0f)
        assertFalse("no shade copy exists to show over the QS ring", extras(host).any { slotName(it) == "shade header" })

        host.setPanelOwner("shade header")
        assertEquals(
            "the QS copy is hidden once the shade owns the panel",
            0f,
            slotView(extras(host).single())!!.alpha,
            0f
        )

        setField(host, "settings", baseSettings().copy(showInQs = false))
        host.setPanelOwner("qs header")
        assertEquals(0f, slotView(extras(host).single())!!.alpha, 0f)

        assertTrue("a second attach reuses the one ring", attachQs(host, fixture))
        assertEquals("still one ring per QS surface", 1, extras(host).size)
    }

    @Test
    fun `one visible copy is kept across repeated host passes and a collapse`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val fixture = Fixture(activity)
        activity.setContentView(fixture.root)
        val host = DuoIconHost(activity)
        fixture.build(host, baseSettings())
        attachQs(host, fixture)
        settle(fixture.root)

        val main = (field(host, "element") as DuoElement).ui
        val qs = slotView(extras(host).single())!!

        // R34 fix 5: repeated host passes must never open a second opaque copy.
        host.setPanelOwner("qs header")
        repeat(3) { host.showSurfaceOwner() }
        assertEquals("the main copy stays hidden behind the panel", 0f, main.alpha, 0f)
        assertEquals("exactly the QS copy is opaque", 1f, qs.alpha, 0f)
        assertFalse("no shade copy exists", extras(host).any { slotName(it) == "shade header" })

        // Collapse returns the seat to the main copy and hides the panel copy.
        host.setPanelOwner(null)
        assertEquals("the main copy returns opaque on collapse", 1f, main.alpha, 0f)
        assertEquals("the QS copy is hidden on collapse", 0f, qs.alpha, 0f)

        // The second collapse entry is idempotent: the state must not flip again.
        host.onPanelCollapsed()
        assertEquals(1f, main.alpha, 0f)
        assertEquals(0f, qs.alpha, 0f)
    }

    @Test
    fun `the shade ring is a child of the shade header row`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val fixture = Fixture(activity)
        activity.setContentView(fixture.root)
        val host = DuoIconHost(activity)
        fixture.buildShade(host, baseSettings())

        assertTrue(
            "the shade header attach must succeed",
            host.attachShadeCluster(fixture.shadeCluster, fixture.battery, "window")
        )

        val slots = extras(host)
        assertEquals("exactly one ring on the shade surface", 1, slots.size)
        assertEquals("shade header", slotName(slots.single()))

        val ring = slotView(slots.single())!!
        // R34: the ring is a direct child of the header row, not of the qs-frame/header root.
        assertSame(
            "the ring must be injected into header_container itself",
            fixture.headerContainer,
            ring.parent
        )
        assertNotSame(
            "the b137 direct-qs_frame placement must stay fixed",
            fixture.header,
            ring.parent
        )
    }
}
