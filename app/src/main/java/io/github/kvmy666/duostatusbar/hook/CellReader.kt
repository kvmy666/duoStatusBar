package io.github.kvmy666.duostatusbar.hook

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import android.telephony.CarrierConfigManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import io.github.kvmy666.duostatusbar.L
import java.lang.reflect.Method
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/** `TelephonyManager.NETWORK_TYPE_UNKNOWN`; spelled out so the chooser stays Android-free. */
private const val TYPE_UNKNOWN = 0

/** Closed source enum for the data-type label: which line the generation was read from. */
internal const val GEN_SRC_PER_SUB_DATA = "per-sub-data"
internal const val GEN_SRC_PER_SUB_VOICE = "per-sub-voice"
internal const val GEN_SRC_DEFAULT = "default"
internal const val GEN_SRC_NONE = "none"

/**
 * The generation label and where it came from, kept together so the diagnostics line cannot describe a
 * different read than the one the label was drawn from.
 *
 * [type] is the `TelephonyManager.NETWORK_TYPE_*` value used; [gen] is the label ("5G"/"4G"/...), empty
 * when the data line is off or the type is unknown. [subId] is the default data subscription, [slot] its
 * SIM slot (-1 when the active list did not name it), [src] one of the `GEN_SRC_*` values.
 *
 * The line prints the raw numeric [type] as `netType=` rather than a RAT name: the name table already
 * lives in `SignalMapping`/`cell sample` (`rat=`), and a second table drifted and mislabelled iDEN. A
 * reader compares the int against the same sub's `cell sample` evidence without a second mapping.
 */
internal data class GenerationDetail(
    val subId: Int,
    val slot: Int,
    val type: Int,
    val gen: String,
    val src: String,
    val dataEnabled: Boolean
) {
    /** The one dual-SIM diagnostic line; the legacy `cell raw` line is never rewritten. */
    fun line(): String =
        "cell label sub=$subId slot=$slot netType=$type gen=${gen.ifEmpty { "off" }}" +
            " src=$src dataEnabled=$dataEnabled"
}

/**
 * Chooses the generation from the **active data subscription** only.
 *
 * [defaultSub] comes from `SubscriptionManager.getDefaultDataSubscriptionId()`. The caller's lambdas
 * read that same sub's per-subscription `TelephonyManager`; the voice fallback is the same sub's voice
 * type, never another sub's. A negative sub id is the single-SIM/unreadable case and reads the default
 * instance. No cross-subscription fallback exists: a wrong label is worse than no label.
 */
internal fun chooseGeneration(
    defaultSub: Int,
    samples: List<CellSample>,
    dataTypeOf: (Int) -> Int,
    voiceTypeOf: (Int) -> Int,
    dataEnabledOf: (Int) -> Boolean,
    nrConnectedOf: (Int) -> Boolean = { false }
): GenerationDetail {
    val sub = if (defaultSub >= 0) defaultSub else -1
    val slot = samples.firstOrNull { it.subscriptionId == defaultSub }?.slot ?: -1
    val dataEnabled = dataEnabledOf(sub)
    val data = dataTypeOf(sub)
    val voice = if (data == TYPE_UNKNOWN) voiceTypeOf(sub) else TYPE_UNKNOWN
    val type = if (data != TYPE_UNKNOWN) data else voice
    val src = when {
        type == TYPE_UNKNOWN -> GEN_SRC_NONE
        data != TYPE_UNKNOWN -> if (defaultSub >= 0) GEN_SRC_PER_SUB_DATA else GEN_SRC_DEFAULT
        else -> if (defaultSub >= 0) GEN_SRC_PER_SUB_VOICE else GEN_SRC_DEFAULT
    }
    return GenerationDetail(
        subId = defaultSub,
        slot = slot,
        type = type,
        gen = SignalMapping.networkGeneration(type, nrConnectedOf(sub), dataEnabled),
        src = src,
        dataEnabled = dataEnabled
    )
}

/**
 * The cellular platform reads behind the Duo element.
 *
 * Every reader returns the caller's current value when it cannot read — a status bar that shows a
 * slightly stale number is far better than a status bar that throws (FR-21).
 */
internal object CellReader {

    /** `Settings.Global.MOBILE_DATA`. Hidden from the SDK stub, so the name is spelled out. */
    const val MOBILE_DATA_SETTING = "mobile_data"

    /**
     * Reflective method handles are cached for the process. Every connectivity/RSSI refresh used to
     * look up `createForSubscriptionId`, the per-RAT signal getter and `ServiceState.getNrState` again
     * on SystemUI's main thread; the lookup itself is the expensive part, not the call.
     */
    private val methodCache = ConcurrentHashMap<String, Optional<Method>>()

    /**
     * The detail behind the last monitor generation read. The diagnostics line is formatted from this
     * stored value, never recomputed in the dump (a second read could name a different moment).
     */
    @Volatile
    private var lastGeneration: GenerationDetail? = null

    private fun method(cls: Class<*>, name: String, vararg parameterTypes: Class<*>): Method? {
        val key = cls.name + "#" + name + parameterTypes.joinToString(",") { it.name }
        return methodCache.computeIfAbsent(key) {
            Optional.ofNullable(runCatching { cls.getMethod(name, *parameterTypes) }.getOrNull())
        }.orElse(null)
    }

    /** Cellular spheres 0..4. */
    fun cellLevel(context: Context, airplane: Boolean, current: Int): Int = try {
        if (airplane) 0
        else {
            val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            val ss = tm?.signalStrength ?: return current
            val sub = defaultSubscriptionId()
            SignalMapping.dotsFor(stockSignal(ss, serviceStateOf(tm)) { inflateSignal(context, sub) })
        }
    } catch (t: Throwable) {
        L.w("cellLevel: ${t.message}")
        current
    }

    /**
     * Per-SIM cellular levels (0..4), in SIM-slot order, or an empty list when there is only one active
     * subscription. The dual-SIM display splits the four spheres into two pairs, one per line, so it needs
     * both levels at once (the user's request; iOS shows both carriers' signal strength).
     */
    fun cellLevels(context: Context, airplane: Boolean): List<Int> =
        cellSignals(context, airplane).map { it.level }

    /**
     * Active subscriptions with their SIM slot, id and four-dot level. The slot is preserved because
     * the UI's sim1/sim2 choice is a slot choice, not an active-list position.
     */
    fun cellSignals(context: Context, airplane: Boolean): List<SimSignal> =
        read(context, airplane).samples.map {
            SimSignal(slot = it.slot, subscriptionId = it.subscriptionId, level = it.dots)
        }

    /**
     * One refresh's cellular snapshot: one sample per active subscription plus the default line.
     *
     * The legacy reader returned only mapped dots, so a report could not tell a raw radio value from a
     * mapping failure or a different SIM's line. This reads each subscription once, keeps the raw
     * index/count/RAT/metric, and marks a failed per-subscription read `src=unavailable` instead of
     * silently reporting 0 dots. [fallbackDots] is the caller's current value, used when the default
     * read fails (FR-21).
     */
    @SuppressLint("MissingPermission")
    fun read(context: Context, airplane: Boolean, fallbackDots: Int = -1): CellReading {
        val count = maxSignalLevels()
        val defaultSub = defaultSubscriptionId()
        if (airplane) {
            return CellReading(
                samples = emptyList(),
                count = count,
                defaultRaw = -1,
                defaultMaxIndex = SignalMapping.cellMaxIndex(-1, count),
                defaultDots = 0,
                defaultSub = defaultSub,
                defaultSrc = SignalMapping.SRC_DEFAULT,
                airplane = true
            )
        }
        // One default-line snapshot feeds the aggregate line; each active subscription is read on its
        // own below. Reading `signalStrength` twice per refresh used to cost a second binder call.
        val tm = try {
            context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        } catch (t: Throwable) {
            L.w("cell telephony: ${t.message}")
            null
        }
        val strength = try {
            tm?.signalStrength
        } catch (t: Throwable) {
            L.w("cellLevel: ${t.message}")
            null
        }
        val default = defaultSignal(context, tm, strength, count, fallbackDots, defaultSub)
        val samples = try {
            val sm = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
            val active = sm?.activeSubscriptionInfoList.orEmpty()
                .sortedBy { it.simSlotIndex }
            active.map {
                sampleFor(
                    context = context,
                    slot = it.simSlotIndex,
                    subId = it.subscriptionId,
                    count = count,
                    fallbackDots = default.dots
                )
            }
        } catch (t: Throwable) {
            L.w("cellSignals: ${t.message}")
            emptyList()
        }
        return CellReading(
            samples = samples,
            count = count,
            defaultRaw = default.raw,
            defaultMaxIndex = default.maxIndex,
            defaultDots = default.dots,
            defaultSub = defaultSub,
            defaultSrc = default.src,
            airplane = false
        )
    }

    /** The default line's raw/dots and whether the read succeeded or kept the caller's value. */
    private data class DefaultSignal(
        val raw: Int,
        val maxIndex: Int,
        val dots: Int,
        val src: String
    )

    private fun defaultSignal(
        context: Context,
        tm: TelephonyManager?,
        ss: android.telephony.SignalStrength?,
        count: Int,
        fallbackDots: Int,
        defaultSub: Int
    ): DefaultSignal {
        val fallback = fallbackDots.coerceIn(0, 4)
        if (ss == null) {
            return DefaultSignal(-1, SignalMapping.cellMaxIndex(-1, count), fallback, SignalMapping.SRC_STALE)
        }
        return try {
            val raw = ss.level
            val maxIndex = SignalMapping.cellMaxIndex(raw, count)
            val stock = stockSignal(ss, serviceStateOf(tm)) { inflateSignal(context, defaultSub) }
            val dots = SignalMapping.dotsFor(stock)
            logMap("default", stock, dots)
            DefaultSignal(raw, maxIndex, dots, SignalMapping.SRC_DEFAULT)
        } catch (t: Throwable) {
            L.w("cellLevel: ${t.message}")
            DefaultSignal(-1, SignalMapping.cellMaxIndex(-1, count), fallback, SignalMapping.SRC_STALE)
        }
    }

    /**
     * One subscription's sample; a failed per-sub read is marked unavailable, never reported as 0.
     *
     * `SignalStrength.getCellSignalStrengths()` is ordered by modem/phone, not by `simSlotIndex`, so
     * it cannot stand in for a failed per-subscription read. The sample keeps `raw=-1`,
     * `src=unavailable` and the caller's documented fallback, so the host can leave the stock icon.
     */
    @SuppressLint("MissingPermission")
    internal fun sampleFor(
        context: Context,
        slot: Int,
        subId: Int,
        count: Int,
        fallbackDots: Int
    ): CellSample {
        val base = try {
            context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        } catch (t: Throwable) {
            L.w("cellLevel[$subId]: ${t.message}")
            null
        }
        return try {
            val perSub = base?.let { tm ->
                method(tm.javaClass, "createForSubscriptionId", Int::class.javaPrimitiveType!!)
                    ?.invoke(tm, subId) as? TelephonyManager
            }
            val ss = perSub?.signalStrength
            if (ss == null) {
                unavailable(slot, subId, count, fallbackDots)
            } else {
                val raw = ss.level
                val maxIndex = SignalMapping.cellMaxIndex(raw, count)
                val (dbm, metric) = signalMetric(ss)
                // R37: the dots follow what the stock bar draws for this SIM, not `raw + 1`.
                val stock = stockSignal(ss, serviceStateOf(perSub)) { inflateSignal(context, subId) }
                val dots = SignalMapping.dotsFor(stock)
                logMap(slot.toString(), stock, dots)
                CellSample(
                    slot = slot,
                    subscriptionId = subId,
                    raw = raw,
                    count = count,
                    maxIndex = maxIndex,
                    rat = ratOf(ss),
                    dbm = dbm,
                    metric = metric,
                    dots = dots,
                    src = SignalMapping.SRC_PER_SUB,
                    airplane = false,
                    stock = stock
                )
            }
        } catch (t: Throwable) {
            L.w("cellLevel[$subId]: ${t.message}")
            unavailable(slot, subId, count, fallbackDots)
        }
    }

    private fun unavailable(slot: Int, subId: Int, count: Int, fallbackDots: Int): CellSample =
        CellSample(
            slot = slot,
            subscriptionId = subId,
            raw = -1,
            count = count,
            maxIndex = SignalMapping.cellMaxIndex(-1, count),
            rat = "-",
            dbm = -999,
            metric = "-",
            dots = fallbackDots.coerceIn(0, 4),
            src = SignalMapping.SRC_UNAVAILABLE,
            airplane = false
        )

    /**
     * The primary signal's dBm and metric. Kept to one lookup per refresh: the RAT-specific getter
     * (`getRsrp`/`getSsRsrp`/...) is preferred, and `getDbm` is the guarded fallback.
     */
    private fun signalMetric(ss: android.telephony.SignalStrength): Pair<Int, String> {
        val primary = try {
            ss.cellSignalStrengths.firstOrNull()
        } catch (_: Throwable) {
            null
        }
        return signalMetric(primary)
    }

    /** The dBm/metric read for one platform `CellSignalStrength`. */
    private fun signalMetric(primary: Any?): Pair<Int, String> {
        if (primary == null) return -999 to "-"
        val name = primary.javaClass.simpleName
        val candidates = when {
            name.contains("Lte") -> listOf("getRsrp" to "rsrp", "getRssi" to "rssi")
            name.contains("Nr") -> listOf("getSsRsrp" to "rsrp", "getRsrp" to "rsrp")
            name.contains("Wcdma") || name.contains("Cdma") -> listOf("getRscp" to "rscp", "getRssi" to "rssi")
            name.contains("Gsm") -> listOf("getRssi" to "rssi")
            else -> emptyList()
        }
        for ((getter, metric) in candidates) {
            val value = readDbm(primary, getter)
            if (value != null) return value to metric
        }
        val generic = readDbm(primary, "getDbm")
        return (generic ?: -999) to (if (generic != null) "dbm" else "-")
    }

    private fun readDbm(primary: Any, getter: String): Int? = try {
        val value = method(primary.javaClass, getter)?.invoke(primary) as? Int
        // CellInfo.UNAVAILABLE is Int.MAX_VALUE; any non-negative value is a sentinel, not dBm.
        if (value == null || value > 0 || value < -200) null else value
    } catch (_: Throwable) {
        null
    }

    private fun ratOf(ss: android.telephony.SignalStrength): String = try {
        ratOf(ss.cellSignalStrengths.firstOrNull())
    } catch (_: Throwable) {
        "-"
    }

    private fun ratOf(primary: Any?): String = try {
        val name = primary?.javaClass?.simpleName ?: "-"
        name.removePrefix("CellSignalStrength").ifEmpty { "-" }
    } catch (_: Throwable) {
        "-"
    }

    /** The default data subscription; -1 when it cannot be read. */
    @SuppressLint("MissingPermission")
    private fun defaultSubscriptionId(): Int = try {
        SubscriptionManager.getDefaultDataSubscriptionId()
    } catch (_: Throwable) {
        -1
    }

    /** The `ServiceState` of one TelephonyManager (default or per-subscription), or null. */
    private fun serviceStateOf(tm: TelephonyManager?): Any? = try {
        tm?.let { method(it.javaClass, "getServiceState")?.invoke(it) }
    } catch (_: Throwable) {
        null
    }

    /**
     * R37: what the stock bar draws for one line, from the same platform objects SystemUI reads
     * (R37 inventory E2). [signalStrength] and [serviceState] are typed `Any` so a test can pass fakes
     * with the same method names. [inflate] is only consulted on the AOSP path (the vendor icon set has no
     * inflate), so the carrier-config binder call is skipped where it cannot matter.
     */
    internal fun stockSignal(signalStrength: Any, serviceState: Any?, inflate: () -> Boolean): StockSignal {
        val pair = vendorLevelPair(signalStrength)
        val aospLevel = intCall(signalStrength, "getLevel") ?: -1
        // The stock reads the voice registration state; `getState()` is its public spelling.
        val voice = intCall(serviceState, "getVoiceRegState") ?: intCall(serviceState, "getState")
        val data = intCall(serviceState, "getDataRegState")
            ?: intCall(serviceState, "getDataRegistrationState")
        val vendorUsable = SignalMapping.vendorShownLevel(pair, voice, data) != null
        val inflateNow = if (vendorUsable) false else readInflate(inflate)
        return SignalMapping.stockFromInputs(pair, aospLevel, voice, data, inflateNow)
    }

    private fun readInflate(inflate: () -> Boolean): Boolean = try {
        inflate()
    } catch (_: Throwable) {
        false
    }

    /** A no-argument int getter on [target], or null when absent/failed. */
    private fun intCall(target: Any?, name: String): Int? = try {
        target?.let { method(it.javaClass, name)?.invoke(it) as? Int }
    } catch (_: Throwable) {
        null
    }

    /**
     * The hidden `SignalStrength.getSignalStrengthLevel(): int[]` the stock pipeline reads where the
     * platform provides it (capability probe by method shape, no vendor name). Null when absent.
     */
    private fun vendorLevelPair(signalStrength: Any): IntArray? = try {
        val cls = signalStrength.javaClass
        val m = method(cls, VENDOR_LEVEL_METHOD) ?: declaredMethod(cls, VENDOR_LEVEL_METHOD)
        m?.invoke(signalStrength) as? IntArray
    } catch (_: Throwable) {
        null
    }

    private const val VENDOR_LEVEL_METHOD = "getSignalStrengthLevel"

    private fun declaredMethod(cls: Class<*>, name: String): Method? {
        val key = cls.name + "#declared#" + name
        return methodCache.computeIfAbsent(key) {
            Optional.ofNullable(
                runCatching { cls.getDeclaredMethod(name).apply { isAccessible = true } }.getOrNull()
            )
        }.orElse(null)
    }

    /** `CarrierConfigManager.KEY_INFLATE_SIGNAL_STRENGTH_BOOL`, spelled out for the compile SDK stub. */
    const val KEY_INFLATE_SIGNAL_STRENGTH = "inflate_signal_strength_bool"

    /** Per-subscription inflate flag; only successful reads are kept (a SIM change gives a new sub id). */
    private val inflateCache = ConcurrentHashMap<Int, Boolean>()

    @SuppressLint("MissingPermission")
    private fun inflateSignal(context: Context, subId: Int): Boolean {
        if (subId < 0) return false
        inflateCache[subId]?.let { return it }
        val ccm = context.getSystemService(Context.CARRIER_CONFIG_SERVICE) as? CarrierConfigManager
        val config = ccm?.getConfigForSubId(subId) ?: return false
        val value = config.getBoolean(KEY_INFLATE_SIGNAL_STRENGTH, false)
        inflateCache[subId] = value
        return value
    }

    /** The last `cell map` line per line name; a line is logged only when it changes. */
    private val lastMapLines = ConcurrentHashMap<String, String>()

    private fun logMap(sim: String, stock: StockSignal, dots: Int) {
        val line = SignalMapping.cellMapLine(sim, stock, dots)
        if (lastMapLines.put(sim, line) != line) L.i(line)
    }

    /**
     * Number of levels the platform draws for cellular bars. Current SystemUI uses 5; older/other
     * devices may use 4. The value is only used to scale into Duo's four dots, never shown as a bar.
     *
     * Cached once per process: reflection + a log line belongs at startup, not on every refresh.
     */
    @Volatile
    private var cachedLevels: Int? = null

    fun maxSignalLevels(): Int {
        cachedLevels?.let { return it }
        synchronized(this) {
            cachedLevels?.let { return it }
            val reflected = try {
                // Public on current platform docs but absent from this compile SDK's stub; reflect so
                // the module still builds and falls back to the historical four levels.
                val cls = Class.forName("android.telephony.CellSignalStrength")
                (cls.getMethod("getNumSignalStrengthLevels").invoke(null) as? Int)?.coerceIn(1, 8)
            } catch (t: Throwable) {
                L.w("maxSignalLevels: ${t.message}")
                null
            }
            val levels = reflected ?: 4
            L.i("cell levels -> $levels source=${if (reflected != null) "reflection" else "fallback"}")
            cachedLevels = levels
            return levels
        }
    }

    /** Active subscription ids in SIM-slot order; empty when unavailable. */
    @SuppressLint("MissingPermission")
    fun subscriptionIds(context: Context): List<Int> = try {
        val sm = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
        sm?.activeSubscriptionInfoList.orEmpty().sortedBy { it.simSlotIndex }.map { it.subscriptionId }
    } catch (t: Throwable) {
        L.w("subscriptionIds: ${t.message}")
        emptyList()
    }

    /**
     * The legacy line, frozen by `docs/rom-contract.md`. It still carries the selected dots and the
     * already-mapped per-subscription dots; the new `cell sample`/`cell pick` lines carry the raw
     * evidence that this line cannot.
     */
    fun diagnostic(
        context: Context,
        airplane: Boolean,
        level: Int,
        levels: List<Int>,
        generation: String
    ): String = legacyLine(maxSignalLevels(), subscriptionIds(context), airplane, level, levels, generation)

    /** The same legacy line, built from the snapshot already read so a refresh does not read twice. */
    fun diagnostic(
        reading: CellReading,
        level: Int,
        levels: List<Int>,
        generation: String
    ): String = legacyLine(reading.count, reading.subs, reading.airplane, level, levels, generation)

    private fun legacyLine(
        count: Int,
        subs: List<Int>,
        airplane: Boolean,
        level: Int,
        levels: List<Int>,
        generation: String
    ): String = "cell raw level=$level levels=$levels generation=${generation.ifEmpty { "off" }}" +
        " max=$count subs=$subs airplane=$airplane"

    /**
     * The cellular generation the phone is on ("5G"/"4G"/"3G"/"2G"), or empty when there is no
     * service. Empty is a real answer here (unknown type, or mobile data switched off), so it is
     * returned as-is rather than masked by the last value; only a failed read keeps the caller's
     * value (FR-21).
     *
     * Data off is empty on purpose. The voice radio stays registered, so the network type and NR
     * state would still say 5G/4G; the middle slot is the data-path label, and with data off it goes.
     */
    @SuppressLint("MissingPermission")
    fun networkGeneration(context: Context, airplane: Boolean, current: String): String =
        generation(context, airplane, emptyList(), defaultSubscriptionId(), current, store = false)

    /**
     * The monitor's generation read. [samples] and [defaultSub] are this refresh's snapshot, so the
     * label follows the same sub the `cell pick` line named instead of re-reading the platform. The
     * generation itself follows that default data subscription.
     */
    @SuppressLint("MissingPermission")
    fun networkGeneration(
        context: Context,
        airplane: Boolean,
        samples: List<CellSample>,
        defaultSub: Int,
        current: String
    ): String = generation(context, airplane, samples, defaultSub, current, store = true)

    private fun generation(
        context: Context,
        airplane: Boolean,
        samples: List<CellSample>,
        defaultSub: Int,
        current: String,
        store: Boolean
    ): String = try {
        if (airplane) {
            if (store) lastGeneration = null
            ""
        } else {
            val detail = readGeneration(context, samples, defaultSub)
            if (store) lastGeneration = detail
            detail.gen
        }
    } catch (t: Throwable) {
        L.w("networkGeneration: ${t.message}")
        // A failed monitor read must not leave the previous read's detail looking current.
        if (store) lastGeneration = null
        current
    }

    /** The detail the last monitor read produced; null before the first read or in airplane mode. */
    internal fun lastGenerationDetail(): GenerationDetail? = lastGeneration

    /**
     * The one dual-SIM label line, or null for a single active subscription. The legacy `cell raw` line
     * is untouched either way; this only adds evidence when a second subscription exists.
     */
    internal fun labelLine(reading: CellReading, detail: GenerationDetail?): String? =
        if (reading.samples.size > 1 && detail != null) detail.line() else null

    /**
     * Reads the generation from [defaultSub]'s own `TelephonyManager`. The caller supplies the sub
     * from the same snapshot as the `cell pick` line; this must not re-read the platform default.
     */
    @SuppressLint("MissingPermission")
    private fun readGeneration(
        context: Context,
        samples: List<CellSample>,
        defaultSub: Int
    ): GenerationDetail {
        val base = try {
            context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        } catch (t: Throwable) {
            L.w("cell telephony: ${t.message}")
            null
        }
        val perSub = HashMap<Int, TelephonyManager?>()
        fun tmFor(sub: Int): TelephonyManager? {
            if (perSub.containsKey(sub)) return perSub[sub]
            val tm = perSubscription(base, sub)
            perSub[sub] = tm
            return tm
        }
        return chooseGeneration(
            defaultSub = defaultSub,
            samples = samples,
            dataTypeOf = { sub -> readNetworkType(tmFor(sub), data = true) },
            voiceTypeOf = { sub -> readNetworkType(tmFor(sub), data = false) },
            dataEnabledOf = { sub -> isMobileDataEnabled(context, sub) },
            nrConnectedOf = { sub -> isNrConnected(tmFor(sub)) }
        )
    }

    /**
     * The per-subscription `TelephonyManager`, or the default instance when the sub is unreadable.
     *
     * [findMethod] is a test seam: the real call resolves `createForSubscriptionId` reflectively, and a
     * test can supply a resolver that fails to prove the fallback is [base].
     */
    internal fun perSubscription(
        base: TelephonyManager?,
        subId: Int,
        findMethod: (Class<*>, String, Array<Class<*>>) -> Method? = { cls, name, types ->
            method(cls, name, *types)
        }
    ): TelephonyManager? {
        if (base == null || subId < 0) return base
        return try {
            val tm = findMethod(
                base.javaClass,
                "createForSubscriptionId",
                arrayOf(Int::class.javaPrimitiveType!!)
            )?.invoke(base, subId) as? TelephonyManager
            tm ?: base
        } catch (t: Throwable) {
            L.w("cell telephony[$subId]: ${t.message}")
            base
        }
    }

    private fun readNetworkType(tm: TelephonyManager?, data: Boolean): Int = try {
        (if (data) tm?.dataNetworkType else tm?.voiceNetworkType) ?: TYPE_UNKNOWN
    } catch (t: Throwable) {
        L.w("networkGeneration type: ${t.message}")
        TYPE_UNKNOWN
    }

    /**
     * Whether the user has mobile data switched on for [subId] (-1 means the default data line).
     *
     * Unreadable means "still on": blanking a working 5G/4G label is worse than keeping it (FR-21).
     * The settings key is only the fallback; `TelephonyManager.isDataEnabled()` is the toggle itself,
     * including the per-SIM switch the quick-settings tile writes.
     */
    @SuppressLint("MissingPermission")
    fun isMobileDataEnabled(context: Context): Boolean = isMobileDataEnabled(context, -1)

    @SuppressLint("MissingPermission")
    fun isMobileDataEnabled(context: Context, subId: Int): Boolean = try {
        val base = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        val tm = perSubscription(base, subId)
        if (tm != null) tm.isDataEnabled else mobileDataSetting(context)
    } catch (t: Throwable) {
        L.w("isMobileDataEnabled: ${t.message}")
        mobileDataSetting(context)
    }

    /**
     * `Settings.Global.MOBILE_DATA` (`"mobile_data"`). Hidden from the SDK stub, so the name is
     * spelled out. Defaults to on when the setting cannot be read.
     */
    private fun mobileDataSetting(context: Context): Boolean = try {
        Settings.Global.getInt(context.contentResolver, MOBILE_DATA_SETTING, 1) == 1
    } catch (_: Throwable) {
        true
    }

    /**
     * Whether the radio is actually on NR (5G).
     *
     * On 5G NSA - which is what most carriers run - `getDataNetworkType()` reports LTE even while the
     * stock bar shows 5G, which is why the element said 4G on a 5G phone. `ServiceState.getNrState()`
     * is what the stock OxygenOS bar itself reads (`OplusMobileSignalExImpl`), so it is read here the
     * same way. Both calls are hidden/reflected and guarded: unreadable means "not NR", which only
     * costs a 5G label, never the status bar.
     */
    private fun isNrConnected(tm: TelephonyManager?): Boolean = try {
        if (tm == null) false
        else {
            val serviceState = method(tm.javaClass, "getServiceState")?.invoke(tm)
            val nrState = serviceState?.let {
                method(it.javaClass, "getNrState")?.invoke(it) as? Int
            }
            // ServiceState.NR_STATE_CONNECTED (2) / NR_STATE_NOT_RESTRICTED (3).
            nrState == 2 || nrState == 3
        }
    } catch (t: Throwable) {
        false
    }
}
