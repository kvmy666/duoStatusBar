package io.github.kvmy666.duostatusbar.hook.v3

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.PowerManager
import android.telephony.ServiceState
import android.telephony.SignalStrength
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.CellReader
import io.github.kvmy666.duostatusbar.hook.CellSample
import io.github.kvmy666.duostatusbar.hook.DeviceStateReader
import io.github.kvmy666.duostatusbar.hook.LogOnce
import io.github.kvmy666.duostatusbar.hook.WifiReader
import io.github.kvmy666.duostatusbar.hook.WifiSample
import io.github.kvmy666.duostatusbar.hook.readStickyBattery
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * The Android reads behind the v3 block. One gateway per process; the source owns its lifecycle.
 *
 * Every callback only calls [onChange]; [read] is the one place that reads the platform, and it reuses
 * the measured one-shot readers (`readStickyBattery`, [DeviceStateReader], [CellReader.read],
 * [WifiReader.sample]) instead of duplicating their mappings. The display override and service/NR
 * values are cached from the per-subscription callbacks because there is no one-shot reader for them.
 */
internal interface IosV3Gateway {
    fun start(onChange: () -> Unit)
    fun stop()
    fun read(): IosV3Raw
}

/** `ServiceState.getNrState()` values that mean NR is actually connected (hidden platform API). */
private const val NR_STATE_NOT_RESTRICTED = 2
private const val NR_STATE_CONNECTED = 3

internal class AndroidIosV3Gateway(context: Context) : IosV3Gateway {

    private val appContext: Context = context.applicationContext ?: context
    private val mainExecutor = appContext.mainExecutor
    private val logOnce = LogOnce()

    @Volatile
    private var started = false

    @Volatile
    private var onChange: (() -> Unit)? = null

    @Volatile
    private var tint: Int = Color.WHITE

    @Volatile
    private var lastWifi: WifiSample? = null

    private val displayOverrideBySub = ConcurrentHashMap<Int, Int>()
    private val serviceBySub = ConcurrentHashMap<Int, Int>()
    private val nrBySub = ConcurrentHashMap<Int, Boolean>()
    private val telephonyLock = Any()
    private val telephony = HashMap<Int, TelephonyRegistration>()

    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var subscriptionListener: SubscriptionManager.OnSubscriptionsChangedListener? = null
    private var receiverRegistered = false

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
            fire()
        }
    }

    override fun start(onChange: () -> Unit) {
        if (started) return
        this.onChange = onChange
        started = true
        registerBatteryReceiver()
        registerNetwork()
        registerSubscriptions()
        registerTelephony()
        fire()
    }

    override fun stop() {
        if (!started) return
        started = false
        onChange = null
        if (receiverRegistered) {
            try {
                appContext.unregisterReceiver(receiver)
            } catch (t: Throwable) {
                warn("unregister-receiver", t)
            }
            receiverRegistered = false
        }
        networkCallback?.let { callback ->
            try {
                (appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)
                    ?.unregisterNetworkCallback(callback)
            } catch (t: Throwable) {
                warn("unregister-network", t)
            }
        }
        networkCallback = null
        subscriptionListener?.let { listener ->
            try {
                (appContext.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager)
                    ?.removeOnSubscriptionsChangedListener(listener)
            } catch (t: Throwable) {
                warn("unregister-subscriptions", t)
            }
        }
        subscriptionListener = null
        unregisterTelephony()
    }

    /** The tint the block should draw with; the engine supplies the live bar tint. */
    fun setTint(value: Int) {
        tint = value
    }

    override fun read(): IosV3Raw {
        val airplane = DeviceStateReader.isAirplaneOn(appContext)
        val battery = readStickyBattery(appContext)
        val powerSave = DeviceStateReader.isPowerSaveOn(appContext)
        val cell = CellReader.read(appContext, airplane)
        // R31d review fix: a SIM removal must not be mistaken for an unreadable cellular read. A
        // readable, empty subscription list is a real empty read; a readable non-empty list with no
        // samples is partial; an unreadable list is incomplete.
        val activeSubs = runCatching {
            (appContext.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager)
                ?.activeSubscriptionInfoList
        }.getOrNull()
        val simsComplete = activeSubs != null &&
            (activeSubs.isEmpty() || cell.samples.isNotEmpty())
        val activeDataSub = try {
            SubscriptionManager.getActiveDataSubscriptionId()
        } catch (t: Throwable) {
            warn("active-data-sub", t)
            -1
        }
        val dataSubId = if (activeDataSub >= 0) activeDataSub else cell.defaultSub
        val sims = cell.samples.map { sample ->
            IosV3RawSim(
                slot = (sample.slot + 1).coerceAtLeast(0),
                subId = sample.subscriptionId,
                level = sample.dots.coerceIn(0, 4),
                service = serviceOf(airplane, sample),
                dataSub = sample.subscriptionId == dataSubId
            )
        }
        val previousWifi = lastWifi
        val wifi = WifiReader.sample(
            appContext,
            previousWifi?.dots ?: 0,
            previousWifi?.on ?: false,
            previousWifi?.active ?: false,
            previousWifi?.validated ?: false
        ).also { lastWifi = it }
        val sub = dataSubId
        val base = try {
            appContext.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        } catch (t: Throwable) {
            warn("telephony", t)
            null
        }
        val perSub = CellReader.perSubscription(base, sub)
        val dataNetworkType = try {
            perSub?.dataNetworkType ?: TelephonyManager.NETWORK_TYPE_UNKNOWN
        } catch (t: Throwable) {
            warn("data-network-type", t)
            TelephonyManager.NETWORK_TYPE_UNKNOWN
        }
        return IosV3Raw(
            battery = battery,
            powerSave = powerSave,
            airplane = airplane,
            sims = sims,
            wifi = wifi,
            displayOverride = displayOverrideBySub[sub] ?: 0,
            dataNetworkType = dataNetworkType,
            nrConnected = nrBySub[sub] ?: false,
            dataEnabled = CellReader.isMobileDataEnabled(appContext, sub),
            tint = tint,
            simsComplete = simsComplete
        )
    }

    private fun serviceOf(airplane: Boolean, sample: CellSample): IosV3Service {
        val cached = serviceBySub[sample.subscriptionId]
        return when {
            airplane -> IosV3Service.NO_SERVICE
            cached == ServiceState.STATE_OUT_OF_SERVICE ||
                cached == ServiceState.STATE_POWER_OFF ||
                cached == ServiceState.STATE_EMERGENCY_ONLY -> IosV3Service.NO_SERVICE
            !sample.available -> IosV3Service.UNKNOWN
            sample.raw < 0 -> IosV3Service.NO_SERVICE
            else -> IosV3Service.IN_SERVICE
        }
    }

    private fun registerBatteryReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
            addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED)
        }
        try {
            // API 33+ requires the flags overload; these are protected system broadcasts.
            appContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            receiverRegistered = true
        } catch (t: Throwable) {
            warn("register-receiver", t)
        }
    }

    private fun registerNetwork() {
        val cm = try {
            appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        } catch (t: Throwable) {
            warn("connectivity", t)
            null
        } ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                fire()
            }

            override fun onLost(network: Network) {
                fire()
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities
            ) {
                fire()
            }
        }
        try {
            cm.registerDefaultNetworkCallback(callback)
            networkCallback = callback
        } catch (t: Throwable) {
            warn("register-network", t)
        }
    }

    private fun registerSubscriptions() {
        val sm = try {
            appContext.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
        } catch (t: Throwable) {
            warn("subscription-manager", t)
            null
        } ?: return
        val listener = object : SubscriptionManager.OnSubscriptionsChangedListener() {
            override fun onSubscriptionsChanged() {
                registerTelephony()
                fire()
            }
        }
        try {
            sm.addOnSubscriptionsChangedListener(mainExecutor, listener)
            subscriptionListener = listener
        } catch (t: Throwable) {
            warn("register-subscriptions", t)
        }
    }

    private fun registerTelephony() {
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
        for (info in subscriptions) {
            val subId = info.subscriptionId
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
                    fire()
                }

                override fun onServiceStateChanged(serviceState: ServiceState) {
                    serviceBySub[subId] = serviceState.state
                    nrBySub[subId] = nrConnected(serviceState)
                    fire()
                }

                override fun onDisplayInfoChanged(telephonyDisplayInfo: TelephonyDisplayInfo) {
                    displayOverrideBySub[subId] = telephonyDisplayInfo.overrideNetworkType
                    fire()
                }
            }
            try {
                perSub.registerTelephonyCallback(mainExecutor, callback)
                synchronized(telephonyLock) {
                    telephony[subId] = TelephonyRegistration(perSub, callback)
                }
            } catch (t: Throwable) {
                warn("register-telephony[$subId]", t)
            }
        }
    }

    private fun unregisterTelephony() {
        val snapshot = synchronized(telephonyLock) {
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

    private fun nrConnected(serviceState: ServiceState): Boolean = try {
        val state = nrStateMethod?.invoke(serviceState) as? Int
        state == NR_STATE_CONNECTED || state == NR_STATE_NOT_RESTRICTED
    } catch (t: Throwable) {
        warn("nr-state", t)
        false
    }

    private fun fire() {
        onChange?.invoke()
    }

    private fun warn(key: String, t: Throwable) {
        logOnce.once("ios-v3-gateway-$key") {
            L.w("ios v3 gateway $key: ${t.message}")
        }
    }
}
