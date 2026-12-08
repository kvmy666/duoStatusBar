package io.github.kvmy666.duostatusbar.hook.diag

import android.content.Context
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R37-A1: the pure formatting of a view into a report token and the exact host/row/size line shapes.
 * Tokens carry only a class name and a resource entry name (or an identity hash) - never a package
 * path, text, tag or content description.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HostFactsTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `null views are dashes`() {
        assertEquals("-", HostFacts.viewToken(null))
        assertEquals("-", HostFacts.sizeToken(null))
    }

    @Test
    fun `a plain frame layout without an id falls back to an identity hash`() {
        val token = HostFacts.viewToken(FrameLayout(context))
        assertTrue(token, token.startsWith("FrameLayout#0x"))
    }

    @Test
    fun `size token reports the measured bounds`() {
        val view = FrameLayout(context)
        view.layout(0, 0, 10, 20)
        assertEquals("10x20", HostFacts.sizeToken(view))
    }

    @Test
    fun `the four lines have their exact shapes with null views`() {
        assertEquals(
            "duo host: stage=duo_host_home state=ready candidate=- size=- row=- reason=ok",
            HostFacts.hostLine("home", "ready", null, null, "ok")
        )
        assertEquals(
            "duo row: surface=home host=- size=- seat=40x40 draw=3 container=- " +
                "lastDrawAgeMs=unknown",
            HostFacts.rowLine("home", null, 40, 40, 3, null)
        )
        assertEquals(
            "duo size: stage=duo_size state=ready side=1 height=2 base=3 cap=4 " +
                "ink=5x6 capSource=root owner=home",
            HostFacts.sizeLine(1, 2, 3, 4, 5, 6, "root", "home")
        )
    }

    @Test
    fun `the draw age token carries the measured number and parses back`() {
        val line = HostFacts.rowLine("home", null, 40, 40, 3, null, 1250L)
        assertTrue(line.endsWith("lastDrawAgeMs=1250"))
        val parsed = Regex("""lastDrawAgeMs=(\S+)""").find(line)?.groupValues?.getOrNull(1)
        assertEquals("1250", parsed)
        assertEquals(1250L, parsed?.toLong())
    }
}
