package io.github.kvmy666.duostatusbar.hook.diag

import android.content.Context
import android.provider.Settings
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.BarTint
import io.github.kvmy666.duostatusbar.hook.Diag
import io.github.kvmy666.duostatusbar.hook.DuoGuard
import io.github.kvmy666.duostatusbar.hook.ModuleSettings
import io.github.kvmy666.duostatusbar.hook.rom.RomAdapter
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Status
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R43-C item 3: the diagnostic walk must never scan a real shade tree synchronously inside a
 * report/settings stack. The owner evidence (`systemui-anr-dropbox.txt`) shows 11/12 SystemUI ANRs on
 * `IosSlotInventory.walk/scan -> IosDiagBlock.ensureScan -> moduleLines -> HookReporter.reportDiagnostics`
 * over an 8,994-view shade tree, so the first diagnostic walk has to defer that walk and stay under the
 * 8 ms report budget; a later slice then produces the real inventory rows.
 *
 * The 8,994 count is the owner's measured shade tree (`u1208/.../diagnostics.txt`), reproduced here as a
 * wide synthetic tree with the same number of views and a realistic handful of stock slots.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosDiagBlockDeferredScanTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    /** The measured owner shade tree size (8,994 view lines). */
    private val ownerViewCount = 8_994

    /** Enough slots to exceed the 16-row cap, so truncation is proven after the deferred scan. */
    private val iconCount = 40

    /** The report budget this lane must meet on the first diagnostic walk. */
    private val budgetMs = 8.0

    class FakeWifiView(context: Context) : View(context) {
        fun getSlot(): String = "wifi"
    }

    @Before
    fun setUp() {
        IosDiagBlock.resetForTest()
        DuoGuard.resetForTest()
        BarTint.reset()
        IosV3Status.reset()
        IosV3Status.beta = false
        IosV3Status.sharedShadeQs = false
        IosV3Status.publish(emptyMap())
        Settings.Secure.putString(context.contentResolver, "icon_blacklist", "")
    }

    @After
    fun tearDown() {
        IosDiagBlock.resetForTest()
        DuoGuard.resetForTest()
        BarTint.reset()
        IosV3Status.reset()
        IosV3Status.beta = false
        IosV3Status.sharedShadeQs = false
        IosV3Status.publish(emptyMap())
        Settings.Secure.putString(context.contentResolver, "icon_blacklist", "")
    }

    private fun rom(id: String): RomAdapter = RomAdapter(
        id = id,
        label = id,
        systemUiPackage = "com.android.systemui",
        containerIds = emptyList(),
        batteryId = "battery",
        notes = "test"
    )

    private fun settings(): ModuleSettings = ModuleSettings.DEFAULT.copy(iosMode = true)

    /**
     * The owner's measured 8,994-view shade tree shape: a wide `FrameLayout` root holding the stock
     * slots plus the bulk of owner views. The stock slots are ordinary `getSlot()` views, so the tree
     * yields real inventory rows once the deferred scan completes.
     */
    private fun ownerShadeTree(): FrameLayout {
        val root = FrameLayout(context)
        repeat(iconCount) { root.addView(FakeWifiView(context)) }
        val remaining = ownerViewCount - 1 - iconCount
        repeat(remaining) { root.addView(View(context)) }
        return root
    }

    private fun countViews(root: View): Int {
        var total = 1
        if (root is FrameLayout) {
            for (i in 0 until root.childCount) total += countViews(root.getChildAt(i))
        }
        return total
    }

    @Test
    fun `the first report defers the shade inventory instead of scanning it`() {
        val shade = ownerShadeTree()
        assertTrue("the fixture must reproduce the owner count", countViews(shade) == ownerViewCount)

        IosDiagBlock.resetForTest()
        IosDiagBlock.setReadersForTest(IosReadersFact("live", "live", "live", "none", 2))

        val dump = Diag.collect(
            context = context,
            root = null,
            stage = DuoGuard.RIVE,
            settings = settings(),
            element = null,
            extraRoots = listOf("shade window" to shade)
        )

        assertTrue(
            "the first report must say the shade inventory is deferred:\n$dump",
            dump.contains("ios inventory: surface=shade inventory=deferred")
        )
        assertFalse(
            "the first report must not carry a freshly scanned shade inventory:\n$dump",
            dump.contains("ios slot inventory: surface=shade")
        )
    }

    @Test
    fun `the first diagnostic walk over the owner shade count stays under the report budget`() {
        val shade = ownerShadeTree()
        assertTrue("the fixture must reproduce the owner count", countViews(shade) == ownerViewCount)

        // Warm up the JVM/reflection path once, then measure the median of five first-walks.
        timedWalk(shade)
        val samples = (0 until 5).map { timedWalk(shade) }.sorted()
        val median = samples[samples.size / 2]
        println("R43-C measured first diagnostic walk ms=$samples median=$median budget=$budgetMs")
        assertTrue(
            "the first diagnostic walk must stay under ${budgetMs}ms, measured median=${median}ms " +
                "samples=$samples",
            median < budgetMs
        )
    }

    /** One fresh first-walk (reset + warm readers, so the measurement isolates the slot walk). */
    private fun timedWalk(shade: View): Double {
        IosDiagBlock.resetForTest()
        IosDiagBlock.setReadersForTest(IosReadersFact("live", "live", "live", "none", 2))
        val surfaces = listOf(IosSurface("shade", shade))
        val started = System.nanoTime()
        IosDiagBlock.moduleLines(context, settings(), surfaces, rom("oxygenos"))
        return (System.nanoTime() - started) / 1_000_000.0
    }

    @Test
    fun `the deferred walk completes and the real inventory rows appear on the next dump`() {
        val shade = ownerShadeTree()
        IosDiagBlock.resetForTest()
        IosDiagBlock.setReadersForTest(IosReadersFact("live", "live", "live", "none", 2))
        val surfaces = listOf(IosSurface("shade", shade))

        val first = IosDiagBlock.moduleLines(context, settings(), surfaces, rom("oxygenos"))
        assertTrue(
            "the first dump must defer the shade inventory:\n$first",
            first.any { it.contains("ios inventory: surface=shade inventory=deferred") }
        )

        // Drive the same 4 ms slices the production handler uses.
        IosDiagBlock.runPendingScansForTest()

        val second = IosDiagBlock.moduleLines(context, settings(), surfaces, rom("oxygenos"))
        assertFalse(
            "a completed walk must stop reporting the surface as deferred:\n$second",
            second.any { it.contains("ios inventory: surface=shade inventory=deferred") }
        )

        val readers = IosDiagBlock.readersLines(context, settings(), surfaces, rom("oxygenos"))
        val expected = IosSlotInventory.scan("shade", shade)
        assertTrue("the fixture must truncate: total=${expected.total}", expected.truncated)
        assertTrue(
            "the completed walk must emit the real shade inventory rows:\n$readers",
            readers.any {
                it.startsWith("ios slot inventory:") && it.contains("surface=shade")
            }
        )
        val summary = readers.firstOrNull {
            it.startsWith("ios slot summary:") && it.contains("surface=shade")
        }
        assertTrue("a shade summary must exist:\n$readers", summary != null)
        assertTrue("summary: $summary", summary!!.contains("total=${expected.total}"))
        assertTrue("summary: $summary", summary.contains("shown=${expected.slots.size}"))
        assertTrue("summary: $summary", summary.contains("trunc=yes"))
    }
}
