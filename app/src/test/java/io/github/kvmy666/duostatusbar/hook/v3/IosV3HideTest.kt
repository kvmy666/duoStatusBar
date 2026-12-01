package io.github.kvmy666.duostatusbar.hook.v3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The in-memory `icon_blacklist` plan and the AOSP augmenter.
 *
 * The plan is pure list maths: the user's order is preserved, our three owned slots are appended, and
 * `airplane` is never added because iOS keeps the system airplane icon (brainstorm conflict 2). The
 * augmenter must be harmless when the AOSP controller is absent, and it must never touch the secure
 * setting (Q11: in memory only). The Xposed API on the unit-test classpath is a stub that throws, which
 * is exactly the "class/runtime missing" case under [XposedHelpers.findClassIfExists].
 */
class IosV3HideTest {

    private val owned = linkedSetOf("battery", "wifi", "mobile")

    private fun plan(
        user: Set<String> = linkedSetOf(),
        ownedSlots: Set<String> = owned,
        enabled: Boolean = true,
        proven: Boolean = true
    ) = IosV3HidePlan(user, ownedSlots, enabled, proven)

    @Test
    fun `augmented preserves user order and appends the owned slots`() {
        val p = plan(linkedSetOf("alarm_clock", "wifi", "bluetooth"))
        assertEquals("alarm_clock,wifi,bluetooth,battery,mobile", p.augmented())
    }

    @Test
    fun `augmented does not duplicate a slot the user already hides`() {
        val p = plan(linkedSetOf("mobile", "battery"))
        assertEquals("mobile,battery,wifi", p.augmented())
    }

    @Test
    fun `restore returns exactly the user list`() {
        assertEquals("wifi,alarm_clock", plan(linkedSetOf("wifi", "alarm_clock")).restore())
        assertEquals("", plan(linkedSetOf()).restore())
    }

    @Test
    fun `airplane is never appended by the owned list`() {
        val p = plan(ownedSlots = linkedSetOf("battery", "wifi", "mobile", "airplane"))
        assertFalse(p.augmented().split(',').contains("airplane"))
    }

    @Test
    fun `a user airplane entry is preserved but never invented`() {
        val p = plan(linkedSetOf("airplane"), ownedSlots = linkedSetOf("battery", "wifi", "mobile"))
        assertEquals("airplane,battery,wifi,mobile", p.augmented())
        assertEquals("airplane", p.restore())
    }

    @Test
    fun `active needs both enabled and proven on every surface`() {
        assertTrue(plan(enabled = true, proven = true).active)
        assertFalse(plan(enabled = false, proven = true).active)
        assertFalse(plan(enabled = true, proven = false).active)
        assertFalse(plan(enabled = false, proven = false).active)
    }

    @Test
    fun `blacklist substitution only edits icon_blacklist while the plan is active`() {
        val active = plan(linkedSetOf("wifi"))
        assertEquals("wifi,battery,mobile", iosV3BlacklistValue("icon_blacklist", "wifi", active))
        assertEquals("wifi", iosV3BlacklistValue("icon_blacklist", "wifi", plan(proven = false)))
        assertEquals("wifi", iosV3BlacklistValue("icon_blacklist", "wifi", null))
        assertEquals("x", iosV3BlacklistValue("other_key", "x", active))
        assertEquals("wifi,battery,mobile", iosV3BlacklistValue("icon_blacklist", null, active))
    }

    @Test
    fun `augmenter with no controller is unavailable and every call is a safe no-op`() {
        val classLoader = IosV3HideTest::class.java.classLoader ?: ClassLoader.getSystemClassLoader()
        val augmenter = IosV3BlacklistAugmenter(classLoader) { null }
        assertFalse(augmenter.available)
        augmenter.activate(plan())
        augmenter.deactivate()
        augmenter.deactivate()
        assertFalse(augmenter.available)
    }

    @Test
    fun `activate after deactivate is a no-op when the controller is unavailable`() {
        val classLoader = IosV3HideTest::class.java.classLoader ?: ClassLoader.getSystemClassLoader()
        val augmenter = IosV3BlacklistAugmenter(classLoader) { "wifi" }
        assertFalse(augmenter.available)
        augmenter.deactivate()
        augmenter.activate(plan())
        assertFalse(augmenter.available)
        assertFalse(augmenter.hookedForTest())
        augmenter.deactivate()
    }

    @Test
    fun `the hook lifecycle installs once, releases and reinstalls`() {
        val lifecycle = BlacklistHookLifecycle()
        lifecycle.probe(true)
        var installs = 0
        assertTrue(lifecycle.ensureHooked { installs++; true })
        assertEquals(1, installs)
        assertTrue(lifecycle.ensureHooked { installs++; true })
        assertEquals("an already-hooked lifecycle must not reinstall", 1, installs)
        lifecycle.release()
        assertFalse(lifecycle.hooked)
        assertTrue(lifecycle.ensureHooked { installs++; true })
        assertEquals(2, installs)
    }

    @Test
    fun `a failed install leaves the lifecycle unhooked`() {
        val lifecycle = BlacklistHookLifecycle()
        lifecycle.probe(true)
        assertFalse(lifecycle.ensureHooked { false })
        assertFalse(lifecycle.hooked)
    }

    @Test
    fun `a failed first install leaves available false`() {
        val lifecycle = BlacklistHookLifecycle()
        lifecycle.probe(true)
        assertFalse(lifecycle.ensureHooked { false })
        assertFalse(lifecycle.available)
        assertFalse(lifecycle.hooked)
    }

    @Test
    fun `available survives release and a reinstall succeeds`() {
        val lifecycle = BlacklistHookLifecycle()
        lifecycle.probe(true)
        assertTrue(lifecycle.ensureHooked { true })
        lifecycle.release()
        assertFalse(lifecycle.hooked)
        assertTrue(lifecycle.available)
        assertTrue(lifecycle.ensureHooked { true })
        assertTrue(lifecycle.available)
    }

    @Test
    fun `a failed reinstall after release makes the route unavailable`() {
        val lifecycle = BlacklistHookLifecycle()
        lifecycle.probe(true)
        assertTrue(lifecycle.ensureHooked { true })
        lifecycle.release()
        assertFalse(lifecycle.ensureHooked { false })
        assertFalse(lifecycle.available)
        assertFalse(lifecycle.hooked)
    }

    @Test
    fun `probing the class absent clears available and hooked`() {
        val lifecycle = BlacklistHookLifecycle()
        lifecycle.probe(true)
        assertTrue(lifecycle.ensureHooked { true })
        lifecycle.probe(false)
        assertFalse(lifecycle.available)
        assertFalse(lifecycle.hooked)
    }

    @Test
    fun `an unavailable lifecycle never installs`() {
        val lifecycle = BlacklistHookLifecycle()
        lifecycle.probe(false)
        var installs = 0
        assertFalse(lifecycle.ensureHooked { installs++; true })
        assertEquals(0, installs)
    }

    @Test
    fun `the two production sources never write the secure setting`() {
        for (rel in listOf(
            "app/src/main/java/io/github/kvmy666/duostatusbar/hook/v3/IosV3Hide.kt",
            "app/src/main/java/io/github/kvmy666/duostatusbar/hook/v3/IosHideMatrix.kt"
        )) {
            val source = locate(rel).readText(Charsets.UTF_8)
            assertFalse("$rel must never reference Settings.*", source.contains("Settings."))
            assertFalse("$rel must never call a write", source.contains(".put("))
        }
    }

    @Test
    fun `the augmenter captures an existing controller through the AOSP method set`() {
        val source = locate(
            "app/src/main/java/io/github/kvmy666/duostatusbar/hook/v3/IosV3Hide.kt"
        ).readText(Charsets.UTF_8)
        for (method in listOf(
            "setIcon", "setIconVisibility", "addIconGroup",
            "removeIconGroup", "onSetIcon", "handleSet"
        )) {
            assertTrue("missing capture hook for $method", source.contains("\"$method\""))
        }
        assertTrue("the capture must dedupe per instance", source.contains("captured"))
        assertTrue(
            "the capture hooks must be best-effort, not gate availability",
            source.contains("hookAllMethods")
        )
    }

    private fun locate(relative: String): File =
        listOf(File(relative), File("../$relative"), File("../../$relative"))
            .firstOrNull { it.isFile }
            ?: throw AssertionError("$relative not found from ${File(".").absolutePath}")
}
