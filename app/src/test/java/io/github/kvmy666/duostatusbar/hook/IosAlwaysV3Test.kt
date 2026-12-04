package io.github.kvmy666.duostatusbar.hook

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R33: iOS mode always means the v3 engine. There is no beta setting and no V2 route, so an explicit
 * iOS request yields owner IOS and the key enters Mode.IOS on the very first apply.
 */
class IosAlwaysV3Test {

    private class FakeRuntime(override val mode: Mode) : ModeRuntime {
        override fun start() = Unit
        override fun stop() = Unit
    }

    @After
    fun tearDown() {
        ModeKeyController.resetForTest()
    }

    @Test
    fun `ios mode without any beta field yields owner IOS`() {
        val settings = ModuleSettings.DEFAULT.copy(iosMode = true)
        val next = featureSetFor(
            settings,
            adbOverride = null,
            iosDrawingReady = true,
            otherOrientationEnabled = false
        )

        assertEquals(BarOwner.IOS, next.owner)
        assertTrue("iOS mode must want the v3 runtime", next.iosRuntime)
        assertEquals(DuoRenderer.NONE, next.renderer)
    }

    @Test
    fun `entering IOS constructs the registered runtime and never a V2 object`() {
        var created = 0
        ModeKeyController.register(Mode.IOS, ModeFactory {
            created++
            FakeRuntime(Mode.IOS)
        })

        val proof = ModeKeyController.enter(Mode.IOS)

        assertTrue("the iOS enter must build the runtime", proof.built)
        assertEquals("the v3 factory must run once", 1, created)
        assertEquals(Mode.IOS, ModeKeyController.current())

        ModeKeyController.enter(Mode.OFF)
        assertEquals(Mode.OFF, ModeKeyController.current())
    }

    @Test
    fun `the hook has no beta gate and no V2 route branch`() {
        val code = hookSource("DuoHook.kt")
        assertTrue("iOS mode must take the v3 branch", code.contains("val v3Wanted = next.iosRuntime"))
        for (removed in listOf(
            "iosV3Beta",
            "IosRoute",
            "resolveIosRoute",
            "activateIosV2",
            "IosBatteryV2",
            "IosResourceEngine",
            "IosStructuralBattery",
            "IosIconOrder"
        )) {
            assertFalse("$removed must be gone from the hook", code.contains(removed))
        }
    }

    private fun hookSource(name: String): String {
        val rel = "src/main/java/io/github/kvmy666/duostatusbar/hook/$name"
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("$name not found from ${File(".").absolutePath}")
        return file.readText()
    }
}
