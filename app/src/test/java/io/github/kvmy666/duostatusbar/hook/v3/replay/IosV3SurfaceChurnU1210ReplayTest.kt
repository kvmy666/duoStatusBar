package io.github.kvmy666.duostatusbar.hook.v3.replay

import android.content.Context
import android.view.View
import android.view.ViewGroup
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
import io.github.kvmy666.duostatusbar.hook.v3.IosV3MeasureGate
import io.github.kvmy666.duostatusbar.hook.v3.IosV3RowDiscovery
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Runtime
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Status
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Surface
import io.github.kvmy666.duostatusbar.hook.v3.MiuiStatusBatteryContainer
import io.github.kvmy666.duostatusbar.hook.v3.NamedResources
import io.github.kvmy666.duostatusbar.hook.diag.HostDrawProbe
import io.github.kvmy666.duostatusbar.hook.diag.IosDiagBlock
import io.github.kvmy666.duostatusbar.hook.diag.IosReadersFact
import io.github.kvmy666.duostatusbar.hook.diag.IosSurface
import io.github.kvmy666.duostatusbar.hook.rom.RomAdapter
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * R43-A item 1 RED replay: the u1210d HyperOS 4 (Redmi 25053RT47C, OS4.0.4, SDK 37) QS surface churn.
 *
 * Field evidence (PRIVATE, not copied here):
 *  - `/home/abdulkarim/duoStatusBar/.pm/evidence/u1210d/r/module-log.txt:87`
 *    `v3 host create: row=MiuiStatusBatteryContainer#system_icons surface=qs count=1 ×35`
 *  - `module-log.txt:98`  `v3 host create: row=MiuiStatusBatteryContainer#system_icon_area surface=qs count=1 ×36`
 *  - `module-log.txt:3079` `v3 hide row: row=…#system_icons surface=qs … containerWidth=0 ×35`
 *  - `module-log.txt:3090` `v3 hide row: row=…#system_icon_area surface=qs … containerWidth=939/1061`
 *  - `/home/abdulkarim/duoStatusBar/.pm/evidence/u1210d/r/diagnostics-dump.txt:2581-2763` is the view tree:
 *    one `NotificationShadeWindowView` root, two `AlphaOptimizedLinearLayout` discovery rows, each with a
 *    `MiuiStatusBatteryContainer` (`system_icons`, `system_icon_area`) that directly owns the
 *    `MiuiStatusIconContainer#statusIcons` and `MiuiBatteryMeterView#battery` (248x50). `reasserts=0`
 *    everywhere: the vendor never re-showed the stock row, so the host re-creations were ours.
 *
 * This tree is synthetic and privacy-clean: it is built from the class/id/bounds shape in the field dump,
 * not from any report payload. Institutionally, the key difference from u1209 is the extra container:
 * `IosV3RowDiscovery` climbs past the battery container and keys the row at the `AttachedFrameLayout`,
 * while `IosV3Engine.attach` keys its `attachedNode.row` at the battery's direct parent (the container).
 * The runtime therefore sees the already-hosted container row as an unrelated new row every pass, the two
 * canonical surfaces never free up, and `ensureExtraEngine`/`reapExtraEngines` recreate an offscreen extra
 * host over and over. The two tests below pin that: stable rows must keep one QS host, and a real vendor
 * row replacement must only ever create the next row's single host.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IosV3SurfaceChurnU1210ReplayTest {

    private val appContext: Context get() = ApplicationProvider.getApplicationContext()

    private var runtime: IosV3Runtime? = null

    @After
    fun tearDown() {
        runCatching { runtime?.stop() }
        runtime = null
        ModeKeyController.resetForTest()
        IosV3HostGate.clear()
        IosV3MeasureGate.clear()
        IosV3Status.reset()
        IosV3Status.beta = false
        IosV3Status.publish(emptyMap())
        IosDiagBlock.resetForTest()
        L.clearRecentForTest()
    }

    /**
     * Scenario 1 (the primary acceptance): the two u1210d rows are stable instances; only the runtime
     * itself runs, with no vendor replacement and no root flicker. 100 attach passes (the field cadence
     * was ~580 ms) must still leave exactly one QS host creation and both rows hosted throughout.
     */
    @Test
    fun `stable u1210 rows keep one QS host across 100 attach passes`() {
        reset()
        val context = fixedContext()
        val window = AttachedFrameLayout(context)
        val rowA = addRow(context, window, ROW_A_ID, CONTAINER_A_ID, iconsWidth = 200)
        val rowB = addRow(context, window, ROW_B_ID, CONTAINER_B_ID, iconsWidth = 0)
        layoutWindow(window)

        // The production walker must resolve exactly the two field rows before the runtime starts.
        val discovered = IosV3RowDiscovery.rows(window)
        assertEquals("two u1210 battery rows must be discoverable: $discovered", 2, discovered.size)

        val runtime = enterIos(context, window)
        this.runtime = runtime

        val qsEngine = runtime.engineForTest(IosV3Surface.QS)
        assertNotNull("the QS engine must exist", qsEngine)
        val shadeEngine = runtime.engineForTest(IosV3Surface.SHADE)
        assertNotNull("the SHADE engine must exist", shadeEngine)
        val qsRenderer = qsEngine!!.rendererForTest()
        val shadeRenderer = shadeEngine!!.rendererForTest()
        assertNotNull("the QS row must be hosted after the start pass", qsRenderer)
        assertNotNull("the shade row must be hosted after the start pass", shadeRenderer)
        // Both stock leaves of every hosted row are hidden by the row-slot route on the first attach.
        for (row in listOf(rowA, rowB)) {
            assertEquals("the Wi-Fi leaf must be hidden after the first attach", View.GONE, row.wifi.visibility)
            assertEquals("the mobile leaf must be hidden after the first attach", View.GONE, row.mobile.visibility)
        }

        val unhosted = ArrayList<String>()
        val rendererChanges = ArrayList<String>()

        repeat(PASSES) { pass ->
            val beforeA = IosV3HostGate.isHost(rowA.battery)
            val beforeB = IosV3HostGate.isHost(rowB.battery)
            runtime.attachPass()
            val afterA = IosV3HostGate.isHost(rowA.battery)
            val afterB = IosV3HostGate.isHost(rowB.battery)

            // "stock never re-shown between passes": a row that was a host before this pass and is still
            // parented under the shaded window must still be a host after it. A row discovered only on
            // this pass is allowed its one attach pass (before=false -> not recorded).
            if (beforeA && rowA.layout.parent === window && !afterA) {
                unhosted += "pass=$pass row=system_icons"
            }
            if (beforeB && rowB.layout.parent === window && !afterB) {
                unhosted += "pass=$pass row=system_icon_area"
            }

            if (runtime.engineForTest(IosV3Surface.QS)?.rendererForTest() !== qsRenderer) {
                rendererChanges += "pass=$pass qs"
            }
            if (runtime.engineForTest(IosV3Surface.SHADE)?.rendererForTest() !== shadeRenderer) {
                rendererChanges += "pass=$pass shade"
            }
        }

        val totalCreates = IosV3HostCreates.count
        val log = L.recentText()
        val qsLines = createLines(log, "qs")
        println(
            "R43-A replay1: qsCreateLines=${qsLines.size} qsCreates=${createCount(log, "qs")} " +
                "totalCreates=$totalCreates unhosted=${unhosted.size} " +
                "rendererChanges=${rendererChanges.size}"
        )

        // Green assertion. On 18d079f this sees two QS create lines (both container rows), each folded
        // with a large ×N; on the fixed tree the QS surface is born exactly once.
        assertEquals(
            "the QS surface must be born exactly once " +
                "(totalCreates=$totalCreates, qsLines=$qsLines, unhosted=$unhosted)",
            1,
            qsLines.size
        )
        assertEquals(
            "the QS surface must create exactly one host " +
                "(totalCreates=$totalCreates, qsLines=$qsLines)",
            1,
            createCount(log, "qs")
        )
        assertTrue(
            "total host creates must stay at/below the two surfaces born: totalCreates=$totalCreates",
            totalCreates <= SURFACES_BORN
        )
        assertTrue("a live row under the window must never lose its host: $unhosted", unhosted.isEmpty())
        assertTrue(
            "one renderer per surface: the engine renderer must not change: $rendererChanges",
            rendererChanges.isEmpty()
        )
        val qsCreate = qsLines.single()
        assertTrue(
            "the QS create line must carry the row instance identity: $qsCreate",
            qsCreate.contains("rowHex=0x")
        )
        assertTrue(
            "the QS create line must carry the engine identity: $qsCreate",
            qsCreate.contains("engine=0x")
        )
    }

    /**
     * Scenario 2 (final rule): the vendor re-instantiates both rows every two passes. The surface host
     * is born once and re-homed onto each fresh row with the same engine + renderer: zero new QS
     * creations over the replacement cycles, every fresh row hosted, and at least one `v3 host reuse`
     * line for QS as the rehome proof. On 18d079f the container/discovery key mismatch turns this into
     * an extra-engine + QS create per pass, so the zero-create assertion fails.
     */
    @Test
    fun `vendor row replacement re-homes each new row without a QS create`() {
        reset()
        val context = fixedContext()
        val window = AttachedFrameLayout(context)
        addRow(context, window, ROW_A_ID, CONTAINER_A_ID, iconsWidth = 200)
        addRow(context, window, ROW_B_ID, CONTAINER_B_ID, iconsWidth = 0)
        layoutWindow(window)
        assertEquals("two rows must be discoverable before the replay", 2, IosV3RowDiscovery.rows(window).size)

        val runtime = enterIos(context, window)
        this.runtime = runtime
        val qsEngine = runtime.engineForTest(IosV3Surface.QS)
        assertNotNull("the QS engine must exist", qsEngine)
        val qsRenderer = qsEngine!!.rendererForTest()
        assertNotNull("the QS row must be hosted after the start pass", qsRenderer)

        // Count only the replacement cycles, not the warm-up set.
        IosV3HostCreates.resetForTest()
        L.clearRecentForTest()

        val unhosted = ArrayList<String>()
        val rendererChanges = ArrayList<String>()

        repeat(CYCLES) { cycle ->
            // Vendor row replacement: remove both discovery rows, build fresh instances, lay them out.
            window.removeAllViews()
            val rowA = addRow(context, window, ROW_A_ID, CONTAINER_A_ID, iconsWidth = 200)
            val rowB = addRow(context, window, ROW_B_ID, CONTAINER_B_ID, iconsWidth = 0)
            layoutWindow(window)
            assertEquals(
                "cycle $cycle: two fresh rows must be discoverable",
                2,
                IosV3RowDiscovery.rows(window).size
            )

            repeat(PASSES_PER_CYCLE) { sub ->
                runtime.attachPass()
                if (!IosV3HostGate.isHost(rowA.battery)) {
                    unhosted += "cycle=$cycle pass=$sub row=system_icons"
                }
                if (!IosV3HostGate.isHost(rowB.battery)) {
                    unhosted += "cycle=$cycle pass=$sub row=system_icon_area"
                }
                if (runtime.engineForTest(IosV3Surface.QS)?.rendererForTest() !== qsRenderer) {
                    rendererChanges += "cycle=$cycle pass=$sub qs"
                }
            }
        }

        val log = L.recentText()
        val qsLines = createLines(log, "qs")
        val qsCreates = createCount(log, "qs")
        val totalCreates = IosV3HostCreates.count
        val reuseQs = log.lineSequence().count { line ->
            line.contains("v3 host reuse:") && line.contains("surface=qs")
        }
        println(
            "R43-A replay2: qsCreateLines=${qsLines.size} qsCreates=$qsCreates " +
                "totalCreates=$totalCreates unhosted=${unhosted.size} " +
                "rendererChanges=${rendererChanges.size} qsReuseLines=$reuseQs"
        )

        // The QS host was born during the warm-up. Over 40 vendor row replacements the same engine +
        // renderer is re-homed, so no new create is counted or logged.
        assertEquals(
            "vendor row replacement must never create a new QS host " +
                "(totalCreates=$totalCreates, qsLines=$qsLines, unhosted=${unhosted.size})",
            0,
            qsCreates
        )
        assertTrue(
            "the QS surface must not log a second create: (totalCreates=$totalCreates, qsLines=$qsLines)",
            qsLines.isEmpty()
        )
        assertEquals(
            "only re-homes may occur after the warm-up: (totalCreates=$totalCreates, qsLines=$qsLines)",
            0L,
            totalCreates
        )
        assertTrue(
            "both current rows must be hosted after each pass: " +
                "first=${unhosted.firstOrNull()} count=${unhosted.size}",
            unhosted.isEmpty()
        )
        assertTrue(
            "one renderer per surface: the QS engine renderer must not change: " +
                "first=${rendererChanges.firstOrNull()} count=${rendererChanges.size}",
            rendererChanges.isEmpty()
        )
        assertTrue(
            "the replacement cycles must prove a QS rehome with a bounded reuse line: $log",
            log.lineSequence().any { line ->
                line.contains("v3 host reuse:") && line.contains("surface=qs") &&
                    line.contains("rowHex=0x") && line.contains("engine=0x")
            }
        )
    }

    /**
     * Scenario 3 (guard): four QS host creations inside the window stop only QS. The warm-up birth is
     * creation 1; three test-seam calls make the fourth trip. After the trip no pass may create
     * another QS host, the QS stock battery is visible, and SHADE keeps working.
     */
    @Test
    fun `forced QS surface churn stops only QS`() {
        reset()
        val context = fixedContext()
        val window = AttachedFrameLayout(context)
        val rowA = addRow(context, window, ROW_A_ID, CONTAINER_A_ID, iconsWidth = 200)
        val rowB = addRow(context, window, ROW_B_ID, CONTAINER_B_ID, iconsWidth = 0)
        layoutWindow(window)

        val runtime = enterIos(context, window)
        this.runtime = runtime

        val rows = listOf(rowA, rowB)
        val qs = rows.first { runtime.assignedSurfaceForTest(it.layout) == IosV3Surface.QS }
        val shade = rows.first { it !== qs }
        assertTrue("the QS row must be hosted before the churn", IosV3HostGate.isHost(qs.battery))
        assertTrue("the SHADE row must be hosted before the churn", IosV3HostGate.isHost(shade.battery))
        // The blocker proof needs the pre-stop state: the row-slot route has hidden both QS leaves.
        assertEquals("the QS Wi-Fi leaf must be hidden before the stop", View.GONE, qs.wifi.visibility)
        assertEquals("the QS mobile leaf must be hidden before the stop", View.GONE, qs.mobile.visibility)

        val createsBefore = IosV3HostCreates.count
        L.clearRecentForTest()

        // The warm-up birth is creation 1; these are creations 2, 3 and 4 (the trip).
        repeat(3) { runtime.noteSurfaceCreationForTest(IosV3Surface.QS) }

        val log = L.recentText()
        assertTrue(
            "the 4th creation must stop the QS surface: $log",
            log.contains("v3 surface_churn_stop: surface=qs creates=4 windowMs=10000")
        )
        assertFalse("the QS host must be unregistered", IosV3HostGate.isHost(qs.battery))
        assertEquals("the QS stock battery stays visible", View.VISIBLE, qs.battery.visibility)
        // The blocker regression: engine.stop() restores the row slots/view, so the leaves are visible.
        assertEquals("the QS Wi-Fi leaf must be restored", View.VISIBLE, qs.wifi.visibility)
        assertEquals("the QS mobile leaf must be restored", View.VISIBLE, qs.mobile.visibility)
        assertTrue(
            "the stopped QS ignored-slot container must be clean: ${qs.icons.mIgnoredSlots}",
            qs.icons.mIgnoredSlots.none { it == "wifi" || it == "mobile" }
        )
        assertEquals("a guard stop must not create a host", createsBefore, IosV3HostCreates.count)
        assertTrue("SHADE may stay hosted", IosV3HostGate.isHost(shade.battery))

        L.clearRecentForTest()
        repeat(10) { runtime.attachPass() }
        assertFalse("no later pass may host the stopped QS row", IosV3HostGate.isHost(qs.battery))
        assertEquals(
            "no later pass may create a QS host: ${L.recentText()}",
            0,
            createLines(L.recentText(), "qs").size
        )
        assertEquals("no later pass may count a QS creation", createsBefore, IosV3HostCreates.count)
        assertTrue("SHADE keeps working", IosV3HostGate.isHost(shade.battery))

        val afterStopLog = L.recentText()
        println(
            "R43-A replay3: stopLine=${log.contains("v3 surface_churn_stop: surface=qs creates=4 windowMs=10000")} " +
                "qsCreateLines=${createLines(afterStopLog, "qs").size} " +
                "totalCreates=${IosV3HostCreates.count} createsBefore=$createsBefore " +
                "qsLeafWifi=${qs.wifi.visibility} qsLeafMobile=${qs.mobile.visibility} " +
                "qsHosted=${IosV3HostGate.isHost(qs.battery)} shadeHosted=${IosV3HostGate.isHost(shade.battery)}"
        )
    }

    /**
     * Scenario 3 reverse (finding 2): four SHADE host creations stop only SHADE. The real SHADE birth
     * is creation 1; three seam calls make the fourth trip. A stopped SHADE row must never be re-hosted
     * as a QS extra on a later pass, its stock leaves must be restored, and QS keeps working.
     */
    @Test
    fun `forced SHADE surface churn stops only SHADE and never re-hosts it`() {
        reset()
        val context = fixedContext()
        val window = AttachedFrameLayout(context)
        val rowA = addRow(context, window, ROW_A_ID, CONTAINER_A_ID, iconsWidth = 200)
        val rowB = addRow(context, window, ROW_B_ID, CONTAINER_B_ID, iconsWidth = 0)
        layoutWindow(window)

        val runtime = enterIos(context, window)
        this.runtime = runtime

        val rows = listOf(rowA, rowB)
        val shade = rows.first { runtime.assignedSurfaceForTest(it.layout) == IosV3Surface.SHADE }
        val qs = rows.first { it !== shade }
        assertTrue("the SHADE row must be hosted before the churn", IosV3HostGate.isHost(shade.battery))
        assertTrue("the QS row must be hosted before the churn", IosV3HostGate.isHost(qs.battery))
        // The blocker proof needs the pre-stop state: the row-slot route has hidden both SHADE leaves.
        assertEquals("the SHADE Wi-Fi leaf must be hidden before the stop", View.GONE, shade.wifi.visibility)
        assertEquals("the SHADE mobile leaf must be hidden before the stop", View.GONE, shade.mobile.visibility)

        val createsBefore = IosV3HostCreates.count
        L.clearRecentForTest()

        // The real SHADE birth is creation 1; these are creations 2, 3 and 4 (the trip).
        repeat(3) { runtime.noteSurfaceCreationForTest(IosV3Surface.SHADE) }

        val log = L.recentText()
        assertTrue(
            "the 4th SHADE creation must stop the SHADE surface: $log",
            log.contains("v3 surface_churn_stop: surface=shade creates=4 windowMs=10000")
        )
        assertFalse("the SHADE host must be unregistered", IosV3HostGate.isHost(shade.battery))
        assertEquals("the SHADE stock battery stays visible", View.VISIBLE, shade.battery.visibility)
        // The stopped row's leaves are restored by engine.stop(), not by a hold-only release.
        assertEquals("the SHADE Wi-Fi leaf must be restored", View.VISIBLE, shade.wifi.visibility)
        assertEquals("the SHADE mobile leaf must be restored", View.VISIBLE, shade.mobile.visibility)
        assertEquals("a guard stop must not create a host", createsBefore, IosV3HostCreates.count)
        assertTrue("QS may stay hosted", IosV3HostGate.isHost(qs.battery))

        L.clearRecentForTest()
        repeat(10) { runtime.attachPass() }
        assertFalse("no later pass may host the stopped SHADE row", IosV3HostGate.isHost(shade.battery))
        assertEquals(
            "the stopped SHADE row must never be re-hosted as a QS extra: ${L.recentText()}",
            0,
            createLines(L.recentText(), "qs").size
        )
        assertEquals("no later pass may count a creation", createsBefore, IosV3HostCreates.count)
        assertTrue("QS keeps working", IosV3HostGate.isHost(qs.battery))

        val afterStopLog = L.recentText()
        println(
            "R43-A replay4(reversed-shade): " +
                "stopLine=${log.contains("v3 surface_churn_stop: surface=shade creates=4 windowMs=10000")} " +
                "qsCreateLines=${createLines(afterStopLog, "qs").size} " +
                "totalCreates=${IosV3HostCreates.count} createsBefore=$createsBefore " +
                "shadeLeafWifi=${shade.wifi.visibility} shadeLeafMobile=${shade.mobile.visibility} " +
                "shadeHosted=${IosV3HostGate.isHost(shade.battery)} qsHosted=${IosV3HostGate.isHost(qs.battery)}"
        )
    }

    /**
     * R43-MERGE cross-check b: the R43-B `host probe:` line is built from registered hosts. A churn
     * stop runs engine.stop() -> unregister; the stopped surface must vanish from the probe list
     * (no stale counters), while the live SHADE host keeps its line.
     */
    @Test
    fun `a churn-stopped QS surface leaves no host probe`() {
        reset()
        val context = fixedContext()
        val window = AttachedFrameLayout(context)
        val rowA = addRow(context, window, ROW_A_ID, CONTAINER_A_ID, iconsWidth = 200)
        val rowB = addRow(context, window, ROW_B_ID, CONTAINER_B_ID, iconsWidth = 0)
        layoutWindow(window)

        val runtime = enterIos(context, window)
        this.runtime = runtime

        val rows = listOf(rowA, rowB)
        val qs = rows.first { runtime.assignedSurfaceForTest(it.layout) == IosV3Surface.QS }
        val shade = rows.first { it !== qs }

        val before = HostDrawProbe.lines()
        assertEquals("both live hosts must be probed once: $before", 2, before.size)
        assertTrue("the QS host must be probed before the stop: $before", before.any { it.contains("surface=qs") })
        assertTrue("the SHADE host must be probed before the stop: $before", before.any { it.contains("surface=shade") })

        repeat(3) { runtime.noteSurfaceCreationForTest(IosV3Surface.QS) }

        val after = HostDrawProbe.lines()
        assertFalse("the stopped QS host must not leave a probe line: $after", after.any { it.contains("surface=qs") })
        assertTrue("the live SHADE host must keep its probe line: $after", after.any { it.contains("surface=shade") })

        repeat(10) { runtime.attachPass() }
        val later = HostDrawProbe.lines()
        assertFalse("no later pass may probe the stopped QS host: $later", later.any { it.contains("surface=qs") })
        assertTrue("SHADE keeps its probe line: $later", later.any { it.contains("surface=shade") })
        println("R43-MERGE probe-after-churn: before=$before after=$after later=$later")
    }

    /**
     * R43-MERGE cross-check c: on the u1210d HyperOS 4 tree, the R43-C deferred inventory must not
     * suppress the `ios verdict:` line on the first dump or after the deferred walk completes.
     */
    @Test
    fun `the u1210d deferred inventory still forms the ios verdict`() {
        reset()
        IosDiagBlock.resetForTest()
        IosDiagBlock.setReadersForTest(IosReadersFact("live", "live", "live", "none", 2))
        val context = fixedContext()
        val window = AttachedFrameLayout(context)
        addRow(context, window, ROW_A_ID, CONTAINER_A_ID, iconsWidth = 200)
        addRow(context, window, ROW_B_ID, CONTAINER_B_ID, iconsWidth = 0)
        layoutWindow(window)

        val runtime = enterIos(context, window)
        this.runtime = runtime

        val settings = ModuleSettings.DEFAULT.copy(iosMode = true)
        val surfaces = listOf(IosSurface("qs", window), IosSurface("shade", window))
        val rom = RomAdapter(
            id = "hyperos",
            label = "HyperOS",
            systemUiPackage = "com.android.systemui",
            containerIds = emptyList(),
            batteryId = "battery",
            notes = "test"
        )

        val first = IosDiagBlock.moduleLines(context, settings, surfaces, rom)
        assertTrue(
            "the first u1210d dump must defer the QS inventory: $first",
            first.any { it.contains("ios inventory: surface=qs inventory=deferred") }
        )
        assertTrue(
            "the first u1210d dump must defer the SHADE inventory: $first",
            first.any { it.contains("ios inventory: surface=shade inventory=deferred") }
        )
        assertTrue(
            "the ios verdict line must still form with a deferred inventory: $first",
            first.any { it.startsWith("ios verdict:") }
        )

        IosDiagBlock.runPendingScansForTest()

        val second = IosDiagBlock.moduleLines(context, settings, surfaces, rom)
        assertFalse(
            "a completed walk must stop deferring on the u1210d tree: $second",
            second.any { it.contains("inventory=deferred") }
        )
        assertTrue(
            "the ios verdict line must survive the completed walk: $second",
            second.any { it.startsWith("ios verdict:") }
        )
        println(
            "R43-MERGE deferred-verdict: firstDeferred=" +
                first.filter { it.contains("inventory=deferred") } +
                " verdict=" + second.firstOrNull { it.startsWith("ios verdict:") }
        )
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
                // One shade window is the root for both SHADE and QS, as DuoHook.v3Root does.
                rootFor = { surface ->
                    if (surface == IosV3Surface.SHADE || surface == IosV3Surface.QS) window else null
                },
                settings = { ModuleSettings.DEFAULT.copy(iosMode = true) },
                beta = { true },
                clockId = 0,
                stockHeightProvider = { 34 },
                keyguardLockedProvider = { false }
            ).also { built = it }
        })
        val proof = ModeKeyController.enter(Mode.IOS)
        assertTrue("the IOS runtime must be built: $proof", proof.built)
        return checkNotNull(built) { "the IOS factory did not build a runtime" }
    }

    // ---------------------------------------------------------------------------------------------
    // Fixture tree (built in code from the u1210d shape, no private data)
    // ---------------------------------------------------------------------------------------------

    private class MiuiBatteryMeterView(context: Context) : View(context) {
        /** Mirror the identity rule of the production measure hook (it cannot install under Robolectric). */
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            if (IosV3MeasureGate.shouldZero(this)) {
                setMeasuredDimension(0, 0)
                return
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }

    /**
     * A stock Wi-Fi leaf that carries the `wifi` slot. It is a group with a visible child so the
     * window-wide visible router never treats it as the leaf; the per-row row-slot hide owns it.
     */
    private class WifiLeafView(context: Context) : FrameLayout(context) {
        fun getSlot(): String = "wifi"
    }

    /** A stock mobile leaf that carries the `mobile` slot; its id deliberately does not read `mobile`. */
    private class MobileLeafView(context: Context) : View(context) {
        fun getSlot(): String = "mobile"
    }

    /** A local icon container with the ignored-slot API the production row hide binds to. */
    private class StatusIconContainer(context: Context) : ViewGroup(context) {
        val mIgnoredSlots: MutableList<String> = mutableListOf()

        fun setIgnoredSlots(slots: List<String>) {
            mIgnoredSlots.clear()
            mIgnoredSlots.addAll(slots)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                child.layout(0, 0, child.measuredWidth, child.measuredHeight)
            }
        }
    }

    private class Row(
        val layout: AttachedFrameLayout,
        val container: MiuiStatusBatteryContainer,
        val battery: MiuiBatteryMeterView,
        val icons: StatusIconContainer,
        val wifi: WifiLeafView,
        val mobile: MobileLeafView
    )

    /**
     * One field row: discovery row (`AlphaOptimizedLinearLayout#status_bar_area`) ->
     * `MiuiStatusBatteryContainer#system_icons|system_icon_area` -> icon strip + battery. The battery
     * container is the battery's direct parent, so `IosV3Engine.attach` keys the row at the container
     * while `IosV3RowDiscovery` keys it at the discovery row: the u1210d mismatch.
     */
    private fun addRow(
        context: Context,
        window: FrameLayout,
        rowId: Int,
        containerId: Int,
        iconsWidth: Int
    ): Row {
        val layout = AttachedFrameLayout(context).apply { this.id = rowId }
        val container = MiuiStatusBatteryContainer(context).apply { this.id = containerId }
        val icons = StatusIconContainer(context).apply { this.id = ICONS_ID }
        val battery = MiuiBatteryMeterView(context).apply { this.id = BATTERY_ID }
        // Two visible stock leaves per row; they are the rows' hidden (and later restored) icons.
        val wifi = WifiLeafView(context).apply {
            this.id = WIFI_ID
            addView(View(context))
        }
        val mobile = MobileLeafView(context).apply { this.id = MOBILE_ID }
        icons.addView(wifi)
        icons.addView(mobile)
        container.addView(icons)
        container.addView(battery)
        layout.addView(container)

        layoutView(container, 0, 0, CONTAINER_W, CONTAINER_H)
        layoutView(layout, 0, 0, ROW_W, ROW_H)
        window.addView(layout)
        return Row(layout, container, battery, icons, wifi, mobile)
    }

    /** Lay out the window and then pin the pieces; the shared test container lays only its first child. */
    private fun layoutWindow(window: FrameLayout) {
        layoutView(window, 0, 0, WINDOW_W, WINDOW_H)
        for (index in 0 until window.childCount) {
            val layout = window.getChildAt(index) as? AttachedFrameLayout ?: continue
            val container = layout.getChildAt(0) as? MiuiStatusBatteryContainer ?: continue
            val icons = container.getChildAt(0) as? StatusIconContainer ?: continue
            val battery = container.getChildAt(1) as? MiuiBatteryMeterView ?: continue
            val iconsWidth = if (container.id == CONTAINER_B_ID) 0 else ICONS_W
            layoutView(icons, 0, 0, iconsWidth, PIECE_H)
            for (leafIndex in 0 until icons.childCount) {
                layoutView(icons.getChildAt(leafIndex), 0, 0, LEAF_W, LEAF_H)
            }
            layoutView(battery, 0, 0, BATTERY_W, BATTERY_H)
        }
    }

    private fun layoutView(view: View, left: Int, top: Int, width: Int, height: Int) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        view.layout(left, top, left + width, top + height)
    }

    // ---------------------------------------------------------------------------------------------
    // Assertion helpers
    // ---------------------------------------------------------------------------------------------

    private fun reset() {
        IosV3HostGate.clear()
        IosV3HostGate.markInstalledForTest()
        IosV3MeasureGate.clear()
        IosV3Status.reset()
        IosV3HostCreates.resetForTest()
        L.clearRecentForTest()
        ModeKeyController.resetForTest()
    }

    private fun fixedContext(): Context {
        val ids = mapOf(
            ROW_A_ID to "status_bar_area",
            ROW_B_ID to "status_icons_container",
            CONTAINER_A_ID to "system_icons",
            CONTAINER_B_ID to "system_icon_area",
            ICONS_ID to "statusIcons",
            BATTERY_ID to "battery",
            // The leaves carry their slot through `getSlot()`, not through a name the window-wide
            // visible router would match; the per-row row-slot hide owns them.
            WIFI_ID to "wifi_leaf",
            MOBILE_ID to "mobile_leaf"
        )
        return FixedResourcesContext(appContext, NamedResources(appContext.resources, ids))
    }

    private fun createLines(log: String, surface: String): List<String> =
        log.lineSequence()
            .filter { it.contains("v3 host create:") && it.contains("surface=$surface") }
            .toList()

    /** Sums a folded line's `×N` suffix so a deduped churn still reports its real creation count. */
    private fun createCount(log: String, surface: String): Int =
        createLines(log, surface).sumOf { line ->
            FOLDED_COUNT.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 1
        }

    private companion object {
        const val PASSES = 100
        const val CYCLES = 40
        const val PASSES_PER_CYCLE = 2
        const val SURFACES_BORN = 2L

        const val WINDOW_W = 1280
        const val WINDOW_H = 300
        const val ROW_W = 594
        const val ROW_H = 152
        const val CONTAINER_W = 248
        const val CONTAINER_H = 152
        const val BATTERY_W = 248
        const val BATTERY_H = 50
        const val PIECE_H = 50
        const val ICONS_W = 200
        const val LEAF_W = 20
        const val LEAF_H = 50

        const val ROW_A_ID = 0x7f210101
        const val ROW_B_ID = 0x7f210102
        const val CONTAINER_A_ID = 0x7f210103
        const val CONTAINER_B_ID = 0x7f210104
        const val ICONS_ID = 0x7f210105
        const val BATTERY_ID = 0x7f210106
        const val WIFI_ID = 0x7f210107
        const val MOBILE_ID = 0x7f210108

        val FOLDED_COUNT = Regex(""" ×(\d+) first=""")
    }
}
