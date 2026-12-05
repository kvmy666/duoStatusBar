package io.github.kvmy666.duostatusbar.settings

import io.github.kvmy666.duostatusbar.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * R36b-P1: the module reports a frozen mode change as `modePending=<duo|ios|off>` in the status line.
 * These tests pin the parser against the exact shape HookReporter emits, including the boundaries that
 * separate the field from its neighbours.
 */
class ModePendingTest {

    private val status =
        "process=com.android.systemui pid=2841 · owner=duo · stage=2 · renderer=Rive " +
            "· modePending=off · hookCode=147"

    private fun withValue(value: String): String =
        status.replace("modePending=off", "modePending=$value")

    @Test
    fun `off is read from the HookReporter status shape`() {
        assertEquals("off", ModePending.read(status))
    }

    @Test
    fun `duo is read`() {
        assertEquals("duo", ModePending.read(withValue("duo")))
    }

    @Test
    fun `ios is read`() {
        assertEquals("ios", ModePending.read(withValue("ios")))
    }

    @Test
    fun `absent field is null`() {
        assertNull(ModePending.read("process=com.android.systemui pid=2841 · owner=duo · hookCode=147"))
        assertNull(ModePending.read(""))
        assertNull(ModePending.read(null))
    }

    @Test
    fun `malformed value is null`() {
        assertNull(ModePending.read(withValue("banana")))
    }

    @Test
    fun `a field-like substring inside another token does not match`() {
        assertNull(ModePending.read(status.replace("modePending=off", "xmodePending=duo")))
        assertNull(ModePending.read(status.replace("modePending=off", "modePending=duoExtra")))
        assertNull(ModePending.read(status.replace("modePending=off", "modePending=duo_extra")))
    }

    @Test
    fun `none normalises to off`() {
        assertEquals("off", ModePending.read(withValue("none")))
    }

    @Test
    fun `labelRes maps the three tags and falls back to off`() {
        assertEquals(R.string.mode_pending_duo, ModePending.labelRes(ModePending.DUO))
        assertEquals(R.string.mode_pending_ios, ModePending.labelRes(ModePending.IOS))
        assertEquals(R.string.mode_pending_off, ModePending.labelRes(ModePending.OFF))
        assertEquals(R.string.mode_pending_off, ModePending.labelRes("banana"))
    }
}
