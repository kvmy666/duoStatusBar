package io.github.kvmy666.duostatusbar

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * R41-B2: the in-memory recent ring folds identical messages so a flood cannot push everything else
 * out, while every rendered line keeps the process/pid identity prefix.
 */
class RingDedupeTest {

    @Before
    fun setUp() {
        L.clearRecentForTest()
        ProcessIdentity.resetForTest()
    }

    @After
    fun tearDown() {
        ProcessIdentity.resetForTest()
        L.clearRecentForTest()
    }

    @Test
    fun `repeated identical messages collapse to one counted entry`() {
        ProcessIdentity.forceForTest("com.android.systemui", 777)
        repeat(5) { L.i("settings bridge receive: values=157 columns=157 using=157") }

        val lines = L.recentText().lines().filter { it.isNotBlank() }
        assertEquals(1, lines.size)
        val line = lines.single()
        assertTrue(line, line.contains("×5 first="))
        assertTrue(line, line.contains(" last="))
        assertTrue(line, line.contains("process=com.android.systemui pid=777 "))
    }

    @Test
    fun `distinct messages keep the identity prefix on every rendered line`() {
        ProcessIdentity.forceForTest("com.android.systemui", 778)
        L.i("one")
        L.i("two")
        L.i("one")

        val lines = L.recentText().lines().filter { it.isNotBlank() }
        assertEquals(2, lines.size)
        lines.forEach { assertTrue(it, it.contains("process=com.android.systemui pid=778 ")) }
        assertTrue(lines[0], lines[0].contains("×2"))
    }
}
