package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R29 production runtime: four engines start only inside IOS, the QS surface refuses a null or
 * shade-shared root, live settings move an attached block, and the master key leaves no label or view
 * behind on the production-shaped factory.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosV3RuntimeTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private var runtime: IosV3Runtime? = null
    private var registry: ActiveRegistry? = null

    @After
    fun tearDown() {
        runCatching { runtime?.stop() }
        runtime = null
        registry = null
        IosV3Status.reset()
        // reset() deliberately keeps the persisted beta; tests must not leak it into the next one.
        IosV3Status.beta = false
        IosV3Status.publish(emptyMap())
        ModeKeyController.resetForTest()
        L.clearRecentForTest()
    }

    private fun settings(beta: Boolean = true): ModuleSettings =
        ModuleSettings.DEFAULT.copy(iosMode = true, iosV3Beta = beta)

    private fun row(): LinearLayout {
        val row = LinearLayout(context).apply { gravity = Gravity.RIGHT }
        val battery = BatteryMeterView(context)
        val data = View(context).apply { tag = "mobile_type" }
        row.addView(StatusIconContainer(context))
        row.addView(battery)
        row.addView(data)
        row.layout(0, 0, 125, 53)
        row.getChildAt(0).layout(0, 0, 53, 53)
        battery.layout(0, 0, 64, 53)
        data.layout(0, 0, 8, 8)
        return row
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
        val shadeRoot = FrameLayout(context)
        val shadeRow = row()
        shadeRoot.addView(shadeRow)
        val qsRoot = FrameLayout(context)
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

    @Test
    fun `a qs root containing the shade row is skipped as shared`() {
        val shadeRoot = FrameLayout(context)
        val shadeRow = row()
        shadeRoot.addView(shadeRow)
        L.clearRecentForTest()

        enterIos(
            mapOf(
                IosV3Surface.HOME to null,
                IosV3Surface.KEYGUARD to null,
                IosV3Surface.SHADE to shadeRoot,
                // The QS root is the very tree that holds the shade row: the one row is shared.
                IosV3Surface.QS to shadeRoot
            )
        )

        assertEquals("the shared row must not be doubled", 1, countBlocks(shadeRow))
        val qs = runtime!!.engineForTest(IosV3Surface.QS)!!
        assertEquals("shared_with_shade", qs.snapshot().reason)
        assertTrue(
            L.recentText(),
            L.recentText().contains("v3 attach: none surface=qs reason=shared_with_shade")
        )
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

        runtime.applySettings(settings().copy(iosV3HomeScale = 150, iosV3HomeX = 10))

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
