package io.github.kvmy666.duostatusbar.hook.diag

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.widget.FrameLayout
import io.github.kvmy666.duostatusbar.hook.ModuleSettings
import io.github.kvmy666.duostatusbar.hook.v3.IosBlockGeometry
import io.github.kvmy666.duostatusbar.hook.v3.IosBlockView
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Battery
import io.github.kvmy666.duostatusbar.hook.v3.IosV3BlockState
import io.github.kvmy666.duostatusbar.hook.v3.IosV3HostGate
import io.github.kvmy666.duostatusbar.hook.v3.IosV3LayoutConfig
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Service
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Sim
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Surface
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Wifi
import io.github.kvmy666.duostatusbar.hook.v3.IosV3WifiState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * R41-B1: the collector over real views. The evaluator is covered purely; here the host walk, the
 * `isShown`/`GONE` reads and the seat gate are exercised with Robolectric.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SurfaceFactsCollectTest {

    private lateinit var activity: Activity

    @Before
    fun setUp() {
        SurfaceFacts.resetForTest()
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    }

    @After
    fun tearDown() {
        IosV3HostGate.clear()
        SurfaceFacts.resetForTest()
    }

    private fun screen() = ScreenState(
        interactive = true,
        keyguardLocked = false,
        shadeShown = false,
        qsShown = false,
        displayOn = true
    )

    private fun row(surface: String, token: String, seatW: Int, seatH: Int, draw: Int): String =
        "duo row: surface=$surface host=$token size=0x0 seat=${seatW}x${seatH} " +
            "draw=$draw container=-"

    private fun surfaces(home: View?): List<IosSurface> = listOf(
        IosSurface("home", home),
        IosSurface("keyguard", null),
        IosSurface("shade", null),
        IosSurface("qs", null)
    )

    private fun collect(rows: List<String>, home: View?): List<String> = SurfaceFacts.collect(
        context = activity,
        mode = "duo",
        surfaces = surfaces(home),
        settings = ModuleSettings.DEFAULT,
        hideFacts = emptyList(),
        tintLines = emptyList(),
        duoRows = rows,
        v3Status = emptyMap(),
        screen = screen()
    )

    private fun line(lines: List<String>, surface: String): String =
        lines.first { it.contains("surface=$surface ") }

    @Test
    fun `a null root never throws and still yields four lines`() {
        val lines = collect(emptyList(), null)
        assertEquals(4, lines.size)
        for (surface in listOf("home", "keyguard", "shade", "qs")) {
            assertTrue(lines.any { it.contains("surface=$surface ") })
            val one = line(lines, surface)
            assertTrue(one, one.contains("host=unknown"))
            assertTrue("a missing host is not one fabricated host: $one", one.contains("hosts=0"))
        }
    }

    @Test
    fun `the duo qs copy does not inherit the shade showing state`() {
        val root = FrameLayout(activity)
        val host = View(activity)
        root.addView(host, FrameLayout.LayoutParams(49, 63))
        activity.setContentView(root)
        val token = HostFacts.viewToken(host)
        // The shade is visible but the QS panel is closed: the shared host makes the QS copy visible
        // only if it wrongly inherits the shade's showing state.
        val screen = ScreenState(
            interactive = true,
            keyguardLocked = false,
            shadeShown = null,
            qsShown = false,
            displayOn = true
        )
        // R41: the copy path is only taken when the runtime measured one shared row.
        SurfaceFacts.noteDuoShadeQsShared(true)
        val lines = SurfaceFacts.collect(
            context = activity,
            mode = "duo",
            surfaces = listOf(
                IosSurface("home", null),
                IosSurface("keyguard", null),
                IosSurface("shade", root),
                IosSurface("qs", null)
            ),
            settings = ModuleSettings.DEFAULT,
            hideFacts = emptyList(),
            tintLines = emptyList(),
            duoRows = listOf(row("shade", token, 49, 63, 1)),
            v3Status = emptyMap(),
            screen = screen
        )
        val qs = line(lines, "qs")
        assertTrue(qs, qs.contains("verdict=pending reason=surface_hidden"))
    }

    @Test
    fun `a shared shade qs copies the shade host and marks shared shade`() {
        val shadeRoot = FrameLayout(activity)
        val shadeHost = View(activity)
        shadeRoot.addView(shadeHost, FrameLayout.LayoutParams(49, 63))
        activity.setContentView(shadeRoot)
        val token = HostFacts.viewToken(shadeHost)
        SurfaceFacts.noteDuoShadeQsShared(true)

        val qs = line(collect(listOf(row("shade", token, 49, 63, 1)), shadeRoot), "qs")
        assertTrue("the shared QS inherits the shade host: $qs", qs.contains("host=$token"))
        assertTrue("the shared row is named: $qs", qs.contains("shared=shade"))
    }

    @Test
    fun `a distinct qs row keeps its own host and shared none`() {
        val container = FrameLayout(activity)
        val shadeRoot = FrameLayout(activity)
        val shadeHost = View(activity)
        shadeRoot.addView(shadeHost, FrameLayout.LayoutParams(49, 63))
        val qsRoot = FrameLayout(activity)
        val qsHost = View(activity)
        qsRoot.addView(qsHost, FrameLayout.LayoutParams(49, 63))
        container.addView(shadeRoot)
        container.addView(qsRoot)
        activity.setContentView(container)
        val shadeToken = HostFacts.viewToken(shadeHost)
        val qsToken = HostFacts.viewToken(qsHost)

        // The marker is false after setUp: QS must use its own row, not the shade's.
        val lines = SurfaceFacts.collect(
            context = activity,
            mode = "duo",
            surfaces = listOf(
                IosSurface("home", null),
                IosSurface("keyguard", null),
                IosSurface("shade", shadeRoot),
                IosSurface("qs", qsRoot)
            ),
            settings = ModuleSettings.DEFAULT,
            hideFacts = emptyList(),
            tintLines = emptyList(),
            duoRows = listOf(
                row("shade", shadeToken, 49, 63, 1),
                row("qs", qsToken, 49, 63, 1)
            ),
            v3Status = emptyMap(),
            screen = screen()
        )
        val qs = line(lines, "qs")
        assertTrue("QS keeps its own host: $qs", qs.contains("host=$qsToken"))
        assertFalse("QS must not borrow the shade host: $qs", qs.contains("host=$shadeToken"))
        assertTrue("a distinct QS row is not shared: $qs", qs.contains("shared=none"))
    }

    @Test
    fun `a duo row lastDrawAgeMs token is preferred over the child scan`() {
        val root = FrameLayout(activity)
        val host = View(activity)
        root.addView(host, FrameLayout.LayoutParams(49, 63))
        activity.setContentView(root)
        val token = HostFacts.viewToken(host)
        val withAge = "duo row: surface=home host=$token size=0x0 seat=49x63 " +
            "draw=1 container=- lastDrawAgeMs=1234"

        val home = line(collect(listOf(withAge), root), "home")
        assertTrue("the runtime's own age is used: $home", home.contains("lastDrawAgeMs=1234"))
    }

    @Test
    fun `a synthetic visible host yields visible`() {
        val root = FrameLayout(activity)
        val host = View(activity)
        root.addView(host, FrameLayout.LayoutParams(49, 63))
        activity.setContentView(root)
        val token = HostFacts.viewToken(host)

        // First observation only arms the screen-on baseline; the later increase is the real delta.
        collect(listOf(row("home", token, 49, 63, 1)), root)
        val home = line(collect(listOf(row("home", token, 49, 63, 2)), root), "home")
        assertTrue(home, home.contains("verdict=visible reason=none"))
    }

    @Test
    fun `each ios surface names only its own host`() {
        IosV3HostGate.markInstalledForTest()
        val container = FrameLayout(activity)
        val homeRoot = FrameLayout(activity)
        val keyguardRoot = FrameLayout(activity)
        val homeHost = View(activity)
        val keyguardHost = View(activity)
        homeRoot.addView(homeHost, FrameLayout.LayoutParams(49, 63))
        keyguardRoot.addView(keyguardHost, FrameLayout.LayoutParams(49, 63))
        container.addView(homeRoot)
        container.addView(keyguardRoot)
        activity.setContentView(container)
        assertTrue(IosV3HostGate.register(homeHost, IosBlockView(activity), 49, 63, "home"))
        assertTrue(IosV3HostGate.register(keyguardHost, IosBlockView(activity), 49, 63, "keyguard"))

        val lines = SurfaceFacts.collect(
            context = activity,
            mode = "ios",
            surfaces = listOf(
                IosSurface("home", homeRoot),
                IosSurface("keyguard", keyguardRoot),
                IosSurface("shade", null),
                IosSurface("qs", null)
            ),
            settings = ModuleSettings.DEFAULT,
            hideFacts = emptyList(),
            tintLines = emptyList(),
            duoRows = emptyList(),
            v3Status = emptyMap(),
            screen = screen()
        )
        val homeToken = HostFacts.viewToken(homeHost)
        val keyToken = HostFacts.viewToken(keyguardHost)

        val home = line(lines, "home")
        val keyguard = line(lines, "keyguard")
        assertTrue(home, home.contains("host=$homeToken"))
        assertFalse(home, home.contains(keyToken))
        assertTrue(keyguard, keyguard.contains("host=$keyToken"))
        assertFalse(keyguard, keyguard.contains(homeToken))
        assertTrue(home, home.contains("hosts=1"))
        assertTrue(keyguard, keyguard.contains("hosts=1"))
    }

    @Test
    fun `a GONE ancestor yields gone_ancestor`() {
        val root = FrameLayout(activity)
        val container = FrameLayout(activity)
        val host = View(activity)
        container.addView(host, FrameLayout.LayoutParams(52, 58))
        root.addView(container, FrameLayout.LayoutParams(52, 58))
        activity.setContentView(root)
        container.visibility = View.GONE

        val home = line(collect(listOf(row("home", HostFacts.viewToken(host), 52, 58, 1)), root), "home")
        assertTrue(home, home.contains("gone_ancestor"))
        assertTrue(home, home.contains("verdict=attached_not_visible reason=gone_ancestor"))
    }

    @Test
    fun `a 1x1 seat yields seat below minimum`() {
        val root = FrameLayout(activity)
        val host = View(activity)
        root.addView(host, FrameLayout.LayoutParams(1, 1))
        activity.setContentView(root)

        val home = line(collect(listOf(row("home", HostFacts.viewToken(host), 1, 1, 1)), root), "home")
        assertTrue(home, home.contains("seat=1x1"))
        assertTrue(home, home.contains("verdict=attached_not_visible reason=seat<min"))
    }

    // Field u1210 212056 dump:2586/2591: the QS cluster root is null while the shade is explicitly
    // closed, so the old `qs=unknown` + `null != false` showing rule claimed the QS surface was showing.
    @Test
    fun `a closed shade with a null qs root makes qs closed and pending`() {
        val shadeRoot = FrameLayout(activity)
        val shadeHost = View(activity)
        shadeRoot.addView(shadeHost, FrameLayout.LayoutParams(49, 63))
        // Deliberately not attached: the shade window is closed, so its own root is not shown.
        val token = HostFacts.viewToken(shadeHost)
        val surfaces = listOf(
            IosSurface("home", null),
            IosSurface("keyguard", null),
            IosSurface("shade", shadeRoot),
            IosSurface("qs", null)
        )

        val screen = SurfaceFacts.screenState(activity, surfaces)
        assertTrue("the shade must be explicitly closed", screen.shadeShown == false)
        assertEquals("a null QS root derives its state from the closed shade", false, screen.qsShown)
        assertTrue(SurfaceFacts.screenLine(screen), SurfaceFacts.screenLine(screen).contains("qs=closed"))

        SurfaceFacts.noteDuoShadeQsShared(true)
        val lines = SurfaceFacts.collect(
            context = activity,
            mode = "duo",
            surfaces = surfaces,
            settings = ModuleSettings.DEFAULT,
            hideFacts = emptyList(),
            tintLines = emptyList(),
            duoRows = listOf(row("shade", token, 49, 63, 1)),
            v3Status = emptyMap(),
            screen = screen
        )
        val qs = line(lines, "qs")
        assertTrue("the shared QS host is named: $qs", qs.contains("host=$token"))
        assertTrue("a not-showing surface is pending, never not_shown: $qs", qs.contains("verdict=pending"))
        assertTrue(qs, qs.contains("reason=surface_hidden"))
        assertFalse("never a false not_shown: $qs", qs.contains("reason=not_shown"))
    }

    // Field reports 104149/140256/120933: a real `v3 host draw ... calls=1` plus a stamped last draw,
    // but `drawsSinceScreenOn=0` because the host-mode draw never called SurfaceFacts.noteDraw.
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun `a host mode draw stamps and yields visible after screen on`() {
        IosV3HostGate.markInstalledForTest()
        val root = FrameLayout(activity)
        val host = View(activity)
        root.addView(host, FrameLayout.LayoutParams(49, 63))
        activity.setContentView(root)

        val state = iosState()
        val metrics = IosBlockGeometry.measure(state, 40f, 2f, IosV3LayoutConfig(), false)
        val block = IosBlockView(activity)
        block.setBlock(state, metrics, lowThreshold = 20, percentInside = false)
        assertTrue(
            IosV3HostGate.register(host, block, metrics.drawWidth, metrics.drawHeight, "home")
        )

        // A fresh screen-on epoch, then a host-mode draw (not the attached-view onDraw path).
        SurfaceFacts.resetForTest()
        SurfaceFacts.noteScreenOnForTest()
        val canvas = Canvas(
            Bitmap.createBitmap(metrics.drawWidth, metrics.drawHeight, Bitmap.Config.ARGB_8888)
        )
        block.draw(canvas, metrics.drawWidth, metrics.drawHeight)
        assertNotNull("the host draw path must stamp the renderer", SurfaceFacts.drawStampForTest(block))

        val home = line(
            SurfaceFacts.collect(
                context = activity,
                mode = "ios",
                surfaces = listOf(
                    IosSurface("home", root),
                    IosSurface("keyguard", null),
                    IosSurface("shade", null),
                    IosSurface("qs", null)
                ),
                settings = ModuleSettings.DEFAULT,
                hideFacts = emptyList(),
                tintLines = emptyList(),
                duoRows = emptyList(),
                v3Status = emptyMap(),
                screen = screen()
            ),
            "home"
        )
        assertTrue("a real host draw is visible: $home", home.contains("verdict=visible"))
        assertFalse("never a false no-draw verdict: $home", home.contains("no_draw_after_screen_on"))
    }

    private fun iosState() = IosV3BlockState(
        surface = IosV3Surface.HOME,
        battery = IosV3Battery(
            level = 80,
            charging = false,
            plugged = false,
            low = false,
            powerSave = false,
            status = 3
        ),
        sims = listOf(IosV3Sim(slot = 1, subId = 1, level = 3, service = IosV3Service.IN_SERVICE, dataSub = true)),
        wifi = IosV3Wifi(3, IosV3WifiState.VALIDATED),
        dataLabel = "5G",
        airplane = false,
        tint = 0xFF000000.toInt()
    )
}
