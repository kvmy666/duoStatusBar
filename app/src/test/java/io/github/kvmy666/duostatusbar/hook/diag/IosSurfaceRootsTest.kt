package io.github.kvmy666.duostatusbar.hook.diag

import android.app.Activity
import android.content.Context
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.rom.RomDetection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * §3.1: the surface resolver names the five surfaces in order, maps the extra-bar pairs, and reports a
 * missing root as `attached=false, class=none`. Keyguard/QS ids do not resolve under Robolectric — the
 * unmeasured-ROM state — so those are asserted as missing/null, never guessed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosSurfaceRootsTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val rom = RomDetection.forThisRom("unknown", "unknown", "unknown", "unknown")
    private val activity: Activity =
        Robolectric.buildActivity(Activity::class.java).setup().get()

    private fun attachedRoot(): FrameLayout {
        val root = FrameLayout(activity)
        activity.setContentView(root)
        root.layout(0, 0, 1080, 200)
        return root
    }

    /** A class whose simple name satisfies [io.github.kvmy666.duostatusbar.hook.ContainerFinder.findBar]. */
    private class KeyguardStatusBarFrame(context: Context) : FrameLayout(context)

    @Test
    fun `a direct keyguard root wins over the structural fallback`() {
        val shade = KeyguardStatusBarFrame(activity)
        val direct = FrameLayout(activity)

        val surfaces = IosSurfaceRoots.resolve(
            context,
            null,
            listOf("shade window" to shade),
            rom,
            directKeyguard = direct
        )

        assertSame(direct, surfaces.first { it.name == "keyguard" }.root)
    }

    @Test
    fun `the structural keyguard fallback still resolves without a direct root`() {
        val shade = KeyguardStatusBarFrame(activity)

        val surfaces = IosSurfaceRoots.resolve(
            context,
            null,
            listOf("shade window" to shade),
            rom
        )

        assertSame(shade, surfaces.first { it.name == "keyguard" }.root)
    }

    @Test
    fun `an unlocked detached direct keyguard root is kept and reported not attached`() {
        val direct = FrameLayout(context)

        val surfaces = IosSurfaceRoots.resolve(
            context,
            null,
            emptyList(),
            rom,
            directKeyguard = direct
        )
        val fact = IosSurfaceRoots.facts(surfaces).first { it.name == "keyguard" }

        assertSame("the direct root is not discarded when it is unattached", direct,
            surfaces.first { it.name == "keyguard" }.root)
        assertEquals(false, fact.attached)
        assertEquals("none", fact.rootClass)
    }

    @Test
    fun `names and order are fixed`() {
        val surfaces = IosSurfaceRoots.resolve(context, attachedRoot(), emptyList(), rom)
        assertEquals(
            listOf("home", "keyguard", "shade", "header", "qs"),
            surfaces.map { it.name }
        )
    }

    @Test
    fun `extra pairs map shade and header without confusing them`() {
        val header = View(context)
        val shade = FrameLayout(context)
        val surfaces = IosSurfaceRoots.resolve(
            context,
            null,
            listOf("shade header" to header, "shade window" to shade),
            rom
        )
        assertSame(shade, surfaces.first { it.name == "shade" }.root)
        assertSame(header, surfaces.first { it.name == "header" }.root)
        assertNull(surfaces.first { it.name == "home" }.root)
        assertNull(surfaces.first { it.name == "keyguard" }.root)
        assertNull(surfaces.first { it.name == "qs" }.root)
    }

    @Test
    fun `resolve never throws with no roots`() {
        val surfaces = IosSurfaceRoots.resolve(context, null, emptyList(), rom)
        assertEquals(5, surfaces.size)
        assertEquals(0, surfaces.count { it.root != null })
    }

    @Test
    fun `facts report attachment and class`() {
        val attached = attachedRoot()
        val facts = IosSurfaceRoots.facts(
            listOf(IosSurface("home", attached), IosSurface("keyguard", null))
        )
        assertEquals(true, facts[0].attached)
        assertEquals("FrameLayout", facts[0].rootClass)
        assertEquals(false, facts[1].attached)
        assertEquals("none", facts[1].rootClass)
    }

    @Test
    fun `an unattached view is not attached and has no class`() {
        val detached = FrameLayout(context)
        val facts = IosSurfaceRoots.facts(listOf(IosSurface("shade", detached)))
        assertEquals(false, facts[0].attached)
        assertEquals("none", facts[0].rootClass)
    }
}
