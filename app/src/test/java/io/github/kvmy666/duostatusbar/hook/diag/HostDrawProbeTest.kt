package io.github.kvmy666.duostatusbar.hook.diag

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.v3.HostGateRegistry
import io.github.kvmy666.duostatusbar.hook.v3.HostGateRuntime
import io.github.kvmy666.duostatusbar.hook.v3.HostRenderer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * R43 item 2: the diagnostic-only `host probe:` snapshot. It pins the exact line shape, that the two
 * hook counters and `rendererDrawn` (the existing draw count) advance only for a registered host, that
 * a non-host changes nothing, that the host flags are read live at dump time, and that the line is
 * deterministic across repeated dumps. No draw/hide/skip behaviour is asserted here; that stays in
 * [io.github.kvmy666.duostatusbar.hook.HostGateDrawProofTest] and the registry tests.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HostDrawProbeTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private lateinit var registry: HostGateRegistry
    private lateinit var renderer: CountingRenderer

    private class CountingRenderer : HostRenderer {
        var calls: Int = 0

        override fun draw(canvas: Canvas, width: Int, height: Int) {
            calls++
        }
    }

    @Before
    fun setUp() {
        HostGateRuntime.resetForTest()
        registry = HostGateRegistry()
        registry.markInstalledForTest()
        HostGateRuntime.activate(registry)
        renderer = CountingRenderer()
    }

    @After
    fun tearDown() {
        HostGateRuntime.resetForTest()
        registry.clear()
    }

    private fun host(label: String = "duo-home"): View {
        val view = View(context)
        view.layout(0, 0, 30, 20)
        assertTrue(registry.register(view, renderer, 30, 20, label = label))
        return view
    }

    private fun canvas(): Canvas =
        Canvas(Bitmap.createBitmap(30, 20, Bitmap.Config.ARGB_8888))

    @Test
    fun `a freshly registered host probes zero counters and a false will-not-draw`() {
        host()

        val lines = HostDrawProbe.lines()
        assertEquals("one line per registered host", 1, lines.size)
        assertEquals(
            "host probe: surface=home label=duo-home drawHookEntered=0 " +
                "dispatchDrawHookEntered=0 rendererDrawn=0 willNotDraw=false layerType=0 " +
                "hardwareAccelerated=false size=30x20",
            lines.single()
        )
        assertEquals("registration alone draws nothing", 0, renderer.calls)
    }

    @Test
    fun `the view and dispatch hooks count separately and rendererDrawn counts real draws`() {
        val view = host()
        val canvas = canvas()

        assertTrue(registry.drawViaHook(view, canvas, viaDispatch = false))
        assertTrue(registry.drawViaHook(view, canvas, viaDispatch = true))

        val line = HostDrawProbe.lines().single()
        assertTrue(line, line.contains("drawHookEntered=1"))
        assertTrue(line, line.contains("dispatchDrawHookEntered=1"))
        assertTrue(line, line.contains("rendererDrawn=2"))
        assertEquals("the renderer drew twice", 2, renderer.calls)
    }

    @Test
    fun `a non-host view increments nothing and adds no line`() {
        val view = host()
        val canvas = canvas()
        assertTrue(registry.drawViaHook(view, canvas, viaDispatch = false))

        val stranger = View(context)
        stranger.layout(0, 0, 30, 20)
        assertFalse(registry.drawViaHook(stranger, canvas, viaDispatch = false))
        assertFalse(registry.drawViaHook(stranger, canvas, viaDispatch = true))

        val lines = HostDrawProbe.lines()
        assertEquals("the stranger contributes no line", 1, lines.size)
        val line = lines.single()
        assertTrue(line, line.contains("surface=home"))
        assertTrue(line, line.contains("drawHookEntered=1"))
        assertTrue(line, line.contains("dispatchDrawHookEntered=0"))
        assertTrue(line, line.contains("rendererDrawn=1"))
        assertEquals("only the registered host's renderer ran", 1, renderer.calls)
    }

    @Test
    fun `the will-not-draw and layer flags are read live at dump time`() {
        val view = host()
        assertEquals("registration clears WILL_NOT_DRAW", false, view.willNotDraw())

        view.setWillNotDraw(true)
        view.setLayerType(View.LAYER_TYPE_SOFTWARE, null)

        val line = HostDrawProbe.lines().single()
        assertTrue(line, line.contains("willNotDraw=true"))
        assertTrue(line, line.contains("layerType=1"))
    }

    @Test
    fun `the probe line is deterministic across repeated dumps`() {
        val view = host()
        registry.drawViaHook(view, canvas(), viaDispatch = false)

        val first = HostDrawProbe.lines()
        repeat(100) {
            assertEquals(first, HostDrawProbe.lines())
        }
    }
}
