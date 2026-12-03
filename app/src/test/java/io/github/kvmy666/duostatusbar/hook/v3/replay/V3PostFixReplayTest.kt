package io.github.kvmy666.duostatusbar.hook.v3.replay

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.ProcessIdentity
import io.github.kvmy666.duostatusbar.hook.ActiveRegistry
import io.github.kvmy666.duostatusbar.hook.BarOwner
import io.github.kvmy666.duostatusbar.hook.Mode
import io.github.kvmy666.duostatusbar.hook.ModeFactory
import io.github.kvmy666.duostatusbar.hook.ModeKeyController
import io.github.kvmy666.duostatusbar.hook.ModeRuntime
import io.github.kvmy666.duostatusbar.hook.ModuleSettings
import io.github.kvmy666.duostatusbar.hook.compactSharedShadeFlag
import io.github.kvmy666.duostatusbar.hook.hookStatusText
import io.github.kvmy666.duostatusbar.hook.v3.FixedResourcesContext
import io.github.kvmy666.duostatusbar.hook.v3.IosV3DrawGate
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Engine
import io.github.kvmy666.duostatusbar.hook.v3.IosV3HeaderLocator
import io.github.kvmy666.duostatusbar.hook.v3.IosV3MeasureGate
import io.github.kvmy666.duostatusbar.hook.v3.IosV3QuickQsLocator
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Runtime
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Status
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Surface
import io.github.kvmy666.duostatusbar.hook.v3.NamedResources
import io.github.kvmy666.duostatusbar.settings.IosV3SharedShade
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.IdentityHashMap

/**
 * R31 merge Gate 1: replay the merged lane-A v3 runtime over lane B's real view-tree fixtures.
 *
 * Lane B's [replay/v3] extracts are sanitized dumps. They still contain the old build-121
 * `IosBlockView` nodes, so every block and its subtree is stripped before the runtime sees the tree.
 * The remaining nodes keep their captured class shape, id, visibility, alpha and measured width/height.
 *
 * The dumps were captured with the old module active, so the stock Wi-Fi/mobile icons are already
 * hidden and may be GONE/0x0. A view dump cannot carry the rasterised ink the production size resolver
 * measures, so the replay supplies the measured stock-ink pixel height as an explicit test input
 * ([REPLAY_STOCK_INK_PX]) through the runtime's `stockHeightProvider` seam. No view node is added or
 * resized; visibility is restored only on the surface root -> battery path, to model a shown surface.
 *
 * The test writes `build/reports/r31/postfix-replay.tsv` and prints the same counts the run log
 * needs. Hard failures are accumulated so the whole matrix is written before the test fails.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class V3PostFixReplayTest {

    private val appContext: Context get() = ApplicationProvider.getApplicationContext()

    private var fixtures: List<Fixture> = emptyList()
    private val violations = mutableListOf<String>()

    @After
    fun tearDown() {
        IosV3Status.reset()
        IosV3Status.beta = false
        IosV3Status.publish(emptyMap())
        ModeKeyController.resetForTest()
        ProcessIdentity.resetForTest()
        // R31b fix 2: the hold now registers identities with the measure gate as well as the draw
        // gate. Clear both between fixtures/tests so no captured view can stay gated.
        IosV3DrawGate.clear()
        IosV3MeasureGate.clear()
    }

    // ---------------------------------------------------------------------------------------------
    // Public test
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `post-fix v3 replay over committed and full-corpus fixtures`() {
        ProcessIdentity.forceForTest("com.android.systemui", 4321)
        val texts = fixtureTexts()
        assertTrue("no replay fixtures found", texts.isNotEmpty())

        // Parse first: this registers every synthetic resource id before NamedResources is built.
        fixtures = texts.map { (name, text) -> parseFixture(name, text) }
        val context = FixedResourcesContext(
            appContext,
            NamedResources(appContext.resources, FixtureIds.snapshot())
        )

        enterIosKey()

        val settings = ModuleSettings.DEFAULT.copy(iosMode = true, iosV3Beta = true)
        val rows = mutableListOf<Cell>()

        for (fixture in fixtures) {
            val built = buildTree(fixture, context)
            val window = built.root
            val present = fixture.surfaces.map { it.name }.toSet()

            val homeRoot = if ("home" in present) {
                findFirstById(window, FixtureIds.existingId("status_bar")) as? ViewGroup
            } else {
                null
            }
            val keyguardRoot = if ("keyguard" in present) {
                (
                    findFirstById(window, FixtureIds.existingId("keyguard_header"))
                        ?: findFirstById(window, FixtureIds.existingId("status_icon_area"))
                    ) as? ViewGroup
            } else {
                null
            }
            // A missing id must be 0, not NO_ID: the locator treats 0 as "use the id name" while
            // NO_ID would match every id-less view in the dump.
            val quickQsId = FixtureIds.existingId("quick_qs_status_icons")
                .let { if (it == View.NO_ID) 0 else it }
            val qsRoot = if ("shade+qs" in present) {
                IosV3QuickQsLocator.find(window, quickQsId)
            } else {
                null
            }
            val shadeRoot = if ("shade+qs" in present) {
                IosV3HeaderLocator.shadeRoot(
                    preferred = qsRoot?.parent as? ViewGroup,
                    window = window,
                    excludeKeyguard = keyguardRoot,
                    quickQsId = quickQsId
                )
            } else {
                null
            }

            val roots = linkedMapOf<IosV3Surface, ViewGroup?>(
                IosV3Surface.HOME to homeRoot,
                IosV3Surface.KEYGUARD to keyguardRoot,
                IosV3Surface.QS to qsRoot,
                IosV3Surface.SHADE to shadeRoot
            )

            // The dump was captured with the old module active: the surface root and the stock
            // battery path can still be INVISIBLE/GONE. Replay the surface as shown by restoring only
            // the visibility on root -> fixture battery_id; every other captured vis/alpha is kept.
            for (surface in fixture.surfaces) restoreBatteryPath(surface, roots)

            val registry = ActiveRegistry()
            val runtime = IosV3Runtime(
                context = appContext,
                registry = registry,
                classLoader = appContext.classLoader,
                systemUiPackage = "com.android.systemui",
                family = { familyForFixture(fixture.name) },
                rootFor = { surface -> roots[surface] },
                settings = { settings },
                beta = { true },
                clockId = 0,
                // The only test input standing in for the dump's missing raster ink.
                stockHeightProvider = { REPLAY_STOCK_INK_PX }
            )

            try {
                runtime.start()
                // A second pass settles cached roots/idempotent attach, as the pull hook does.
                runtime.attachPass()
                if (fixture.name == "v3c-shade.txt") {
                    // R31c item 3 (corrected): the v3c extract is the QS-open shape (simple header
                    // INVISIBLE, its quick QS alpha 0), matching phone-r31b/open2-dump.txt:10486,10504.
                    // The shade surface is stock and only QS attaches, so the app's shade tab stays
                    // enabled (`v3SharedShadeQs=false`) instead of being locked as shared.
                    assertFalse(
                        "the OOS v3c fixture is not a shared shade/QS row",
                        IosV3Status.sharedShadeQs
                    )
                    val status = hookStatusText(
                        owner = BarOwner.IOS.tag,
                        stage = 2,
                        renderer = "none",
                        attached = false,
                        settings = null,
                        riveAttempts = 0,
                        v3SharedShadeQs = compactSharedShadeFlag()
                    )
                    assertEquals(false, compactSharedShadeFlag())
                    assertFalse(
                        "the app parser must keep the shade tab enabled from: $status",
                        IosV3SharedShade.parse(status)
                    )
                    println("R31-OOS-V3C-SHADE-ENABLED status=$status")
                }
                if (fixture.name.startsWith("oox-")) {
                    // R31c item 3: the shade and QS rows are different instances on OOS16, so the
                    // runtime identity comparison must not report one shared header.
                    assertFalse(
                        "${fixture.name} must not report a shared shade/QS row",
                        IosV3Status.sharedShadeQs
                    )
                }
                for (surface in fixture.surfaces) {
                    val cell = readCell(fixture, surface, roots, runtime)
                    rows += cell
                    checkHardRules(cell)
                }
            } catch (t: Throwable) {
                violations += "${fixture.name}: replay threw ${t.javaClass.simpleName}: ${t.message}"
            } finally {
                runCatching { runtime.stop() }
            }
        }

        val report = writeMatrix(rows)
        val expected1 = rows.count { it.expectedBlocks == 1 }
        val attached1 = rows.count { it.expectedBlocks == 1 && it.blocks == 1 }
        val zeroBlock = rows.count { it.blocks == 0 }
        println(
            "R31 post-fix replay: fixtures=${fixtures.size} cells=${rows.size} " +
                "expected1=$expected1 attached1=$attached1 zeroBlock=$zeroBlock " +
                "violations=${violations.size} tsv=${report.absolutePath} lines=${rows.size + 1}"
        )
        println("R31 post-fix replay: sizeSeam=$REPLAY_STOCK_INK_PX")

        if (violations.isNotEmpty()) {
            val shown = violations.take(60).joinToString("\n  - ", prefix = "\n  - ")
            val more = if (violations.size > 60) "\n  ... ${violations.size - 60} more" else ""
            fail("${violations.size} post-fix replay violation(s):$shown$more")
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Cell reading and hard rules
    // ---------------------------------------------------------------------------------------------

    private fun readCell(
        fixture: Fixture,
        surface: SurfaceHeader,
        roots: Map<IosV3Surface, ViewGroup?>,
        runtime: IosV3Runtime
    ): Cell {
        val key = surface.name
        val attachedEngines = mutableListOf<IosV3Engine>()
        val blocks: Int
        val reason: String
        val attachedSurface: String

        when (key) {
            "home" -> {
                blocks = blocksUnder(roots[IosV3Surface.HOME])
                val engine = runtime.engineForTest(IosV3Surface.HOME)
                if (engine?.snapshot()?.attached == true) attachedEngines += engine
                reason = engine?.snapshot()?.reason ?: "no_engine"
                attachedSurface = if (attachedEngines.isNotEmpty()) "home" else "-"
            }
            "keyguard" -> {
                blocks = blocksUnder(roots[IosV3Surface.KEYGUARD])
                val engine = runtime.engineForTest(IosV3Surface.KEYGUARD)
                if (engine?.snapshot()?.attached == true) attachedEngines += engine
                reason = engine?.snapshot()?.reason ?: "no_engine"
                attachedSurface = if (attachedEngines.isNotEmpty()) "keyguard" else "-"
            }
            "shade+qs" -> {
                val qs = runtime.engineForTest(IosV3Surface.QS)
                val shade = runtime.engineForTest(IosV3Surface.SHADE)
                if (qs?.snapshot()?.attached == true) attachedEngines += qs
                if (shade?.snapshot()?.attached == true) attachedEngines += shade
                blocks = distinctBlockCount(
                    listOfNotNull(roots[IosV3Surface.QS], roots[IosV3Surface.SHADE]),
                    // A shade locator may return a panel that also contains the keyguard row; that
                    // block belongs to the keyguard cell and must not be counted twice here.
                    exclude = listOfNotNull(
                        roots[IosV3Surface.KEYGUARD],
                        roots[IosV3Surface.HOME]
                    )
                )
                attachedSurface = attachedEngines.firstOrNull()
                    ?.snapshot()?.surface?.name?.lowercase() ?: "-"
                reason = when {
                    attachedEngines.isNotEmpty() -> attachedEngines.first().snapshot().reason
                    roots[IosV3Surface.QS] != null -> qs?.snapshot()?.reason ?: "no_engine"
                    else -> shade?.snapshot()?.reason ?: "no_engine"
                }
            }
            else -> {
                blocks = 0
                reason = "unknown_surface"
                attachedSurface = "-"
            }
        }

        val batteryVisible = attachedEngines.sumOf { engine ->
            visibleDescendants(runCatching { engine.attachedBatteryView() }.getOrNull())
        }

        return Cell(
            fixture = fixture.name,
            surface = key,
            expectedBlocks = surface.expectedBlocks,
            blocks = blocks,
            attachedSurface = attachedSurface,
            reason = reason,
            batteryVisibleDescendants = batteryVisible,
            collapsedShade = fixture.collapsedShade
        )
    }

    private fun checkHardRules(cell: Cell) {
        violations += hardRuleMessages(cell)
    }

    /** Every hard rule for one cell; used both to accumulate failures and to mark the TSV status. */
    private fun hardRuleMessages(cell: Cell): List<String> {
        val out = mutableListOf<String>()
        val where = "${cell.fixture}/${cell.surface}"
        val family = familyOf(cell.fixture)
        // R31c item 3: the corrected oox-shade-open tree has two genuinely different rows (the shown
        // simple-QS shade copy and the QS row), so the cell legitimately carries one block per row.
        // R31e: the measured collapsed shade shape (`phone-r31d/dump.txt:11432-11561`) has the same
        // two distinct rows even while the simple header is INVISIBLE, so it also carries two.
        val twoDistinctRows = cell.surface == "shade+qs" &&
            (family == "oox" || cell.collapsedShade)
        if (cell.blocks > 1 && !twoDistinctRows) {
            out += "$where: blocks=${cell.blocks} (>1)"
        }
        if (cell.expectedBlocks == 0 && cell.blocks != 0) {
            out += "$where: expected_blocks=0 but blocks=${cell.blocks}"
        }
        if (cell.blocks == 1 && cell.batteryVisibleDescendants != 0) {
            out += "$where: 1 block but batteryVisibleDescendants=" +
                "${cell.batteryVisibleDescendants} (hold not proven)"
        }

        if (family == "oox") {
            when (cell.fixture) {
                "oox-shade-open.txt" -> if (cell.surface == "shade+qs") {
                    // Shade open: the shown simple copy owns one block and the QS row may be
                    // birth-attached (alpha 0) with its own block; both batteries must be held.
                    if (cell.blocks != 2) {
                        out += "$where: oox shade open must have 2 rows (simple + QS), got " +
                            "${cell.blocks} (reason=${cell.reason})"
                    }
                    if (cell.batteryVisibleDescendants != 0) {
                        out += "$where: oox shade open battery descendants=" +
                            "${cell.batteryVisibleDescendants} (hold not proven)"
                    }
                }
                "oox-qs-open.txt" -> if (cell.surface == "shade+qs") {
                    // QS open: the simple header is INVISIBLE/alpha 0, so only QS attaches.
                    if (cell.blocks != 1) {
                        out += "$where: oox qs open must have 1 QS block, got ${cell.blocks} " +
                            "(reason=${cell.reason})"
                    }
                    if (cell.blocks == 1 && cell.attachedSurface != "qs") {
                        out += "$where: oox qs open block must attach qs, attached=" +
                            "${cell.attachedSurface} (reason=${cell.reason})"
                    }
                    if (cell.batteryVisibleDescendants != 0) {
                        out += "$where: oox qs open battery descendants=" +
                            "${cell.batteryVisibleDescendants} (hold not proven)"
                    }
                }
            }
        }
        if (family == "v3c") {
            when (cell.surface) {
                "keyguard" -> {
                    if (cell.blocks != 1) {
                        out += "$where: v3c keyguard must have exactly 1 block, got ${cell.blocks} " +
                            "(reason=${cell.reason})"
                    }
                    if (cell.batteryVisibleDescendants != 0) {
                        out += "$where: v3c keyguard visible battery descendants=" +
                            "${cell.batteryVisibleDescendants}"
                    }
                }
                "shade+qs" -> {
                    if (cell.blocks != 1) {
                        out += "$where: v3c shade+qs must have exactly 1 block, got ${cell.blocks} " +
                            "(reason=${cell.reason})"
                    }
                    if (cell.blocks == 1 && cell.attachedSurface != "qs") {
                        out += "$where: v3c shade+qs 1 block must attach qs " +
                            "(the shared row is driven by QS settings), attached=${cell.attachedSurface} " +
                            "(reason=${cell.reason})"
                    }
                }
                "home" -> {
                    if (cell.blocks != 1) {
                        out += "$where: v3c home must have exactly 1 block, got ${cell.blocks} " +
                            "(reason=${cell.reason})"
                    }
                    if (cell.batteryVisibleDescendants != 0) {
                        out += "$where: v3c home visible battery descendants=" +
                            "${cell.batteryVisibleDescendants}"
                    }
                }
            }
        }
        if (family == "v3b" && cell.expectedBlocks == 1) {
            if (cell.blocks != 1 || cell.attachedSurface == "-") {
                out += "$where: v3b expected 1 attached block, got blocks=${cell.blocks} " +
                    "attached=${cell.attachedSurface} (reason=${cell.reason})"
            }
        }
        return out
    }

    // ---------------------------------------------------------------------------------------------
    // Fixture loading and parsing
    // ---------------------------------------------------------------------------------------------

    private fun fixtureTexts(): List<Pair<String, String>> {
        val external = System.getenv("R31_REPLAY_FIXTURES")?.trim().orEmpty()
        if (external.isNotEmpty()) {
            val dir = File(external)
            check(dir.isDirectory) { "R31_REPLAY_FIXTURES is not a directory: $external" }
            return dir.listFiles { file -> file.isFile && file.name.endsWith(".txt") }
                .orEmpty()
                .sortedBy { it.name }
                .map { it.name to it.readText() }
        }
        val url = V3PostFixReplayTest::class.java.classLoader?.getResource("replay/v3")
            ?: error("missing classpath fixture directory replay/v3")
        check(url.protocol == "file") { "replay/v3 is not a filesystem directory: $url" }
        val dir = File(url.toURI())
        return dir.listFiles { file -> file.isFile && file.name.endsWith(".txt") }
            .orEmpty()
            .sortedBy { it.name }
            .map { it.name to it.readText() }
    }

    private fun parseFixture(name: String, text: String): Fixture {
        var source = ""
        var sourceId = ""
        var tree = -1
        var rootClass = ""
        var window: Bounds? = null
        val surfaces = mutableListOf<MutableSurface>()
        var current: MutableSurface? = null
        val nodes = mutableListOf<TreeNode>()

        for (line in text.lineSequence()) {
            if (line.isBlank()) continue
            if (line.startsWith("#")) {
                val key = line.removePrefix("#").substringBefore(":").trim()
                val value = line.substringAfter(":", "").trim()
                when (key) {
                    "source" -> source = value
                    "source-id" -> sourceId = value
                    "tree" -> tree = value.toIntOrNull() ?: -1
                    "root" -> rootClass = value
                    "window" -> window = parseBounds(value)
                    "surface" -> {
                        current?.let { surfaces += it }
                        current = MutableSurface(value)
                    }
                    "row_id" -> current?.rowId = value
                    "expected_blocks" -> current?.expectedBlocks = value.toIntOrNull() ?: 0
                    "battery_id" -> current?.batteryId = value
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
        current?.let { surfaces += it }
        check(nodes.isNotEmpty()) { "$name has no nodes" }
        buildTree(nodes)
        stripBlocks(nodes.first())
        return Fixture(
            name = name,
            source = source,
            sourceId = sourceId,
            tree = tree,
            rootClass = rootClass,
            window = checkNotNull(window) { "$name missing # window" },
            surfaces = surfaces.map { it.build() },
            root = nodes.first()
        )
    }

    private fun buildTree(nodes: List<TreeNode>) {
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

    private fun stripBlocks(node: TreeNode) {
        val kept = mutableListOf<TreeNode>()
        for (child in node.children) {
            if (isBlockClass(child.className)) continue
            stripBlocks(child)
            kept += child
        }
        node.children.clear()
        node.children += kept
    }

    private fun isBlockClass(className: String): Boolean =
        simpleName(className) == "IosBlockView" || className.endsWith(".IosBlockView")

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
    // View tree construction
    // ---------------------------------------------------------------------------------------------

    private class BuiltTree(val root: View)

    private fun buildTree(fixture: Fixture, context: Context): BuiltTree {
        val root = createView(fixture.root, context)
        layoutNode(fixture.root, root)
        return BuiltTree(root)
    }

    private fun createView(node: TreeNode, context: Context): View {
        val view = newView(node, context)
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
            for (child in node.children) view.addView(createView(child, context))
        }
        return view
    }

    private fun newView(node: TreeNode, context: Context): View {
        val name = simpleName(node.className)
        return when {
            name.contains("BatteryMeterView") ||
                name.contains("BatteryView") ||
                name.contains("BatteryIcon") -> BatteryMeterView(context)
            name.contains("KeyguardStatusBarView") -> KeyguardStatusBarView(context)
            name.contains("OplusQuickStatusBarHeader") -> OplusQuickStatusBarHeader(context)
            name.contains("OplusQSSimpleHeader") -> OplusQSSimpleHeader(context)
            name.contains("OplusQSRootView") -> OplusQSRootView(context)
            name.contains("StatusIconContainer") -> StatusIconContainer(context)
            name.endsWith("ComposeView") && !name.endsWith("AndroidComposeView") ->
                ComposeView(context)
            name.endsWith("AndroidComposeView") -> AndroidComposeView(context)
            name.contains("Fake") -> FakeStatusBarView(context)
            isGroup(node, name) -> FixtureFrame(context)
            isImageLeaf(name) -> FixtureImageView(context)
            else -> FixtureLeaf(context)
        }
    }

    private fun isGroup(node: TreeNode, name: String): Boolean =
        node.children.isNotEmpty() ||
            name.endsWith("Layout") ||
            name.endsWith("ViewGroup") ||
            name.contains("Container")

    private fun isImageLeaf(name: String): Boolean =
        name.contains("ImageView") || name.endsWith("IconView")

    /** Layouts the built views by walking the node tree in the same order `createView` added them. */
    private fun layoutNode(node: TreeNode, view: View) {
        val width = node.bounds.width
        val height = node.bounds.height
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, width, height)
        if (view is ViewGroup) {
            for (index in node.children.indices) {
                val childNode = node.children[index]
                val childView = view.getChildAt(index)
                if (childView != null) layoutNode(childNode, childView)
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Surface visibility
    // ---------------------------------------------------------------------------------------------

    /**
     * Restores the visibility of the root -> captured `battery_id` path. The old module's hold made
     * the battery wrapper INVISIBLE and left a child visible; the keyguard header itself is INVISIBLE
     * in the dump when that surface was not on screen. Replaying the surface "as shown" means exactly
     * this path is visible; no size, alpha or unrelated visibility is changed.
     */
    private fun restoreBatteryPath(
        surface: SurfaceHeader,
        roots: Map<IosV3Surface, ViewGroup?>
    ) {
        if (surface.batteryId == "-") return
        val id = FixtureIds.existingId(surface.batteryId)
        if (id == View.NO_ID) return
        val candidates = when (surface.name) {
            "home" -> listOfNotNull(roots[IosV3Surface.HOME])
            "keyguard" -> listOfNotNull(roots[IosV3Surface.KEYGUARD])
            "shade+qs" -> listOfNotNull(
                roots[IosV3Surface.QS],
                roots[IosV3Surface.SHADE]
            ).distinct()
            else -> emptyList()
        }
        for (root in candidates) {
            val battery = findFirstById(root, id) ?: continue
            var node: View? = battery
            while (node != null) {
                if (node.visibility != View.VISIBLE) node.visibility = View.VISIBLE
                if (node === root) break
                node = node.parent as? View
            }
            return
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Runtime helpers
    // ---------------------------------------------------------------------------------------------

    private fun enterIosKey() {
        ModeKeyController.resetForTest()
        ModeKeyController.register(Mode.IOS, ModeFactory {
            object : ModeRuntime {
                override val mode = Mode.IOS
                override fun start() = Unit
                override fun stop() = Unit
            }
        })
        assertTrue("the IOS key must build", ModeKeyController.enter(Mode.IOS).built)
    }

    private fun blocksUnder(root: View?): Int {
        if (root == null) return 0
        return distinctBlockCount(listOf(root))
    }

    private fun distinctBlockCount(roots: List<View>, exclude: List<View> = emptyList()): Int {
        val seen = java.util.Collections.newSetFromMap(IdentityHashMap<View, Boolean>())
        fun isUnderExcluded(view: View): Boolean {
            var node: View? = view
            while (node != null) {
                if (exclude.any { it === node }) return true
                node = node.parent as? View
            }
            return false
        }
        fun walk(view: View) {
            if (view is io.github.kvmy666.duostatusbar.hook.v3.IosBlockView &&
                !isUnderExcluded(view)
            ) {
                seen += view
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) walk(view.getChildAt(index))
            }
        }
        for (root in roots) walk(root)
        return seen.size
    }

    private fun visibleDescendants(view: View?): Int {
        if (view == null) return 0
        var count = 0
        fun walk(current: View) {
            if (current is ViewGroup) {
                for (index in 0 until current.childCount) {
                    val child = current.getChildAt(index)
                    if (child.visibility == View.VISIBLE &&
                        child.width > 0 && child.height > 0
                    ) {
                        count++
                    }
                    walk(child)
                }
            }
        }
        walk(view)
        return count
    }

    private fun findFirstById(root: View, id: Int): View? {
        if (id == View.NO_ID) return null
        if (root.id == id) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                findFirstById(root.getChildAt(index), id)?.let { return it }
            }
        }
        return null
    }

    // ---------------------------------------------------------------------------------------------
    // Report
    // ---------------------------------------------------------------------------------------------

    private fun writeMatrix(rows: List<Cell>): File {
        val file = File(projectRoot(), "build/reports/r31/postfix-replay.tsv")
        file.parentFile?.mkdirs()
        val lines = ArrayList<String>(rows.size + 1)
        lines += "fixture\tsurface\texpected_blocks\tblocks\tattached_surface\treason\t" +
            "battery_visible_descendants\tstatus"
        for (row in rows) {
            lines += listOf(
                row.fixture,
                row.surface,
                row.expectedBlocks.toString(),
                row.blocks.toString(),
                row.attachedSurface,
                row.reason.replace('\t', ' ').replace('\n', ' '),
                row.batteryVisibleDescendants.toString(),
                if (hardRuleMessages(row).isEmpty()) "PASS" else "FAIL"
            ).joinToString("\t")
        }
        file.writeText(lines.joinToString("\n", postfix = "\n"))
        return file
    }

    private fun projectRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return dir
            dir = dir.parentFile
        }
        error("project root (settings.gradle.kts) not found from ${System.getProperty("user.dir")}")
    }

    // ---------------------------------------------------------------------------------------------
    // Data model and stand-in views
    // ---------------------------------------------------------------------------------------------

    private data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
    }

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

    private data class SurfaceHeader(
        val name: String,
        val rowId: String,
        val expectedBlocks: Int,
        val batteryId: String
    )

    private class MutableSurface(private val name: String) {
        var rowId: String = "-"
        var expectedBlocks: Int = 0
        var batteryId: String = "-"

        fun build(): SurfaceHeader = SurfaceHeader(name, rowId, expectedBlocks, batteryId)
    }

    private class Fixture(
        val name: String,
        val source: String,
        val sourceId: String,
        val tree: Int,
        val rootClass: String,
        val window: Bounds,
        val surfaces: List<SurfaceHeader>,
        val root: TreeNode
    ) {
        /**
         * R31e: the measured collapsed shade shape (`phone-r31d/dump.txt:11432-11561`): a hidden
         * `simple_qs_footer` under `qs_frame`, its own laid-out `quick_qs_status_icons` row, and a
         * second QS row outside that copy. One shade block and one QS block are both correct here;
         * a duplicate on any other shape still fails the `blocks > 1` rule.
         */
        val collapsedShade: Boolean by lazy {
            val nodes = ArrayList<TreeNode>()
            fun walk(node: TreeNode) {
                nodes += node
                node.children.forEach(::walk)
            }
            walk(root)
            val simple = nodes.firstOrNull { it.id == "simple_qs_footer" } ?: return@lazy false
            val hidden = simple.visibility != View.VISIBLE || simple.alpha <= 0f
            val underFrame = generateSequence(simple) { it.parent }.any { it.id == "qs_frame" }
            val rows = nodes.filter { it.id == "quick_qs_status_icons" }
            val hiddenRow = rows.any { row ->
                generateSequence(row) { it.parent }.any { it === simple }
            }
            val otherRow = rows.any { row ->
                !generateSequence(row) { it.parent }.any { it === simple }
            }
            hidden && underFrame && hiddenRow && otherRow
        }
    }

    private data class Cell(
        val fixture: String,
        val surface: String,
        val expectedBlocks: Int,
        val blocks: Int,
        val attachedSurface: String,
        val reason: String,
        val batteryVisibleDescendants: Int,
        val collapsedShade: Boolean
    )

    private object FixtureIds {
        private val ids = LinkedHashMap<String, Int>()
        private var next = 0x7f200001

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

    /** A view tree whose stock nodes are all attached; the v3 locators ask this explicitly. */
    private open class AttachedGroup(context: Context) : FrameLayout(context) {
        override fun isAttachedToWindow(): Boolean = true
    }

    private class KeyguardStatusBarView(context: Context) : AttachedGroup(context)
    private class OplusQuickStatusBarHeader(context: Context) : AttachedGroup(context)
    private class OplusQSSimpleHeader(context: Context) : AttachedGroup(context)
    private class OplusQSRootView(context: Context) : AttachedGroup(context)
    private class StatusIconContainer(context: Context) : AttachedGroup(context)
    private class ComposeView(context: Context) : AttachedGroup(context)
    private class AndroidComposeView(context: Context) : AttachedGroup(context)
    private class FakeStatusBarView(context: Context) : AttachedGroup(context)
    private class BatteryMeterView(context: Context) : AttachedGroup(context)
    private class FixtureFrame(context: Context) : AttachedGroup(context)

    private class FixtureImageView(context: Context) : ImageView(context) {
        override fun isAttachedToWindow(): Boolean = true
    }

    private class FixtureLeaf(context: Context) : View(context) {
        override fun isAttachedToWindow(): Boolean = true
    }

    private companion object {
        /**
         * The measured stock Wi-Fi/mobile ink height. A view dump carries no raster ink and the old
         * module left the hidden stock icons GONE/0x0, so this is the one explicit test input standing
         * in for the production resolver's measurement.
         */
        const val REPLAY_STOCK_INK_PX = 38

        val BOUNDS = Regex("""^(-?\d+),(-?\d+)-(-?\d+),(-?\d+)$""")
        /** `u1202b-<token>` fixtures carry their measured ROM family in the file name. */
        val U1202B = Regex("""^u1202b-([^-]+)""")

        fun simpleName(className: String): String =
            className.substringAfterLast('.').substringBefore('$')

        fun familyOf(name: String): String = when {
            name.startsWith("oox-", ignoreCase = true) -> "oox"
            name.contains("v3c", ignoreCase = true) -> "v3c"
            name.contains("v3b", ignoreCase = true) -> "v3b"
            else -> "corpus"
        }

        /** The ROM family the runtime must be told it is on, so it picks the real profiles. */
        fun familyForFixture(name: String): String = when {
            name.startsWith("oox-", ignoreCase = true) ||
                name.contains("v3c", ignoreCase = true) ||
                name.contains("v3b", ignoreCase = true) -> "oxygenos"
            else -> U1202B.find(name)?.groupValues?.get(1) ?: "aosp"
        }
    }
}
