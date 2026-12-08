package io.github.kvmy666.duostatusbar.hook.v3.replay

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.Mode
import io.github.kvmy666.duostatusbar.hook.ModeFactory
import io.github.kvmy666.duostatusbar.hook.ModeKeyController
import io.github.kvmy666.duostatusbar.hook.ModuleSettings
import io.github.kvmy666.duostatusbar.hook.v3.FixedResourcesContext
import io.github.kvmy666.duostatusbar.hook.v3.IosV3GatewayHub
import io.github.kvmy666.duostatusbar.hook.v3.IosV3HostGate
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Runtime
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Status
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Surface
import io.github.kvmy666.duostatusbar.hook.v3.NamedResources
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * R39-HOTFIX Wave 2b RED replay: the u1208 Samsung A17 QS GONE-host churn.
 *
 * The fixture is the sanitized, pruned shade-window extract of the SM-S731B 2.2.1 report
 * (`app/src/test/resources/replay/field-u1208`): a dead `common_statusbar_battery_container_internal`
 * (vis=8) inside `keyguard_status_view` (vis=8), plus the real QS battery row
 * `hover_system_icons_container` -> `ComposeView#battery_meter_composable_view` (206x36).
 *
 * The field module attached the GONE stub every ~550 ms (`v3 host create ... count=84..113`) and
 * re-created an extra engine + gateway registrations. This replay drives 200 attach passes over the
 * same tree and requires:
 *  - the GONE stub row is never adopted (0 host creations);
 *  - the real Compose row is adopted at most once, with the same host identity across passes;
 *  - no extra engine survives without a live row;
 *  - the process-wide gateway keeps one registration and refuses nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IosV3QsChurnU1208ReplayTest {

    private val appContext: Context get() = ApplicationProvider.getApplicationContext()

    private var runtime: IosV3Runtime? = null

    @After
    fun tearDown() {
        runCatching { runtime?.stop() }
        runtime = null
        ModeKeyController.resetForTest()
        IosV3HostGate.clear()
        IosV3Status.reset()
        IosV3Status.beta = false
        IosV3Status.publish(emptyMap())
    }

    @Test
    fun `the u1208 Samsung QS GONE stub is never adopted and the Compose row keeps one host`() {
        val text = fixtureText()
        val parsed = parse(text)
        val context = FixedResourcesContext(
            appContext,
            NamedResources(appContext.resources, FixtureIds.snapshot())
        )
        val window = buildTree(parsed, context) as ViewGroup

        val stubRow = checkNotNull(
            findFirstById(window, FixtureIds.existingId(STUB_ROW_ID)) as? ViewGroup
        ) { "fixture must carry the GONE stub row" }
        val hoverRow = checkNotNull(
            findFirstById(window, FixtureIds.existingId(HOVER_ROW_ID)) as? ViewGroup
        ) { "fixture must carry the real QS row" }
        val composeLeaf = checkNotNull(
            findFirstById(window, FixtureIds.existingId(COMPOSE_ID))
        ) { "fixture must carry the Compose battery" }
        assertEquals("the stub row must be GONE", View.GONE, stubRow.visibility)
        assertTrue("the Compose row must not be GONE", hoverRow.visibility != View.GONE)

        IosV3HostGate.clear()
        IosV3HostGate.markInstalledForTest()
        IosV3Status.reset()

        val runtime = enterIos(context, window)
        this.runtime = runtime

        // QS closed: the real QS row is hidden (INVISIBLE is still adoptable, R38-A); the dead stub is
        // GONE. Then QS open: the Compose row is shown.
        hoverRow.visibility = View.INVISIBLE
        runtime.onPanelState(qsExpanded = false, notificationExpanded = true)
        repeat(100) { runtime.attachPass() }

        hoverRow.visibility = View.VISIBLE
        runtime.onPanelState(qsExpanded = true, notificationExpanded = false)
        repeat(100) { runtime.attachPass() }

        // The GONE stub is never a host: the base code adopted it on the first pass.
        assertEquals(
            "a GONE row must never own a host: ${IosV3Status.surfaces}",
            0,
            runtime.hostCreationsForTest(stubRow)
        )

        // The real Compose row owns exactly one host for the whole replay.
        assertEquals(
            "the real QS row must own exactly one host",
            1,
            runtime.hostCreationsForTest(hoverRow)
        )
        assertEquals(
            "a stable row must not be re-attached",
            0,
            runtime.reattachesForTest(hoverRow)
        )
        val engine = runtime.engineForRowForTest(hoverRow)
        assertNotNull("the Compose row must have an engine", engine)
        assertSame(
            "the same host identity must survive 200 passes",
            composeLeaf,
            engine!!.attachedHostForTest()
        )

        // No extra engine may survive without a live row.
        assertTrue(
            "extra engines must be bounded: ${runtime.extraEngineCountForTest()}",
            runtime.extraEngineCountForTest() <= 1
        )

        // One process-wide registration, at most the two SIMs, and no refused duplicate.
        val facts = IosV3GatewayHub.currentFacts()
        assertTrue("receiver registrations: ${facts.line()}", facts.receivers <= 1)
        assertTrue("network registrations: ${facts.line()}", facts.networks <= 1)
        assertTrue("subscriptions registrations: ${facts.line()}", facts.subscriptions <= 1)
        assertTrue("telephony registrations: ${facts.line()}", facts.telephony <= 2)
        assertEquals("no gateway registration may be refused: ${facts.line()}", 0, facts.refused)

        // Only the one real Compose host was created in this replay (per-row counter).
        assertTrue(
            "the replay must create at most one host for the Compose row",
            runtime.hostCreationsForTest(hoverRow) <= 1
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Runtime wiring
    // ---------------------------------------------------------------------------------------------

    /**
     * Enters [Mode.IOS] through the mode key so the engines' `start()` gate passes, then returns the
     * runtime the registered factory built. Production wires the same shape.
     */
    private fun enterIos(context: Context, window: ViewGroup): IosV3Runtime {
        var built: IosV3Runtime? = null
        ModeKeyController.resetForTest()
        ModeKeyController.register(Mode.IOS, ModeFactory { registry ->
            IosV3Runtime(
                context = context,
                registry = registry,
                classLoader = context.classLoader,
                systemUiPackage = "com.android.systemui",
                family = { "samsung" },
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
    // Fixture loading and parsing
    // ---------------------------------------------------------------------------------------------

    private fun fixtureText(): String {
        val url = IosV3QsChurnU1208ReplayTest::class.java.classLoader
            ?.getResource(FIXTURE)
            ?: error("missing classpath fixture $FIXTURE")
        check(url.protocol == "file") { "$FIXTURE is not a filesystem resource: $url" }
        return File(url.toURI()).readText()
    }

    private fun parse(text: String): Fixture {
        var rootClass = ""
        val nodes = mutableListOf<TreeNode>()
        for (line in text.lineSequence()) {
            if (line.isBlank()) continue
            if (line.startsWith("#")) {
                val key = line.removePrefix("#").substringBefore(":").trim()
                if (key == "root") rootClass = line.substringAfter(":", "").trim()
                continue
            }
            val parts = line.split('|')
            require(parts.size == 6) { "node has ${parts.size} fields: $line" }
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
        require(nodes.isNotEmpty()) { "$FIXTURE has no nodes" }
        buildNodeTree(nodes)
        return Fixture(rootClass = rootClass, root = nodes.first())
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
            name.contains("StatusIconContainer") ||
                name.contains("IconContainer") -> StatusIconContainer(context)
            name.endsWith("ComposeView") && !name.endsWith("AndroidComposeView") ->
                ComposeHostView(context)
            name.endsWith("AndroidComposeView") -> AndroidComposeHostView(context)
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

    /** The captured bounds are window-absolute; subtract the parent origin for the live tree. */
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

    private class Fixture(val rootClass: String, val root: TreeNode)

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

    /** A view tree whose stock nodes look attached; the v3 locators ask this explicitly. */
    private open class AttachedGroup(context: Context) : FrameLayout(context) {
        override fun isAttachedToWindow(): Boolean = true
    }

    private class StatusIconContainer(context: Context) : AttachedGroup(context)
    private class ComposeHostView(context: Context) : AttachedGroup(context)
    private class AndroidComposeHostView(context: Context) : AttachedGroup(context)
    private class BatteryMeterView(context: Context) : AttachedGroup(context)
    private class FixtureFrame(context: Context) : AttachedGroup(context)

    private class FixtureImageView(context: Context) : ImageView(context) {
        override fun isAttachedToWindow(): Boolean = true
    }

    private open class FixtureTextView(context: Context) : TextView(context) {
        override fun isAttachedToWindow(): Boolean = true
    }

    private class FixtureLeaf(context: Context) : View(context) {
        override fun isAttachedToWindow(): Boolean = true
    }

    private companion object {
        const val FIXTURE = "replay/field-u1208/u1208-01-t0.txt"
        const val STUB_ROW_ID = "common_statusbar_battery_container_internal"
        const val HOVER_ROW_ID = "hover_system_icons_container"
        const val COMPOSE_ID = "battery_meter_composable_view"

        val BOUNDS = Regex("""^(-?\d+),(-?\d+)-(-?\d+),(-?\d+)$""")

        fun simpleName(className: String): String =
            className.substringAfterLast('.').substringBefore('$')
    }
}
