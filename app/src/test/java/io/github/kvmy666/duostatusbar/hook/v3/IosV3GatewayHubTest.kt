package io.github.kvmy666.duostatusbar.hook.v3

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.L
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * The process-wide hub registers each system listener once, fans out to every facade, and releases
 * everything when the last subscriber leaves. These assertions pin the bounded facts the dump lane
 * consumes (Wave 2b) and the shared-registration accounting behind the 200-engine regression test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosV3GatewayHubTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `one shared registration serves every subscriber until the last leaves`() {
        val hub = IosV3GatewayHub.forContext(context)

        val first = hub.subscribe { }
        val one = hub.listenerFacts()
        assertEquals(1, one.subscribers)
        assertEquals(1, one.receivers)
        assertEquals(1, one.networks)
        assertEquals(1, one.subscriptions)
        assertTrue(hub.listenerLine().startsWith("ios v3 listeners subscribers=1 receiver=1 network=1 "))

        val second = hub.subscribe { }
        val two = hub.listenerFacts()
        assertEquals(2, two.subscribers)
        assertEquals(1, two.receivers)
        assertEquals(1, two.networks)
        assertEquals(1, two.subscriptions)

        first.cancel()
        val remaining = hub.listenerFacts()
        assertEquals(1, remaining.subscribers)
        assertEquals(1, remaining.receivers)

        second.cancel()
        val released = hub.listenerFacts()
        assertEquals(0, released.subscribers)
        assertEquals(0, released.receivers)
        assertEquals(0, released.networks)
        assertEquals(0, released.subscriptions)
        assertEquals(0, released.telephony)

        // A later mode entry re-registers once from zero, not forever from a latched state.
        val reentered = hub.subscribe { }
        val again = hub.listenerFacts()
        assertEquals(1, again.subscribers)
        assertEquals(1, again.receivers)
        assertEquals(1, again.networks)
        assertEquals(1, again.subscriptions)
        reentered.cancel()
        assertEquals(0, hub.listenerFacts().receivers)
    }

    @Test
    fun `the facts line is stable and starts empty`() {
        assertEquals(
            "ios v3 listeners subscribers=0 receiver=0 network=0 subscriptions=0 telephony=0 refused=0",
            IosV3ListenerFacts.EMPTY.line()
        )
    }

    @Test
    fun `a duplicate registration is refused once, counted, and logged once`() {
        ShadowLog.clear()
        val hub = IosV3GatewayHub.forContext(context)
        val app = context as Application
        val before = shadowOf(app).registeredReceivers.size

        // The `already registered` guard is defence-in-depth: the public lifecycle registers exactly
        // once (registering/registered in subscribe + ensureRegistered), so the private entry point is
        // exercised directly. Two duplicates must be refused before the platform is touched.
        val register = IosV3GatewayHub::class.java
            .getDeclaredMethod("registerBatteryReceiver")
            .apply { isAccessible = true }
        val unregister = IosV3GatewayHub::class.java
            .getDeclaredMethod("unregisterBatteryReceiver")
            .apply { isAccessible = true }

        try {
            register.invoke(hub)
            register.invoke(hub) // duplicate -> refused
            register.invoke(hub) // duplicate -> refused again, but the log stays one-shot

            val facts = hub.listenerFacts()
            assertEquals("the platform registered exactly once", 1, facts.receivers)
            assertEquals("both duplicates are counted", 2, facts.refused)
            assertEquals(
                "neither duplicate reached the platform",
                before + 1,
                shadowOf(app).registeredReceivers.size
            )

            val refusals = ShadowLog.getLogsForTag(L.TAG)
                .filter { it.msg.contains("register-receiver: refused") }
            assertEquals("the refusal is logged once", 1, refusals.size)
        } finally {
            unregister.invoke(hub)
        }
    }
}
