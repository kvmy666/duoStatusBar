package io.github.kvmy666.duostatusbar.hook.rom

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R20 Lane A: the no-guessing guard over the shipped capability table.
 *
 * Every claim must name its evidence, a MEASURED status may only come from a MEASURED tier, and no
 * family except the CPH2747 OxygenOS reference may claim measured data. When a future edit adds a
 * vendor row without proof, this test fails before the row can steer a user's status bar.
 */
class CapabilityTableEvidenceTest {

    @Test
    fun `every capability piece carries nonblank evidence`() {
        CapabilityTable.allFamilies().forEach { family ->
            (family.duo.values + family.ios.values).forEach { piece ->
                assertTrue(
                    "piece ${family.family}/${piece.id} must name its evidence",
                    piece.evidence.isNotBlank()
                )
            }
        }
    }

    @Test
    fun `evidence names a durable source and never a scratch path`() {
        CapabilityTable.allFamilies().forEach { family ->
            (family.duo.values + family.ios.values).forEach { piece ->
                assertTrue(
                    "piece ${family.family}/${piece.id} evidence must name .pm/ or reverse/: " +
                        piece.evidence,
                    piece.evidence.contains(".pm/") || piece.evidence.contains("reverse/")
                )
                assertFalse(
                    "piece ${family.family}/${piece.id} evidence may not name /tmp: ${piece.evidence}",
                    piece.evidence.contains("/tmp")
                )
            }
        }
    }

    @Test
    fun `measured status requires a measured tier`() {
        CapabilityTable.allFamilies().forEach { family ->
            (family.duo.values + family.ios.values).forEach { piece ->
                if (piece.status == CapabilityStatus.MEASURED) {
                    assertTrue(
                        "MEASURED status on ${family.family}/${piece.id} requires tier MEASURED, " +
                            "was ${piece.tier}",
                        piece.tier == CapabilityTier.MEASURED
                    )
                }
            }
        }
    }

    @Test
    fun `vendor static tier stays vendor static or partial`() {
        CapabilityTable.allFamilies().forEach { family ->
            (family.duo.values + family.ios.values).forEach { piece ->
                if (piece.tier == CapabilityTier.VENDOR_STATIC) {
                    assertTrue(
                        "vendor-static tier on ${family.family}/${piece.id} may not claim " +
                            "${piece.status}",
                        piece.status == CapabilityStatus.VENDOR_STATIC ||
                            piece.status == CapabilityStatus.PARTIAL ||
                            piece.status == CapabilityStatus.UNSUPPORTED ||
                            piece.status == CapabilityStatus.UNVERIFIED
                    )
                }
            }
        }
    }

    @Test
    fun `only oxygenos has measured tier entries`() {
        CapabilityTable.allFamilies()
            .filter { it.family != "oxygenos" }
            .forEach { family ->
                (family.duo.values + family.ios.values).forEach { piece ->
                    assertNotEquals(
                        "unmeasured family ${family.family}/${piece.id} may not claim a measured tier",
                        CapabilityTier.MEASURED,
                        piece.tier
                    )
                }
            }
    }

    @Test
    fun `only oxygenos is marked measured`() {
        CapabilityTable.allFamilies().forEach { family ->
            if (family.family == "oxygenos") {
                assertTrue("oxygenos is the CPH2747 measured reference", family.measured)
            } else {
                assertFalse("${family.family} is not a measured device", family.measured)
            }
        }
    }
}
