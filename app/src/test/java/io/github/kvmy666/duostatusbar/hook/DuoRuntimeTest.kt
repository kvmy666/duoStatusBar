package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.diag.SurfaceFacts
import io.github.kvmy666.duostatusbar.hook.v3.BatteryMeterView
import io.github.kvmy666.duostatusbar.hook.v3.FixedResourcesContext
import io.github.kvmy666.duostatusbar.hook.v3.HostGateRuntime
import io.github.kvmy666.duostatusbar.hook.v3.IosV3IgnoredSlots
import io.github.kvmy666.duostatusbar.hook.v3.IosV3RowDiscovery
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Surface
import io.github.kvmy666.duostatusbar.hook.v3.NamedResources
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * R36b-P2b HOME proof on the OOS 16 home tree shape: one host per row, the 140 seat (base 86 /
 * 135 % / OLD -> 107×121 at `88,-29..195,92`), the container ignore list, D1-A, one shared
 * [DuoState], the panel-skip draw, and a clean key/teardown.
 *
 * The production Xposed measure/layout/draw hooks cannot install inside Robolectric, so the tests
 * drive the exact same registry policies the hooks call ([HostGateRegistry.rewriteLayout] and
 * [HostGateRegistry.drawViaHook]). The hook bodies themselves are covered by [HostGateRegistryTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DuoRuntimeTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        HostGateRuntime.resetForTest()
        IosV3IgnoredSlots.resetReflectionCacheForTest()
        DuoIgnoredSlots.resetReflectionCacheForTest()
        DuoProbe.resetForTest()
        BarTint.reset()
        SurfaceFacts.resetForTest()
    }

    @After
    fun tearDown() {
        HostGateRuntime.resetForTest()
        IosV3IgnoredSlots.resetReflectionCacheForTest()
        DuoIgnoredSlots.resetReflectionCacheForTest()
        DuoProbe.resetForTest()
        BarTint.reset()
        SurfaceFacts.resetForTest()
    }

    // --------------------------------------------------------------------------- fakes/tree

    private class FakeStatusIconContainer(context: Context) : FrameLayout(context) {
        @JvmField
        val mIgnoredSlots: MutableList<String> = mutableListOf("alarm_clock")

        fun addIgnoredSlot(slot: String) {
            if (!mIgnoredSlots.contains(slot)) mIgnoredSlots.add(slot)
        }

        fun removeIgnoredSlot(slot: String) {
            mIgnoredSlots.remove(slot)
        }
    }

    private class SlotView(context: Context, private val slot: String) : FrameLayout(context) {
        fun getSlot(): String = slot
    }

    private class CountingBatteryMeterView(context: Context) : View(context) {
        var invalidations = 0

        override fun invalidate() {
            invalidations++
            super.invalidate()
        }
    }

    private class Row(
        val row: FrameLayout,
        val container: FakeStatusIconContainer,
        val battery: View
    )

    private class Tree(
        val window: FrameLayout,
        val rows: List<Row>
    )

    /**
     * The OOS 16 shade window: two real `quick_qs_status_icons` rows (the QS simple header 22x112 and
     * the expanded QS header 268x63) plus the combined-shade row that measured 0x0. The role ids are
     * synthetic but resolve to the same generic entry names [DuoSurfaceRoles] reads.
     */
    private class ShadeTree(
        val window: FrameLayout,
        val simple: Row,
        val expanded: Row,
        val zero: Row?,
        val shadeRole: Row?
    )

    /**
     * The OOS 16 keyguard tree shape (P2c report §3.1): the header is the clip owner and the row is the
     * end-side icon strip, exactly as the phone laid it out.
     *
     * `KeyguardStatusBarView 0,0..1272,141` -> `status_bar_content_container` -> `status_icon_area`
     * `688,43..1185,137` -> `KeyguardEndSideContentLayout 390,0..497,94` -> `system_icons 0,0..107,94`
     * with the measured `keyguard_StatBatteryMeterView 0,-13..107,108` (107x121, right edge at the row
     * end; P2c report §3.1 and the phone tree it quotes).
     */
    private class KeyguardTree(
        val header: FrameLayout,
        val content: FrameLayout,
        val area: FrameLayout,
        val endSide: FrameLayout,
        val container: FakeStatusIconContainer,
        val battery: View
    )

    private fun keyguardTree(
        headerClip: Rect? = Rect(0, 0, 1272, 141),
        batteryFactory: (Context) -> View = { BatteryMeterView(it) }
    ): KeyguardTree {
        val header = FrameLayout(context)
        header.clipBounds = headerClip
        val content = FrameLayout(context)
        val area = FrameLayout(context)
        val endSide = FrameLayout(context)
        val container = FakeStatusIconContainer(context)
        val battery = batteryFactory(context)
        val wifi = SlotView(context, "wifi")
        val mobile = SlotView(context, "mobile")
        header.addView(content)
        content.addView(area)
        area.addView(endSide)
        endSide.addView(container)
        container.addView(wifi)
        container.addView(mobile)
        container.addView(battery)
        header.layout(0, 0, 1272, 141)
        content.layout(0, 0, 1272, 141)
        area.layout(688, 43, 1185, 137)
        endSide.layout(390, 0, 497, 94)
        container.layout(0, 0, 107, 94)
        wifi.layout(0, 0, 8, 8)
        mobile.layout(0, 0, 8, 8)
        battery.layout(0, -13, 107, 108)
        return KeyguardTree(header, content, area, endSide, container, battery)
    }

    private fun row(
        width: Int = 195,
        height: Int = 63,
        batteryFactory: (Context) -> View = { BatteryMeterView(it) }
    ): Row {
        val row = FrameLayout(context)
        val container = FakeStatusIconContainer(context)
        val battery = batteryFactory(context)
        val wifi = SlotView(context, "wifi")
        val mobile = SlotView(context, "mobile")
        container.addView(wifi)
        container.addView(mobile)
        row.addView(container)
        row.addView(battery)
        return Row(row, container, battery)
    }

    private fun tree(
        rows: Int = 1,
        batteryFactory: (Context) -> View = { BatteryMeterView(it) }
    ): Tree {
        val window = FrameLayout(context)
        val built = (0 until rows).map { row(batteryFactory = batteryFactory) }
        built.forEach { window.addView(it.row) }
        window.layout(0, 0, 1272, 141)
        for (entry in built) {
            entry.row.layout(0, 0, 195, 63)
            entry.container.layout(0, 0, 190, 63)
            entry.container.getChildAt(0).layout(0, 0, 8, 8)
            entry.container.getChildAt(1).layout(0, 0, 8, 8)
            entry.battery.layout(195 - 86, 0, 195, 63)
        }
        return Tree(window, built)
    }

    /** A degenerate status-bar root (height 1) over one host row, for the cap/seat proofs. */
    private fun shortRootTree(rowHeight: Int, batteryWidth: Int, batteryHeight: Int): Tree {
        val window = FrameLayout(context)
        val built = row()
        window.addView(built.row)
        window.layout(0, 0, 1272, 1)
        built.row.layout(0, 0, 195, rowHeight)
        built.container.layout(0, 0, 190, rowHeight)
        built.container.getChildAt(0).layout(0, 0, 8, 8)
        built.container.getChildAt(1).layout(0, 0, 8, 8)
        built.battery.layout(0, 0, batteryWidth, batteryHeight)
        return Tree(window, listOf(built))
    }

    // --------------------------------------------------------------------------- shade/QS tree

    private companion object {
        const val QS_ROW_ID = 0x7f0f0201
        const val SHADE_ROW_ID = 0x7f0f0202
    }

    private fun namedShadeContext(): Context {
        val resources = NamedResources(
            context.resources,
            mapOf(
                QS_ROW_ID to "quick_qs_status_icons",
                SHADE_ROW_ID to "shade_header_system_icons"
            )
        )
        return FixedResourcesContext(context, resources)
    }

    private fun shadeRow(
        ctx: Context,
        rowId: Int,
        batteryFactory: (Context) -> View = { BatteryMeterView(it) }
    ): Row {
        val row = FrameLayout(ctx).apply { id = rowId }
        val container = FakeStatusIconContainer(ctx)
        val battery = batteryFactory(ctx)
        val wifi = SlotView(ctx, "wifi")
        val mobile = SlotView(ctx, "mobile")
        container.addView(wifi)
        container.addView(mobile)
        row.addView(container)
        row.addView(battery)
        return Row(row, container, battery)
    }

    /**
     * Lays the row out first and its children last: a `FrameLayout` re-layout with never-measured
     * children would put them back at 0x0, so the measured child boxes must be the final writes.
     */
    private fun layoutShadeRow(
        entry: Row,
        width: Int,
        height: Int,
        batteryLeft: Int,
        batteryRight: Int,
        x: Int = 0,
        y: Int = 0
    ) {
        entry.row.layout(x, y, x + width, y + height)
        entry.container.layout(0, 0, minOf(width, 22), height)
        if (entry.container.childCount > 0) entry.container.getChildAt(0).layout(0, 0, 4, 4)
        if (entry.container.childCount > 1) entry.container.getChildAt(1).layout(0, 0, 4, 4)
        entry.battery.layout(batteryLeft, 0, batteryRight, height)
    }

    private fun shadeTree(
        includeZero: Boolean = true,
        includeShadeRole: Boolean = false,
        includeExpanded: Boolean = true,
        batteryFactory: (Context) -> View = { BatteryMeterView(it) }
    ): ShadeTree {
        val ctx = namedShadeContext()
        val window = FrameLayout(context)
        val simple = shadeRow(ctx, QS_ROW_ID, batteryFactory)
        val expanded = if (includeExpanded) shadeRow(ctx, QS_ROW_ID, batteryFactory) else simple
        val zero = if (includeZero) shadeRow(ctx, QS_ROW_ID, batteryFactory) else null
        val shadeRole = if (includeShadeRole) shadeRow(ctx, SHADE_ROW_ID, batteryFactory) else null
        zero?.let { window.addView(it.row) }
        shadeRole?.let { window.addView(it.row) }
        window.addView(simple.row)
        if (includeExpanded) window.addView(expanded.row)
        window.layout(0, 0, 1272, 2772)
        layoutShadeRow(simple, 22, 112, 0, 22, x = 1096)
        if (includeExpanded) layoutShadeRow(expanded, 268, 63, 172, 268, x = 748)
        zero?.let { layoutShadeRow(it, 0, 0, 0, 0) }
        shadeRole?.let { layoutShadeRow(it, 268, 63, 172, 268, y = 200) }
        return ShadeTree(window, simple, expanded, zero, shadeRole)
    }

    /** The parent-offset walk from [ancestor] to [child], the same sum the runtime uses. */
    private fun offsetIn(ancestor: View, child: View): IntArray {
        var x = 0
        var y = 0
        var current: View = child
        while (current !== ancestor) {
            val parent = current.parent as? View ?: return intArrayOf(Int.MIN_VALUE, Int.MIN_VALUE)
            x += current.left - parent.scrollX
            y += current.top - parent.scrollY
            current = parent
        }
        return intArrayOf(x, y)
    }

    private fun settings() = ModuleSettings.DEFAULT.copy(
        enabled = true,
        sizePercent = 135,
        designStyle = DuoPrefs.DESIGN_OLD,
        offsetX = 0,
        lockRing = false,
        splitIndicators = false,
        indicatorsOffsetX = 0,
        hiddenStockIcons = "",
        hideOtherIcons = false
    )

    private fun features() = FeatureSet(
        BarOwner.DUO,
        DuoRenderer.CANVAS,
        setOf(DuoFeature.RING),
        SharedHook.entries.toSet()
    )

    private fun runtime(
        home: Tree,
        keyguard: KeyguardTree? = null,
        shade: ShadeTree? = null,
        settingsOverride: ModuleSettings = settings(),
        startMonitor: Boolean = false,
        surfaces: Set<IosV3Surface> = setOf(IosV3Surface.HOME),
        keyguardShowingProvider: () -> Boolean? = { null },
        clock: () -> Long = { SystemClock.uptimeMillis() }
    ): Pair<DuoRuntime, ActiveRegistry> {
        val registry = ActiveRegistry()
        val created = DuoRuntime(
            context = context,
            classLoader = context.classLoader,
            registry = registry,
            roots = DuoRoots(
                home = { home.window },
                keyguard = { keyguard?.header },
                shade = { shade?.window },
                bar = { home.window }
            ),
            settingsProvider = { settingsOverride },
            featuresProvider = { features() },
            surfaces = surfaces,
            installHooks = false,
            startMonitor = startMonitor,
            keyguardShowingProvider = keyguardShowingProvider,
            clock = clock
        )
        return created to registry
    }

    private fun visual(level: Int = 43, wifi: Int = 2) = DuoMapping.visual(
        level = level,
        charging = false,
        saver = false,
        showPercent = true,
        wifiLevel = wifi,
        cellLevel = 4,
        airplane = false,
        fgColor = BarTint.WHITE
    )

    private fun pixels(duo: DuoRuntime, host: View): Int {
        val bitmap = Bitmap.createBitmap(107, 121, Bitmap.Config.ARGB_8888)
        try {
            duo.gateForTest().drawViaHook(host, Canvas(bitmap))
            var count = 0
            for (x in 0 until bitmap.width) {
                for (y in 0 until bitmap.height) {
                    if ((bitmap.getPixel(x, y) ushr 24) != 0) count++
                }
            }
            return count
        } finally {
            bitmap.recycle()
        }
    }

    private fun renderBitmap(duo: DuoRuntime, host: View): Bitmap {
        val bitmap = Bitmap.createBitmap(107, 121, Bitmap.Config.ARGB_8888)
        duo.gateForTest().drawViaHook(host, Canvas(bitmap))
        return bitmap
    }

    // --------------------------------------------------------------------------- adoption/seat

    @Test
    fun `adopts one host per row at the 140 size and leaves the row width and battery visible`() {
        val tree = tree()
        val (duo, _) = runtime(tree)
        val battery = tree.rows[0].battery
        try {
            duo.start()
            assertEquals(1, duo.rowCountForTest())
            assertTrue(duo.gateForTest().isHost(battery))
            val spec = duo.gateForTest().spec(battery)
            assertNotNull(spec)
            assertEquals("side 107 at base 86 / 135 % / OLD", 107, spec!!.width)
            assertEquals("height 121", 121, spec.height)
            assertEquals("the row keeps its own width", 195, tree.rows[0].row.width)
            assertEquals("the stock battery is never hidden", View.VISIBLE, battery.visibility)

            assertEquals(1, duo.attachNowForTest())
            assertEquals("a second pass never adopts a second host", 1, duo.rowCountForTest())

            val edges = duo.gateForTest().rewriteLayout(battery, 109, 0, 195, 63)
            assertNotNull(edges)
            assertEquals("140 rest box left", 88, edges!![0])
            assertEquals("140 rest box top", -29, edges[1])
            assertEquals("row end", 195, edges[2])
            assertEquals("140 rest box bottom", 92, edges[3])
        } finally {
            duo.stop()
        }
        assertEquals("the vendor list is restored", listOf("alarm_clock"), tree.rows[0].container.mIgnoredSlots)
    }

    @Test
    fun `adoption logs the found home host once and the row facts`() {
        val tree = tree()
        val (duo, _) = runtime(tree)
        val battery = tree.rows[0].battery
        try {
            L.clearRecentForTest()
            duo.start()
            val log = L.recentText()
            assertEquals(
                "one host line per real transition",
                1,
                log.lineSequence().count { it.contains("duo host: stage=duo_host_home state=found") }
            )
            val rows = duo.diagnosticRows()
            assertTrue("the adopted home row is reported", rows.any { it.startsWith("duo row: surface=home ") })
            assertTrue("the pinned seat is the 107x121 140 box", rows.any { it.contains("seat=107x121") })

            pixels(duo, battery)
            assertTrue("the gate draw count is reported", duo.diagnosticRows().any { it.contains("draw=1") })
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `an empty home root logs a pending no_battery_row`() {
        val tree = tree(rows = 0)
        val (duo, _) = runtime(tree)
        try {
            L.clearRecentForTest()
            duo.start()
            val log = L.recentText()
            assertTrue(log.contains("duo host: stage=duo_host_home state=pending"))
            assertTrue(log.contains("reason=no_battery_row"))
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `a missing home root logs pending root_missing once`() {
        val registry = ActiveRegistry()
        val duo = DuoRuntime(
            context = context,
            classLoader = context.classLoader,
            registry = registry,
            roots = DuoRoots(home = { null }, bar = { null }),
            settingsProvider = { settings() },
            featuresProvider = { features() },
            surfaces = setOf(IosV3Surface.HOME),
            installHooks = false,
            startMonitor = false
        )
        try {
            L.clearRecentForTest()
            duo.start()
            val log = L.recentText()
            assertEquals(
                "one pending root_missing line",
                1,
                log.lineSequence().count {
                    it.contains("duo host: stage=duo_host_home state=pending") &&
                        it.contains("reason=root_missing")
                }
            )
            L.clearRecentForTest()
            duo.attachNowForTest()
            assertTrue(
                "an unchanged root does not repeat the line",
                L.recentText().lineSequence().none { it.contains("reason=root_missing") }
            )
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `offsetX moves the host end edge by dp times density`() {
        val tree = tree()
        val (duo, _) = runtime(tree, settingsOverride = settings().copy(offsetX = 8))
        val battery = tree.rows[0].battery
        try {
            duo.start()
            val density = context.resources.displayMetrics.density
            val edges = duo.gateForTest().rewriteLayout(battery, 109, 0, 195, 63)
            assertNotNull(edges)
            val end = 195 + (8 * density).toInt()
            assertEquals("the host end is row end + offsetX*density", end, edges!![2])
            assertEquals("the host grows left by the 107 px side", end - 107, edges[0])
            assertEquals("the host is vertically centred", -29, edges[1])
            assertEquals(92, edges[3])
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `wifi and cell are hidden through the row container and released on stop`() {
        val tree = tree()
        val (duo, _) = runtime(tree)
        val row = tree.rows[0]
        try {
            duo.start()
            assertTrue(row.container.mIgnoredSlots.containsAll(listOf("wifi", "mobile")))
            assertEquals(
                setOf("wifi", "mobile"),
                duo.hideResultForTest(row.battery)!!.addedSlots.toSet()
            )
        } finally {
            duo.stop()
        }
        assertEquals("release restores exactly the vendor list", listOf("alarm_clock"), row.container.mIgnoredSlots)
    }

    @Test
    fun `the host draws exactly one ring and the registry records the draw`() {
        val tree = tree()
        val (duo, _) = runtime(tree)
        val battery = tree.rows[0].battery
        try {
            duo.start()
            duo.render(visual(), { BarTint.WHITE })
            assertTrue(pixels(duo, battery) > 0)
            assertEquals("one ring draw per host frame", 1, duo.gateForTest().drawCalls(battery))
            assertEquals(107, duo.gateForTest().lastDrawSize(battery)!![0])
            assertEquals(121, duo.gateForTest().lastDrawSize(battery)!![1])
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `home at rest paints the same pixels as DuoCanvasRing at 107 x 121`() {
        val tree = tree(batteryFactory = { CountingBatteryMeterView(it) })
        val (duo, _) = runtime(tree)
        val battery = tree.rows[0].battery
        try {
            duo.start()
            duo.render(visual(), { BarTint.WHITE })
            val actual = renderBitmap(duo, battery)
            try {
                val expected = Bitmap.createBitmap(107, 121, Bitmap.Config.ARGB_8888)
                try {
                    val renderer = duo.renderersForTest().single()
                    DuoCanvasRing(classic = true).draw(
                        Canvas(expected),
                        107,
                        121,
                        duo.stateForTest().currentVisual(),
                        renderer.tint
                    )
                    assertTrue("host pixels must equal the 140 Canvas painter", expected.sameAs(actual))
                } finally {
                    expected.recycle()
                }
            } finally {
                actual.recycle()
            }
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `lock and split settings move the drawing without moving the host`() {
        val tree = tree()
        val (duo, _) = runtime(
            tree,
            settingsOverride = settings().copy(lockRing = true, splitIndicators = true, indicatorsOffsetX = 6)
        )
        try {
            duo.start()
            duo.attachNowForTest()
            val battery = tree.rows[0].battery
            val lock = duo.lockForTest(battery)
            assertNotNull(lock)
            assertEquals(
                6 * context.resources.displayMetrics.density,
                duo.indicatorShiftForTest(),
                0.001f
            )
            assertEquals("the host spec is unchanged by lock/split", 107, duo.gateForTest().spec(battery)!!.width)
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `burn-in is one pixel left on an odd hour`() {
        val tree = tree()
        val (duo, _) = runtime(tree, settingsOverride = settings().copy(burnInEnabled = true))
        try {
            duo.start()
            duo.setBurnInHourForTest(1L)
            duo.refreshBurnIn()
            assertEquals(-1f, duo.burnedInForTest(), 0.001f)
        } finally {
            duo.stop()
        }
    }

    // --------------------------------------------------------------------------- D1-A

    @Test
    fun `D1-A stops only the home host while the panel is open and draws again when it closes`() {
        val tree = tree()
        val (duo, _) = runtime(tree)
        val battery = tree.rows[0].battery
        try {
            duo.start()
            duo.render(visual(), { BarTint.WHITE })
            assertTrue("home draws at rest", pixels(duo, battery) > 0)

            duo.onPanelOpen(true)
            assertTrue(duo.panelOpenForTest())
            assertEquals("home draws nothing while the panel is open", 0, pixels(duo, battery))

            duo.onPanelOpen(false)
            assertFalse(duo.panelOpenForTest())
            assertTrue("home draws again after close", pixels(duo, battery) > 0)
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `the panel flag is O(1) and invalidates the home host once per edge`() {
        val tree = tree(batteryFactory = { CountingBatteryMeterView(it) })
        val (duo, _) = runtime(tree)
        val battery = tree.rows[0].battery as CountingBatteryMeterView
        try {
            duo.start()
            duo.attachNowForTest()
            battery.invalidations = 0
            repeat(50) { duo.onPanelOpen(true) }
            assertTrue(duo.panelOpenForTest())
            assertEquals("one invalidate on the open edge", 1, battery.invalidations)
            repeat(50) { duo.onPanelOpen(false) }
            assertFalse(duo.panelOpenForTest())
            assertEquals("one more on the close edge", 2, battery.invalidations)
        } finally {
            duo.stop()
        }
    }

    // --------------------------------------------------------------------------- one DuoState

    @Test
    fun `two rows share one DuoState and one state change reaches both`() {
        // Exactly one host per surface, so the two rows are two surfaces (home + keyguard), which is
        // also the shape the runtime runs in the field.
        val home = tree()
        val kg = keyguardTree()
        val (duo, _) = keyguardRuntime(home, kg)
        try {
            duo.start()
            assertEquals(2, duo.rowCountForTest())
            val renderers = duo.renderersForTest()
            assertEquals(2, renderers.size)
            assertSame("every row reads the runtime's one state", duo.stateForTest(), renderers[0].stateForTest)
            assertSame(duo.stateForTest(), renderers[1].stateForTest)

            duo.render(visual(level = 55), { BarTint.WHITE })
            assertSame(
                "one visual instance reaches both rows",
                renderers[0].visualForTest,
                renderers[1].visualForTest
            )
            assertSame(
                "the same instance is the shared state's current visual",
                duo.stateForTest().currentVisual(),
                renderers[0].visualForTest
            )
            assertTrue(pixels(duo, home.rows[0].battery) > 0)
            assertTrue(pixels(duo, kg.battery) > 0)
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `a late subscriber receives the adopted visual`() {
        val tree = tree()
        val (duo, _) = runtime(tree)
        try {
            duo.start()
            val adopted = visual(level = 61)
            duo.render(adopted, { BarTint.WHITE })
            val state = duo.stateForTest()
            var late: DuoVisual? = null
            val sub = state.subscribe { late = it }
            try {
                assertSame("subscribe delivers the adopted visual immediately", state.currentVisual(), late)
            } finally {
                sub.close()
            }
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `DuoState adopt fans one instance out and respects deliveriesEnabled`() {
        val state = DuoState(context, log = {})
        val first = ArrayList<DuoVisual>()
        val second = ArrayList<DuoVisual>()
        val a = state.subscribe { first += it }
        val b = state.subscribe { second += it }
        try {
            val adopted = visual(level = 37)
            state.adopt(adopted)
            assertSame(adopted, state.currentVisual())
            assertSame(adopted, first.last())
            assertSame(adopted, second.last())
            assertSame("both subscribers got the same instance", first.last(), second.last())

            val beforeStop = first.size
            state.stop()
            val afterStop = visual(level = 12)
            state.adopt(afterStop)
            assertSame("the visual still updates after stop", afterStop, state.currentVisual())
            assertEquals("stop silences fan-out", beforeStop, first.size)
        } finally {
            a.close()
            b.close()
        }
    }

    // --------------------------------------------------------------------------- touch

    @Test
    fun `a touch on the drawn ring maps to the home row`() {
        val tree = tree()
        val (duo, _) = runtime(tree)
        val battery = tree.rows[0].battery
        try {
            duo.start()
            duo.attachNowForTest()
            val location = IntArray(2)
            battery.getLocationOnScreen(location)
            val width = battery.width
            val height = battery.height
            val event = MotionEvent.obtain(
                0L,
                0L,
                MotionEvent.ACTION_DOWN,
                0f + location[0],
                (height - width / 2f) + location[1],
                0
            )
            try {
                assertEquals("home" to DuoPart.RING, duo.hitForTest(event, battery))
            } finally {
                event.recycle()
            }
        } finally {
            duo.stop()
        }
    }

    // --------------------------------------------------------------------------- mode wiring

    @Test
    fun `entering DUO builds and starts the runtime and stop releases the registry label`() {
        val tree = tree()
        val key = ModeKey()
        var built: DuoRuntime? = null
        key.register(
            Mode.DUO,
            ModeFactory { reg ->
                DuoRuntime(
                    context = context,
                    classLoader = context.classLoader,
                    registry = reg,
                    roots = DuoRoots(home = { tree.window }, bar = { tree.window }),
                    settingsProvider = { settings() },
                    featuresProvider = { features() },
                    surfaces = setOf(io.github.kvmy666.duostatusbar.hook.v3.IosV3Surface.HOME),
                    installHooks = false,
                    startMonitor = false
                ).also { built = it }
            }
        )
        val proof = key.enter(Mode.DUO)
        assertTrue("the factory built the runtime", proof.built)
        assertEquals(Mode.DUO, key.current())
        assertNotNull(built)
        assertEquals(1, built!!.rowCountForTest())

        val off = key.enter(Mode.OFF)
        assertEquals(Mode.OFF, key.current())
        assertTrue("the runtime released every label", off.leftovers.isEmpty())
        assertTrue("stop releases the gate", built!!.gateForTest().isEmpty())
        assertTrue(built!!.diagnosticsLine().contains("registryEmpty=true"))
    }

    // --------------------------------------------------------------------------- P2c keyguard + D2

    private fun keyguardRuntime(
        home: Tree,
        keyguard: KeyguardTree,
        settingsOverride: ModuleSettings = settings(),
        keyguardShowingProvider: () -> Boolean? = { null },
        clock: () -> Long = { SystemClock.uptimeMillis() }
    ): Pair<DuoRuntime, ActiveRegistry> = runtime(
        home = home,
        keyguard = keyguard,
        settingsOverride = settingsOverride,
        surfaces = setOf(IosV3Surface.HOME, IosV3Surface.KEYGUARD),
        keyguardShowingProvider = keyguardShowingProvider,
        clock = clock
    )

    @Test
    fun `keyguard real layout adopts one host at the row end and leaves the stock row intact`() {
        val home = tree()
        val kg = keyguardTree()
        val (duo, _) = keyguardRuntime(home, kg)
        try {
            duo.start()
            assertEquals("one host per surface row (home + keyguard)", 2, duo.rowCountForTest())
            assertTrue(duo.gateForTest().isHost(kg.battery))
            val spec = duo.gateForTest().spec(kg.battery)
            assertNotNull(spec)
            assertEquals(107, spec!!.width)
            assertEquals(121, spec.height)
            assertEquals("the keyguard row keeps its stock width", 107, kg.container.width)
            assertTrue(
                "wifi/mobile go through the row container's own ignored slots",
                kg.container.mIgnoredSlots.containsAll(listOf("wifi", "mobile"))
            )
            assertEquals("the stock keyguard battery is never hidden", View.VISIBLE, kg.battery.visibility)

            val edges = duo.gateForTest().rewriteLayout(kg.battery, 0, -13, 107, 108)
            assertNotNull(edges)
            assertEquals("host box left", 0, edges!![0])
            assertEquals("host box keeps the measured top", -13, edges[1])
            assertEquals("host box right edge is the row end", 107, edges[2])
            assertEquals("host box bottom", 108, edges[3])

            duo.render(visual(), { BarTint.WHITE })
            assertTrue("keyguard host draws at rest", pixels(duo, kg.battery) > 0)
        } finally {
            duo.stop()
        }
        assertEquals(
            "release restores exactly the vendor ignore list",
            listOf("alarm_clock"),
            kg.container.mIgnoredSlots
        )
    }

    @Test
    fun `D2 extends the keyguard header clip to the ring ink and restores the vendor rect`() {
        val home = tree()
        val kg = keyguardTree()
        val (duo, _) = keyguardRuntime(home, kg)
        try {
            duo.start()
            // The measured host sits at header y 43 + (-13) = 30; ink bottom 118.4397 + 30 -> 149.
            assertEquals(
                "registration extends the 141 px vendor header to the 149 px ink bottom",
                Rect(0, 0, 1272, 149),
                kg.header.clipBounds
            )
            assertEquals("the vendor top edge is kept", 0, kg.header.clipBounds!!.top)

            // The vendor re-applies its own rect on every layout; the before-hook extends the copy.
            val vendor = Rect(0, 0, 1272, 120)
            assertEquals(
                "a live vendor update is extended from the vendor original",
                Rect(0, 0, 1272, 149),
                duo.clipsForTest().onVendorSetClipBounds(kg.header, vendor)
            )

            val unrelated = FrameLayout(context)
            unrelated.clipBounds = Rect(1, 1, 5, 5)
            assertNull(
                "an unregistered view is never touched (identity-scoped hook)",
                duo.clipsForTest().onVendorSetClipBounds(unrelated, Rect(0, 0, 9, 9))
            )
            assertEquals(Rect(1, 1, 5, 5), unrelated.clipBounds)
        } finally {
            duo.stop()
        }
        assertEquals(
            "release restores the vendor's last ORIGINAL rect, unmodified",
            Rect(0, 0, 1272, 120),
            kg.header.clipBounds
        )
    }

    @Test
    fun `D1-A draws the keyguard at rest while only home skips and home resumes after close`() {
        val home = tree()
        val kg = keyguardTree()
        val (duo, _) = keyguardRuntime(home, kg)
        try {
            duo.start()
            duo.render(visual(), { BarTint.WHITE })
            assertTrue("home draws at rest", pixels(duo, home.rows[0].battery) > 0)
            assertTrue("keyguard draws on the lock screen", pixels(duo, kg.battery) > 0)

            duo.onPanelOpen(true)
            assertEquals(
                "only home skips while the panel moves",
                0,
                pixels(duo, home.rows[0].battery)
            )
            assertTrue(
                "the keyguard host keeps drawing while the panel is open",
                pixels(duo, kg.battery) > 0
            )

            duo.onPanelOpen(false)
            assertTrue("home draws again after close/unlock", pixels(duo, home.rows[0].battery) > 0)
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `keyguard host skips painting while the keyguard is not showing`() {
        val home = tree()
        val kg = keyguardTree()
        val shade = shadeTree()
        var showing: Boolean? = false
        val (duo, _) = runtime(
            home = home,
            keyguard = kg,
            shade = shade,
            surfaces = shadeSurfaces,
            keyguardShowingProvider = { showing }
        )
        try {
            duo.start()
            duo.render(visual(), { BarTint.WHITE })
            assertEquals("hidden keyguard paints no ring ink", 0, pixels(duo, kg.battery))
            assertTrue("home still draws while the keyguard is hidden", pixels(duo, home.rows[0].battery) > 0)
            assertTrue("shade rows still draw while the keyguard is hidden", pixels(duo, shade.simple.battery) > 0)

            showing = true
            duo.render(visual(), { BarTint.WHITE })
            assertTrue("a showing keyguard paints the ring", pixels(duo, kg.battery) > 0)

            showing = null
            duo.render(visual(), { BarTint.WHITE })
            assertTrue("an unknown lock state draws (fail-silent)", pixels(duo, kg.battery) > 0)
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `an unlock event keeps the keyguard host and the home size owner`() {
        val home = tree()
        val kg = keyguardTree()
        val (duo, _) = keyguardRuntime(home, kg)
        try {
            duo.start()
            assertTrue("home is the size owner", duo.sizeOwnerIsHomeForTest())
            assertEquals(2, duo.rowCountForTest())
            duo.onUnlock()
            assertEquals("unlock never unregisters the keyguard host", 2, duo.attachNowForTest())
            assertTrue(duo.gateForTest().isHost(kg.battery))
            assertTrue("home stays the size owner", duo.sizeOwnerIsHomeForTest())
            assertEquals(86, duo.sizeBaseForTest())
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `unlock hides the keyguard row through the transition even while the provider still reports locked`() {
        val home = tree()
        val kg = keyguardTree()
        var showing = true
        var now = 1000L
        val (duo, _) = keyguardRuntime(
            home,
            kg,
            keyguardShowingProvider = { showing },
            clock = { now }
        )
        try {
            duo.start()
            duo.render(visual(), { BarTint.WHITE })
            assertTrue("keyguard draws on the lock screen", pixels(duo, kg.battery) > 0)

            // The provider still reports locked while the going-away transition runs; the keyguard row
            // must already stop painting so it cannot draw through the transition.
            duo.onUnlock()
            duo.render(visual(), { BarTint.WHITE })
            assertEquals(
                "the keyguard row stops on unlock even while the provider still reports locked",
                0,
                pixels(duo, kg.battery)
            )
            assertTrue("home draws after unlock", pixels(duo, home.rows[0].battery) > 0)

            // Fail-open after the grace: with the provider still locked, the row draws again.
            now += 701L
            duo.render(visual(), { BarTint.WHITE })
            assertTrue("after the grace the keyguard row draws again (fail-open)", pixels(duo, kg.battery) > 0)

            // The provider confirms the unlock: still hidden.
            showing = false
            duo.render(visual(), { BarTint.WHITE })
            assertEquals("a confirmed unlock keeps the keyguard row hidden", 0, pixels(duo, kg.battery))

            // A re-lock paints the keyguard again.
            showing = true
            duo.render(visual(), { BarTint.WHITE })
            assertTrue("a re-lock paints the keyguard again", pixels(duo, kg.battery) > 0)
        } finally {
            duo.stop()
        }
    }

    // --------------------------------------------------------------------------- P2d shade/QS

    private val shadeSurfaces = setOf(
        IosV3Surface.HOME,
        IosV3Surface.KEYGUARD,
        IosV3Surface.SHADE,
        IosV3Surface.QS
    )

    @Test
    fun `shade real layout adopts one host per QS row at the row end and keeps the row intact`() {
        val home = tree()
        val shade = shadeTree()
        val (duo, _) = runtime(home = home, shade = shade, surfaces = shadeSurfaces)
        try {
            duo.start()
            // Home plus the two real quick_qs rows; the measured 0x0 combined-shade row is refused.
            assertEquals("one host per real row", 3, duo.rowCountForTest())
            assertTrue(duo.gateForTest().isHost(shade.simple.battery))
            assertTrue(duo.gateForTest().isHost(shade.expanded.battery))
            assertFalse(
                "a 0x0 row is never adopted",
                duo.gateForTest().isHost(shade.zero!!.battery)
            )
            assertFalse(
                "a row whose battery stayed 0x0 is not in the host set",
                duo.hostsForTest().contains(shade.zero.battery)
            )

            assertEquals("the QS simple row keeps its measured width", 22, shade.simple.row.width)
            assertEquals("the QS expanded row keeps its measured width", 268, shade.expanded.row.width)
            assertEquals(107, duo.gateForTest().spec(shade.simple.battery)!!.width)
            assertEquals(121, duo.gateForTest().spec(shade.simple.battery)!!.height)

            val simpleEdges =
                duo.gateForTest().rewriteLayout(shade.simple.battery, 0, 0, 22, 112)
            assertNotNull(simpleEdges)
            assertEquals("host box at the row end", 22, simpleEdges!![2])
            assertEquals("ring anchor is the battery's own end edge", shade.simple.battery.right, simpleEdges[2])
            assertEquals("the 140 side grows left of the row end", 22 - 107, simpleEdges[0])
            assertEquals("the host is vertically centred", (112 - 121) / 2, simpleEdges[1])
            assertTrue("the host may overflow the 112 px row (R-CLIP)", simpleEdges[3] > 112)

            val expandedEdges =
                duo.gateForTest().rewriteLayout(shade.expanded.battery, 172, 0, 268, 63)
            assertNotNull(expandedEdges)
            assertEquals("host box at the expanded row end", 268, expandedEdges!![2])
            assertEquals(
                "the expanded battery is already at the row end",
                shade.expanded.battery.right,
                expandedEdges[2]
            )
            assertEquals(268 - 107, expandedEdges[0])
            assertEquals((63 - 121) / 2, expandedEdges[1])

            assertTrue(
                "wifi/mobile go through each row's own ignored slots",
                shade.simple.container.mIgnoredSlots.containsAll(listOf("wifi", "mobile"))
            )
            assertTrue(shade.expanded.container.mIgnoredSlots.containsAll(listOf("wifi", "mobile")))
            assertEquals("the stock battery is never hidden", View.VISIBLE, shade.simple.battery.visibility)
            assertEquals(View.VISIBLE, shade.expanded.battery.visibility)

            duo.render(visual(), { BarTint.WHITE })
            assertTrue("the simple QS host draws", pixels(duo, shade.simple.battery) > 0)
            assertTrue("the expanded QS host draws", pixels(duo, shade.expanded.battery) > 0)
            assertEquals("exactly one ring draw per host", 1, duo.gateForTest().drawCalls(shade.simple.battery))
            assertEquals(1, duo.gateForTest().drawCalls(shade.expanded.battery))

            // The host lives inside the row: translating the row moves the host by the same delta,
            // and a re-attach never creates a second host/ring for that row.
            val before = offsetIn(shade.window, shade.expanded.battery)
            shade.expanded.row.offsetLeftAndRight(40)
            shade.expanded.row.offsetTopAndBottom(9)
            val after = offsetIn(shade.window, shade.expanded.battery)
            assertEquals("the host follows the row horizontally", before[0] + 40, after[0])
            assertEquals("the host follows the row vertically", before[1] + 9, after[1])
            val rowsBefore = duo.rowCountForTest()
            val adoptedBefore = duo.adoptCallsForTest()
            duo.attachNowForTest()
            assertEquals("a moved row keeps its one host", rowsBefore, duo.rowCountForTest())
            assertEquals("a moved row is not re-adopted", adoptedBefore, duo.adoptCallsForTest())
            assertEquals(3, duo.gateForTest().count())
        } finally {
            duo.stop()
        }
        assertEquals(listOf("alarm_clock"), shade.simple.container.mIgnoredSlots)
        assertEquals(listOf("alarm_clock"), shade.expanded.container.mIgnoredSlots)
    }

    @Test
    fun `two quick_qs instances get distinct hosts and the 0x0 third row is refused`() {
        val home = tree()
        val shade = shadeTree()
        val (duo, _) = runtime(home = home, shade = shade, surfaces = shadeSurfaces)
        try {
            duo.start()
            val hosts = duo.hostsForTest()
            assertEquals(3, hosts.size)
            assertNotSame(
                "the two quick_qs instances are never one shared host",
                shade.simple.battery,
                shade.expanded.battery
            )
            val simpleRenderer = duo.gateForTest().spec(shade.simple.battery)!!.renderer
            val expandedRenderer = duo.gateForTest().spec(shade.expanded.battery)!!.renderer
            assertNotSame(
                "each row owns its renderer (no shared registry identity)",
                simpleRenderer,
                expandedRenderer
            )
            assertEquals(3, hosts.toSet().size)
            assertFalse(hosts.contains(shade.zero!!.battery))
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `one DuoState reaches home keyguard shade and QS rows`() {
        val home = tree()
        val kg = keyguardTree()
        val shade = shadeTree()
        val (duo, _) = runtime(
            home = home,
            keyguard = kg,
            shade = shade,
            surfaces = shadeSurfaces
        )
        try {
            duo.start()
            assertEquals("home + keyguard + two real shade rows", 4, duo.rowCountForTest())
            val state = duo.stateForTest()
            val renderers = duo.renderersForTest()
            assertEquals(4, renderers.size)
            renderers.forEach { renderer ->
                assertSame("every row reads the runtime's one DuoState", state, renderer.stateForTest)
            }

            duo.render(visual(level = 55), { BarTint.WHITE })
            val first = renderers[0].visualForTest
            renderers.forEach { renderer ->
                assertSame("one state change reaches every row as one instance", first, renderer.visualForTest)
            }
            assertSame("that instance is the state's current visual", state.currentVisual(), first)

            assertTrue(pixels(duo, home.rows[0].battery) > 0)
            assertTrue(pixels(duo, kg.battery) > 0)
            assertTrue(pixels(duo, shade.simple.battery) > 0)
            assertTrue(pixels(duo, shade.expanded.battery) > 0)
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `the panel callback is O(1) and only the home row stops drawing`() {
        val home = tree(batteryFactory = { CountingBatteryMeterView(it) })
        val shade = shadeTree(batteryFactory = { CountingBatteryMeterView(it) })
        val (duo, _) = runtime(home = home, shade = shade, surfaces = shadeSurfaces)
        val homeBattery = home.rows[0].battery as CountingBatteryMeterView
        val simpleBattery = shade.simple.battery as CountingBatteryMeterView
        val expandedBattery = shade.expanded.battery as CountingBatteryMeterView
        try {
            duo.start()
            duo.resetPanelCountersForTest()
            IosV3RowDiscovery.resetWalkCountForTest()
            val state = duo.stateForTest()
            state.currentVisualReadsForTest = 0
            state.countCurrentVisualReadsForTest = true
            homeBattery.invalidations = 0
            simpleBattery.invalidations = 0
            expandedBattery.invalidations = 0

            repeat(50) { duo.onPanelOpen(true) }
            assertTrue(duo.panelOpenForTest())
            assertEquals("one invalidate on the open edge", 1, homeBattery.invalidations)
            assertEquals("the QS rows are never invalidated by the panel flag", 0, simpleBattery.invalidations)
            assertEquals(0, expandedBattery.invalidations)
            assertEquals("no discovery walk", 0, IosV3RowDiscovery.walkCountForTest())
            assertEquals("no attach pass", 0, duo.attachPassesForTest())
            assertEquals("no gate registration/adoption", 0, duo.adoptCallsForTest())
            assertEquals("no state read", 0, state.currentVisualReadsForTest)

            repeat(50) { duo.onPanelOpen(false) }
            assertFalse(duo.panelOpenForTest())
            assertEquals("one more invalidate on the close edge", 2, homeBattery.invalidations)
            assertEquals(0, simpleBattery.invalidations)
            assertEquals(0, expandedBattery.invalidations)
            assertEquals(0, IosV3RowDiscovery.walkCountForTest())
            assertEquals(0, duo.attachPassesForTest())
            assertEquals(0, duo.adoptCallsForTest())
            assertEquals(0, state.currentVisualReadsForTest)

            // Home skips while the panel is open; the shade/QS rows keep drawing.
            duo.onPanelOpen(true)
            duo.render(visual(), { BarTint.WHITE })
            assertEquals("home draws nothing while the panel is open", 0, pixels(duo, homeBattery))
            assertTrue("a shade row keeps drawing", pixels(duo, simpleBattery) > 0)
            assertTrue("the other shade row keeps drawing", pixels(duo, expandedBattery) > 0)
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `showInQs only adopts the proven QS rows and showInShade alone keeps the shade row`() {
        val home = tree()
        val shade = shadeTree(includeZero = false, includeShadeRole = true)
        val (duo, _) = runtime(
            home = home,
            shade = shade,
            surfaces = shadeSurfaces,
            settingsOverride = settings().copy(showInQs = false, showInShade = true)
        )
        try {
            duo.start()
            assertEquals("home + the one proven shade row", 2, duo.rowCountForTest())
            assertTrue(duo.gateForTest().isHost(shade.shadeRole!!.battery))
            assertFalse("the QS rows are filtered out", duo.gateForTest().isHost(shade.simple.battery))
            assertFalse(duo.gateForTest().isHost(shade.expanded.battery))
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `an unproven shade role falls back to the locator candidates`() {
        val home = tree()
        val shade = shadeTree(includeZero = false)
        // A row whose ancestry proves nothing: its id resolves to no known role.
        val unknownContext = namedShadeContext()
        val unknown = shadeRow(unknownContext, 0x7f0f0299)
        shade.window.addView(unknown.row)
        layoutShadeRow(unknown, 100, 50, 40, 100, y = 400)
        val (duo, _) = runtime(
            home = home,
            shade = shade,
            surfaces = shadeSurfaces,
            settingsOverride = settings().copy(showInQs = true, showInShade = false)
        )
        try {
            duo.start()
            // One host per surface (shade + qs) remains the hard rule; the unproven role only drops
            // the per-role filtering, never the one-per-surface bound.
            assertEquals("home + two shade-window hosts", 3, duo.rowCountForTest())
            assertTrue(duo.gateForTest().isHost(shade.simple.battery))
            assertTrue(duo.gateForTest().isHost(shade.expanded.battery))
            assertFalse(duo.gateForTest().isHost(unknown.battery))
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `F2 overlap force is active for an overflowing host and restored on stop`() {
        val home = tree()
        val kg = keyguardTree()
        // Make the vendor's effective value explicit so the restore is observable.
        kg.header.forceHasOverlappingRendering(true)
        assertTrue(kg.header.hasOverlappingRendering)
        val (duo, _) = runtime(
            home = home,
            keyguard = kg,
            surfaces = setOf(IosV3Surface.HOME, IosV3Surface.KEYGUARD)
        )
        try {
            duo.start()
            assertFalse(
                "the overflowing keyguard header opts out of the alpha bounds clip (F2)",
                kg.header.hasOverlappingRendering
            )
        } finally {
            duo.stop()
        }
        assertTrue(
            "the effective value is restored verbatim on stop",
            kg.header.hasOverlappingRendering
        )
    }

    // --------------------------------------------------------------------------- R41-A locator/size

    @Test
    fun `degenerate root caps at the host row and the seat scales with the percentage`() {
        val tree = shortRootTree(rowHeight = 90, batteryWidth = 84, batteryHeight = 90)
        val sides = listOf(50 to 39, 100 to 78, 200 to 90).map { (percent, expected) ->
            val (duo, _) = runtime(tree, settingsOverride = settings().copy(sizePercent = percent))
            try {
                duo.start()
                assertEquals("home ink is the base", 84, duo.sizeBaseForTest())
                val spec = duo.gateForTest().spec(tree.rows[0].battery)
                assertNotNull(spec)
                assertEquals("the host row height caps a 1 px root at $percent %", expected, spec!!.width)
                spec.width
            } finally {
                duo.stop()
            }
        }
        assertEquals("the three percentages are distinct seats", 3, sides.toSet().size)
        for (index in 1 until sides.size) {
            assertTrue("seats must rise with the percentage: $sides", sides[index] > sides[index - 1])
        }
    }

    @Test
    fun `a row layout change 1 to 63 recomputes the size exactly once`() {
        val tree = shortRootTree(rowHeight = 1, batteryWidth = 84, batteryHeight = 63)
        val (duo, _) = runtime(tree, settingsOverride = settings().copy(sizePercent = 100))
        try {
            duo.start()
            assertEquals(1, duo.rowCountForTest())
            assertEquals("a 1 px cap is unknown, never a cap", 0, duo.sizeRecomputesForTest())

            tree.rows[0].row.layout(0, 0, 195, 63)
            tree.rows[0].container.layout(0, 0, 190, 63)
            tree.rows[0].battery.layout(0, 0, 84, 63)
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals("one recompute per real layout pass", 1, duo.sizeRecomputesForTest())
            assertEquals("the row height is the new cap", 63, duo.gateForTest().spec(tree.rows[0].battery)!!.width)
            assertEquals("the layout recheck never re-bases", 84, duo.sizeBaseForTest())
            assertEquals("the stock instance stays the owner", tree.rows[0].battery, duo.sizeOwnerViewForTest())

            // An identical layout pass is idempotent: no second recompute.
            tree.rows[0].row.layout(0, 0, 195, 63)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, duo.sizeRecomputesForTest())
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `two shade rows give one host named shade and one named qs`() {
        val home = tree(rows = 0)
        val shade = shadeTree()
        val (duo, _) = runtime(
            home = home,
            shade = shade,
            surfaces = setOf(IosV3Surface.SHADE, IosV3Surface.QS)
        )
        try {
            duo.start()
            assertEquals("exactly one host per shade-window surface", 2, duo.rowCountForTest())
            val rowLines = duo.diagnosticRows().filter { it.startsWith("duo row: surface=") }
            assertEquals(1, rowLines.count { it.contains("surface=shade ") })
            assertEquals(1, rowLines.count { it.contains("surface=qs ") })
            assertTrue(duo.gateForTest().isHost(shade.simple.battery))
            assertTrue(duo.gateForTest().isHost(shade.expanded.battery))
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `a GONE keyguard stub is never adopted`() {
        val home = tree()
        val kg = keyguardTree()
        kg.header.visibility = View.GONE
        val (duo, _) = runtime(
            home = home,
            keyguard = kg,
            surfaces = setOf(IosV3Surface.HOME, IosV3Surface.KEYGUARD)
        )
        try {
            duo.start()
            assertEquals("only the live home surface adopts a host", 1, duo.rowCountForTest())
            assertFalse("the GONE keyguard stub must never be a host", duo.gateForTest().isHost(kg.battery))
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `a pending U1 row recovers once the cap row and battery are laid out`() {
        val tree = shortRootTree(rowHeight = 0, batteryWidth = 0, batteryHeight = 0)
        val (duo, _) = runtime(tree)
        try {
            duo.start()
            assertEquals("a 0x0 row/root stays pending", 0, duo.rowCountForTest())
            assertTrue(duo.gateForTest().isEmpty())
            assertEquals(0, duo.sizeBaseForTest())

            tree.window.layout(0, 0, 1272, 117)
            tree.rows[0].row.layout(0, 0, 195, 90)
            tree.rows[0].container.layout(0, 0, 190, 90)
            tree.rows[0].battery.layout(109, 0, 195, 63)
            assertEquals(1, duo.attachNowForTest())

            assertTrue("the recovered row is the host", duo.gateForTest().isHost(tree.rows[0].battery))
            assertEquals("the battery ink is the base", 86, duo.sizeBaseForTest())
            val spec = duo.gateForTest().spec(tree.rows[0].battery)
            assertNotNull(spec)
            assertEquals("135 % of 86 ink under a sane 117 cap", 107, spec!!.width)
            assertEquals(121, spec.height)
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `zero ink adopts no host and leaves the stock battery visible`() {
        val tree = tree()
        tree.rows[0].battery.layout(0, 0, 0, 0)
        val (duo, _) = runtime(tree)
        try {
            duo.start()
            assertEquals("an unmeasurable ink stays pending", 0, duo.rowCountForTest())
            assertTrue(duo.gateForTest().isEmpty())
            assertEquals(View.VISIBLE, tree.rows[0].battery.visibility)
            assertEquals(0, duo.sizeBaseForTest())
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `zero ink logs one pending ink_zero line and no premature found`() {
        val tree = tree()
        tree.rows[0].battery.layout(0, 0, 0, 0)
        val (duo, _) = runtime(tree)
        try {
            L.clearRecentForTest()
            duo.start()
            val log = L.recentText()
            assertEquals(
                "one pending ink_zero line",
                1,
                log.lineSequence().count {
                    it.contains("duo host: stage=duo_host_home state=pending") &&
                        it.contains("reason=ink_zero")
                }
            )
            assertTrue("the pending candidate size is reported", log.contains("size=0x0"))
            assertTrue(
                "zero ink is never reported as a found host",
                log.lineSequence().none {
                    it.contains("duo host: stage=duo_host_home state=found")
                }
            )
            L.clearRecentForTest()
            duo.attachNowForTest()
            assertTrue(
                "an unchanged pending state does not repeat",
                L.recentText().lineSequence().none { it.contains("reason=ink_zero") }
            )
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `a 1x1 capture stays pending and a later real measure captures the base`() {
        val tree = tree()
        tree.rows[0].battery.layout(0, 0, 1, 1)
        val (duo, _) = runtime(tree)
        try {
            duo.start()
            assertEquals("a 1x1 ghost is never adopted", 0, duo.rowCountForTest())
            assertFalse("the stock battery is not a host", duo.gateForTest().isHost(tree.rows[0].battery))
            assertEquals("a 1x1 ink is not a base", 0, duo.sizeBaseForTest())

            tree.rows[0].battery.layout(109, 0, 195, 63)
            assertEquals(1, duo.attachNowForTest())
            assertTrue("the real stock measure is the host", duo.gateForTest().isHost(tree.rows[0].battery))
            assertEquals("the real ink pins the base", 86, duo.sizeBaseForTest())
            assertEquals("the real instance owns the size", tree.rows[0].battery, duo.sizeOwnerViewForTest())
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `a gated host never re-bases the pinned owner`() {
        val tree = tree()
        val battery = tree.rows[0].battery
        val (duo, _) = runtime(tree)
        try {
            duo.start()
            assertEquals(86, duo.sizeBaseForTest())
            assertEquals(tree.rows[0].battery, duo.sizeOwnerViewForTest())
            val cap = duo.sizeCapForTest()

            // The gate resized the host to its own seat; a layout recheck must not read it back as ink.
            battery.layout(88, -29, 195, 92)
            duo.requestSizeRecheckForTest()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("the base is pinned to the stock ink", 86, duo.sizeBaseForTest())
            assertEquals("the cap is refreshed, not re-based", cap, duo.sizeCapForTest())
            assertEquals("the same stock instance owns the size", battery, duo.sizeOwnerViewForTest())

            duo.attachNowForTest()
            assertEquals("a later attach never re-bases from the gated host", 86, duo.sizeBaseForTest())
            assertEquals(107, duo.gateForTest().spec(battery)!!.width)
            assertEquals(121, duo.gateForTest().spec(battery)!!.height)
        } finally {
            duo.stop()
        }
    }

    // --------------------------------------------------------------------------- R42-HOTFIX size

    // A transient 15 px root is below the sane cap floor. It must never collapse a proven 107x121
    // seat (the field reports showed seats shrinking to 15/17 after a layout pass).
    @Test
    fun `a transient fifteen pixel root never collapses the pinned seat`() {
        val tree = tree()
        val battery = tree.rows[0].battery
        val (duo, _) = runtime(tree)
        try {
            duo.start()
            assertEquals(86, duo.sizeBaseForTest())
            assertEquals(141, duo.sizeCapForTest())
            assertEquals(107, duo.gateForTest().spec(battery)!!.width)
            assertEquals(121, duo.gateForTest().spec(battery)!!.height)

            tree.window.layout(0, 0, 1272, 15)
            duo.requestSizeRecheckForTest()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals("a 15 px root is below the cap floor", 141, duo.sizeCapForTest())
            assertEquals("the owner seat survives", 107, duo.gateForTest().spec(battery)!!.width)
            assertEquals("the owner height survives", 121, duo.gateForTest().spec(battery)!!.height)
        } finally {
            duo.stop()
        }
    }

    // First capture under a 15 px root: the candidate row (63 px) is the sane cap, not the root.
    @Test
    fun `a first capture under a fifteen pixel root uses the row height`() {
        val tree = shortRootTree(rowHeight = 63, batteryWidth = 86, batteryHeight = 63)
        tree.window.layout(0, 0, 1272, 15)
        // The window layout above may re-lay its child; pin the 63 px row under the 15 px root.
        tree.rows[0].row.layout(0, 0, 195, 63)
        tree.rows[0].container.layout(0, 0, 190, 63)
        tree.rows[0].battery.layout(0, 0, 86, 63)
        val (duo, _) = runtime(tree)
        try {
            duo.start()
            assertEquals(86, duo.sizeBaseForTest())
            assertEquals("the row, not the 15 px root, caps the first capture", 63, duo.sizeCapForTest())
        } finally {
            duo.stop()
        }
    }

    // A density change scales the cached stock base once; a second attach at the same config does not
    // scale again, and an orientation-only change keeps the base (the cap handles the row).
    @Test
    fun `a density change rescales the cached base once and orientation keeps it`() {
        val tree = tree()
        val battery = tree.rows[0].battery
        val (duo, _) = runtime(tree)
        try {
            duo.configKeyOverrideForTest("1|160|100")
            duo.densityOverrideForTest(160)
            duo.start()
            assertEquals(86, duo.sizeBaseForTest())
            assertEquals(107, duo.gateForTest().spec(battery)!!.width)
            assertEquals(121, duo.gateForTest().spec(battery)!!.height)

            duo.configKeyOverrideForTest("1|240|100")
            duo.densityOverrideForTest(240)
            duo.attachNowForTest()
            assertEquals("86 px at 160 dpi becomes 129 px at 240 dpi", 129, duo.sizeBaseForTest())

            duo.attachNowForTest()
            assertEquals("the same density/config never scales twice", 129, duo.sizeBaseForTest())

            duo.configKeyOverrideForTest("2|240|100")
            duo.attachNowForTest()
            assertEquals("orientation-only keeps the cached base", 129, duo.sizeBaseForTest())
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `a QS only surface reports a found QS host`() {
        val home = tree(rows = 0)
        val shade = shadeTree()
        val (duo, _) = runtime(
            home = home,
            shade = shade,
            surfaces = setOf(IosV3Surface.QS)
        )
        try {
            L.clearRecentForTest()
            duo.start()
            val log = L.recentText()
            assertTrue(
                "a QS-only set must not log root_missing: $log",
                log.lineSequence().any {
                    it.contains("duo host: stage=duo_host_qs state=found")
                }
            )
        } finally {
            duo.stop()
        }
    }

    // --------------------------------------------------------------------------- R41 merge wiring

    @Test
    fun `a home vendor fight detaches the home element and suppresses re-adoption`() {
        val home = tree()
        val kg = keyguardTree()
        val (duo, _) = runtime(
            home = home,
            keyguard = kg,
            surfaces = setOf(IosV3Surface.HOME, IosV3Surface.KEYGUARD)
        )
        val homeBattery = home.rows[0].battery
        val kgBattery = kg.battery
        val originalIgnored = home.rows[0].container.mIgnoredSlots.toList()
        try {
            duo.start()
            assertEquals("home + keyguard", 2, duo.rowCountForTest())
            assertTrue(duo.gateForTest().isHost(homeBattery))
            assertTrue(duo.gateForTest().isHost(kgBattery))
            val kgSpec = duo.gateForTest().spec(kgBattery)!!

            L.clearRecentForTest()
            duo.onHideVendorFight("home", home.rows[0].container)
            duo.onHideVendorFight("home", home.rows[0].container)

            assertEquals("the fought surface loses its host", 1, duo.rowCountForTest())
            assertFalse("the home element leaves that surface", duo.gateForTest().isHost(homeBattery))
            assertTrue("the keyguard host stays", duo.gateForTest().isHost(kgBattery))
            assertEquals("the keyguard seat is unchanged", kgSpec.width, duo.gateForTest().spec(kgBattery)!!.width)
            assertEquals(kgSpec.height, duo.gateForTest().spec(kgBattery)!!.height)
            assertEquals("the stock battery stays visible", View.VISIBLE, homeBattery.visibility)
            assertEquals(
                "the container's ignore list is restored whole",
                originalIgnored,
                home.rows[0].container.mIgnoredSlots
            )
            assertFalse(
                "no live home row is reported",
                duo.diagnosticRows().any { it.startsWith("duo row: surface=home ") }
            )

            assertEquals("a later pass does not re-adopt home", 1, duo.attachNowForTest())
            assertEquals(1, duo.rowCountForTest())
            assertEquals(1, duo.gateForTest().count())

            val log = L.recentText()
            assertEquals(
                "one fight line per surface",
                1,
                log.lineSequence().count { it.contains("state=vendor_fight") }
            )
            assertTrue("the fight line records the detach", log.contains("detached=true"))
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `hide facts publish the guard reasserts and a fought surface stays a vendor fight fact`() {
        val home = tree()
        val kg = keyguardTree()
        val (duo, _) = runtime(
            home = home,
            keyguard = kg,
            surfaces = setOf(IosV3Surface.HOME, IosV3Surface.KEYGUARD)
        )
        val homeBattery = home.rows[0].battery
        try {
            duo.start()
            // The hold posts its coalesced reapply through the row container; attach the window so
            // those posts actually run, then drive vendor flips until the guard fights.
            val activity = org.robolectric.Robolectric
                .buildActivity(android.app.Activity::class.java).setup().get()
            activity.setContentView(home.window)
            shadowOf(Looper.getMainLooper()).idle()
            val wifi = home.rows[0].container.getChildAt(0)
            repeat(10) { index ->
                wifi.layout(0, 0, 8 + index, 8)
                shadowOf(Looper.getMainLooper()).idle()
            }

            assertFalse("the fight detached the home host", duo.gateForTest().isHost(homeBattery))
            val facts = duo.hideFacts()
            val fought = facts.firstOrNull {
                it.surface == "home" && it.culprit == "vendor_fight"
            }
            assertNotNull("a fought surface keeps a synthetic fact", fought)
            assertEquals("the guard's captured count", 3, fought!!.reasserts)
            assertEquals("vendor_fight", fought.mode)
            assertEquals("slot:vendor_fight", fought.slot)

            val normal = facts.firstOrNull { it.surface == "keyguard" && it.culprit == "none" }
            assertNotNull("an untouched surface keeps a normal fact", normal)
            assertEquals("no fight on the normal row", 0, normal!!.reasserts)
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `a single shade row is marked shared and two distinct rows are not`() {
        val home = tree()
        val single = shadeTree(includeZero = false, includeExpanded = false)
        val (duo, _) = runtime(home = home, shade = single, surfaces = shadeSurfaces)
        try {
            duo.start()
            assertEquals("home + the one shared shade row", 2, duo.rowCountForTest())
            assertTrue("one physical row serves shade and qs", SurfaceFacts.duoShadeQsShared())
        } finally {
            duo.stop()
        }
        assertFalse("stop clears the share marker", SurfaceFacts.duoShadeQsShared())

        val home2 = tree()
        val distinct = shadeTree()
        val (duo2, _) = runtime(home = home2, shade = distinct, surfaces = shadeSurfaces)
        try {
            duo2.start()
            assertFalse("two distinct rows are not shared", SurfaceFacts.duoShadeQsShared())
        } finally {
            duo2.stop()
        }
    }

    @Test
    fun `a runtime without shade or qs never overwrites the share marker`() {
        SurfaceFacts.noteDuoShadeQsShared(true)
        val home = tree()
        val kg = keyguardTree()
        val (duo, _) = runtime(
            home = home,
            keyguard = kg,
            surfaces = setOf(IosV3Surface.HOME, IosV3Surface.KEYGUARD)
        )
        try {
            duo.start()
            assertTrue(
                "a runtime that owns neither surface leaves the share marker",
                SurfaceFacts.duoShadeQsShared()
            )
        } finally {
            duo.stop()
        }
        assertTrue(
            "a non-owner stop does not clear the share marker",
            SurfaceFacts.duoShadeQsShared()
        )
        SurfaceFacts.noteDuoShadeQsShared(false)
        assertFalse("isolation reset", SurfaceFacts.duoShadeQsShared())
    }

    @Test
    fun `the dump names each live host and the shared qs borrows the shade host`() {
        val home = tree()
        val kg = keyguardTree()
        val shade = shadeTree()
        val (duo, _) = runtime(
            home = home,
            keyguard = kg,
            shade = shade,
            surfaces = shadeSurfaces
        )
        try {
            duo.start()
            val lines = duo.diagnosticRows()
            val rowHosts = lines.filter { it.startsWith("duo row: surface=") }.associate { line ->
                val surface = Regex("""\bsurface=(\S+)""").find(line)!!.groupValues[1]
                val host = Regex("""\bhost=(\S+)""").find(line)!!.groupValues[1]
                surface to host
            }
            val hostLines = lines.filter { it.startsWith("duo host: ") }
            assertEquals("home keyguard shade qs", 4, hostLines.size)
            for (line in hostLines) {
                val surface = Regex("""stage=duo_host_(\S+)""").find(line)!!.groupValues[1]
                val candidate = Regex("""candidate=(\S+)""").find(line)!!.groupValues[1]
                assertEquals("live host for $surface", rowHosts[surface], candidate)
            }
        } finally {
            duo.stop()
        }

        val home2 = tree()
        val single = shadeTree(includeZero = false, includeExpanded = false)
        val (duo2, _) = runtime(
            home = home2,
            shade = single,
            surfaces = setOf(IosV3Surface.HOME, IosV3Surface.SHADE, IosV3Surface.QS)
        )
        try {
            duo2.start()
            assertTrue(SurfaceFacts.duoShadeQsShared())
            val lines = duo2.diagnosticRows()
            assertFalse(lines.any { it.startsWith("duo row: surface=qs") })
            val shadeHost = Regex("""\bhost=(\S+)""")
                .find(lines.first { it.startsWith("duo row: surface=shade") })!!
                .groupValues[1]
            val qsHost = lines.first { it.startsWith("duo host: stage=duo_host_qs") }
            assertTrue("qs names the shade host: $qsHost", qsHost.contains("candidate=$shadeHost"))
            assertTrue("qs reports the shared reason: $qsHost", qsHost.contains("reason=shared"))
        } finally {
            duo2.stop()
        }
    }

    @Test
    fun `the size line publishes the ink and a root cap on the owner fixture`() {
        val tree = shortRootTree(rowHeight = 0, batteryWidth = 0, batteryHeight = 0)
        val (duo, _) = runtime(tree)
        try {
            duo.start()
            tree.window.layout(0, 0, 1272, 117)
            tree.rows[0].row.layout(0, 0, 195, 90)
            tree.rows[0].container.layout(0, 0, 190, 90)
            tree.rows[0].battery.layout(109, 0, 195, 63)
            L.clearRecentForTest()
            assertEquals(1, duo.attachNowForTest())
            val line = L.recentText().lineSequence().first { it.contains("duo size:") }
            assertTrue("owner ink and cap: $line", line.contains("base=86 cap=117"))
            assertTrue("the ink that set the base: $line", line.contains("ink=86x63"))
            assertTrue("the cap came from the root: $line", line.contains("capSource=root"))
            assertEquals(107, duo.gateForTest().spec(tree.rows[0].battery)!!.width)
            assertEquals(121, duo.gateForTest().spec(tree.rows[0].battery)!!.height)
            assertTrue("the frozen seat is published: $line", line.contains("side=107 height=121"))
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `a degenerate root uses the row cap and keeps the ink rule`() {
        val tree = shortRootTree(rowHeight = 63, batteryWidth = 84, batteryHeight = 63)
        val (duo, _) = runtime(tree, settingsOverride = settings().copy(sizePercent = 100))
        try {
            L.clearRecentForTest()
            duo.start()
            val line = L.recentText().lineSequence().first { it.contains("duo size:") }
            assertTrue("row ink and cap: $line", line.contains("base=84 cap=63"))
            assertTrue("the ink that set the base: $line", line.contains("ink=84x63"))
            assertTrue("the degenerate root defers to the row: $line", line.contains("capSource=row"))
        } finally {
            duo.stop()
        }
    }

    // --------------------------------------------------------------------------- teardown

    @Test
    fun `stop empties the gate, releases the pointer and leaves a second stop a no-op`() {
        val tree = tree()
        val (duo, registry) = runtime(tree)
        duo.start()
        assertEquals(1, duo.gateForTest().count())
        duo.stop()

        assertNull(duo.gateForTest().spec(tree.rows[0].battery))
        assertFalse(duo.gateForTest().isHost(tree.rows[0].battery))
        assertTrue(duo.gateForTest().isEmpty())
        assertNull("the process pointer is released", HostGateRuntime.active)
        assertTrue("no label leaks", registry.empty)
        assertEquals(0, duo.rowCountForTest())
        assertEquals(View.VISIBLE, tree.rows[0].battery.visibility)
        duo.stop()
        assertTrue("a second stop is a no-op", registry.empty)
    }
}
