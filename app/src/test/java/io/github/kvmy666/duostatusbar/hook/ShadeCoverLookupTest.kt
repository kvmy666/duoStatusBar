package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** R19 addendum item 9: the ROM has shipped both Boolean and boolean forms of this method. */
class ShadeCoverLookupTest {

    private class Boxed {
        @Suppress("unused") fun onShadeOrQsExpanded(expanded: java.lang.Boolean) {}
    }

    private class Primitive {
        @Suppress("unused") fun onShadeOrQsExpanded(expanded: Boolean) {}
    }

    private open class Base {
        @Suppress("unused") fun onShadeOrQsExpanded(expanded: Boolean) {}
    }

    private class Inherited : Base()

    private class Neither {
        @Suppress("unused") fun onShadeOrQsExpanded(expanded: Int) {}
    }

    @Test
    fun `finds the boxed Boolean one-argument method`() {
        assertEquals(
            java.lang.Boolean::class.java,
            ShadeCoverLookup.find(Boxed::class.java)?.parameterTypes?.single()
        )
    }

    @Test
    fun `finds the primitive boolean one-argument method`() {
        assertEquals(
            Boolean::class.javaPrimitiveType,
            ShadeCoverLookup.find(Primitive::class.java)?.parameterTypes?.single()
        )
    }

    @Test
    fun `finds an inherited method`() {
        assertEquals(
            Boolean::class.javaPrimitiveType,
            ShadeCoverLookup.find(Inherited::class.java)?.parameterTypes?.single()
        )
    }

    @Test
    fun `returns null when only another parameter type exists`() {
        assertNull(ShadeCoverLookup.find(Neither::class.java))
    }
}
