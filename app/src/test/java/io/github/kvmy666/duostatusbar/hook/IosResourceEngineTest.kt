package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.rom.RomAdapter
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** P1 engine seams: density/intrinsic scaling, the diagnostic line, gating, and install safety. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosResourceEngineTest {

    @Before
    fun setUp() {
        BarTint.reset()
        IosResourceEngine.resetSeedForTest()
    }

    @After
    fun tearDown() {
        BarTint.reset()
        IosResourceEngine.resetSeedForTest()
    }

    private fun context(): Context = ApplicationProvider.getApplicationContext()

    private fun entry(widthDp: Float = 20f, heightDp: Float = 16f) = ResolvedEntry(
        id = 0x7f010001,
        slot = IosResourceSlot.Wifi(2),
        widthDp = widthDp,
        heightDp = heightDp,
        packageName = "com.android.systemui"
    )

    private fun rom(id: String) = RomAdapter(
        id = id,
        label = id,
        systemUiPackage = "com.android.systemui",
        containerIds = emptyList(),
        batteryId = "battery",
        notes = "test"
    )

    // ------------------------------------------------------------------------------- snapshot

    @Test
    fun `snapshot scales the stock intrinsic dp by the requested density`() {
        val snapshot = buildSnapshot(listOf(entry()), baseDensity = 160)
        val resources = context().resources

        val base = snapshot.newDrawable(0, resources, 160, false)
        assertEquals(20, base.intrinsicWidth)
        assertEquals(16, base.intrinsicHeight)

        val twice = snapshot.newDrawable(0, resources, 320, false)
        assertEquals(40, twice.intrinsicWidth)
        assertEquals(32, twice.intrinsicHeight)

        // Night only separates cache entries; the geometry is colour-independent.
        val night = snapshot.newDrawable(0, resources, 320, true)
        assertEquals(40, night.intrinsicWidth)
        assertEquals(32, night.intrinsicHeight)

        // A ConstantState mints a fresh Drawable, never the same instance.
        assertNotSame(twice, snapshot.newDrawable(0, resources, 320, false))
        assertTrue(twice is IosGlyphDrawable)
    }

    @Test
    fun `a resolved hidden entry is a zero-size gate and restores the stock drawable`() {
        IosExtras.resetForTest()
        val stock = ColorDrawable(Color.RED)
        val snapshot = buildSnapshot(
            listOf(
                ResolvedEntry(
                    id = 0x7f010010,
                    slot = IosResourceSlot.Hidden,
                    widthDp = 10f,
                    heightDp = 10f,
                    packageName = "com.android.systemui",
                    stockState = stock.constantState,
                    stockWidthPx = 10,
                    stockHeightPx = 10
                )
            ),
            baseDensity = 160
        )
        assertEquals(1, snapshot.hiddenCount)
        assertEquals(0, IosResourceEngine.hiddenEntries) // no live map in this JVM

        try {
            IosExtras.hidden = true
            val hidden = snapshot.newDrawable(0, context().resources, 160, false)
            assertEquals(0, hidden.intrinsicWidth)
            assertEquals(0, hidden.intrinsicHeight)
            assertFalse(hidden is IosGlyphDrawable) // a gate, not the glyph state

            IosExtras.hidden = false
            val visible = snapshot.newDrawable(0, context().resources, 160, false)
            assertEquals(10, visible.intrinsicWidth)
            assertEquals(10, visible.intrinsicHeight)

            // A 2x density load must restore a 2x stock drawable, not the base-density pixels.
            val doubled = snapshot.newDrawable(0, context().resources, 320, false)
            assertEquals(20, doubled.intrinsicWidth)
            assertEquals(20, doubled.intrinsicHeight)

            // Hidden stays 0x0 at any density.
            IosExtras.hidden = true
            val hiddenTwice = snapshot.newDrawable(0, context().resources, 320, false)
            assertEquals(0, hiddenTwice.intrinsicWidth)
            assertEquals(0, hiddenTwice.intrinsicHeight)
        } finally {
            IosExtras.hidden = false
        }
    }

    @Test
    fun `a hidden entry without a captured stock state cannot restore and stays stock`() {
        // The build skips such an entry: a gate with no stock state is 0x0 with the toggle off too.
        assertFalse(hiddenCanRestore(null))
        assertTrue(hiddenCanRestore(ColorDrawable(Color.RED).constantState))
    }

    @Test
    fun `density argument zero falls back to the Resources density`() {
        val snapshot = buildSnapshot(listOf(entry()), baseDensity = 160)
        val drawable = snapshot.newDrawable(0, context().resources, 0, false)
        assertTrue(drawable.intrinsicWidth > 0)
        assertTrue(drawable.intrinsicHeight > 0)
    }

    // ------------------------------------------------------------------ user transform (R7 P4)

    @Test
    fun `a map entry carries its user transform into the drawable visual`() {
        val settings = ModuleSettings.DEFAULT.copy(iosWifiOffset = 10, iosWifiScale = 150)
        val inner = IosGeometry.Relative.sizeFor(
            IosIconKind.WIFI, 20, 16, dualCell = false
        ).first
        val transform = settings.iosTransform(IosIconKind.WIFI, inner.toFloat())
        val snapshot = buildSnapshot(listOf(entry().copy(transform = transform)), 160)

        val drawable = snapshot.newDrawable(0, context().resources, 160, false) as IosGlyphDrawable
        assertEquals(transform, drawable.userTransform)
        assertTrue(transform.scale > 1f)
    }

    @Test
    fun `V2 200 percent keeps one layout scale and an identity drawable transform`() {
        // R9-review evidence: the V2 map entry is IDENTITY and relativeSize=false, so the slider's
        // only scale is the layout (IosSlotLayout), never a second drawable transform.
        val wifiEntry = entry().copy(
            slot = IosResourceSlot.Wifi(3),
            transform = IosUserTransform.IDENTITY
        )
        val cellEntry = entry().copy(
            id = 0x7f010002,
            slot = IosResourceSlot.Cell(4),
            transform = IosUserTransform.IDENTITY
        )
        val snapshot = buildSnapshot(listOf(wifiEntry, cellEntry), 160)
        val resources = context().resources

        val wifiDrawable = snapshot.newDrawable(0, resources, 160, false) as IosGlyphDrawable
        val cellDrawable = snapshot.newDrawable(1, resources, 160, false) as IosGlyphDrawable
        assertEquals(IosUserTransform.IDENTITY, wifiDrawable.userTransform)
        assertEquals(IosUserTransform.IDENTITY, cellDrawable.userTransform)

        val wifiVisual = IosVisual(wifiLevel = 3f)
        val cellVisual = IosVisual(cellBars = 4f)
        val wifi100 = IosSlotLayout.metrics(IosIconKind.WIFI, wifiVisual, 1272, 100, 0, 63)
        val wifi200 = IosSlotLayout.metrics(IosIconKind.WIFI, wifiVisual, 1272, 200, 0, 63)
        val cell100 = IosSlotLayout.metrics(IosIconKind.CELL, cellVisual, 1272, 100, 0, 63)
        val cell200 = IosSlotLayout.metrics(IosIconKind.CELL, cellVisual, 1272, 200, 0, 63)

        // Exactly one scale: the 200 % leaf is 2x the 100 % leaf (the drawable transform above is 1x).
        assertEquals((wifi100.leaf.width * 2).toFloat(), wifi200.leaf.width.toFloat(), 1f)
        assertEquals((wifi100.leaf.height * 2).toFloat(), wifi200.leaf.height.toFloat(), 1f)
        assertEquals((cell100.leaf.width * 2).toFloat(), cell200.leaf.width.toFloat(), 1f)
        assertEquals((cell100.leaf.height * 2).toFloat(), cell200.leaf.height.toFloat(), 1f)
        assertTrue(wifi200.outerWidth > wifi100.outerWidth)
        assertTrue(cell200.outerWidth > cell100.outerWidth)
    }

    @Test
    fun `the snapshot seeds its default tint instead of hard-coded white`() {
        // R7 P5: the activation passes BarTint.fgColor(context); this seam pins that the visual uses
        // it (a system tint list/filter still overrides it in the drawable).
        val seeded = 0xFF00FF00.toInt()
        val snapshot = buildSnapshot(listOf(entry()), baseDensity = 160, defaultTint = seeded)
        val drawable = snapshot.newDrawable(0, context().resources, 160, false) as IosGlyphDrawable
        assertEquals(seeded, drawable.visualForTest!!.tint)
    }

    // ------------------------------------------------------------------- primed surface seed (L2-2)

    @Test
    fun `a primed surface seed wins over the day-night fallback`() {
        val root = FrameLayout(context())
        val recorded = View(context())
        root.addView(recorded)
        assertTrue(BarTint.update(BarTint.BLACK, recorded, 0L))
        // Make the owner-less fallback disagree, so this proves the seed wins rather than merely
        // matching the day/night value.
        assertTrue(BarTint.update(BarTint.WHITE))

        IosResourceEngine.primeTint(context(), root)
        assertEquals(BarTint.BLACK, IosResourceEngine.seedTintForTest())
        assertEquals(BarTint.WHITE, BarTint.fgColor(context()))

        val defaultTint = IosResourceEngine.defaultTintForBuild(context())
        assertEquals(BarTint.BLACK, defaultTint)
        val snapshot = buildSnapshot(listOf(entry()), baseDensity = 160, defaultTint = defaultTint)
        val drawable = snapshot.newDrawable(0, context().resources, 160, false) as IosGlyphDrawable
        assertEquals(BarTint.BLACK, drawable.visualForTest!!.tint)
    }

    @Test
    fun `an unprimed engine keeps the day-night fallback and never hard-coded white`() {
        assertEquals(0, IosResourceEngine.seedTintForTest())

        val fallback = IosResourceEngine.defaultTintForBuild(context())
        assertEquals(BarTint.fgColor(context()), fallback)
        // The old build default is opaque white; the unprimed path must not use it on a light bar.
        assertTrue(fallback != 0xFFFFFFFF.toInt())
        val snapshot = buildSnapshot(listOf(entry()), baseDensity = 160, defaultTint = fallback)
        val drawable = snapshot.newDrawable(0, context().resources, 160, false) as IosGlyphDrawable
        assertEquals(fallback, drawable.visualForTest!!.tint)
    }

    @Test
    fun `activateIosV2 primes the tint before the engine activate`() {
        val source = duoHookSource()
        val start = source.indexOf("private fun activateIosV2(")
        assertTrue("activateIosV2 not found", start >= 0)
        val next = source.indexOf("private fun ", start + 1)
        val body = source.substring(start, if (next < 0) source.length else next)
        val prime = body.indexOf("IosResourceEngine.primeTint(")
        val activate = body.indexOf("IosResourceEngine.activate(")
        assertTrue("activateIosV2 must prime the tint on its own surface", prime >= 0)
        assertTrue("the prime call must precede the engine activate", activate > prime)
    }

    /** Reads DuoHook.kt from the test working directory (the app module) or its parents. */
    private fun duoHookSource(): String {
        val rel = "src/main/java/io/github/kvmy666/duostatusbar/hook/DuoHook.kt"
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("DuoHook.kt not found from ${File(".").absolutePath}")
        return file.readText()
    }

    // ----------------------------------------------------------------------------- diagnostics

    @Test
    fun `every dropped spec is collected with its name or hex id and reason`() {
        val drops = IosMapDrops("samsung")
        drops.add(
            IosResourceSpec(name = "wifi_signal", kind = IosResourceKind.WIFI, value = 3),
            IosMapDropReason.NO_ID
        )
        drops.add(
            IosResourceSpec(name = "", kind = IosResourceKind.WIFI, value = 1, rawId = 0x01080965),
            IosMapDropReason.NO_INTRINSIC
        )

        assertEquals(
            listOf(
                IosMapDrop("samsung", "wifi_signal", "no_id"),
                IosMapDrop("samsung", "0x1080965", "no_intrinsic")
            ),
            drops.entries()
        )
        // The exact per-drop line, once per process on a non-OxygenOS family.
        assertEquals(
            listOf(
                "ios v2 map drop family=samsung name=wifi_signal reason=no_id",
                "ios v2 map drop family=samsung name=0x1080965 reason=no_intrinsic"
            ),
            drops.lines()
        )
    }

    @Test
    fun `a named spec keeps its name and a raw-id spec falls back to hex`() {
        assertEquals(
            "wifi_signal",
            iosMapDropName(IosResourceSpec("wifi_signal", IosResourceKind.WIFI, 3))
        )
        assertEquals(
            "0x1080965",
            iosMapDropName(IosResourceSpec("", IosResourceKind.WIFI, 1, rawId = 0x01080965))
        )
    }

    @Test
    fun `map drop lines are suppressed only for OxygenOS`() {
        // The review FAIL: the OxygenOS log is frozen, so the new per-spec lines must never be emitted
        // there. This fails if the buildMap gate (iosMapDropsEnabled) is deleted or inverted.
        assertFalse(iosMapDropsEnabled("oxygenos"))
        for (id in listOf("samsung", "hyperos", "aosp", "nothing", "motorola", "vivo", "coloros", "honor")) {
            assertTrue(id, iosMapDropsEnabled(id))
        }
    }

    @Test
    fun `the collector suppresses OxygenOS log entries but still collects the drops`() {
        val spec = IosResourceSpec(name = "wifi_signal", kind = IosResourceKind.WIFI, value = 3)

        val oxygenos = IosMapDrops("oxygenos")
        oxygenos.add(spec, IosMapDropReason.NO_ID)
        // Collected for diagnostics, but the frozen OxygenOS log must never receive a per-drop line.
        assertEquals(1, oxygenos.entries().size)
        assertTrue(oxygenos.logEntries().isEmpty())
        assertTrue(oxygenos.lines().isEmpty())

        val samsung = IosMapDrops("samsung")
        samsung.add(spec, IosMapDropReason.NO_ID)
        assertEquals(1, samsung.entries().size)
        assertEquals(1, samsung.logEntries().size)
        assertEquals(
            listOf("ios v2 map drop family=samsung name=wifi_signal reason=no_id"),
            samsung.lines()
        )
    }

    @Test
    fun `all six drop reasons exist and are distinct with their exact wire tokens`() {
        assertEquals(
            listOf(
                "no_id",
                "duplicate",
                "unsupported_slot",
                "no_drawable",
                "no_intrinsic",
                "no_stock_state"
            ),
            listOf(
                IosMapDropReason.NO_ID,
                IosMapDropReason.DUPLICATE,
                IosMapDropReason.UNSUPPORTED_SLOT,
                IosMapDropReason.NO_DRAWABLE,
                IosMapDropReason.NO_INTRINSIC,
                IosMapDropReason.NO_STOCK_STATE
            )
        )
    }

    @Test
    fun `diagnostics are exactly one compact engine line`() {
        val lines = IosResourceEngine.diagnosticLines()
        assertEquals(1, lines.size)
        val line = lines.single()
        assertTrue("unexpected line: $line", line.startsWith("ios v2 resource: "))
        assertTrue(
            "unexpected fields: $line",
            Regex(
                "^ios v2 resource: family=(none|[a-z]+) active=(true|false) " +
                    "installed=(true|false) calls=\\d+ hits=\\d+ misses=\\d+ " +
                    "badPackage=\\d+ failures=\\d+ map=\\d+ maxMissNs=\\d+$"
            ).matches(line)
        )
    }

    @Test
    fun `a partial samsung piece logs a miss line while oxygenos stays frozen`() {
        // u1127 dump :982 / module log :1060: Samsung resolved 17/30 cell specs, so a partial piece
        // must name its miss. OxygenOS keeps its frozen report shape (coverage only unless nothing
        // resolved).
        val partial = IosPieceCoverage(
            piece = "cell",
            resolved = 17,
            total = 30,
            tried = listOf("stat_sys_signal_null")
        )

        val samsung = IosResourceEngine.coverageReport(listOf(partial), "samsung", LongArray(4))
        assertEquals(2, samsung.size)
        assertEquals(
            "ios v2 coverage family=samsung piece=cell resolved=17/30 tried=stat_sys_signal_null",
            samsung[0]
        )
        assertEquals(
            "ios v2 miss family=samsung piece=cell tried=stat_sys_signal_null",
            samsung[1]
        )

        val oxygenos = IosResourceEngine.coverageReport(listOf(partial), "oxygenos", LongArray(4))
        assertEquals(1, oxygenos.size)
    }

    // --------------------------------------------------------------------------------- gating

    @Test
    fun `activate ignores host-only and dormant families and stays inactive`() {
        // R17D: ColorOS is now a live family and is no longer in this list. The dormant (R13) measured
        // families must refuse activation exactly like the host-only ones.
        for (id in listOf("aosp", "hyperos", "nothing", "motorola", "vivo", "honor")) {
            assertFalse(id, IosResourceEngine.activate(context(), rom(id), synchronous = true))
            assertFalse(id, IosResourceEngine.isActive)
            assertEquals(id, 0, IosResourceEngine.mapSize)
            assertTrue(id, IosResourceEngine.diagnosticLines().single().contains("family=none"))
        }
    }

    // --------------------------------------------------------------------------------- install

    @Test
    fun `install is idempotent and does not throw`() {
        val loader = javaClass.classLoader ?: ClassLoader.getSystemClassLoader()
        IosResourceEngine.install(loader)
        IosResourceEngine.install(loader)
        assertEquals(1, IosResourceEngine.diagnosticLines().size)
    }

    @Test
    fun `an unmapped stock drawable is returned untouched`() {
        // Safe whether or not the Xposed hook could be installed in this JVM: with no active map the
        // hook must return the stock drawable, and with no hook the framework does it itself.
        IosResourceEngine.install(javaClass.classLoader ?: ClassLoader.getSystemClassLoader())
        val stock = context().resources.getDrawable(android.R.drawable.ic_delete, null)
        assertNotNull(stock)
        assertFalse(stock is IosGlyphDrawable)
    }
}
