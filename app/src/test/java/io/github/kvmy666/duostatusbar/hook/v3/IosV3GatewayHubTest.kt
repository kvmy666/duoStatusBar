package io.github.kvmy666.duostatusbar.hook.v3

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.telephony.SubscriptionManager
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.L
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowSubscriptionManager.SubscriptionInfoBuilder
import org.robolectric.util.ReflectionHelpers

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

    // ---- no live listener after teardown (review finding, Wave 4b) ----------------------------

    /**
     * A subscriptions callback queued just before teardown used to run after the last unsubscribe
     * and call `refreshTelephony()` unconditionally, re-registering one telephony callback per SIM
     * with zero subscribers. Capture the hub's own listener while subscribed, cancel, then invoke
     * that stale callback once. On the pre-fix hub the telephony count reappears here; the fix
     * skips the refresh while the subscriber set is empty.
     */
    @Test
    fun `a queued subscription callback cannot re-register telephony after teardown`() {
        seedOneSim()
        val subscriptions =
            context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
        val hub = IosV3GatewayHub(context)

        val handle = hub.subscribe { }
        assertEquals(
            "the subscribed hub registers the SIM's telephony callback",
            1,
            hub.listenerFacts().telephony
        )
        val listener = subscriptionsListeners(subscriptions).single()

        handle.cancel()
        assertEquals("the last unsubscribe releases telephony", 0, hub.listenerFacts().telephony)
        assertEquals(
            "the last unsubscribe removes the subscriptions listener",
            0,
            subscriptionsListeners(subscriptions).size
        )

        // The stale callback still holds a reference to the listener after unregistration.
        listener.onSubscriptionsChanged()

        assertEquals(
            "no telephony registration reappears after teardown",
            0,
            hub.listenerFacts().telephony
        )
        assertEquals(
            "no subscription listener reappears after teardown",
            0,
            subscriptionsListeners(subscriptions).size
        )
    }

    private fun seedOneSim() {
        val subscriptions =
            context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
        shadowOf(subscriptions).setActiveSubscriptionInfoList(
            listOf(
                SubscriptionInfoBuilder.newBuilder()
                    .setId(1)
                    .setSimSlotIndex(0)
                    .setDisplayName("SIM1")
                    .setCarrierName("Carrier1")
                    .setIconTint(0xFF000000.toInt())
                    .buildSubscriptionInfo()
            )
        )
    }

    private fun subscriptionsListeners(
        subscriptions: SubscriptionManager
    ): List<SubscriptionManager.OnSubscriptionsChangedListener> {
        val listeners = ReflectionHelpers.getField<Any?>(shadowOf(subscriptions), "listeners")
        return (listeners as? Collection<*>)
            ?.filterIsInstance<SubscriptionManager.OnSubscriptionsChangedListener>()
            .orEmpty()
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

    // ---- retry after a failed registration (review finding A) ---------------------------------

    /**
     * A context whose first 3-arg `registerReceiver` throws. The hub must leave that kind not-live,
     * never latch "registered", and retry exactly the missing kind on the next subscribe.
     */
    private class FlakyReceiverContext(base: Context, private val failures: Int) : ContextWrapper(base) {
        private var attempts = 0

        override fun getApplicationContext(): Context = this

        override fun registerReceiver(
            receiver: BroadcastReceiver?,
            filter: IntentFilter?,
            flags: Int
        ): Intent? {
            attempts++
            if (attempts <= failures) throw SecurityException("flaky registerReceiver")
            return super.registerReceiver(receiver, filter, flags)
        }
    }

    @Test
    fun `a failed registration is not latched and the next subscribe retries only that kind`() {
        val flaky = FlakyReceiverContext(context, failures = 1)
        val hub = IosV3GatewayHub(flaky)

        val first = hub.subscribe { }
        val failed = hub.listenerFacts()
        assertEquals(1, failed.subscribers)
        assertEquals("the failed receiver is not live", 0, failed.receivers)
        assertEquals("the other kinds did register", 1, failed.networks)
        assertEquals("the other kinds did register", 1, failed.subscriptions)

        // No latch: a second subscriber while the first is still live must retry the missing kind.
        // On the pre-fix hub `registered` was latched true, so this stayed 0 here.
        val second = hub.subscribe { }
        val retried = hub.listenerFacts()
        assertEquals(2, retried.subscribers)
        assertEquals("the missing receiver is retried", 1, retried.receivers)
        assertEquals("a live kind is not registered twice", 1, retried.networks)
        assertEquals("a live kind is not registered twice", 1, retried.subscriptions)

        first.cancel()
        second.cancel()
        val released = hub.listenerFacts()
        assertEquals(0, released.subscribers)
        assertEquals(0, released.receivers)
        assertEquals(0, released.networks)
        assertEquals(0, released.subscriptions)

        // A fresh subscribe after the last unsubscribe also re-registers from zero, exactly once.
        val again = hub.subscribe { }
        assertEquals(1, hub.listenerFacts().receivers)
        again.cancel()
        assertEquals(0, hub.listenerFacts().receivers)
    }

    // ---- subscribe/teardown serialization (review finding B) -----------------------------------

    /**
     * A self-contained context that only models the battery receiver. Connectivity, subscriptions and
     * telephony are null, so the stress loop touches no Robolectric platform state and only exercises
     * the hub's subscriber/registration bookkeeping from two threads.
     */
    private class CountingReceiverContext(base: Context) : ContextWrapper(base) {
        val liveReceivers = AtomicInteger(0)

        override fun getApplicationContext(): Context = this

        override fun getSystemService(name: String): Any? = when (name) {
            Context.CONNECTIVITY_SERVICE,
            Context.TELEPHONY_SUBSCRIPTION_SERVICE,
            Context.TELEPHONY_SERVICE -> null
            else -> super.getSystemService(name)
        }

        override fun registerReceiver(
            receiver: BroadcastReceiver?,
            filter: IntentFilter?,
            flags: Int
        ): Intent? {
            liveReceivers.incrementAndGet()
            return null
        }

        override fun unregisterReceiver(receiver: BroadcastReceiver?) {
            liveReceivers.decrementAndGet()
        }
    }

    /**
     * A fully deterministic reproduction of the old window needs a seam between the teardown decision
     * and `unregisterAll`, which production does not expose (the handle is only returned after the
     * blocking registration finishes). Per the brief, we therefore use a bounded stress loop: two
     * threads run subscribe/cancel pairs against one hub and the final state must be internally
     * consistent — no subscribers, no live registrations, and a later subscribe registers exactly
     * once instead of staying latched.
     */
    @Test
    fun `concurrent subscribe and cancel never leave a latched hub with no registration`() {
        val counting = CountingReceiverContext(context)
        val hub = IosV3GatewayHub(counting)
        val start = CountDownLatch(1)
        val errors = ConcurrentLinkedQueue<Throwable>()
        val workers = List(2) {
            Thread {
                try {
                    start.await()
                    repeat(200) {
                        val handle = hub.subscribe { }
                        handle.cancel()
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                }
            }
        }
        workers.forEach { it.start() }
        start.countDown()
        workers.forEach { it.join(10_000) }

        assertTrue("both workers finished", workers.none { it.isAlive })
        assertTrue("no worker failed: $errors", errors.isEmpty())

        val finalFacts = hub.listenerFacts()
        assertEquals("no subscribers remain", 0, finalFacts.subscribers)
        assertEquals("facts agree with the platform", 0, finalFacts.receivers)
        assertEquals("the last unsubscribe released the receiver", 0, counting.liveReceivers.get())

        // The hub must not be latched: one live subscribe re-registers exactly once.
        val handle = hub.subscribe { }
        val after = hub.listenerFacts()
        assertEquals(1, after.subscribers)
        assertEquals(1, after.receivers)
        assertEquals("exactly one platform registration", 1, counting.liveReceivers.get())
        handle.cancel()
        assertEquals(0, counting.liveReceivers.get())
        assertEquals(0, hub.listenerFacts().receivers)
    }
}
