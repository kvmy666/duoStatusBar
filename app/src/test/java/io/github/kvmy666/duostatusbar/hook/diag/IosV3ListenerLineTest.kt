package io.github.kvmy666.duostatusbar.hook.diag

import io.github.kvmy666.duostatusbar.hook.v3.IosV3GatewayHub
import io.github.kvmy666.duostatusbar.hook.v3.IosV3HostCreates
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R39-HOTFIX Wave 2b: the diagnostics dump carries exactly one bounded listener line built from the
 * process-wide gateway facts plus the monotonic host-create total.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosV3ListenerLineTest {

    @Test
    fun `the listener line carries the hub counts and the host-create total within the bound`() {
        val line = IosDiagBlock.v3ListenerLine()

        assertTrue("missing hub facts: $line", line.startsWith("ios v3 listeners subscribers="))
        for (field in listOf(
            "subscribers=",
            "receiver=",
            "network=",
            "subscriptions=",
            "telephony=",
            "refused=",
            "hostCreates="
        )) {
            assertTrue("missing $field: $line", line.contains(field))
        }
        // The line is rebuilt from the same process-wide facts, never a stale constant.
        assertTrue(
            "hostCreates must match the process counter: $line",
            line.endsWith("hostCreates=" + IosV3HostCreates.count)
        )
        assertTrue(
            "the live hub line must be the prefix: $line",
            line.startsWith(IosV3GatewayHub.currentLine())
        )
        assertTrue(
            "the listener line must be bounded: ${line.length}",
            line.length <= IosDiag.MAX_LINE
        )
    }
}
