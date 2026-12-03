package io.github.kvmy666.duostatusbar.hook.v3

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R29: the diagnostics status is runtime-scoped for [IosV3Status.active] but the persisted beta opt-in
 * must survive a stopped v3 session, so a later report can still say the beta is on.
 */
class IosV3StatusTest {

    @After
    fun tearDown() {
        IosV3Status.reset()
        IosV3Status.beta = false
        IosV3Status.sharedShadeQs = false
        IosV3Status.publish(emptyMap())
    }

    @Test
    fun `reset clears the shared shade qs flag`() {
        IosV3Status.sharedShadeQs = true

        IosV3Status.reset()

        assertFalse(IosV3Status.sharedShadeQs)
    }

    @Test
    fun `reset clears active only and keeps the persisted beta`() {
        IosV3Status.active = true
        IosV3Status.beta = true

        IosV3Status.reset()

        assertFalse(IosV3Status.active)
        assertTrue("the persisted beta must survive reset", IosV3Status.beta)
    }

    @Test
    fun `publish replaces the published surface map`() {
        IosV3Status.publish(
            mapOf("home" to IosV3SurfaceStatus(attached = true, reason = "attached", creations = 1))
        )
        IosV3Status.publish(
            mapOf(
                "shade" to IosV3SurfaceStatus(
                    attached = false,
                    reason = "no_battery_node",
                    creations = 0
                )
            )
        )

        assertEquals(setOf("shade"), IosV3Status.surfaces.keys)
        assertEquals("no_battery_node", IosV3Status.surfaces["shade"]?.reason)
    }
}
