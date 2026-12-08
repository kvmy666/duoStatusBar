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
import io.github.kvmy666.duostatusbar.hook.v3.IosV3HostPolicy
import io.github.kvmy666.duostatusbar.hook.v3.IosV3NodeNames
import io.github.kvmy666.duostatusbar.hook.v3.NamedResources
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.IdentityHashMap
import kotlin.math.abs

/**
 * R41-A field replay: run the one production host locator over the 36 u1209 field trees.
 *
 * Each fixture is the sanitized `view tree (...)` extract of one report/surface
 * (`app/src/test/resources/replay/field-u1209`). The test rebuilds a synthetic tree with the captured
 * class shape, ids, measured boxes, visibility and alpha, lays it out window-absolute-minus-parent (the
 * same replay the u1207 test uses), then calls the **production** [HostLocator]/[HostSize]. The only
 * arithmetic the test writes itself is the U2 seat oracle (design §3) and the absolute-top band check.
 *
 * Per fixture it proves:
 *  - A: one host per surface; shade+QS get two distinct hosts only when two live inked rows exist;
 *  - B: adoption — no GONE ancestor above the chosen node, a measured row, inked when any ink exists;
 *  - C: U2 ink = battery width minus a narrower visible percentage, and the 100 % seat;
 *  - D: U1 cap comes from the host row when the capture root is 1 px, and the 50/100/200 % seats rise;
 *  - E: U4 Compose#battery_composable_view beats BatteryBarController#battery_bar (u1209-18);
 *  - F: U7 the visible Compose#battery_meter_composable_view beats the dead classic (u1209-19/20).
 *
 * The table is printed and written to `build/reports/r41/u1209-locator.tsv`; every violation is
 * accumulated so the whole matrix is written before the single failure.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class U1209LocatorReplayTest {

    private val appContext: Context get() = ApplicationProvider.getApplicationContext()
    private val violations = mutableListOf<String>()

    @Test
    fun `u1209 field replay adopts one measured host per surface`() {
        val texts = fixtureTexts()
        if (texts.isEmpty()) fail("no field-u1209 replay fixtures found")

        // Parse every fixture first: this registers all synthetic ids before NamedResources is built.
        val fixtures = texts.map { (name, text) -> parseFixture(name, text) }
        val context = FixedResourcesContext(
            appContext,
            NamedResources(appContext.resources, FixtureIds.snapshot())
        )

        val cells = mutableListOf<Cell>()
        for (fixture in fixtures) {
            val start = violations.size
            val built = buildTree(fixture, context)
            val cell = when (fixture.surface) {
                "home", "keyguard" -> replaySingle(fixture, built)
                "shade+qs" -> replayShade(fixture, built)
                else -> {
                    violations += "${fixture.name}: unknown surface '${fixture.surface}'"
                    Cell(fixture.source, fixture.surface, 0, "-", "-", 0, 0)
                }
            }
            cell.result = if (violations.size == start) "pass" else {
                violations.drop(start).joinToString("; ").replace('\t', ' ')
            }
            cells += cell
        }

        // U1 synthetic edge: root 1 px + host row 1 px is unknown, never a 1 px cover cap.
        checkTinyCap()

        val report = writeMatrix(cells)
        printTable(cells)

        println(
            "R41-A u1209 locator replay: fixtures=${fixtures.size} cells=${cells.size} " +
                "violations=${violations.size} tsv=${report.absolutePath}"
        )

        if (violations.isNotEmpty()) {
            val shown = violations.take(120).joinToString("\n  - ", prefix = "\n  - ")
            val more = if (violations.size > 120) "\n  ... ${violations.size - 120} more" else ""
            fail("${violations.size} u1209 locator replay violation(s):$shown$more")
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Home / keyguard
    // ---------------------------------------------------------------------------------------------

    private fun replaySingle(fixture: Fixture, built: Built): Cell {
        val root = built.root
        val surface = if (fixture.surface == "home") HostSurface.HOME else HostSurface.KEYGUARD
        val ranked = HostLocator.ranked(root)
        val choice = HostLocator.locate(surface, root)
        val label = "${fixture.name}/${fixture.surface}"

        if (choice == null) {
            violations += "$label: locate returned no host (ranked=${ranked.size})"
            return Cell(fixture.source, fixture.surface, ranked.size, "-", "-", 0, 0)
        }
        // A: exactly one host from locate, and it is the top-ranked candidate.
        val first = ranked.firstOrNull()
        if (first == null || first.row !== choice.row || first.node.view !== choice.node.view) {
            violations += "$label: locate is not ranked.first (ranked=${ranked.size})"
        }
        checkAdoption(choice, root, ranked, label)

        if (surface == HostSurface.HOME) {
            checkHomeInkOracle(fixture, built, choice, label)
            if (U1_HOME.matches(fixture.name)) checkU1(fixture, choice, label)
            if (fixture.name == "u1209-18-home.txt") checkU4(choice, label)
        }

        return Cell(
            fixture.source,
            fixture.surface,
            ranked.size,
            chosenOf(choice),
            inkOf(choice),
            choice.capPx,
            HostSize.sidePx(choice.ink.widthPx, 100, DuoPrefs.DESIGN_OLD, choice.capPx),
            headerInkOf(fixture)
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Shade + QS
    // ---------------------------------------------------------------------------------------------

    private fun replayShade(fixture: Fixture, built: Built): Cell {
        val root = built.root
        val label = "${fixture.name}/shade"
        val ranked = HostLocator.ranked(root)
        val shade = HostLocator.locate(HostSurface.SHADE, root)
        if (shade == null) {
            violations += "$label: locate(SHADE) returned no host (ranked=${ranked.size})"
            return Cell(fixture.source, fixture.surface, ranked.size, "-", "-", 0, 0)
        }
        checkAdoption(shade, root, ranked, label)

        // "live inked" = survives adoption and really draws: a GONE ancestor above the node means the
        // vendor laid it out but never draws it (the U7 dead classic).
        val liveInked = ranked.filter {
            it.ink.widthPx > 0 &&
                !IosV3HostPolicy.hasGoneAncestor(it.node.view.parent as? View ?: it.row, root)
        }

        val qs = HostLocator.locate(HostSurface.QS, root, excludeRows = setOf(shade.row))
        if (liveInked.size >= 2) {
            if (qs == null || qs.ink.widthPx <= 0) {
                violations += "$label: ${liveInked.size} live inked rows but QS has no inked host"
            } else {
                if (qs.row === shade.row) {
                    violations += "$label: two live inked rows must give two distinct hosts, got one"
                }
                checkAdoption(qs, root, HostLocator.ranked(root, excludeRows = setOf(shade.row)), "$label/qs")
            }
        } else if (qs != null && qs.ink.widthPx > 0 && qs.row !== shade.row) {
            violations += "$label: only one live inked row, but QS chose a second host ${chosenOf(qs)}"
        }

        if (fixture.name == "u1209-19-shade-qs.txt" || fixture.name == "u1209-20-shade-qs.txt") {
            checkU7(shade, label)
        }

        return Cell(
            fixture.source,
            fixture.surface,
            ranked.size,
            chosenOf(shade),
            inkOf(shade),
            shade.capPx,
            HostSize.sidePx(shade.ink.widthPx, 100, DuoPrefs.DESIGN_OLD, shade.capPx)
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Assertion B — adoption
    // ---------------------------------------------------------------------------------------------

    private fun checkAdoption(
        choice: HostChoice,
        root: View,
        ranked: List<HostChoice>,
        label: String
    ) {
        if (IosV3HostPolicy.hasGoneAncestor(choice.row, root)) {
            violations += "$label: chosen row is under a GONE ancestor"
        }
        if (IosV3HostPolicy.hasGoneAncestor(choice.node.view.parent as? View ?: choice.row, root)) {
            violations += "$label: chosen ${chosenOf(choice)} sits under a GONE ancestor"
        }
        if (choice.row.width <= 0 || choice.row.height <= 0) {
            violations += "$label: chosen row ${choice.row.width}x${choice.row.height} is not measured"
        }
        if (ranked.any { it.ink.widthPx > 0 } && choice.ink.widthPx <= 0) {
            violations += "$label: ink exists but chosen ${chosenOf(choice)} has zero ink"
        }
        // Design §2 rule 4: a status-bar/header host never lives in the lower two-thirds of a window
        // tall enough for thirds. Same degeneracy gate the locator uses (root at least 3x the row).
        if (root.height >= HostSize.MIN_SIDE_PX && root.height >= 3 * choice.row.height) {
            val absoluteTop = topInRoot(choice.row, root)
            if (absoluteTop > root.height / 3) {
                violations += "$label: chosen row top=$absoluteTop is outside the top band " +
                    "(root=${root.height})"
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Assertion C — U2 ink and seat oracle
    // ---------------------------------------------------------------------------------------------

    private fun checkHomeInkOracle(fixture: Fixture, built: Built, choice: HostChoice, label: String) {
        val battery = fixture.battery ?: return
        val batteryNode = findNode(fixture.root) { matches(it, battery) }
        if (batteryNode == null) {
            violations += "$label: # battery header does not match a fixture node"
            return
        }
        val batteryView = built.viewByNode[batteryNode]
        if (batteryView == null) {
            violations += "$label: battery node was not built"
            return
        }

        // Verify the header percentage, when it claims a visible text, is a real descendant.
        val percent = fixture.percent
        val usablePercent = percent != null &&
            percent.visibility == 0 &&
            percent.width > 0 &&
            percent.height > 0 &&
            isPercentage(percent)
        if (usablePercent) {
            val descendant = findNode(batteryNode) { isPercentage(it) && it.id == percent!!.id }
            if (descendant == null) {
                violations += "$label: # percent ${percent!!.className}#${percent.id} is not a " +
                    "descendant of ${battery.className}#${battery.id}"
            }
        }

        // U2 fixtures pin the measured ink in the raw tree (# ink:); assert both axes and the seat
        // from that raw fact. The ink is the glyph child (battery_image / battery_icon_view / …),
        // never node-minus-percentage when the percentage overlays most of the view.
        val headerInk = fixture.inkHeader
        if (headerInk != null) {
            if (choice.node.view !== batteryView) {
                violations += "$label: expected the header battery ${battery.className}#${battery.id} " +
                    "as host, got ${chosenOf(choice)}"
            } else {
                if (abs(choice.ink.widthPx - headerInk.width) > 1) {
                    violations += "$label: ink width=${choice.ink.widthPx} " +
                        "expected=${headerInk.width} (${headerInk.label})"
                }
                if (abs(choice.ink.heightPx - headerInk.height) > 1) {
                    violations += "$label: ink height=${choice.ink.heightPx} " +
                        "expected=${headerInk.height} (${headerInk.label})"
                }
            }
            if (headerInk.width > 0) {
                val cap = if (choice.capPx >= HostSize.MIN_SIDE_PX) choice.capPx else Int.MAX_VALUE
                val expectedSide = (headerInk.width * 0.9286f)
                    .toInt()
                    .coerceAtMost(cap)
                    .coerceAtLeast(HostSize.MIN_SIDE_PX)
                val side = HostSize.sidePx(headerInk.width, 100, DuoPrefs.DESIGN_OLD, choice.capPx)
                if (abs(side - expectedSide) > 1) {
                    violations += "$label: side100=$side expected=$expectedSide " +
                        "(headerInk=${headerInk.width} cap=${choice.capPx})"
                }
            }
            return
        }

        // No # ink header: U1 fixtures (dead 0x0 battery, chosen vendor Compose) are covered by D.
        if (choice.node.view !== batteryView) {
            if (!U1_HOME.matches(fixture.name)) {
                violations += "$label: expected the header battery ${battery.className}#${battery.id} " +
                    "as host, got ${chosenOf(choice)}"
            }
            return
        }

        val expectedInk = if (usablePercent && percent!!.width < battery.width) {
            battery.width - percent.width
        } else {
            battery.width
        }
        if (abs(choice.ink.widthPx - expectedInk) > 1) {
            violations += "$label: ink=${choice.ink.widthPx} expected=$expectedInk " +
                "(${battery.className} ${battery.width}x${battery.height})"
        }
        if (expectedInk > 0) {
            val cap = if (choice.capPx >= HostSize.MIN_SIDE_PX) choice.capPx else Int.MAX_VALUE
            val expectedSide = (expectedInk * 0.9286f)
                .toInt()
                .coerceAtMost(cap)
                .coerceAtLeast(HostSize.MIN_SIDE_PX)
            val side = HostSize.sidePx(expectedInk, 100, DuoPrefs.DESIGN_OLD, choice.capPx)
            if (abs(side - expectedSide) > 1) {
                violations += "$label: side100=$side expected=$expectedSide (ink=$expectedInk " +
                    "cap=${choice.capPx})"
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Assertion D — U1 cap and seats
    // ---------------------------------------------------------------------------------------------

    private fun checkU1(fixture: Fixture, choice: HostChoice, label: String) {
        // The dump is the degenerate 1 px capture: the real battery is 0x0, so the production ink at
        // capture is the visible fallback host named by # capture_ink, not the report's earlier base.
        // The runtime keeps the stock bar pending at ink 0/1 and recomputes when the row lays out
        // (DuoRuntimeTest `a pending U1 row recovers...`); the recorded duoBase below is the last
        // measured production base, so the 50/100/200 % monotonic checks still apply to it.
        val capture = fixture.captureInk
        if (capture == null) {
            violations += "$label: # capture_ink header missing"
        } else {
            if (abs(choice.ink.widthPx - capture.width) > 1) {
                violations += "$label: capture ink width=${choice.ink.widthPx} " +
                    "expected=${capture.width} (${capture.label})"
            }
            if (abs(choice.ink.heightPx - capture.height) > 1) {
                violations += "$label: capture ink height=${choice.ink.heightPx} " +
                    "expected=${capture.height} (${capture.label})"
            }
        }
        val rowHeight = fixture.row?.height ?: run {
            violations += "$label: # row header missing"
            return
        }
        if (choice.capPx != rowHeight) {
            violations += "$label: cap=${choice.capPx} expected row height=$rowHeight"
        }
        if (choice.capPx < HostSize.MIN_SIDE_PX) {
            violations += "$label: cap=${choice.capPx} is below the minimum side"
        }
        val base = fixture.duoBase ?: return
        val cap = choice.capPx
        val s50 = HostSize.sidePx(base, 50, DuoPrefs.DESIGN_OLD, cap)
        val s100 = HostSize.sidePx(base, 100, DuoPrefs.DESIGN_OLD, cap)
        val s200 = HostSize.sidePx(base, 200, DuoPrefs.DESIGN_OLD, cap)
        if (s100 < HostSize.MIN_SIDE_PX) violations += "$label: 100 % side=$s100 < 15"
        if (HostSize.heightPx(s100) < HostSize.MIN_HEIGHT_PX) {
            violations += "$label: height(side100=$s100)=${HostSize.heightPx(s100)} < 17"
        }
        if (s200 != cap) violations += "$label: 200 % side=$s200 != cap=$cap"
        if (s50 > s100 || s100 > s200) violations += "$label: seats not rising 50=$s50 100=$s100 200=$s200"
        if (s100 < cap && s50 >= s100) violations += "$label: seats flat below cap 50=$s50 100=$s100"
        if (s100 < cap && s200 < cap) violations += "$label: 200 % side=$s200 does not reach cap=$cap"
    }

    private fun checkTinyCap() {
        val root = StandFrame(appContext)
        val row = StandFrame(appContext)
        val battery = StandBatteryMeterView(appContext)
        row.addView(battery)
        root.addView(row)
        place(root, 0, 0, 100, 1)
        place(row, 0, 0, 100, 1)
        place(battery, 0, 0, 0, 0)

        val choice = HostLocator.locate(HostSurface.HOME, root)
        if (choice == null) {
            violations += "tiny cap synthetic: locate returned no host"
            return
        }
        if (choice.capPx != 0) {
            violations += "tiny cap synthetic: cap=${choice.capPx}, expected 0 (unknown), never 1"
        }
        if (choice.capRow != null) {
            violations += "tiny cap synthetic: capRow set for an unknown cap"
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Assertion E / F — U4 and U7
    // ---------------------------------------------------------------------------------------------

    private fun checkU4(choice: HostChoice, label: String) {
        val type = IosV3NodeNames.typeName(choice.node.view)
        val id = IosV3NodeNames.idName(choice.node.view)
        if (!type.contains("ComposeView") || id != "battery_composable_view") {
            violations += "$label: U4 expected ComposeView#battery_composable_view, got $type#$id"
        }
    }

    private fun checkU7(choice: HostChoice, label: String) {
        val type = IosV3NodeNames.typeName(choice.node.view)
        val id = IosV3NodeNames.idName(choice.node.view)
        if (!type.contains("ComposeView") || id != "battery_meter_composable_view") {
            violations += "$label: U7 expected ComposeView#battery_meter_composable_view, got $type#$id"
        }
        if (choice.ink.widthPx <= 0) {
            violations += "$label: U7 visible Compose must have real ink"
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Fixture loading and parsing
    // ---------------------------------------------------------------------------------------------

    private fun fixtureTexts(): List<Pair<String, String>> {
        val url = U1209LocatorReplayTest::class.java.classLoader
            ?.getResource("replay/field-u1209")
            ?: error("missing classpath fixture directory replay/field-u1209")
        check(url.protocol == "file") { "replay/field-u1209 is not a filesystem directory: $url" }
        val dir = File(url.toURI())
        // index.tsv is the fixture list; the raw *.txt glob also picks up flood-worst.txt (the log-flood
        // fixture consumed by LogDedupeFloodTest), which is not a view tree, so prefer the index.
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
        var percent: Spec? = null
        var row: Spec? = null
        val otherBatteries = mutableListOf<Spec>()
        var duoBase: Int? = null
        var duoCap: Int? = null
        var inkHeader: InkHeader? = null
        var captureInk: InkHeader? = null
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
                    "percent" -> percent = parseSpec(value)
                    "row" -> row = parseSpec(value)
                    "other_battery" -> parseSpec(value)?.let { otherBatteries += it }
                    "duo_size" -> {
                        duoBase = Regex("base=(\\d+)").find(value)?.groupValues?.get(1)?.toIntOrNull()
                        duoCap = Regex("cap=(\\d+)").find(value)?.groupValues?.get(1)?.toIntOrNull()
                    }
                    "ink" -> inkHeader = parseInk(value)
                    "capture_ink" -> captureInk = parseInk(value)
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
            source = source,
            surface = surface,
            window = checkNotNull(window) { "$name missing # window" },
            battery = battery,
            percent = percent,
            row = row,
            otherBatteries = otherBatteries,
            duoBase = duoBase,
            duoCap = duoCap,
            inkHeader = inkHeader,
            captureInk = captureInk,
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
    // View tree construction (same replay as V3FieldU1207ReplayTest)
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

    /**
     * Stand-ins preserve the shape tokens production matches:
     *  - a `*Battery*` (not Container) class becomes a battery-like leaf whose simple name contains a
     *    `BATTERY_CLASS_TOKENS` entry;
     *  - a `*Battery*Container` keeps both tokens so [io.github.kvmy666.duostatusbar.hook.v3.IosV3BatteryFinder.isBatteryContainer]
     *    resolves the row the same way the vendor class does;
     *  - an icon-container class keeps an `IconContainer` token so the icon row is recognised;
     *  - ComposeView / AndroidComposeView / ImageView / TextView keep their shapes.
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

    private fun place(view: View, left: Int, top: Int, width: Int, height: Int) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        view.layout(left, top, left + width, top + height)
    }

    // ---------------------------------------------------------------------------------------------
    // Tree queries and shared helpers
    // ---------------------------------------------------------------------------------------------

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

    private fun isPercentage(node: TreeNode): Boolean =
        node.className.lowercase().contains("percent") || node.id.lowercase().contains("percent")

    private fun isPercentage(spec: Spec): Boolean =
        spec.className.lowercase().contains("percent") || spec.id.lowercase().contains("percent")

    private fun topInRoot(view: View, root: View): Int {
        var top = 0
        var node: View? = view
        var depth = 0
        while (node != null && depth < 48) {
            top += node.top
            if (node === root) break
            node = node.parent as? View
            depth++
        }
        return top
    }

    private fun chosenOf(choice: HostChoice): String =
        IosV3NodeNames.typeName(choice.node.view) + "#" + IosV3NodeNames.idName(choice.node.view)

    private fun inkOf(choice: HostChoice): String = choice.ink.widthPx.toString() + "x" + choice.ink.heightPx

    private fun headerInkOf(fixture: Fixture): String =
        fixture.inkHeader?.let { it.width.toString() + "x" + it.height } ?: "-"

    // ---------------------------------------------------------------------------------------------
    // Report
    // ---------------------------------------------------------------------------------------------

    private fun printTable(cells: List<Cell>) {
        println("R41-A u1209 locator replay (source surface candidates chosen ink headerInk cap side100 result)")
        for (cell in cells) {
            println(
                listOf(
                    cell.source, cell.surface, cell.candidates.toString(), cell.chosen,
                    cell.ink, cell.headerInk, cell.cap.toString(), cell.side100.toString(), cell.result
                ).joinToString("\t")
            )
        }
    }

    private fun writeMatrix(cells: List<Cell>): File {
        val file = File(projectRoot(), "build/reports/r41/u1209-locator.tsv")
        file.parentFile?.mkdirs()
        val lines = ArrayList<String>(cells.size + 1)
        lines += "source\tsurface\tcandidates\tchosen\tink\theader_ink\tcap\tside100\tresult"
        for (cell in cells) {
            lines += listOf(
                cell.source, cell.surface, cell.candidates.toString(), cell.chosen.replace('\t', ' '),
                cell.ink, cell.headerInk, cell.cap.toString(), cell.side100.toString(),
                cell.result.replace('\t', ' ').replace('\n', ' ')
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

    private data class Spec(
        val className: String,
        val id: String,
        val width: Int,
        val height: Int,
        val visibility: Int,
        val x: Int?,
        val y: Int?
    )

    /** The measured ink the raw tree shows for a U2 battery, with the child that draws it. */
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
        val battery: Spec?,
        val percent: Spec?,
        val row: Spec?,
        val otherBatteries: List<Spec>,
        val duoBase: Int?,
        val duoCap: Int?,
        val inkHeader: InkHeader?,
        val captureInk: InkHeader?,
        val root: TreeNode
    )

    private class Built(val root: View, val viewByNode: IdentityHashMap<TreeNode, View>)

    private class Cell(
        val source: String,
        val surface: String,
        val candidates: Int,
        val chosen: String,
        val ink: String,
        val cap: Int,
        val side100: Int,
        val headerInk: String = "-"
    ) {
        var result: String = ""
    }

    private object FixtureIds {
        private val ids = LinkedHashMap<String, Int>()
        private var next = 0x7f210001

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
        val U1_HOME = Regex("""u1209-0[1-5]-home\.txt""")

        val BOUNDS = Regex("""^(-?\d+),(-?\d+)-(-?\d+),(-?\d+)$""")
        val SPEC = Regex(
            """^(\S+)#(\S+) (\d+)x(\d+) vis=(-?\d+)(?: @(-?\d+),(-?\d+))?$"""
        )
        val INK = Regex("""^(\d+)x(\d+)(?: \((.*)\))?$""")

        fun simpleName(className: String): String =
            className.substringAfterLast('.').substringBefore('$')
    }
}
