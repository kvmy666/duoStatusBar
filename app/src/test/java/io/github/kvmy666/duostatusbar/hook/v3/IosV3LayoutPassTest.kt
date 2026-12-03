package io.github.kvmy666.duostatusbar.hook.v3

import android.os.Looper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * R31 fix 1: [IosV3LayoutPass] must never let a tree mutation run inside a traversal.
 *
 * The test seams replace the Xposed hooks (`forceInPassForTest`) so deferral and key idempotence are
 * proven on the real main looper without a device.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosV3LayoutPassTest {

    @After
    fun tearDown() {
        IosV3LayoutPass.resetForTest()
    }

    @Test
    fun `outside a pass runs synchronously`() {
        var ran = false
        IosV3LayoutPass.run("sync", "sync-key") { ran = true }
        assertTrue("outside a pass the action runs now", ran)
    }

    @Test
    fun `inside a pass is queued and not executed until the main looper runs`() {
        IosV3LayoutPass.forceInPassForTest(true)
        var ran = false
        IosV3LayoutPass.run("attach_pass", "runtime_attach") { ran = true }
        assertFalse("inside a pass the action is not executed inline", ran)

        IosV3LayoutPass.forceInPassForTest(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("the posted action runs on the main looper", ran)
    }

    @Test
    fun `the same key queues only once`() {
        IosV3LayoutPass.forceInPassForTest(true)
        var executions = 0
        IosV3LayoutPass.run("detach_attachment", "same") { executions++ }
        IosV3LayoutPass.run("detach_attachment", "same") { executions++ }
        assertFalse("no inline execution", executions > 0)

        IosV3LayoutPass.forceInPassForTest(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("a repeated key keeps one queued action", 1, executions)
    }

    @Test
    fun `cancel prevents a queued action`() {
        IosV3LayoutPass.forceInPassForTest(true)
        var ran = false
        IosV3LayoutPass.run("attach_pass", "cancelled") { ran = true }
        IosV3LayoutPass.cancel("cancelled")

        IosV3LayoutPass.forceInPassForTest(false)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("a cancelled action never runs", ran)
    }

    @Test
    fun `reset cancels every queued action`() {
        IosV3LayoutPass.forceInPassForTest(true)
        var executions = 0
        IosV3LayoutPass.run("a", "a") { executions++ }
        IosV3LayoutPass.run("b", "b") { executions++ }
        IosV3LayoutPass.resetForTest()

        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("reset drops every pending action", 0, executions)
    }
}
