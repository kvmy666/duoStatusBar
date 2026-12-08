package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * R2 runtime proof: the Animated engine builds exactly one offscreen sink (through the injected factory,
 * never the native one), forwards only real state changes with the target visual and the row tints, the
 * hosts draw the sink's frame at the DuoSeat size, and every failure/teardown falls back to Canvas.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DuoRiveOffscreenTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        HostGateRuntime.resetForTest()
        IosV3IgnoredSlots.resetReflectionCacheForTest()
        DuoIgnoredSlots.resetReflectionCacheForTest()
        DuoProbe.resetForTest()
        BarTint.reset()
        DuoRiveState.resetForTest()
    }

    @After
    fun tearDown() {
        HostGateRuntime.resetForTest()
        IosV3IgnoredSlots.resetReflectionCacheForTest()
        DuoIgnoredSlots.resetReflectionCacheForTest()
        DuoProbe.resetForTest()
        BarTint.reset()
        DuoRiveState.resetForTest()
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

    private class Row(val row: FrameLayout, val container: FakeStatusIconContainer, val battery: View)

    private class Tree(val window: FrameLayout, val rows: List<Row>)

    private fun tree(rows: Int = 1, width: Int = 300, height: Int = 141): Tree {
        val window = FrameLayout(context)
        val built = (0 until rows).map {
            val row = FrameLayout(context)
            val container = FakeStatusIconContainer(context)
            val battery = BatteryMeterView(context)
            container.addView(SlotView(context, "wifi"))
            container.addView(SlotView(context, "mobile"))
            row.addView(container)
            row.addView(battery)
            window.addView(row)
            Row(row, container, battery)
        }
        window.layout(0, 0, width, height)
        for (entry in built) {
            entry.row.layout(0, 0, width, 63)
            entry.container.layout(0, 0, 190, 63)
            entry.battery.layout(width - 86, 0, width, 63)
        }
        return Tree(window, built)
    }

    private fun settings() = ModuleSettings.DEFAULT.copy(
        enabled = true,
        sizePercent = 135,
        designStyle = DuoPrefs.DESIGN_OLD,
        lockRing = false,
        offsetX = 0,
        splitIndicators = false,
        indicatorsOffsetX = 0,
        hiddenStockIcons = "",
        hideOtherIcons = false
    )

    private fun features(renderer: DuoRenderer) = FeatureSet(
        BarOwner.DUO,
        renderer,
        setOf(DuoFeature.RING),
        SharedHook.entries.toSet()
    )

    private class FakeSink(
        private val w: Int,
        private val h: Int,
        private val initReason: String? = null,
        private val dedupe: Boolean = true
    ) : DuoRiveSink {
        val frames = HashMap<Int, Bitmap>()
        var initCalls = 0
        var stateCalls = 0
        var releaseCalls = 0
        var lastVisual: DuoVisual? = null
        var lastTints: Set<Int> = emptySet()
        private var onFrame: ((Int, Bitmap) -> Unit)? = null
        private var onDead: ((String) -> Unit)? = null

        override fun init(): String? {
            initCalls++
            return initReason
        }

        override fun onState(v: DuoVisual, tints: Set<Int>) {
            // Mirrors the real sink's contract: identical snapshots and tints are filtered here, so a
            // repeated render is not a real change.
            if (dedupe && v == lastVisual && tints == lastTints) return
            stateCalls++
            lastVisual = v
            lastTints = tints
        }

        override fun frameFor(tint: Int): Bitmap? = frames[tint]

        override fun release() {
            releaseCalls++
        }

        fun bind(frame: (Int, Bitmap) -> Unit, dead: (String) -> Unit) {
            onFrame = frame
            onDead = dead
        }

        fun emitFrame(tint: Int) {
            val color = if (tint == BarTint.BLACK) Color.CYAN else Color.MAGENTA
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
            frames[tint] = bmp
            onFrame?.invoke(tint, bmp)
        }

        fun emitDead(reason: String) {
            onDead?.invoke(reason)
        }
    }

    private class FakeFactory(
        private val initReason: String? = null,
        private val dedupe: Boolean = true
    ) {
        var calls = 0
        var lastStyle: String? = null
        var lastW = 0
        var lastH = 0
        var last: FakeSink? = null

        val factory: (Context, String, Int, Int, (Int, Bitmap) -> Unit, (String) -> Unit) -> DuoRiveSink =
            { _, style, w, h, frame, dead ->
                calls++
                lastStyle = style
                lastW = w
                lastH = h
                FakeSink(w, h, initReason, dedupe).also {
                    it.bind(frame, dead)
                    last = it
                }
            }
    }

    private fun runtime(
        home: Tree,
        renderer: () -> DuoRenderer,
        factory: (Context, String, Int, Int, (Int, Bitmap) -> Unit, (String) -> Unit) -> DuoRiveSink,
        settingsOverride: ModuleSettings = settings(),
        keyguard: Tree? = null
    ): Pair<DuoRuntime, ActiveRegistry> {
        val registry = ActiveRegistry()
        val surfaces = buildSet {
            add(IosV3Surface.HOME)
            if (keyguard != null) add(IosV3Surface.KEYGUARD)
        }
        val created = DuoRuntime(
            context = context,
            classLoader = context.classLoader,
            registry = registry,
            roots = DuoRoots(
                home = { home.window },
                keyguard = { keyguard?.window },
                bar = { home.window }
            ),
            settingsProvider = { settingsOverride },
            featuresProvider = { features(renderer()) },
            surfaces = surfaces,
            keyguardShowingProvider = { null },
            installHooks = false,
            startMonitor = false,
            riveFactory = factory
        )
        return created to registry
    }

    private fun visualAt(level: Int) = DuoMapping.visual(
        level = level,
        charging = false,
        saver = false,
        showPercent = true,
        wifiLevel = 2,
        cellLevel = 3,
        airplane = false,
        fgColor = BarTint.WHITE
    )

    private fun drawHost(duo: DuoRuntime, host: View): Bitmap {
        val bitmap = Bitmap.createBitmap(107, 121, Bitmap.Config.ARGB_8888)
        assertTrue("the host draws", duo.gateForTest().drawViaHook(host, Canvas(bitmap)))
        return bitmap
    }

    private fun nonTransparent(bitmap: Bitmap): Int {
        var count = 0
        for (x in 0 until bitmap.width) {
            for (y in 0 until bitmap.height) {
                if ((bitmap.getPixel(x, y) ushr 24) != 0) count++
            }
        }
        return count
    }

    // --------------------------------------------------------------------------- Canvas engine

    @Test
    fun `the Canvas engine builds no sink and draws Canvas`() {
        val home = tree()
        val fakes = FakeFactory()
        val (duo, _) = runtime(home, { DuoRenderer.CANVAS }, fakes.factory)
        try {
            duo.start()
            assertEquals("the factory is never called for Canvas", 0, fakes.calls)
            assertFalse(duo.riveActiveForTest())
            assertEquals("Canvas", duo.rendererNameForTest())
            assertEquals("engine_canvas", duo.rendererReasonForTest())

            duo.render(visualAt(50)) { _ -> BarTint.WHITE }
            val bitmap = drawHost(duo, home.rows[0].battery)
            assertTrue("the Canvas painter draws", nonTransparent(bitmap) > 0)
            bitmap.recycle()
        } finally {
            duo.stop()
        }
    }

    // --------------------------------------------------------------------------- Animated

    @Test
    fun `the Rive engine builds one sink and forwards only real changes`() {
        val home = tree()
        val fakes = FakeFactory()
        val (duo, _) = runtime(home, { DuoRenderer.RIVE }, fakes.factory)
        try {
            duo.start()
            assertEquals("one factory call", 1, fakes.calls)
            assertEquals("one init", 1, fakes.last!!.initCalls)
            assertEquals("the DuoSeat px size is passed, not a literal", 107, fakes.lastW)
            assertEquals(121, fakes.lastH)
            assertEquals(DuoPrefs.DESIGN_OLD, fakes.lastStyle)
            assertTrue(duo.riveActiveForTest())
            assertEquals("Rive", duo.rendererNameForTest())
            assertTrue("the current state is fed on init", fakes.last!!.stateCalls >= 1)
            val afterInit = fakes.last!!.stateCalls

            val v1 = visualAt(43)
            val v2 = visualAt(44)
            duo.render(v1) { _ -> BarTint.WHITE }
            assertEquals("the first render forwards the target visual", afterInit + 1, fakes.last!!.stateCalls)
            assertEquals("the target visual is forwarded", v1, fakes.last!!.lastVisual)
            duo.render(v1) { _ -> BarTint.WHITE }
            assertEquals("an identical visual is deduped", afterInit + 1, fakes.last!!.stateCalls)
            duo.render(v2) { _ -> BarTint.WHITE }
            assertEquals("a different visual writes again", afterInit + 2, fakes.last!!.stateCalls)

            fakes.last!!.emitFrame(BarTint.WHITE)
            shadowOf(Looper.getMainLooper()).idle()
            val bitmap = drawHost(duo, home.rows[0].battery)
            assertEquals(
                "the host draws the offscreen frame at the seat",
                Color.MAGENTA,
                bitmap.getPixel(53, 60)
            )
            bitmap.recycle()
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `two tints are both rendered and each row draws its own`() {
        val home = tree()
        val keyguard = tree()
        val fakes = FakeFactory()
        val (duo, _) = runtime(home, { DuoRenderer.RIVE }, fakes.factory, keyguard = keyguard)
        try {
            duo.start()
            var index = 0
            duo.render(visualAt(50)) {
                if (index++ == 0) BarTint.WHITE else BarTint.BLACK
            }
            val sink = fakes.last!!
            assertEquals(
                "both row tints reach the one scene",
                setOf(BarTint.WHITE, BarTint.BLACK),
                sink.lastTints
            )
            sink.emitFrame(BarTint.WHITE)
            sink.emitFrame(BarTint.BLACK)
            shadowOf(Looper.getMainLooper()).idle()

            val light = drawHost(duo, home.rows[0].battery)
            val dark = drawHost(duo, keyguard.rows[0].battery)
            assertEquals("the white-tint row draws its frame", Color.MAGENTA, light.getPixel(53, 60))
            assertEquals("the black-tint row draws its frame", Color.CYAN, dark.getPixel(53, 60))
            light.recycle()
            dark.recycle()
        } finally {
            duo.stop()
        }
    }

    // --------------------------------------------------------------------------- fallback

    @Test
    fun `init failure latches Canvas for the process`() {
        val home = tree()
        val fakes = FakeFactory(initReason = "init_failed")
        val (duo, _) = runtime(home, { DuoRenderer.RIVE }, fakes.factory)
        try {
            duo.start()
            assertEquals(1, fakes.calls)
            assertEquals("the failed sink is released once", 1, fakes.last!!.releaseCalls)
            assertTrue(DuoRiveState.failedThisProcess.get())
            assertEquals("init_failed", DuoRiveState.reason)
            assertEquals("Canvas", duo.rendererNameForTest())
            assertEquals("init_failed", duo.rendererReasonForTest())
            assertFalse(duo.riveActiveForTest())

            duo.render(visualAt(50)) { _ -> BarTint.WHITE }
            duo.render(visualAt(51)) { _ -> BarTint.WHITE }
            duo.onSettingsChanged(settings())
            assertEquals("the process latch blocks a later sync", 1, fakes.calls)

            val bitmap = drawHost(duo, home.rows[0].battery)
            assertTrue("the Canvas fallback is never blank", nonTransparent(bitmap) > 0)
            bitmap.recycle()
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `switching the engine to Canvas releases and ignores stale frames`() {
        var renderer = DuoRenderer.RIVE
        val home = tree()
        val fakes = FakeFactory()
        val (duo, _) = runtime(home, { renderer }, fakes.factory)
        try {
            duo.start()
            assertEquals("Rive", duo.rendererNameForTest())
            // Resolve the row tint to white before publishing a white-keyed frame.
            duo.render(visualAt(50)) { _ -> BarTint.WHITE }
            assertEquals(BarTint.WHITE, duo.rowTintForTest(home.rows[0].battery))
            val sink = fakes.last!!
            sink.emitFrame(BarTint.WHITE)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(
                "the frame is live before the switch",
                Color.MAGENTA,
                drawHost(duo, home.rows[0].battery).getPixel(53, 60)
            )

            renderer = DuoRenderer.CANVAS
            duo.onSettingsChanged(settings())
            assertEquals("the sink is released", 1, sink.releaseCalls)
            assertEquals("Canvas", duo.rendererNameForTest())
            assertFalse(duo.riveActiveForTest())

            // The released sink's captured callback may still fire; the generation gate drops it.
            sink.emitFrame(BarTint.WHITE)
            shadowOf(Looper.getMainLooper()).idle()
            val bitmap = drawHost(duo, home.rows[0].battery)
            assertNotEquals(
                "a stale frame never repaints the host",
                Color.MAGENTA,
                bitmap.getPixel(53, 60)
            )
            assertTrue("the Canvas painter still draws", nonTransparent(bitmap) > 0)
            bitmap.recycle()
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `split mode refuses Rive with split_indicators`() {
        val home = tree()
        val fakes = FakeFactory()
        val (duo, _) = runtime(
            home,
            { DuoRenderer.RIVE },
            fakes.factory,
            settings().copy(splitIndicators = true)
        )
        try {
            duo.start()
            assertEquals("split mode never builds a sink", 0, fakes.calls)
            assertEquals("Canvas", duo.rendererNameForTest())
            assertEquals("split_indicators", duo.rendererReasonForTest())
            assertFalse(duo.riveActiveForTest())
            val bitmap = drawHost(duo, home.rows[0].battery)
            assertTrue("the Canvas painter is never blank", nonTransparent(bitmap) > 0)
            bitmap.recycle()
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `a no-frame death falls back with the no_frame token`() {
        val home = tree()
        val fakes = FakeFactory()
        val (duo, _) = runtime(home, { DuoRenderer.RIVE }, fakes.factory)
        try {
            duo.start()
            fakes.last!!.emitDead("no_frame")
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("no_frame", DuoRiveState.reason)
            assertEquals("Canvas", duo.rendererNameForTest())
            assertEquals("no_frame", duo.rendererReasonForTest())
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `a dead sink falls back to Canvas with its reason`() {
        val home = tree()
        val fakes = FakeFactory()
        val (duo, _) = runtime(home, { DuoRenderer.RIVE }, fakes.factory)
        try {
            duo.start()
            val sink = fakes.last!!
            assertTrue(
                "the live renderer is reported as Rive",
                duo.diagnosticsLine().contains("renderer=Rive reason=offscreen")
            )
            sink.emitDead("render_dead")
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(DuoRiveState.failedThisProcess.get())
            assertEquals("render_dead", DuoRiveState.reason)
            assertEquals("Canvas", duo.rendererNameForTest())
            assertEquals("render_dead", duo.rendererReasonForTest())
            assertTrue(
                "the diagnostics line reports the real fallback and reason",
                duo.diagnosticsLine().contains("renderer=Canvas reason=render_dead")
            )
            assertEquals("the dead sink is released", 1, sink.releaseCalls)
            assertFalse(duo.riveActiveForTest())

            val bitmap = drawHost(duo, home.rows[0].battery)
            assertTrue("the Canvas fallback is never blank", nonTransparent(bitmap) > 0)
            bitmap.recycle()
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `a breaker refusal falls back with the sink token and never retries`() {
        val home = tree()
        val fakes = FakeFactory(initReason = "breaker")
        val (duo, _) = runtime(home, { DuoRenderer.RIVE }, fakes.factory)
        try {
            duo.start()
            assertEquals(1, fakes.calls)
            assertTrue(DuoRiveState.failedThisProcess.get())
            assertEquals("breaker", DuoRiveState.reason)
            assertEquals("Canvas", duo.rendererNameForTest())
            assertEquals("breaker", duo.rendererReasonForTest())
            assertTrue(
                "the diagnostics line carries the breaker token",
                duo.diagnosticsLine().contains("renderer=Canvas reason=breaker")
            )
            duo.render(visualAt(50)) { _ -> BarTint.WHITE }
            duo.onSettingsChanged(settings())
            assertEquals("the process latch refuses a second sink", 1, fakes.calls)
            val bitmap = drawHost(duo, home.rows[0].battery)
            assertTrue(nonTransparent(bitmap) > 0)
            bitmap.recycle()
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `a newly adopted row is fed to the live sink immediately`() {
        val home = tree()
        val keyguard = tree()
        // The keyguard row starts 0x0, so the first attach refuses it (pending), exactly like a late row.
        keyguard.rows[0].row.layout(0, 0, 0, 0)
        keyguard.rows[0].container.layout(0, 0, 0, 0)
        keyguard.rows[0].battery.layout(0, 0, 0, 0)
        val fakes = FakeFactory(dedupe = false)
        val (duo, _) = runtime(home, { DuoRenderer.RIVE }, fakes.factory, keyguard = keyguard)
        try {
            duo.start()
            assertEquals(1, duo.rowCountForTest())
            val sink = fakes.last!!
            val before = sink.stateCalls

            keyguard.rows[0].row.layout(0, 0, 300, 63)
            keyguard.rows[0].container.layout(0, 0, 190, 63)
            keyguard.rows[0].battery.layout(300 - 86, 0, 300, 63)
            duo.attachNowForTest()
            assertEquals(2, duo.rowCountForTest())
            assertEquals("adoption feeds the live sink once", before + 1, sink.stateCalls)
        } finally {
            duo.stop()
        }
    }

    @Test
    fun `the home tint leaves the scene while the panel is open`() {
        val home = tree()
        val keyguard = tree()
        val fakes = FakeFactory()
        val (duo, _) = runtime(home, { DuoRenderer.RIVE }, fakes.factory, keyguard = keyguard)
        try {
            duo.start()
            var index = 0
            duo.render(visualAt(50)) {
                if (index++ == 0) BarTint.WHITE else BarTint.BLACK
            }
            assertEquals(setOf(BarTint.WHITE, BarTint.BLACK), duo.currentTintsForTest())

            duo.onPanelOpen(true)
            // Only the home row stops drawing (D1-A); the keyguard row keeps its BLACK tint.
            assertEquals(setOf(BarTint.BLACK), duo.currentTintsForTest())

            duo.onPanelOpen(false)
            assertEquals(setOf(BarTint.WHITE, BarTint.BLACK), duo.currentTintsForTest())
        } finally {
            duo.stop()
        }
    }
}
