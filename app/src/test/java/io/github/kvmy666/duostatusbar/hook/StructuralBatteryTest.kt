package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R34/B2: the structural battery host is not part of the restored 2.0.2 hide path.
 *
 * The structural (Compose sibling) battery route was added after 2.0.2 by `8b99c5e` (ledger §3 #114,
 * ContainerFinder = RESTORE-TO-102). 2.0.2 uses the role-based `findBattery`/`findShadeBattery`, so
 * `ContainerFinder.findBatteryHost` is gone. The Duo legacy host that used it is deleted in P2e; this
 * pins the kept finder.
 */
class StructuralBatteryTest {

    private fun file(rel: String): String {
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("$rel not found from ${File(".").absolutePath}")
        return file.readText()
    }

    @Test
    fun `the structural battery host is gone from the finder`() {
        val finder = file("src/main/java/io/github/kvmy666/duostatusbar/hook/ContainerFinder.kt")
        assertFalse("findBatteryHost is a post-2.0.2 route (ledger §3 #114)", finder.contains("findBatteryHost"))
    }

    @Test
    fun `the 2_0_2 role-based battery lookups remain`() {
        val finder = file("src/main/java/io/github/kvmy666/duostatusbar/hook/ContainerFinder.kt")
        assertTrue(finder.contains("fun findBattery("))
        assertTrue(finder.contains("fun findShadeBattery("))
    }
}
