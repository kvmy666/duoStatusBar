package io.github.kvmy666.duostatusbar.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R43-C item 2: a repeated authoritative settings push whose revision/owner is already committed must
 * skip the apply (and therefore the diagnostic walk). Rotation, unreachable snapshots, the first apply
 * and pending mode changes must still apply.
 */
class SettingsApplyNoOpTest {

    private fun skip(
        authoritative: Boolean = true,
        revision: Long? = 19_345L,
        lastCommittedRevision: Long = 19_345L,
        owner: BarOwner = BarOwner.IOS,
        lastCommittedOwner: BarOwner? = BarOwner.IOS,
        applySavedSize: Boolean = false,
        modePending: BarOwner? = null
    ): Boolean = shouldSkipRepeatedSettingsApply(
        authoritative = authoritative,
        revision = revision,
        lastCommittedRevision = lastCommittedRevision,
        owner = owner,
        lastCommittedOwner = lastCommittedOwner,
        applySavedSize = applySavedSize,
        modePending = modePending
    )

    @Test
    fun `the same authoritative revision and owner is skipped`() {
        assertTrue(skip())
    }

    @Test
    fun `a different revision is applied`() {
        assertFalse(skip(revision = 19_346L))
    }

    @Test
    fun `a different owner is applied`() {
        assertFalse(skip(owner = BarOwner.DUO))
        assertFalse(skip(lastCommittedOwner = BarOwner.DUO))
    }

    @Test
    fun `a non-authoritative snapshot is applied`() {
        assertFalse(skip(authoritative = false))
    }

    @Test
    fun `a null revision is applied`() {
        assertFalse(skip(revision = null))
    }

    @Test
    fun `a pending rotation is applied`() {
        assertFalse(skip(applySavedSize = true))
    }

    @Test
    fun `a pending mode change is applied`() {
        assertFalse(skip(modePending = BarOwner.DUO))
    }

    @Test
    fun `the first apply is never skipped`() {
        assertFalse(skip(lastCommittedRevision = Long.MIN_VALUE))
        assertFalse(skip(lastCommittedRevision = Long.MIN_VALUE, lastCommittedOwner = null))
    }

    /**
     * R34/B4 ordering: a duplicate same-revision push must return at the no-op guard without touching a
     * pending deferred iOS start. The only pre-guard cancel belongs to the unreachable-snapshot branch,
     * and a real apply still cancels after the guard (before the kill-switch path).
     */
    @Test
    fun `a duplicate no-op apply cannot cancel a pending iOS start`() {
        // Whitespace is collapsed so indentation or line breaks cannot break the pins.
        val code = duoHookSource().replace(Regex("\\s+"), " ")
        val start = code.indexOf("private val settingsApply")
        assertTrue("DuoHook.kt must declare `private val settingsApply`", start >= 0)
        val guard = code.indexOf("shouldSkipRepeatedSettingsApply(", start)
        assertTrue(
            "settingsApply must call shouldSkipRepeatedSettingsApply",
            guard > start
        )
        val unreachable = code.indexOf("snapshot == null && !snap.authoritative", start)
        assertTrue("the unreachable-snapshot branch must exist", unreachable > start)
        val unreachableReturn = code.indexOf("return@guard", unreachable)
        assertTrue("the unreachable-snapshot branch must return", unreachableReturn > unreachable)

        val beforeGuard = code.substring(start, guard)
        val cancels = Regex("cancelDeferredIosStart\\s*\\(\\s*\\)").findAll(beforeGuard).toList()
        assertEquals(
            "between settingsApply and the no-op guard there must be exactly one " +
                "cancelDeferredIosStart(), the unreachable-snapshot branch:\n$beforeGuard",
            1,
            cancels.size
        )
        val preGuardCancel = cancels.single().range.first
        assertTrue(
            "the pre-guard cancel must sit inside the snapshot==null branch, before its " +
                "return@guard:\n$beforeGuard",
            preGuardCancel > unreachable - start && preGuardCancel < unreachableReturn - start
        )

        val afterGuard = code.substring(guard)
        val v3Wanted = afterGuard.indexOf("val v3Wanted")
        assertTrue("the kill-switch path must follow the no-op guard", v3Wanted >= 0)
        val postGuardCancel = Regex("cancelDeferredIosStart\\s*\\(\\s*\\)").find(afterGuard)
        assertTrue(
            "a real apply must cancel the deferred iOS start after the guard and before " +
                "val v3Wanted:\n$afterGuard",
            postGuardCancel != null && postGuardCancel.range.first < v3Wanted
        )
    }

    private fun duoHookSource(): String {
        val rel = "src/main/java/io/github/kvmy666/duostatusbar/hook/DuoHook.kt"
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("DuoHook.kt not found from ${File(".").absolutePath}")
        return file.readText(Charsets.UTF_8)
    }
}
