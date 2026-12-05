package io.github.kvmy666.duostatusbar.hook

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import java.util.concurrent.CopyOnWriteArrayList

/**
 * One process-wide Duo state source, deliberately not wired into any runtime yet (R36b-L2).
 *
 * It owns the values every row draws - battery, charging, Wi-Fi, cellular, DND, airplane, power-save -
 * and fans one [DuoVisual] instance out to every subscriber. That is the F8 fix: the shade ring can no
 * longer read a different, stale value from the home ring, because there is only one value.
 *
 * The platform reads are the existing ones, never new thresholds: [WifiReader] (M6), [CellReader] and
 * [SignalMapping] (the same snapshot calls the current monitor makes), and [DeviceStateReader] for DND
 * (M12: the interruption filter only, a silenced ringer is not DND).
 *
 * Receiver-driven, no polling and no animation: [DuoCanvasRing] owns the only motion. An unreadable
 * value keeps its last one (FR-21).
 */
internal class DuoState(
    private val context: Context,
    private var settings: Settings = Settings(),
    private val sources: Sources = RealSources,
    private val log: (String) -> Unit = { L.i(it) },
) {

    /**
     * The user settings that shape the visual. Defaults match [DuoPrefs], so a fresh source draws the
     * same pixels the current monitor does.
     */
    internal data class Settings(
        val showPercent: Boolean = true,
        val simChoice: String = "auto",
        val middleSlot: String = DuoPrefs.MIDDLE_SLOT_AUTO,
        val showCharging: Boolean = true,
        val showAirplane: Boolean = true,
        val showDnd: Boolean = true,
        val showWifiGlyph: Boolean = true,
        val showCellDots: Boolean = true,
        val dndDots: Boolean = false,
        val percentHeight: Int = 100,
        val wifiDots: Boolean = false,
        val fgColor: Int = DuoMapping.WHITE,
    )

    fun interface Subscriber {
        fun onState(visual: DuoVisual)
    }

    private var level = 0
    private var charging = false
    private var saver = false
    private var airplane = false
    private var dnd = false
    private var wifiLevel = 3
    private var wifiOn = true
    private var wifiActive = true
    private var wifiValidated = true
    private var cellLevel = 4
    private var networkText = ""

    @Volatile
    private var started = false

    /** True only after the receiver really registered, so [stop] never unregisters a stranger. */
    @Volatile
    private var receiverRegistered = false

    /**
     * Whether [publish] fans a change out to subscribers. It is enabled before `start()` so a test
     * seam that drives the state early still notifies an already-subscribed row; `stop()` turns it
     * off, so nothing is dispatched after teardown. `start()` re-enables it.
     */
    @Volatile
    private var deliveriesEnabled = true

    /** Last visual, read by every row and by [subscribe]'s immediate delivery. */
    @Volatile
    private var visual: DuoVisual

    /**
     * Test-only read accounting for the O(1) panel proof. Off in production, so the hot-path read
     * stays one volatile load plus one predictable branch.
     */
    @Volatile
    internal var countCurrentVisualReadsForTest = false
    @Volatile
    internal var currentVisualReadsForTest = 0

    private val subscribers = CopyOnWriteArrayList<Subscriber>()
    private val loggedFacts = HashSet<String>()

    private var watchingMobileData = false

    init {
        // M7 before every emission: the first visual (read by currentVisual and subscribe's immediate
        // delivery) must already carry the sticky level, even when a renderer is built before start().
        seedBattery()
        visual = buildVisual()
    }

    /** The current shared visual. Hot path: one volatile read, no work. */
    fun currentVisual(): DuoVisual {
        if (countCurrentVisualReadsForTest) currentVisualReadsForTest++
        return visual
    }

    /**
     * Seeds the sticky battery (M7) and the initial device state, registers the receiver, then emits
     * the first visual once. Idempotent and serialised with [stop], so a second concurrent start
     * cannot register the receiver twice.
     */
    @Synchronized
    fun start() {
        if (started) return
        seedBattery()
        saver = readSaver(saver)
        airplane = readAirplane(airplane)
        dnd = readDnd(dnd)
        readSignals()
        try {
            sources.registerReceiver(context, receiver, filter())
            receiverRegistered = true
            watchMobileData()
        } catch (t: Throwable) {
            logOnce("register", "duo state: receiver failed: ${t.javaClass.simpleName}: ${t.message}")
        }
        started = true
        deliveriesEnabled = true
        publish(force = true)
        logOnce("seed", "duo state: seeded level=$level charging=$charging")
    }

    /** Unregisters the receiver/observer and stops all delivery. Idempotent and serialised with [start]. */
    @Synchronized
    fun stop() {
        unwatchMobileData()
        deliveriesEnabled = false
        if (!started) return
        started = false
        // registerReceiver may have thrown: `started` is still true, but nothing was registered, so
        // there is nothing to unregister; calling it anyway could throw or corrupt the source's state.
        if (!receiverRegistered) return
        receiverRegistered = false
        try {
            sources.unregisterReceiver(context, receiver)
        } catch (t: Throwable) {
            logOnce("unregister", "duo state: unregister failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** Delivers [s] the current visual immediately, then every change until the returned handle closes. */
    fun subscribe(s: Subscriber): AutoCloseable {
        subscribers.add(s)
        logSubscribers()
        try {
            s.onState(visual)
        } catch (t: Throwable) {
            logOnce("subscriber-deliver", "duo state: subscriber failed: ${t.javaClass.simpleName}: ${t.message}")
        }
        return AutoCloseable {
            if (subscribers.remove(s)) logSubscribers()
        }
    }

    /** Recomputes once and emits once when the settings really changed. */
    fun updateSettings(s: Settings) {
        if (settings == s) return
        settings = s
        publish(force = true)
    }

    /**
     * Replaces the shared visual with a frame produced elsewhere (the runtime's animated step) and
     * fans that exact instance out to every subscriber. The runtime's renderer path uses this so all
     * rows read one state instance and one visual; [deliveriesEnabled] is honoured, exactly like
     * [publish]. Additive: it does not touch the platform reads.
     */
    fun adopt(visual: DuoVisual) {
        this.visual = visual
        if (!deliveriesEnabled) return
        for (subscriber in subscribers) {
            try {
                subscriber.onState(visual)
            } catch (t: Throwable) {
                logOnce(
                    "subscriber-adopt",
                    "duo state: subscriber failed: ${t.javaClass.simpleName}: ${t.message}"
                )
            }
        }
    }

    // ---- test seams: drive the state without a real telephony stack -------------------------------
    // These publish synchronously through publish(), so they expect the main thread - the same thread
    // the broadcast receiver and start()/stop() run on. refresh() and every apply* are in that group.

    internal fun applyBattery(level: Int, plugged: Boolean, status: Int) {
        this.level = level.coerceIn(0, 100)
        charging = shouldShowCharging(this.level, plugged, status)
        publish()
    }

    internal fun applyDnd(on: Boolean) {
        if (dnd == on) return
        dnd = on
        publish()
    }

    internal fun applySaver(on: Boolean) {
        if (saver == on) return
        saver = on
        publish()
    }

    /** Airplane also changes the generation, so it re-reads the cellular snapshot once. */
    internal fun applyAirplane(on: Boolean) {
        if (airplane == on) return
        airplane = on
        readSignals()
        publish()
    }

    /** Re-read Wi-Fi, cellular and the generation from the injected [Sources], then emit once. Main thread. */
    internal fun refresh() {
        readSignals()
        publish()
    }

    // ---- reads -----------------------------------------------------------------------------------

    private fun seedBattery() {
        val seed = try {
            sources.stickyBattery(context)
        } catch (t: Throwable) {
            logOnce("seed-read", "duo state: sticky battery failed: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
        if (seed == null) return
        level = seed.level.coerceIn(0, 100)
        charging = shouldShowCharging(level, seed.plugged, seed.status)
    }

    private fun readSaver(current: Boolean): Boolean = try {
        sources.isPowerSaveOn(context)
    } catch (t: Throwable) {
        logReadFailure("saver", t)
        current
    }

    private fun readAirplane(current: Boolean): Boolean = try {
        sources.isAirplaneOn(context)
    } catch (t: Throwable) {
        logReadFailure("airplane", t)
        current
    }

    private fun readDnd(current: Boolean): Boolean = try {
        sources.isDndOn(context)
    } catch (t: Throwable) {
        logReadFailure("dnd", t)
        current
    }

    private fun readSignals() {
        try {
            val wifi = sources.wifiSample(context, wifiLevel, wifiOn, wifiActive, wifiValidated)
            wifiOn = wifi.on
            wifiActive = wifi.active
            wifiValidated = wifi.validated
            wifiLevel = wifi.dots
        } catch (t: Throwable) {
            logReadFailure("wifi", t)
        }
        try {
            val cells = sources.cellRead(context, airplane, cellLevel)
            val picked = SignalMapping.selectCell(
                settings.simChoice,
                cells.samples,
                cells.defaultDots,
                cells.defaultSub,
                cells.defaultSrc,
            )
            cellLevel = picked.dots
            networkText = sources.networkGeneration(
                context,
                airplane,
                cells.samples,
                cells.defaultSub,
                networkText,
            )
        } catch (t: Throwable) {
            logReadFailure("cell", t)
        }
    }

    /** The one place a [DuoVisual] is built; every row gets exactly this instance. */
    private fun buildVisual(): DuoVisual = DuoMapping.visual(
        level = level,
        charging = charging,
        saver = saver,
        showPercent = settings.showPercent,
        fgColor = settings.fgColor,
        wifiLevel = wifiLevel,
        cellLevel = cellLevel,
        airplane = airplane,
        dnd = dnd,
        visible = true,
        wifiOn = wifiOn,
        wifiConnected = wifiActive && wifiValidated && wifiLevel > 0,
        networkText = networkText,
        middleSlot = settings.middleSlot,
        showCharging = settings.showCharging,
        showAirplane = settings.showAirplane,
        showDnd = settings.showDnd,
        showWifiGlyph = settings.showWifiGlyph,
        showCellDots = settings.showCellDots,
        dndDots = settings.dndDots,
        percentHeight = settings.percentHeight,
        wifiDots = settings.wifiDots,
    )

    private fun publish(force: Boolean = false) {
        val next = buildVisual()
        if (!force && next == visual) return
        visual = next
        if (!deliveriesEnabled) return
        for (subscriber in subscribers) {
            try {
                subscriber.onState(next)
            } catch (t: Throwable) {
                logOnce(
                    "subscriber-dispatch",
                    "duo state: subscriber failed: ${t.javaClass.simpleName}: ${t.message}"
                )
            }
        }
    }

    // ---- broadcasts ------------------------------------------------------------------------------

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            try {
                when (action) {
                    Intent.ACTION_BATTERY_CHANGED -> onBattery(intent)
                    PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> onSaver()
                    Intent.ACTION_AIRPLANE_MODE_CHANGED -> onAirplane()
                    android.app.NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED -> onDnd()
                    WifiManager.RSSI_CHANGED_ACTION,
                    WifiManager.WIFI_STATE_CHANGED_ACTION,
                    ConnectivityManager.CONNECTIVITY_ACTION,
                    ACTION_SERVICE_STATE,
                    ACTION_ANY_DATA_STATE -> refresh()
                }
            } catch (t: Throwable) {
                logOnce(
                    "receiver:$action",
                    "duo state: $action failed: ${t.javaClass.simpleName}: ${t.message}"
                )
            }
        }
    }

    private fun onBattery(intent: Intent) {
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val raw = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        if (raw < 0) return
        val next = (raw * 100 / scale).coerceIn(0, 100)
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, 0)
        applyBattery(next, plugged, status)
    }

    private fun onSaver() = applySaver(readSaver(saver))

    private fun onDnd() = applyDnd(readDnd(dnd))

    private fun onAirplane() {
        val next = readAirplane(airplane)
        if (airplane == next) return
        airplane = next
        readSignals()
        publish()
    }

    private fun filter(): IntentFilter = IntentFilter().apply {
        addAction(Intent.ACTION_BATTERY_CHANGED)
        addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED)
        addAction(android.app.NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
        addAction(WifiManager.RSSI_CHANGED_ACTION)
        addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
        addAction(ConnectivityManager.CONNECTIVITY_ACTION)
        addAction(ACTION_SERVICE_STATE)
        addAction(ACTION_ANY_DATA_STATE)
    }

    /**
     * The mobile-data toggle is not one of the broadcasts above and voice service stays up, so without
     * this the generation label would sit until an unrelated refresh (the same observer the monitor
     * uses). A ContentObserver is event-driven, not a tick.
     */
    private val dataObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            val key = uri?.lastPathSegment
            if (key == null || key.startsWith(CellReader.MOBILE_DATA_SETTING)) refresh()
        }
    }

    private fun watchMobileData() {
        if (watchingMobileData) return
        try {
            context.contentResolver.registerContentObserver(
                android.provider.Settings.Global.CONTENT_URI,
                true,
                dataObserver,
            )
            watchingMobileData = true
        } catch (t: Throwable) {
            logOnce("mobile-data-watch", "duo state: mobile data watch failed: ${t.message}")
        }
    }

    private fun unwatchMobileData() {
        if (!watchingMobileData) return
        watchingMobileData = false
        try {
            context.contentResolver.unregisterContentObserver(dataObserver)
        } catch (t: Throwable) {
            logOnce("mobile-data-unwatch", "duo state: mobile data unwatch failed: ${t.message}")
        }
    }

    // ---- logging ---------------------------------------------------------------------------------

    private fun logSubscribers() {
        val count = subscribers.size
        logOnce("subscribers=$count", "duo state: subscribers=$count")
    }

    private fun logReadFailure(what: String, t: Throwable) {
        logOnce("read:$what", "duo state: $what read failed: ${t.javaClass.simpleName}: ${t.message}")
    }

    /** One line per process per fact, never once per broadcast burst. */
    private fun logOnce(key: String, message: String) {
        val first = synchronized(loggedFacts) { loggedFacts.add(key) }
        if (first) log(message)
    }

    private companion object {
        /** `TelephonyManager.ACTION_SERVICE_STATE_CHANGED`; the constant is not public. */
        const val ACTION_SERVICE_STATE = "android.intent.action.SERVICE_STATE"

        /** `TelephonyIntents.ACTION_ANY_DATA_CONNECTION_STATE_CHANGED`; hidden. */
        const val ACTION_ANY_DATA_STATE = "android.intent.action.ANY_DATA_STATE"
    }
}

/** The sticky battery seed, kept Android-free so the state logic stays testable. */
internal data class BatterySeed(val level: Int, val plugged: Boolean, val status: Int)

/**
 * The platform reads behind [DuoState]. Production is [RealSources]; tests inject a fake to drive the
 * Wi-Fi/cell/DND/airplane/saver paths without a telephony stack.
 */
internal interface Sources {
    fun stickyBattery(context: Context): BatterySeed?
    fun isPowerSaveOn(context: Context): Boolean
    fun isAirplaneOn(context: Context): Boolean
    fun isDndOn(context: Context): Boolean
    fun wifiSample(
        context: Context,
        currentLevel: Int,
        currentOn: Boolean,
        currentActive: Boolean,
        currentValidated: Boolean,
    ): WifiSample
    fun cellRead(context: Context, airplane: Boolean, fallbackDots: Int): CellReading
    fun networkGeneration(
        context: Context,
        airplane: Boolean,
        samples: List<CellSample>,
        defaultSub: Int,
        current: String,
    ): String
    fun registerReceiver(context: Context, receiver: BroadcastReceiver, filter: IntentFilter)
    fun unregisterReceiver(context: Context, receiver: BroadcastReceiver)
}

/**
 * The production [Sources]. It reuses the same readers the monitor already trusts: no new threshold
 * and no second DND rule may appear here.
 */
internal object RealSources : Sources {

    override fun stickyBattery(context: Context): BatterySeed? = try {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (intent == null) {
            null
        } else {
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            val raw = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            if (raw < 0) {
                null
            } else {
                BatterySeed(
                    level = (raw * 100 / scale).coerceIn(0, 100),
                    plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0,
                    status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, 0),
                )
            }
        }
    } catch (t: Throwable) {
        L.w("duo state: sticky battery: ${t.javaClass.simpleName}: ${t.message}")
        null
    }

    override fun isPowerSaveOn(context: Context): Boolean = DeviceStateReader.isPowerSaveOn(context)

    override fun isAirplaneOn(context: Context): Boolean = DeviceStateReader.isAirplaneOn(context)

    override fun isDndOn(context: Context): Boolean = DeviceStateReader.isDndOn(context)

    override fun wifiSample(
        context: Context,
        currentLevel: Int,
        currentOn: Boolean,
        currentActive: Boolean,
        currentValidated: Boolean,
    ): WifiSample = WifiReader.sample(context, currentLevel, currentOn, currentActive, currentValidated)

    override fun cellRead(context: Context, airplane: Boolean, fallbackDots: Int): CellReading =
        CellReader.read(context, airplane, fallbackDots)

    override fun networkGeneration(
        context: Context,
        airplane: Boolean,
        samples: List<CellSample>,
        defaultSub: Int,
        current: String,
    ): String = CellReader.networkGeneration(context, airplane, samples, defaultSub, current)

    override fun registerReceiver(
        context: Context,
        receiver: BroadcastReceiver,
        filter: IntentFilter,
    ) {
        context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
    }

    override fun unregisterReceiver(context: Context, receiver: BroadcastReceiver) {
        context.unregisterReceiver(receiver)
    }
}
