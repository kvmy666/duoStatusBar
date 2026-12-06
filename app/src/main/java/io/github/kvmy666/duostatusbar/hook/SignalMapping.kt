package io.github.kvmy666.duostatusbar.hook

import java.util.Locale

/**
 * The Wi-Fi/cellular level mapping and the middle-slot occupant choice.
 *
 * Pure and unit-tested (`DuoMappingTest`), so a change here is caught off-device.
 */
/** One active subscription's slot, id and already-mapped four-dot level. */
data class SimSignal(val slot: Int, val subscriptionId: Int, val level: Int)

/** One active subscription's raw platform signal and the four-dot result Duo draws. */
data class CellSample(
    val slot: Int,
    val subscriptionId: Int,
    /** `SignalStrength.level` before any Duo mapping; -1 when the read failed. */
    val raw: Int,
    /** `CellSignalStrength.getNumSignalStrengthLevels()`, a count, never a raw value. */
    val count: Int,
    /** Highest legal raw value on this source, derived from [raw] and [count]. */
    val maxIndex: Int,
    val rat: String,
    val dbm: Int,
    val metric: String,
    val dots: Int,
    /** `per-sub` or `unavailable`; the source of this sample. */
    val src: String,
    val airplane: Boolean,
    /**
     * R37: what the stock bar draws for this SIM, the input [dots] is mapped from. Null for a sample
     * built without it (the legacy raw/count path); [SignalMapping.cellSampleDotsProven] then falls back
     * to the legacy check.
     */
    val stock: StockSignal? = null
) {
    /** False when the level is only the documented caller fallback, never this SIM's own reading. */
    val available: Boolean get() = src != SignalMapping.SRC_UNAVAILABLE
}

/**
 * The cellular signal as the system status bar draws it: [bars] lit out of [levels] drawn bars.
 *
 * [src] names how it was obtained (`SignalMapping.STOCK_SRC_*`). [bars] is already 0 when the line is not
 * in service, exactly as the stock icon is.
 */
data class StockSignal(
    val bars: Int,
    val levels: Int,
    val inService: Boolean,
    val src: String
)

/** The subscription the drawn cellular level came from, and whether it fell back. */
data class CellSelection(
    val dots: Int,
    val slot: Int,
    val subscriptionId: Int,
    /** `per-sub`, `default`, `stale` or `fallback`. */
    val src: String,
    val fallback: Boolean
)

/**
 * One refresh's cellular reads: a sample per active subscription plus the default line.
 *
 * The default line is the platform's aggregate `SignalStrength` (the one `TelephonyManager` returns
 * without a subscription), which is what `auto` uses. Both are read from the same snapshot so the
 * report cannot show levels from two different moments.
 */
data class CellReading(
    val samples: List<CellSample>,
    val count: Int,
    val defaultRaw: Int,
    val defaultMaxIndex: Int,
    val defaultDots: Int,
    val defaultSub: Int,
    val defaultSrc: String,
    val airplane: Boolean
) {
    val slots: List<Int> get() = samples.map { it.slot }
    val subs: List<Int> get() = samples.map { it.subscriptionId }
}

object SignalMapping {

    const val SRC_PER_SUB = "per-sub"
    const val SRC_DEFAULT = "default"
    const val SRC_STALE = "stale"
    const val SRC_UNAVAILABLE = "unavailable"
    const val SRC_FALLBACK = "fallback"

    /**
     * Maps the stock Wi-Fi bar count (1..4) onto Duo's three glyph levels.
     *
     * This is the single authority for the owner's rule: system levels 1+2 -> arc 1, system 3 -> arc 2,
     * system 4 -> arc 3. When the system loses its top level, iOS loses its top arc. 0 is "no signal".
     * The name states the input scale so a caller can never pass a five-step `calculateSignalLevel`
     * value here by mistake (use [wifiDotsForCalc5] for that).
     */
    fun wifiDotsForStockBars(stockBars: Int): Int = when {
        stockBars <= 0 -> 0
        stockBars <= 2 -> 1
        stockBars == 3 -> 2
        else -> 3
    }

    /**
     * The stock bar count the reader feeds to [wifiDotsForStockBars].
     *
     * `WifiManager.calculateSignalLevel` uses AOSP's five-step scale and reports one bar fewer than
     * the OxygenOS icon (measured: stock 3 bars read as 2). The shift is pinned separately from the
     * platform call so its effect is visible in tests and in the `wifi sample` line.
     */
    fun stockWifiBars(calc5: Int): Int =
        if (calc5 <= 0) 0 else (calc5 + 1).coerceIn(1, 4)

    /**
     * The whole five-step -> stock-bars -> dots chain in one call.
     *
     * Pinned table (calc5 0..4): stock bars `0,2,3,4,4` -> dots `0,1,2,3,3`. At 5 steps a strong
     * link (-60/-62 dBm) is calc5 3 and must light all three arcs, while -75 dBm (calc5 2) is two.
     */
    fun wifiDotsForCalc5(calc5: Int): Int = wifiDotsForStockBars(stockWifiBars(calc5))

    /** Backwards-compatible name for [wifiDotsForStockBars] (input is the stock 1..4 bar count). */
    fun wifiBars(stockLevel: Int): Int = wifiDotsForStockBars(stockLevel)

    /**
     * Wi-Fi layers, bottom-up: nothing connected dims everything, then the dot, the middle arc and
     * finally the outer arc appear as the signal improves (FR-25).
     */
    fun wifiOpacities(level: Int): Triple<Float, Float, Float> = when (level.coerceIn(0, 3)) {
        0 -> Triple(0.3f, 0.3f, 0.3f)
        1 -> Triple(0.3f, 0.3f, 1f)
        2 -> Triple(0.3f, 1f, 1f)
        else -> Triple(1f, 1f, 1f)
    }

    /**
     * Maps a raw `SignalStrength.level` to the four spheres Duo draws.
     *
     * [stockLevels] is `CellSignalStrength.getNumSignalStrengthLevels()`, a **count**, while the
     * platform's raw value is an **index**. On a 5-level source the highest raw is 4; on a 4-level
     * source it is 3. The count is therefore reduced to the highest legal index before scaling, so a
     * full 4-level source lights four dots instead of three. If the caller's raw has already reached
     * the count (a bar count on 0..count, not an index), the count is the safe top instead.
     */
    /**
     * Maps a raw `SignalStrength.level` to the four spheres Duo draws.
     *
     * [hasService] distinguishes "no service" from a weak-but-present bar: a platform level of 0 is
     * the first bar when the radio is registered, not the absence of service. Only an unregistered
     * radio (or an explicit no-service/airplane state) yields 0. The level is first converted to a
     * bar count (raw + 1, capped at [stockLevels]) and then mapped through [cellDotsForBars].
     *
     * R37: no longer the drawn path. The `raw + 1` premise was never proven, and on OxygenOS the stock
     * bar is not a function of `getLevel()` at all (R37 inventory B7). Drawing goes through
     * [stockFromInputs] -> [dotsForStockBars]; this stays only for the pinned legacy tests.
     */
    fun cellDots(rawLevel: Int, stockLevels: Int, hasService: Boolean = true): Int {
        if (!hasService || rawLevel < 0) return 0
        val count = stockLevels.coerceAtLeast(1)
        val bars = if (rawLevel >= count) count else rawLevel + 1
        return cellDotsForBars(bars.coerceIn(0, count), count)
    }

    /** Backwards-compatible two-argument form; assumes the radio is in service. */
    fun cellDots(rawLevel: Int, stockLevels: Int): Int =
        cellDots(rawLevel, stockLevels, true)

    /**
     * Pure mapping from a bar count (0..[levels]) onto Duo's four dots.
     *
     * Owner's 5-bar table: bars 0..5 -> [0, 1, 1, 2, 3, 4] (bar 1 and bar 2 share dot 1; there is
     * no fifth dot). On any other level count the 4-level-or-other fallback maps bars to dots with
     * nearest rounding: bar 1 always lights at least one dot so a present-but-weak signal is never
     * drawn as "no service".
     */
    fun cellDotsForBars(bars: Int, levels: Int): Int {
        val lvl = levels.coerceAtLeast(1)
        val b = bars.coerceIn(0, lvl)
        if (b <= 0) return 0
        if (lvl == 5) {
            // Owner's table for bars 0..5.
            return listOf(0, 1, 1, 2, 3, 4)[b]
        }
        val raw = b - 1
        val maxIndex = (lvl - 1).coerceAtLeast(1)
        if (raw <= 0) return 1
        return ((4 * raw + maxIndex / 2) / maxIndex).coerceIn(1, 4)
    }

    /** The stock level came from the platform's vendor level pair (see [vendorShownLevel]). */
    const val STOCK_SRC_VENDOR = "platform-vendor"

    /** The stock level came from the AOSP mirror: `SignalStrength.getLevel()` + carrier-config inflate. */
    const val STOCK_SRC_PLATFORM = "platform"

    /** AOSP `ServiceState.STATE_IN_SERVICE`; the voice and data registration states share it. */
    const val REG_IN_SERVICE = 0

    /** Bars AOSP draws without inflate: `DEFAULT_NUM_LEVELS` (5 bins, 0..4) minus the empty state. */
    const val AOSP_DRAWN_BARS = 4

    /**
     * R37 owner rule: Duo dots / iOS bars from the bars the SYSTEM status bar shows ([stockBars] of
     * [stockLevels]). One function feeds Duo (Canvas and Rive) and iOS.
     *
     * - not in service, or no lit bar -> 0;
     * - 5 drawn bars: `[0, 1, 1, 2, 3, 4]` (stock 1 and 2 share the first dot);
     * - 4 drawn bars: identity;
     * - any other count: nearest proportional step onto four, `round(4 * b / N)`, but never below 1 for a
     *   lit bar, so a present-but-weak signal never reads as no service.
     */
    fun dotsForStockBars(stockBars: Int, stockLevels: Int, inService: Boolean): Int {
        if (!inService || stockBars <= 0 || stockLevels <= 0) return 0
        val b = stockBars.coerceAtMost(stockLevels)
        return when (stockLevels) {
            5 -> FIVE_BAR_TABLE[b]
            4 -> b
            else -> ((4 * b + stockLevels / 2) / stockLevels).coerceIn(1, 4)
        }
    }

    private val FIVE_BAR_TABLE = intArrayOf(0, 1, 1, 2, 3, 4)

    /** [dotsForStockBars] for one [StockSignal]. */
    fun dotsFor(stock: StockSignal): Int = dotsForStockBars(stock.bars, stock.levels, stock.inService)

    /**
     * In service the way SystemUI decides it (settingslib `Utils.isInService` over the combined service
     * state): voice registered, or data registered. An unreadable state keeps the legacy "in service"
     * answer, so a failed read never blanks a working bar.
     */
    fun stockInService(voiceReg: Int?, dataReg: Int?): Boolean {
        if (voiceReg == null && dataReg == null) return true
        return voiceReg == REG_IN_SERVICE || dataReg == REG_IN_SERVICE
    }

    /**
     * The level a SystemUI that reads the platform's vendor level pair draws: the hidden
     * `SignalStrength.getSignalStrengthLevel(): int[2]`. Mirrors the stock non-CT-card branch
     * (R37 inventory A2): the first entry, or the second when the first is 0, and the second when voice
     * is not registered but data is.
     *
     * Null when [pair] is not exactly two values in 0..4: the caller then uses the AOSP mirror.
     */
    fun vendorShownLevel(pair: IntArray?, voiceReg: Int?, dataReg: Int?): Int? {
        if (pair == null || pair.size != 2) return null
        if (pair.any { it !in 0..AOSP_DRAWN_BARS }) return null
        val first = if (pair[0] != 0) pair[0] else pair[1]
        val voiceIn = voiceReg == REG_IN_SERVICE
        return if (voiceIn || dataReg == null || dataReg != REG_IN_SERVICE) first else pair[1]
    }

    /**
     * The stock bars from the inputs SystemUI itself reads.
     *
     * Vendor pair usable ([vendorShownLevel] non-null): that level on the vendor four-bar icon set,
     * no inflate (the vendor shown level has no `+1`, R37 inventory A3/B5).
     * Otherwise the AOSP mirror: `numberOfLevels = 5 (+1 when inflate)` draws one bar fewer, and the shown
     * level is `level (+1 when inflate)`.
     * Either way not in service draws 0.
     */
    fun stockFromInputs(
        vendorPair: IntArray?,
        aospLevel: Int,
        voiceReg: Int?,
        dataReg: Int?,
        inflate: Boolean
    ): StockSignal {
        val inService = stockInService(voiceReg, dataReg)
        val vendor = vendorShownLevel(vendorPair, voiceReg, dataReg)
        if (vendor != null) {
            return StockSignal(
                bars = if (inService) vendor else 0,
                levels = AOSP_DRAWN_BARS,
                inService = inService,
                src = STOCK_SRC_VENDOR
            )
        }
        val levels = AOSP_DRAWN_BARS + if (inflate) 1 else 0
        val shown = if (!inService || aospLevel < 0) 0 else aospLevel + if (inflate) 1 else 0
        return StockSignal(
            bars = shown.coerceIn(0, levels),
            levels = levels,
            inService = inService,
            src = STOCK_SRC_PLATFORM
        )
    }

    /** One line per value change: the stock input, where it came from, and the dots drawn. */
    fun cellMapLine(sim: String, stock: StockSignal, dots: Int): String =
        "cell map sim=$sim stock=${stock.bars}/${stock.levels} src=${stock.src}" +
            " service=${stock.inService} dots=$dots"

    /** Highest legal raw for [stockLevels]' count, given the raw value actually observed. */
    fun cellMaxIndex(rawLevel: Int, stockLevels: Int): Int {
        val count = stockLevels.coerceAtLeast(1)
        return if (rawLevel >= count) count else maxOf(count - 1, 1)
    }

    /**
     * Whether a [CellSample]'s dots were derived from its own raw/count instead of carried over.
     *
     * This is the provenance seam the tests use: on a 5-level in-service source raw 3 must draw 3 dots
     * and raw 2 must draw 2, never 1. An `unavailable` sample is exempt because its dots are the
     * documented caller fallback, not a claim about this SIM.
     */
    fun cellSampleDotsProven(sample: CellSample, hasService: Boolean = true): Boolean {
        if (!sample.available) return true
        val stock = sample.stock ?: return sample.dots == cellDots(sample.raw, sample.count, hasService)
        return sample.dots == dotsFor(stock)
    }

    /**
     * Chooses the dots for the user's SIM setting. `sim1`/`sim2` are *slot* selections, not list
     * positions: a phone can have only slot 2 active, and the active-subscription list would then be
     * one entry. A missing slot keeps [defaultLevel] (the platform's default data line) instead of
     * silently showing the other SIM's bars.
     */
    fun selectedCellLevel(choice: String, signals: List<SimSignal>, defaultLevel: Int): Int =
        when (choice) {
            "sim1" -> signals.firstOrNull { it.slot == 0 }?.level ?: defaultLevel
            "sim2" -> signals.firstOrNull { it.slot == 1 }?.level ?: defaultLevel
            else -> defaultLevel
        }

    /**
     * The SIM-setting selection with its provenance. Unlike [selectedCellLevel] this keeps the slot,
     * subscription id and source, so a report can show which line produced the drawn dots.
     *
     * A missing slot falls back to [defaultDots] with `slot=-1/sub=-1`. An unreadable slot keeps its
     * identity but is marked `fallback`, never silently reported as a per-subscription read.
     */
    fun selectCell(
        choice: String,
        samples: List<CellSample>,
        defaultDots: Int,
        defaultSub: Int,
        defaultSrc: String = SRC_DEFAULT
    ): CellSelection {
        val wantedSlot = when (choice) {
            "sim1" -> 0
            "sim2" -> 1
            else -> null
        }
        if (wantedSlot == null) {
            return CellSelection(defaultDots, -1, defaultSub, defaultSrc, fallback = false)
        }
        val sample = samples.firstOrNull { it.slot == wantedSlot }
            ?: return CellSelection(defaultDots, -1, -1, SRC_FALLBACK, fallback = true)
        if (sample.src == SRC_UNAVAILABLE) {
            return CellSelection(
                defaultDots,
                sample.slot,
                sample.subscriptionId,
                SRC_FALLBACK,
                fallback = true
            )
        }
        return CellSelection(sample.dots, sample.slot, sample.subscriptionId, sample.src, fallback = false)
    }

    /** One bounded diagnostic line per active subscription, emitted after the legacy line. */
    fun cellSampleLine(sample: CellSample): String =
        "cell sample sub=${sample.subscriptionId} slot=${sample.slot} raw=${sample.raw}" +
            " count=${sample.count} maxIndex=${sample.maxIndex} rat=${sample.rat}" +
            " dbm=${sample.dbm} metric=${sample.metric} dots=${sample.dots}" +
            " src=${sample.src} airplane=${sample.airplane}"

    /** One selection line per refresh; [choice] is the user's `auto`/`sim1`/`sim2` setting. */
    fun cellPickLine(choice: String, selection: CellSelection, defaultSub: Int): String =
        "cell pick sim=${choice.ifEmpty { "auto" }} slot=${selection.slot}" +
            " sub=${selection.subscriptionId} dots=${selection.dots} src=${selection.src}" +
            " fallback=${selection.fallback} defaultSub=$defaultSub"

    /** Four cellular spheres; `level` 0..4 spheres lit. */
    fun cellOpacities(level: Int): List<Float> {
        val n = level.coerceIn(0, 4)
        return (1..4).map { if (it <= n) 1f else 0.3f }
    }

    /** Four spheres, fully gone. Used when they have nothing left to report. */
    private val HIDDEN_SPHERES = listOf(0f, 0f, 0f, 0f)

    /**
     * What the four spheres under the ring should show.
     *
     * With [wifiDots] off, they are the cellular bars, dimmed to empty while airplane mode is on.
     * With it on they stay cellular whenever airplane mode is off. Airplane mode hands them to
     * Wi-Fi while that radio is on, and removes them when Wi-Fi is off too.
     */
    fun sphereOpacities(
        cellLevel: Int,
        wifiLevel: Int,
        airplane: Boolean,
        wifiOn: Boolean,
        wifiDots: Boolean
    ): List<Float> = when {
        !wifiDots || !airplane -> cellOpacities(if (airplane) 0 else cellLevel)
        wifiOn -> cellOpacities(wifiAsSpheres(wifiLevel))
        else -> HIDDEN_SPHERES
    }

    /**
     * Duo's Wi-Fi level (0..3) back onto four spheres.
     *
     * The glyph compresses the stock four-bar icon (1–2 bars → 1, 3 → 2, 4 → 3). The spheres have
     * a place for each stock bar, so each compressed step lands on the stronger bar it stands for.
     */
    private fun wifiAsSpheres(wifiLevel: Int): Int = when (wifiLevel.coerceIn(0, 3)) {
        0 -> 0
        1 -> 2
        2 -> 3
        else -> 4
    }

    /** The middle slot's occupants, in the order the state machine expects (see `scene.rml`). */
    const val MIDDLE_OFF = 0
    const val MIDDLE_WIFI = 1
    const val MIDDLE_AIRPLANE = 2
    const val MIDDLE_DND = 3

    /** The cellular generation shown when Wi-Fi is off (FR-06): "5G"/"4G"/"3G"/"2G". */
    const val MIDDLE_NETWORK = 4

    /**
     * FR-06/FR-16: airplane wins the slot, then DND, then a **connected** Wi-Fi, then the cellular
     * generation. [wifiConnected] is false when the radio is on but there is no network through it, in
     * which case the phone is on mobile data and the generation is the honest thing to show.
     *
     * [showAirplane] and [showDnd] are the user's choices. A status that is off is skipped, so the
     * slot stays on Wi-Fi or the generation. Wi-Fi and the generation are always eligible.
     */
    fun middleMode(
        airplane: Boolean,
        dnd: Boolean,
        wifiOn: Boolean = true,
        hasNetwork: Boolean = false,
        wifiConnected: Boolean = true,
        showAirplane: Boolean = true,
        showDnd: Boolean = true
    ): Int = when {
        showAirplane && airplane -> MIDDLE_AIRPLANE
        showDnd && dnd -> MIDDLE_DND
        wifiOn && wifiConnected -> MIDDLE_WIFI
        hasNetwork -> MIDDLE_NETWORK
        // Wi-Fi on but not connected, and no generation to name: keep the dim glyph rather than empty.
        wifiOn -> MIDDLE_WIFI
        else -> MIDDLE_OFF
    }

    /**
     * The cellular generation label for a `TelephonyManager.NETWORK_TYPE_*` value.
     *
     * Android-free on purpose: the type constants are spelled out as literals so this stays in the
     * pure, unit-tested half. Unknown or Wi-Fi-calling types map to empty, which leaves the slot off
     * rather than showing a label that means nothing.
     *
     * [dataEnabled] is the user's mobile-data switch. Voice service stays registered after that switch
     * is turned off, so the radio type would still read 5G/4G; the slot names the data path, and with
     * data off there is nothing to name.
     */
    fun networkGeneration(type: Int, nrConnected: Boolean = false, dataEnabled: Boolean = true): String {
        if (!dataEnabled) return ""
        // The phone's radio reports NR as connected. On 5G NSA the data network type is still LTE, so
        // this is the only honest 5G signal - it is what the stock OxygenOS bar reads (see
        // `OplusMobileSignalExImpl`: `ServiceState.getNrState()` 2 or 3 means 5G).
        if (nrConnected) return "5G"
        return when (type) {
            // NETWORK_TYPE_NR
            20 -> "5G"
            // NETWORK_TYPE_LTE, NETWORK_TYPE_LTE_CA
            13, 19 -> "4G"
            // UMTS, EVDO_0/A, HSDPA, HSUPA, HSPA, EVDO_B, EHRPD, HSPAP, TD_SCDMA
            3, 5, 6, 8, 9, 10, 12, 14, 15, 17 -> "3G"
            // GPRS, EDGE, CDMA, 1xRTT, IDEN, GSM
            1, 2, 4, 7, 11, 16 -> "2G"
            else -> ""
        }
    }
}

/**
 * The generic network-type label mapping shared by every display path.
 *
 * A stock bar can name LTE in several spellings. The owner asked the status bar to show the generation
 * the user expects instead of the technology name: `LTE`/`LTE_CA` -> `4G`, and the plus/advanced
 * spellings (`LTE+`, `LTE-A`, `LTE_CA+`) -> `4G+`. The labels the artboard already draws are returned
 * unchanged, and an unknown string is rejected (`null`) so a stock label can never invent a generation.
 * The rule is keyed on the label string only (trimmed, case-insensitive), so it needs no vendor branch.
 */
internal object IosDataLabelMapping {

    fun normalize(label: String?): String? {
        val raw = label?.trim()?.uppercase(Locale.ROOT) ?: return null
        if (raw.isEmpty()) return null
        return when (raw) {
            "LTE", "LTE_CA", "LTE-CA" -> "4G"
            "LTE-A", "LTE+", "LTE-A+", "LTE_CA+", "LTE-CA+" -> "4G+"
            "5G", "5G+", "3G", "H", "H+", "E", "G", "4G", "4G+" -> raw
            else -> null
        }
    }
}
