package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.v3.HostGateRegistry
import io.github.kvmy666.duostatusbar.hook.v3.HostRenderer
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Surface
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * R36b-F1: the status-bar ring's bottom dots are not cut by the window surface.
 *
 * The four trees are the p151 OOS geometry (`.pm/evidence/gate/p151/duogate-*`):
 *
 * * HOME: window 1272x141; `status_bar_end_side_container` 689,31..1272,135 ->
 *   `status_bar_end_side_content` 0,0..120,104 -> `system_icons` 0,17..120,87 -> stock battery
 *   0,0..96,70. The host is vertically centred on the vendor row, so at size 135 % (base 96, OLD)
 *   it lands at absolute y 15..151 and the window cuts the ring's lowest dot. The shipped placement
 *   lambda is driven through [HostGateRegistry.rewriteLayout]; the raster proves the result.
 * * KEYGUARD: 1272x2772 shade window with the keyguard header 0,0..1272,141 (D2 clipBounds
 *   extended to 188), `system_icons_container` 369,0..489,104 -> `system_icons` 0,0..120,104 ->
 *   stock battery 0,0..96,104.
 * * SHADE simple header row: `quick_qs_status_icons` 22x112 at x=1096.
 * * QS expanded header row: `quick_qs_status_icons` 268x63 at x=748.
 *
 * At each physical size the whole window root is drawn into an ARGB bitmap, so the bitmap edge is the
 * window surface. The classic bottom-dot centres (`RingGeometry.CLASSIC_CELL_DOT_POSITIONS`) are
 * computed from the host box; each dot's centre and its lowest row must land on real ink and inside
 * the window.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DuoRingClipRasterTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private companion object {
        const val BASE = 96
        const val BAR_CAP = 141
        const val HOME_W = 1272
        const val HOME_H = 141
        const val SHADE_H = 2772

        /** The p151 home host parent (`system_icons`) sits this far down the 141 px window. */
        const val HOME_PARENT_Y = 31 + 17

        val SIZES = listOf(50, 100, 135, 220)
        val TINT = DuoMapping.WHITE
    }

    /** The stock-view host mirroring the production `View.layout` and `View.draw` hooks. */
    private class RasterBatteryView(context: Context, private val gate: HostGateRegistry) : View(context) {
        override fun layout(left: Int, top: Int, right: Int, bottom: Int) {
            val edges = gate.rewriteLayout(this, left, top, right, bottom)
            if (edges != null) super.layout(edges[0], edges[1], edges[2], edges[3])
            else super.layout(left, top, right, bottom)
        }

        override fun draw(canvas: Canvas) {
            if (gate.drawViaHook(this, canvas)) return
            super.draw(canvas)
        }
    }

    /** The gate needs a [HostRenderer]; the ring is still the production [DuoCanvasRing]. */
    private class RingRenderer(
        private val ring: DuoCanvasRing,
        private val visual: DuoVisual,
        private val tint: Int
    ) : HostRenderer {
        override fun draw(canvas: Canvas, width: Int, height: Int) {
            ring.draw(canvas, width, height, visual, tint)
        }
    }

    private class Case(
        val root: FrameLayout,
        val battery: RasterBatteryView,
        val side: Int,
        val height: Int
    )

    // ------------------------------------------------------------------------------ HOME

    @Test
    fun `home window keeps all four bottom dots complete at every size`() {
        val expectedTops = mapOf(50 to 10, 100 to -15, 135 to -43, 220 to -66)
        val failures = ArrayList<String>()
        for (pct in SIZES) {
            val case = home(pct)
            try {
                val bitmap = draw(case.root)
                try {
                    val (left, top) = offsetIn(case.root, case.battery)
                    println(
                        "F1 home size=$pct host=${case.side}x${case.height} " +
                            "abs=${left},${top}..${left + case.side},${top + case.height}"
                    )
                    expect(failures) { assertEquals("home size $pct width", case.side, case.battery.width) }
                    expect(failures) { assertEquals("home size $pct height", case.height, case.battery.height) }
                    expect(failures) {
                        assertDotsComplete(bitmap, left, top, case.side, "home size $pct")
                    }
                    expect(failures) {
                        assertTrue(
                            "home size $pct host bottom must stay inside the 141 px window",
                            top + case.height <= HOME_H
                        )
                    }
                    expect(failures) {
                        assertEquals(
                            "home size $pct clamps to the p151 top",
                            expectedTops.getValue(pct),
                            case.battery.top
                        )
                    }
                    if (pct >= 135) {
                        expect(failures) {
                            assertNoCutAtWindowEdge(bitmap, left, top, case.side, "home size $pct")
                        }
                    }
                } finally {
                    bitmap.recycle()
                }
            } finally {
                case.root.removeAllViews()
            }
        }
        assertTrue("home failures:\n" + failures.joinToString("\n"), failures.isEmpty())
    }

    // ------------------------------------------------------------------------------ KEYGUARD

    @Test
    fun `keyguard full-screen window keeps all four bottom dots complete at every size`() {
        val expectedTops = mapOf(50 to 27, 100 to 2, 135 to -16, 220 to -27)
        for (pct in SIZES) {
            val case = keyguard(pct)
            try {
                val bitmap = draw(case.root)
                try {
                    val (left, top) = offsetIn(case.root, case.battery)
                    println(
                        "F1 keyguard size=$pct host=${case.side}x${case.height} abs=${left},${top}"
                    )
                    assertEquals("keyguard size $pct is not clamped", expectedTops.getValue(pct), case.battery.top)
                    assertDotsComplete(bitmap, left, top, case.side, "keyguard size $pct")
                } finally {
                    bitmap.recycle()
                }
            } finally {
                case.root.removeAllViews()
            }
        }
    }

    // ------------------------------------------------------------------------------ SHADE / QS

    @Test
    fun `shade simple header row keeps all four bottom dots complete at every size`() {
        val expectedTops = mapOf(50 to 31, 100 to 6, 135 to -12, 220 to -23)
        for (pct in SIZES) {
            val case = rowTree(pct, rowWidth = 22, rowHeight = 112, rowX = 1096, stockWidth = 76)
            try {
                val bitmap = draw(case.root)
                try {
                    val (left, top) = offsetIn(case.root, case.battery)
                    println("F1 shade size=$pct host=${case.side}x${case.height} abs=${left},${top}")
                    assertEquals("shade size $pct is not clamped", expectedTops.getValue(pct), case.battery.top)
                    assertDotsComplete(bitmap, left, top, case.side, "shade size $pct")
                } finally {
                    bitmap.recycle()
                }
            } finally {
                case.root.removeAllViews()
            }
        }
    }

    @Test
    fun `qs expanded header row keeps all four bottom dots complete at every size`() {
        val expectedTops = mapOf(50 to 7, 100 to -18, 135 to -36, 220 to -48)
        for (pct in SIZES) {
            val case = rowTree(pct, rowWidth = 268, rowHeight = 63, rowX = 748, stockWidth = 76)
            try {
                val bitmap = draw(case.root)
                try {
                    val (left, top) = offsetIn(case.root, case.battery)
                    println("F1 qs size=$pct host=${case.side}x${case.height} abs=${left},${top}")
                    assertEquals("qs size $pct is not clamped", expectedTops.getValue(pct), case.battery.top)
                    assertDotsComplete(bitmap, left, top, case.side, "qs size $pct")
                } finally {
                    bitmap.recycle()
                }
            } finally {
                case.root.removeAllViews()
            }
        }
    }

    // ------------------------------------------------------------------------------ trees

    private fun home(pct: Int): Case {
        val root = FrameLayout(context)
        val runtime = runtime(root, pct)
        val gate = runtime.gateForTest().apply { markInstalledForTest() }
        val battery = RasterBatteryView(context, gate)
        val endSide = FrameLayout(context)
        val content = FrameLayout(context)
        val systemIcons = FrameLayout(context)
        clearClips(root, endSide, content, systemIcons)
        root.addView(endSide)
        endSide.addView(content)
        content.addView(systemIcons)
        systemIcons.addView(battery)

        root.layout(0, 0, HOME_W, HOME_H)
        endSide.layout(689, 31, 1272, 135)
        content.layout(0, 0, 120, 104)
        systemIcons.layout(0, 17, 120, 87)

        val (side, height) = register(runtime, gate, battery, pct, "duo-home")
        battery.layout(0, 0, BASE, 70)
        return Case(root, battery, side, height)
    }

    private fun keyguard(pct: Int): Case {
        val root = FrameLayout(context)
        val runtime = runtime(root, pct)
        val gate = runtime.gateForTest().apply { markInstalledForTest() }
        val battery = RasterBatteryView(context, gate)
        val header = FrameLayout(context)
        header.clipBounds = Rect(0, 0, 1272, 188) // D2 extension
        val container = FrameLayout(context)
        val systemIcons = FrameLayout(context)
        clearClips(root, header, container, systemIcons)
        root.addView(header)
        header.addView(container)
        container.addView(systemIcons)
        systemIcons.addView(battery)

        root.layout(0, 0, HOME_W, SHADE_H)
        header.layout(0, 0, 1272, 141)
        container.layout(369, 0, 489, 104)
        systemIcons.layout(0, 0, 120, 104)

        val (side, height) = register(runtime, gate, battery, pct, "duo-keyguard")
        battery.layout(0, 0, BASE, 104)
        return Case(root, battery, side, height)
    }

    private fun rowTree(pct: Int, rowWidth: Int, rowHeight: Int, rowX: Int, stockWidth: Int): Case {
        val root = FrameLayout(context)
        val runtime = runtime(root, pct)
        val gate = runtime.gateForTest().apply { markInstalledForTest() }
        val battery = RasterBatteryView(context, gate)
        val row = FrameLayout(context)
        clearClips(root, row)
        root.addView(row)
        row.addView(battery)

        root.layout(0, 0, HOME_W, SHADE_H)
        row.layout(rowX, 0, rowX + rowWidth, rowHeight)

        val (side, height) = register(runtime, gate, battery, pct, "duo-shade")
        battery.layout(0, 0, stockWidth, rowHeight)
        return Case(root, battery, side, height)
    }

    private fun runtime(root: FrameLayout, pct: Int): DuoRuntime = DuoRuntime(
        context = context,
        classLoader = context.classLoader,
        registry = ActiveRegistry(),
        roots = DuoRoots(home = { root }, bar = { root }),
        settingsProvider = { settings(pct) },
        featuresProvider = { features() },
        surfaces = setOf(IosV3Surface.HOME),
        installHooks = false,
        startMonitor = false
    ).also { it.setSizeBaseForTest(BASE) }

    private fun register(
        runtime: DuoRuntime,
        gate: HostGateRegistry,
        battery: RasterBatteryView,
        pct: Int,
        label: String
    ): Pair<Int, Int> {
        val side = DuoSeat.sidePx(BASE, pct, DuoPrefs.DESIGN_OLD, BAR_CAP)
        val height = DuoSeat.heightPx(side)
        val ok = gate.register(
            battery,
            RingRenderer(DuoCanvasRing(classic = true), visual(), TINT),
            side,
            height,
            label,
            runtime.duoPlacementForTest()
        )
        assertTrue("$label size $pct must register", ok)
        return side to height
    }

    private fun clearClips(vararg views: FrameLayout) {
        for (view in views) {
            view.clipChildren = false
            view.clipToPadding = false
        }
    }

    // ------------------------------------------------------------------------------ raster/sampling

    private fun draw(root: View): Bitmap {
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bitmap))
        return bitmap
    }

    /** The view's (x, y) inside [root], by summing each child's offset up to the root. */
    private fun offsetIn(root: View, view: View): IntArray {
        var x = 0
        var y = 0
        var node: View = view
        while (node !== root) {
            val parent = node.parent as? View ?: break
            x += node.left
            y += node.top
            node = parent
        }
        return intArrayOf(x, y)
    }

    private fun assertDotsComplete(bitmap: Bitmap, hostLeft: Int, hostTop: Int, hostWidth: Int, label: String) {
        val scale = hostWidth / RingGeometry.ARTBOARD_SIZE
        val ringCx = hostLeft + hostWidth / 2f
        val ringCy = hostTop + RingGeometry.RING_CENTER_Y * scale
        val radius = RingGeometry.CLASSIC_DOT_RADIUS * scale
        for (i in RingGeometry.CLASSIC_CELL_DOT_POSITIONS.indices) {
            val p = RingGeometry.CLASSIC_CELL_DOT_POSITIONS[i]
            val dotCx = ringCx + p[0] * scale
            val dotCy = ringCy + p[1] * scale
            val cx = dotCx.roundToInt()
            val cy = dotCy.roundToInt()
            val low = floor(dotCy + radius - 1f).toInt()
            assertTrue(
                "$label dot $i centre ($cx,$cy) must be inside ${bitmap.width}x${bitmap.height}",
                cx in 0 until bitmap.width && cy in 0 until bitmap.height
            )
            assertTrue("$label dot $i centre ($cx,$cy) must be ink", alpha(bitmap, cx, cy) > 0)
            assertTrue(
                "$label dot $i lowest row ($cx,$low) must be inside ${bitmap.width}x${bitmap.height}",
                cx in 0 until bitmap.width && low in 0 until bitmap.height
            )
            assertTrue("$label dot $i lowest row ($cx,$low) must be ink", alpha(bitmap, cx, low) > 0)
        }
    }

    /**
     * A complete dot ends above the window edge, so the window's last row at the dot columns must be
     * background. Before the fix that row carried ink: the surface cut the dot (the p151 report).
     */
    private fun assertNoCutAtWindowEdge(
        bitmap: Bitmap,
        hostLeft: Int,
        hostTop: Int,
        hostWidth: Int,
        label: String
    ) {
        val scale = hostWidth / RingGeometry.ARTBOARD_SIZE
        val ringCx = hostLeft + hostWidth / 2f
        val ringCy = hostTop + RingGeometry.RING_CENTER_Y * scale
        for (i in RingGeometry.CLASSIC_CELL_DOT_POSITIONS.indices) {
            val p = RingGeometry.CLASSIC_CELL_DOT_POSITIONS[i]
            val cx = (ringCx + p[0] * scale).roundToInt()
            assertEquals(
                "$label dot $i must not reach the window's last row (cut)",
                0,
                alpha(bitmap, cx, bitmap.height - 1)
            )
        }
    }

    private fun alpha(bitmap: Bitmap, x: Int, y: Int): Int {
        if (x !in 0 until bitmap.width || y !in 0 until bitmap.height) return -1
        return bitmap.getPixel(x, y) ushr 24
    }

    /** Record one check's failure and keep checking the remaining sizes (full RED evidence). */
    private fun expect(failures: MutableList<String>, block: () -> Unit) {
        runCatching(block).exceptionOrNull()?.let { failures += it.message ?: it.toString() }
    }

    // ------------------------------------------------------------------------------ fixtures

    private fun settings(pct: Int) = ModuleSettings.DEFAULT.copy(
        enabled = true,
        sizePercent = pct,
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

    private fun visual() = DuoMapping.visual(
        level = 50,
        charging = false,
        saver = false,
        showPercent = true,
        wifiLevel = 0,
        cellLevel = 4,
        airplane = false,
        fgColor = TINT
    )
}
