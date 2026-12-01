package io.github.kvmy666.duostatusbar.hook.v3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pure hide matrix (design.md §3 A.2b:164-198). Every family x surface x piece cell exists exactly
 * once, an iOS airplane is always stock (brainstorm conflict 2), OxygenOS stays on the frozen V2 path,
 * and an AOSP-style surface hides the whole Compose cluster while only the battery is structural.
 */
class IosHideMatrixTest {

    private val families = listOf(
        "oxygenos", "coloros", "samsung", "hyperos", "vivo",
        "honor", "motorola", "nothing", "aosp"
    )
    private val surfaces = listOf("home", "keyguard", "shade", "qs")
    private val pieces = listOf("wifi", "mobile", "data", "battery", "airplane")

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
    fun `airplane is stock everywhere it is proven and unverified elsewhere`() {
        for (family in families) {
            for (surface in surfaces) {
                val cell = IosHideMatrix.expected(family, surface, "airplane")
                assertNotNull("missing airplane cell $family/$surface", cell)
                assertEquals("airplane route on $family/$surface", "stock", cell!!.route)
                val expected = if (cell.tier == "unverified") "unverified" else "stock"
                assertEquals("airplane expected on $family/$surface", expected, cell.expected)
            }
        }
    }

    @Test
    fun `oxygenos home keeps every piece stock because v2 is frozen`() {
        for (piece in pieces) {
            val cell = IosHideMatrix.expected("oxygenos", "home", piece)!!
            assertEquals("oxygenos/home/$piece", "stock", cell.route)
            assertEquals("oxygenos/home/$piece", "stock", cell.expected)
        }
    }

    @Test
    fun `aosp hides the whole compose cluster and only the battery structurally`() {
        for (piece in listOf("wifi", "mobile", "data")) {
            val cell = IosHideMatrix.expected("aosp", "home", piece)!!
            assertEquals("compose", cell.route)
            assertEquals("hidden", cell.expected)
        }
        val battery = IosHideMatrix.expected("aosp", "home", "battery")!!
        assertEquals("struct", battery.route)
        assertEquals("hidden", battery.expected)
    }

    @Test
    fun `vendor families use the slot-or-view routes from the design`() {
        val vendors = families - "oxygenos" - "aosp"
        for (family in vendors) {
            assertEquals("both", IosHideMatrix.expected(family, "home", "wifi")!!.route)
            assertEquals("both", IosHideMatrix.expected(family, "home", "mobile")!!.route)
            assertEquals("view", IosHideMatrix.expected(family, "home", "data")!!.route)
            assertEquals("struct", IosHideMatrix.expected(family, "home", "battery")!!.route)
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
    }

    @Test
    fun `keyguard shade and qs are unverified on every family`() {
        for (family in families) {
            for (surface in listOf("keyguard", "shade", "qs")) {
                for (piece in pieces) {
                    val cell = IosHideMatrix.expected(family, surface, piece)!!
                    assertEquals(
                        "$family/$surface/$piece tier",
                        "unverified",
                        cell.tier
                    )
                    assertEquals(
                        "$family/$surface/$piece expected",
                        "unverified",
                        cell.expected
                    )
                }
            }
        }
    }

    @Test
    fun `home is hidden or stock and every other surface is unverified`() {
        for (family in families) {
            for (piece in pieces) {
                val home = IosHideMatrix.expected(family, "home", piece)!!
                assertTrue(
                    "home tier must not be unverified",
                    home.tier != "unverified"
                )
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
    fun `home keeps the family evidence tier`() {
        assertEquals("measured", IosHideMatrix.expected("oxygenos", "home", "wifi")!!.tier)
        assertEquals("vendor-static", IosHideMatrix.expected("coloros", "home", "wifi")!!.tier)
        assertEquals("vendor-static+field", IosHideMatrix.expected("samsung", "home", "wifi")!!.tier)
        assertEquals("emulator", IosHideMatrix.expected("aosp", "home", "wifi")!!.tier)
    }

    @Test
    fun `every cell cites the design section and line`() {
        for (cell in IosHideMatrix.coverage()) {
            assertTrue(
                "missing evidence for ${cell.family}/${cell.surface}/${cell.piece}: ${cell.reason}",
                cell.reason.contains("design.md") && cell.reason.contains("A.2b")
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
                "ios hide: surface=home slot=$slot route=slot state=hidden"
            )
            assertEquals(slot, piece, replay.hides.single().piece)
        }
        val unknown = IosHideReplay.parse(
            "ios hide: surface=home slot=clock route=slot state=hidden"
        )
        assertNull(unknown.hides.single().piece)
    }
}
