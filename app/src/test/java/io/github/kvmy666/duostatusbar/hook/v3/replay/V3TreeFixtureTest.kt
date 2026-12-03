package io.github.kvmy666.duostatusbar.hook.v3.replay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R31 lane B: replay the committed v3 tree extracts without any lane A runtime code.
 *
 * The fixtures under `replay/v3/` are produced by `tools/replay-v3.py`.  Each fixture is a
 * sanitized, pruned extract of one real view tree: headers start with `#`, node lines are
 * `depth|class|id|l,t-r,b|vis|alpha`.  Bounds are window-absolute, so the test can rebuild the
 * parent/children by depth and recompute the two facts the v3 identity/hold code depends on:
 *
 * * how many `IosBlockView` instances sit below each row identity (duplicates are counted);
 * * how many battery descendants are actually visible (a 0x0 battery host still counts its child).
 *
 * The phone-v3c keyguard tree is the R31 case: one row identity, two present blocks, and at least
 * one visible battery descendant (the leak the hold rule has to remove).
 */
class V3TreeFixtureTest {

    private data class Bounds(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int
    ) {
        val area: Int get() = maxOf(0, right - left) * maxOf(0, bottom - top)

        fun intersects(other: Bounds): Boolean =
            area > 0 &&
                left < other.right &&
                right > other.left &&
                top < other.bottom &&
                bottom > other.top
    }

    private class Node(
        val depth: Int,
        val className: String,
        val id: String,
        val bounds: Bounds,
        val visibility: Int,
        val alpha: Float
    ) {
        val children = mutableListOf<Node>()
        var parent: Node? = null
    }

    private data class Surface(
        val name: String,
        val rowId: String,
        val rowClass: String,
        val rowInstances: Int,
        val expectedBlocks: Int,
        val presentBlocks: Int,
        val batteryClass: String,
        val batteryId: String,
        val batteryBounds: Bounds?,
        val visibleDescendants: Int,
        val maxVisibleDescendants: Int,
        val candidates: Int
    )

    private data class Fixture(
        val name: String,
        val source: String,
        val sourceId: String,
        val tree: Int,
        val section: String,
        val rootClass: String,
        val window: Bounds,
        val surfaces: List<Surface>,
        val nodes: List<Node>,
        val text: String
    ) {
        val root: Node get() = nodes.first()
    }

    private data class IndexRow(
        val fixture: String,
        val source: String,
        val sourceId: String,
        val tree: Int,
        val surface: String,
        val expectedBlocks: Int,
        val presentBlocks: Int,
        val visibleDescendants: Int,
        val batteryId: String
    )

    private val index: List<IndexRow> by lazy { readIndex() }
    private val fixtures: Map<String, Fixture> by lazy {
        index.map { it.fixture }.distinct().associateWith { name ->
            parseFixture(name, read("replay/v3/$name"))
        }
    }

    @Test
    fun `index and every committed fixture agree`() {
        assertTrue("index is not empty", index.isNotEmpty())
        assertTrue("committed fixture families", fixtures.size >= 12)

        for (row in index) {
            val fixture = fixtures.getValue(row.fixture)
            assertEquals("${row.fixture} source", row.source, fixture.source)
            assertEquals("${row.fixture} source-id", row.sourceId, fixture.sourceId)
            assertEquals("${row.fixture} tree", row.tree, fixture.tree)

            val surface = fixture.surfaces.singleOrNull { it.name == row.surface }
            assertNotNull("${row.fixture} missing surface ${row.surface}", surface)
            surface!!
            assertEquals("${row.fixture}/${row.surface} expected", row.expectedBlocks, surface.expectedBlocks)
            assertEquals("${row.fixture}/${row.surface} present", row.presentBlocks, surface.presentBlocks)
            assertEquals(
                "${row.fixture}/${row.surface} visible descendants",
                row.visibleDescendants,
                surface.visibleDescendants
            )
            assertEquals("${row.fixture}/${row.surface} battery", row.batteryId, surface.batteryId)
        }
    }

    @Test
    fun `every surface block replays through the fixture tree`() {
        for (fixture in fixtures.values) {
            assertEquals("${fixture.name} root", fixture.rootClass, fixture.root.className)
            for (surface in fixture.surfaces) {
                val rows = rows(fixture, surface.name)
                assertEquals(
                    "${fixture.name}/${surface.name} row instances",
                    surface.rowInstances,
                    rows.size
                )
                if (rows.isNotEmpty()) {
                    assertEquals(
                        "${fixture.name}/${surface.name} row id",
                        surface.rowId,
                        rows.first().id
                    )
                }

                val excluded = excludedRowIds(fixture, surface.name)
                val present = rows.sumOf { row ->
                    descendants(row, excluded).count { isBlock(it) }
                }
                assertEquals(
                    "${fixture.name}/${surface.name} present blocks",
                    surface.presentBlocks,
                    present
                )

                val battery = findBattery(fixture, surface, excluded)
                if (surface.batteryId == "-") {
                    assertTrue("${fixture.name}/${surface.name} has no battery node", battery == null)
                } else {
                    assertNotNull("${fixture.name}/${surface.name} battery node", battery)
                    battery!!
                    val visible = visibleDescendants(battery, fixture.window)
                    assertEquals(
                        "${fixture.name}/${surface.name} visible descendants",
                        surface.visibleDescendants,
                        visible
                    )
                    assertTrue(
                        "${fixture.name}/${surface.name} max visible descendants",
                        surface.maxVisibleDescendants >= visible
                    )
                }
            }
        }
    }

    @Test
    fun `phone-v3c keyguard pins one row with two blocks and a visible battery child`() {
        val fixture = fixtures.getValue("v3c-shade.txt")
        val keyguard = fixture.surfaces.single { it.name == "keyguard" }
        assertEquals("keyguard row id", "keyguard_header", keyguard.rowId)
        assertEquals("keyguard row instances", 1, keyguard.rowInstances)
        assertEquals("keyguard expected blocks", 1, keyguard.expectedBlocks)
        assertEquals("keyguard present blocks", 2, keyguard.presentBlocks)
        assertTrue("keyguard visible battery descendants", keyguard.visibleDescendants >= 1)
        assertEquals("keyguard battery", "battery", keyguard.batteryId)

        val qs = fixture.surfaces.single { it.name == "shade+qs" }
        assertEquals("QS row id", "quick_qs_status_icons", qs.rowId)
        assertEquals("QS row instances", 3, qs.rowInstances)
        assertEquals("QS expected blocks", 2, qs.expectedBlocks)
        assertEquals("QS present blocks", 1, qs.presentBlocks)
    }

    @Test
    fun `phone-v3c home and phone-v3b trees keep the committed row counts`() {
        val v3cHome = fixtures.getValue("v3c-home.txt").surfaces.single { it.name == "home" }
        assertEquals("v3c home expected", 1, v3cHome.expectedBlocks)
        assertEquals("v3c home present", 1, v3cHome.presentBlocks)
        assertTrue("v3c home visible battery child", v3cHome.visibleDescendants >= 1)

        val v3bShade = fixtures.getValue("v3b-shade.txt")
        assertEquals("v3b keyguard expected", 1, v3bShade.surfaces.single { it.name == "keyguard" }.expectedBlocks)
        assertEquals("v3b keyguard present", 1, v3bShade.surfaces.single { it.name == "keyguard" }.presentBlocks)
        assertEquals("v3b QS expected", 2, v3bShade.surfaces.single { it.name == "shade+qs" }.expectedBlocks)
        assertEquals("v3b QS present", 1, v3bShade.surfaces.single { it.name == "shade+qs" }.presentBlocks)
        val v3bHome = fixtures.getValue("v3b-home.txt").surfaces.single { it.name == "home" }
        assertEquals("v3b home expected", 1, v3bHome.expectedBlocks)
        assertEquals("v3b home present", 1, v3bHome.presentBlocks)
    }

    @Test
    fun `u1202b set covers several families and a no-battery row`() {
        val names = fixtures.keys
        for (family in listOf("aosp", "samsung", "hyperos", "coloros", "motorola", "nothing", "vivo", "oxygenos")) {
            assertTrue("missing $family fixture", names.any { it.startsWith("u1202b-$family") })
        }
        val noBattery = fixtures.getValue("u1202b-aosp-nobattery.txt")
        val home = noBattery.surfaces.single { it.name == "home" }
        assertEquals("no-battery expected blocks", 0, home.expectedBlocks)
        assertEquals("no-battery battery id", "-", home.batteryId)
    }

    @Test
    fun `fixtures carry no personal values`() {
        for (fixture in fixtures.values) {
            fixture.text.lineSequence().forEachIndexed { lineNumber, line ->
                val where = "${fixture.name}:${lineNumber + 1}"
                assertFalse("$where email", EMAIL.containsMatchIn(line))
                assertFalse("$where home path", line.contains("/home/"))
                assertFalse("$where user message", line.contains("user message", ignoreCase = true))
                assertFalse("$where content description", CONTENT_DESCRIPTION.containsMatchIn(line))
                assertFalse("$where content-description token", CD.containsMatchIn(line))
                assertFalse("$where labelled value", LABELLED.containsMatchIn(line))
                assertFalse("$where build identifier", BUILD_ID.containsMatchIn(line))
                if (!line.startsWith("#")) {
                    assertFalse("$where timestamp", LONG_DIGITS.containsMatchIn(line))
                }
            }
        }
    }

    private fun readIndex(): List<IndexRow> {
        val text = read("replay/v3/index.tsv")
        return text.lineSequence()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .map { line ->
                val parts = line.split('\t')
                check(parts.size == 9) { "index row has ${parts.size} columns: $line" }
                IndexRow(
                    fixture = parts[0],
                    source = parts[1],
                    sourceId = parts[2],
                    tree = parts[3].toInt(),
                    surface = parts[4],
                    expectedBlocks = parts[5].toInt(),
                    presentBlocks = parts[6].toInt(),
                    visibleDescendants = parts[7].toInt(),
                    batteryId = parts[8]
                )
            }
            .toList()
    }

    private fun read(resource: String): String {
        val stream = V3TreeFixtureTest::class.java.classLoader?.getResourceAsStream(resource)
        val input = checkNotNull(stream) { "missing test resource: $resource" }
        return input.bufferedReader().use { it.readText() }
    }

    private fun parseFixture(name: String, text: String): Fixture {
        var source = ""
        var sourceId = ""
        var tree = -1
        var section = ""
        var rootClass = ""
        var window: Bounds? = null
        val surfaces = mutableListOf<Surface>()
        var current: SurfaceBuilder? = null
        val nodes = mutableListOf<Node>()

        for (line in text.lineSequence()) {
            if (line.isBlank()) continue
            if (line.startsWith("#")) {
                val key = line.removePrefix("#").substringBefore(":").trim()
                val value = line.substringAfter(":", "").trim()
                when (key) {
                    "source" -> source = value
                    "source-id" -> sourceId = value
                    "tree" -> tree = value.toInt()
                    "section" -> section = value
                    "root" -> rootClass = value
                    "window" -> window = parseBounds(value)
                    "surface" -> {
                        current?.let { surfaces += it.build() }
                        current = SurfaceBuilder(value)
                    }
                    "row_id" -> current?.rowId = value
                    "row_class" -> current?.rowClass = value
                    "row_instances" -> current?.rowInstances = value.toInt()
                    "expected_blocks" -> current?.expectedBlocks = value.toInt()
                    "present_blocks" -> current?.presentBlocks = value.toInt()
                    "battery_class" -> current?.batteryClass = value
                    "battery_id" -> current?.batteryId = value
                    "battery_bounds" -> current?.batteryBounds = parseBoundsOrNull(value)
                    "visible_descendants" -> current?.visibleDescendants = value.toInt()
                    "max_visible_descendants" -> current?.maxVisibleDescendants = value.toInt()
                    "candidates" -> current?.candidates = value.toInt()
                }
                continue
            }
            val parts = line.split('|')
            check(parts.size == 6) { "$name node has ${parts.size} fields: $line" }
            nodes += Node(
                depth = parts[0].toInt(),
                className = parts[1],
                id = parts[2],
                bounds = parseBounds(parts[3]),
                visibility = parts[4].toInt(),
                alpha = parts[5].toFloat()
            )
        }
        current?.let { surfaces += it.build() }
        check(nodes.isNotEmpty()) { "$name has no nodes" }
        buildTree(nodes)
        return Fixture(
            name = name,
            source = source,
            sourceId = sourceId,
            tree = tree,
            section = section,
            rootClass = rootClass,
            window = checkNotNull(window) { "$name missing # window" },
            surfaces = surfaces,
            nodes = nodes,
            text = text
        )
    }

    private fun buildTree(nodes: List<Node>) {
        val stack = mutableListOf<Node>()
        for (node in nodes) {
            while (stack.isNotEmpty() && stack.last().depth >= node.depth) {
                stack.removeAt(stack.lastIndex)
            }
            val parent = stack.lastOrNull()
            node.parent = parent
            parent?.children?.add(node)
            stack += node
        }
    }

    private fun rows(fixture: Fixture, surface: String): List<Node> = when (surface) {
        "home" -> fixture.nodes.filter { it.id == "status_bar" }
        "keyguard" -> fixture.nodes.filter { it.id == "keyguard_header" }
            .ifEmpty { fixture.nodes.filter { it.id == "status_icon_area" } }
        "shade+qs" -> fixture.nodes.filter { it.id == "quick_qs_status_icons" }
            .ifEmpty { fixture.nodes.filter { it.id == "shade_header_system_icons" } }
        else -> emptyList()
    }

    private fun excludedRowIds(fixture: Fixture, surface: String): Set<String> {
        val out = mutableSetOf<String>()
        for (other in listOf("home", "keyguard", "shade+qs")) {
            if (other == surface) continue
            out += rows(fixture, other).map { it.id }
        }
        if (surface == "home") out += "status_icon_area"
        return out
    }

    private fun descendants(node: Node, excluded: Set<String>): List<Node> {
        val out = mutableListOf<Node>()
        fun walk(current: Node) {
            for (child in current.children) {
                if (child.id in excluded) continue
                out += child
                walk(child)
            }
        }
        walk(node)
        return out
    }

    private fun isBlock(node: Node): Boolean =
        node.className == "IosBlockView" || node.className.endsWith(".IosBlockView")

    private fun visibleDescendants(node: Node, window: Bounds): Int =
        descendants(node, emptySet()).count { child ->
            child.visibility == 0 &&
                child.alpha > 0f &&
                child.bounds.area > 0 &&
                child.bounds.intersects(window)
        }

    private fun findBattery(fixture: Fixture, surface: Surface, excluded: Set<String>): Node? {
        if (surface.batteryId == "-") return null
        val wanted = surface.batteryBounds
        return rows(fixture, surface.name)
            .asSequence()
            .flatMap { descendants(it, excluded).asSequence() }
            .firstOrNull { node ->
                node.className == surface.batteryClass &&
                    node.id == surface.batteryId &&
                    (wanted == null || node.bounds == wanted)
            }
    }

    private fun parseBoundsOrNull(value: String): Bounds? =
        if (value == "-") null else parseBounds(value)

    private fun parseBounds(value: String): Bounds {
        val match = checkNotNull(BOUNDS.matchEntire(value)) { "bad bounds: $value" }
        return Bounds(
            left = match.groupValues[1].toInt(),
            top = match.groupValues[2].toInt(),
            right = match.groupValues[3].toInt(),
            bottom = match.groupValues[4].toInt()
        )
    }

    private class SurfaceBuilder(private val name: String) {
        var rowId: String = "-"
        var rowClass: String = "-"
        var rowInstances: Int = 0
        var expectedBlocks: Int = 0
        var presentBlocks: Int = 0
        var batteryClass: String = "-"
        var batteryId: String = "-"
        var batteryBounds: Bounds? = null
        var visibleDescendants: Int = 0
        var maxVisibleDescendants: Int = 0
        var candidates: Int = 0

        fun build(): Surface = Surface(
            name = name,
            rowId = rowId,
            rowClass = rowClass,
            rowInstances = rowInstances,
            expectedBlocks = expectedBlocks,
            presentBlocks = presentBlocks,
            batteryClass = batteryClass,
            batteryId = batteryId,
            batteryBounds = batteryBounds,
            visibleDescendants = visibleDescendants,
            maxVisibleDescendants = maxVisibleDescendants,
            candidates = candidates
        )
    }

    private companion object {
        val BOUNDS = Regex("""^(-?\d+),(-?\d+)-(-?\d+),(-?\d+)$""")
        val EMAIL = Regex("""[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}""")
        val LONG_DIGITS = Regex("""\b\d{7,}\b""")
        val CONTENT_DESCRIPTION = Regex("""(?i)contentDescription\s*[=:]""")
        val CD = Regex("""\bcd\s*[=:]""")
        val LABELLED = Regex(
            """(?i)\b(ssid|wifi_ssid|carriername|carrier_name|carrier|operator|accountname|account""" +
                """|imei|iccid|imsi|phone)\s*[=:]"""
        )
        val BUILD_ID = Regex("""(?i)\b(MODEL|BRAND|DEVICE|PRODUCT|SERIAL|SERIALNO)\s*=""")
    }
}
