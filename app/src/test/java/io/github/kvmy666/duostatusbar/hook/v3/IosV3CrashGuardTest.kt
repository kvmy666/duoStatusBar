package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R31b fix 4: the v3 crash-loop guard, built from the phone evidence.
 *
 * `phone-r31/crash.txt:277-330` records two SystemUI deaths at 13:42:55.850 (PID 23383) and
 * 13:42:59.680 (PID 26611): a 3.83 s gap, each ~100-270 ms after a QS v3 attach/hold failure, followed
 * by LSPosed safe mode. The guard counts **deaths**, so the start after the first death is allowed
 * (death 1), the start after the second consecutive death trips (death 2), and the next start is
 * disabled.
 *
 * Clearing is keyed to the beta flag and the version code only — never `DuoPrefs.revision`, which bumps
 * on every unrelated settings save and must not resurrect the crash loop.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosV3CrashGuardTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun clearSettings() {
        resetKeys()
    }

    // ---------------------------------------------------------------- begin / death counting

    @Test
    fun `first v3 attempt arms without tripping`() {
        val guard = IosV3CrashGuard(context)

        val decision = guard.begin(VERSION, beta = true)

        assertEquals(Decision.Enabled, decision)
        assertEquals("a fresh arm records zero deaths", 0, readInt(IosV3CrashGuard.KEY_ATTEMPTS))
        assertTrue(readLong(IosV3CrashGuard.KEY_ATTEMPT_AT) > 0L)
        assertEquals(1, readInt(IosV3CrashGuard.KEY_GUARD_BETA))
        assertFalse(guard.tripped())
        assertNull(guard.statusLine())
    }

    @Test
    fun `one recorded death does not trip, the second consecutive death trips`() {
        val first = IosV3CrashGuard(context)
        assertEquals(Decision.Enabled, first.begin(VERSION, beta = true))

        // PID 23383 died at 13:42:55.850, before proving healthy.
        moveAttemptBack(CRASH_GAP_MS)

        val second = IosV3CrashGuard(context)
        assertEquals(
            "the start after one death must still run",
            Decision.Enabled,
            second.begin(VERSION, beta = true)
        )
        assertEquals("one death recorded", 1, readInt(IosV3CrashGuard.KEY_ATTEMPTS))
        assertFalse(second.tripped())

        // PID 26611 died at 13:42:59.680, 3.83 s later.
        moveAttemptBack(CRASH_GAP_MS)

        val third = IosV3CrashGuard(context)
        assertEquals(
            "the start after two consecutive deaths must be refused",
            Decision.Disabled(IosV3CrashGuard.REASON_REPEAT_CRASH),
            third.begin(VERSION, beta = true)
        )
        assertEquals(2, readInt(IosV3CrashGuard.KEY_ATTEMPTS))
        assertTrue(third.tripped())
        assertEquals(
            IosV3CrashGuard.REASON_REPEAT_CRASH,
            readString(IosV3CrashGuard.KEY_GUARD_REASON)
        )
        assertEquals(1, readInt(IosV3CrashGuard.KEY_GUARD_BETA))
    }

    @Test
    fun `an unrelated settings change cannot clear a tripped guard`() {
        val trippedGuard = tripOnSecondDeath()

        // Same process: another settings apply calls begin with the same beta and gets the cached
        // Disabled decision. There is deliberately no revision argument that a save could move.
        assertEquals(
            Decision.Disabled(IosV3CrashGuard.REASON_REPEAT_CRASH),
            trippedGuard.begin(VERSION, beta = true)
        )
        assertTrue(trippedGuard.tripped())

        // Next process: the stored reason still wins for the same version and beta.
        val nextProcess = IosV3CrashGuard(context)
        assertEquals(
            Decision.Disabled(IosV3CrashGuard.REASON_REPEAT_CRASH),
            nextProcess.begin(VERSION, beta = true)
        )
        assertTrue(nextProcess.tripped())
        assertEquals(
            IosV3CrashGuard.REASON_REPEAT_CRASH,
            readString(IosV3CrashGuard.KEY_GUARD_REASON)
        )
    }

    @Test
    fun `toggling beta off then on clears a tripped guard`() {
        val guard = tripOnSecondDeath()

        assertEquals(Decision.Enabled, guard.begin(VERSION, beta = false))
        assertFalse(guard.tripped())
        assertEquals("", readString(IosV3CrashGuard.KEY_GUARD_REASON))
        assertEquals(0, readInt(IosV3CrashGuard.KEY_GUARD_BETA))

        assertEquals(Decision.Enabled, guard.begin(VERSION, beta = true))
        assertFalse(guard.tripped())
        assertEquals("", readString(IosV3CrashGuard.KEY_GUARD_REASON))
        assertEquals(1, readInt(IosV3CrashGuard.KEY_GUARD_BETA))
        assertEquals(0, readInt(IosV3CrashGuard.KEY_ATTEMPTS))
    }

    @Test
    fun `healthy process clears deaths and the next process arms cleanly`() {
        val first = IosV3CrashGuard(context)
        assertEquals(Decision.Enabled, first.begin(VERSION, beta = true))
        // The process survived the healthy threshold: integration calls noteHealthy.
        first.noteHealthy()

        assertEquals(0, readInt(IosV3CrashGuard.KEY_ATTEMPTS))
        assertEquals(0L, readLong(IosV3CrashGuard.KEY_ATTEMPT_AT))

        val second = IosV3CrashGuard(context)
        assertEquals(Decision.Enabled, second.begin(VERSION, beta = true))
        assertFalse(second.tripped())
        assertEquals(0, readInt(IosV3CrashGuard.KEY_ATTEMPTS))
    }

    @Test
    fun `an attempt older than the healthy threshold is not a death`() {
        val first = IosV3CrashGuard(context)
        assertEquals(Decision.Enabled, first.begin(VERSION, beta = true))
        // The previous process lived past HEALTHY_MS but never called noteHealthy (integration gap).
        moveAttemptBack(IosV3CrashGuard.HEALTHY_MS + 1_000L)

        val second = IosV3CrashGuard(context)
        assertEquals(Decision.Enabled, second.begin(VERSION, beta = true))
        assertFalse(second.tripped())
        assertEquals(0, readInt(IosV3CrashGuard.KEY_ATTEMPTS))
    }

    @Test
    fun `guard is counted once per process`() {
        val guard = IosV3CrashGuard(context)
        val first = guard.begin(VERSION, beta = true)
        val armedAt = readLong(IosV3CrashGuard.KEY_ATTEMPT_AT)

        // The second call must not record a death (attempts would become 1 and eventually trip).
        val second = guard.begin(VERSION, beta = true)

        assertEquals(first, second)
        assertEquals(0, readInt(IosV3CrashGuard.KEY_ATTEMPTS))
        assertEquals(armedAt, readLong(IosV3CrashGuard.KEY_ATTEMPT_AT))
        assertFalse(guard.tripped())
    }

    // ---------------------------------------------------------------- clear rules

    @Test
    fun `a new version code clears a tripped guard`() {
        tripOnSecondDeath()

        val upgraded = IosV3CrashGuard(context)
        val decision = upgraded.begin(VERSION + 1, beta = true)

        assertEquals(Decision.Enabled, decision)
        assertFalse(upgraded.tripped())
        assertEquals("", readString(IosV3CrashGuard.KEY_GUARD_REASON))
        assertEquals(VERSION + 1, readInt(IosV3CrashGuard.KEY_GUARD_CODE))
        assertEquals(1, readInt(IosV3CrashGuard.KEY_GUARD_BETA))
        assertEquals("a fresh build starts at zero deaths", 0, readInt(IosV3CrashGuard.KEY_ATTEMPTS))
    }

    @Test
    fun `the reason and status line disappear once a new version clears the guard`() {
        tripOnSecondDeath()
        val old = IosV3CrashGuard(context)
        old.begin(VERSION, beta = true)
        assertNotNull(old.statusLine())

        val upgraded = IosV3CrashGuard(context)
        upgraded.begin(VERSION + 1, beta = true)

        assertNull(upgraded.statusLine())
    }

    // ---------------------------------------------------------------- caught path failures

    @Test
    fun `a single path failure does not trip but a second does`() {
        val guard = IosV3CrashGuard(context)
        guard.begin(VERSION, beta = true)

        assertTrue("the first caught failure must not disable the path", guard.notePathFailure("attach_throw"))
        assertFalse(guard.tripped())
        assertNull(guard.statusLine())

        assertFalse("the second caught failure must disable the path", guard.notePathFailure("attach_throw"))
        assertTrue(guard.tripped())
        assertEquals("attach_throw", readString(IosV3CrashGuard.KEY_GUARD_REASON))
        assertEquals("v3 guard: tripped reason=attach_throw", guard.statusLine())
    }

    @Test
    fun `a caught throw after a recorded death trips`() {
        val first = IosV3CrashGuard(context)
        assertEquals(Decision.Enabled, first.begin(VERSION, beta = true))
        moveAttemptBack(CRASH_GAP_MS)

        val afterDeath = IosV3CrashGuard(context)
        assertEquals(Decision.Enabled, afterDeath.begin(VERSION, beta = true))
        assertEquals(1, readInt(IosV3CrashGuard.KEY_ATTEMPTS))

        // Death 1 + one caught incident = two incidents: the path is disabled.
        assertFalse(afterDeath.notePathFailure("hold_throw"))
        assertTrue(afterDeath.tripped())
        assertEquals("hold_throw", readString(IosV3CrashGuard.KEY_GUARD_REASON))
    }

    // ---------------------------------------------------------------- persistence / status line

    @Test
    fun `tripped guard persists across processes and reports the status line`() {
        tripOnSecondDeath()

        val nextProcess = IosV3CrashGuard(context)
        val decision = nextProcess.begin(VERSION, beta = true)

        assertEquals(Decision.Disabled(IosV3CrashGuard.REASON_REPEAT_CRASH), decision)
        assertTrue(nextProcess.tripped())
        assertEquals(
            "v3 guard: tripped reason=repeat_crash",
            nextProcess.statusLine()
        )
    }

    // ---------------------------------------------------------------- pure decide()

    @Test
    fun `decide arms a fresh guard`() {
        assertEquals(Decision.Enabled, decide(attempts = 0, attemptAt = 0L))
    }

    @Test
    fun `decide records the first death without tripping`() {
        assertEquals(
            Decision.Enabled,
            decide(attempts = 0, attemptAt = NOW - CRASH_GAP_MS)
        )
    }

    @Test
    fun `decide trips on the second consecutive death`() {
        assertEquals(
            Decision.Disabled(IosV3CrashGuard.REASON_REPEAT_CRASH),
            decide(attempts = 1, attemptAt = NOW - CRASH_GAP_MS)
        )
    }

    @Test
    fun `decide treats a process that survived the healthy threshold as healthy`() {
        assertEquals(
            Decision.Enabled,
            decide(attempts = 1, attemptAt = NOW - IosV3CrashGuard.HEALTHY_MS)
        )
    }

    @Test
    fun `decide ignores a death at or beyond the arm window`() {
        assertEquals(
            Decision.Enabled,
            decide(attempts = 1, attemptAt = NOW - IosV3CrashGuard.ARM_WINDOW_MS)
        )
    }

    @Test
    fun `decide keeps a stored guard reason`() {
        assertEquals(
            Decision.Disabled("attach_throw"),
            decide(attempts = 2, attemptAt = NOW - 100L, storedReason = "attach_throw")
        )
    }

    @Test
    fun `decide clears on a new version code`() {
        assertEquals(
            Decision.Enabled,
            decide(
                attempts = 2,
                attemptAt = NOW - 100L,
                storedReason = IosV3CrashGuard.REASON_REPEAT_CRASH,
                versionCode = VERSION + 1
            )
        )
    }

    @Test
    fun `decide clears on a beta flip`() {
        assertEquals(
            "true -> false",
            Decision.Enabled,
            decide(
                attempts = 2,
                attemptAt = NOW - 100L,
                storedReason = IosV3CrashGuard.REASON_REPEAT_CRASH,
                storedBeta = true,
                beta = false
            )
        )
        assertEquals(
            "false -> true",
            Decision.Enabled,
            decide(
                attempts = 2,
                attemptAt = NOW - 100L,
                storedReason = IosV3CrashGuard.REASON_REPEAT_CRASH,
                storedBeta = false,
                beta = true
            )
        )
    }

    // ---------------------------------------------------------------- helpers

    /**
     * Walks the exact evidence path: process 1 dies, process 2 records death 1 and dies, process 3
     * (3.83 s after 13:42:55.850) records death 2 and is disabled.
     */
    private fun tripOnSecondDeath(): IosV3CrashGuard {
        val first = IosV3CrashGuard(context)
        assertEquals(Decision.Enabled, first.begin(VERSION, beta = true))
        moveAttemptBack(CRASH_GAP_MS)

        val second = IosV3CrashGuard(context)
        assertEquals(Decision.Enabled, second.begin(VERSION, beta = true))
        assertEquals(1, readInt(IosV3CrashGuard.KEY_ATTEMPTS))
        moveAttemptBack(CRASH_GAP_MS)

        val third = IosV3CrashGuard(context)
        assertEquals(
            Decision.Disabled(IosV3CrashGuard.REASON_REPEAT_CRASH),
            third.begin(VERSION, beta = true)
        )
        assertTrue(third.tripped())
        return third
    }

    /** Moves the recorded attempt back so a new guard sees a death [ageMs] ago. */
    private fun moveAttemptBack(ageMs: Long) {
        Settings.Global.putLong(
            context.contentResolver,
            IosV3CrashGuard.KEY_ATTEMPT_AT,
            System.currentTimeMillis() - ageMs
        )
    }

    private fun resetKeys() {
        val resolver = context.contentResolver
        Settings.Global.putInt(resolver, IosV3CrashGuard.KEY_ATTEMPTS, 0)
        Settings.Global.putLong(resolver, IosV3CrashGuard.KEY_ATTEMPT_AT, 0L)
        Settings.Global.putString(resolver, IosV3CrashGuard.KEY_GUARD_REASON, "")
        Settings.Global.putLong(resolver, IosV3CrashGuard.KEY_GUARD_AT, 0L)
        Settings.Global.putInt(resolver, IosV3CrashGuard.KEY_GUARD_CODE, 0)
        Settings.Global.putInt(resolver, IosV3CrashGuard.KEY_GUARD_BETA, 0)
    }

    private fun readInt(key: String): Int =
        Settings.Global.getInt(context.contentResolver, key, Int.MIN_VALUE)

    private fun readLong(key: String): Long =
        Settings.Global.getLong(context.contentResolver, key, Long.MIN_VALUE)

    private fun readString(key: String): String =
        Settings.Global.getString(context.contentResolver, key) ?: ""

    private fun decide(
        attempts: Int,
        attemptAt: Long,
        storedReason: String = "",
        beta: Boolean = true,
        storedBeta: Boolean = true,
        versionCode: Int = VERSION,
        storedCode: Int = VERSION
    ): Decision = IosV3CrashGuard.decide(
        attempts = attempts,
        attemptAt = attemptAt,
        nowMs = NOW,
        windowMs = IosV3CrashGuard.ARM_WINDOW_MS,
        healthyMs = IosV3CrashGuard.HEALTHY_MS,
        versionCode = versionCode,
        storedCode = storedCode,
        storedBeta = storedBeta,
        beta = beta,
        storedReason = storedReason
    )

    private companion object {
        const val VERSION = 42

        /** 13:42:55.850 -> 13:42:59.680, the two phone deaths. */
        const val CRASH_GAP_MS = 3_830L

        /** A fixed "now" for the pure decide() tests. */
        const val NOW = 1_700_000_000_000L
    }
}
