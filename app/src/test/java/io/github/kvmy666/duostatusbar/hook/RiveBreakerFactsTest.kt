package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.diag.StageTrace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** R37: the Rive breaker facts are read-only; reading them cannot move the counter or the ledger. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RiveBreakerFactsTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        Settings.Global.putInt(context.contentResolver, DuoGuard.KEY_ATTEMPTS, 0)
        Settings.Global.putLong(context.contentResolver, DuoGuard.KEY_ATTEMPT_AT, 0L)
        StageTrace.resetForTest()
    }

    @Test
    fun `reading twice leaves the attempts and timestamp unchanged and records no stop`() {
        Settings.Global.putInt(context.contentResolver, DuoGuard.KEY_ATTEMPTS, 1)
        val guard = DuoGuard(context)

        val first = guard.riveBreakerFacts()
        val second = guard.riveBreakerFacts()

        assertEquals(1, first.attempts)
        assertEquals(1, second.attempts)
        assertNull("no timestamp means ageMs is absent", first.ageMs)
        assertTrue(first.allowed)
        assertFalse(first.attempted)
        assertEquals(
            "no StageTrace stop from a read",
            emptyList<String>(),
            StageTrace.lines()
        )
        assertEquals(1, Settings.Global.getInt(context.contentResolver, DuoGuard.KEY_ATTEMPTS, -1))
    }

    @Test
    fun `a full count that is not stale is refused without a side effect`() {
        Settings.Global.putInt(context.contentResolver, DuoGuard.KEY_ATTEMPTS, 2)
        Settings.Global.putLong(context.contentResolver, DuoGuard.KEY_ATTEMPT_AT, System.currentTimeMillis())
        val guard = DuoGuard(context)

        val facts = guard.riveBreakerFacts()

        assertEquals(2, facts.attempts)
        assertFalse("a live full count is refused", facts.allowed)
        assertTrue(facts.ageMs != null)
        assertEquals("a read never writes the stop ledger", emptyList<String>(), StageTrace.lines())
        assertEquals(2, Settings.Global.getInt(context.contentResolver, DuoGuard.KEY_ATTEMPTS, -1))
    }

    @Test
    fun `the line spells an absent age as a dash`() {
        assertEquals(
            "rive: allowed=true attempts=2 ageMs=- attempted=false",
            DuoGuard.riveBreakerLine(allowed = true, attempts = 2, ageMs = null, attempted = false)
        )
    }
}
