package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R27: the airplane ownership must be wired through every hide path, not just the pure helper. These
 * are source pins because the host needs a live SystemUI tree; they fail if a later edit drops the
 * owned set from one call site or stops re-applying when the renderer changes.
 */
class DuoIconHostOwnedAirplaneTest {

    private fun source(): String {
        val rel = "src/main/java/io/github/kvmy666/duostatusbar/hook/DuoIconHost.kt"
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("DuoIconHost.kt not found from ${File(".").absolutePath}")
        return file.readText()
    }

    /** The body of [signature] up to the next member, so an assertion cannot match a sibling. */
    private fun body(code: String, signature: String): String {
        val start = code.indexOf(signature)
        assertTrue("$signature not found in DuoIconHost.kt", start >= 0)
        val rest = code.substring(start + signature.length)
        val end = listOf("\n    /**", "\n    private ", "\n    fun ", "\n    internal ", "\n    val ")
            .map { rest.indexOf(it) }
            .filter { it >= 0 }
            .minOrNull() ?: rest.length
        return rest.substring(0, end)
    }

    @Test
    fun `render re-applies hiding when the owned set changes`() {
        val code = source()
        val render = body(code, "fun render(v: DuoVisual")
        assertTrue("render must refresh the owned sets", render.contains("refreshOwnedHiding()"))
        assertTrue("render must remember the middle mode", render.contains("lastMiddleMode = v.middleMode"))
    }

    @Test
    fun `every hide path passes the owned set`() {
        val code = source()

        val hideStock = body(code, "private fun hideStock(")
        assertTrue(hideStock.contains("owned: Set<StockIconKind>"))
        assertTrue("hideStock must forward owned to hideReplaced", hideStock.contains(", owned)"))

        val slotStock = body(code, "private fun hideSlotStock(")
        assertTrue(
            "each extra-bar hide must use that slot's owned set",
            slotStock.split("owned = slot.owned").size - 1 >= 3
        )

        val reapply = body(code, "fun reapplyHiding()")
        assertTrue(reapply.contains("owned = ownedMain"))

        val ready = body(code, "private fun onElementReady(")
        assertTrue(ready.contains("owned = ownedMain"))
        assertTrue("the ready pass must recompute ownership", ready.contains("ownedStockKinds("))
    }

    @Test
    fun `the arrival path checks the airplane kind against the owned set`() {
        val code = source()
        val arrived = body(code, "private fun hideArrivedIcon(")
        assertTrue(arrived.contains("owned: Set<StockIconKind>"))
        assertTrue("an arriving owned airplane must be hidden", arrived.contains("kind in owned"))
    }

    @Test
    fun `teardown forgets the owned set`() {
        val code = source()
        val teardown = body(code, "fun teardown(")
        assertTrue(teardown.contains("ownedMain = emptySet()"))
    }
}
