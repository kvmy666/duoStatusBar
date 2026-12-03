package io.github.kvmy666.duostatusbar.settings

import io.github.kvmy666.duostatusbar.BuildConfig
import io.github.kvmy666.duostatusbar.ProcessIdentity
import io.github.kvmy666.duostatusbar.hook.BarOwner
import io.github.kvmy666.duostatusbar.hook.hookStatusText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The shared-header flag is one `v3SharedShadeQs=<value>` field in the compact status text. Only a
 * positive `true`/`1` counts; a missing, malformed or differently-cased value must leave the Shade tab
 * usable.
 */
class IosV3SharedShadeTest {

    @Before
    fun pinIdentity() {
        ProcessIdentity.forceForTest("com.android.systemui", 4321)
    }

    @After
    fun releaseIdentity() {
        ProcessIdentity.resetForTest()
    }

    @Test
    fun `true and one are the only enabled values`() {
        assertTrue(IosV3SharedShade.parse("stage=1 v3SharedShadeQs=true renderer=Rive"))
        assertTrue(IosV3SharedShade.parse("v3SharedShadeQs=1"))
        assertTrue(IosV3SharedShade.parse("stage=1\u00b7v3SharedShadeQs=true\u00b7renderer=Rive"))
        assertTrue(IosV3SharedShade.parse("stage=1\tv3SharedShadeQs=1\nrenderer=Rive"))
    }

    @Test
    fun `false and zero are disabled`() {
        assertFalse(IosV3SharedShade.parse("stage=1 v3SharedShadeQs=false renderer=Rive"))
        assertFalse(IosV3SharedShade.parse("v3SharedShadeQs=0"))
    }

    @Test
    fun `absent, empty and malformed values are disabled`() {
        assertFalse(IosV3SharedShade.parse(null))
        assertFalse(IosV3SharedShade.parse(""))
        assertFalse(IosV3SharedShade.parse("stage=1 renderer=Rive"))
        assertFalse(IosV3SharedShade.parse("v3SharedShadeQs="))
        assertFalse(IosV3SharedShade.parse("v3SharedShadeQs=yes"))
        assertFalse(IosV3SharedShade.parse("v3SharedShadeQs=TRUE"))
        assertFalse(IosV3SharedShade.parse("v3SharedShadeQs=truex"))
    }

    @Test
    fun `the field must be a whole token`() {
        assertFalse(IosV3SharedShade.parse("xv3SharedShadeQs=true"))
        assertFalse(IosV3SharedShade.parse("foo=v3SharedShadeQs=true"))
    }

    // R31 end-to-end: the app parser reads the exact compact status the hook builds, so the preview
    // follows the runtime's shared-header decision without parsing the diagnostic dump.
    @Test
    fun `the app parser reads the hook compact status end to end`() {
        val shared = hookStatusText(
            owner = BarOwner.IOS.tag,
            stage = 2,
            renderer = "Rive",
            attached = true,
            settings = null,
            riveAttempts = 0,
            v3SharedShadeQs = true
        )
        assertEquals(
            "process=com.android.systemui pid=4321 · owner=ios · stage=2 · renderer=Rive · " +
                "attached=true · riveAttempts=0 · v3SharedShadeQs=true · " +
                "hookCode=${BuildConfig.VERSION_CODE}",
            shared
        )
        assertTrue("a shared status must parse true: $shared", IosV3SharedShade.parse(shared))

        val notShared = hookStatusText(
            owner = BarOwner.IOS.tag,
            stage = 2,
            renderer = "Rive",
            attached = true,
            settings = null,
            riveAttempts = 0,
            v3SharedShadeQs = false
        )
        assertFalse("an explicit false must parse false: $notShared", IosV3SharedShade.parse(notShared))

        val absent = hookStatusText(
            owner = BarOwner.IOS.tag,
            stage = 2,
            renderer = "Rive",
            attached = true,
            settings = null,
            riveAttempts = 0
        )
        assertFalse("an absent field must parse false: $absent", IosV3SharedShade.parse(absent))
    }
}
