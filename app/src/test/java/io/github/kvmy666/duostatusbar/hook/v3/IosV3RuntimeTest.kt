package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.ActiveRegistry
import io.github.kvmy666.duostatusbar.hook.Mode
import io.github.kvmy666.duostatusbar.hook.ModeFactory
import io.github.kvmy666.duostatusbar.hook.ModeKeyController
import io.github.kvmy666.duostatusbar.hook.ModuleSettings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

// R31d fix 1: the measured ids of the simple-QS shade copy, answered by a fixture context so the
// production entry names (not generated Robolectric ones) drive the locator and the birth watcher.
private const val BIRTH_SIMPLE_QS_ID = 0x7f0a0d01
private const val BIRTH_SIMPLE_CONTAINER_ID = 0x7f0a0d02
private const val BIRTH_HEADER_CONTAINER_ID = 0x7f0a0d03
private const val BIRTH_QUICK_QS_ID = 0x7f0a0d04
private const val BIRTH_SYSTEM_ICONS_ID = 0x7f0a0d05

/**
 * R29 production runtime: four engines start only inside IOS, the QS surface refuses a null or
 * shade-shared root, live settings move an attached block, and the master key leaves no label or view
 * behind on the production-shaped factory.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IosV3RuntimeTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private var runtime: IosV3Runtime? = null
    private var registry: ActiveRegistry? = null

    @After
    fun tearDown() {
        runCatching { runtime?.stop() }
        runtime = null
        registry = null
        IosV3BirthWatcher.resetForTest()
        IosV3Status.reset()
        // reset() deliberately keeps the persisted beta; tests must not leak it into the next one.
        IosV3Status.beta = false
        IosV3Status.publish(emptyMap())
        ModeKeyController.resetForTest()
        L.clearRecentForTest()
    }

    private fun settings(beta: Boolean = true): ModuleSettings =
        ModuleSettings.DEFAULT.copy(iosMode = true, iosV3Beta = beta)

    /** A stock Wi-Fi ink source: R31 refuses to attach when no stock ink is measurable. */
    private class RuntimeWifiView(context: Context) : FrameLayout(context)

    /**
     * Distinct root shapes so the structural identity chain differs: two anonymous `FrameLayout`s with
     * no parent/id would share the chain `FrameLayout#-`, which is not the production tree.
     */
    private class ShadeRoot(context: Context) : FrameLayout(context)
    private class QsRoot(context: Context) : FrameLayout(context)

    private fun stockWifi(inkPx: Int = 38, boxPx: Int = 63): RuntimeWifiView {
        val image = ImageView(context).apply {
            setImageDrawable(
                BitmapDrawable(
                    context.resources,
                    Bitmap.createBitmap(1, inkPx, Bitmap.Config.ARGB_8888)
                )
            )
            layoutParams = FrameLayout.LayoutParams(20, boxPx)
            layout(0, 0, 20, boxPx)
        }
        return RuntimeWifiView(context).apply {
            addView(image)
            layoutParams = LinearLayout.LayoutParams(20, boxPx)
            measure(
                View.MeasureSpec.makeMeasureSpec(20, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(boxPx, View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, 20, boxPx)
        }
    }

    private fun row(): LinearLayout {
        val row = LinearLayout(context).apply { gravity = Gravity.RIGHT }
        val battery = BatteryMeterView(context)
        val data = View(context).apply { tag = "mobile_type" }
        row.addView(StatusIconContainer(context))
        row.addView(battery)
        row.addView(data)
        // Appended last so `getChildAt(1)` stays the battery, as the cached-anchor test assumes.
        val wifi = stockWifi()
        row.addView(wifi)
        row.layout(0, 0, 125, 53)
        row.getChildAt(0).layout(0, 0, 53, 53)
        battery.layout(0, 0, 64, 53)
        data.layout(0, 0, 8, 8)
        // A direct layout keeps the stock ink measurable even before a real measure pass.
        wifi.layout(0, 0, 20, 63)
        return row
    }

    /**
     * Two classic batteries in one row. With two roots over this row, the first surface hides the first
     * battery; the second surface still finds the visible second battery in the same row, so the row
     * identity (not the node identity) is what dedupes the block.
     */
    private fun twoBatteryRow(): LinearLayout {
        val row = LinearLayout(context).apply { gravity = Gravity.RIGHT }
        val first = BatteryMeterView(context)
        val second = BatteryMeterView(context)
        row.addView(StatusIconContainer(context))
        row.addView(first)
        row.addView(second)
        row.addView(stockWifi())
        row.layout(0, 0, 160, 53)
        row.getChildAt(0).layout(0, 0, 53, 53)
        first.layout(0, 0, 64, 53)
        second.layout(0, 0, 64, 53)
        row.getChildAt(3).layout(0, 0, 20, 63)
        return row
    }

    private fun count(text: String, needle: String): Int {
        var n = 0
        var i = text.indexOf(needle)
        while (i >= 0) {
            n++
            i = text.indexOf(needle, i + needle.length)
        }
        return n
    }

    private fun build(
        registry: ActiveRegistry,
        roots: Map<IosV3Surface, ViewGroup?>,
        beta: Boolean = true
    ): IosV3Runtime {
        val runtime = IosV3Runtime(
            context = context,
            registry = registry,
            classLoader = context.classLoader,
            systemUiPackage = "com.android.systemui",
            family = { "oxygenos" },
            rootFor = { surface -> roots[surface] },
            settings = { settings(beta) },
            beta = { beta },
            clockId = 0
        )
        this.runtime = runtime
        return runtime
    }

    /** The engine's own `start()` requires Mode.IOS; direct-runtime tests must enter the key first. */
    private fun enterIosKey() {
        ModeKeyController.resetForTest()
        ModeKeyController.register(Mode.IOS, ModeFactory {
            object : io.github.kvmy666.duostatusbar.hook.ModeRuntime {
                override val mode = Mode.IOS
                override fun start() = Unit
                override fun stop() = Unit
            }
        })
        assertTrue(ModeKeyController.enter(Mode.IOS).built)
    }

    private fun enterIos(roots: Map<IosV3Surface, ViewGroup?>, beta: Boolean = true) {
        ModeKeyController.resetForTest()
        ModeKeyController.register(Mode.IOS, ModeFactory { fresh ->
            registry = fresh
            build(fresh, roots, beta)
        })
        val proof = ModeKeyController.enter(Mode.IOS)
        assertTrue("the IOS runtime must be built: $proof", proof.built)
    }

    private fun hasBlock(view: View): Boolean {
        if (view is IosBlockView) return true
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                if (hasBlock(view.getChildAt(index))) return true
            }
        }
        return false
    }

    private fun countBlocks(view: View): Int {
        var count = if (view is IosBlockView) 1 else 0
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) count += countBlocks(view.getChildAt(index))
        }
        return count
    }

    @Test
    fun `four engines start only inside ios and stop leaves an empty registry`() {
        val home = row()
        val homeRoot: ViewGroup = home
        val roots = mapOf(
            IosV3Surface.HOME to homeRoot,
            IosV3Surface.KEYGUARD to null,
            IosV3Surface.SHADE to null,
            IosV3Surface.QS to null
        )
        enterIos(roots)

        val runtime = runtime
        assertNotNull(runtime)
        for (surface in listOf(
            IosV3Surface.HOME,
            IosV3Surface.KEYGUARD,
            IosV3Surface.SHADE,
            IosV3Surface.QS
        )) {
            val engine = runtime!!.engineForTest(surface)
            assertNotNull("$surface must own an engine", engine)
            assertTrue("$surface must be started", engine!!.snapshot().active)
        }
        assertTrue(IosV3Status.active)
        assertTrue(hasBlock(home))
        // The runtime publishes the real per-surface status for the diagnostics verdict.
        assertTrue("home must be published as attached", IosV3Status.surfaces["home"]?.attached == true)
        assertEquals(1, IosV3Status.surfaces["home"]?.creations)
        assertTrue("a null root is published unattached", IosV3Status.surfaces["qs"]?.attached == false)

        ModeKeyController.enter(Mode.OFF)

        assertFalse(IosV3Status.active)
        assertTrue("the key's registry must be empty", registry!!.empty)
        assertFalse("the block must be removed", hasBlock(home))
    }

    @Test
    fun `a null qs root logs no battery row`() {
        L.clearRecentForTest()
        enterIos(
            mapOf(
                IosV3Surface.HOME to null,
                IosV3Surface.KEYGUARD to null,
                IosV3Surface.SHADE to null,
                IosV3Surface.QS to null
            )
        )

        assertTrue(
            L.recentText(),
            L.recentText().contains("v3 attach: none surface=qs reason=no_battery_row")
        )
    }

    @Test
    fun `a separate qs root attaches even when the shade attached`() {
        val shadeRoot = ShadeRoot(context)
        val shadeRow = row()
        shadeRoot.addView(shadeRow)
        val qsRoot = QsRoot(context)
        val qsRow = row()
        qsRoot.addView(qsRow)

        enterIos(
            mapOf(
                IosV3Surface.HOME to null,
                IosV3Surface.KEYGUARD to null,
                IosV3Surface.SHADE to shadeRoot,
                IosV3Surface.QS to qsRoot
            )
        )

        assertEquals("the shade row owns one block", 1, countBlocks(shadeRow))
        assertEquals(
            "a QS root with a different battery row must attach normally",
            1,
            countBlocks(qsRow)
        )
        assertTrue(
            "the QS surface is attached, not shared",
            IosV3Status.surfaces["qs"]?.attached == true
        )
    }

    // R31 fix 3: when the shade and QS resolve to the same header, the QS engine owns the one block
    // (QS settings) and the shade engine is skipped, so the row is never doubled.
    @Test
    fun `the same root identity attaches qs and skips shade as shared`() {
        val sharedRoot = FrameLayout(context)
        val shadeRow = row()
        sharedRoot.addView(shadeRow)
        L.clearRecentForTest()

        enterIos(
            mapOf(
                IosV3Surface.HOME to null,
                IosV3Surface.KEYGUARD to null,
                IosV3Surface.SHADE to sharedRoot,
                // The QS root is the very tree that holds the shade row: the one row is shared.
                IosV3Surface.QS to sharedRoot
            )
        )

        assertEquals("the shared row must not be doubled", 1, countBlocks(shadeRow))
        val rt = runtime!!
        val shade = rt.engineForTest(IosV3Surface.SHADE)!!
        assertFalse("the shade engine must not own the shared block", shade.snapshot().attached)
        assertEquals("shared_with_qs", shade.snapshot().reason)
        val qs = rt.engineForTest(IosV3Surface.QS)!!
        assertTrue("the QS engine drives the shared block", qs.snapshot().attached)
        assertTrue(IosV3Status.sharedShadeQs)
        assertTrue(
            L.recentText(),
            L.recentText().contains("v3 header: surface=shade shared=shade+qs")
        )
        assertTrue(L.recentText(), L.recentText().contains("settings=qs"))
    }

    // R31c fix 3 (corrected): a window that only holds the QS row is not a shared shade row. The
    // shade surface must stay stock (`no_shade_battery`), the QS engine owns its own block, and the
    // identity comparison reports `sharedShadeQs=false`.
    @Test
    fun `a shade window with only the qs row is not shared`() {
        val fixtureId = 0x7f0a0b64
        val quickContext = FixedResourcesContext(
            context,
            NamedResources(context.resources, mapOf(fixtureId to "quick_qs_status_icons"))
        )
        val window = FrameLayout(context)
        val quick = AttachedFrameLayout(quickContext).apply { id = fixtureId }
        val battery = BatteryMeterView(quickContext)
        quick.addView(battery)
        window.addView(quick)
        quick.layout(0, 0, 95, 56)
        battery.layout(0, 0, 86, 56)

        val qs = IosV3QuickQsLocator.find(window, fixtureId)
        val shade = IosV3HeaderLocator.shadeRoot(null, window, quickQsId = fixtureId)
        assertNull("the QS row is never a shade fallback", shade)

        enterIos(
            mapOf(
                IosV3Surface.HOME to null,
                IosV3Surface.KEYGUARD to null,
                IosV3Surface.SHADE to shade,
                IosV3Surface.QS to qs
            )
        )

        assertFalse("a QS-only window is not shared", IosV3Status.sharedShadeQs)
        val shadeEngine = runtime!!.engineForTest(IosV3Surface.SHADE)!!
        assertFalse("the shade engine must not own a block", shadeEngine.snapshot().attached)
        assertEquals("no_shade_battery", shadeEngine.snapshot().reason)
    }

    // R31 fix 7 / D1: an unchanged row must not rebuild or reassert on repeated pulls.
    @Test
    fun `twenty attach passes on an unchanged home root create once and never reassert`() {
        val home = row()
        L.clearRecentForTest()
        enterIos(
            mapOf(
                IosV3Surface.HOME to home,
                IosV3Surface.KEYGUARD to null,
                IosV3Surface.SHADE to null,
                IosV3Surface.QS to null
            )
        )
        val runtime = runtime!!
        repeat(20) { runtime.attachPass() }

        val engine = runtime.engineForTest(IosV3Surface.HOME)!!
        assertEquals(1, engine.snapshot().creations)
        assertEquals(1, countBlocks(home))
        val log = L.recentText()
        assertTrue("the attach proof must stay at zero reasserts: $log", log.contains("reasserts=0"))
        assertFalse("no pull may add a reassert: $log", log.contains("reasserts=1"))
    }

    @Test
    fun `a stable qs root provider keeps one creation across passes`() {
        val qsRoot = QsRoot(context)
        val qsRow = row()
        qsRoot.addView(qsRow)
        val runtime = IosV3Runtime(
            context = context,
            registry = ActiveRegistry(),
            classLoader = context.classLoader,
            systemUiPackage = "com.android.systemui",
            family = { "oxygenos" },
            rootFor = { surface -> if (surface == IosV3Surface.QS) qsRoot else null },
            settings = { settings() },
            beta = { true },
            clockId = 0
        )
        this.runtime = runtime
        enterIosKey()
        runtime.start()

        repeat(5) { runtime.attachPass() }

        assertEquals(1, runtime.engineForTest(IosV3Surface.QS)!!.snapshot().creations)
        assertEquals(1, countBlocks(qsRow))
    }

    // Only a detached cached root may create a new block; the cached root is reused while alive.
    @Test
    fun `only a detached cached root allows a second creation`() {
        val parent = FrameLayout(context)
        val rootA = QsRoot(context)
        val rootB = QsRoot(context)
        val rowA = row()
        val rowB = row()
        rootA.addView(rowA)
        rootB.addView(rowB)
        parent.addView(rootA)
        var currentRoot: ViewGroup? = rootA
        val runtime = IosV3Runtime(
            context = context,
            registry = ActiveRegistry(),
            classLoader = context.classLoader,
            systemUiPackage = "com.android.systemui",
            family = { "oxygenos" },
            rootFor = { surface -> if (surface == IosV3Surface.QS) currentRoot else null },
            settings = { settings() },
            beta = { true },
            clockId = 0,
            rootAlive = { it.parent != null }
        )
        this.runtime = runtime
        enterIosKey()
        runtime.start()
        repeat(5) { runtime.attachPass() }
        assertEquals(1, runtime.engineForTest(IosV3Surface.QS)!!.snapshot().creations)

        parent.removeView(rootA)
        parent.addView(rootB)
        currentRoot = rootB
        runtime.attachPass()

        assertEquals(2, runtime.engineForTest(IosV3Surface.QS)!!.snapshot().creations)
        assertEquals(1, countBlocks(rowB))
    }

    // R31 review fix 6: a surface root that disappears must release the stale block instead of
    // leaving listeners/views on a detached tree.
    @Test
    fun `a null surface root releases the attached block as root gone`() {
        val parent = FrameLayout(context)
        val root = FrameLayout(context)
        val homeRow = row()
        root.addView(homeRow)
        parent.addView(root)
        var currentRoot: ViewGroup? = root
        val runtime = IosV3Runtime(
            context = context,
            registry = ActiveRegistry(),
            classLoader = context.classLoader,
            systemUiPackage = "com.android.systemui",
            family = { "oxygenos" },
            rootFor = { surface -> if (surface == IosV3Surface.HOME) currentRoot else null },
            settings = { settings() },
            beta = { true },
            clockId = 0,
            rootAlive = { it.parent != null }
        )
        this.runtime = runtime
        enterIosKey()
        runtime.start()
        val engine = runtime.engineForTest(IosV3Surface.HOME)!!
        assertTrue(engine.snapshot().attached)
        assertEquals(1, countBlocks(homeRow))

        parent.removeView(root)
        currentRoot = null
        runtime.attachPass()

        assertFalse("the stale block must be detached", engine.snapshot().attached)
        assertEquals("root_gone", engine.snapshot().reason)
        assertEquals(0, countBlocks(homeRow))
    }

    // R31 review fix 6: a cached root that detaches and comes back as the same instance is the same
    // row identity, so no second block is created. Only a genuinely new root may create one.
    @Test
    fun `a detaching and reattaching cached root keeps one creation`() {
        val parent = FrameLayout(context)
        val root = FrameLayout(context)
        val homeRow = row()
        root.addView(homeRow)
        parent.addView(root)
        val runtime = IosV3Runtime(
            context = context,
            registry = ActiveRegistry(),
            classLoader = context.classLoader,
            systemUiPackage = "com.android.systemui",
            family = { "oxygenos" },
            rootFor = { surface -> if (surface == IosV3Surface.HOME) root else null },
            settings = { settings() },
            beta = { true },
            clockId = 0,
            rootAlive = { it.parent != null }
        )
        this.runtime = runtime
        enterIosKey()
        runtime.start()
        val engine = runtime.engineForTest(IosV3Surface.HOME)!!
        assertEquals(1, engine.snapshot().creations)

        parent.removeView(root)
        runtime.attachPass()
        parent.addView(root)
        runtime.attachPass()

        assertEquals("the same root instance never creates a second block", 1, engine.snapshot().creations)
        assertEquals(1, countBlocks(homeRow))
    }

    // Fix 4: two structurally distinct headers (a shade header FrameLayout and a QS root) each attach
    // their own block with their own per-surface X.
    @Test
    fun `two distinct headers each use their own placement`() {
        val shadeRoot = ShadeRoot(context)
        val shadeRow = row()
        shadeRoot.addView(shadeRow)
        val qsRoot = QsRoot(context)
        val qsRow = row()
        qsRoot.addView(qsRow)
        L.clearRecentForTest()

        ModeKeyController.resetForTest()
        ModeKeyController.register(Mode.IOS, ModeFactory {
            object : io.github.kvmy666.duostatusbar.hook.ModeRuntime {
                override val mode = Mode.IOS
                override fun start() = Unit
                override fun stop() = Unit
            }
        })
        ModeKeyController.enter(Mode.IOS)
        val persistent = settings().copy(iosV3ShadeX = 10, iosV3QsX = 20)
        val freshRegistry = ActiveRegistry()
        registry = freshRegistry
        val runtime = IosV3Runtime(
            context = context,
            registry = freshRegistry,
            classLoader = context.classLoader,
            systemUiPackage = "com.android.systemui",
            family = { "oxygenos" },
            rootFor = { surface ->
                when (surface) {
                    IosV3Surface.SHADE -> shadeRoot
                    IosV3Surface.QS -> qsRoot
                    else -> null
                }
            },
            settings = { persistent },
            beta = { true },
            clockId = 0
        )
        this.runtime = runtime
        runtime.start()
        layout(shadeRow)
        layout(qsRow)
        // R31 fix 1 defers a placement mutation raised inside View.layout to the next main-loop turn.
        shadowOf(Looper.getMainLooper()).idle()

        val density = context.resources.displayMetrics.density
        assertEquals(10f * density, shadeRow.translationX, 0.5f)
        assertEquals(20f * density, qsRow.translationX, 0.5f)
        assertEquals("each distinct header owns one block", 1, countBlocks(shadeRow))
        assertEquals(1, countBlocks(qsRow))
    }

    // R31 fix 2: a shade block attached on an earlier pass must be released when a later pass finds the
    // shade and QS are one header; otherwise two blocks survive on the shared row.
    @Test
    fun `a later shared shade and qs pass removes the earlier shade block`() {
        val shadeRoot = ShadeRoot(context)
        val shadeRow = row()
        shadeRoot.addView(shadeRow)
        val qsRoot = QsRoot(context)
        val qsRow = row()
        qsRoot.addView(qsRow)
        var shadeCurrent: ViewGroup? = shadeRoot
        var qsCurrent: ViewGroup? = qsRoot
        val freshRegistry = ActiveRegistry()
        val runtime = IosV3Runtime(
            context = context,
            registry = freshRegistry,
            classLoader = context.classLoader,
            systemUiPackage = "com.android.systemui",
            family = { "oxygenos" },
            rootFor = { surface ->
                when (surface) {
                    IosV3Surface.SHADE -> shadeCurrent
                    IosV3Surface.QS -> qsCurrent
                    else -> null
                }
            },
            settings = { settings() },
            beta = { true },
            clockId = 0,
            rootAlive = { false }
        )
        this.runtime = runtime
        registry = freshRegistry
        enterIosKey()
        runtime.start()
        assertEquals("both distinct rows attach first", 1, countBlocks(shadeRow))
        assertEquals(1, countBlocks(qsRow))

        // Both surfaces now resolve to the very same header: one row, QS settings.
        shadeCurrent = qsRoot
        qsCurrent = qsRoot
        runtime.attachPass()

        assertEquals("the stale shade block must be removed", 0, countBlocks(shadeRow))
        assertEquals("QS owns the one shared block", 1, countBlocks(qsRow))
        val shade = runtime.engineForTest(IosV3Surface.SHADE)!!
        val qs = runtime.engineForTest(IosV3Surface.QS)!!
        assertFalse("the shade engine is detached", shade.snapshot().attached)
        assertEquals("shared_with_qs", shade.snapshot().reason)
        assertTrue("QS drives the shared row", qs.snapshot().attached)
    }

    // R31 fix 3: two structurally different header roots can still contain one battery row. The row,
    // not the root, owns the block: the second surface releases its just-created attachment.
    @Test
    fun `two distinct header roots over the same row keep one block`() {
        val outer = ShadeRoot(context)
        val inner = QsRoot(context)
        val sharedRow = twoBatteryRow()
        inner.addView(sharedRow)
        outer.addView(inner)
        val freshRegistry = ActiveRegistry()
        val runtime = IosV3Runtime(
            context = context,
            registry = freshRegistry,
            classLoader = context.classLoader,
            systemUiPackage = "com.android.systemui",
            family = { "oxygenos" },
            rootFor = { surface ->
                when (surface) {
                    IosV3Surface.SHADE -> inner
                    IosV3Surface.QS -> outer
                    else -> null
                }
            },
            settings = { settings() },
            beta = { true },
            clockId = 0,
            rootAlive = { false }
        )
        this.runtime = runtime
        registry = freshRegistry
        enterIosKey()
        runtime.start()

        assertEquals("the shared row owns exactly one block", 1, countBlocks(sharedRow))
        val shade = runtime.engineForTest(IosV3Surface.SHADE)!!
        val qs = runtime.engineForTest(IosV3Surface.QS)!!
        assertTrue("the first surface keeps its block", shade.snapshot().attached)
        assertFalse("the second surface releases its block", qs.snapshot().attached)
        assertEquals("shared_with_shade", qs.snapshot().reason)
    }

    // R31 fix 4: a hold that cannot prove the subtree must not re-hold/re-detach on every attach pass.
    @Test
    fun `an unproven hold refuses the same root once and leaves the stock battery whole`() {
        val home = row()
        val battery = home.getChildAt(1) as BatteryMeterView
        // Captured before the hold; a failed hold must restore exactly this.
        val widthBefore = battery.layoutParams.width
        val heightBefore = battery.layoutParams.height
        L.clearRecentForTest()
        enterIos(
            mapOf(
                IosV3Surface.HOME to home,
                IosV3Surface.KEYGUARD to null,
                IosV3Surface.SHADE to null,
                IosV3Surface.QS to null
            )
        )
        val runtime = runtime!!
        // The vendor keeps the stock box despite the 0x0 params: the proof fails and rolls back.
        battery.layout(0, 0, 86, 63)

        assertFalse(runtime.engineForTest(IosV3Surface.HOME)!!.snapshot().attached)
        assertEquals(
            "hold_unproven",
            runtime.engineForTest(IosV3Surface.HOME)!!.snapshot().reason
        )

        repeat(5) { runtime.attachPass() }

        val engine = runtime.engineForTest(IosV3Surface.HOME)!!
        assertFalse("the latch must keep the surface refused", engine.snapshot().attached)
        assertEquals("hold_unproven", engine.snapshot().reason)
        val log = L.recentText()
        assertEquals(
            "only one hold_unproven refusal: $log",
            1,
            count(log, "v3 attach: none surface=home reason=hold_unproven")
        )
        assertEquals(
            "no further hold attempt: $log",
            1,
            count(log, "v3 hide: surface=home piece=battery route=hold state=failed")
        )
        assertEquals("the stock battery is visible", View.VISIBLE, battery.visibility)
        assertEquals("the stock battery size is restored", widthBefore, battery.layoutParams.width)
        assertEquals(heightBefore, battery.layoutParams.height)
    }

    // R31 fix 5: a tint refresh must use the cached root, never resolve a duplicate header again.
    @Test
    fun `refresh tints reuses the cached root instead of resolving a duplicate header`() {
        val home = row()
        var homeLookups = 0
        val freshRegistry = ActiveRegistry()
        val runtime = IosV3Runtime(
            context = context,
            registry = freshRegistry,
            classLoader = context.classLoader,
            systemUiPackage = "com.android.systemui",
            family = { "oxygenos" },
            rootFor = { surface ->
                if (surface == IosV3Surface.HOME) {
                    homeLookups++
                    home
                } else {
                    null
                }
            },
            settings = { settings() },
            beta = { true },
            clockId = 0,
            rootAlive = { true }
        )
        this.runtime = runtime
        registry = freshRegistry
        enterIosKey()
        runtime.start()
        val afterStart = homeLookups
        assertTrue("the home root was resolved", afterStart >= 1)
        val blocks = countBlocks(home)
        assertEquals(1, blocks)

        runtime.refreshTints()

        assertEquals(
            "refreshTints must reuse the cached root, not call rootFor again",
            afterStart,
            homeLookups
        )
        assertEquals("a tint refresh creates no block", blocks, countBlocks(home))
    }

    // Fix 4.2: once the battery is GONE/0x0, a later attach reuses the cached anchor instead of
    // refusing the surface or finding some other visible node.
    @Test
    fun `a later attach reuses the hidden battery anchor`() {
        val home = row()
        enterIos(
            mapOf(
                IosV3Surface.HOME to home,
                IosV3Surface.KEYGUARD to null,
                IosV3Surface.SHADE to null,
                IosV3Surface.QS to null
            )
        )
        val runtime = runtime!!
        val engine = runtime.engineForTest(IosV3Surface.HOME)!!
        val battery = home.getChildAt(1) as BatteryMeterView
        assertSame(battery, engine.attachedBatteryView())

        val block = findBlock(home)!!
        home.removeView(block)
        battery.visibility = View.GONE

        runtime.attachPass()

        assertEquals("only one block after the cached re-attach", 1, countBlocks(home))
        assertSame("the adopted battery node is reused", battery, engine.attachedBatteryView())
        assertTrue(IosV3Status.surfaces["home"]?.attached == true)
    }

    // R31c fix A: a HOME-only settings change must apply HOME exactly once and must not run an attach
    // pass, so the already attached QS block is neither re-created nor attached again.
    @Test
    fun `a home only settings change applies home once and never reattaches qs`() {
        val home = row()
        val qsRoot = QsRoot(context)
        val qsRow = row()
        qsRoot.addView(qsRow)
        L.clearRecentForTest()
        enterIos(
            mapOf(
                IosV3Surface.HOME to home,
                IosV3Surface.KEYGUARD to null,
                IosV3Surface.SHADE to null,
                IosV3Surface.QS to qsRoot
            )
        )
        val runtime = runtime!!
        val homeEngine = runtime.engineForTest(IosV3Surface.HOME)!!
        val qsEngine = runtime.engineForTest(IosV3Surface.QS)!!
        assertTrue("HOME must be attached", homeEngine.snapshot().attached)
        assertTrue("QS must be attached", qsEngine.snapshot().attached)
        val qsCreations = qsEngine.snapshot().creations
        val qsAttachBefore = count(L.recentText(), "v3 attach: surface=qs")
        assertTrue("the QS attach line must exist before the change", qsAttachBefore > 0)
        val homeBlock = findBlock(home) ?: throw AssertionError("the home block is missing")
        val marginBefore = (homeBlock.layoutParams as ViewGroup.MarginLayoutParams).marginEnd

        runtime.applySettings(settings().copy(iosV3HomeX = -10))

        assertEquals(
            "the changed surface is applied exactly once",
            1,
            runtime.settingsAppliesForTest(IosV3Surface.HOME)
        )
        assertEquals(
            "an unchanged surface must not be applied",
            0,
            runtime.settingsAppliesForTest(IosV3Surface.QS)
        )
        assertEquals("QS must not be recreated", qsCreations, qsEngine.snapshot().creations)
        assertEquals(
            "a settings change must not re-attach QS",
            qsAttachBefore,
            count(L.recentText(), "v3 attach: surface=qs")
        )
        assertEquals("the HOME block must not be recreated", homeBlock, findBlock(home))
        val marginAfter = (homeBlock.layoutParams as ViewGroup.MarginLayoutParams).marginEnd
        assertNotEquals("the HOME placement must move", marginBefore, marginAfter)
    }

    @Test
    fun `live settings move the attached block without recreating it`() {
        val home = row()
        enterIos(
            mapOf(
                IosV3Surface.HOME to home,
                IosV3Surface.KEYGUARD to null,
                IosV3Surface.SHADE to null,
                IosV3Surface.QS to null
            )
        )
        val runtime = runtime!!
        val block = findBlock(home)
        assertNotNull(block)
        val widthBefore = block!!.layoutParams.width
        val marginEndBefore =
            (block.layoutParams as ViewGroup.MarginLayoutParams).marginEnd

        // Negative X moves the end-aligned block left; a right-aligned row with no end margin cannot
        // move right without the row-translation fallback, which is covered by the placement tests.
        runtime.applySettings(settings().copy(iosV3HomeScale = 150, iosV3HomeX = -10))

        assertEquals("one block only", 1, countBlocks(home))
        assertEquals("the same view stays attached", block, findBlock(home))
        assertTrue("scale must grow the block", block.layoutParams.width > widthBefore)
        val marginEndAfter =
            (block.layoutParams as ViewGroup.MarginLayoutParams).marginEnd
        assertTrue("the x setting must move the end margin", marginEndAfter > marginEndBefore)
    }

    @Test
    fun `the production shaped factory leaves no label or view across ios duo off`() {
        val home = row()
        var legacyStops = 0
        ModeKeyController.resetForTest()
        ModeKeyController.attachLegacyDuo(
            stop = { legacyStops++ },
            proof = { true }
        )
        ModeKeyController.register(Mode.IOS, ModeFactory { fresh ->
            registry = fresh
            build(
                fresh,
                mapOf(
                    IosV3Surface.HOME to home,
                    IosV3Surface.KEYGUARD to null,
                    IosV3Surface.SHADE to null,
                    IosV3Surface.QS to null
                )
            )
        })

        val ios = ModeKeyController.enter(Mode.IOS)
        assertTrue(ios.built)
        assertEquals(Mode.IOS, ModeKeyController.current())
        assertEquals(1, legacyStops)
        assertEquals(listOf("ios-v3"), registry!!.live())
        assertTrue(hasBlock(home))

        val off = ModeKeyController.enter(Mode.OFF)
        assertFalse(off.built)
        assertEquals(Mode.OFF, ModeKeyController.current())
        assertTrue(registry!!.empty)
        assertFalse(hasBlock(home))
        assertFalse(IosV3Status.active)
    }

    // R31d fix 1.1: the OOS shade header is born after start. The start pass sees no shade root, the
    // real simple-QS tree appears later, and one birth callback (posted from View.onAttachedToWindow)
    // must attach the shade within one main-loop turn without QS sharing the row or doubling the block.
    @Test
    fun `a shade header born after start attaches within one frame and only once`() {
        val home = row()
        var shade: ViewGroup? = null
        // A distinct QS surface with its own battery row: `sharedShadeQs=false` must come from two
        // genuinely different rows, not from QS being absent.
        val qsRoot = QsRoot(context)
        val qsRow = row()
        qsRoot.addView(qsRow)
        val freshRegistry = ActiveRegistry()
        val runtime = IosV3Runtime(
            context = context,
            registry = freshRegistry,
            classLoader = context.classLoader,
            systemUiPackage = "com.android.systemui",
            family = { "oxygenos" },
            rootFor = { surface ->
                when (surface) {
                    IosV3Surface.HOME -> home
                    IosV3Surface.SHADE -> shade
                    IosV3Surface.QS -> qsRoot
                    else -> null
                }
            },
            settings = { settings() },
            beta = { true },
            clockId = 0
        )
        this.runtime = runtime
        registry = freshRegistry
        enterIosKey()
        runtime.start()

        assertEquals("home attaches at start", 1, countBlocks(home))
        assertEquals("qs attaches at start on its own row", 1, countBlocks(qsRow))
        val shadeEngine = runtime.engineForTest(IosV3Surface.SHADE)!!
        val qsEngine = runtime.engineForTest(IosV3Surface.QS)!!
        assertFalse("no shade root exists at start", shadeEngine.snapshot().attached)

        // The measured OOS simple-QS shade copy: OplusQSSimpleHeader#simple_qs_footer >
        // simple_qs_container > header_container > header > quick_qs_status_icons > own battery.
        val fixed = FixedResourcesContext(
            context,
            NamedResources(
                context.resources,
                mapOf(
                    BIRTH_SIMPLE_QS_ID to "simple_qs_footer",
                    BIRTH_SIMPLE_CONTAINER_ID to "simple_qs_container",
                    BIRTH_HEADER_CONTAINER_ID to "header_container",
                    BIRTH_QUICK_QS_ID to "quick_qs_status_icons",
                    BIRTH_SYSTEM_ICONS_ID to "system_icons"
                )
            )
        )
        val window = FrameLayout(context)
        val simple = OplusQSSimpleHeader(fixed).apply { id = BIRTH_SIMPLE_QS_ID }
        val container = AttachedFrameLayout(fixed).apply { id = BIRTH_SIMPLE_CONTAINER_ID }
        val headerContainer = AttachedFrameLayout(fixed).apply { id = BIRTH_HEADER_CONTAINER_ID }
        val header = AttachedFrameLayout(fixed)
        val quick = AttachedFrameLayout(fixed).apply { id = BIRTH_QUICK_QS_ID }
        val shadeRow = row()
        quick.addView(shadeRow)
        header.addView(quick)
        headerContainer.addView(header)
        container.addView(headerContainer)
        simple.addView(container)
        window.addView(simple)
        layout(shadeRow)
        quick.layout(0, 0, 300, 53)

        // Prove the born tree is the structural shade row, not the QS root: the locator resolves the
        // simple copy's own quick-QS instance while it is shown.
        val discovered = IosV3HeaderLocator.shadeRoot(simple, window)
        assertSame("the simple-QS row must be discoverable by structure", quick, discovered)
        shade = discovered

        var births = 0
        IosV3BirthWatcher.resetForTest()
        IosV3BirthWatcher.install(context.classLoader) {
            births++
            runtime.attachPass()
        }
        val battery = shadeRow.getChildAt(1) as BatteryMeterView
        assertTrue("a battery birth is classified", IosV3BirthWatcher.handleForTest(battery))
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("one coalesced birth callback", 1, births)
        assertTrue("the shade engine attaches after the birth", shadeEngine.snapshot().attached)
        assertEquals("exactly one block in the shade row", 1, countBlocks(shadeRow))
        assertEquals("the QS row owns its own block", 1, countBlocks(qsRow))
        assertEquals("QS still has one creation", 1, qsEngine.snapshot().creations)
        assertFalse("the two distinct rows are not shared", IosV3Status.sharedShadeQs)

        // A second birth event is idempotent: one block per row, one creation, same rows.
        val late = View(fixed).apply { id = BIRTH_SYSTEM_ICONS_ID }
        assertTrue(IosV3BirthWatcher.handleForTest(late))
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("the second birth still runs the callback", 2, births)
        assertEquals("no second shade block", 1, countBlocks(shadeRow))
        assertEquals("no second qs block", 1, countBlocks(qsRow))
        assertEquals("no second creation", 1, shadeEngine.snapshot().creations)
        assertTrue("the shade engine stays attached", shadeEngine.snapshot().attached)

        // R31d fix 1 review: a birth after the runtime stopped must not attach anything. The callback
        // still runs (handleForTest keeps the classification path) but attachPass is inert.
        runtime.stop()
        assertEquals("stop releases the shade block", 0, countBlocks(shadeRow))
        assertFalse("the shade engine is stopped", shadeEngine.snapshot().attached)
        val afterStop = View(fixed).apply { id = BIRTH_SYSTEM_ICONS_ID }
        assertTrue(IosV3BirthWatcher.handleForTest(afterStop))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("the birth callback still runs", 3, births)
        assertEquals("a stopped runtime attaches nothing", 0, countBlocks(shadeRow))
    }

    // R31e root cause 1: the collapsed OOS16 shade header is INVISIBLE while its own row and battery
    // are laid out (phone-r31d/dump.txt:11433,11551,11561). The shade surface must resolve that row
    // anyway and attach at start/birth, while QS keeps its own distinct block; a repeated birth must
    // not duplicate either.
    @Test
    fun `a collapsed hidden simple qs shade attaches at start and birth without duplication`() {
        val quickId = 0x7f0a0d11
        val simpleId = 0x7f0a0d12
        val frameId = 0x7f0a0d13
        val fixed = FixedResourcesContext(
            context,
            NamedResources(
                context.resources,
                mapOf(
                    quickId to "quick_qs_status_icons",
                    simpleId to "simple_qs_footer",
                    frameId to "qs_frame"
                )
            )
        )
        val window = FrameLayout(fixed)

        // QS root path: collapsed, so the root is INVISIBLE and its row alpha 0.
        val qsRoot = OplusQSRootView(fixed).apply { visibility = View.INVISIBLE }
        val qsArea = AttachedFrameLayout(fixed)
        val qsStatus = AttachedFrameLayout(fixed)
        val qsHeader = AttachedFrameLayout(fixed)
        val qsQuick = AttachedFrameLayout(fixed).apply {
            id = quickId
            alpha = 0f
        }
        val qsRow = row()
        // A real parent layout must keep the fake battery measured like the phone node (86x101); a
        // bare View measures 0 under wrap_content, which would make the battery finder skip it.
        (qsRow.getChildAt(1) as BatteryMeterView).layoutParams =
            LinearLayout.LayoutParams(64, 53)
        qsQuick.addView(qsRow)
        qsHeader.addView(qsQuick)
        qsStatus.addView(qsHeader)
        qsArea.addView(qsStatus)
        qsRoot.addView(qsArea)
        window.addView(qsRoot)
        layout(qsRow)
        qsQuick.layout(0, 0, 300, 53)

        // The measured shade frame with the INVISIBLE simple-QS copy and its own laid-out battery.
        val frame = AttachedFrameLayout(fixed).apply { id = frameId }
        val simple = OplusQSSimpleHeader(fixed).apply {
            id = simpleId
            visibility = View.INVISIBLE
        }
        val simpleContainer = AttachedFrameLayout(fixed)
        val headerContainer = AttachedFrameLayout(fixed)
        val shadeHeader = AttachedFrameLayout(fixed)
        val shadeQuick = AttachedFrameLayout(fixed).apply {
            id = quickId
            alpha = 0f
        }
        val shadeRow = row()
        // Same fixed box as the QS row: the collapsed shade row must keep a measured battery.
        (shadeRow.getChildAt(1) as BatteryMeterView).layoutParams =
            LinearLayout.LayoutParams(64, 53)
        shadeQuick.addView(shadeRow)
        shadeHeader.addView(shadeQuick)
        headerContainer.addView(shadeHeader)
        simpleContainer.addView(headerContainer)
        simple.addView(simpleContainer)
        frame.addView(simple)
        window.addView(frame)
        layout(shadeRow)
        shadeQuick.layout(0, 0, 300, 53)

        val qsResolved = IosV3QuickQsLocator.find(window, quickId)
        val shadeResolved = IosV3HeaderLocator.shadeRoot(
            preferred = qsResolved?.parent as? ViewGroup,
            window = window,
            quickQsId = quickId
        )
        assertSame("the hidden simple-QS row is the shade row", shadeQuick, shadeResolved)
        assertSame("QS keeps its own row", qsQuick, qsResolved)

        val freshRegistry = ActiveRegistry()
        val runtime = IosV3Runtime(
            context = context,
            registry = freshRegistry,
            classLoader = context.classLoader,
            systemUiPackage = "com.android.systemui",
            family = { "oxygenos" },
            rootFor = { surface ->
                when (surface) {
                    IosV3Surface.SHADE -> shadeResolved
                    IosV3Surface.QS -> qsResolved
                    else -> null
                }
            },
            settings = { settings() },
            beta = { true },
            clockId = 0
        )
        this.runtime = runtime
        registry = freshRegistry
        enterIosKey()
        runtime.start()

        val shadeEngine = runtime.engineForTest(IosV3Surface.SHADE)!!
        val qsEngine = runtime.engineForTest(IosV3Surface.QS)!!
        assertTrue("the collapsed shade attaches at start", shadeEngine.snapshot().attached)
        assertEquals("the shade row owns one block", 1, countBlocks(shadeRow))
        assertEquals("the QS row owns one block", 1, countBlocks(qsRow))
        assertFalse("the two distinct rows are not shared", IosV3Status.sharedShadeQs)
        assertEquals(1, shadeEngine.snapshot().creations)
        assertEquals(1, qsEngine.snapshot().creations)

        var births = 0
        IosV3BirthWatcher.resetForTest()
        IosV3BirthWatcher.install(context.classLoader) { surface ->
            births++
            if (surface == IosV3Surface.SHADE) runtime.attachPass()
        }
        val battery = shadeRow.getChildAt(1) as BatteryMeterView
        assertTrue("the collapsed shade battery is a birth", IosV3BirthWatcher.handleForTest(battery))
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("one coalesced birth callback", 1, births)
        assertEquals("no duplicate shade block", 1, countBlocks(shadeRow))
        assertEquals("no duplicate QS block", 1, countBlocks(qsRow))
        assertEquals("no second shade creation", 1, shadeEngine.snapshot().creations)
    }

    private fun layout(row: ViewGroup) {
        row.measure(
            View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(53, View.MeasureSpec.EXACTLY)
        )
        row.layout(0, 0, 300, 53)
    }

    private fun findBlock(root: View): IosBlockView? {
        if (root is IosBlockView) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                findBlock(root.getChildAt(index))?.let { return it }
            }
        }
        return null
    }
}
