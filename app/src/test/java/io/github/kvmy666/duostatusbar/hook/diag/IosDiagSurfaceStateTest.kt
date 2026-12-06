package io.github.kvmy666.duostatusbar.hook.diag

import io.github.kvmy666.duostatusbar.hook.v3.IosV3SurfaceStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R37-AOSP B4: the v3 verdict vocabulary the AOSP 17 shade/QS evidence exercises. A host that owns the
 * battery node draws it (hide route `host`), and a node it shares with the shade/QS host is an expected
 * refusal (`node_shared`), not a failed attach.
 */
class IosDiagSurfaceStateTest {

    @Test
    fun `a host-owned battery piece is visible and installed`() {
        val status = IosV3SurfaceStatus(
            attached = true,
            reason = "anchor_hidden",
            creations = 1,
            hideRoutes = mapOf("battery" to "host")
        )

        val battery = IosDiagBlock.v3Pieces(listOf(status)).first { it.piece == "battery" }

        assertTrue("a host-owned battery is drawn by the host: $battery", battery.visible)
        assertTrue("the host installs the battery owner: $battery", battery.installed)
        assertEquals("the host counts as one install: $battery", 1, battery.installs)
    }

    @Test
    fun `a shared node refusal is unmeasured not failed`() {
        val status = IosV3SurfaceStatus(attached = false, reason = "node_shared", creations = 0)

        assertEquals("unmeasured", IosDiagBlock.v3SurfaceState("home", status))
    }

    @Test
    fun `a genuine attach failure is still failed`() {
        val status = IosV3SurfaceStatus(attached = false, reason = "host_unavailable", creations = 0)

        assertEquals("failed", IosDiagBlock.v3SurfaceState("home", status))
    }
}
