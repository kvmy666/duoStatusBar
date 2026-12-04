package io.github.kvmy666.duostatusbar.hook.v3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pure hide matrix (design.md §3 A.2b:164-198, R30 hide routes). Every family x surface x piece
 * cell exists exactly once, an iOS airplane is always stock (brainstorm conflict 2), OxygenOS is measured
 * on the same v3 routes as the other families (docs/test-cases.md:190 K-1), the battery is held at 0x0,
 * and the families whose decoded corpus has the icon-container ignore list route Wi-Fi/mobile through
 * `ignored_slots` with a `view` fallback.
 */
class IosHideMatrixTest {

    private val families = listOf(
        "oxygenos", "coloros", "samsung", "hyperos", "vivo",
        "honor", "motorola", "nothing", "aosp", "flyme", "oneui9"
    )
    private val surfaces = listOf("home", "keyguard", "shade", "qs")
    private val pieces = listOf("wifi", "mobile", "data", "battery", "airplane")

    /** Families whose decoded corpus exposes the icon container's own ignore list. */
    private val ignoredFamilies =
        listOf("oxygenos", "coloros", "samsung", "hyperos", "vivo", "aosp", "flyme")

    /** Families with no corpus ignore list: the safe view route. */
    private val viewFamilies = listOf("honor", "motorola", "nothing")

    @Test
    fun `the matrix has one cell per family surface and piece with no gaps`() {
        val cells = IosHideMatrix.coverage()
        assertEquals(families.size * surfaces.size * pieces.size, cells.size)
        val keys = cells.map { Triple(it.family, it.surface, it.piece) }
        assertEquals("duplicate cells in the matrix", keys.size, keys.toSet().size)
        for (family in families) {
            for (surface in surfaces) {
                for (piece in pieces) {
                    assertNotNull(
                        "missing cell $family/$surface/$piece",
                        IosHideMatrix.expected(family, surface, piece)
                    )
                }
            }
        }
    }

    @Test
    fun `airplane is stock everywhere and proved families hold the battery`() {
        for (family in families) {
            for (surface in surfaces) {
                val airplane = IosHideMatrix.expected(family, surface, "airplane")
                assertNotNull("missing airplane cell $family/$surface", airplane)
                assertEquals("airplane route on $family/$surface", "stock", airplane!!.route)
                assertEquals("airplane fallback on $family/$surface", "none", airplane.fallback)
                val expected = if (airplane.tier == "unverified") "unverified" else "stock"
                assertEquals("airplane expected on $family/$surface", expected, airplane.expected)

                val battery = IosHideMatrix.expected(family, surface, "battery")!!
                assertEquals("battery route on $family/$surface", "hold", battery.route)
                assertEquals("battery fallback on $family/$surface", "none", battery.fallback)
            }
        }
    }

    @Test
    fun `oxygenos home uses the v3 routes measured on build 131`() {
        val expectedRoutes = mapOf(
            "wifi" to "ignored_slots",
            "mobile" to "ignored_slots",
            "data" to "view",
            "battery" to "hold",
            "airplane" to "stock"
        )
        for ((piece, route) in expectedRoutes) {
            val cell = IosHideMatrix.expected("oxygenos", "home", piece)!!
            assertEquals("oxygenos/home/$piece route", route, cell.route)
            assertEquals(
                "oxygenos/home/$piece expected",
                if (piece == "airplane") "stock" else "hidden",
                cell.expected
            )
        }
    }

    @Test
    fun `corpus families route wifi and mobile through the ignored slots and data through view`() {
        for (family in ignoredFamilies) {
            for (surface in surfaces) {
                val wifi = IosHideMatrix.expected(family, surface, "wifi")!!
                val mobile = IosHideMatrix.expected(family, surface, "mobile")!!
                val data = IosHideMatrix.expected(family, surface, "data")!!
                assertEquals("$family/$surface/wifi", "ignored_slots", wifi.route)
                assertEquals("$family/$surface/mobile", "ignored_slots", mobile.route)
                assertEquals("$family/$surface/data", "view", data.route)
                if (wifi.tier != "unverified") {
                    assertEquals("$family/$surface/wifi expected", "hidden", wifi.expected)
                    assertEquals("$family/$surface/mobile expected", "hidden", mobile.expected)
                    assertEquals("$family/$surface/data expected", "hidden", data.expected)
                }
            }
        }
    }

    @Test
    fun `view families keep the safe view route`() {
        for (family in viewFamilies) {
            for (surface in surfaces) {
                for (piece in listOf("wifi", "mobile", "data")) {
                    assertEquals("$family/$surface/$piece", "view",
                        IosHideMatrix.expected(family, surface, piece)!!.route)
                }
            }
        }
    }

    @Test
    fun `every ignored slots cell falls back to view and every hold cell has no fallback`() {
        for (cell in IosHideMatrix.coverage()) {
            val expectedFallback = if (cell.route == "ignored_slots") "view" else "none"
            assertEquals(
                "${cell.family}/${cell.surface}/${cell.piece} fallback",
                expectedFallback,
                cell.fallback
            )
        }
    }

    @Test
    fun `every expected route is a supported token`() {
        for (cell in IosHideMatrix.coverage()) {
            assertTrue(
                "unsupported route ${cell.route} for ${cell.family}/${cell.surface}/${cell.piece}",
                cell.route in IosHideMatrix.ROUTES
            )
        }
        assertEquals(
            setOf("stock", "view", "compose", "ignored_slots", "hold"),
            IosHideMatrix.ROUTES
        )
        assertFalse(IosHideMatrix.ROUTES.any { it == "slot" || it == "both" || it == "struct" })
    }

    @Test
    fun `keyguard shade and qs are unverified on every family`() {
        for (family in families) {
            for (surface in listOf("keyguard", "shade", "qs")) {
                for (piece in pieces) {
                    val cell = IosHideMatrix.expected(family, surface, piece)!!
                    assertEquals("$family/$surface/$piece tier", "unverified", cell.tier)
                    assertEquals("$family/$surface/$piece expected", "unverified", cell.expected)
                }
            }
        }
    }

    @Test
    fun `home is hidden or stock except the undecoded One UI 9 row`() {
        for (family in families) {
            for (piece in pieces) {
                val home = IosHideMatrix.expected(family, "home", piece)!!
                if (family == "oneui9") {
                    assertEquals("oneui9/home/$piece tier", "unverified", home.tier)
                    assertEquals("oneui9/home/$piece expected", "unverified", home.expected)
                    continue
                }
                assertTrue("home tier must not be unverified for $family", home.tier != "unverified")
                assertTrue(
                    "${family}/home/$piece expected=${home.expected}",
                    home.expected == "hidden" || home.expected == "stock"
                )
                for (surface in listOf("keyguard", "shade", "qs")) {
                    assertEquals(
                        "$family/$surface/$piece",
                        "unverified",
                        IosHideMatrix.expected(family, surface, piece)!!.expected
                    )
                }
            }
        }
    }

    @Test
    fun `one UI 9 keeps the view compose route and is never promoted`() {
        val wifi = IosHideMatrix.expected("oneui9", "home", "wifi")!!
        val mobile = IosHideMatrix.expected("oneui9", "home", "mobile")!!
        val data = IosHideMatrix.expected("oneui9", "home", "data")!!
        val battery = IosHideMatrix.expected("oneui9", "home", "battery")!!
        assertEquals("view", wifi.route)
        assertEquals("view", mobile.route)
        assertEquals("view", data.route)
        assertEquals("hold", battery.route)
        assertEquals("unverified", wifi.expected)
        assertEquals("unverified", mobile.expected)
        assertEquals("unverified", data.expected)
        assertEquals("unverified", battery.expected)
        assertTrue("oneui9 must not be a measured tier", wifi.tier == "unverified")
        assertTrue("oneui9 reason must say the tree is undecoded", wifi.reason.contains("UNVERIFIED"))
    }

    @Test
    fun `a bare BlockableLinearLayout keeps the view fallback`() {
        // vivo OriginOS 6: the AOSP FQCN extends BlockableLinearLayout and has the list; a bare
        // BlockableLinearLayout does not, so the ignored-slot route must fall back to the view route.
        val wifi = IosHideMatrix.expected("vivo", "home", "wifi")!!
        assertEquals("ignored_slots", wifi.route)
        assertEquals("view", wifi.fallback)
    }

    @Test
    fun `home keeps the family evidence tier`() {
        assertEquals("measured", IosHideMatrix.expected("oxygenos", "home", "wifi")!!.tier)
        assertEquals("vendor-static", IosHideMatrix.expected("coloros", "home", "wifi")!!.tier)
        assertEquals("vendor-static+field", IosHideMatrix.expected("samsung", "home", "wifi")!!.tier)
        assertEquals("emulator", IosHideMatrix.expected("aosp", "home", "wifi")!!.tier)
        assertEquals("vendor-static", IosHideMatrix.expected("flyme", "home", "wifi")!!.tier)
        assertEquals("unverified", IosHideMatrix.expected("oneui9", "home", "wifi")!!.tier)
    }

    @Test
    fun `every cell cites the relative vendor-sysui corpus`() {
        for (cell in IosHideMatrix.coverage()) {
            assertTrue(
                "missing corpus evidence for ${cell.family}/${cell.surface}/${cell.piece}: ${cell.reason}",
                cell.reason.contains("vendor-sysui")
            )
            assertFalse(
                "an absolute home path leaks into ${cell.family}: ${cell.reason}",
                cell.reason.contains("/home/")
            )
        }
    }

    @Test
    fun `an unknown family has no cell`() {
        assertNull(IosHideMatrix.expected("nokia", "home", "wifi"))
    }

    @Test
    fun `composite stock slot names map to their pieces and unknown stays null`() {
        val expected = mapOf(
            "mobile_combo" to "mobile",
            "wifi_combo" to "wifi",
            "battery_combo" to "battery",
            "mobile_group" to "mobile",
            "data_type" to "data",
            "mobile_signal" to "mobile"
        )
        for ((slot, piece) in expected) {
            val replay = IosHideReplay.parse(
                "ios hide: surface=home slot=$slot route=view state=proven"
            )
            assertEquals(slot, piece, replay.hides.single().piece)
        }
        val unknown = IosHideReplay.parse(
            "ios hide: surface=home slot=clock route=view state=proven"
        )
        assertNull(unknown.hides.single().piece)
    }
}
