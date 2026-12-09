package io.github.kvmy666.duostatusbar.hook.locate

import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.ActiveRegistry
import io.github.kvmy666.duostatusbar.hook.BarOwner
import io.github.kvmy666.duostatusbar.hook.BarTint
import io.github.kvmy666.duostatusbar.hook.DuoFeature
import io.github.kvmy666.duostatusbar.hook.DuoIgnoredSlots
import io.github.kvmy666.duostatusbar.hook.DuoRenderer
import io.github.kvmy666.duostatusbar.hook.DuoRoots
import io.github.kvmy666.duostatusbar.hook.DuoRuntime
import io.github.kvmy666.duostatusbar.hook.DuoProbe
import io.github.kvmy666.duostatusbar.hook.FeatureSet
import io.github.kvmy666.duostatusbar.hook.ModuleSettings
import io.github.kvmy666.duostatusbar.hook.SharedHook
import io.github.kvmy666.duostatusbar.hook.diag.StageTrace
import io.github.kvmy666.duostatusbar.hook.diag.SurfaceFacts
import io.github.kvmy666.duostatusbar.hook.v3.BatteryMeterView
import io.github.kvmy666.duostatusbar.hook.v3.FixedResourcesContext
import io.github.kvmy666.duostatusbar.hook.v3.HostGateRuntime
import io.github.kvmy666.duostatusbar.hook.v3.IosV3IgnoredSlots
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Surface
import io.github.kvmy666.duostatusbar.hook.v3.NamedResources
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.IdentityHashMap
import kotlin.math.abs

/**
 * R42-HOTFIX size feedback replay: the pinned size base must not be re-measured from our own gated
 * host.
 *
 * Each `replay/field-u1210` fixture is the sanitized view tree of one u1210 report
 * (`# battery`/`# row`/`# ink`/`# expected_base`). The test rebuilds the tree exactly as the u1209
 * replay does, starts the **production** [DuoRuntime] against it, then runs 100 layout passes. Each
 * pass mimics the gate: the adopted stock battery is laid out at the registered seat size, the
 * coalesced layout recheck runs, an attach pass runs every 10th pass, and every
 * `settings_sequence` value is applied. After every pass it asserts the base stays pinned and the
 * side/height are exactly `HostSize` of that base, so a release-pulling re-base (the old
 * `recheckSizeFromLayout` feedback) fails immediately.
 *
 * Recognized false positives (100722 19->17, 032615 20->18, 125700 14->15) are the correct stock
 * glyph size, not a loop: they are deliberately not part of this pack.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class U1210SizeLoopReplayTest {

    private val appContext: Context get() = ApplicationProvider.getApplicationContext()
    private val violations = mutableListOf<String>()

    @Before
    fun setUp() {
        HostGateRuntime.resetForTest()
        IosV3IgnoredSlots.resetReflectionCacheForTest()
        DuoIgnoredSlots.resetReflectionCacheForTest()
        DuoProbe.resetForTest()
        BarTint.reset()
        SurfaceFacts.resetForTest()
        StageTrace.resetForTest()
    }

    @After
    fun tearDown() {
        HostGateRuntime.resetForTest()
        IosV3IgnoredSlots.resetReflectionCacheForTest()
        DuoIgnoredSlots.resetReflectionCacheForTest()
        DuoProbe.resetForTest()
        BarTint.reset()
        SurfaceFacts.resetForTest()
        StageTrace.resetForTest()
    }

    @Test
    fun `the pinned size base never follows the gated host`() {
        val texts = fixtureTexts()
        if (texts.isEmpty()) fail("no field-u1210 replay fixtures found")

        // Parse every fixture first: this registers all synthetic ids before NamedResources is built.
        val fixtures = texts.map { (name, text) -> parseFixture(name, text) }
        val context = FixedResourcesContext(
            appContext,
            NamedResources(appContext.resources, FixtureIds.snapshot())
        )

        for (fixture in fixtures) {
            val built = buildTree(fixture, context)
            val batteryView = fixture.battery?.let { spec ->
                val node = findNode(fixture.root) { matches(it, spec) }
                node?.let { built.viewByNode[it] }
            }
            if (batteryView == null) {
                violations += "${fixture.name}: # battery header does not match a fixture node"
                continue
            }
            // The fixture's first correct base is the header ink width, and the locator must see it.
            val located = HostLocator.locate(HostSurface.HOME, built.root)
            if (located == null) {
                violations += "${fixture.name}: locate returned no host"
                continue
            }
            if (located.ink.widthPx != fixture.expectedBase) {
                violations += "${fixture.name}: locator ink=${located.ink.widthPx} " +
                    "expected_base=${fixture.expectedBase}"
            }
            runLoop(fixture.name, context, built.root, batteryView, fixture)
        }

        runOwnerSynthetic(context)

        if (violations.isNotEmpty()) {
            val shown = violations.take(60).joinToString("\n  - ", prefix = "\n  - ")
            val more = if (violations.size > 60) "\n  ... ${violations.size - 60} more" else ""
            fail("${violations.size} u1210 size replay violation(s):$shown$more")
        }
    }

    // ---------------------------------------------------------------------------------------------
    // The 100-pass loop
    // ---------------------------------------------------------------------------------------------

    private fun runLoop(
        label: String,
        context: Context,
        root: View,
        host: View,
        fixture: Fixture
    ) {
        val registry = ActiveRegistry()
        var current = settings(
            fixture.sizePercent,
            fixture.designStyle,
            fixture.offsetX
        )
        val duo = DuoRuntime(
            context = context,
            classLoader = context.classLoader,
            registry = registry,
            roots = DuoRoots(home = { root }, bar = { root }),
            settingsProvider = { current },
            featuresProvider = { features() },
            surfaces = setOf(IosV3Surface.HOME),
            installHooks = false,
            startMonitor = false
        )
        try {
            duo.start()
            if (!duo.gateForTest().isHost(host)) {
                violations += "$label: the stock battery was not adopted"
                return
            }
            assertPinned(label, fixture.expectedBase, fixture.expectedCap, duo, host, fixture.sizePercent)

            val sequence = fixture.settingsSequence
            for (pass in 1..PASSES) {
                val percent = sequence[(pass - 1) % sequence.size]
                current = current.copy(sizePercent = percent)
                duo.onSettingsChanged(current)
                simulateGateLayout(duo, host)
                duo.requestSizeRecheckForTest()
                shadowOf(Looper.getMainLooper()).idle()
                if (pass % 10 == 0) duo.attachNowForTest()
                assertPinned(label, fixture.expectedBase, fixture.expectedCap, duo, host, percent)
            }

            // The report's 50 -> 200 -> 100 round trip: 100 % must land exactly on the 100 % size.
            for (percent in listOf(50, 200, 100)) {
                current = current.copy(sizePercent = percent)
                duo.onSettingsChanged(current)
                simulateGateLayout(duo, host)
                duo.requestSizeRecheckForTest()
                shadowOf(Looper.getMainLooper()).idle()
                duo.attachNowForTest()
                assertPinned(label, fixture.expectedBase, fixture.expectedCap, duo, host, percent)
            }
            val expected100 = HostSize.sidePx(
                fixture.expectedBase, 100, DuoPrefs.DESIGN_OLD, fixture.expectedCap
            )
            val spec = duo.gateForTest().spec(host)
            if (spec == null || spec.width != expected100) {
                violations += "$label: 100 % side=${spec?.width} expected exactly $expected100"
            }
        } finally {
            duo.stop()
        }
    }

    /** Lays the host out at the size the gate would give it, preserving the row-end anchor. */
    private fun simulateGateLayout(duo: DuoRuntime, host: View) {
        val edges = duo.gateForTest()
            .rewriteLayout(host, host.left, host.top, host.right, host.bottom)
            ?: return
        host.layout(edges[0], edges[1], edges[2], edges[3])
    }

    private fun assertPinned(
        label: String,
        expectedBase: Int,
        expectedCap: Int,
        duo: DuoRuntime,
        host: View,
        percent: Int
    ) {
        if (duo.sizeBaseForTest() != expectedBase) {
            violations += "$label @$percent%: base drifted to ${duo.sizeBaseForTest()} " +
                "expected $expectedBase"
        }
        if (duo.sizeCapForTest() != expectedCap) {
            violations += "$label @$percent%: cap=${duo.sizeCapForTest()} expected $expectedCap"
        }
        if (duo.sizeOwnerViewForTest() !== host) {
            violations += "$label @$percent%: size owner is not the adopted stock battery"
        }
        val expectedSide = HostSize.sidePx(expectedBase, percent, DuoPrefs.DESIGN_OLD, expectedCap)
        val spec = duo.gateForTest().spec(host)
        if (spec == null) {
            violations += "$label @$percent%: no registered host spec"
            return
        }
        if (abs(spec.width - expectedSide) > 1) {
            violations += "$label @$percent%: side=${spec.width} expected≈$expectedSide"
        }
        val expectedHeight = HostSize.heightPx(expectedSide)
        if (abs(spec.height - expectedHeight) > 1) {
            violations += "$label @$percent%: height=${spec.height} expected≈$expectedHeight"
        }
        val edges = duo.duoPlacementForTest().edges(
            host, host.left, host.top, host.right, host.bottom, spec.width, spec.height
        )
        if (edges[2] - edges[0] != spec.width || edges[3] - edges[1] != spec.height) {
            violations += "$label @$percent%: seat ${edges[2] - edges[0]}x${edges[3] - edges[1]} " +
                "!= ${spec.width}x${spec.height}"
        }
    }

    /** The owner fixture: 86x63 ink, 135 % OLD -> base 86, the frozen 107x121 seat. */
    private fun runOwnerSynthetic(context: Context) {
        val window = FrameLayout(context)
        val row = FrameLayout(context)
        val battery = BatteryMeterView(context)
        row.addView(battery)
        window.addView(row)
        window.layout(0, 0, 1272, 141)
        row.layout(0, 0, 195, 63)
        battery.layout(109, 0, 195, 63)

        runLoop(
            "owner-synthetic",
            context,
            window,
            battery,
            Fixture(
                name = "owner-synthetic",
                source = "synthetic",
                surface = "home",
                window = Bounds(0, 0, 1272, 141),
                sizePercent = 135,
                designStyle = DuoPrefs.DESIGN_OLD,
                offsetX = 0,
                settingsSequence = listOf(135),
                expectedBase = 86,
                expectedCap = 141,
                battery = null,
                row = null,
                inkHeader = InkHeader(86, 63, "synthetic"),
                root = TreeNode(0, "FrameLayout", "-", Bounds(0, 0, 1272, 141), 0, 1f)
            )
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Settings
    // ---------------------------------------------------------------------------------------------

    private fun settings(sizePercent: Int, designStyle: String, offsetX: Int): ModuleSettings =
        ModuleSettings.DEFAULT.copy(
            enabled = true,
            sizePercent = sizePercent,
            designStyle = designStyle,
            offsetX = offsetX,
            lockRing = false,
            splitIndicators = false,
            indicatorsOffsetX = 0,
            hiddenStockIcons = "",
            hideOtherIcons = false
        )

    private fun features(): FeatureSet = FeatureSet(
        BarOwner.DUO,
        DuoRenderer.CANVAS,
        setOf(DuoFeature.RING),
        SharedHook.entries.toSet()
    )

    // ---------------------------------------------------------------------------------------------
    // Fixture loading and parsing
    // ---------------------------------------------------------------------------------------------

    private fun fixtureTexts(): List<Pair<String, String>> {
        val url = U1210SizeLoopReplayTest::class.java.classLoader
            ?.getResource("replay/field-u1210")
            ?: error("missing classpath fixture directory replay/field-u1210")
        check(url.protocol == "file") { "replay/field-u1210 is not a filesystem directory: $url" }
        val dir = File(url.toURI())
        val index = File(dir, "index.tsv")
        val names = if (index.isFile) {
            index.readLines()
                .filter { it.isNotBlank() && !it.startsWith("#") }
                .map { it.substringBefore('\t').trim() }
                .filter { it.isNotEmpty() }
        } else {
            dir.listFiles { file -> file.isFile && file.name.endsWith(".txt") }
                .orEmpty()
                .map { it.name }
                .sorted()
        }
        return names.map { it to File(dir, it).readText() }
    }

    private fun parseFixture(name: String, text: String): Fixture {
        var source = "-"
        var surface = "-"
        var window: Bounds? = null
        var battery: Spec? = null
        var row: Spec? = null
        var sizePercent = 100
        var designStyle = DuoPrefs.DESIGN_OLD
        var offsetX = 0
        var sequence = emptyList<Int>()
        var expectedBase = 0
        var expectedCap = 0
        var inkHeader: InkHeader? = null
        val nodes = mutableListOf<TreeNode>()

        for (line in text.lineSequence()) {
            if (line.isBlank()) continue
            if (line.startsWith("#")) {
                val key = line.removePrefix("#").substringBefore(":").trim()
                val value = line.substringAfter(":", "").trim()
                when (key) {
                    "source" -> source = value
                    "surface" -> surface = value
                    "window" -> window = parseBounds(value)
                    "battery" -> battery = parseSpec(value)
                    "row" -> row = parseSpec(value)
                    "settings" -> {
                        Regex("""\bsize=(\d+)""").find(value)?.groupValues?.get(1)
                            ?.toIntOrNull()?.let { sizePercent = it }
                        Regex("""\bdesign=(\S+)""").find(value)?.groupValues?.get(1)
                            ?.takeIf { it.isNotEmpty() }?.let { designStyle = it }
                        Regex("""\boffset=(-?\d+)""").find(value)?.groupValues?.get(1)
                            ?.toIntOrNull()?.let { offsetX = it }
                    }
                    "settings_sequence" -> sequence = value.split(',')
                        .mapNotNull { it.trim().toIntOrNull() }
                    "expected_base" -> expectedBase = value.toIntOrNull() ?: 0
                    "expected_cap" -> expectedCap = value.toIntOrNull() ?: 0
                    "ink" -> inkHeader = parseInk(value)
                }
                continue
            }
            val parts = line.split('|')
            check(parts.size == 6) { "$name node has ${parts.size} fields: $line" }
            val id = parts[2]
            if (id != "-") FixtureIds.id(id)
            nodes += TreeNode(
                depth = parts[0].toInt(),
                className = parts[1],
                id = id,
                bounds = parseBounds(parts[3]),
                visibility = parts[4].toInt(),
                alpha = parts[5].toFloatOrNull() ?: 1f
            )
        }
        check(nodes.isNotEmpty()) { "$name has no nodes" }
        check(expectedBase > 0) { "$name missing # expected_base" }
        check(expectedCap > 0) { "$name missing # expected_cap" }
        if (sequence.isEmpty()) sequence = listOf(sizePercent)
        buildNodeTree(nodes)
        return Fixture(
            name = name,
            source = source,
            surface = surface,
            window = checkNotNull(window) { "$name missing # window" },
            sizePercent = sizePercent,
            designStyle = designStyle,
            offsetX = offsetX,
            settingsSequence = sequence,
            expectedBase = expectedBase,
            expectedCap = expectedCap,
            battery = battery,
            row = row,
            inkHeader = inkHeader,
            root = nodes.first()
        )
    }

    private fun parseInk(value: String): InkHeader? {
        if (value == "-" || value.isBlank()) return null
        val match = checkNotNull(INK.matchEntire(value)) { "bad ink header: $value" }
        return InkHeader(
            width = match.groupValues[1].toInt(),
            height = match.groupValues[2].toInt(),
            label = match.groupValues[3].ifBlank { "-" }
        )
    }

    private fun parseSpec(value: String): Spec? {
        if (value == "-" || value.isBlank()) return null
        val match = checkNotNull(SPEC.matchEntire(value)) { "bad spec: $value" }
        return Spec(
            className = match.groupValues[1],
            id = match.groupValues[2],
            width = match.groupValues[3].toInt(),
            height = match.groupValues[4].toInt(),
            visibility = match.groupValues[5].toInt(),
            x = match.groupValues[6].toIntOrNull(),
            y = match.groupValues[7].toIntOrNull()
        )
    }

    private fun buildNodeTree(nodes: List<TreeNode>) {
        val stack = mutableListOf<TreeNode>()
        for (node in nodes) {
            while (stack.isNotEmpty() && stack.last().depth >= node.depth) {
                stack.removeAt(stack.lastIndex)
            }
            stack.lastOrNull()?.let { parent ->
                node.parent = parent
                parent.children += node
            }
            stack += node
        }
    }

    private fun parseBounds(value: String): Bounds {
        val match = checkNotNull(BOUNDS.matchEntire(value)) { "bad bounds: $value" }
        return Bounds(
            left = match.groupValues[1].toInt(),
            top = match.groupValues[2].toInt(),
            right = match.groupValues[3].toInt(),
            bottom = match.groupValues[4].toInt()
        )
    }

    // ---------------------------------------------------------------------------------------------
    // View tree construction (same replay as U1209LocatorReplayTest)
    // ---------------------------------------------------------------------------------------------

    private fun buildTree(fixture: Fixture, context: Context): Built {
        val viewByNode = IdentityHashMap<TreeNode, View>()
        val root = createView(fixture.root, context, viewByNode)
        layoutNode(fixture.root, root, parentLeft = 0, parentTop = 0)
        return Built(root, viewByNode)
    }

    private fun createView(node: TreeNode, context: Context, out: IdentityHashMap<TreeNode, View>): View {
        val view = newView(node, context)
        out[node] = view
        val id = FixtureIds.existingId(node.id)
        if (id != View.NO_ID) view.id = id
        view.visibility = when (node.visibility) {
            0 -> View.VISIBLE
            4 -> View.INVISIBLE
            8 -> View.GONE
            else -> View.VISIBLE
        }
        view.alpha = node.alpha
        if (view is ViewGroup) {
            for (child in node.children) view.addView(createView(child, context, out))
        }
        return view
    }

    private fun newView(node: TreeNode, context: Context): View {
        val name = simpleName(node.className)
        return when {
            name.contains("Battery") && name.contains("Container") -> StandBatteryContainer(context)
            name.contains("Battery") -> StandBatteryMeterView(context)
            name.endsWith("AndroidComposeView") -> StandAndroidComposeView(context)
            name.endsWith("ComposeView") -> StandComposeView(context)
            name.contains("StatusIconContainer") ||
                name.contains("IconContainer") ||
                name.contains("SignalCluster") -> StandStatusIconContainer(context)
            isGroup(node, name) -> StandFrame(context)
            name.contains("ImageView") || name.endsWith("IconView") -> StandImageView(context)
            name.contains("TextView") || name.contains("Button") -> StandTextView(context)
            else -> StandView(context)
        }
    }

    private fun isGroup(node: TreeNode, name: String): Boolean =
        node.children.isNotEmpty() ||
            name.endsWith("Layout") ||
            name.endsWith("ViewGroup") ||
            name.contains("Container")

    /** Node bounds are window-absolute; a view's box is parent-relative, so subtract the origin. */
    private fun layoutNode(node: TreeNode, view: View, parentLeft: Int, parentTop: Int) {
        val left = node.bounds.left - parentLeft
        val top = node.bounds.top - parentTop
        val width = node.bounds.width
        val height = node.bounds.height
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        view.layout(left, top, left + width, top + height)
        if (view is ViewGroup) {
            for (index in node.children.indices) {
                val childNode = node.children[index]
                val childView = view.getChildAt(index) ?: continue
                layoutNode(childNode, childView, node.bounds.left, node.bounds.top)
            }
        }
    }

    private fun findNode(root: TreeNode, predicate: (TreeNode) -> Boolean): TreeNode? {
        if (predicate(root)) return root
        for (child in root.children) findNode(child, predicate)?.let { return it }
        return null
    }

    private fun matches(node: TreeNode, spec: Spec): Boolean =
        simpleName(node.className) == simpleName(spec.className) &&
            node.id == spec.id &&
            node.bounds.width == spec.width &&
            node.bounds.height == spec.height &&
            (spec.x == null || node.bounds.left == spec.x) &&
            (spec.y == null || node.bounds.top == spec.y)

    // ---------------------------------------------------------------------------------------------
    // Data model and stand-in views
    // ---------------------------------------------------------------------------------------------

    private data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
    }

    private data class Spec(
        val className: String,
        val id: String,
        val width: Int,
        val height: Int,
        val visibility: Int,
        val x: Int?,
        val y: Int?
    )

    private data class InkHeader(val width: Int, val height: Int, val label: String)

    private class TreeNode(
        val depth: Int,
        val className: String,
        val id: String,
        val bounds: Bounds,
        val visibility: Int,
        val alpha: Float
    ) {
        val children = mutableListOf<TreeNode>()
        var parent: TreeNode? = null
    }

    private class Fixture(
        val name: String,
        val source: String,
        val surface: String,
        val window: Bounds,
        val sizePercent: Int,
        val designStyle: String,
        val offsetX: Int,
        val settingsSequence: List<Int>,
        val expectedBase: Int,
        val expectedCap: Int,
        val battery: Spec?,
        val row: Spec?,
        val inkHeader: InkHeader?,
        val root: TreeNode
    )

    private class Built(val root: View, val viewByNode: IdentityHashMap<TreeNode, View>)

    private object FixtureIds {
        private val ids = LinkedHashMap<String, Int>()
        private var next = 0x7f230001

        fun id(name: String): Int {
            if (name == "-" || name.isBlank()) return View.NO_ID
            ids[name]?.let { return it }
            val id = next++
            ids[name] = id
            return id
        }

        fun existingId(name: String): Int {
            if (name == "-" || name.isBlank()) return View.NO_ID
            return ids[name] ?: View.NO_ID
        }

        fun snapshot(): Map<Int, String> = ids.entries.associate { it.value to it.key }
    }

    private open class StandGroup(context: Context) : FrameLayout(context) {
        override fun isAttachedToWindow(): Boolean = true
    }

    private class StandFrame(context: Context) : StandGroup(context)
    private class StandBatteryContainer(context: Context) : StandGroup(context)
    private class StandBatteryMeterView(context: Context) : StandGroup(context)
    private class StandStatusIconContainer(context: Context) : StandGroup(context)
    private class StandComposeView(context: Context) : StandGroup(context)
    private class StandAndroidComposeView(context: Context) : StandGroup(context)

    private class StandImageView(context: Context) : ImageView(context) {
        override fun isAttachedToWindow(): Boolean = true
    }

    private class StandTextView(context: Context) : TextView(context) {
        override fun isAttachedToWindow(): Boolean = true
    }

    private class StandView(context: Context) : View(context) {
        override fun isAttachedToWindow(): Boolean = true
    }

    private companion object {
        const val PASSES = 100

        val BOUNDS = Regex("""^(-?\d+),(-?\d+)-(-?\d+),(-?\d+)$""")
        val SPEC = Regex(
            """^(\S+)#(\S+) (\d+)x(\d+) vis=(-?\d+)(?: @(-?\d+),(-?\d+))?$"""
        )
        val INK = Regex("""^(\d+)x(\d+)(?: \((.*)\))?$""")

        fun simpleName(className: String): String =
            className.substringAfterLast('.').substringBefore('$')
    }
}
