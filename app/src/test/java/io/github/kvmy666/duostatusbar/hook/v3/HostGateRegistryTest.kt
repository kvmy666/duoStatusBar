package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.diag.StageTrace
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock

/**
 * R36b-P2a proof for the shared host gate: the per-mode [HostGateRegistry] and the process-wide
 * [HostGateRuntime] pointer.
 *
 * These tests dispatch through the same seams the four `View`/`ViewGroup` hooks use
 * ([HostGateRuntime.drawForTest], [HostGateRuntime.measureForTest], [HostGateRuntime.layoutForTest])
 * and never install an Xposed hook. They pin the three properties the brief requires:
 * an unregistered identity costs one pointer read and never calls a renderer, a registered identity
 * draws once, and an inactive (null) pointer leaves the stock behaviour untouched.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HostGateRegistryTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private lateinit var registry: HostGateRegistry
    private lateinit var renderer: RecordingRenderer
    private lateinit var hostA: View
    private lateinit var hostB: View

    /** A renderer that only counts draws, so a dispatch can be attributed without pixels. */
    private class RecordingRenderer : HostRenderer {
        var calls: Int = 0

        override fun draw(canvas: Canvas, width: Int, height: Int) {
            calls++
        }
    }

    @Before
    fun setUp() {
        HostGateRuntime.resetForTest()
        registry = HostGateRegistry()
        // Availability is a registry-local seam here; the process pointer is wired separately.
        registry.markInstalledForTest()
        renderer = RecordingRenderer()
        hostA = View(context)
        hostB = View(context)
        assertTrue(registry.register(hostA, renderer, width = 230, height = 41, label = "home"))
        HostGateRuntime.activate(registry)
    }

    @After
    fun tearDown() {
        HostGateRuntime.resetForTest()
        registry.clear()
    }

    private fun emptyCanvas(width: Int = 230, height: Int = 41): Canvas =
        Canvas(Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888))

    @Test
    fun `an active registry never dispatches an unregistered host`() {
        assertTrue(HostGateRuntime.active === registry)
        assertFalse("host B is not registered", registry.isHost(hostB))

        assertFalse("unregistered draw must not be handled", HostGateRuntime.drawForTest(hostB, emptyCanvas()))
        assertNull("unregistered measure must return null", HostGateRuntime.measureForTest(hostB))
        assertNull(
            "unregistered layout must return null",
            HostGateRuntime.layoutForTest(hostB, 0, 10, 500, 92)
        )

        assertEquals("the registered renderer is never called for host B", 0, renderer.calls)
        assertEquals(0, registry.drawCalls(hostB))
    }

    @Test
    fun `re-registering the same renderer keeps the entry and its draw proof`() {
        // Seed the two pieces of Entry state a re-attach must not lose: the real draw count and the
        // captured stock end edge.
        assertTrue(HostGateRuntime.drawForTest(hostA, emptyCanvas()))
        assertEquals(1, registry.drawCalls(hostA))
        HostGateRuntime.layoutForTest(hostA, 0, 10, 500, 92)
        assertEquals(500, registry.stockEnd(hostA))

        // The same row re-attaches with a new block size/label: same renderer instance.
        assertTrue(registry.register(hostA, renderer, width = 200, height = 40, label = "qs"))

        assertEquals("a re-register must keep the draw proof", 1, registry.drawCalls(hostA))
        assertEquals("a re-register must keep the stock end edge", 500, registry.stockEnd(hostA))
        assertArrayEquals(
            "the same Entry only refreshes its size",
            intArrayOf(200, 40),
            HostGateRuntime.measureForTest(hostA)
        )

        // The next real draw appends to the same Entry, never a fresh one starting at zero.
        assertTrue(HostGateRuntime.drawForTest(hostA, emptyCanvas(200, 40)))
        assertEquals(2, registry.drawCalls(hostA))
        assertEquals(2, renderer.calls)
    }

    @Test
    fun `a different renderer replaces the entry and starts a fresh draw count`() {
        assertTrue(HostGateRuntime.drawForTest(hostA, emptyCanvas()))
        HostGateRuntime.layoutForTest(hostA, 0, 10, 500, 92)
        assertEquals(1, registry.drawCalls(hostA))
        assertEquals(500, registry.stockEnd(hostA))

        val replacement = RecordingRenderer()
        assertTrue(registry.register(hostA, replacement, width = 210, height = 42, label = "qs"))

        assertEquals("a new renderer is a new host Entry", 0, registry.drawCalls(hostA))
        assertNull("the old stock end edge belongs to the old Entry", registry.stockEnd(hostA))
        assertNull("no draw proof before the replacement draws", registry.lastDrawSize(hostA))
        assertTrue(HostGateRuntime.drawForTest(hostA, emptyCanvas(210, 42)))
        assertEquals(1, registry.drawCalls(hostA))
        assertEquals("the old renderer must not paint the new host", 1, renderer.calls)
        assertEquals(1, replacement.calls)
    }

    @Test
    fun `unregister removes the host so a transient release cannot leave a stale draw`() {
        assertTrue(HostGateRuntime.drawForTest(hostA, emptyCanvas()))
        assertEquals(1, registry.drawCalls(hostA))
        assertEquals(1, registry.count())

        registry.unregister(hostA)

        assertFalse("the host identity is gone", registry.isHost(hostA))
        assertEquals("no host remains registered", 0, registry.count())
        assertEquals("an unregistered host records no draw", 0, registry.drawCalls(hostA))
        assertFalse(
            "an unregistered host falls through to stock",
            HostGateRuntime.drawForTest(hostA, emptyCanvas())
        )

        // A later registration of the same renderer is a fresh Entry, never the stale draw proof.
        assertTrue(registry.register(hostA, renderer, width = 230, height = 41, label = "home"))
        assertEquals("a fresh registration starts at zero", 0, registry.drawCalls(hostA))
    }

    @Test
    fun `a registered host draws once and reports its size and stock end edge`() {
        assertTrue(HostGateRuntime.active === registry)
        assertTrue("host A is registered", registry.isHost(hostA))

        assertTrue("the dispatch draw is handled", HostGateRuntime.drawForTest(hostA, emptyCanvas()))
        assertEquals("the renderer is called exactly once", 1, renderer.calls)
        assertEquals("one real draw is recorded", 1, registry.drawCalls(hostA))

        assertArrayEquals(
            "measure reports the registered block size",
            intArrayOf(230, 41),
            HostGateRuntime.measureForTest(hostA)
        )
        val edges = HostGateRuntime.layoutForTest(hostA, 0, 10, 500, 92)
            ?: throw AssertionError("a registered host must rewrite its layout")
        assertEquals("layout returns four edges", 4, edges.size)
        assertEquals("the stock right edge is preserved", 500, edges[2])
        assertEquals("the host grows left by the block width", 270, edges[0])
    }

    @Test
    fun `draw evidence reports the host label time and call count`() {
        assertNull("a non-host has no evidence", registry.drawEvidence(hostB))
        val before = registry.drawEvidence(hostA)
        assertNotNull("a registered host has an entry before its first draw", before)
        assertEquals("no draw time before the first real draw", 0L, before!!.lastDrawElapsedMs)

        ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(100))
        assertTrue(HostGateRuntime.drawForTest(hostA, emptyCanvas()))
        val first = registry.drawEvidence(hostA)
        assertNotNull(first)
        assertEquals("home", first!!.label)
        assertEquals(1, first.drawCalls)
        assertTrue("the draw time is stamped: ${first.lastDrawElapsedMs}", first.lastDrawElapsedMs > 0L)

        ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(50))
        assertTrue(HostGateRuntime.drawForTest(hostA, emptyCanvas()))
        val second = registry.drawEvidence(hostA)!!
        assertEquals(2, second.drawCalls)
        assertTrue(
            "the later draw time replaces the earlier one: ${second.lastDrawElapsedMs}",
            second.lastDrawElapsedMs > first.lastDrawElapsedMs
        )
    }

    @Test
    fun `a null runtime pointer leaves the registered host to stock`() {
        // The registry still holds host A; only the process pointer is gone (mode not active).
        HostGateRuntime.resetForTest()
        assertNull(HostGateRuntime.active)

        assertFalse(
            "no mode is active, so draw must fall through to stock",
            HostGateRuntime.drawForTest(hostA, emptyCanvas())
        )
        assertNull(HostGateRuntime.measureForTest(hostA))
        assertNull(HostGateRuntime.layoutForTest(hostA, 0, 10, 500, 92))

        assertEquals("the renderer is never called", 0, renderer.calls)
        assertEquals("no draw is recorded", 0, registry.drawCalls(hostA))
    }

    @Test
    fun `a registration without a placement keeps the historical ios layout formula`() {
        // Host B is registered with no HostPlacement, exactly like every iOS registration.
        assertTrue(registry.register(hostB, renderer, width = 230, height = 41, label = "home"))
        val edges = HostGateRuntime.layoutForTest(hostB, 0, 10, 500, 92)
            ?: throw AssertionError("a registered host must rewrite its layout")
        // (r-width, t+(b-t-height)/2, r, newTop+height) = (270, 10+20, 500, 71)
        assertArrayEquals(intArrayOf(270, 30, 500, 71), edges)
    }

    @Test
    fun `a custom placement anchors the host where the mode asks`() {
        // The Duo seat: the row end is the parent width plus an offset, not the stock right edge.
        val duoPlacement = HostPlacement { _, _, top, _, bottom, width, height ->
            val end = 640
            val centredTop = top + (bottom - top - height) / 2
            intArrayOf(end - width, centredTop, end, centredTop + height)
        }
        assertTrue(
            registry.register(
                hostB,
                renderer,
                width = 230,
                height = 41,
                label = "duo-home",
                placement = duoPlacement
            )
        )
        val edges = HostGateRuntime.layoutForTest(hostB, 0, 10, 500, 92)
            ?: throw AssertionError("a registered host must rewrite its layout")
        assertArrayEquals(intArrayOf(410, 30, 640, 71), edges)
        assertEquals("the vendor end edge is still captured", 500, registry.stockEnd(hostB))
    }

    @Test
    fun `an unavailable gate names the stop once`() {
        StageTrace.resetForTest()
        L.clearRecentForTest()
        val fresh = HostGateRegistry()
        try {
            val host = View(context)
            assertFalse("the first registration is refused", fresh.register(host, renderer, 10, 20))
            assertFalse("the second registration is refused", fresh.register(host, renderer, 10, 20))

            val log = L.recentText()
            assertTrue(log, log.contains("attach: stage=host_gate state=stop"))
            assertEquals(
                "reason=unavailable must be named exactly once: $log",
                1,
                Regex("reason=unavailable").findAll(log).count()
            )
        } finally {
            fresh.clear()
        }
    }
}
