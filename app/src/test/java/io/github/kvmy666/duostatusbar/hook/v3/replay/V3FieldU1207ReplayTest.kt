package io.github.kvmy666.duostatusbar.hook.v3.replay

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.v3.FixedResourcesContext
import io.github.kvmy666.duostatusbar.hook.v3.IosV3BatteryFinder
import io.github.kvmy666.duostatusbar.hook.v3.IosV3FindResult
import io.github.kvmy666.duostatusbar.hook.v3.IosV3HostPolicy
import io.github.kvmy666.duostatusbar.hook.v3.IosV3NodeNames
import io.github.kvmy666.duostatusbar.hook.v3.IosV3RowDiscovery
import io.github.kvmy666.duostatusbar.hook.v3.IosV3SizeChain
import io.github.kvmy666.duostatusbar.hook.v3.IosV3SizeSource
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Surface
import io.github.kvmy666.duostatusbar.hook.v3.NamedResources
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * R38-A item 1/item 2 RED test: replay the u1207 iOS field trees through the v3 battery locator.
 *
 * The fixtures are the sanitized, pruned `view tree (...)` extracts of the 12 iOS users in the u1207
 * evidence pack (`app/src/test/resources/replay/field-u1207`). They carry only six node fields
 * (`depth|class|id|l,t-r,b|vis|alpha`) and never raw report text.
 *
 * For every surface block the test builds a synthetic view tree with the captured class shape, ids,
 * bounds, visibility and alpha, then:
 *
 *  - item 1: [IosV3RowDiscovery] proves a battery row exists in the tree, so [IosV3BatteryFinder.find]
 *    must return `Found` (never `None` when a row exists), on the same view;
 *  - item 2: a fixture with a clock documents the fallback size source: the pure size chain must pick
 *    `CLOCK` with inkPx = round(30 * 1.08) = 32 when the stock ink is not measurable;
 *  - item 3: for the four Samsung iOS users, every discovered row must pass the host-shape policy, so
 *    an anonymous battery-slot Compose is a valid host and never a shared one.
 *
 * Visibility is the ground truth: the dump was captured with the old module active, so a Samsung home /
 * keyguard battery is GONE inside an INVISIBLE end-side row. The test never restores it; the hidden
 * battery is exactly the case item 1 must learn to resolve.
 *
 * The test writes `build/reports/r38a/field-u1207-replay.tsv` and prints the same table. Violations are
 * accumulated so the whole matrix is written before the assertion fails.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class V3FieldU1207ReplayTest {

    private val appContext: Context get() = ApplicationProvider.getApplicationContext()
    private val violations = mutableListOf<String>()

    @Test
    fun `u1207 field replay finds every row and documents the clock size source`() {
        val texts = fixtureTexts()
        if (texts.isEmpty()) fail("no field-u1207 replay fixtures found")

        // Parse first: this registers every synthetic resource id before NamedResources is built.
        val fixtures = texts.map { (name, text) -> parseFixture(name, text) }
        val context = FixedResourcesContext(
            appContext,
            NamedResources(appContext.resources, FixtureIds.snapshot())
        )

        val cells = mutableListOf<Cell>()

        for (fixture in fixtures) {
            val root = buildTree(fixture, context)

            // Item 2 wiring: a clock in the fixture documents the per-row clock cap source.
            val clock = if (fixture.hasClock) {
                val size = IosV3SizeChain.resolve(null, 0, null, null, CLOCK_CAP_PX)
                if (size.source != IosV3SizeSource.CLOCK || size.inkPx != CLOCK_INK_PX) {
                    violations += "${fixture.user} ${fixture.name}/clock: size source=" +
                        "${size.source} inkPx=${size.inkPx} expected CLOCK/$CLOCK_INK_PX"
                }
                "${size.source}:${size.inkPx ?: 0}"
            } else {
                "-"
            }

            for (surface in fixture.surfaces) {
                val surfaceRoot = surfaceRoot(surface, root) ?: continue
                val iosSurface = surface.iosSurface
                val rows = IosV3RowDiscovery.rows(surfaceRoot)
                val found = IosV3BatteryFinder.find(iosSurface, surfaceRoot)

                // Assertion C (item 3): on the Samsung trees an anonymous Compose in the battery slot
                // must be a valid host, never a shared node.
                if (fixture.user in SAMSUNG_USERS) {
                    for (node in rows) {
                        if (IosV3HostPolicy.isShared(node)) {
                            violations += "${fixture.user} ${fixture.name}/${surface.name}: " +
                                "row ${IosV3NodeNames.typeName(node.view)}#${node.idName} is a " +
                                "shared host"
                        }
                    }
                }

                // Assertion A (item 1): a discovered row proves the battery is in this tree, so the
                // visible-node locator must not refuse it.
                if (rows.isNotEmpty() && found !is IosV3FindResult.Found) {
                    val reason = (found as? IosV3FindResult.None)?.reason ?: "none"
                    violations += "${fixture.user} ${fixture.name}/${surface.name}: " +
                        "rows=${rows.size} but find=None (reason=$reason)"
                }

                // Assertion B: a Found node is one of the discovered rows, on a measured row.
                if (found is IosV3FindResult.Found && rows.isNotEmpty()) {
                    val node = found.node
                    val sameRow = rows.any {
                        it.view === node.view && it.row === node.row
                    }
                    if (!sameRow) {
                        violations += "${fixture.user} ${fixture.name}/${surface.name}: " +
                            "find=${IosV3NodeNames.typeName(node.view)}#${node.idName} is not a " +
                            "discovered row"
                    }
                    if (node.row.width <= 0 || node.row.height <= 0) {
                        violations += "${fixture.user} ${fixture.name}/${surface.name}: " +
                            "found row ${node.row.width}x${node.row.height} is not measured"
                    }
                }

                val foundNode = (found as? IosV3FindResult.Found)?.node
                cells += Cell(
                    user = fixture.user,
                    fixture = fixture.name,
                    surface = surface.name,
                    rows = rows.size,
                    findKind = if (found is IosV3FindResult.Found) "Found" else "None",
                    reason = foundNode?.evidence
                        ?: (found as? IosV3FindResult.None)?.reason
                        ?: "none",
                    batteryClass = foundNode?.let { IosV3NodeNames.typeName(it.view) }
                        ?: surface.batteryClass,
                    batteryId = foundNode?.idName ?: surface.batteryId,
                    clock = clock
                )
            }
        }

        val report = writeMatrix(cells)
        printTable(cells)

        println(
            "R38-A u1207 field replay: fixtures=${fixtures.size} cells=${cells.size} " +
                "violations=${violations.size} tsv=${report.absolutePath}"
        )

        if (violations.isNotEmpty()) {
            val shown = violations.take(80).joinToString("\n  - ", prefix = "\n  - ")
            val more = if (violations.size > 80) "\n  ... ${violations.size - 80} more" else ""
            fail("${violations.size} u1207 field replay violation(s):$shown$more")
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Fixture loading and parsing
    // ---------------------------------------------------------------------------------------------

    private fun fixtureTexts(): List<Pair<String, String>> {
        val url = V3FieldU1207ReplayTest::class.java.classLoader
            ?.getResource("replay/field-u1207")
            ?: error("missing classpath fixture directory replay/field-u1207")
        check(url.protocol == "file") { "replay/field-u1207 is not a filesystem directory: $url" }
        val dir = File(url.toURI())
        return dir.listFiles { file -> file.isFile && file.name.endsWith(".txt") }
            .orEmpty()
            .sortedBy { it.name }
            .map { it.name to it.readText() }
    }

    private fun parseFixture(name: String, text: String): Fixture {
        var user = "-"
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
                    "source" -> user = userFromSource(value, name)
                    "tree" -> tree = value.toIntOrNull() ?: -1
                    "root" -> rootClass = value
                    "window" -> window = parseBounds(value)
                    "surface" -> {
                        current?.let { surfaces += it }
                        current = MutableSurface(value)
                    }
                    "row_id" -> current?.rowId = value
                    "battery_class" -> current?.batteryClass = value
                    "battery_id" -> current?.batteryId = value
                    "battery_bounds" -> current?.batteryBounds = parseBoundsOrNull(value)
                    "battery_vis" -> current?.batteryVis = value
                    "reason" -> current?.reason = value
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
        buildNodeTree(nodes)
        return Fixture(
            name = name,
            user = user,
            tree = tree,
            rootClass = rootClass,
            window = checkNotNull(window) { "$name missing # window" },
            surfaces = surfaces.map { it.build() },
            root = nodes.first()
        )
    }

    /** `u1207-<user8>-t<n>.txt` / the fixture body carries the user; fall back to the file name. */
    private fun userFromSource(source: String, name: String): String {
        // The privacy-checked extract drops the report id; the user is the file-name token.
        val match = USER_FROM_NAME.find(name)
        return match?.groupValues?.get(1) ?: source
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

    private fun parseBoundsOrNull(value: String): Bounds? =
        if (value == "-" || value.isBlank()) null else parseBounds(value)

    // ---------------------------------------------------------------------------------------------
    // View tree construction
    // ---------------------------------------------------------------------------------------------

    private fun buildTree(fixture: Fixture, context: Context): View {
        val root = createView(fixture.root, context)
        layoutNode(fixture.root, root, parentLeft = 0, parentTop = 0)
        return root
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
            name.contains("Clock") -> ClockTextView(context).apply { textSize = 30f }
            name.contains("KeyguardStatusBarView") -> KeyguardStatusBarView(context)
            name.contains("StatusIconContainer") ||
                name.contains("IconContainer") -> StatusIconContainer(context)
            name.endsWith("ComposeView") && !name.endsWith("AndroidComposeView") ->
                ComposeView(context)
            name.endsWith("AndroidComposeView") -> AndroidComposeView(context)
            isGroup(node, name) -> FixtureFrame(context)
            name.contains("ImageView") || name.endsWith("IconView") -> FixtureImageView(context)
            name.contains("TextView") || name.contains("Button") -> FixtureTextView(context)
            else -> FixtureLeaf(context)
        }
    }

    private fun isGroup(node: TreeNode, name: String): Boolean =
        node.children.isNotEmpty() ||
            name.endsWith("Layout") ||
            name.endsWith("ViewGroup") ||
            name.contains("Container")

    /**
     * The node bounds are window-absolute; a view's own box is parent-relative, so subtract the
     * parent's origin and keep the captured width/height. Row discovery keys off the row's measured
     * box, so this is the faithful replay.
     */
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
                val childView = view.getChildAt(index)
                if (childView != null) {
                    layoutNode(childNode, childView, node.bounds.left, node.bounds.top)
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Surface lookup
    // ---------------------------------------------------------------------------------------------

    private fun surfaceRoot(surface: SurfaceHeader, window: View): View? =
        when (surface.name) {
            "home" -> findFirstById(window, FixtureIds.existingId("status_bar"))
            "keyguard" -> findFirstById(window, FixtureIds.existingId("keyguard_header"))
                ?: findFirstById(window, FixtureIds.existingId("status_icon_area"))
            "shade+qs" -> window
            else -> null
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

    private fun printTable(cells: List<Cell>) {
        println("R38-A u1207 field replay (user fixture surface rows find reason battery clock)")
        for (cell in cells) {
            println(
                "${cell.user}\t${cell.fixture}\t${cell.surface}\t${cell.rows}\t" +
                    "${cell.findKind}\t${cell.reason}\t${cell.batteryClass}#${cell.batteryId}\t" +
                    cell.clock
            )
        }
    }

    private fun writeMatrix(cells: List<Cell>): File {
        val file = File(projectRoot(), "build/reports/r38a/field-u1207-replay.tsv")
        file.parentFile?.mkdirs()
        val lines = ArrayList<String>(cells.size + 1)
        lines += "user\tfixture\tsurface\trows\tfind\treason\tbattery\tclock"
        for (cell in cells) {
            lines += listOf(
                cell.user,
                cell.fixture,
                cell.surface,
                cell.rows.toString(),
                cell.findKind,
                cell.reason.replace('\t', ' ').replace('\n', ' '),
                "${cell.batteryClass}#${cell.batteryId}".replace('\t', ' '),
                cell.clock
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
        val batteryClass: String,
        val batteryId: String,
        val batteryBounds: Bounds?,
        val batteryVis: String,
        val reason: String
    ) {
        val iosSurface: IosV3Surface
            get() = when (name) {
                "home" -> IosV3Surface.HOME
                "keyguard" -> IosV3Surface.KEYGUARD
                else -> IosV3Surface.QS
            }
    }

    private class MutableSurface(private val name: String) {
        var rowId: String = "-"
        var batteryClass: String = "-"
        var batteryId: String = "-"
        var batteryBounds: Bounds? = null
        var batteryVis: String = "-"
        var reason: String = "-"

        fun build(): SurfaceHeader = SurfaceHeader(
            name = name,
            rowId = rowId,
            batteryClass = batteryClass,
            batteryId = batteryId,
            batteryBounds = batteryBounds,
            batteryVis = batteryVis,
            reason = reason
        )
    }

    private class Fixture(
        val name: String,
        val user: String,
        val tree: Int,
        val rootClass: String,
        val window: Bounds,
        val surfaces: List<SurfaceHeader>,
        val root: TreeNode
    ) {
        /** A fixture with a clock row documents the item 2 clock-cap size source. */
        val hasClock: Boolean by lazy {
            fun walk(node: TreeNode): Boolean =
                node.className.contains("Clock") || node.children.any(::walk)
            walk(root)
        }
    }

    private data class Cell(
        val user: String,
        val fixture: String,
        val surface: String,
        val rows: Int,
        val findKind: String,
        val reason: String,
        val batteryClass: String,
        val batteryId: String,
        val clock: String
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
    private class StatusIconContainer(context: Context) : AttachedGroup(context)
    private class ComposeView(context: Context) : AttachedGroup(context)
    private class AndroidComposeView(context: Context) : AttachedGroup(context)
    private class BatteryMeterView(context: Context) : AttachedGroup(context)
    private class FixtureFrame(context: Context) : AttachedGroup(context)

    private class FixtureImageView(context: Context) : ImageView(context) {
        override fun isAttachedToWindow(): Boolean = true
    }

    private open class FixtureTextView(context: Context) : TextView(context) {
        override fun isAttachedToWindow(): Boolean = true
    }

    private class ClockTextView(context: Context) : FixtureTextView(context)

    private class FixtureLeaf(context: Context) : View(context) {
        override fun isAttachedToWindow(): Boolean = true
    }

    private companion object {
        /** The clock text size the field dumps carry; the item 2 cap is round(30 * 1.08) = 32. */
        const val CLOCK_CAP_PX = 30f
        const val CLOCK_INK_PX = 32

        val BOUNDS = Regex("""^(-?\d+),(-?\d+)-(-?\d+),(-?\d+)$""")
        val USER_FROM_NAME = Regex("""^u1207-([0-9a-fA-F]{8})-t\d+\.txt$""")

        /** The four Samsung iOS users whose battery slot is an anonymous Compose (item 3). */
        val SAMSUNG_USERS = setOf("ecee7342", "3110d64c", "1a571614", "ed5221c1")

        fun simpleName(className: String): String =
            className.substringAfterLast('.').substringBefore('$')
    }
}
