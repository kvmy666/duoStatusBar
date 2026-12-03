package io.github.kvmy666.duostatusbar.hook

import io.github.kvmy666.duostatusbar.BuildConfig
import io.github.kvmy666.duostatusbar.ProcessIdentity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * L1-2: a status sampled while the attach callback is still queued must not claim `attached=false`;
 * it is pending, given its window is not there yet. The real boolean is unchanged once a decision is
 * made either way.
 */
class AttachPendingTest {

    @Before
    fun pinIdentity() {
        ProcessIdentity.forceForTest("com.android.systemui", 4321)
    }

    @After
    fun releaseIdentity() {
        ProcessIdentity.resetForTest()
    }

    @Test
    fun `a queued attach renders attached=pending`() {
        val line = hookStatusText(
            owner = BarOwner.DUO.tag,
            stage = 2,
            renderer = "none",
            attached = false,
            settings = null,
            riveAttempts = 0,
            attachPending = true
        )
        assertTrue("pending status: $line", line.contains(" · attached=pending"))
    }

    @Test
    fun `an attached element stays attached even while a callback is queued`() {
        val line = hookStatusText(
            owner = BarOwner.DUO.tag,
            stage = 2,
            renderer = "Rive",
            attached = true,
            settings = null,
            riveAttempts = 0,
            attachPending = true
        )
        assertTrue("attached status: $line", line.contains(" · attached=true"))
    }

    @Test
    fun `no pending callback keeps the existing boolean`() {
        val line = hookStatusText(
            owner = BarOwner.DUO.tag,
            stage = 2,
            renderer = "none",
            attached = false,
            settings = null,
            riveAttempts = 0,
            attachPending = false
        )
        assertEquals(
            "stage=2 · renderer=none · attached=false · riveAttempts=0 · hookCode=${BuildConfig.VERSION_CODE}",
            line.removePrefix(hookStatusPrefix(BarOwner.DUO.tag))
        )
    }
}
