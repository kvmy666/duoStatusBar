package io.github.kvmy666.duostatusbar.settings

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The shared-header flag is one `v3SharedShadeQs=<value>` field in the compact status text. Only a
 * positive `true`/`1` counts; a missing, malformed or differently-cased value must leave the Shade tab
 * usable.
 */
class IosV3SharedShadeTest {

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
}
