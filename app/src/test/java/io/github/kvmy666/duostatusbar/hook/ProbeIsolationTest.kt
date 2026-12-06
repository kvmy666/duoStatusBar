package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.provider.Settings
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Runtime
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Surface
import io.github.kvmy666.duostatusbar.hook.v3.IosV3ViewHider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R36-P2f F1: the isolation counter is wired inline at the real iOS hot entry points. On p151 the
 * installer resolved `IosV3Runtime`/`IosV3ViewHider` through SystemUI's loader and failed with
 * `ClassNotFoundException` in every mode (`DuoProbe probe hook absent class:...`), so the counter never
 * fired. The fix removes that loader path and counts at the entry points instead.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ProbeIsolationTest {

    private lateinit var context: Context

    /**
     * Records every class request. Its parent is the bootstrap loader, so a request for a module class
     * would fail loudly instead of silently resolving from the test classpath.
     */
    private class TrackingLoader : ClassLoader(null) {
        val requested = ArrayList<String>()

        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            requested += name
            return super.loadClass(name, resolve)
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        DuoProbe.resetForTest()
        ModeKeyController.resetForTest()
        L.clearRecentForTest()
        Settings.Global.putInt(context.contentResolver, DuoProbe.KEY, 0)
    }

    @After
    fun tearDown() {
        DuoProbe.resetForTest()
        ModeKeyController.resetForTest()
        Settings.Global.putInt(context.contentResolver, DuoProbe.KEY, 0)
    }

    private fun enableProbe() {
        // Keep the real Xposed installer out of the counter test; the loader test exercises it directly.
        DuoProbe.setInstallerForTest {
            object : DuoProbe.ProbeHookInstaller {
                override fun install(loader: ClassLoader): Int = 0
                override fun uninstall() {}
            }
        }
        Settings.Global.putInt(context.contentResolver, DuoProbe.KEY, 1)
        DuoProbe.apply(context)
        L.clearRecentForTest()
    }

    @Test
    fun `the real installer never asks SystemUI's loader for a module class`() {
        val loader = TrackingLoader()
        val installer = XposedProbeHooks()
        try {
            // Platform View hooks may fail on the JVM; installViewHooks catches each one.
            installer.install(loader)
        } finally {
            installer.uninstall()
        }

        val moduleRequests = loader.requested.filter { it.startsWith("io.github.kvmy666.duostatusbar") }
        assertTrue(
            "no module class may be resolved through SystemUI's loader; requested=${loader.requested}",
            moduleRequests.isEmpty()
        )
    }

    @Test
    fun `the three iOS entry points increment isolation while Duo is active`() {
        ModeKeyController.attachLegacyDuo { }
        enableProbe()

        val registry = ActiveRegistry()
        val runtime = IosV3Runtime(
            context = context,
            registry = registry,
            classLoader = context.classLoader,
            systemUiPackage = "com.android.systemui",
            family = { "oxygenos" },
            rootFor = { null },
            settings = { ModuleSettings.DEFAULT },
            beta = { false },
            clockId = 0,
            keyguardLockedProvider = { false }
        )
        val hider = IosV3ViewHider()

        DuoProbe.beginPullForTest()
        // Not started: each call still counts at its very first line, before the started guard.
        runtime.attachPass()
        runtime.onPanelState(qsExpanded = false, notificationExpanded = false)
        assertEquals(
            "rowHideIsCurrent keeps its false return when no state is remembered",
            false,
            hider.rowHideIsCurrent(IosV3Surface.HOME, FrameLayout(context))
        )
        DuoProbe.endPullForTest()

        val text = L.recentText()
        assertTrue("all three foreign entries counted", text.contains("foreignCalls=3"))
        assertTrue(text.contains("attachPass:1"))
        assertTrue(text.contains("onPanelState:1"))
        assertTrue(text.contains("rowHideIsCurrent:1"))
    }

    /**
     * Source pin for the call placement: the entry points must count before their `started` guard, so a
     * non-started runtime still proves the wiring.
     */
    @Test
    fun `the entry points count before their started guard and never hook a class by name`() {
        val runtime = code("v3/IosV3Runtime.kt")
        val attach = runtime.indexOf("DuoProbe.noteEntry(\"ios\", \"attachPass\")")
        val attachGuard = runtime.indexOf("if (!started) return", attach)
        assertTrue("attachPass counts before its started guard", attach >= 0 && attachGuard > attach)

        val panel = runtime.indexOf("DuoProbe.noteEntry(\"ios\", \"onPanelState\")")
        val panelGuard = runtime.indexOf("if (!started) return", panel)
        assertTrue("onPanelState counts before its started guard", panel >= 0 && panelGuard > panel)

        assertTrue(
            "rowHideIsCurrent counts at its first line",
            code("v3/IosV3HideRoute.kt")
                .contains("DuoProbe.noteEntry(\"ios\", \"rowHideIsCurrent\")")
        )

        val probe = code("DuoProbe.kt")
        assertFalse(
            "the installer must not resolve a module class through a loader",
            probe.contains("findClass(spec.className")
        )
        assertFalse(
            "the installer must not name the iOS classes it used to hook",
            probe.contains("IosV3Runtime") || probe.contains("IosV3ViewHider")
        )
    }

    private fun code(rel: String): String {
        val path = "src/main/java/io/github/kvmy666/duostatusbar/hook/$rel"
        val file = listOf(java.io.File(path), java.io.File("app/$path"), java.io.File("../$path"))
            .firstOrNull { it.isFile }
            ?: throw AssertionError("$path not found from ${java.io.File(".").absolutePath}")
        return file.readText()
    }
}
