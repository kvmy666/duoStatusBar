package io.github.kvmy666.duostatusbar.hook.locate

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.v3.FixedResourcesContext
import io.github.kvmy666.duostatusbar.hook.v3.IosV3BatteryNode
import io.github.kvmy666.duostatusbar.hook.v3.IosV3HostPolicy
import io.github.kvmy666.duostatusbar.hook.v3.IosV3NodeNames
import io.github.kvmy666.duostatusbar.hook.v3.IosV3RowDiscovery
import io.github.kvmy666.duostatusbar.hook.v3.NamedResources
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.IdentityHashMap
import java.util.Locale

/**
 * R41-A PMNOTE-4 replay: the old Duo base (4114039) versus the current [HostLocator] over every
 * field tree that exists on this branch.
 *
 * Data:
 *  - `replay/field-u1207`: six-field node trees with `# surface:` headers (home / keyguard /
 *    shade+qs); surface roots follow the frozen `V3FieldU1207ReplayTest` rule.
 *  - `replay/field-u1208/u1208-01-t0.txt`: the only u1208 view tree; every other u1208 file is a TSV
 *    size event, not a tree.
 *  - `replay/field-u1209`: one tree per report/surface; the fixture root is the surface root.
 *
 * Old Duo (base 4114039, simulated): per surface root the first `IosV3RowDiscovery.rows(root)`
 * candidate is the host, but only when the fixture's global base (`node.view.width` else
 * `node.row.width`, first candidate in HOME, KEYGUARD, SHADE order; QS folded into shade) is > 0.
 * New Duo: `HostLocator.locate(surface, root)` with `ink.widthPx > 0`; QS excludes the shade row and
 * falls back to the shade choice.
 *
 * A per-surface LOSS (old present, new absent) is proven only by one of: `gone`, `zero`,
 * `degenerate-root`, `aod`, `keyguard-duplicate`; anything else is a REGRESSION and fails the test.
 * Duplicate rows removed by one-host-per-surface are counted, never treated as losses.
 *
 * The table is written to `build/reports/r41/host-coverage.tsv`; every ratio and band rejection uses
 * the production `HostLocator.topInRoot` / `HostLocator.isOutsideBand`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DuoHostCoverageReplayTest {

    private val appContext: Context get() = ApplicationProvider.getApplicationContext()
    private val violations = mutableListOf<String>()

    @Test
    fun `old Duo host coverage keeps every visible in band host`() {
        val raws = fixtureTexts()
        if (raws.isEmpty()) fail("no u1207/u1208/u1209 replay fixtures found")

        // Parse all fixtures first: this registers every synthetic id before NamedResources is built.
        val fixtures = raws.map { parseFixture(it) }
        val context = FixedResourcesContext(
            appContext,
            NamedResources(appContext.resources, FixtureIds.snapshot())
        )

        val cells = mutableListOf<Cell>()
        val duplicates = HashMap<String, Int>()
        val chosenBySurface = LinkedHashMap<HostSurface, RatioRecord>()
        val bandRejections = mutableListOf<BandRejection>()

        for (fixture in fixtures) {
            val built = buildTree(fixture, context)
            val declared = fixture.surfaceNames.distinct()
            val roots = LinkedHashMap<HostSurface, View>()
            for (name in declared) {
                val root = surfaceRoot(fixture, built, name) ?: continue
                when (name) {
                    "home" -> roots[HostSurface.HOME] = root
                    "keyguard" -> roots[HostSurface.KEYGUARD] = root
                    "shade+qs" -> {
                        roots[HostSurface.SHADE] = root
                        roots[HostSurface.QS] = root
                    }
                    else -> violations += "${fixture.name}: unknown surface '$name'"
                }
            }

            val keyguardRoot = findFirstById(built.root, FixtureIds.existingId("keyguard_header"))
                ?: findFirstById(built.root, FixtureIds.existingId("status_icon_area"))

            // Old discovery, once per runtime surface root (HOME, KEYGUARD, SHADE; QS folded).
            val rowsBySurface = LinkedHashMap<HostSurface, List<IosV3BatteryNode>>()
            for (surface in RUNTIME_ORDER) {
                roots[surface]?.let { rowsBySurface[surface] = IosV3RowDiscovery.rows(it) }
            }
            val oldBase = oldGlobalBase(rowsBySurface)

            val shadeRoot = roots[HostSurface.SHADE]
            val shadeChoice = shadeRoot?.let {
                HostLocator.locate(HostSurface.SHADE, it)?.takeIf { choice -> choice.ink.widthPx > 0 }
            }

            var fixtureOld = false
            var fixtureNew = false
            var fixtureUnproven = 0

            for ((surface, root) in roots) {
                val oldSurface = if (surface == HostSurface.QS) HostSurface.SHADE else surface
                val oldRows = rowsBySurface[oldSurface].orEmpty()
                val oldNode = if (oldBase > 0) oldRows.firstOrNull() else null
                val oldPresent = oldNode != null && oldRows.isNotEmpty()

                val choice = when (surface) {
                    HostSurface.QS -> {
                        val exclude: Set<View> = shadeChoice?.let { setOf(it.row) } ?: emptySet()
                        val qs = HostLocator.locate(HostSurface.QS, root, excludeRows = exclude)
                            ?.takeIf { it.ink.widthPx > 0 }
                        qs ?: shadeChoice
                    }
                    else -> HostLocator.locate(surface, root)?.takeIf { it.ink.widthPx > 0 }
                }
                val newPresent = choice != null

                if (oldPresent) fixtureOld = true
                if (newPresent) fixtureNew = true

                val state = when {
                    oldPresent && newPresent -> {
                        val same = oldNode!!.row === choice!!.row &&
                            oldNode.view === choice.node.view
                        if (same) "same" else "changed-host"
                    }
                    oldPresent -> "lost"
                    newPresent -> "gained"
                    else -> "absent"
                }

                var lossReasons = emptyList<String>()
                var proven = true
                if (state == "lost") {
                    lossReasons = lossReasons(oldNode!!, root, surface, keyguardRoot)
                    proven = lossReasons.isNotEmpty()
                    if (!proven) {
                        fixtureUnproven++
                        violations += "${fixture.name}/${surface.name}: REGRESSION old host " +
                            "${labelOf(oldNode.view)} lost (row=${boundsOf(oldNode.row)})"
                    }
                }

                var top = 0
                var ratio = 0.0
                if (choice != null) {
                    top = HostLocator.topInRoot(choice.row, root)
                    ratio = if (root.height > 0) top.toDouble() / root.height else 0.0

                    val bandApplies = root.height >= HostSize.MIN_SIDE_PX &&
                        root.height >= 3 * choice.row.height
                    if (bandApplies && top > root.height / 3) {
                        violations += "${fixture.name}/${surface.name}: chosen host " +
                            "${labelOf(choice.node.view)} top=$top is outside the band " +
                            "(root=${root.height})"
                    }
                    if (bandApplies && ratio > 1.0 / 3.0 + 1e-9) {
                        violations += "${fixture.name}/${surface.name}: chosen ratio " +
                            format(ratio) + " > 1/3 (root=${root.height} row=${choice.row.height})"
                    }
                    val record = RatioRecord(
                        source = fixture.source,
                        surface = surface,
                        host = labelOf(choice.node.view),
                        ratio = ratio,
                        rootHeight = root.height,
                        rowHeight = choice.row.height
                    )
                    val current = chosenBySurface[surface]
                    if (current == null || record.ratio > current.ratio) {
                        chosenBySurface[surface] = record
                    }
                }

                if (state != "lost" && surface != HostSurface.QS &&
                    oldPresent && oldRows.size > 1 && newPresent
                ) {
                    duplicates[fixture.pack] =
                        (duplicates[fixture.pack] ?: 0) + (oldRows.size - 1)
                }

                val bandOnly = bandOnlyRejections(
                    root,
                    IosV3RowDiscovery.rows(root),
                    if (surface == HostSurface.QS) {
                        shadeChoice?.let { setOf(it.row) } ?: emptySet()
                    } else {
                        emptySet()
                    }
                )
                for (rejection in bandOnly) {
                    bandRejections += rejection.copy(
                        pack = fixture.pack,
                        source = fixture.source,
                        surface = surface
                    )
                    if (choice != null &&
                        rejection.nodeView === choice.node.view &&
                        rejection.row === choice.row
                    ) {
                        violations += "${fixture.name}/${surface.name}: band-only rejection " +
                            "${rejection.host} is also the chosen host"
                    }
                }

                cells += Cell(
                    pack = fixture.pack,
                    source = fixture.source,
                    surface = surface,
                    oldHost = oldNode?.let { labelOf(it.view) } ?: "-",
                    newHost = choice?.let { labelOf(it.node.view) } ?: "-",
                    state = state,
                    lossReason = when {
                        state != "lost" -> "-"
                        proven -> lossReasons.joinToString("+")
                        else -> "REGRESSION"
                    },
                    oldBounds = oldNode?.let { boundsOf(it.view) } ?: "-",
                    oldVis = oldNode?.let { it.view.visibility.toString() } ?: "-",
                    oldLine = oldNode?.let { built.nodeByView[it.view]?.lineNo?.toString() } ?: "-",
                    newInk = choice?.let { "${it.ink.widthPx}x${it.ink.heightPx}" } ?: "-",
                    topInRoot = choice?.let { top.toString() } ?: "-",
                    rootHeight = root.height,
                    ratio = choice?.let { format(ratio) } ?: "-",
                    proven = proven
                )
            }

            if (fixtureOld && !fixtureNew) {
                if (fixtureUnproven > 0) {
                    violations += "${fixture.name}: tree has an old host but no new host " +
                        "(unproven loss)"
                }
            }
        }

        val report = writeReport(cells)
        printTotals(cells, duplicates)
        printLost(cells)
        printBandStats(chosenBySurface, bandRejections)

        println(
            "R41-A host coverage replay: fixtures=${fixtures.size} cells=${cells.size} " +
                "duplicatesRemoved=${duplicates.values.sum()} violations=${violations.size} " +
                "tsv=${report.absolutePath}"
        )

        if (violations.isNotEmpty()) {
            val shown = violations.take(120).joinToString("\n  - ", prefix = "\n  - ")
            val more = if (violations.size > 120) "\n  ... ${violations.size - 120} more" else ""
            fail("${violations.size} host coverage replay violation(s):$shown$more")
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Old/new simulation and classification
    // ---------------------------------------------------------------------------------------------

    private fun oldGlobalBase(rowsBySurface: Map<HostSurface, List<IosV3BatteryNode>>): Int {
        for (surface in RUNTIME_ORDER) {
            val rows = rowsBySurface[surface] ?: continue
            if (rows.isEmpty()) continue
            val node = rows.first()
            val base = if (node.view.width > 0) node.view.width else node.row.width
            return if (base > 0) base else 0
        }
        return 0
    }

    private fun lossReasons(
        node: IosV3BatteryNode,
        root: View,
        surface: HostSurface,
        keyguardRoot: View?
    ): List<String> {
        val reasons = mutableListOf<String>()
        if (IosV3HostPolicy.hasGoneAncestor(node.row, root) ||
            IosV3HostPolicy.hasGoneAncestor(node.view.parent as? View ?: node.row, root)
        ) {
            reasons += "gone"
        }
        if (node.view.width <= 0 || node.view.height <= 0) reasons += "zero"
        if (root.width < HostSize.MIN_SIDE_PX || root.height < HostSize.MIN_SIDE_PX) {
            reasons += "degenerate-root"
        }
        if (HostLocator.isOutsideBand(node.row, root)) reasons += "aod"
        if (surface != HostSurface.KEYGUARD && keyguardRoot != null &&
            isDescendant(node.row, keyguardRoot)
        ) {
            reasons += "keyguard-duplicate"
        }
        return reasons
    }

    private fun bandOnlyRejections(
        root: View,
        nodes: List<IosV3BatteryNode>,
        excludeRows: Set<View>
    ): List<BandRejection> {
        val seen = HashSet<View>()
        val out = mutableListOf<BandRejection>()
        for (node in nodes) {
            val row = node.row
            if (!seen.add(row)) continue
            if (excludeRows.any { it === row }) continue
            if (IosV3HostPolicy.hasGoneAncestor(row, root)) continue
            if (IosV3HostPolicy.hasGoneAncestor(node.view.parent as? View ?: row, root)) continue
            if (row.width <= 0 || row.height <= 0) continue
            if (!HostLocator.isOutsideBand(row, root)) continue
            val top = HostLocator.topInRoot(row, root)
            out += BandRejection(
                pack = "-",
                source = "-",
                surface = HostSurface.HOME,
                nodeView = node.view,
                row = row,
                host = labelOf(node.view),
                rowBounds = boundsOf(row),
                top = top,
                rootWidth = root.width,
                rootHeight = root.height,
                ratio = if (root.height > 0) top.toDouble() / root.height else 0.0
            )
        }
        return out
    }

    // ---------------------------------------------------------------------------------------------
    // Fixture loading and parsing
    // ---------------------------------------------------------------------------------------------

    private fun fixtureTexts(): List<RawFixture> {
        val packs = listOf("field-u1207", "field-u1208", "field-u1209")
        val out = mutableListOf<RawFixture>()
        for (pack in packs) {
            val url = DuoHostCoverageReplayTest::class.java.classLoader
                ?.getResource("replay/$pack")
                ?: error("missing classpath fixture directory replay/$pack")
            check(url.protocol == "file") { "replay/$pack is not a filesystem directory: $url" }
            val dir = File(url.toURI())
            // field-u1209's index.tsv is its 6-field view-tree list; the raw *.txt glob also picks up
            // flood-worst.txt (the log-flood fixture consumed by LogDedupeFloodTest), which is not a
            // view tree, so prefer the index. u1207/u1208 ship a differently-shaped index (their own
            // fixture lists/`.tsv` targets), so this test keeps the raw *.txt glob for those packs.
            val index = File(dir, "index.tsv")
            val names = if (pack == "field-u1209" && index.isFile) {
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
            names.forEach { out += RawFixture(pack, it, File(dir, it).readText()) }
        }
        return out
    }

    private fun parseFixture(raw: RawFixture): Fixture {
        var source = raw.name.removeSuffix(".txt")
        var window: Bounds? = null
        val surfaces = mutableListOf<String>()
        val nodes = mutableListOf<TreeNode>()

        for ((index, line) in raw.text.lineSequence().withIndex()) {
            if (line.isBlank()) continue
            if (line.startsWith("#")) {
                val key = line.removePrefix("#").substringBefore(":").trim()
                val value = line.substringAfter(":", "").trim()
                when (key) {
                    "source" -> if (raw.pack == "field-u1209") source = value
                    "surface" -> surfaces += value
                    "window" -> window = parseBounds(value)
                }
                continue
            }
            val parts = line.split('|')
            check(parts.size == 6) { "${raw.name} node has ${parts.size} fields: $line" }
            val id = parts[2]
            if (id != "-") FixtureIds.id(id)
            nodes += TreeNode(
                lineNo = index + 1,
                depth = parts[0].toInt(),
                className = parts[1],
                id = id,
                bounds = parseBounds(parts[3]),
                visibility = parts[4].toInt(),
                alpha = parts[5].toFloatOrNull() ?: 1f
            )
        }
        check(nodes.isNotEmpty()) { "${raw.name} has no nodes" }
        buildNodeTree(nodes)
        return Fixture(
            pack = raw.pack,
            name = raw.name,
            source = source,
            window = checkNotNull(window) { "${raw.name} missing # window" },
            surfaceNames = surfaces,
            root = nodes.first()
        )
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

    // ---------------------------------------------------------------------------------------------
    // View tree construction (same replay as U1209LocatorReplayTest / V3FieldU1207ReplayTest)
    // ---------------------------------------------------------------------------------------------

    private fun buildTree(fixture: Fixture, context: Context): Built {
        val viewByNode = IdentityHashMap<TreeNode, View>()
        val nodeByView = IdentityHashMap<View, TreeNode>()
        val root = createView(fixture.root, context, viewByNode, nodeByView)
        layoutNode(fixture.root, root, parentLeft = 0, parentTop = 0)
        return Built(root, nodeByView)
    }

    private fun createView(
        node: TreeNode,
        context: Context,
        out: IdentityHashMap<TreeNode, View>,
        back: IdentityHashMap<View, TreeNode>
    ): View {
        val view = newView(node, context)
        out[node] = view
        back[view] = node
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
            for (child in node.children) {
                view.addView(createView(child, context, out, back))
            }
        }
        return view
    }

    /**
     * Stand-ins preserve the shape tokens production matches (copied from U1209LocatorReplayTest):
     * a `*Battery*` (not Container) is a battery-like leaf, a `*Battery*Container` keeps both tokens,
     * an icon container keeps its token, and ComposeView / ImageView / TextView keep their shapes.
     */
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

    // ---------------------------------------------------------------------------------------------
    // Surface lookup
    // ---------------------------------------------------------------------------------------------

    private fun surfaceRoot(fixture: Fixture, built: Built, name: String): View? {
        // A u1209 fixture is already one surface tree: its root is the surface root.
        if (fixture.pack == "field-u1209") return built.root
        return when (name) {
            "home" -> findFirstById(built.root, FixtureIds.existingId("status_bar"))
            "keyguard" -> findFirstById(built.root, FixtureIds.existingId("keyguard_header"))
                ?: findFirstById(built.root, FixtureIds.existingId("status_icon_area"))
            "shade+qs" -> built.root
            else -> null
        }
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

    private fun isDescendant(view: View, ancestor: View): Boolean {
        var node: View? = view
        var depth = 0
        while (node != null && depth < WALK_LIMIT) {
            if (node === ancestor) return true
            node = node.parent as? View
            depth++
        }
        return false
    }

    // ---------------------------------------------------------------------------------------------
    // Report
    // ---------------------------------------------------------------------------------------------

    private fun writeReport(cells: List<Cell>): File {
        val file = File(projectRoot(), "build/reports/r41/host-coverage.tsv")
        file.parentFile?.mkdirs()
        val lines = ArrayList<String>(cells.size + 4)
        lines += "# R41-A Duo host coverage replay"
        lines += "# u1208: only u1208-01-t0.txt is a view tree; the other u1208 files are TSV size " +
            "events, not trees."
        lines += "pack\tsource\tsurface\told_host\tnew_host\tstate\tloss_reason\told_bounds\t" +
            "old_vis\told_line\tnew_ink\ttop_in_root\troot_height\tratio"
        for (cell in cells) {
            lines += listOf(
                cell.pack,
                cell.source,
                cell.surface.name,
                cell.oldHost,
                cell.newHost,
                cell.state,
                cell.lossReason,
                cell.oldBounds,
                cell.oldVis,
                cell.oldLine,
                cell.newInk,
                cell.topInRoot,
                cell.rootHeight.toString(),
                cell.ratio
            ).joinToString("\t").replace('\n', ' ')
        }
        file.writeText(lines.joinToString("\n", postfix = "\n"))
        return file
    }

    private fun printTotals(cells: List<Cell>, duplicates: Map<String, Int>) {
        println("R41-A host coverage totals (pack sources old_host new_host lost gained changed " +
            "duplicates_removed regressions)")
        for (pack in PACKS) {
            val packCells = cells.filter { it.pack == pack }
            val lost = packCells.count { it.state == "lost" }
            val regressions = packCells.count { it.state == "lost" && !it.proven }
            println(
                listOf(
                    pack,
                    packCells.map { it.source }.distinct().size.toString(),
                    packCells.count { it.oldHost != "-" }.toString(),
                    packCells.count { it.newHost != "-" }.toString(),
                    lost.toString(),
                    packCells.count { it.state == "gained" }.toString(),
                    packCells.count { it.state == "changed-host" }.toString(),
                    (duplicates[pack] ?: 0).toString(),
                    regressions.toString()
                ).joinToString("\t")
            )
        }
    }

    private fun printLost(cells: List<Cell>) {
        val lost = cells.filter { it.state == "lost" }
        if (lost.isEmpty()) {
            println("lost cells: none")
            return
        }
        println("lost cells (pack/source/surface reason line):")
        for (cell in lost) {
            println(
                "  ${cell.pack}/${cell.source}/${cell.surface.name}\t" +
                    "${cell.lossReason}\tline=${cell.oldLine}\told=${cell.oldHost}"
            )
        }
    }

    private fun printBandStats(
        chosen: Map<HostSurface, RatioRecord>,
        rejections: List<BandRejection>
    ) {
        println("band worst chosen ratio per surface (surface source host ratio root row):")
        for (surface in SURFACES) {
            val record = chosen[surface] ?: continue
            println(
                "  ${surface.name}\t${record.source}\t${record.host}\t" +
                    "${format(record.ratio)}\troot=${record.rootHeight}\trow=${record.rowHeight}"
            )
        }
        if (rejections.isEmpty()) {
            println("band-only rejections: none")
            return
        }
        println("band-only rejections (pack/source/surface host row top root ratio):")
        for (rejection in rejections) {
            println(
                "  ${rejection.pack}/${rejection.source}/${rejection.surface.name}\t" +
                    "${rejection.host}\t${rejection.rowBounds}\ttop=${rejection.top}\t" +
                    "root=${rejection.rootWidth}x${rejection.rootHeight}\t" +
                    "ratio=${format(rejection.ratio)}"
            )
        }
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
        val lineNo: Int,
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

    private class RawFixture(val pack: String, val name: String, val text: String)

    private class Fixture(
        val pack: String,
        val name: String,
        val source: String,
        val window: Bounds,
        val surfaceNames: List<String>,
        val root: TreeNode
    )

    private class Built(val root: View, val nodeByView: IdentityHashMap<View, TreeNode>)

    private class Cell(
        val pack: String,
        val source: String,
        val surface: HostSurface,
        val oldHost: String,
        val newHost: String,
        val state: String,
        val lossReason: String,
        val oldBounds: String,
        val oldVis: String,
        val oldLine: String,
        val newInk: String,
        val topInRoot: String,
        val rootHeight: Int,
        val ratio: String,
        val proven: Boolean
    )

    private data class RatioRecord(
        val source: String,
        val surface: HostSurface,
        val host: String,
        val ratio: Double,
        val rootHeight: Int,
        val rowHeight: Int
    )

    private data class BandRejection(
        val pack: String,
        val source: String,
        val surface: HostSurface,
        val nodeView: View,
        val row: View,
        val host: String,
        val rowBounds: String,
        val top: Int,
        val rootWidth: Int,
        val rootHeight: Int,
        val ratio: Double
    )

    private object FixtureIds {
        private val ids = LinkedHashMap<String, Int>()
        private var next = 0x7f220001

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

    private class StandButton(context: Context) : Button(context) {
        override fun isAttachedToWindow(): Boolean = true
    }

    private class StandView(context: Context) : View(context) {
        override fun isAttachedToWindow(): Boolean = true
    }

    private companion object {
        const val WALK_LIMIT = 48

        val PACKS = listOf("field-u1207", "field-u1208", "field-u1209")
        val SURFACES = listOf(
            HostSurface.HOME,
            HostSurface.KEYGUARD,
            HostSurface.SHADE,
            HostSurface.QS
        )
        val RUNTIME_ORDER = listOf(HostSurface.HOME, HostSurface.KEYGUARD, HostSurface.SHADE)

        val BOUNDS = Regex("""^(-?\d+),(-?\d+)-(-?\d+),(-?\d+)$""")

        fun simpleName(className: String): String =
            className.substringAfterLast('.').substringBefore('$')

        fun labelOf(view: View): String =
            IosV3NodeNames.typeName(view) + "#" + IosV3NodeNames.idName(view)

        fun boundsOf(view: View): String = view.width.toString() + "x" + view.height

        fun format(value: Double): String = String.format(Locale.ROOT, "%.3f", value)
    }
}
