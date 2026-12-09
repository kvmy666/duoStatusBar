package io.github.kvmy666.duostatusbar.hook.diag

import io.github.kvmy666.duostatusbar.hook.HideSlotFact
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

/**
 * R41-B1: the pure surface-fact evaluator and renderer. The evaluator/renderer touch no Android
 * service; Robolectric only guarantees the object's platform types resolve.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SurfaceFactsTest {

    private fun fact(
        surface: String = "home",
        mode: String = "duo",
        host: String? = "ComposeView#0x1",
        seatW: Int? = 49,
        seatH: Int? = 63,
        shown: Boolean? = true,
        gone: Boolean? = false,
        draws: Int? = 1,
        age: Long? = 420L,
        stock: String = "yes",
        tint: String = "WHITE",
        shared: String = "none",
        enabled: Boolean = true,
        showing: Boolean = true,
        screenOff: Boolean = false,
        hostCount: Int = 1
    ) = SurfaceFact(
        surface = surface,
        mode = mode,
        pid = 123,
        host = host,
        seatW = seatW,
        seatH = seatH,
        shown = shown,
        goneAncestor = gone,
        drawsSinceScreenOn = draws,
        lastDrawAgeMs = age,
        stockHidden = stock,
        tint = tint,
        shared = shared,
        enabled = enabled,
        showing = showing,
        screenOff = screenOff,
        hostCount = hostCount
    )

    private fun verdict(f: SurfaceFact) = SurfaceFacts.evaluate(f)

    @Test
    fun `verdict matrix follows the ordered rules`() {
        assertEquals("absent", verdict(fact(mode = "none")).verdict)
        assertEquals("module_off", verdict(fact(mode = "none")).reason)
        assertEquals("disabled", verdict(fact(enabled = false)).reason)
        assertEquals("gone_ancestor", verdict(fact(gone = true)).reason)
        assertEquals("not_attached", verdict(fact(host = null)).reason)
        assertEquals("seat<min", verdict(fact(seatW = 14)).reason)
        assertEquals("seat<min", verdict(fact(seatH = 16)).reason)
        assertEquals("screen_off", verdict(fact(surface = "home", screenOff = true, showing = false)).reason)
        assertEquals("surface_hidden", verdict(fact(surface = "shade", showing = false)).reason)
        assertEquals("not_shown", verdict(fact(shown = false)).reason)
        assertEquals("shown_unmeasured", verdict(fact(shown = null)).reason)
        assertEquals("draws_unmeasured", verdict(fact(draws = null)).reason)
        assertEquals("no_draw_after_screen_on", verdict(fact(draws = 0)).reason)
        assertEquals("visible", verdict(fact()).verdict)
        assertEquals("none", verdict(fact()).reason)
    }

    @Test
    fun `a gone ancestor outranks the seat and a missing host is pending not a failure`() {
        val gone = fact(seatW = 1, seatH = 1, gone = true)
        assertEquals("gone_ancestor", verdict(gone).reason)
        val missing = fact(host = null, seatW = null, seatH = null, shown = null, draws = null)
        assertEquals("pending", verdict(missing).verdict)
        assertEquals("not_attached", verdict(missing).reason)
    }

    @Test
    fun `line format is stable and exact`() {
        val line = SurfaceFacts.line(fact())
        assertEquals(
            "surface: surface=home mode=duo pid=123 host=ComposeView#0x1 seat=49x63 shown=true " +
                "goneAncestor=false drawsSinceScreenOn=1 lastDrawAgeMs=420 stockHidden=yes " +
                "tint=WHITE shared=none hosts=1 verdict=visible reason=none",
            line
        )
    }

    @Test
    fun `unmeasured fields print unknown never zero or false`() {
        val line = SurfaceFacts.line(fact(draws = null))
        assertTrue(line, line.contains("drawsSinceScreenOn=unknown"))
        assertFalse(line, line.contains("drawsSinceScreenOn=0"))
        assertTrue(line, line.contains("verdict=unknown reason=draws_unmeasured"))

        val shown = SurfaceFacts.line(fact(shown = null))
        assertTrue(shown, shown.contains("shown=unknown"))
        assertTrue(shown, shown.contains("verdict=unknown"))
        assertTrue(shown, shown.contains("reason=shown_unmeasured"))

        val seat = SurfaceFacts.line(fact(seatW = null, seatH = null))
        assertTrue(seat, seat.contains("seat=unknown"))
        assertTrue(seat, seat.contains("verdict=unknown reason=seat_unmeasured"))
    }

    @Test
    fun `a shared qs copy of a visible shade is visible with shared shade`() {
        val qs = fact(surface = "qs", shared = "shade")
        val line = SurfaceFacts.line(qs)
        assertTrue(line, line.contains("shared=shade"))
        assertTrue(line, line.contains("verdict=visible reason=none"))
    }

    @Test
    fun `the first draw observation is unknown and only a later increase is a delta`() {
        SurfaceFacts.resetForTest()
        SurfaceFacts.noteScreenOnForTest()
        // A key never seen before screen-on has no baseline: the historical count is not a post-on
        // draw, so the delta is unknown rather than a fabricated 0 (`no_draw_after_screen_on`).
        assertNull(SurfaceFacts.drawDeltaForTest("home", "h", 7))
        assertEquals(2, SurfaceFacts.drawDeltaForTest("home", "h", 9))
        // A re-created host whose count drops re-arms the baseline instead of reporting a negative.
        assertEquals(0, SurfaceFacts.drawDeltaForTest("home", "h", 5))
        assertEquals(1, SurfaceFacts.drawDeltaForTest("home", "h", 6))
        SurfaceFacts.resetForTest()
        SurfaceFacts.noteScreenOnForTest()
        assertNull(SurfaceFacts.drawDeltaForTest("home", "h", 100))
    }

    @Test
    fun `an unarmed screen-on epoch yields unknown rather than a fabricated delta`() {
        SurfaceFacts.resetForTest()
        assertNull(SurfaceFacts.drawDeltaForTest("home", "h", 7))
    }

    @Test
    fun `noteDraw reuses one holder per view and updates it to the later time`() {
        // R41: a per-frame draw mutates a preallocated holder instead of boxing a new Long.
        SurfaceFacts.resetForTest()
        val view = android.view.View(org.robolectric.RuntimeEnvironment.getApplication())
        ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(100))
        SurfaceFacts.noteDraw(view)
        val stamp = SurfaceFacts.drawStampForTest(view)
        assertNotNull("the first draw allocates a holder", stamp)
        val first = stamp!!.atMs
        assertTrue("the first stamp is a real time: $first", first > 0L)

        ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(250))
        SurfaceFacts.noteDraw(view)
        val again = SurfaceFacts.drawStampForTest(view)
        assertSame("the same holder is reused, not re-boxed", stamp, again)
        assertTrue("the holder is updated to the later time", again!!.atMs > first)
        SurfaceFacts.resetForTest()
    }

    @Test
    fun `ios stock hidden comes from the v3 status routes and failures`() {
        assertEquals(
            "yes",
            SurfaceFacts.iosStockHiddenForTest(status(routes = mapOf("battery" to "hold")))
        )
        assertEquals(
            "partial",
            SurfaceFacts.iosStockHiddenForTest(
                status(routes = mapOf("battery" to "hold"), failures = listOf("battery_failed"))
            )
        )
        assertEquals(
            "no",
            SurfaceFacts.iosStockHiddenForTest(status(routes = mapOf("battery" to "none")))
        )
        assertEquals(
            "no",
            SurfaceFacts.iosStockHiddenForTest(status(proof = "ok"))
        )
        assertEquals(
            "unknown",
            SurfaceFacts.iosStockHiddenForTest(status(proof = "unavailable"))
        )
        assertEquals("unknown", SurfaceFacts.iosStockHiddenForTest(null))
    }

    @Test
    fun `a duo vendor fight fact is stockHidden vendor_fight`() {
        val fight = HideSlotFact(
            surface = "home",
            slot = "slot:vendor_fight",
            mode = "vendor_fight",
            applied = false,
            reasserts = 3,
            culprit = "vendor_fight",
            atMs = 1L
        )
        assertEquals("vendor_fight", SurfaceFacts.stockHiddenForTest("home", listOf(fight)))
        assertEquals("yes", SurfaceFacts.stockHiddenForTest("home", listOf(hideFact(applied = true))))
        assertEquals("no", SurfaceFacts.stockHiddenForTest("home", listOf(hideFact(applied = false))))
        assertEquals(
            "partial",
            SurfaceFacts.stockHiddenForTest(
                "home",
                listOf(hideFact(applied = true), hideFact(applied = false))
            )
        )
    }

    @Test
    fun `an ios vendor fight status is stockHidden vendor_fight`() {
        val fight = io.github.kvmy666.duostatusbar.hook.v3.IosV3SurfaceStatus(
            attached = true,
            reason = "vendor_fight",
            creations = 1,
            hideFailures = listOf("hide:vendor_fight"),
            proof = "failed:hide:vendor_fight"
        )
        assertEquals("vendor_fight", SurfaceFacts.iosStockHiddenForTest(fight))
    }

    @Test
    fun `an ios vendor fight reason alone is stockHidden vendor_fight`() {
        val fight = io.github.kvmy666.duostatusbar.hook.v3.IosV3SurfaceStatus(
            attached = true,
            reason = "vendor_fight",
            creations = 1,
            hideFailures = emptyList(),
            proof = "unavailable"
        )
        assertEquals("vendor_fight", SurfaceFacts.iosStockHiddenForTest(fight))
    }

    private fun hideFact(applied: Boolean = true) = HideSlotFact(
        surface = "home",
        slot = "slot:battery",
        mode = "gone",
        applied = applied,
        reasserts = 0,
        culprit = "none",
        atMs = 1L
    )

    private fun status(
        routes: Map<String, String> = emptyMap(),
        failures: List<String> = emptyList(),
        proof: String = "unavailable"
    ) = io.github.kvmy666.duostatusbar.hook.v3.IosV3SurfaceStatus(
        attached = true,
        reason = "none",
        creations = 1,
        hideRoutes = routes,
        hideFailures = failures,
        proof = proof
    )

    // ---- field fixtures ------------------------------------------------------------------------

    private data class Row(
        val surface: String,
        val mode: String,
        val seatW: Int?,
        val seatH: Int?,
        val shown: Boolean?,
        val gone: Boolean?,
        val draws: Int?,
        val host: String?,
        val stock: String,
        val tint: String,
        val verdict: String,
        val reason: String
    )

    private fun rows(name: String): List<Row> {
        val stream = javaClass.classLoader?.getResourceAsStream("replay/field-u1209/$name")
            ?: error("missing fixture replay/field-u1209/$name")
        return stream.bufferedReader().use { reader ->
            reader.readLines()
                .filter { it.isNotBlank() && !it.trimStart().startsWith("#") }
                .map { line ->
                    val c = line.split('\t')
                    Row(
                        surface = c[0],
                        mode = c[1],
                        seatW = c[2].toIntOrNull(),
                        seatH = c[3].toIntOrNull(),
                        shown = bool(c[4]),
                        gone = bool(c[5]),
                        draws = c[6].toIntOrNull(),
                        host = c[7].takeUnless { it == "unknown" || it == "-" },
                        stock = c[8],
                        tint = c[9],
                        verdict = c[10],
                        reason = c[11]
                    )
                }
        }
    }

    private fun bool(value: String): Boolean? = when (value) {
        "true" -> true
        "false" -> false
        else -> null
    }

    private fun factOf(row: Row) = SurfaceFact(
        surface = row.surface,
        mode = row.mode,
        pid = 1,
        host = row.host,
        seatW = row.seatW,
        seatH = row.seatH,
        shown = row.shown,
        goneAncestor = row.gone,
        drawsSinceScreenOn = row.draws,
        lastDrawAgeMs = null,
        stockHidden = row.stock,
        tint = row.tint,
        shared = "none"
    )

    @Test
    fun `the 1x1 seat fixture is seat below minimum`() {
        for (row in rows("surface-seat-1x1.tsv")) {
            val v = verdict(factOf(row))
            assertEquals(row.reason, v.reason)
            assertEquals(row.verdict, v.verdict)
        }
    }

    @Test
    fun `the gone ancestor fixture reports gone_ancestor`() {
        for (row in rows("surface-gone-ancestor.tsv")) {
            val v = verdict(factOf(row))
            assertEquals("gone_ancestor", v.reason)
        }
    }

    @Test
    fun `the owner acceptance fixture yields four visible surfaces`() {
        val fixtures = rows("surface-owner-visible.tsv")
        assertEquals(4, fixtures.size)
        for (row in fixtures) {
            val v = verdict(factOf(row))
            assertEquals("visible", v.verdict)
            assertEquals("none", v.reason)
        }
    }
}
