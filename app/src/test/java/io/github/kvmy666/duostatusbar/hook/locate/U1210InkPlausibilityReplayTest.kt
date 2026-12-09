package io.github.kvmy666.duostatusbar.hook.locate

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.v3.FixedResourcesContext
import io.github.kvmy666.duostatusbar.hook.v3.NamedResources
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.IdentityHashMap
import kotlin.math.abs

/**
 * R42-HOTFIX ink plausibility replay.
 *
 * Part 1 reproduces the wrong-first-host report: on u1210-01 (091012) the stock Compose battery has
 * not laid out yet (0x0) while a 981x6 progress bar is present. The locator must never adopt the bar
 * as the size base; it returns the pending Compose node (or nothing) instead.
 *
 * Part 2 is the known-good guard: the new admission runs over every u1209 field tree and may not
 * return an implausible ink, and every declared `# ink` glyph (the measured good shapes) must still
 * be admitted and located. The narrow vertical glyphs that were false positives in the field
 * (19x33, 20x43, 16x26) are checked directly.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class U1210InkPlausibilityReplayTest {

    private val appContext: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `a 981 bar is never a host when the compose battery is pending`() {
        assertFalse(
            "a 981x6 bar in an 88 px row is implausible",
            HostLocator.isPlausibleInk(981, 6, 88, 981, 88)
        )
        assertFalse(
            "a 980x5 bar is implausible",
            HostLocator.isPlausibleInk(980, 5, 88, 980, 88)
        )

        val fixture = fixtureTexts("field-u1210")
            .firstOrNull { it.first == "u1210-01-home.txt" }
        if (fixture == null) {
            fail("missing u1210-01-home.txt")
            return
        }
        val parsed = parseFixture(fixture.first, fixture.second)
        val context = FixedResourcesContext(
            appContext,
            NamedResources(appContext.resources, FixtureIds.snapshot())
        )
        val built = buildTree(parsed, context)

        // First attach: the stock Compose battery is 0x0 and only the wide bar is measured.
        val batteryNode = parsed.battery?.let { spec ->
            findNode(parsed.root) { matches(it, spec) }
        }
        assertNotNull("the # battery node must exist", batteryNode)
        val batteryView = built.viewByNode[batteryNode!!]
        assertNotNull("the # battery view must be built", batteryView)
        batteryView!!.layout(0, 0, 0, 0)

        val choice = HostLocator.locate(HostSurface.HOME, built.root)
        if (choice != null) {
            val type = io.github.kvmy666.duostatusbar.hook.v3.IosV3NodeNames.typeName(choice.node.view)
            val id = io.github.kvmy666.duostatusbar.hook.v3.IosV3NodeNames.idName(choice.node.view)
            assertFalse(
                "the wide bar is never chosen: $type#$id",
                id == "battery_bar"
            )
            assertFalse("never ink 981/980", choice.ink.widthPx >= 980)
            assertTrue("the pending Compose battery is chosen", type.contains("ComposeView"))
            assertTrue("the pending Compose battery keeps its id", id == "battery_composable_view")
            assertTrue(
                "the pending candidate is 0x0 ink",
                choice.ink.widthPx == 0 && choice.ink.heightPx == 0
            )
        }
    }

    @Test
    fun `the plausibility admission loses no known-good u1209 glyph`() {
        val fixtures = fixtureTexts("field-u1209")
        if (fixtures.isEmpty()) fail("no field-u1209 replay fixtures found")

        val parsedAll = fixtures.map { (name, text) -> parseFixture(name, text) }
        val context = FixedResourcesContext(
            appContext,
            NamedResources(appContext.resources, FixtureIds.snapshot())
        )

        val violations = mutableListOf<String>()
        var checkedHeaders = 0
        for (parsed in parsedAll) {
            val built = buildTree(parsed, context)
            val ranked = HostLocator.ranked(built.root)
            for (choice in ranked) {
                if (!HostLocator.isPlausibleInk(
                        choice.ink.widthPx,
                        choice.ink.heightPx,
                        choice.rowHeightPx,
                        choice.node.view.width,
                        built.root.height
                    )
                ) {
                    violations += "${parsed.name}: returned implausible ink " +
                        "${choice.ink.widthPx}x${choice.ink.heightPx}"
                }
            }
            val header = parsed.inkHeader ?: continue
            if (parsed.surface != "home") continue
            checkedHeaders++
            val choice = HostLocator.locate(HostSurface.HOME, built.root)
            if (choice == null) {
                violations += "${parsed.name}: known-good # ink lost (locate returned null)"
                continue
            }
            if (abs(choice.ink.widthPx - header.width) > 1 ||
                abs(choice.ink.heightPx - header.height) > 1
            ) {
                violations += "${parsed.name}: known-good ink ${choice.ink.widthPx}x" +
                    "${choice.ink.heightPx} != header ${header.width}x${header.height}"
            }
        }

        if (checkedHeaders < 6) {
            violations += "expected the six measured # ink home fixtures, saw $checkedHeaders"
        }
        // The narrow vertical glyphs the field reported as false positives, not loop bugs.
        for ((w, h) in listOf(19 to 33, 20 to 43, 16 to 26, 20 to 43)) {
            if (!HostLocator.isPlausibleInk(w, h, 60, w, 88)) {
                violations += "known-good narrow glyph ${w}x$h was rejected"
            }
        }
        if (violations.isNotEmpty()) {
            fail(
                "${violations.size} ink plausibility violation(s):\n  - " +
                    violations.take(40).joinToString("\n  - ")
            )
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Fixture parsing / tree building (same replay as U1209LocatorReplayTest)
    // ---------------------------------------------------------------------------------------------

    private fun fixtureTexts(pack: String): List<Pair<String, String>> {
        val url = U1210InkPlausibilityReplayTest::class.java.classLoader
            ?.getResource("replay/$pack")
            ?: error("missing classpath fixture directory replay/$pack")
        check(url.protocol == "file") { "replay/$pack is not a filesystem directory: $url" }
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
        var surface = "-"
        var window: Bounds? = null
        var battery: Spec? = null
        var inkHeader: InkHeader? = null
        val nodes = mutableListOf<TreeNode>()
        for (line in text.lineSequence()) {
            if (line.isBlank()) continue
            if (line.startsWith("#")) {
                val key = line.removePrefix("#").substringBefore(":").trim()
                val value = line.substringAfter(":", "").trim()
                when (key) {
                    "surface" -> surface = value
                    "window" -> window = parseBounds(value)
                    "battery" -> battery = parseSpec(value)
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
        buildNodeTree(nodes)
        return Fixture(
            name = name,
            surface = surface,
            window = checkNotNull(window) { "$name missing # window" },
            battery = battery,
            inkHeader = inkHeader,
            root = nodes.first()
        )
    }

    private fun parseInk(value: String): InkHeader? {
        if (value == "-" || value.isBlank()) return null
        val match = checkNotNull(INK.matchEntire(value)) { "bad ink header: $value" }
        return InkHeader(match.groupValues[1].toInt(), match.groupValues[2].toInt())
    }

    private fun parseSpec(value: String): Spec? {
        if (value == "-" || value.isBlank()) return null
        val match = checkNotNull(SPEC.matchEntire(value)) { "bad spec: $value" }
        return Spec(
            className = match.groupValues[1],
            id = match.groupValues[2],
            width = match.groupValues[3].toInt(),
            height = match.groupValues[4].toInt(),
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
            match.groupValues[1].toInt(),
            match.groupValues[2].toInt(),
            match.groupValues[3].toInt(),
            match.groupValues[4].toInt()
        )
    }

    private fun buildTree(fixture: Fixture, context: Context): Built {
        val viewByNode = IdentityHashMap<TreeNode, View>()
        val root = createView(fixture.root, context, viewByNode)
        layoutNode(fixture.root, root, 0, 0)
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
        val x: Int?,
        val y: Int?
    )

    private data class InkHeader(val width: Int, val height: Int)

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
        val surface: String,
        val window: Bounds,
        val battery: Spec?,
        val inkHeader: InkHeader?,
        val root: TreeNode
    )

    private class Built(val root: View, val viewByNode: IdentityHashMap<TreeNode, View>)

    private object FixtureIds {
        private val ids = LinkedHashMap<String, Int>()
        private var next = 0x7f240001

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
        val BOUNDS = Regex("""^(-?\d+),(-?\d+)-(-?\d+),(-?\d+)$""")
        val SPEC = Regex(
            """^(\S+)#(\S+) (\d+)x(\d+) vis=(-?\d+)(?: @(-?\d+),(-?\d+))?$"""
        )
        val INK = Regex("""^(\d+)x(\d+)(?: \((.*)\))?$""")

        fun simpleName(className: String): String =
            className.substringAfterLast('.').substringBefore('$')
    }
}
