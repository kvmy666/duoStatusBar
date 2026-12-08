package io.github.kvmy666.duostatusbar.hook.v3

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.ActiveRegistry
import io.github.kvmy666.duostatusbar.hook.Mode
import io.github.kvmy666.duostatusbar.hook.ModeFactory
import io.github.kvmy666.duostatusbar.hook.ModeKeyController
import io.github.kvmy666.duostatusbar.hook.ModeRuntime
import java.util.concurrent.Executor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSubscriptionManager.SubscriptionInfoBuilder
import org.robolectric.util.ReflectionHelpers

/**
 * R39 hotfix: many iOS v3 engines share one process-wide system-listener owner.
 *
 * On the field ROM a QS churn built 87+ engines, and every engine's own gateway registered a battery
 * receiver, a default-network callback, a subscriptions listener and one telephony callback per SIM.
 * The process crossed the platform listener cap ("Pid <n> has exceeded the number of permissible
 * registered listeners").
 *
 * This test starts 200 engines through the production default gateway factory and counts the real
 * platform registrations through the Robolectric shadows, not through a fake: network callbacks and
 * battery receivers are counted by the framework shadows, subscriptions listeners and telephony
 * callbacks through the shadow's own registration fields.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosV3GatewayRegistrationTest {

    private val direct = Executor { it.run() }
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private val engines = mutableListOf<IosV3Engine>()

    private object NoopHide : IosV3HideController {
        override val available: Boolean = true
        override fun activate(plan: IosV3HidePlan) = Unit
        override fun deactivate() = Unit
    }

    @Before
    fun setUp() {
        L.clearRecentForTest()
        seedTwoSims()
        enterIos()
    }

    @After
    fun tearDown() {
        engines.forEach { runCatching { it.stop() } }
        engines.clear()
        ModeKeyController.resetForTest()
        IosV3DrawGate.clear()
        IosV3MeasureGate.clear()
        IosV3LayoutPass.resetForTest()
        L.clearRecentForTest()
    }

    @Test
    fun `two hundred engines hold one listener per kind and release them on stop`() {
        repeat(200) {
            val engine = IosV3Engine(
                context = context,
                systemUiPackage = "com.android.systemui",
                capabilityGate = { true },
                familyProvider = { "aosp" },
                hideFactory = { NoopHide }
            ).also { it.stateExecutor = direct }
            engines.add(engine)
            assertTrue("engine $it must start in iOS mode", engine.start())
        }

        val networkCallbacks = networkCallbackCount()
        val batteryReceivers = batteryReceiverCount()
        val subscriptionListeners = subscriptionListenerCount()
        val telephonyCallbacks = telephonyCallbackCount()

        println(
            "IosV3GatewayRegistrationTest live: network=$networkCallbacks " +
                "receivers=$batteryReceivers subscriptions=$subscriptionListeners " +
                "telephony=$telephonyCallbacks"
        )

        assertEquals("default-network callbacks", 1, networkCallbacks)
        assertEquals("battery receivers", 1, batteryReceivers)
        assertEquals("subscriptions listeners", 1, subscriptionListeners)
        assertTrue("telephony callbacks must not exceed the 2 seeded SIMs", telephonyCallbacks <= 2)
        assertEquals(
            "the hub must not refuse a normal registration",
            false,
            L.recentText().contains("ios v3 gateway register-")
        )

        engines.forEach { it.stop() }
        assertEquals("network callbacks after stop", 0, networkCallbackCount())
        assertEquals("battery receivers after stop", 0, batteryReceiverCount())
        assertEquals("subscriptions listeners after stop", 0, subscriptionListenerCount())
        assertEquals("telephony callbacks after stop", 0, telephonyCallbackCount())
    }

    private fun enterIos() {
        ModeKeyController.resetForTest()
        ModeKeyController.register(Mode.IOS, object : ModeFactory {
            override fun create(registry: ActiveRegistry): ModeRuntime = object : ModeRuntime {
                override val mode = Mode.IOS
                override fun start() = Unit
                override fun stop() = Unit
            }
        })
        ModeKeyController.enter(Mode.IOS)
    }

    private fun seedTwoSims() {
        val subscriptions =
            context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
        val sims = listOf(
            SubscriptionInfoBuilder.newBuilder()
                .setId(1)
                .setSimSlotIndex(0)
                .setDisplayName("SIM1")
                .setCarrierName("Carrier1")
                .setIconTint(0xFF000000.toInt())
                .buildSubscriptionInfo(),
            SubscriptionInfoBuilder.newBuilder()
                .setId(2)
                .setSimSlotIndex(1)
                .setDisplayName("SIM2")
                .setCarrierName("Carrier2")
                .setIconTint(0xFF000000.toInt())
                .buildSubscriptionInfo()
        )
        shadowOf(subscriptions).setActiveSubscriptionInfoList(sims)
    }

    private fun networkCallbackCount(): Int {
        val connectivity =
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        return shadowOf(connectivity).networkCallbacks.size
    }

    private fun batteryReceiverCount(): Int {
        val app = ApplicationProvider.getApplicationContext<Application>()
        return shadowOf(app).registeredReceivers.count { wrapper ->
            wrapper.intentFilter?.hasAction(Intent.ACTION_BATTERY_CHANGED) == true
        }
    }

    private fun subscriptionListenerCount(): Int {
        val subscriptions =
            context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
        val listeners = ReflectionHelpers.getField<Any?>(shadowOf(subscriptions), "listeners")
        return (listeners as? Collection<*>)?.size ?: 0
    }

    private fun telephonyCallbackCount(): Int {
        val telephony = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        val registrations =
            ReflectionHelpers.getField<Any?>(shadowOf(telephony), "telephonyCallbackRegistrations")
        return (registrations as? Collection<*>)?.size ?: 0
    }
}
