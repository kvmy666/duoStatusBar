package io.github.kvmy666.duostatusbar.hook.v3.replay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.Mode
import io.github.kvmy666.duostatusbar.hook.ModeFactory
import io.github.kvmy666.duostatusbar.hook.ModeKeyController
import io.github.kvmy666.duostatusbar.hook.ModuleSettings
import io.github.kvmy666.duostatusbar.hook.v3.AttachedFrameLayout
import io.github.kvmy666.duostatusbar.hook.v3.FixedResourcesContext
import io.github.kvmy666.duostatusbar.hook.v3.IosV3HostCreates
import io.github.kvmy666.duostatusbar.hook.v3.IosV3HostGate
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Identity
import io.github.kvmy666.duostatusbar.hook.v3.IosV3RowDiscovery
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Runtime
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Status
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Surface
import io.github.kvmy666.duostatusbar.hook.v3.MiuiStatusBatteryContainer
import io.github.kvmy666.duostatusbar.hook.v3.NamedResources
import io.github.kvmy666.duostatusbar.hook.v3.StatusIconContainer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * R41-C U6 RED replay: the u1209 HyperOS (Redmi 2602BRT18C) QS host churn.
 *
 * The field dump (`diagnostics-dump.txt:2042`, `hostCreates=1008`) has two battery rows in the QS
 * window, both reported as `surface=qs`, each logging `v3 host create ... count=1` and then `count=2`
 * every ~500 ms while the offscreen renderer `creations` stayed 1. Those were runtime re-attach
 * bookkeeping, not new blocks: a transient release dropped the per-row ledger and every re-attach
 * counted (and logged) another host creation.
 *
 * The tree is built here from the report shape (no private data): a shade window carrying two
 * `MiuiStatusBatteryContainer` rows (`system_icons`, `system_icon_area`), each with a
 * `MiuiBatteryMeterView#battery`. The production row walker resolves a battery-container to its
 * non-container header, so each row holds a plain slot that is the discovered row, exactly the shape
 * `IosV3RowDiscovery` sees on the device.
 *
 * The trigger is modelled, never guessed: every third pass the root predicate flickers to false/absent
 * (a transient `releaseSurface root_gone`), and each cycle runs the two attach passes that produced the
 * observed 1/2 pattern. Both rows stay alive for the whole replay. The test requires:
 *  - one host per row for the process life (`hostCreates` delta <= 2, stable after the first pass);
 *  - `hostCreationsForTest` stays 1 and the first create line is emitted exactly once per row;
 *  - the renderer survives the churn: each transient release re-registers the same offscreen block and
 *    it takes a real draw again (never a new block, never a stale host);
 *  - after a final VISIBLE/attached pass both rows are attached and still drew;
 *  - a root flicker followed by `stop()` leaves no host registered (the stale-host leak regression).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IosV3HostChurnU1209ReplayTest {

    private val appContext: Context get() = ApplicationProvider.getApplicationContext()

    private var runtime: IosV3Runtime? = null
    private var flicker: Boolean = false

    @After
    fun tearDown() {
        runCatching { runtime?.stop() }
        runtime = null
        ModeKeyController.resetForTest()
        IosV3HostGate.clear()
        IosV3Status.reset()
        IosV3Status.beta = false
        IosV3Status.publish(emptyMap())
        L.clearRecentForTest()
    }

    @Test
    fun `the u1209 miui QS rows keep one host across root flicker churn`() {
        IosV3HostGate.clear()
        IosV3HostGate.markInstalledForTest()
        IosV3Status.reset()
        IosV3HostCreates.resetForTest()
        L.clearRecentForTest()
        ModeKeyController.resetForTest()

        val ids = mapOf(
            ROW1_ID to "system_icons",
            ROW2_ID to "system_icon_area",
            BATTERY_ID to "battery"
        )
        val context = FixedResourcesContext(
            appContext,
            NamedResources(appContext.resources, ids)
        )

        val window = AttachedFrameLayout(context)
        val row1 = batteryRow(context, ROW1_ID, left = 0, top = 0)
        val row2 = batteryRow(context, ROW2_ID, left = 640, top = 65)
        window.addView(row1.container)
        window.addView(row2.container)
        layoutView(window, 0, 0, 1280, 300)

        // The production walker must see exactly the two field rows before the runtime starts.
        val discovered = IosV3RowDiscovery.rows(window)
        assertEquals("two QS battery rows must be discoverable: $discovered", 2, discovered.size)

        flicker = false
        val runtime = enterIos(context, window)
        this.runtime = runtime

        val rows = IosV3RowDiscovery.rows(window)
        assertEquals("both rows must survive discovery", 2, rows.size)
        val rowNodes = rows.map { it.row }
        val engines = rowNodes.map { row ->
            val engine = runtime.engineForRowForTest(row)
            assertNotNull("row ${row.id} must get an engine", engine)
            engine!!
        }
        val hosts = engines.mapIndexed { index, engine ->
            val host = engine.attachedHostForTest()
            assertNotNull("row ${rowNodes[index].id} must adopt its battery host", host)
            host!!
        }
        val renderers = engines.map { it.rendererForTest() }
        assertTrue("the two rows must not be one view", rowNodes[0] !== rowNodes[1])
        assertNotNull("row 0 must have a renderer", renderers[0])
        assertNotNull("row 1 must have a renderer", renderers[1])
        assertTrue("the two rows must not share one renderer", renderers[0] !== renderers[1])

        // First-real-draw proof, before the churn: each Entry owns a real draw for its host.
        hosts.forEach { host ->
            assertTrue("host must be registered before the churn", IosV3HostGate.isHost(host))
            assertTrue("host must take a real draw", IosV3HostGate.drawViaHook(host, canvas()))
            assertTrue("a real draw must be recorded", IosV3HostGate.drawCalls(host) >= 1)
        }

        val createdAfterFirstPass = IosV3HostCreates.count
        assertTrue(
            "one host per row: delta=$createdAfterFirstPass",
            createdAfterFirstPass <= 2L
        )

        // 120 attach passes in 60 cycles (the observed two-pass 1/2 pattern). Every third pass the root
        // flickers away: releaseSurface(root_gone) runs while the rows stay alive. The next pass must
        // reuse the same host, not create another.
        repeat(CYCLES) { cycle ->
            repeat(PASSES_PER_CYCLE) { sub ->
                val pass = cycle * PASSES_PER_CYCLE + sub
                flicker = pass % 3 == 0
                runtime.attachPass()
            }
        }
        flicker = false

        assertEquals("the first pass is the only creation pass", createdAfterFirstPass, IosV3HostCreates.count)
        assertTrue("at most one host per row: ${IosV3HostCreates.count}", IosV3HostCreates.count <= 2L)

        rowNodes.forEach { row ->
            assertEquals("row must keep exactly one host creation", 1, runtime.hostCreationsForTest(row))
        }

        val log = L.recentText()
        assertEquals(
            "exactly one create line per row, never a count=2 churn: $log",
            2,
            count(log, "v3 host create: row=")
        )
        rowNodes.forEach { row ->
            val token = "v3 host create: row=${IosV3Identity.of(row)}"
            assertEquals("exactly one create line for $token: $log", 1, count(log, token))
        }
        assertTrue("the churn must never log a second creation: $log", !log.contains("count=2"))

        // A transient release is a real host teardown: the HostGate Entry is removed so a stale host can
        // never outlive the runtime (the stop/leak regression below). What must survive the churn is the
        // renderer itself: the same offscreen block is re-registered and can draw again, never a new
        // block and never a stale registration.
        val drawnAfterChurn = hosts.mapIndexed { index, host ->
            assertTrue("host[$index] must be re-registered after the churn: ${IosV3Status.surfaces}", IosV3HostGate.isHost(host))
            val spec = IosV3HostGate.spec(host)
            assertNotNull("host[$index] must still have a spec after the churn", spec)
            assertSame(
                "host[$index] must draw the same renderer, not a new block",
                renderers[index],
                spec!!.renderer
            )
            assertTrue("host[$index] must take a real draw after the churn", IosV3HostGate.drawViaHook(host, canvas()))
            val calls = IosV3HostGate.drawCalls(host)
            assertTrue("host[$index] must record a fresh draw", calls >= 1)
            calls
        }

        // End of the churn: show both rows and their ancestors, run one pass. Both rows stay attached,
        // keep the same renderer, and a non-flicker pass must not disturb the draw proof just recorded.
        row1.container.visibility = View.VISIBLE
        row2.container.visibility = View.VISIBLE
        rowNodes.forEach { row ->
            row.visibility = View.VISIBLE
            (row.getChildAt(row.childCount - 1) as? View)?.visibility = View.VISIBLE
        }
        runtime.attachPass()

        rowNodes.forEachIndexed { index, row ->
            val engine = runtime.engineForRowForTest(row)
            assertNotNull("row[$index] must keep its engine", engine)
            assertEquals("row[$index] must stay attached", row, engine!!.attachedRow())
            val host = hosts[index]
            assertTrue("row[$index] host must still be registered", IosV3HostGate.isHost(host))
            assertEquals(
                "row[$index] must keep the same renderer",
                renderers[index],
                IosV3HostGate.spec(host)!!.renderer
            )
            assertEquals(
                "row[$index] must keep the draw proof of this registration",
                drawnAfterChurn[index],
                IosV3HostGate.drawCalls(host)
            )
            assertTrue("row[$index] must still draw after the final pass", IosV3HostGate.drawViaHook(host, canvas()))
        }
    }

    @Test
    fun `a root flicker transient release then stop leaves no host registered`() {
        IosV3HostGate.clear()
        IosV3HostGate.markInstalledForTest()
        IosV3Status.reset()
        IosV3HostCreates.resetForTest()
        L.clearRecentForTest()
        ModeKeyController.resetForTest()

        val ids = mapOf(
            ROW1_ID to "system_icons",
            ROW2_ID to "system_icon_area",
            BATTERY_ID to "battery"
        )
        val context = FixedResourcesContext(
            appContext,
            NamedResources(appContext.resources, ids)
        )

        val window = AttachedFrameLayout(context)
        val row1 = batteryRow(context, ROW1_ID, left = 0, top = 0)
        val row2 = batteryRow(context, ROW2_ID, left = 640, top = 65)
        window.addView(row1.container)
        window.addView(row2.container)
        layoutView(window, 0, 0, 1280, 300)

        flicker = false
        val runtime = enterIos(context, window)
        this.runtime = runtime

        val rows = IosV3RowDiscovery.rows(window)
        assertEquals("both rows must be discoverable", 2, rows.size)
        val hosts = rows.map { node ->
            val engine = runtime.engineForRowForTest(node.row)
            assertNotNull("row ${node.row.id} must get an engine", engine)
            val host = engine!!.attachedHostForTest()
            assertNotNull("row ${node.row.id} must adopt a host", host)
            host!!
        }
        hosts.forEach { assertTrue("host must be registered before the flicker", IosV3HostGate.isHost(it)) }

        // A transient root loss while the rows stay attached: releaseSurface takes the
        // releaseForRowAlive path, which must still unregister the host and restore the stock row.
        flicker = true
        runtime.attachPass()

        hosts.forEach {
            assertFalse("a transient release must unregister its host", IosV3HostGate.isHost(it))
        }

        // The old bug cleared attachedHost without unregistering, so stop could not find the stale host.
        runtime.stop()
        this.runtime = null

        assertEquals("stop must leave no host registered", 0, IosV3HostGate.count())
        assertTrue("stop must leave the gate empty", IosV3HostGate.isEmpty())
        hosts.forEach { assertFalse("no host may survive stop", IosV3HostGate.isHost(it)) }
    }

    // ---------------------------------------------------------------------------------------------
    // Runtime wiring
    // ---------------------------------------------------------------------------------------------

    private fun enterIos(context: Context, window: FrameLayout): IosV3Runtime {
        var built: IosV3Runtime? = null
        ModeKeyController.register(Mode.IOS, ModeFactory { registry ->
            IosV3Runtime(
                context = context,
                registry = registry,
                classLoader = context.classLoader,
                systemUiPackage = "com.android.systemui",
                family = { "hyperos" },
                // Both shade/QS roots are the one window; a flicker removes the cached root for a pass.
                rootFor = { surface ->
                    if (surface == IosV3Surface.SHADE || surface == IosV3Surface.QS) {
                        if (flicker) null else window
                    } else {
                        null
                    }
                },
                settings = { ModuleSettings.DEFAULT.copy(iosMode = true) },
                beta = { true },
                clockId = 0,
                rootAlive = { !flicker },
                stockHeightProvider = { 34 },
                keyguardLockedProvider = { false }
            ).also { built = it }
        })
        val proof = ModeKeyController.enter(Mode.IOS)
        assertTrue("the IOS runtime must be built: $proof", proof.built)
        return checkNotNull(built) { "the IOS factory did not build a runtime" }
    }

    // ---------------------------------------------------------------------------------------------
    // Fixture tree (built in code from the report shape)
    // ---------------------------------------------------------------------------------------------

    private class MiuiBatteryMeterView(context: Context) : View(context)

    private class Row(
        val container: MiuiStatusBatteryContainer,
        val slot: FrameLayout,
        val battery: MiuiBatteryMeterView
    )

    /**
     * One field row: `MiuiStatusBatteryContainer` -> plain slot -> icon strip + `MiuiBatteryMeterView`.
     * The slot is the row the production walker resolves (a battery-container is never the row itself).
     */
    private fun batteryRow(context: Context, id: Int, left: Int, top: Int): Row {
        val container = MiuiStatusBatteryContainer(context).apply { this.id = id }
        val slot = AttachedFrameLayout(context).apply { this.id = id }
        val icons = StatusIconContainer(context)
        val battery = MiuiBatteryMeterView(context).apply { this.id = BATTERY_ID }
        slot.addView(icons)
        slot.addView(battery)
        container.addView(slot)

        layoutView(icons, 0, 0, 200, 65)
        layoutView(battery, 300, 0, 391, 65)
        layoutView(slot, 0, 0, 594, 65)
        layoutView(container, left, top, 594, 65)
        return Row(container, slot, battery)
    }

    private fun layoutView(view: View, left: Int, top: Int, width: Int, height: Int) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        view.layout(left, top, left + width, top + height)
    }

    private fun canvas(): Canvas =
        Canvas(Bitmap.createBitmap(600, 200, Bitmap.Config.ARGB_8888))

    private fun count(text: String, needle: String): Int {
        var n = 0
        var i = text.indexOf(needle)
        while (i >= 0) {
            n++
            i = text.indexOf(needle, i + needle.length)
        }
        return n
    }

    private companion object {
        const val CYCLES = 60
        const val PASSES_PER_CYCLE = 2
        const val ROW1_ID = 0x7f200101
        const val ROW2_ID = 0x7f200102
        const val BATTERY_ID = 0x7f200103
    }
}
