package io.github.kvmy666.duostatusbar.hook.v3

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.PowerManager
import android.telephony.ServiceState
import android.telephony.SignalStrength
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.LogOnce
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * The process-wide owner of the iOS v3 system listeners.
 *
 * R39 hotfix: each [AndroidIosV3Gateway] used to register its own battery receiver, default-network
 * callback, subscriptions listener and per-SIM telephony callbacks. On an A17 QS churn the runtime
 * built 87+ engines, so the process crossed the platform's registered-listener cap and every engine
 * lost its reads. The hub keeps one facade per engine but registers each system listener exactly once
 * for the whole process: the first subscriber starts it, later subscribers only add a callback, and
 * the last unsubscribe tears everything down so a later mode entry re-registers once.
 *
 * The hub also owns the telephony caches ([displayOverrideBySub], [serviceBySub], [nrBySub]) because
 * they are filled by the one shared set of callbacks; a facade reads them through the small getters.
 * Callbacks fan out to a snapshot of subscribers and are never invoked while a hub lock is held.
 *
 * Lock order (acquire downwards only): [lifecycleLock] -> [subscribersLock] or [registrationLock].
 * [lifecycleLock] serializes every start/stop transition (subscribe+register, unsubscribe+unregister,
 * detach) so a fresh registration can never be torn down by an older teardown. [subscribersLock] only
 * guards the subscriber set; [fireAll] takes it for a snapshot and never takes [lifecycleLock], so a
 * platform callback cannot deadlock a transition.
 */
internal class IosV3GatewayHub internal constructor(private val appContext: Context) {

    /** A facade's registration; [cancel] removes it and tears the system listeners down when last. */
    internal interface Subscription {
        fun cancel()
    }

    private inner class Handle(val callback: () -> Unit) : Subscription {
        override fun cancel() = unsubscribe(this)
    }

    /**
     * Serializes lifecycle transitions. Held across the subscriber decision *and* the matching
     * platform register/unregister, so a subscribe cannot interleave with an unsubscribe's teardown.
     */
    private val lifecycleLock = Any()

    /** Guards subscriber bookkeeping only; never held while a callback runs. */
    private val subscribersLock = Any()
    private val subscribers = LinkedHashSet<Handle>()

    /** Guards registration flags/map; never held while a platform callback can reach a facade. */
    private val registrationLock = Any()
    private var receiverRegistered = false
    private var networkRegistered = false
    private var subscriptionsRegistered = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var subscriptionListener: SubscriptionManager.OnSubscriptionsChangedListener? = null
    private val telephony = LinkedHashMap<Int, TelephonyRegistration>()
    private var refused = 0

    private val mainExecutor = appContext.mainExecutor
    private val logOnce = LogOnce()

    private val displayOverrideBySub = ConcurrentHashMap<Int, Int>()
    private val serviceBySub = ConcurrentHashMap<Int, Int>()
    private val nrBySub = ConcurrentHashMap<Int, Boolean>()

    /** Cached because `ServiceState.getNrState()` is hidden from the SDK stub. */
    private val nrStateMethod: Method? = runCatching {
        ServiceState::class.java.getMethod("getNrState")
    }.getOrNull()

    private data class TelephonyRegistration(
        val telephonyManager: TelephonyManager,
        val callback: TelephonyCallback
    )

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            fireAll()
        }
    }

    // ---- facade lifecycle -------------------------------------------------------------------

    fun subscribe(callback: () -> Unit): Subscription {
        val handle = Handle(callback)
        synchronized(lifecycleLock) {
            synchronized(subscribersLock) { subscribers.add(handle) }
            ensureRegisteredLocked()
        }
        return handle
    }

    private fun unsubscribe(handle: Handle) {
        synchronized(lifecycleLock) {
            val last = synchronized(subscribersLock) {
                subscribers.remove(handle) && subscribers.isEmpty()
            }
            // Serialized with subscribe, so this teardown can never race a fresh registration:
            // either the set is still empty and we release everything, or a later subscribe runs
            // after us and registers again from zero.
            if (last) unregisterAll()
        }
    }

    /**
     * Registers only the kinds that are not already live. A failed kind stays "not live", so the
     * next [subscribe] retries exactly it instead of latching the hub as registered with a hole.
     * Called only while [lifecycleLock] is held, so it cannot overlap a teardown.
     */
    private fun ensureRegisteredLocked() {
        try {
            if (!receiverLive()) registerBatteryReceiver()
            if (!networkLive()) registerNetwork()
            if (!subscriptionsLive()) {
                registerSubscriptions()
                // Telephony is keyed to the subscriptions listener, so refresh only when that
                // listener is now live; a failed registration is retried on the next subscribe.
                if (subscriptionsLive()) refreshTelephony()
            }
        } catch (_: Throwable) {
            // Each registration is contained; this is a last-resort guard for System UI.
        }
    }

    private fun receiverLive(): Boolean = synchronized(registrationLock) { receiverRegistered }

    private fun networkLive(): Boolean = synchronized(registrationLock) { networkRegistered }

    private fun subscriptionsLive(): Boolean =
        synchronized(registrationLock) { subscriptionsRegistered }

    /** Detaches this hub when the application context identity changes (Robolectric test boundaries). */
    internal fun detachForContextChange() {
        synchronized(lifecycleLock) {
            synchronized(subscribersLock) { subscribers.clear() }
            unregisterAll()
        }
    }

    // ---- shared telephony caches ------------------------------------------------------------

    fun displayOverride(subId: Int): Int = displayOverrideBySub[subId] ?: 0

    fun serviceState(subId: Int): Int? = serviceBySub[subId]

    fun nrConnected(subId: Int): Boolean = nrBySub[subId] ?: false

    // ---- observability for the diagnostic dump lane -----------------------------------------

    internal fun listenerFacts(): IosV3ListenerFacts {
        val subscriberCount = synchronized(subscribersLock) { subscribers.size }
        synchronized(registrationLock) {
            return IosV3ListenerFacts(
                subscribers = subscriberCount,
                receivers = if (receiverRegistered) 1 else 0,
                networks = if (networkRegistered) 1 else 0,
                subscriptions = if (subscriptionsRegistered) 1 else 0,
                telephony = telephony.size,
                refused = refused
            )
        }
    }

    /** Stable one-line form used by the dump lane (Wave 2b); do not reorder the fields casually. */
    fun listenerLine(): String = listenerFacts().line()

    // ---- registration ------------------------------------------------------------------------

    private fun registerBatteryReceiver() {
        synchronized(registrationLock) {
            if (receiverRegistered) {
                refuse("register-receiver", "already registered")
                return
            }
            receiverRegistered = true
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED)
        }
        try {
            // API 33+ requires the flags overload; these are protected system broadcasts.
            appContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } catch (t: Throwable) {
            synchronized(registrationLock) { receiverRegistered = false }
            warn("register-receiver", t)
        }
    }

    private fun registerNetwork() {
        synchronized(registrationLock) {
            if (networkRegistered) {
                refuse("register-network", "already registered")
                return
            }
            networkRegistered = true
        }
        val cm = try {
            appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        } catch (t: Throwable) {
            warn("connectivity", t)
            null
        }
        if (cm == null) {
            synchronized(registrationLock) { networkRegistered = false }
            return
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                fireAll()
            }

            override fun onLost(network: Network) {
                fireAll()
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities
            ) {
                fireAll()
            }
        }
        try {
            cm.registerDefaultNetworkCallback(callback)
            synchronized(registrationLock) { networkCallback = callback }
        } catch (t: Throwable) {
            synchronized(registrationLock) { networkRegistered = false }
            warn("register-network", t)
        }
    }

    private fun registerSubscriptions() {
        synchronized(registrationLock) {
            if (subscriptionsRegistered) {
                refuse("register-subscriptions", "already registered")
                return
            }
            subscriptionsRegistered = true
        }
        val sm = try {
            appContext.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
        } catch (t: Throwable) {
            warn("subscription-manager", t)
            null
        }
        if (sm == null) {
            synchronized(registrationLock) { subscriptionsRegistered = false }
            return
        }
        val listener = object : SubscriptionManager.OnSubscriptionsChangedListener() {
            override fun onSubscriptionsChanged() {
                // A callback queued before the last unsubscribe can run after teardown. Serialize it
                // with the lifecycle and skip the refresh when nothing is subscribed, so a stale
                // callback cannot re-register telephony with no facade to serve.
                val live = synchronized(lifecycleLock) {
                    val empty = synchronized(subscribersLock) { subscribers.isEmpty() }
                    if (!empty) refreshTelephony()
                    !empty
                }
                if (live) fireAll()
            }
        }
        try {
            sm.addOnSubscriptionsChangedListener(mainExecutor, listener)
            synchronized(registrationLock) { subscriptionListener = listener }
        } catch (t: Throwable) {
            synchronized(registrationLock) { subscriptionsRegistered = false }
            warn("register-subscriptions", t)
        }
    }

    private fun refreshTelephony() {
        unregisterTelephony()
        val sm = try {
            appContext.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
        } catch (t: Throwable) {
            warn("subscription-manager", t)
            null
        } ?: return
        val base = try {
            appContext.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        } catch (t: Throwable) {
            warn("telephony", t)
            null
        } ?: return
        val subscriptions = try {
            sm.activeSubscriptionInfoList.orEmpty().sortedBy { it.simSlotIndex }
        } catch (t: Throwable) {
            warn("active-subscriptions", t)
            return
        }
        // Drop cached values for subscriptions that no longer exist; bounded to the active ids.
        try {
            val activeIds = subscriptions.mapTo(HashSet()) { it.subscriptionId }
            displayOverrideBySub.keys.retainAll(activeIds)
            serviceBySub.keys.retainAll(activeIds)
            nrBySub.keys.retainAll(activeIds)
        } catch (t: Throwable) {
            warn("prune-telephony", t)
        }
        // The cap for this kind is the active SIM count; a duplicate/already-owned id is refused.
        val cap = subscriptions.size
        for (info in subscriptions) {
            val subId = info.subscriptionId
            val allowed = synchronized(registrationLock) {
                when {
                    telephony.size >= cap -> {
                        refuse("register-telephony", "cap $cap reached")
                        false
                    }
                    telephony.containsKey(subId) -> {
                        refuse("register-telephony[$subId]", "already registered")
                        false
                    }
                    else -> true
                }
            }
            if (!allowed) continue
            registerTelephonyFor(base, subId)
        }
    }

    private fun registerTelephonyFor(base: TelephonyManager, subId: Int) {
        val perSub = try {
            base.createForSubscriptionId(subId)
        } catch (t: Throwable) {
            warn("telephony[$subId]", t)
            null
        } ?: base
        val callback = object : TelephonyCallback(),
            TelephonyCallback.SignalStrengthsListener,
            TelephonyCallback.ServiceStateListener,
            TelephonyCallback.DisplayInfoListener {
            override fun onSignalStrengthsChanged(signalStrength: SignalStrength) {
                fireAll()
            }

            override fun onServiceStateChanged(serviceState: ServiceState) {
                serviceBySub[subId] = serviceState.state
                nrBySub[subId] = nrConnected(serviceState)
                fireAll()
            }

            override fun onDisplayInfoChanged(telephonyDisplayInfo: TelephonyDisplayInfo) {
                displayOverrideBySub[subId] = telephonyDisplayInfo.overrideNetworkType
                fireAll()
            }
        }
        try {
            perSub.registerTelephonyCallback(mainExecutor, callback)
            synchronized(registrationLock) {
                telephony[subId] = TelephonyRegistration(perSub, callback)
            }
        } catch (t: Throwable) {
            warn("register-telephony[$subId]", t)
        }
    }

    // ---- unregistration ----------------------------------------------------------------------

    private fun unregisterAll() {
        unregisterBatteryReceiver()
        unregisterNetwork()
        unregisterSubscriptions()
        unregisterTelephony()
    }

    private fun unregisterBatteryReceiver() {
        val wasRegistered = synchronized(registrationLock) {
            val was = receiverRegistered
            receiverRegistered = false
            was
        }
        if (!wasRegistered) return
        try {
            appContext.unregisterReceiver(receiver)
        } catch (t: Throwable) {
            warn("unregister-receiver", t)
        }
    }

    private fun unregisterNetwork() {
        val callback = synchronized(registrationLock) {
            val was = if (networkRegistered) networkCallback else null
            networkRegistered = false
            networkCallback = null
            was
        } ?: return
        try {
            (appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)
                ?.unregisterNetworkCallback(callback)
        } catch (t: Throwable) {
            warn("unregister-network", t)
        }
    }

    private fun unregisterSubscriptions() {
        val listener = synchronized(registrationLock) {
            val was = if (subscriptionsRegistered) subscriptionListener else null
            subscriptionsRegistered = false
            subscriptionListener = null
            was
        } ?: return
        try {
            (appContext.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager)
                ?.removeOnSubscriptionsChangedListener(listener)
        } catch (t: Throwable) {
            warn("unregister-subscriptions", t)
        }
    }

    private fun unregisterTelephony() {
        val snapshot = synchronized(registrationLock) {
            val copy = telephony.values.toList()
            telephony.clear()
            copy
        }
        for (registration in snapshot) {
            try {
                registration.telephonyManager.unregisterTelephonyCallback(registration.callback)
            } catch (t: Throwable) {
                warn("unregister-telephony", t)
            }
        }
    }

    // ---- fan-out / logging -------------------------------------------------------------------

    /** Snapshot under the subscriber lock, then invoke outside it. Never called with a lock held. */
    private fun fireAll() {
        val snapshot = synchronized(subscribersLock) { subscribers.toList() }
        for (handle in snapshot) {
            try {
                handle.callback()
            } catch (_: Throwable) {
                // A throwing facade must not stop the fan-out to the others.
            }
        }
    }

    private fun nrConnected(serviceState: ServiceState): Boolean = try {
        val state = nrStateMethod?.invoke(serviceState) as? Int
        state == NR_STATE_CONNECTED || state == NR_STATE_NOT_RESTRICTED
    } catch (t: Throwable) {
        warn("nr-state", t)
        false
    }

    private fun refuse(key: String, reason: String) {
        synchronized(registrationLock) { refused++ }
        logOnce.once("ios-v3-gateway-$key") {
            L.w("ios v3 gateway $key: refused ($reason)")
        }
    }

    private fun warn(key: String, t: Throwable) {
        logOnce.once("ios-v3-gateway-$key") {
            L.w("ios v3 gateway $key: ${t.message}")
        }
    }

    internal companion object {

        private const val NR_STATE_NOT_RESTRICTED = 2
        private const val NR_STATE_CONNECTED = 3

        private val hubLock = Any()
        private var hubContext: Context? = null
        private var hub: IosV3GatewayHub? = null

        /**
         * The hub for this application context. Identity is checked, not equality, so a new
         * Robolectric `Application` starts from zero services instead of inheriting a stale hub.
         */
        fun forContext(context: Context): IosV3GatewayHub {
            val app = context.applicationContext ?: context
            var previous: IosV3GatewayHub? = null
            val active = synchronized(hubLock) {
                val current = hub
                if (current != null && hubContext === app) {
                    current
                } else {
                    previous = current
                    hubContext = app
                    IosV3GatewayHub(app).also { hub = it }
                }
            }
            previous?.detachForContextChange()
            return active
        }

        /** Current-process facts for the diagnostic dump lane; zeros when no hub exists yet. */
        internal fun currentFacts(): IosV3ListenerFacts =
            synchronized(hubLock) { hub?.listenerFacts() } ?: IosV3ListenerFacts.EMPTY

        /** Current-process one-line form for the diagnostic dump lane. */
        internal fun currentLine(): String =
            synchronized(hubLock) { hub?.listenerLine() }
                ?: IosV3ListenerFacts.EMPTY.line()
    }
}

/** A bounded snapshot of the hub's live system registrations, for the dump lane. */
internal data class IosV3ListenerFacts(
    val subscribers: Int,
    val receivers: Int,
    val networks: Int,
    val subscriptions: Int,
    val telephony: Int,
    val refused: Int
) {
    fun line(): String =
        "ios v3 listeners subscribers=$subscribers receiver=$receivers network=$networks " +
            "subscriptions=$subscriptions telephony=$telephony refused=$refused"

    companion object {
        val EMPTY = IosV3ListenerFacts(0, 0, 0, 0, 0, 0)
    }
}
