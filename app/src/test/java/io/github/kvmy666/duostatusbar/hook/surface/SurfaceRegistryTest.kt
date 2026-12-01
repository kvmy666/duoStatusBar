package io.github.kvmy666.duostatusbar.hook.surface

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R27-L2 (R4/D8/A1/A2): one registry owns home, keyguard, shade header and QS.
 *
 * The old code cached each root for the process (`DuoHook.kt:1196-1210,1693`), so a rotation, a second
 * shade window or a re-inflated keyguard strip kept drawing into a dead tree while the dump still said
 * "attached". These cases fail without the registry: rotation and the second shade window would never
 * re-adopt, the keyguard root was never re-resolved and no QS root existed at all.
 */
class SurfaceRegistryTest {

    @Test
    fun `rotation re-adopts the home root and bumps the generation`() {
        val registry = SurfaceRegistry()
        val portrait = Any()
        val landscape = Any()

        val first = registry.adopt(StatusSurface.HOME, portrait, live = true)
        assertEquals(SurfaceRegistry.Action.FIRST, first.action)
        assertEquals(1L, first.generation)
        assertNull(first.previous)

        val same = registry.adopt(StatusSurface.HOME, portrait, live = true)
        assertEquals(SurfaceRegistry.Action.SAME, same.action)
        assertEquals("a live root that did not change must not bump the generation", 1L, same.generation)

        val rotated = registry.adopt(StatusSurface.HOME, landscape, live = true)
        assertEquals(SurfaceRegistry.Action.CHANGED, rotated.action)
        assertEquals(2L, rotated.generation)
        assertSame(portrait, rotated.previous)
        assertSame(landscape, registry.root(StatusSurface.HOME))
    }

    @Test
    fun `a second shade window replaces the shade header root`() {
        val registry = SurfaceRegistry()
        val firstWindowHeader = Any()
        val secondWindowHeader = Any()

        assertEquals(
            SurfaceRegistry.Action.FIRST,
            registry.adopt(StatusSurface.SHADE_HEADER, firstWindowHeader, live = true).action
        )
        val replaced = registry.adopt(StatusSurface.SHADE_HEADER, secondWindowHeader, live = true)
        assertEquals(SurfaceRegistry.Action.CHANGED, replaced.action)
        assertSame(firstWindowHeader, replaced.previous)
        assertSame(secondWindowHeader, registry.root(StatusSurface.SHADE_HEADER))
    }

    @Test
    fun `a detached keyguard strip renews and a re-inflated one replaces`() {
        val registry = SurfaceRegistry()
        val strip = Any()
        val newStrip = Any()

        assertEquals(
            SurfaceRegistry.Action.FIRST,
            registry.adopt(StatusSurface.KEYGUARD, strip, live = true).action
        )

        // The cached strip lost its window: the surface is re-armed once, not on every later pass.
        val detached = registry.adopt(StatusSurface.KEYGUARD, strip, live = false)
        assertEquals(SurfaceRegistry.Action.RENEWED, detached.action)
        assertEquals(2L, detached.generation)
        val stillDetached = registry.adopt(StatusSurface.KEYGUARD, strip, live = false)
        assertEquals(SurfaceRegistry.Action.SAME, stillDetached.action)
        assertEquals(2L, stillDetached.generation)

        // A re-inflated strip is a different object: the new root wins.
        val reinflated = registry.adopt(StatusSurface.KEYGUARD, newStrip, live = true)
        assertEquals(SurfaceRegistry.Action.CHANGED, reinflated.action)
        assertSame(strip, reinflated.previous)
        assertEquals(3L, reinflated.generation)
        assertSame(newStrip, registry.root(StatusSurface.KEYGUARD))
    }

    @Test
    fun `the QS root is defined and comes from the qs header slot`() {
        val registry = SurfaceRegistry()
        val cluster = Any()

        assertEquals(SurfaceRegistry.Action.FIRST, registry.adopt(StatusSurface.QS, cluster, true).action)
        assertSame(cluster, registry.root(StatusSurface.QS))
        assertEquals(StatusSurface.QS, surfaceForSlot("qs header"))
        assertEquals(StatusSurface.KEYGUARD, surfaceForSlot("keyguard bar"))
        assertEquals(StatusSurface.SHADE_HEADER, surfaceForSlot("shade header"))
    }

    @Test
    fun `one element per surface`() {
        val registry = SurfaceRegistry()
        val first = Any()
        val second = Any()
        val otherSurface = Any()

        assertNull("the first claim has no previous element", registry.claim(StatusSurface.HOME, first))
        assertSame(first, registry.element(StatusSurface.HOME))
        assertSame(
            "a second element on the same surface must return the one to drop",
            first,
            registry.claim(StatusSurface.HOME, second)
        )
        assertSame(second, registry.element(StatusSurface.HOME))
        assertNull(
            "another surface may own its own element",
            registry.claim(StatusSurface.QS, otherSurface)
        )

        registry.releaseElement(StatusSurface.HOME, second)
        assertNull(registry.element(StatusSurface.HOME))
        assertSame(otherSurface, registry.element(StatusSurface.QS))

        registry.releaseAllElements()
        assertNull(registry.element(StatusSurface.QS))
    }

    @Test
    fun `the snapshot reports the surface generation recorded liveness and element`() {
        val registry = SurfaceRegistry()
        val root = Any()
        val element = Any()
        registry.adopt(StatusSurface.HOME, root, live = false)
        registry.claim(StatusSurface.HOME, element)
        registry.adopt(StatusSurface.QS, Any(), live = true)

        val snapshots = registry.snapshot()
        assertEquals(2, snapshots.size)

        val home = snapshots.single { it.surface == StatusSurface.HOME }
        assertEquals(1L, home.generation)
        assertFalse("live is the recorded fact, not a fresh measurement", home.live)
        assertSame(root, home.root)
        assertTrue(home.hasElement)

        val qs = snapshots.single { it.surface == StatusSurface.QS }
        assertTrue(qs.live)
        assertFalse(qs.hasElement)
    }

    @Test
    fun `the snapshot generation follows a re-adoption and the list is a copy`() {
        val registry = SurfaceRegistry()
        registry.adopt(StatusSurface.HOME, Any(), true)
        registry.adopt(StatusSurface.HOME, Any(), true)

        val first = registry.snapshot()
        assertEquals(2L, first.single().generation)

        @Suppress("UNCHECKED_CAST")
        (first as MutableList<Any?>).clear()
        assertEquals("clearing the returned list must not clear the registry", 1, registry.snapshot().size)
    }

    @Test
    fun `release and clear forget roots and elements`() {
        val registry = SurfaceRegistry()
        val root = Any()
        val element = Any()
        registry.adopt(StatusSurface.HOME, root, true)
        registry.claim(StatusSurface.HOME, element)

        registry.release(StatusSurface.HOME)
        assertNull(registry.root(StatusSurface.HOME))
        assertNull(registry.element(StatusSurface.HOME))
        assertEquals(0L, registry.generation(StatusSurface.HOME))

        registry.adopt(StatusSurface.HOME, root, true)
        registry.clear()
        assertNull(registry.root(StatusSurface.HOME))
        assertNull(registry.element(StatusSurface.HOME))
    }
}
