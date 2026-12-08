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
import io.github.kvmy666.duostatusbar.hook.diag.StageTrace
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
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
import org.robolectric.shadows.ShadowSystemClock

/**
 * R29/R31f production runtime: four engines start only inside IOS. HOME and KEYGUARD own one row each;
 * SHADE and QS share the shade window, discover the battery rows inside it, attach every row hidden or
 * not, and learn shade/qs/keyguard roles from panel behaviour (never from a vendor class).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IosV3RuntimeTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private var runtime: IosV3Runtime? = null
    private var registry: ActiveRegistry? = null

    @Before
    fun setUp() {
        // Engine host tests use the in-process policy seam; the real Xposed hook cannot install here.
        IosV3HostGate.clear()
        IosV3HostGate.markInstalledForTest()
    }

    @After
    fun tearDown() {
        runCatching { runtime?.stop() }
        runtime = null
        registry = null
        IosV3BirthWatcher.resetForTest()
        IosV3Status.reset()
        IosV3Status.beta = false
        IosV3Status.publish(emptyMap())
        ModeKeyController.resetForTest()
        L.clearRecentForTest()
    }

    private fun settings(): ModuleSettings =
        ModuleSettings.DEFAULT.copy(iosMode = true)

    /** A stock Wi-Fi ink source: R31 refuses to attach when no stock ink is measurable. */
    private class RuntimeWifiView(context: Context) : FrameLayout(context)

    private fun stockWifi(inkPx: Int = 38, boxPx: Int = 63): RuntimeWifiView {
        // R32b: the size owner accepts only drawn alpha ink, so draw the band the icon would show
        // (a blank bitmap only produced an intrinsic fallback, which must no longer size the block).
        val bitmap = Bitmap.createBitmap(1, boxPx, Bitmap.Config.ARGB_8888)
        val top = (boxPx - inkPx) / 2
        for (y in top until (top + inkPx).coerceAtMost(boxPx)) {
            bitmap.setPixel(0, y, android.graphics.Color.WHITE)
        }
        val image = ImageView(context).apply {
            setImageDrawable(BitmapDrawable(context.resources, bitmap))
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
        row.addView(stockWifi())
        row.layout(0, 0, 125, 53)
        row.getChildAt(0).layout(0, 0, 53, 53)
        battery.layout(0, 0, 64, 53)
        data.layout(0, 0, 8, 8)
        row.getChildAt(3).layout(0, 0, 20, 63)
        return row
    }

    private fun layout(row: ViewGroup) {
        row.measure(
            View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(53, View.MeasureSpec.EXACTLY)
        )
        row.layout(0, 0, 300, 53)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun count(text: String, needle: String): Int {
        var n = 0
        var i = text.indexOf(needle)
        while (i >= 0) {
            n++
            i = text.indexOf(needle, i + needle.length)
        }
        return n
    }

    /**
     * Counts log occurrences, expanding a deduped rendered line (`… ×N first=… last=…`) by its
     * recurrence, so two identical pending lines still prove two occurrences after the ring folds them.
     */
    private fun countOccurrences(text: String, needle: String): Int {
        val recurrence = Regex(""" ×(\d+) first=""")
        return text.lineSequence().sumOf { line ->
            val hits = count(line, needle)
            if (hits == 0) {
                0
            } else {
                hits * (recurrence.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 1)
            }
        }
    }

    private fun build(
        registry: ActiveRegistry,
        roots: Map<IosV3Surface, ViewGroup?>,
        keyguardLocked: () -> Boolean = { false }
    ): IosV3Runtime {
        val runtime = IosV3Runtime(
            context = context,
            registry = registry,
            classLoader = context.classLoader,
            systemUiPackage = "com.android.systemui",
            family = { "oxygenos" },
            rootFor = { surface -> roots[surface] },
            settings = { settings() },
            beta = { true },
            clockId = 0,
            keyguardLockedProvider = keyguardLocked
        )
        this.runtime = runtime
        return runtime
    }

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

    private fun enterIos(
        roots: Map<IosV3Surface, ViewGroup?>,
        keyguardLocked: () -> Boolean = { false }
    ) {
        ModeKeyController.resetForTest()
        ModeKeyController.register(Mode.IOS, ModeFactory { fresh ->
            registry = fresh
            build(fresh, roots, keyguardLocked)
        })
        val proof = ModeKeyController.enter(Mode.IOS)
        assertTrue("the IOS runtime must be built: $proof", proof.built)
    }

    private fun findHost(root: View): View? {
        if (IosV3HostGate.isHost(root)) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) findHost(root.getChildAt(index))?.let { return it }
        }
        return null
    }

    private fun hasBlock(view: View): Boolean = findHost(view) != null

    /** R31g: one registered host is one logical block (no `IosBlockView` is in the tree). */
    private fun countBlocks(view: View): Int = if (findHost(view) != null) 1 else 0

    private fun findBlock(root: View): IosBlockView? =
        findHost(root)?.let { IosV3HostGate.spec(it)?.renderer }

    private fun hostSpecWidth(root: View): Int =
        findHost(root)?.let { IosV3HostGate.spec(it)?.width } ?: 0

    private fun countRealBlocks(view: View): Int {
        var count = if (view is IosBlockView) 1 else 0
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) count += countRealBlocks(view.getChildAt(index))
        }
        return count
    }

    private fun shadeWindow(vararg rows: ViewGroup): FrameLayout =
        FrameLayout(context).apply { rows.forEach { addView(it) } }

    @Test
    fun `four engines start only inside ios and stop leaves an empty registry`() {
        val home = row()
        val roots = mapOf(
            IosV3Surface.HOME to home as ViewGroup,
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

        val log = L.recentText()
        assertTrue(log, log.contains("v3 attach: none surface=qs reason=no_battery_row"))
        assertTrue(log, log.contains("v3 attach: none surface=shade reason=no_shade_battery"))
    }

    @Test
    fun `an absent home root logs root missing once`() {
        StageTrace.resetForTest()
        L.clearRecentForTest()
        enterIos(
            mapOf(
                IosV3Surface.HOME to null,
                IosV3Surface.KEYGUARD to null,
                IosV3Surface.SHADE to null,
                IosV3Surface.QS to null
            )
        )
        val needle =
            "attach: stage=v3_root_home state=stop candidate=- size=- reason=root_missing"

        runtime!!.attachPass()
        assertEquals(needle, 1, count(L.recentText(), needle))

        runtime!!.attachPass()
        assertEquals(
            "a second pass must not repeat the stop: ${L.recentText()}",
            1,
            count(L.recentText(), needle)
        )

        runtime!!.stop()
    }

    @Test
    fun `two hidden shade window rows attach one block each as pending`() {
        val first = row()
        val second = row()
        // The rows are laid out but at alpha 0 (the collapsed header shape); discovery must still see
        // them, while the role learner treats them as not shown.
        first.alpha = 0f
        second.alpha = 0f
        val window = shadeWindow(first, second)
        layout(first)
        layout(second)
        L.clearRecentForTest()

        enterIos(
            mapOf(
                IosV3Surface.HOME to null,
                IosV3Surface.KEYGUARD to null,
                IosV3Surface.SHADE to window,
                IosV3Surface.QS to window
            )
        )

        idle()
        layout(first)
        layout(second)
        assertEquals("each hidden row owns one block", 1, countBlocks(first))
        assertEquals(1, countBlocks(second))
        val shade = runtime!!.engineForTest(IosV3Surface.SHADE)!!
        val qs = runtime!!.engineForTest(IosV3Surface.QS)!!
        assertTrue(shade.snapshot().attached)
        assertTrue(qs.snapshot().attached)
        assertFalse("two distinct rows are not shared", IosV3Status.sharedShadeQs)
        val log = L.recentText()
        assertEquals("two pending rows log once each: $log", 2, countOccurrences(log, "role=pending evidence=not_shown"))
    }

    @Test
    fun `a single row is shared and owned by qs`() {
        val only = row()
        val window = shadeWindow(only)
        layout(only)
        L.clearRecentForTest()

        enterIos(
            mapOf(
                IosV3Surface.HOME to null,
                IosV3Surface.KEYGUARD to null,
                IosV3Surface.SHADE to window,
                IosV3Surface.QS to window
            )
        )

        assertEquals("the shared row must not be doubled", 1, countBlocks(only))
        val shade = runtime!!.engineForTest(IosV3Surface.SHADE)!!
        val qs = runtime!!.engineForTest(IosV3Surface.QS)!!
        assertFalse("the shade engine must not own the shared block", shade.snapshot().attached)
        assertEquals("shared_with_qs", shade.snapshot().reason)
        assertTrue("the QS engine drives the shared block", qs.snapshot().attached)
        // R31f: the shade surface is served by the shared row, so it is published as attached/shared
        // instead of `na`; this is what keeps the verdict out of `surface_unmeasured`.
        assertTrue(
            "the shared shade surface must publish attached: ${IosV3Status.surfaces}",
            IosV3Status.surfaces["shade"]?.attached == true
        )
        assertEquals("shared_with_qs", IosV3Status.surfaces["shade"]?.reason)
        assertTrue(IosV3Status.sharedShadeQs)
    }

    @Test
    fun `role learner labels both rows from shade then qs panel states`() {
        // The tree order is QS first, shade second, so the initial pending assignment is deliberately
        // not the final role: the learner must move the per-role config, not the block.
        val qsRow = row()
        val shadeRow = row()
        val window = shadeWindow(qsRow, shadeRow)
        layout(qsRow)
        layout(shadeRow)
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
        // R35 item 2: one owner per property. The retired shade keys are deliberately non-default so
        // this fails if either row still draws from them; both shade and QS roles read the QS config.
        val persistent = settings().copy(iosV3ShadeScale = 50, iosV3QsScale = 150)
        val freshRegistry = ActiveRegistry()
        registry = freshRegistry
        val runtime = IosV3Runtime(
            context = context,
            registry = freshRegistry,
            classLoader = context.classLoader,
            systemUiPackage = "com.android.systemui",
            family = { "oxygenos" },
            rootFor = { surface ->
                if (surface == IosV3Surface.SHADE || surface == IosV3Surface.QS) window else null
            },
            settings = { persistent },
            beta = { true },
            clockId = 0,
            keyguardLockedProvider = { false }
        )
        this.runtime = runtime
        runtime.start()
        layout(qsRow)
        layout(shadeRow)
        idle()

        // Shade open: the second row is the only visible one -> role=shade (shade scale).
        qsRow.alpha = 0f
        shadeRow.alpha = 1f
        runtime.onPanelState(qsExpanded = false, notificationExpanded = true)
        layout(qsRow)
        layout(shadeRow)
        idle()
        val shadeWidth = hostSpecWidth(shadeRow)

        // QS open: the first row is visible and was never the shade row; the second stays the shade row.
        qsRow.alpha = 1f
        shadeRow.alpha = 0f
        runtime.onPanelState(qsExpanded = true, notificationExpanded = false)
        layout(qsRow)
        layout(shadeRow)
        idle()

        val qsWidth = hostSpecWidth(qsRow)
        assertEquals(
            // The old rule drew the shade row at iosV3ShadeScale (50) and QS at 150, so this equality
            // is exactly what proves the retired shade key no longer owns the shade role.
            "the shade role and the QS role must both use the QS config " +
                "(shadeWidth=${shadeWidth}px qsWidth=${qsWidth}px)",
            qsWidth,
            shadeWidth
        )
        assertTrue("the QS config must be drawn", shadeWidth > 0)
        assertFalse("two distinct rows are not shared", IosV3Status.sharedShadeQs)

        val log = L.recentText()
        assertTrue(log, log.contains("v3 role: row="))
        assertTrue(log, log.contains("role=shade evidence=keyguard=false,qs=false,shade=true,visible=true"))
        assertTrue(log, log.contains("role=qs evidence=keyguard=false,qs=true,shade=false,visible=true"))
        assertEquals("the blocks are never recreated by a role change", 1, countBlocks(qsRow))
        assertEquals(1, countBlocks(shadeRow))
    }

    @Test
    fun `the same row seen in shade and qs sets sharedShadeQs`() {
        val only = row()
        val window = shadeWindow(only)
        layout(only)

        enterIos(
            mapOf(
                IosV3Surface.HOME to null,
                IosV3Surface.KEYGUARD to null,
                IosV3Surface.SHADE to window,
                IosV3Surface.QS to window
            )
        )
        val runtime = runtime!!
        runtime.onPanelState(qsExpanded = false, notificationExpanded = true)
        runtime.onPanelState(qsExpanded = true, notificationExpanded = false)
        idle()

        assertTrue(IosV3Status.sharedShadeQs)
        assertEquals("one row, one block", 1, countBlocks(only))
        val log = L.recentText()
        // R31f: the one row serves both surfaces, so it is logged once as the QS role with the shared
        // evidence and never flips to `shade` when the shade panel is opened.
        assertTrue(log, log.contains("role=qs evidence=shared_shade_qs"))
        assertFalse("a shared row must not log a shade role: $log", log.contains("role=shade"))
        log.lineSequence().filter { it.contains("v3 role:") }.forEach(::println)
        println("R31f shared surfaces=${IosV3Status.surfaces}")
        assertTrue(
            "the shared shade surface stays attached: ${IosV3Status.surfaces}",
            IosV3Status.surfaces["shade"]?.attached == true
        )
    }

    @Test
    fun `a keyguard row born after start attaches on the birth pass`() {
        var keyguard: ViewGroup? = null
        val home = row()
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
                    IosV3Surface.KEYGUARD -> keyguard
                    else -> null
                }
            },
            settings = { settings() },
            beta = { true },
            clockId = 0,
            keyguardLockedProvider = { true }
        )
        this.runtime = runtime
        registry = freshRegistry
        enterIosKey()
        runtime.start()
        val engine = runtime.engineForTest(IosV3Surface.KEYGUARD)!!
        assertFalse("no keyguard row at start", engine.snapshot().attached)

        val header = AttachedFrameLayout(context)
        val keyguardRow = row()
        header.addView(keyguardRow)
        layout(keyguardRow)
        keyguard = header

        var births = 0
        IosV3BirthWatcher.resetForTest()
        IosV3BirthWatcher.install(context.classLoader) {
            births++
            runtime.attachPass()
        }
        val battery = keyguardRow.getChildAt(1) as BatteryMeterView
        assertTrue("a battery birth is classified", IosV3BirthWatcher.handleForTest(battery))
        idle()

        assertEquals("one coalesced birth callback", 1, births)
        assertTrue(
            "the keyguard row attaches after the birth (reason=${engine.snapshot().reason})",
            engine.snapshot().attached
        )
        assertEquals("exactly one block in the keyguard row", 1, countBlocks(keyguardRow))
    }

    @Test
    fun `repeated attach passes never duplicate a row block`() {
        val first = row()
        val second = row()
        val window = shadeWindow(first, second)
        layout(first)
        layout(second)

        enterIos(
            mapOf(
                IosV3Surface.HOME to null,
                IosV3Surface.KEYGUARD to null,
                IosV3Surface.SHADE to window,
                IosV3Surface.QS to window
            )
        )
        val runtime = runtime!!
        repeat(5) { runtime.attachPass() }

        assertEquals(1, countBlocks(first))
        assertEquals(1, countBlocks(second))
        assertEquals(1, runtime.engineForTest(IosV3Surface.SHADE)!!.snapshot().creations)
        assertEquals(1, runtime.engineForTest(IosV3Surface.QS)!!.snapshot().creations)
    }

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
        runtime.resetRowWalkCountsForTest()
        repeat(20) { runtime.attachPass() }

        val engine = runtime.engineForTest(IosV3Surface.HOME)!!
        assertEquals(1, engine.snapshot().creations)
        assertEquals(1, countBlocks(home))
        assertEquals("an unchanged home pass must not walk", 0, runtime.rowWalkCountForTest())
        assertEquals("an unchanged home pass must not walk", 0, IosV3RowDiscovery.walkCountForTest())
        val log = L.recentText()
        assertTrue("the attach proof must stay at zero reasserts: $log", log.contains("reasserts=0"))
        assertFalse("no pull may add a reassert: $log", log.contains("reasserts=1"))
    }

    @Test
    fun `unchanged shade passes reuse the row cache and a child count change walks once`() {
        val first = row()
        val second = row()
        val window = shadeWindow(first, second)
        layout(first)
        layout(second)

        enterIos(
            mapOf(
                IosV3Surface.HOME to null,
                IosV3Surface.KEYGUARD to null,
                IosV3Surface.SHADE to window,
                IosV3Surface.QS to window
            )
        )
        val runtime = runtime!!
        // The first attach hides the battery and adds the host; absorb that real change, then prove
        // the steady state is silent.
        runtime.attachPass()
        runtime.resetRowWalkCountsForTest()
        repeat(20) { runtime.attachPass() }

        assertEquals("no full shade walk on an unchanged window", 0, runtime.rowWalkCountForTest())
        assertEquals("the discovery walk counter stays put", 0, IosV3RowDiscovery.walkCountForTest())
        assertTrue("later passes hit the row cache", runtime.rowCacheHitCountForTest() >= 20)

        window.addView(FrameLayout(context))
        runtime.attachPass()

        assertEquals("a real child count change walks once", 1, runtime.rowWalkCountForTest())
        assertEquals("the discovery walk counter sees it", 1, IosV3RowDiscovery.walkCountForTest())
    }

    @Test
    fun `a nested row birth under an unchanged direct child invalidates the row cache`() {
        // R34 A3 fix 1: the root's direct-child shape stays identical while a battery row is born two
        // levels down. Only the birth generation (or the time backstop) can discover it.
        val first = row()
        val second = row()
        val wrapperA = FrameLayout(context)
        val grandchildA = FrameLayout(context)
        wrapperA.addView(grandchildA)
        val wrapperB = FrameLayout(context)
        val grandchildB = FrameLayout(context)
        wrapperB.addView(grandchildB)
        val window = shadeWindow(first, second, wrapperA, wrapperB)
        layout(first)
        layout(second)
        layout(wrapperA)
        layout(grandchildA)
        layout(wrapperB)
        layout(grandchildB)

        enterIos(
            mapOf(
                IosV3Surface.HOME to null,
                IosV3Surface.KEYGUARD to null,
                IosV3Surface.SHADE to window,
                IosV3Surface.QS to window
            )
        )
        val runtime = runtime!!
        runtime.attachPass()
        runtime.resetRowWalkCountsForTest()
        repeat(20) { runtime.attachPass() }
        assertEquals("the unchanged window stays cached", 0, runtime.rowWalkCountForTest())
        assertTrue(runtime.rowCacheHitCountForTest() >= 20)

        // (1) Explicit birth: a battery row added under grandchildA, wrapperA's childCount unchanged.
        val nestedA = row()
        grandchildA.addView(nestedA)
        layout(grandchildA)
        IosV3Status.noteRowBirth()
        runtime.resetRowWalkCountsForTest()
        runtime.attachPass()

        assertEquals("a recorded birth walks the window once", 1, runtime.rowWalkCountForTest())
        assertNotNull("the nested row must get a host", runtime.engineForRowForTest(nestedA))
        assertEquals("the nested row owns one block", 1, countBlocks(nestedA))

        // (2) No birth event: the bounded cache age must self-heal the same way.
        val nestedB = row()
        grandchildB.addView(nestedB)
        layout(grandchildB)
        runtime.resetRowWalkCountsForTest()
        ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(5_001))
        runtime.attachPass()

        assertEquals("the time backstop walks the window once", 1, runtime.rowWalkCountForTest())
        assertNotNull("the late nested row must get a host", runtime.engineForRowForTest(nestedB))
        assertEquals("the late nested row owns one block", 1, countBlocks(nestedB))
    }

    @Test
    fun `twenty qs shade cycles keep one host per row and never reattach`() {
        val first = row()
        val second = row()
        val window = shadeWindow(first, second)
        layout(first)
        layout(second)
        L.clearRecentForTest()

        enterIos(
            mapOf(
                IosV3Surface.HOME to null,
                IosV3Surface.KEYGUARD to null,
                IosV3Surface.SHADE to window,
                IosV3Surface.QS to window
            )
        )
        val runtime = runtime!!
        layout(first)
        layout(second)
        idle()

        val firstOwner = runtime.engineForRowForTest(first)
        val secondOwner = runtime.engineForRowForTest(second)
        assertNotNull("row 1 must be assigned", firstOwner)
        assertNotNull("row 2 must be assigned", secondOwner)
        val firstEngine = firstOwner ?: throw AssertionError("row 1 must be assigned")
        val secondEngine = secondOwner ?: throw AssertionError("row 2 must be assigned")
        assertNotSame("two row instances must not share one engine", firstEngine, secondEngine)
        val firstSurface = runtime.assignedSurfaceForTest(first)
        val secondSurface = runtime.assignedSurfaceForTest(second)
        assertNotNull(firstSurface)
        assertNotNull(secondSurface)
        val firstRole = firstSurface ?: throw AssertionError("row 1 must have a surface")
        val secondRole = secondSurface ?: throw AssertionError("row 2 must have a surface")
        assertNotEquals(firstRole, secondRole)
        assertEquals("row 1 is created once", 1, runtime.hostCreationsForTest(first))
        assertEquals("row 2 is created once", 1, runtime.hostCreationsForTest(second))
        val firstHost = findHost(first)
        val secondHost = findHost(second)
        assertNotNull(firstHost)
        assertNotNull(secondHost)

        repeat(20) { cycle ->
            val qsOpen = cycle % 2 == 0
            // Alternate the tree order and visibility as a vendor re-inflate would, without ever
            // destroying either row instance.
            window.removeAllViews()
            if (cycle % 4 < 2) {
                window.addView(first)
                window.addView(second)
            } else {
                window.addView(second)
                window.addView(first)
            }
            if (qsOpen) {
                first.alpha = 1f
                second.alpha = 0f
                runtime.onPanelState(qsExpanded = true, notificationExpanded = false)
            } else {
                first.alpha = 0f
                second.alpha = 1f
                runtime.onPanelState(qsExpanded = false, notificationExpanded = true)
            }
            // The frame the old code lost: before discovery the host must still be attached; after the
            // pass the same host must still be there. No re-attach, no stock-icon window.
            assertSame("cycle $cycle: row 1 host is live before discovery", first, firstEngine.attachedRow())
            assertSame("cycle $cycle: row 2 host is live before discovery", second, secondEngine.attachedRow())
            runtime.attachPass()
            layout(first)
            layout(second)
            idle()

            assertSame("cycle $cycle: row 1 keeps its engine", firstEngine, runtime.engineForRowForTest(first))
            assertSame("cycle $cycle: row 2 keeps its engine", secondEngine, runtime.engineForRowForTest(second))
            assertEquals(
                "cycle $cycle: row 1 keeps its surface",
                firstSurface,
                runtime.assignedSurfaceForTest(first)
            )
            assertEquals(
                "cycle $cycle: row 2 keeps its surface",
                secondSurface,
                runtime.assignedSurfaceForTest(second)
            )
            assertEquals(
                "cycle $cycle: row 1 host created exactly once",
                1,
                runtime.hostCreationsForTest(first)
            )
            assertEquals(
                "cycle $cycle: row 2 host created exactly once",
                1,
                runtime.hostCreationsForTest(second)
            )
            assertEquals("cycle $cycle: row 1 never reattached", 0, runtime.reattachesForTest(first))
            assertEquals("cycle $cycle: row 2 never reattached", 0, runtime.reattachesForTest(second))
            assertEquals("cycle $cycle: row 1 never re-hidden", 0, runtime.rehidesForTest(first))
            assertEquals("cycle $cycle: row 2 never re-hidden", 0, runtime.rehidesForTest(second))
            assertSame("cycle $cycle: row 1 host stays", firstHost, findHost(first))
            assertSame("cycle $cycle: row 2 host stays", secondHost, findHost(second))
            assertSame("cycle $cycle: row 1 attached after the pass", first, firstEngine.attachedRow())
            assertSame("cycle $cycle: row 2 attached after the pass", second, secondEngine.attachedRow())
            println(
                "R31h cycle=$cycle state=${if (qsOpen) "qs" else "shade"} " +
                    "row1=${firstRole.name.lowercase()} hosts=${runtime.hostCreationsForTest(first)} " +
                    "reattach=${runtime.reattachesForTest(first)} rehide=${runtime.rehidesForTest(first)} " +
                    "row2=${secondRole.name.lowercase()} hosts=${runtime.hostCreationsForTest(second)} " +
                    "reattach=${runtime.reattachesForTest(second)} rehide=${runtime.rehidesForTest(second)}"
            )
        }

        val log = L.recentText()
        assertEquals(
            "the first row gets exactly one host creation line: $log",
            1,
            count(log, "v3 host create: row=${IosV3Identity.of(first)} surface=${firstRole.name.lowercase()} count=1")
        )
        assertEquals(
            "the second row gets exactly one host creation line: $log",
            1,
            count(log, "v3 host create: row=${IosV3Identity.of(second)} surface=${secondRole.name.lowercase()} count=1")
        )
        assertEquals("no row may ever be reported as row_changed: $log", 0, count(log, "row_changed"))
        assertEquals("the shade engine attaches once: $log", 1, count(log, "v3 attach: surface=shade"))
        assertEquals("the qs engine attaches once: $log", 1, count(log, "v3 attach: surface=qs"))
        assertTrue(
            "a role change must re-place the same host",
            firstEngine.hostPlacementAppliesForTest() + secondEngine.hostPlacementAppliesForTest() > 0
        )
    }

    @Test
    fun `a third battery row gets its own extra engine and is never dropped`() {
        val first = row()
        val second = row()
        val third = row()
        val window = shadeWindow(first, second, third)
        layout(first)
        layout(second)
        layout(third)
        L.clearRecentForTest()

        enterIos(
            mapOf(
                IosV3Surface.HOME to null,
                IosV3Surface.KEYGUARD to null,
                IosV3Surface.SHADE to window,
                IosV3Surface.QS to window
            )
        )
        val runtime = runtime!!
        layout(first)
        layout(second)
        layout(third)
        idle()

        assertEquals("row 1 hosts one block", 1, countBlocks(first))
        assertEquals("row 2 hosts one block", 1, countBlocks(second))
        assertEquals("row 3 hosts one block", 1, countBlocks(third))
        assertEquals("one extra engine serves the third row", 1, runtime.extraEngineCountForTest())
        assertNotNull(runtime.engineForRowForTest(third))
        assertEquals(1, runtime.hostCreationsForTest(third))

        repeat(5) { runtime.attachPass() }
        idle()

        assertEquals("an extra engine is not spawned per pass", 1, runtime.extraEngineCountForTest())
        assertEquals("the third row keeps one host", 1, runtime.hostCreationsForTest(third))
        assertEquals(0, runtime.reattachesForTest(third))
        assertEquals(0, runtime.rehidesForTest(third))
    }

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
            rootAlive = { it.parent != null },
            keyguardLockedProvider = { false }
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
            rootAlive = { it.parent != null },
            keyguardLockedProvider = { false }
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

    @Test
    fun `a host without the gate keeps the stock battery whole and never inserts a block`() {
        val home = row()
        val battery = home.getChildAt(1) as BatteryMeterView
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
        battery.layout(0, 0, 86, 63)

        val engine = runtime.engineForTest(IosV3Surface.HOME)!!
        assertTrue("the stock battery is the host", engine.snapshot().attached)
        assertSame(battery, engine.attachedBatteryView())
        assertEquals("the stock battery stays whole", View.VISIBLE, battery.visibility)
        assertEquals("the stock params are untouched", widthBefore, battery.layoutParams.width)
        assertEquals(heightBefore, battery.layoutParams.height)
        assertEquals("the host is registered", 1, countBlocks(home))

        repeat(5) { runtime.attachPass() }
        assertEquals("repeated passes never insert a block", 0, countRealBlocks(home))
        assertSame("the same host stays attached", battery, engine.attachedBatteryView())
    }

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
            rootAlive = { true },
            keyguardLockedProvider = { false }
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

        val renderer = findBlock(home)
        runtime.attachPass()

        assertEquals("only one host after the cached re-attach", 1, countBlocks(home))
        assertSame("the adopted battery node is reused", battery, engine.attachedBatteryView())
        assertSame("the renderer is reused", renderer, findBlock(home))
        assertTrue(IosV3Status.surfaces["home"]?.attached == true)
    }

    @Test
    fun `a home only settings change applies home once and never reattaches qs`() {
        val home = row()
        val qsRow = row()
        val window = shadeWindow(qsRow)
        layout(qsRow)
        L.clearRecentForTest()
        enterIos(
            mapOf(
                IosV3Surface.HOME to home,
                IosV3Surface.KEYGUARD to null,
                IosV3Surface.SHADE to window,
                IosV3Surface.QS to window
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
        val homeHost = findHost(home) ?: throw AssertionError("the home host is missing")
        val homeRenderer = findBlock(home)
        val marginBefore = (homeHost.layoutParams as ViewGroup.MarginLayoutParams).marginEnd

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
        assertEquals("the HOME block must not be recreated", homeRenderer, findBlock(home))
        assertSame("the same host stays in the row", homeHost, findHost(home))
        val marginAfter = (homeHost.layoutParams as ViewGroup.MarginLayoutParams).marginEnd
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
        val host = findHost(home)
        assertNotNull(host)
        val renderer = findBlock(home)
        val widthBefore = IosV3HostGate.spec(host!!)!!.width
        val marginEndBefore =
            (host.layoutParams as ViewGroup.MarginLayoutParams).marginEnd

        runtime.applySettings(settings().copy(iosV3HomeScale = 150, iosV3HomeX = -10))

        assertEquals("one host only", 1, countBlocks(home))
        assertSame("the same host stays attached", host, findHost(home))
        assertSame("the same renderer is reused", renderer, findBlock(home))
        assertTrue("scale must grow the block", IosV3HostGate.spec(host)!!.width > widthBefore)
        val marginEndAfter =
            (host.layoutParams as ViewGroup.MarginLayoutParams).marginEnd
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
}
