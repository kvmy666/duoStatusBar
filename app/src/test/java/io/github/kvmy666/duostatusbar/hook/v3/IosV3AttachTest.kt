package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Local stand-ins with the exact System UI simple names the finder matches by shape. They only exist
 * in the test source set: production code never compiles against a vendor class.
 */
internal class BatteryMeterView(context: Context) : View(context) {
    /**
     * R31b: the production hold pins size through the `View.measure` hook, which cannot install
     * under Robolectric. Mirror the hook's identity rule so a held fake measures 0x0 like the device.
     */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (IosV3MeasureGate.shouldZero(this)) {
            setMeasuredDimension(0, 0)
            return
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

/** `.pm/out-r28/attach-points.md` §2/§12: this container lays out only its own children. */
internal class MiuiStatusBatteryContainer(context: Context) : ViewGroup(context) {
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val first = getChildAt(0) ?: return
        first.layout(0, 0, 64, 20)
    }
}

internal class StatusIconContainer(context: Context) : ViewGroup(context) {
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            child.layout(0, 0, child.measuredWidth, child.measuredHeight)
        }
    }
}

internal class ComposeView(context: Context) : View(context)

/** A real layout subclass with the vendor end-side-content shape. */
internal class EndSideContentLayout(context: Context) : FrameLayout(context)

/**
 * A real [Resources] subclass so a synthetic id can answer with a production entry name under
 * Robolectric (`getResourceEntryName` would otherwise throw for the generated id).
 */
@Suppress("DEPRECATION")
internal class NamedResources(base: Resources, private val names: Map<Int, String>) :
    Resources(base.assets, base.displayMetrics, base.configuration) {
    override fun getResourceEntryName(id: Int): String = names[id] ?: super.getResourceEntryName(id)
}

/** A view context whose [Resources] answer the names above, so `view.resources` sees them. */
internal class FixedResourcesContext(base: Context, private val fixed: Resources) : ContextWrapper(base) {
    override fun getResources(): Resources = fixed
}

/**
 * A ConstraintLayout-shaped row whose params carry the real androidx field names
 * (`endToEnd`, `topToTop`, `bottomToBottom`), never the invented `endToEndOf`.
 */
internal class ConstraintLayout(context: Context) : ViewGroup(context) {
    protected override fun generateDefaultLayoutParams(): LayoutParams =
        ConstraintLayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    /** Like androidx: copy the battery's params, including the constraint fields and margins. */
    override fun generateLayoutParams(p: LayoutParams?): LayoutParams {
        val copy = ConstraintLayoutParams(
            p?.width ?: ViewGroup.LayoutParams.WRAP_CONTENT,
            p?.height ?: ViewGroup.LayoutParams.WRAP_CONTENT
        )
        if (p is ConstraintLayoutParams) {
            copy.endToEnd = p.endToEnd
            copy.topToTop = p.topToTop
            copy.bottomToBottom = p.bottomToBottom
        }
        val margins = p as? ViewGroup.MarginLayoutParams
        if (margins != null) {
            copy.setMargins(
                margins.leftMargin,
                margins.topMargin,
                margins.rightMargin,
                margins.bottomMargin
            )
        }
        return copy
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        for (i in 0 until childCount) getChildAt(i).layout(l, t, r, b)
    }

    internal class ConstraintLayoutParams(width: Int, height: Int) :
        ViewGroup.MarginLayoutParams(width, height) {
        @JvmField var endToEnd: Int = -1
        @JvmField var topToTop: Int = -1
        @JvmField var bottomToBottom: Int = -1
    }
}

/**
 * Battery-node finding (`.pm/out-r28/attach-points.md` §2, §8, §10; `.pm/R28-report.md`
 * "What the v3 engine must implement"). The dump rows come from
 * `.pm/evidence/u1202/duo-report-20261201-110250-1701323795022845091/diagnostics-dump.txt:92` (Samsung
 * `LinearLayout id=system_icons 105x53`), `:120` (classic `BatteryMeterView id=battery 64x53 vis=4`),
 * `:216` (0x0 `batteryRemainingIcon`), `:458` (visible `69x63`) and `:702` (visible `64x53`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosV3AttachTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun laidOut(view: View, width: Int, height: Int) {
        view.layout(0, 0, width, height)
    }

    // dump:92 row `system_icons 105x53`, dump:702 visible battery `64x53`.
    @Test
    fun `classic find returns the visible battery in its own row`() {
        val row = LinearLayout(context)
        val battery = BatteryMeterView(context)
        row.addView(battery)
        laidOut(row, 105, 53)
        laidOut(battery, 64, 53)

        val result = IosV3BatteryFinder.find(IosV3Surface.HOME, row)

        val found = result as IosV3FindResult.Found
        assertEquals(IosV3BatteryKind.CLASSIC, found.node.kind)
        assertEquals(battery, found.node.view)
        assertEquals(row, found.node.row)
    }

    // dump:120 classic stub `BatteryMeterView 64x53 vis=4`; A17 Compose battery is the visible sibling
    // (`ShadeHeaderController.java:282-288`, R28 "What the v3 engine must implement").
    @Test
    fun `gone classic stub plus visible Compose sibling picks Compose`() {
        val row = LinearLayout(context)
        val icons = StatusIconContainer(context)
        val stub = BatteryMeterView(context)
        val compose = ComposeView(context)
        stub.visibility = View.GONE
        row.addView(icons)
        row.addView(stub)
        row.addView(compose)
        laidOut(row, 207, 58)
        laidOut(icons, 0x53, 53)
        laidOut(compose, 80, 34)

        val found = IosV3BatteryFinder.find(IosV3Surface.HOME, row) as IosV3FindResult.Found

        assertEquals(IosV3BatteryKind.COMPOSE, found.node.kind)
        assertEquals(compose, found.node.view)
    }

    // A Compose host whose id contains `battery` must be classified COMPOSE, never CLASSIC: the id rule
    // must not pre-empt the Compose shape.
    @Test
    fun `compose host with a battery id is Compose not classic`() {
        val id = 0x7f0f00aa
        val resources = NamedResources(
            context.resources,
            mapOf(id to "battery_composable_view")
        )
        val context = FixedResourcesContext(this.context, resources)
        val row = LinearLayout(this.context)
        val compose = ComposeView(context).apply { setId(id) }
        row.addView(compose)
        laidOut(row, 200, 58)
        laidOut(compose, 80, 34)

        assertFalse(IosV3BatteryFinder.isBatteryView(compose))
        val found = IosV3BatteryFinder.find(IosV3Surface.HOME, row) as IosV3FindResult.Found
        assertEquals(IosV3BatteryKind.COMPOSE, found.node.kind)
        assertEquals(compose, found.node.view)
    }

    // R28 risk 1 / attach-points §12: `MiuiStatusBatteryContainer` is never the battery node.
    @Test
    fun `battery container is never returned as the node`() {
        val root = FrameLayout(context)
        val container = MiuiStatusBatteryContainer(context)
        val battery = BatteryMeterView(context)
        container.addView(battery)
        root.addView(container)
        laidOut(root, 200, 80)
        laidOut(container, 144, 80)
        laidOut(battery, 64, 20)

        val found = IosV3BatteryFinder.find(IosV3Surface.HOME, root) as IosV3FindResult.Found

        assertNotSame(container, found.node.view)
        assertEquals(battery, found.node.view)
        assertFalse(IosV3BatteryFinder.isBatteryView(container))
    }

    // R28 "findBatteryNode": an icon row alone is not enough. A clock text that happens to be the last
    // non-icon child has no battery evidence and must never be moved/hidden as the battery.
    @Test
    fun `structural candidate without battery evidence is not found`() {
        val row = LinearLayout(context)
        val icons = StatusIconContainer(context)
        val clock = TextView(context)
        row.addView(icons)
        row.addView(clock)
        laidOut(row, 105, 53)
        laidOut(icons, 0x53, 53)
        laidOut(clock, 80, 20)

        val result = IosV3BatteryFinder.find(IosV3Surface.SHADE, row)

        val none = result as IosV3FindResult.None
        assertEquals("no_battery_node", none.reason)
    }

    // The vendor's hidden `BatteryMeterView` stub proves the visible anonymous sibling fills the battery
    // position, so that sibling is the STRUCTURAL battery.
    @Test
    fun `structural find needs a battery stub beside the visible sibling`() {
        // The production root is the window, with the icon row under it: row discovery resolves the
        // structural battery from the row view, exactly as it does on a device.
        val window = FrameLayout(context)
        val row = LinearLayout(context)
        val icons = StatusIconContainer(context)
        val stub = BatteryMeterView(context).apply { visibility = View.GONE }
        val trailing = View(context)
        row.addView(icons)
        row.addView(stub)
        row.addView(trailing)
        window.addView(row)
        laidOut(window, 400, 120)
        laidOut(row, 105, 53)
        laidOut(icons, 0x53, 53)
        laidOut(trailing, 40, 40)

        val found = IosV3BatteryFinder.find(IosV3Surface.SHADE, window) as IosV3FindResult.Found

        assertEquals(IosV3BatteryKind.STRUCTURAL, found.node.kind)
        assertEquals(trailing, found.node.view)
    }

    // attach-points §9/§10 / R28 risk 2: AOSP 17 QS is whole-Compose with no battery row.
    @Test
    fun `qs without a battery row returns no_battery_row`() {
        val root = LinearLayout(context)
        root.addView(View(context))
        laidOut(root, 100, 50)

        val result = IosV3BatteryFinder.find(IosV3Surface.QS, root)

        val none = result as IosV3FindResult.None
        assertEquals("no_battery_row", none.reason)
    }

    // R38 item 1 (RED): the battery sits under an INVISIBLE end-side wrapper, so the visible-only
    // locator cannot see it. Row discovery must still find the measured row, and the finder must use
    // that same discovery instead of reporting no_battery_node.
    @Test
    fun `a hidden-chain battery still resolves through row discovery`() {
        val window = FrameLayout(context)
        val statusBar = LinearLayout(context)
        val endSide = FrameLayout(context).apply {
            visibility = View.INVISIBLE
            alpha = 1f
        }
        val icons = LinearLayout(context)
        val battery = BatteryMeterView(context)
        icons.addView(battery)
        endSide.addView(icons)
        statusBar.addView(endSide)
        window.addView(statusBar)

        laidOut(window, 400, 120)
        laidOut(statusBar, 400, 120)
        laidOut(endSide, 400, 120)
        laidOut(icons, 200, 60)
        laidOut(battery, 64, 53)

        val rows = IosV3RowDiscovery.rows(window)
        assertTrue("row discovery must find the measured row: $rows", rows.isNotEmpty())

        val result = IosV3BatteryFinder.find(IosV3Surface.HOME, window)
        assertTrue("the finder must resolve the discovered battery: $result", result is IosV3FindResult.Found)
        val found = result as IosV3FindResult.Found
        assertSame(battery, found.node.view)
    }

    // A3 proof: `typeName`/`idName` were 22-35% of the shade-window walk. Both are cached per
    // Class / (Resources, id), so a warm walk makes no further simple-name or resource-name lookups.
    @Test
    fun `node name lookups are cached after the first read`() {
        IosV3NodeNames.resetNameCachesForTest()
        val id = 0x7f0f00bb
        val resources = NamedResources(context.resources, mapOf(id to "battery_meter"))
        val view = BatteryMeterView(FixedResourcesContext(context, resources)).apply { setId(id) }

        assertTrue(IosV3BatteryFinder.isBatteryView(view))
        val classScans = IosV3NodeNames.classNameScanCountForTest()
        val resourceScans = IosV3NodeNames.resourceNameScanCountForTest()
        assertTrue("the first read must resolve the class name", classScans > 0)
        assertEquals("the first read must resolve the resource name", 1, resourceScans)

        repeat(50) {
            assertTrue(IosV3BatteryFinder.isBatteryView(view))
            assertEquals("battery_meter", IosV3NodeNames.idName(view))
        }
        assertEquals(
            "a warm class name must not be looked up again",
            classScans,
            IosV3NodeNames.classNameScanCountForTest()
        )
        assertEquals(
            "a warm resource name must not be looked up again",
            resourceScans,
            IosV3NodeNames.resourceNameScanCountForTest()
        )
    }
}
