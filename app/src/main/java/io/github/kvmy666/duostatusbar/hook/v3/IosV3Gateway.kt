package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.graphics.Color
import android.telephony.ServiceState
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.hook.CellReader
import io.github.kvmy666.duostatusbar.hook.CellSample
import io.github.kvmy666.duostatusbar.hook.DeviceStateReader
import io.github.kvmy666.duostatusbar.hook.LogOnce
import io.github.kvmy666.duostatusbar.hook.WifiReader
import io.github.kvmy666.duostatusbar.hook.WifiSample
import io.github.kvmy666.duostatusbar.hook.readStickyBattery

/**
 * The Android reads behind the v3 block. One facade per engine; the system listeners themselves are
 * owned once per process by [IosV3GatewayHub].
 *
 * Every callback only calls [onChange]; [read] is the one place that reads the platform, and it reuses
 * the measured one-shot readers (`readStickyBattery`, [DeviceStateReader], [CellReader.read],
 * [WifiReader.sample]) instead of duplicating their mappings. The display override and service/NR
 * values come from the hub's shared per-subscription callbacks because there is no one-shot reader
 * for them.
 */
internal interface IosV3Gateway {
    fun start(onChange: () -> Unit)
    fun stop()
    fun read(): IosV3Raw
}

internal class AndroidIosV3Gateway(context: Context) : IosV3Gateway {

    private val appContext: Context = context.applicationContext ?: context
    private val hub = IosV3GatewayHub.forContext(context)
    private val logOnce = LogOnce()

    @Volatile
    private var started = false

    @Volatile
    private var onChange: (() -> Unit)? = null

    @Volatile
    private var tint: Int = Color.WHITE

    @Volatile
    private var lastWifi: WifiSample? = null

    private var subscription: IosV3GatewayHub.Subscription? = null

    @Synchronized
    override fun start(onChange: () -> Unit) {
        if (started) return
        this.onChange = onChange
        started = true
        subscription = hub.subscribe { fire() }
        fire()
    }

    @Synchronized
    override fun stop() {
        if (!started) return
        started = false
        onChange = null
        subscription?.cancel()
        subscription = null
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
            displayOverride = hub.displayOverride(sub),
            dataNetworkType = dataNetworkType,
            nrConnected = hub.nrConnected(sub),
            dataEnabled = CellReader.isMobileDataEnabled(appContext, sub),
            tint = tint,
            simsComplete = simsComplete
        )
    }

    private fun serviceOf(airplane: Boolean, sample: CellSample): IosV3Service {
        val cached = hub.serviceState(sample.subscriptionId)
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

    private fun fire() {
        onChange?.invoke()
    }

    private fun warn(key: String, t: Throwable) {
        logOnce.once("ios-v3-gateway-$key") {
            L.w("ios v3 gateway $key: ${t.message}")
        }
    }
}
