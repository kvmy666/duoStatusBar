package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.v3.BatteryMeterView
import io.github.kvmy666.duostatusbar.hook.v3.HostGateRuntime
import io.github.kvmy666.duostatusbar.hook.v3.IosV3IgnoredSlots
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Surface
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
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
        DuoProbe.resetForTest()
        BarTint.reset()
    }

    @After
    fun tearDown() {
        HostGateRuntime.resetForTest()
        IosV3IgnoredSlots.resetReflectionCacheForTest()
        DuoProbe.resetForTest()
        BarTint.reset()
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
        settingsOverride: ModuleSettings = settings(),
        startMonitor: Boolean = false,
        surfaces: Set<IosV3Surface> = setOf(IosV3Surface.HOME)
    ): Pair<DuoRuntime, ActiveRegistry> {
        val registry = ActiveRegistry()
        val created = DuoRuntime(
            context = context,
            classLoader = context.classLoader,
            registry = registry,
            roots = DuoRoots(
                home = { home.window },
                keyguard = { keyguard?.header },
                bar = { home.window }
            ),
            settingsProvider = { settingsOverride },
            featuresProvider = { features() },
            surfaces = surfaces,
            installHooks = false,
            startMonitor = startMonitor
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
        val tree = tree(rows = 2)
        val (duo, _) = runtime(tree)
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
            assertTrue(pixels(duo, tree.rows[0].battery) > 0)
            assertTrue(pixels(duo, tree.rows[1].battery) > 0)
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
        settingsOverride: ModuleSettings = settings()
    ): Pair<DuoRuntime, ActiveRegistry> = runtime(
        home = home,
        keyguard = keyguard,
        settingsOverride = settingsOverride,
        surfaces = setOf(IosV3Surface.HOME, IosV3Surface.KEYGUARD)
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
