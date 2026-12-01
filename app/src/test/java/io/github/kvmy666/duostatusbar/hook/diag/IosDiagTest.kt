package io.github.kvmy666.duostatusbar.hook.diag

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * The once-per-process store behind the R26 logging upgrade: a line is stored on first observation and
 * re-emitted from the snapshot on later dumps, and `note` only reports a change when the text actually
 * moved. Bounded and blank-safe, because it runs inside SystemUI and must never throw.
 */
class IosDiagTest {

    @After
    fun tearDown() {
        IosDiag.resetForTest()
    }

    @Test
    fun `record stores once and reports only the first time`() {
        assertTrue(IosDiag.record("surface:home", "ios surface root: surface=home"))
        assertFalse(IosDiag.record("surface:home", "ios surface root: surface=home"))
        assertTrue(IosDiag.has("surface:home"))
        assertEquals(1, IosDiag.count())
        assertEquals(listOf("ios surface root: surface=home"), IosDiag.snapshot())
    }

    @Test
    fun `note inserts then updates only when the text changed`() {
        assertTrue(IosDiag.note("hide:home:wifi", "ios hide: state=stock"))
        val first = IosDiag.snapshot()
        assertFalse(IosDiag.note("hide:home:wifi", "ios hide: state=stock"))
        assertEquals(first, IosDiag.snapshot())
        assertTrue(IosDiag.note("hide:home:wifi", "ios hide: state=proven"))
        assertEquals(listOf("ios hide: state=proven"), IosDiag.snapshot())
    }

    @Test
    fun `snapshot keeps insertion order and filters by key prefix`() {
        IosDiag.record("surface:home", "line-home")
        IosDiag.record("surface:keyguard", "line-keyguard")
        IosDiag.record("readers:wifi", "line-wifi")
        IosDiag.record("surface:shade", "line-shade")
        assertEquals(listOf("line-home", "line-keyguard", "line-wifi", "line-shade"), IosDiag.snapshot())
        assertEquals(listOf("line-home", "line-keyguard", "line-shade"), IosDiag.snapshot("surface:"))
        assertEquals(3, IosDiag.count("surface:"))
        assertEquals(1, IosDiag.count("readers:"))
    }

    @Test
    fun `note keeps the original position of an updated key`() {
        IosDiag.record("a", "one")
        IosDiag.record("b", "two")
        IosDiag.note("a", "uno")
        assertEquals(listOf("uno", "two"), IosDiag.snapshot())
    }

    @Test
    fun `resetForTest clears the store`() {
        IosDiag.record("a", "one")
        IosDiag.resetForTest()
        assertEquals(0, IosDiag.count())
        assertFalse(IosDiag.has("a"))
        assertTrue(IosDiag.snapshot().isEmpty())
    }

    @Test
    fun `a line is capped at 240 characters`() {
        assertTrue(IosDiag.record("long", "x".repeat(1000)))
        val stored = IosDiag.snapshot().single()
        assertEquals(IosDiag.MAX_LINE, stored.length)
        assertEquals(240, IosDiag.MAX_LINE)
    }

    @Test
    fun `blank lines are rejected and do not create a key`() {
        assertFalse(IosDiag.record("blank", "   "))
        assertFalse(IosDiag.record("blank", "\n\t\r"))
        assertFalse(IosDiag.has("blank"))
        assertTrue(IosDiag.record("real", "  kept  "))
        assertFalse(IosDiag.note("real", "   "))
        assertEquals(listOf("kept"), IosDiag.snapshot())
    }

    @Test
    fun `newlines become spaces and the line is trimmed`() {
        IosDiag.record("multi", "  ios surface root:\nsurface=home\r\n")
        val stored = IosDiag.snapshot().single()
        assertFalse(stored.contains('\n'))
        assertFalse(stored.contains('\r'))
        assertEquals("ios surface root: surface=home", stored)
    }

    @Test
    fun `recording is thread safe and a duplicate key wins once`() {
        val threads = 8
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val wins = AtomicInteger()
        repeat(threads) {
            Thread {
                start.await()
                if (IosDiag.record("same", "line")) wins.incrementAndGet()
                done.countDown()
            }.start()
        }
        start.countDown()
        done.await()
        assertEquals(1, wins.get())
        assertEquals(1, IosDiag.count())
    }
}
