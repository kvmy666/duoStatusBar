package io.github.kvmy666.duostatusbar.hook

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import io.github.kvmy666.duostatusbar.BuildConfig
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.ProcessIdentity
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import io.github.kvmy666.duostatusbar.settings.SettingsBridge
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reads the user's settings out of the app's provider, from inside System UI (FR-03/16/17).
 *
 * Only the *shared contract constants* come from [DuoPrefs] — its storage methods are never called from
 * here, because inside this process `context.getSharedPreferences` would be System UI's own storage, not the
 * app's. The values arrive over the provider, which is the only channel that crosses the uid boundary.
 *
 * Every read is guarded and falls back to [DEFAULT]: a status bar must not care whether the settings app is
 * installed, running, or being upgraded.
 */
internal data class ModuleSettings(
    val enabled: Boolean,
    val useRive: Boolean,
    val showPercent: Boolean,
    val sizePercent: Int,
    val offsetX: Int,
    val liveApply: Boolean,
    val systemClockFont: Boolean,
    val revealMs: Int,
    val revision: Long,
    val tapAction: String,
    val doubleTapAction: String,
    val longPressAction: String,
    val indicatorsTapAction: String,
    val indicatorsDoubleTapAction: String,
    val indicatorsLongPressAction: String,
    val animationsEnabled: Boolean,
    val arrivalEnabled: Boolean,
    val departureEnabled: Boolean,
    val chargingEnabled: Boolean,
    /** Whether the charging bolt is drawn at all (separate from [chargingEnabled], the animation). */
    val showChargingBolt: Boolean,
    /** "auto" follows the bar's own icon colour; "black"/"white" are manual overrides. */
    val iconColor: String,
    /** False leaves the icons Duo does not replace (silent, vibrate, alarm…) visible. */
    val hideOtherIcons: Boolean,
    /** Whether Duo is drawn in the Quick Settings surface. */
    val showInQs: Boolean,
    /** Whether Duo is drawn in the full notification-shade header. */
    val showInShade: Boolean,
    /** Whether Airplane mode may take the middle slot. Wi-Fi and 5G/4G stay eligible either way. */
    val showAirplane: Boolean,
    /**
     * How Do Not Disturb is drawn while it is on: "off", "middle", or "dots".
     * "middle" is the moon in the ring. "dots" turns the signal dots into that moon.
     */
    val dndMode: String,
    /** Which cellular line the spheres show on a dual-SIM phone: "auto", "sim1" or "sim2". */
    val simChoice: String,
    /** 0 is the original percentage seat; 100 is fully raised, clear of a center punch-hole. */
    val percentHeight: Int,
    /** True draws the inner icons beside the ring, each with its own place. */
    val splitIndicators: Boolean,
    /** Horizontal nudge for that icon cluster, in dp. The ring keeps [offsetX]. */
    val indicatorsOffsetX: Int,
    /**
     * When true with [splitIndicators], the ring is centered on the status bar and [offsetX] nudges
     * from that center. A wider clock does not move it.
     */
    val lockRing: Boolean,
    /**
     * When true, airplane mode turns the four spheres into Wi-Fi strength. They stay cellular
     * while airplane mode is off, and they disappear in airplane mode with Wi-Fi off.
     */
    val wifiDots: Boolean,
    /**
     * Percent of the icon's width kept in the strip. 100 is the full slot; 0 lets the other
     * status icons sit against the screen edge.
     */
    val edgePadding: Int,
    /**
     * Which rendering engine the user asked for: "auto", "rive" or "canvas". Parsed with
     * [DuoPrefs.normalizeEngine] so an unknown value cannot blank the bar.
     */
    val engineMode: String = DuoPrefs.ENGINE_AUTO,
    val middleSlot: String = DuoPrefs.MIDDLE_SLOT_AUTO,
    val showWifiGlyph: Boolean = true,
    val showCellDots: Boolean = true,
    val eventMask: Int = DuoPrefs.EVENT_ALL,
    /** Whether a download may replace the ring's charging/battery display at all. */
    val downloadProgressEnabled: Boolean = true,
    /** Whether the main ring alternates its seat by one pixel each wall-clock hour. */
    val burnInEnabled: Boolean = false,
    /**
     * Stock status-bar icons the user chose to hide, as the canonical CSV published by the app
     * (for example `"alarm,battery,clock"`). Empty means none; [hideOtherIcons] is the separate
     * legacy "hide all" flag.
     */
    val hiddenStockIcons: String = "",
    /** Which ring drawing to load: [DuoPrefs.DESIGN_OLD] or [DuoPrefs.DESIGN_NEW]. */
    val designStyle: String = DuoPrefs.DESIGN_OLD,
    /** Whether the iOS 27 status-bar skin is on. Off leaves every Duo path untouched. */
    val iosMode: Boolean = false,
    /** iOS icon offset as a percent of the icon's drawn width, clamped -25..25. 0 is today's seat. */
    val iosBatteryOffset: Int = 0,
    /** iOS icon scale as a percent; 100 is today's drawing, clamped 50..200. */
    val iosBatteryScale: Int = DuoPrefs.DEFAULT_ICON_SCALE,
    val iosWifiOffset: Int = 0,
    val iosWifiScale: Int = DuoPrefs.DEFAULT_ICON_SCALE,
    val iosCellOffset: Int = 0,
    val iosCellScale: Int = DuoPrefs.DEFAULT_ICON_SCALE,
    /** "auto", "single" or "dual"; a missing column is the automatic choice. */
    val simDisplay: String = DuoPrefs.SIM_DISPLAY_AUTO,
    /** Whether the iOS battery draws the level inside it; missing keeps today's battery. */
    val iosPercentInside: Boolean = false,
    /** Whether the iOS icons hide the Wi-Fi 6 badge and the data arrows; missing keeps them shown. */
    val hideExtras: Boolean = true,
    /** iOS v3 placement mode: [DuoPrefs.IOS_V3_SIMPLE] moves one block per surface; "advanced" per piece. */
    val iosV3Mode: String = DuoPrefs.IOS_V3_SIMPLE,
    /** Per-surface block placement (home, keyguard, shade, Quick Settings), X/Y dp + block size %. */
    val iosV3HomeX: Int = 0,
    val iosV3HomeY: Int = 0,
    val iosV3HomeScale: Int = DuoPrefs.DEFAULT_IOS_V3_SCALE,
    val iosV3KeyguardX: Int = 0,
    val iosV3KeyguardY: Int = 0,
    val iosV3KeyguardScale: Int = DuoPrefs.DEFAULT_IOS_V3_SCALE,
    val iosV3ShadeX: Int = 0,
    val iosV3ShadeY: Int = 0,
    val iosV3ShadeScale: Int = DuoPrefs.DEFAULT_IOS_V3_SCALE,
    val iosV3QsX: Int = 0,
    val iosV3QsY: Int = 0,
    val iosV3QsScale: Int = DuoPrefs.DEFAULT_IOS_V3_SCALE,
    /** Advanced-mode per-piece placement: X/Y in dp and scale as a percent, shared by all surfaces. */
    val iosV3CellX: Int = 0,
    val iosV3CellY: Int = 0,
    val iosV3CellScale: Int = DuoPrefs.DEFAULT_IOS_V3_SCALE,
    val iosV3WifiX: Int = 0,
    val iosV3WifiY: Int = 0,
    val iosV3WifiScale: Int = DuoPrefs.DEFAULT_IOS_V3_SCALE,
    val iosV3BatteryX: Int = 0,
    val iosV3BatteryY: Int = 0,
    val iosV3BatteryScale: Int = DuoPrefs.DEFAULT_IOS_V3_SCALE,
    /** R29: the opt-in that makes iOS mode use the v3 engine on a known family. Off keeps v2. */
    val iosV3Beta: Boolean = false,
    /** Debug-only: collect the v3 pull trace. Missing (an older app) keeps it off. */
    val v3PullTrace: Boolean = false
) {
    /** Whether Do Not Disturb may take the middle of the ring. */
    val showDnd: Boolean get() = DuoPrefs.dndInMiddle(dndMode)

    /**
     * Issue 7: the user's per-icon transform. [drawnWidthPx] is the width this glyph draws at with a
     * 100 % scale, so an unchanged setting returns exactly today's pixels.
     */
    fun iosTransform(kind: IosIconKind, drawnWidthPx: Float): IosUserTransform = when (kind) {
        IosIconKind.BATTERY -> iosUserTransform(iosBatteryOffset, iosBatteryScale, drawnWidthPx)
        IosIconKind.WIFI -> iosUserTransform(iosWifiOffset, iosWifiScale, drawnWidthPx)
        IosIconKind.CELL -> iosUserTransform(iosCellOffset, iosCellScale, drawnWidthPx)
    }

    companion object {
        val DEFAULT = ModuleSettings(
            enabled = false,
            useRive = true,
            showPercent = true,
            sizePercent = 100,
            offsetX = 0,
            liveApply = true,
            systemClockFont = true,
            revealMs = DuoPrefs.DEFAULT_REVEAL_MS,
            revision = 0L,
            tapAction = "no_action",
            doubleTapAction = "no_action",
            longPressAction = "no_action",
            indicatorsTapAction = "no_action",
            indicatorsDoubleTapAction = "no_action",
            indicatorsLongPressAction = "no_action",
            animationsEnabled = true,
            arrivalEnabled = true,
            departureEnabled = true,
            chargingEnabled = true,
            showChargingBolt = true,
            iconColor = "auto",
            hideOtherIcons = false,
            showInQs = true,
            showInShade = true,
            showAirplane = true,
            dndMode = DuoPrefs.DND_MIDDLE,
            simChoice = "auto",
            percentHeight = DuoPrefs.DEFAULT_PERCENT_HEIGHT,
            splitIndicators = false,
            indicatorsOffsetX = 0,
            lockRing = false,
            wifiDots = false,
            edgePadding = DuoPrefs.DEFAULT_EDGE_PADDING,
            engineMode = DuoPrefs.ENGINE_AUTO,
            middleSlot = DuoPrefs.MIDDLE_SLOT_AUTO,
            showWifiGlyph = true,
            showCellDots = true,
            eventMask = DuoPrefs.EVENT_ALL,
            downloadProgressEnabled = true,
            burnInEnabled = false,
            hiddenStockIcons = "",
            designStyle = DuoPrefs.DESIGN_OLD,
            iosMode = false,
            iosBatteryOffset = 0,
            iosBatteryScale = DuoPrefs.DEFAULT_ICON_SCALE,
            iosWifiOffset = 0,
            iosWifiScale = DuoPrefs.DEFAULT_ICON_SCALE,
            iosCellOffset = 0,
            iosCellScale = DuoPrefs.DEFAULT_ICON_SCALE,
            simDisplay = DuoPrefs.SIM_DISPLAY_AUTO,
            iosPercentInside = false,
            hideExtras = true,
            iosV3Mode = DuoPrefs.IOS_V3_SIMPLE,
            iosV3HomeX = 0,
            iosV3HomeY = 0,
            iosV3HomeScale = DuoPrefs.DEFAULT_IOS_V3_SCALE,
            iosV3KeyguardX = 0,
            iosV3KeyguardY = 0,
            iosV3KeyguardScale = DuoPrefs.DEFAULT_IOS_V3_SCALE,
            iosV3ShadeX = 0,
            iosV3ShadeY = 0,
            iosV3ShadeScale = DuoPrefs.DEFAULT_IOS_V3_SCALE,
            iosV3QsX = 0,
            iosV3QsY = 0,
            iosV3QsScale = DuoPrefs.DEFAULT_IOS_V3_SCALE,
            iosV3CellX = 0,
            iosV3CellY = 0,
            iosV3CellScale = DuoPrefs.DEFAULT_IOS_V3_SCALE,
            iosV3WifiX = 0,
            iosV3WifiY = 0,
            iosV3WifiScale = DuoPrefs.DEFAULT_IOS_V3_SCALE,
            iosV3BatteryX = 0,
            iosV3BatteryY = 0,
            iosV3BatteryScale = DuoPrefs.DEFAULT_IOS_V3_SCALE,
            iosV3Beta = false,
            v3PullTrace = false
        )
    }
}

internal object DuoSettingsClient {

    private const val TAG = "DuoSB"

    /** How often the bridge may ask the app to push, so a broken provider cannot spam it. */
    private const val BRIDGE_REQUEST_MS = 15_000L

    /** One refusal line per process: a side process must be visible, not noisy. */
    private val statusWriteRefusedLogged = AtomicBoolean(false)

    /**
     * A side process has no status bar and no main-process state. Letting it write the app's status or
     * dump overwrote the real report with "status bar window: not attached" (One UI `:edgelighting`).
     * The install gate already keeps hooks out of side processes; this is the writer-side guarantee.
     */
    private fun refuseSideProcessWrite(): Boolean {
        if (ProcessIdentity.isMainSystemUi()) return false
        if (statusWriteRefusedLogged.compareAndSet(false, true)) {
            L.w(
                "status write refused: side process=${ProcessIdentity.processName()} " +
                    "pid=${ProcessIdentity.pid()}"
            )
        }
        return true
    }

    /**
     * Orientation reported by the status-bar window's own configuration change. Resources on the
     * application context can lag that callback, so a read during the swap trusts this when it is set.
     */
    @Volatile
    private var forcedOrientation: Int = Configuration.ORIENTATION_UNDEFINED

    fun useOrientation(orientation: Int) {
        if (orientation == Configuration.ORIENTATION_PORTRAIT ||
            orientation == Configuration.ORIENTATION_LANDSCAPE
        ) {
            forcedOrientation = orientation
        }
    }

    private fun effectiveOrientation(context: Context): Int {
        val forced = forcedOrientation
        return if (forced == Configuration.ORIENTATION_PORTRAIT ||
            forced == Configuration.ORIENTATION_LANDSCAPE
        ) {
            forced
        } else {
            context.resources.configuration.orientation
        }
    }

    /**
     * A column added after a module is already running. Missing means the older default, so a
     * settings app that has not been updated yet cannot blank the status bar.
     */
    private fun Cursor.optionalInt(column: String, fallback: Int = 0): Int {
        val index = getColumnIndex(column)
        return if (index < 0 || isNull(index)) fallback else getInt(index)
    }

    /** A column the running settings app may not publish yet. Missing or empty keeps [fallback]. */
    private fun Cursor.optionalBool(column: String, fallback: Boolean): Boolean {
        val index = getColumnIndex(column)
        return if (index < 0 || isNull(index)) fallback else getInt(index) == 1
    }

    /** A string column the running settings app may not publish yet. Missing or empty keeps [fallback]. */
    private fun Cursor.optionalString(column: String, fallback: String): String {
        val index = getColumnIndex(column)
        if (index < 0 || isNull(index)) return fallback
        return getString(index) ?: fallback
    }

    /** A nullable string column: missing, null or empty means "not published" (null). */
    private fun Cursor.optionalNullableString(column: String): String? {
        val index = getColumnIndex(column)
        if (index < 0 || isNull(index)) return null
        return getString(index)?.takeIf { it.isNotEmpty() }
    }

    /**
     * One parsed row: the settings plus the wire metadata that must travel with them. Reading both from
     * the same cursor is what makes [readResult] atomic.
     */
    internal data class SettingsRow(
        val settings: ModuleSettings,
        val wireSchema: Int,
        val installId: String?
    )

    /** Sent by the app after a write, so the module re-reads without polling (NFR-2). */
    const val ACTION_SETTINGS_CHANGED = "io.github.kvmy666.duostatusbar.SETTINGS_CHANGED"

    private val uri: Uri get() = Uri.parse("content://${DuoPrefs.AUTHORITY}")

    /**
     * Whether the *last* [read] could not reach the app's provider at all, as opposed to the provider
     * answering "the module is off". The two are indistinguishable in [ModuleSettings.DEFAULT] (both are
     * `enabled=false`) but need opposite handling: "off" is the user's wish, "unreachable" must not be
     * mistaken for it. ColorOS/realme showed exactly that failure — the module loaded, read nothing and
     * fell back to `stage 0`, so the element never drew even though the app's master switch was on.
     */
    @Volatile
    var providerUnreachable: Boolean = false
        private set

    /** Whether the last [read] was answered by the signed app bridge because the provider was unreachable. */
    @Volatile
    var servedFromBridge: Boolean = false
        private set

    /**
     * The settings from the last successful provider or bridge read, exposed through [lastRead] for a
     * caller that must decide without a Context (the hook-side iOS gate). Never used to pick a value;
     * it only mirrors what the normal read path already resolved.
     */
    @Volatile
    private var lastReadSettings: ModuleSettings? = null

    // ------------------------------------------------------------ provider-independent bridge
    // On a ROM where System UI cannot see the app's provider (One UI 8: "Unknown authority"), settings
    // arrive over a broadcast. The payload uses [DuoPrefs.BRIDGE_COLUMNS] (legacy prefix + R2 tail), which
    // is parsed by name and projected back into [DuoPrefs.COLUMNS]; [fromCursor] itself is unchanged.

    @Volatile private var bridgeRegistered = false
    @Volatile private var bridge: SettingsRow? = null
    @Volatile private var bridgeLandscape: SettingsRow? = null
    @Volatile private var lastRequestAt = 0L

    /** One closed rejection line per process: a newer wire schema is visible but never noisy. */
    private val wireSchemaRejectedLogged = AtomicBoolean(false)

    private val bridgeReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            if (intent?.action != SettingsBridge.ACTION_SETTINGS_PUSH) return
            try {
                @Suppress("UNCHECKED_CAST")
                val values = intent.getSerializableExtra(SettingsBridge.EXTRA_VALUES) as? ArrayList<Any?>
                    ?: return
                if (values.isEmpty()) {
                    L.i("settings bridge receive: values=${values.size} columns=${DuoPrefs.BRIDGE_COLUMNS.size} using=0")
                    return
                }
                val count = bridgeColumnCount(values.size, DuoPrefs.BRIDGE_COLUMNS.size)
                val row = bridgeValuesToRow(values)
                val cursor = MatrixCursor(DuoPrefs.COLUMNS).apply { addRow(row) }
                cursor.moveToFirst()
                val portrait = rowFromCursor(cursor, Configuration.ORIENTATION_PORTRAIT)
                val landscape = rowFromCursor(cursor, Configuration.ORIENTATION_LANDSCAPE)
                bridge = portrait
                bridgeLandscape = landscape
                val chosen = if (c != null &&
                    effectiveOrientation(c) == Configuration.ORIENTATION_LANDSCAPE
                ) {
                    landscape
                } else {
                    portrait
                }
                if (chosen.wireSchema <= DuoPrefs.WIRE_SCHEMA) lastReadSettings = chosen.settings
                providerUnreachable = false
                L.i("settings bridge receive: values=${values.size} columns=${DuoPrefs.BRIDGE_COLUMNS.size} using=$count")
            } catch (t: Throwable) {
                L.w("settings bridge receive: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    /** Skew-safe value count for a bridge push that may come from an older or newer build. */
    internal fun bridgeColumnCount(valueCount: Int, columnCount: Int): Int = minOf(valueCount, columnCount)

    /**
     * Maps a bridge push from [DuoPrefs.BRIDGE_COLUMNS] into [DuoPrefs.COLUMNS] by name, so an older
     * module reads the pre-R2 prefix unchanged and a newer module finds the R2 tail at the end. Values
     * the push does not carry are null; the optional readers treat null as "not published" and keep
     * their defaults.
     */
    internal fun bridgeValuesToRow(values: List<Any?>): Array<Any?> {
        val count = minOf(values.size, DuoPrefs.BRIDGE_COLUMNS.size)
        val byName = HashMap<String, Any?>(count)
        for (i in 0 until count) byName[DuoPrefs.BRIDGE_COLUMNS[i]] = values[i]
        return Array(DuoPrefs.COLUMNS.size) { byName[DuoPrefs.COLUMNS[it]] }
    }

    /** Registers the bridge receiver once. Safe to call from the read path; never throws. */
    private fun ensureBridge(context: Context) {
        if (bridgeRegistered) return
        synchronized(this) {
            if (bridgeRegistered) return
            try {
                // EXPORTED so the app (a different uid) can deliver; the signature permission still
                // restricts the sender to our own app.
                context.registerReceiver(
                    bridgeReceiver,
                    IntentFilter(SettingsBridge.ACTION_SETTINGS_PUSH),
                    SettingsBridge.PERMISSION,
                    null,
                    Context.RECEIVER_EXPORTED
                )
                bridgeRegistered = true
                L.i("settings bridge registered")
            } catch (t: Throwable) {
                L.w("settings bridge register: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    /** Asks the app to push the settings, rate-limited so a broken provider cannot spam it. */
    private fun requestFromApp(context: Context) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastRequestAt < BRIDGE_REQUEST_MS) return
        lastRequestAt = now
        try {
            context.sendBroadcast(
                Intent(SettingsBridge.ACTION_SETTINGS_REQUEST).setPackage(BuildConfig.APPLICATION_ID)
            )
            L.i("settings bridge: requested from app")
        } catch (t: Throwable) {
            L.w("settings bridge request: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * The settings for the current orientation, together with the flags and wire metadata that describe
     * how they were obtained, captured from **one** cursor/read.
     *
     * The provider is tried first; when it cannot be reached, the last bridge push is used, and the app
     * is asked to push if the bridge is empty too. A `wire_schema` newer than [DuoPrefs.WIRE_SCHEMA] is
     * rejected: the result keeps the parsed values (for diagnostics) but sets [SettingsReadResult.rejected]
     * so no caller may treat it as authoritative or as an off.
     */
    fun readResult(context: Context): SettingsReadResult {
        ensureBridge(context)
        val orientation = effectiveOrientation(context)
        servedFromBridge = false
        val fromProvider = readProvider(context, orientation)
        if (fromProvider != null) {
            providerUnreachable = false
            val rejected = fromProvider.wireSchema > DuoPrefs.WIRE_SCHEMA
            if (rejected) logWireSchemaRejected(fromProvider.wireSchema)
            return SettingsReadResult(
                settings = fromProvider.settings,
                unreachable = false,
                fromBridge = false,
                wireSchema = fromProvider.wireSchema,
                installId = fromProvider.installId,
                rejected = rejected
            )
        }
        providerUnreachable = true
        val bridged = if (orientation == Configuration.ORIENTATION_LANDSCAPE) bridgeLandscape else bridge
        if (bridged != null) {
            L.i("settings via bridge (rev ${bridged.settings.revision})")
            servedFromBridge = true
            val rejected = bridged.wireSchema > DuoPrefs.WIRE_SCHEMA
            if (rejected) logWireSchemaRejected(bridged.wireSchema)
            return SettingsReadResult(
                settings = bridged.settings,
                unreachable = true,
                fromBridge = true,
                wireSchema = bridged.wireSchema,
                installId = bridged.installId,
                rejected = rejected
            )
        }
        requestFromApp(context)
        return SettingsReadResult(
            settings = ModuleSettings.DEFAULT,
            unreachable = true,
            fromBridge = false
        )
    }

    /**
     * The settings for the current orientation. Thin wrapper over [readResult] kept for source
     * compatibility; new callers should use the atomic result and inspect its metadata.
     */
    fun read(context: Context): ModuleSettings = readResult(context).settings

    /** One closed line per process naming the unsupported schema; the install id is never logged. */
    private fun logWireSchemaRejected(schema: Int) {
        if (wireSchemaRejectedLogged.compareAndSet(false, true)) {
            L.w(
                "settings rejected: reason=wire_schema_newer schema=$schema " +
                    "supported=${DuoPrefs.WIRE_SCHEMA}"
            )
        }
    }

    /**
     * The settings resolved by the last successful provider or bridge read, or null before the first
     * one. A caller that must decide before [read] has run treats null as "not known" and keeps the
     * conservative default.
     */
    internal fun lastRead(): ModuleSettings? = lastReadSettings

    /** The provider read, or null when the provider could not be reached (as opposed to "off"). */
    private fun readProvider(context: Context, orientation: Int): SettingsRow? = try {
        val started = android.os.SystemClock.elapsedRealtime()
        val cursor = context.contentResolver.query(uri, null, null, null, null)
        if (cursor == null) {
            // A provider that answers always returns a row (see DuoSettingsProvider), so a null cursor is
            // "could not be reached", never "the module is off".
            L.w("settings provider returned no cursor - trying the bridge")
            null
        } else {
            cursor.use { c ->
                if (!c.moveToFirst()) {
                    // Answered without a row: also "unreachable", not "off".
                    L.w("settings provider returned no row - trying the bridge")
                    null
                } else {
                    val result = rowFromCursor(c, orientation)
                    if (result.wireSchema <= DuoPrefs.WIRE_SCHEMA) lastReadSettings = result.settings
                    // Logged because this is a synchronous binder call from System UI's boot path: if it
                    // is ever slow, it is slow there, and that deserves a number rather than a guess.
                    val which = if (orientation == Configuration.ORIENTATION_LANDSCAPE) "landscape" else "portrait"
                    L.i("settings read in ${android.os.SystemClock.elapsedRealtime() - started} ms (rev ${result.settings.revision}, $which)")
                    result
                }
            }
        }
    } catch (t: Throwable) {
        L.w("settings unreadable (${t.javaClass.simpleName}: ${t.message}) - trying the bridge")
        null
    }

    /**
     * True when the orientation that is *not* current has the element switched on.
     *
     * Boot in the off orientation would otherwise install nothing, and a later rotation would have no
     * hook to apply the other set. A missing landscape column counts as the portrait value, which is
     * what an older settings app publishes.
     */
    fun otherOrientationEnabled(context: Context): Boolean {
        val landscapeNow = effectiveOrientation(context) == Configuration.ORIENTATION_LANDSCAPE
        val other = if (landscapeNow) Configuration.ORIENTATION_PORTRAIT else Configuration.ORIENTATION_LANDSCAPE
        try {
            val column = if (landscapeNow) DuoPrefs.COL_ENABLED else DuoPrefs.LAND_PREFIX + DuoPrefs.COL_ENABLED
            val read = context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val index = cursor.getColumnIndex(column)
                val resolved = if (index >= 0) index else cursor.getColumnIndexOrThrow(DuoPrefs.COL_ENABLED)
                cursor.getInt(resolved) == 1
            }
            if (read != null) return read
        } catch (t: Throwable) {
            L.w("other orientation unreadable (${t.javaClass.simpleName}: ${t.message})")
        }
        val bridged = if (other == Configuration.ORIENTATION_LANDSCAPE) bridgeLandscape else bridge
        return bridged?.settings?.enabled ?: false
    }

    /**
     * Parses one cursor row into settings **and** wire metadata. Both come from the same cursor, so a
     * caller can never pair one read's settings with another read's schema/install id.
     */
    internal fun rowFromCursor(cursor: Cursor, orientation: Int): SettingsRow = SettingsRow(
        settings = fromCursor(cursor, orientation),
        wireSchema = cursor.optionalInt(DuoPrefs.COL_WIRE_SCHEMA, DuoPrefs.WIRE_SCHEMA),
        installId = cursor.optionalNullableString(DuoPrefs.COL_INSTALL_ID)
    )

    /** Test seam: forget the cached bridge row, flags and the one-shot rejection line. */
    internal fun resetForTest() {
        bridge = null
        bridgeLandscape = null
        providerUnreachable = false
        servedFromBridge = false
        lastReadSettings = null
        lastRequestAt = 0L
        forcedOrientation = Configuration.ORIENTATION_UNDEFINED
        wireSchemaRejectedLogged.set(false)
        // Robolectric builds a fresh context per test, so a receiver registered on the previous one
        // must be re-registered (the real process registers it once and never calls this).
        bridgeRegistered = false
    }

    /**
     * Picks [orientation]'s set out of a provider row. Landscape columns that are absent (an older
     * settings app) fall back to the portrait set, so a missing column cannot blank the bar.
     */
    internal fun fromCursor(cursor: Cursor, orientation: Int): ModuleSettings {
        val portrait = portraitSettings(cursor)
        val chosen = if (orientation == Configuration.ORIENTATION_LANDSCAPE) {
            cursor.landscapeSettings(portrait)
        } else {
            portrait
        }
        return chosen
    }

    private fun portraitSettings(cursor: Cursor): ModuleSettings {
        val legacyMiddle = cursor.optionalBool(
            DuoPrefs.COL_SHOW_DND,
            cursor.getInt(cursor.getColumnIndexOrThrow(DuoPrefs.COL_NETWORK_ONLY)) != 1
        )
        return ModuleSettings(
        enabled = cursor.getInt(cursor.getColumnIndexOrThrow(DuoPrefs.COL_ENABLED)) == 1,
        useRive = cursor.getInt(cursor.getColumnIndexOrThrow(DuoPrefs.COL_USE_RIVE)) == 1,
        showPercent = cursor.getInt(cursor.getColumnIndexOrThrow(DuoPrefs.COL_SHOW_PERCENT)) == 1,
        sizePercent = cursor.getInt(cursor.getColumnIndexOrThrow(DuoPrefs.COL_SIZE_PERCENT)),
        offsetX = cursor.getInt(cursor.getColumnIndexOrThrow(DuoPrefs.COL_OFFSET_X)),
        liveApply = cursor.getInt(cursor.getColumnIndexOrThrow(DuoPrefs.COL_LIVE_APPLY)) == 1,
        systemClockFont = cursor.getInt(cursor.getColumnIndexOrThrow(DuoPrefs.COL_CLOCK_FONT)) == 1,
        revealMs = DuoPrefs.nearestReveal(cursor.getInt(cursor.getColumnIndexOrThrow(DuoPrefs.COL_REVEAL_MS))),
        revision = cursor.getLong(cursor.getColumnIndexOrThrow(DuoPrefs.COL_REVISION)),
        tapAction = cursor.getString(cursor.getColumnIndexOrThrow(DuoPrefs.COL_TAP)) ?: "no_action",
        doubleTapAction = cursor.getString(cursor.getColumnIndexOrThrow(DuoPrefs.COL_DOUBLE_TAP)) ?: "no_action",
        longPressAction = cursor.getString(cursor.getColumnIndexOrThrow(DuoPrefs.COL_LONG_PRESS)) ?: "no_action",
        indicatorsTapAction = cursor.optionalString(
            DuoPrefs.COL_INDICATORS_TAP,
            cursor.getString(cursor.getColumnIndexOrThrow(DuoPrefs.COL_TAP)) ?: "no_action"
        ),
        indicatorsDoubleTapAction = cursor.optionalString(
            DuoPrefs.COL_INDICATORS_DOUBLE_TAP,
            cursor.getString(cursor.getColumnIndexOrThrow(DuoPrefs.COL_DOUBLE_TAP)) ?: "no_action"
        ),
        indicatorsLongPressAction = cursor.optionalString(
            DuoPrefs.COL_INDICATORS_LONG_PRESS,
            cursor.getString(cursor.getColumnIndexOrThrow(DuoPrefs.COL_LONG_PRESS)) ?: "no_action"
        ),
        animationsEnabled = cursor.getInt(cursor.getColumnIndexOrThrow(DuoPrefs.COL_ANIMATIONS)) == 1,
        arrivalEnabled = cursor.getInt(cursor.getColumnIndexOrThrow(DuoPrefs.COL_ARRIVAL)) == 1,
        departureEnabled = cursor.getInt(cursor.getColumnIndexOrThrow(DuoPrefs.COL_DEPARTURE)) == 1,
        chargingEnabled = cursor.getInt(cursor.getColumnIndexOrThrow(DuoPrefs.COL_CHARGING)) == 1,
        // Optional: a settings app that predates the column keeps the bolt (the original behaviour).
        showChargingBolt = cursor.optionalBool(DuoPrefs.COL_SHOW_CHARGING_BOLT, true),
        iconColor = cursor.getString(cursor.getColumnIndexOrThrow(DuoPrefs.COL_ICON_COLOR)) ?: "auto",
        hideOtherIcons = cursor.getInt(cursor.getColumnIndexOrThrow(DuoPrefs.COL_HIDE_OTHER_ICONS)) == 1,
        // Optional so a settings app that predates these columns keeps drawing both surfaces.
        showInQs = cursor.optionalBool(DuoPrefs.COL_SHOW_IN_QS, true),
        showInShade = cursor.optionalBool(DuoPrefs.COL_SHOW_IN_SHADE, true),
        showAirplane = cursor.optionalBool(
            DuoPrefs.COL_SHOW_AIRPLANE,
            cursor.getInt(cursor.getColumnIndexOrThrow(DuoPrefs.COL_NETWORK_ONLY)) != 1
        ),
        dndMode = DuoPrefs.normalizeDndMode(
            cursor.optionalString(
                DuoPrefs.COL_DND_MODE,
                if (legacyMiddle) DuoPrefs.DND_MIDDLE else DuoPrefs.DND_OFF
            )
        ),
        simChoice = cursor.getString(cursor.getColumnIndexOrThrow(DuoPrefs.COL_SIM_CHOICE)) ?: "auto",
        percentHeight = cursor.getInt(cursor.getColumnIndexOrThrow(DuoPrefs.COL_PERCENT_HEIGHT))
            .coerceIn(DuoPrefs.MIN_PERCENT_HEIGHT, DuoPrefs.MAX_PERCENT_HEIGHT),
        splitIndicators = cursor.optionalInt(DuoPrefs.COL_SPLIT_INDICATORS) == 1,
        indicatorsOffsetX = cursor.optionalInt(DuoPrefs.COL_INDICATORS_OFFSET_X).coerceIn(
            -DuoPrefs.MAX_INDICATORS_OFFSET,
            DuoPrefs.MAX_INDICATORS_OFFSET
        ),
        // Missing means the ring stays in the strip, so an older settings app cannot pin it by accident.
        lockRing = cursor.optionalBool(DuoPrefs.COL_LOCK_RING, false),
        // Optional so a settings app that predates this column cannot blank the bar:
        // a missing column is the original cellular dots.
        wifiDots = cursor.optionalInt(DuoPrefs.COL_WIFI_DOTS) == 1,
        // Missing means the full slot, so an older settings app does not suddenly pull the other icons
        // against the screen edge.
        edgePadding = cursor.optionalInt(DuoPrefs.COL_EDGE_PADDING, DuoPrefs.DEFAULT_EDGE_PADDING)
            .coerceIn(DuoPrefs.MIN_EDGE_PADDING, DuoPrefs.MAX_EDGE_PADDING),
        // Missing falls back to the legacy use_rive switch: Rive when it was on, Canvas otherwise.
        engineMode = DuoPrefs.normalizeEngine(
            cursor.optionalString(
                DuoPrefs.COL_ENGINE_MODE,
                if (cursor.getInt(cursor.getColumnIndexOrThrow(DuoPrefs.COL_USE_RIVE)) == 1) DuoPrefs.ENGINE_AUTO
                else DuoPrefs.ENGINE_CANVAS
            )
        ),
        middleSlot = DuoPrefs.normalizeMiddleSlot(cursor.optionalString(DuoPrefs.COL_MIDDLE_SLOT, DuoPrefs.MIDDLE_SLOT_AUTO)),
        // Optional so an older settings app keeps both glyphs.
        showWifiGlyph = cursor.optionalBool(DuoPrefs.COL_SHOW_WIFI_GLYPH, true),
        showCellDots = cursor.optionalBool(DuoPrefs.COL_SHOW_CELL_DOTS, true),
        eventMask = cursor.optionalInt(DuoPrefs.COL_EVENT_MASK, DuoPrefs.EVENT_ALL) and DuoPrefs.EVENT_ALL,
        // Optional: a settings app that predates the column keeps the download display on.
        downloadProgressEnabled = cursor.optionalBool(DuoPrefs.COL_DOWNLOAD_PROGRESS, true),
        // Optional: missing means the original fixed seat.
        burnInEnabled = cursor.optionalBool(DuoPrefs.COL_BURN_IN, false),
        // Optional: an older settings app has no per-icon list, which means hide nothing.
        hiddenStockIcons = cursor.optionalString(DuoPrefs.COL_HIDDEN_STOCK_ICONS, ""),
        // Optional: missing or unknown keeps the classic drawing, which is what existing installs draw.
        designStyle = DuoPrefs.normalizeDesignStyle(
            cursor.optionalString(DuoPrefs.COL_DESIGN_STYLE, DuoPrefs.DESIGN_OLD)
        ),
        // Optional: an older settings app has no iOS mode, which is off (rule 6).
        iosMode = cursor.optionalBool(DuoPrefs.COL_IOS_MODE, false),
        // Optional: a missing per-icon column keeps today's pixels (0 offset, 100 % scale).
        iosBatteryOffset = cursor.optionalInt(DuoPrefs.COL_IOS_BATTERY_OFFSET)
            .coerceIn(DuoPrefs.MIN_ICON_OFFSET, DuoPrefs.MAX_ICON_OFFSET),
        iosBatteryScale = cursor.optionalInt(
            DuoPrefs.COL_IOS_BATTERY_SCALE,
            DuoPrefs.DEFAULT_ICON_SCALE
        ).coerceIn(DuoPrefs.MIN_ICON_SCALE, DuoPrefs.MAX_ICON_SCALE),
        iosWifiOffset = cursor.optionalInt(DuoPrefs.COL_IOS_WIFI_OFFSET)
            .coerceIn(DuoPrefs.MIN_ICON_OFFSET, DuoPrefs.MAX_ICON_OFFSET),
        iosWifiScale = cursor.optionalInt(
            DuoPrefs.COL_IOS_WIFI_SCALE,
            DuoPrefs.DEFAULT_ICON_SCALE
        ).coerceIn(DuoPrefs.MIN_ICON_SCALE, DuoPrefs.MAX_ICON_SCALE),
        iosCellOffset = cursor.optionalInt(DuoPrefs.COL_IOS_CELL_OFFSET)
            .coerceIn(DuoPrefs.MIN_ICON_OFFSET, DuoPrefs.MAX_ICON_OFFSET),
        iosCellScale = cursor.optionalInt(
            DuoPrefs.COL_IOS_CELL_SCALE,
            DuoPrefs.DEFAULT_ICON_SCALE
        ).coerceIn(DuoPrefs.MIN_ICON_SCALE, DuoPrefs.MAX_ICON_SCALE),
        simDisplay = DuoPrefs.normalizeSimDisplay(
            cursor.optionalString(DuoPrefs.COL_SIM_DISPLAY, DuoPrefs.SIM_DISPLAY_AUTO)
        ),
        // Optional: an older settings app has no percentage-inside column, which keeps today's battery.
        iosPercentInside = cursor.optionalBool(DuoPrefs.COL_IOS_PERCENT_INSIDE, false),
        // Optional: an older settings app has no hide-extras column, which keeps the current iOS drawing.
        hideExtras = cursor.optionalBool(DuoPrefs.COL_HIDE_EXTRAS, true),
        // Optional: an older settings app publishes no v3 columns, which keeps the simple defaults.
        iosV3Mode = DuoPrefs.normalizeIosV3Mode(
            cursor.optionalString(DuoPrefs.COL_IOS_V3_MODE, DuoPrefs.IOS_V3_SIMPLE)
        ),
        iosV3HomeX = cursor.optionalInt(DuoPrefs.COL_IOS_V3_HOME_X)
            .coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
        iosV3HomeY = cursor.optionalInt(DuoPrefs.COL_IOS_V3_HOME_Y)
            .coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
        iosV3HomeScale = cursor.optionalInt(
            DuoPrefs.COL_IOS_V3_HOME_SCALE,
            DuoPrefs.DEFAULT_IOS_V3_SCALE
        ).coerceIn(DuoPrefs.MIN_IOS_V3_SCALE, DuoPrefs.MAX_IOS_V3_SCALE),
        iosV3KeyguardX = cursor.optionalInt(DuoPrefs.COL_IOS_V3_KEYGUARD_X)
            .coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
        iosV3KeyguardY = cursor.optionalInt(DuoPrefs.COL_IOS_V3_KEYGUARD_Y)
            .coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
        iosV3KeyguardScale = cursor.optionalInt(
            DuoPrefs.COL_IOS_V3_KEYGUARD_SCALE,
            DuoPrefs.DEFAULT_IOS_V3_SCALE
        ).coerceIn(DuoPrefs.MIN_IOS_V3_SCALE, DuoPrefs.MAX_IOS_V3_SCALE),
        iosV3ShadeX = cursor.optionalInt(DuoPrefs.COL_IOS_V3_SHADE_X)
            .coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
        iosV3ShadeY = cursor.optionalInt(DuoPrefs.COL_IOS_V3_SHADE_Y)
            .coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
        iosV3ShadeScale = cursor.optionalInt(
            DuoPrefs.COL_IOS_V3_SHADE_SCALE,
            DuoPrefs.DEFAULT_IOS_V3_SCALE
        ).coerceIn(DuoPrefs.MIN_IOS_V3_SCALE, DuoPrefs.MAX_IOS_V3_SCALE),
        iosV3QsX = cursor.optionalInt(DuoPrefs.COL_IOS_V3_QS_X)
            .coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
        iosV3QsY = cursor.optionalInt(DuoPrefs.COL_IOS_V3_QS_Y)
            .coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
        iosV3QsScale = cursor.optionalInt(
            DuoPrefs.COL_IOS_V3_QS_SCALE,
            DuoPrefs.DEFAULT_IOS_V3_SCALE
        ).coerceIn(DuoPrefs.MIN_IOS_V3_SCALE, DuoPrefs.MAX_IOS_V3_SCALE),
        iosV3CellX = cursor.optionalInt(DuoPrefs.COL_IOS_V3_CELL_X)
            .coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
        iosV3CellY = cursor.optionalInt(DuoPrefs.COL_IOS_V3_CELL_Y)
            .coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
        iosV3CellScale = cursor.optionalInt(
            DuoPrefs.COL_IOS_V3_CELL_SCALE,
            DuoPrefs.DEFAULT_IOS_V3_SCALE
        ).coerceIn(DuoPrefs.MIN_IOS_V3_SCALE, DuoPrefs.MAX_IOS_V3_SCALE),
        iosV3WifiX = cursor.optionalInt(DuoPrefs.COL_IOS_V3_WIFI_X)
            .coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
        iosV3WifiY = cursor.optionalInt(DuoPrefs.COL_IOS_V3_WIFI_Y)
            .coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
        iosV3WifiScale = cursor.optionalInt(
            DuoPrefs.COL_IOS_V3_WIFI_SCALE,
            DuoPrefs.DEFAULT_IOS_V3_SCALE
        ).coerceIn(DuoPrefs.MIN_IOS_V3_SCALE, DuoPrefs.MAX_IOS_V3_SCALE),
        iosV3BatteryX = cursor.optionalInt(DuoPrefs.COL_IOS_V3_BATTERY_X)
            .coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
        iosV3BatteryY = cursor.optionalInt(DuoPrefs.COL_IOS_V3_BATTERY_Y)
            .coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
        iosV3BatteryScale = cursor.optionalInt(
            DuoPrefs.COL_IOS_V3_BATTERY_SCALE,
            DuoPrefs.DEFAULT_IOS_V3_SCALE
        ).coerceIn(DuoPrefs.MIN_IOS_V3_SCALE, DuoPrefs.MAX_IOS_V3_SCALE),
        // R29: optional, so an app that predates the beta opt-in keeps v2 (off).
        iosV3Beta = cursor.optionalBool(DuoPrefs.COL_IOS_V3_BETA, false),
        // R31: optional, so an app that predates the pull trace keeps it off.
        v3PullTrace = cursor.optionalBool(DuoPrefs.COL_V3_PULL_TRACE, false)
        )
    }

    /** Landscape fields, each falling back to the portrait value when that column is not in the row. */
    private fun Cursor.landscapeSettings(portrait: ModuleSettings): ModuleSettings {
        if (getColumnIndex(DuoPrefs.LAND_PREFIX + DuoPrefs.COL_ENABLED) < 0) return portrait
        fun col(base: String) = DuoPrefs.LAND_PREFIX + base
        fun int(base: String, default: Int): Int {
            val index = getColumnIndex(col(base))
            return if (index < 0 || isNull(index)) default else getInt(index)
        }
        fun bool(base: String, default: Boolean): Boolean {
            val index = getColumnIndex(col(base))
            return if (index < 0 || isNull(index)) default else getInt(index) == 1
        }
        fun str(base: String, default: String): String {
            val index = getColumnIndex(col(base))
            return if (index < 0 || isNull(index)) default else getString(index) ?: default
        }
        // The mode column is newer than the on/off switch. A landscape row that only has the
        // switch keeps that choice; one that has neither keeps the portrait mode.
        fun landscapeDndMode(portrait: ModuleSettings): String {
            val mode = getColumnIndex(col(DuoPrefs.COL_DND_MODE))
            if (mode >= 0) return DuoPrefs.normalizeDndMode(getString(mode) ?: portrait.dndMode)
            if (getColumnIndex(col(DuoPrefs.COL_SHOW_DND)) >= 0) {
                return if (bool(DuoPrefs.COL_SHOW_DND, portrait.showDnd)) DuoPrefs.DND_MIDDLE else DuoPrefs.DND_OFF
            }
            return portrait.dndMode
        }
        return portrait.copy(
            enabled = bool(DuoPrefs.COL_ENABLED, portrait.enabled),
            useRive = bool(DuoPrefs.COL_USE_RIVE, portrait.useRive),
            showPercent = bool(DuoPrefs.COL_SHOW_PERCENT, portrait.showPercent),
            sizePercent = int(DuoPrefs.COL_SIZE_PERCENT, portrait.sizePercent),
            offsetX = int(DuoPrefs.COL_OFFSET_X, portrait.offsetX),
            liveApply = bool(DuoPrefs.COL_LIVE_APPLY, portrait.liveApply),
            systemClockFont = bool(DuoPrefs.COL_CLOCK_FONT, portrait.systemClockFont),
            revealMs = DuoPrefs.nearestReveal(int(DuoPrefs.COL_REVEAL_MS, portrait.revealMs)),
            tapAction = str(DuoPrefs.COL_TAP, portrait.tapAction),
            doubleTapAction = str(DuoPrefs.COL_DOUBLE_TAP, portrait.doubleTapAction),
            longPressAction = str(DuoPrefs.COL_LONG_PRESS, portrait.longPressAction),
            indicatorsTapAction = str(DuoPrefs.COL_INDICATORS_TAP, portrait.indicatorsTapAction),
            indicatorsDoubleTapAction = str(
                DuoPrefs.COL_INDICATORS_DOUBLE_TAP,
                portrait.indicatorsDoubleTapAction
            ),
            indicatorsLongPressAction = str(
                DuoPrefs.COL_INDICATORS_LONG_PRESS,
                portrait.indicatorsLongPressAction
            ),
            animationsEnabled = bool(DuoPrefs.COL_ANIMATIONS, portrait.animationsEnabled),
            arrivalEnabled = bool(DuoPrefs.COL_ARRIVAL, portrait.arrivalEnabled),
            departureEnabled = bool(DuoPrefs.COL_DEPARTURE, portrait.departureEnabled),
            chargingEnabled = bool(DuoPrefs.COL_CHARGING, portrait.chargingEnabled),
            showChargingBolt = bool(DuoPrefs.COL_SHOW_CHARGING_BOLT, portrait.showChargingBolt),
            iconColor = str(DuoPrefs.COL_ICON_COLOR, portrait.iconColor),
            hideOtherIcons = bool(DuoPrefs.COL_HIDE_OTHER_ICONS, portrait.hideOtherIcons),
            showInQs = bool(DuoPrefs.COL_SHOW_IN_QS, portrait.showInQs),
            showInShade = bool(DuoPrefs.COL_SHOW_IN_SHADE, portrait.showInShade),
            showAirplane = bool(DuoPrefs.COL_SHOW_AIRPLANE, portrait.showAirplane),
            dndMode = landscapeDndMode(portrait),
            simChoice = str(DuoPrefs.COL_SIM_CHOICE, portrait.simChoice),
            percentHeight = int(DuoPrefs.COL_PERCENT_HEIGHT, portrait.percentHeight)
                .coerceIn(DuoPrefs.MIN_PERCENT_HEIGHT, DuoPrefs.MAX_PERCENT_HEIGHT),
            splitIndicators = bool(DuoPrefs.COL_SPLIT_INDICATORS, portrait.splitIndicators),
            indicatorsOffsetX = int(
                DuoPrefs.COL_INDICATORS_OFFSET_X,
                portrait.indicatorsOffsetX
            ).coerceIn(-DuoPrefs.MAX_INDICATORS_OFFSET, DuoPrefs.MAX_INDICATORS_OFFSET),
            lockRing = bool(DuoPrefs.COL_LOCK_RING, portrait.lockRing),
            wifiDots = bool(DuoPrefs.COL_WIFI_DOTS, portrait.wifiDots),
            edgePadding = int(DuoPrefs.COL_EDGE_PADDING, portrait.edgePadding)
                .coerceIn(DuoPrefs.MIN_EDGE_PADDING, DuoPrefs.MAX_EDGE_PADDING),
            engineMode = DuoPrefs.normalizeEngine(str(DuoPrefs.COL_ENGINE_MODE, portrait.engineMode)),
            middleSlot = DuoPrefs.normalizeMiddleSlot(str(DuoPrefs.COL_MIDDLE_SLOT, portrait.middleSlot)),
            showWifiGlyph = bool(DuoPrefs.COL_SHOW_WIFI_GLYPH, portrait.showWifiGlyph),
            showCellDots = bool(DuoPrefs.COL_SHOW_CELL_DOTS, portrait.showCellDots),
            eventMask = int(DuoPrefs.COL_EVENT_MASK, portrait.eventMask) and DuoPrefs.EVENT_ALL,
            downloadProgressEnabled = bool(
                DuoPrefs.COL_DOWNLOAD_PROGRESS,
                portrait.downloadProgressEnabled
            ),
            burnInEnabled = bool(DuoPrefs.COL_BURN_IN, portrait.burnInEnabled),
            hiddenStockIcons = str(DuoPrefs.COL_HIDDEN_STOCK_ICONS, portrait.hiddenStockIcons),
            designStyle = DuoPrefs.normalizeDesignStyle(
                str(DuoPrefs.COL_DESIGN_STYLE, portrait.designStyle)
            ),
            // Missing landscape columns fall back to the portrait values, as they always have.
            iosMode = bool(DuoPrefs.COL_IOS_MODE, portrait.iosMode),
            iosBatteryOffset = int(DuoPrefs.COL_IOS_BATTERY_OFFSET, portrait.iosBatteryOffset)
                .coerceIn(DuoPrefs.MIN_ICON_OFFSET, DuoPrefs.MAX_ICON_OFFSET),
            iosBatteryScale = int(DuoPrefs.COL_IOS_BATTERY_SCALE, portrait.iosBatteryScale)
                .coerceIn(DuoPrefs.MIN_ICON_SCALE, DuoPrefs.MAX_ICON_SCALE),
            iosWifiOffset = int(DuoPrefs.COL_IOS_WIFI_OFFSET, portrait.iosWifiOffset)
                .coerceIn(DuoPrefs.MIN_ICON_OFFSET, DuoPrefs.MAX_ICON_OFFSET),
            iosWifiScale = int(DuoPrefs.COL_IOS_WIFI_SCALE, portrait.iosWifiScale)
                .coerceIn(DuoPrefs.MIN_ICON_SCALE, DuoPrefs.MAX_ICON_SCALE),
            iosCellOffset = int(DuoPrefs.COL_IOS_CELL_OFFSET, portrait.iosCellOffset)
                .coerceIn(DuoPrefs.MIN_ICON_OFFSET, DuoPrefs.MAX_ICON_OFFSET),
            iosCellScale = int(DuoPrefs.COL_IOS_CELL_SCALE, portrait.iosCellScale)
                .coerceIn(DuoPrefs.MIN_ICON_SCALE, DuoPrefs.MAX_ICON_SCALE),
            simDisplay = DuoPrefs.normalizeSimDisplay(
                str(DuoPrefs.COL_SIM_DISPLAY, portrait.simDisplay)
            ),
            iosPercentInside = bool(DuoPrefs.COL_IOS_PERCENT_INSIDE, portrait.iosPercentInside),
            hideExtras = bool(DuoPrefs.COL_HIDE_EXTRAS, portrait.hideExtras),
            // v3 columns added after the landscape set existed: a missing land_ column keeps portrait.
            iosV3Mode = DuoPrefs.normalizeIosV3Mode(
                str(DuoPrefs.COL_IOS_V3_MODE, portrait.iosV3Mode)
            ),
            iosV3HomeX = int(DuoPrefs.COL_IOS_V3_HOME_X, portrait.iosV3HomeX)
                .coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
            iosV3HomeY = int(DuoPrefs.COL_IOS_V3_HOME_Y, portrait.iosV3HomeY)
                .coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
            iosV3HomeScale = int(DuoPrefs.COL_IOS_V3_HOME_SCALE, portrait.iosV3HomeScale)
                .coerceIn(DuoPrefs.MIN_IOS_V3_SCALE, DuoPrefs.MAX_IOS_V3_SCALE),
            iosV3KeyguardX = int(DuoPrefs.COL_IOS_V3_KEYGUARD_X, portrait.iosV3KeyguardX)
                .coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
            iosV3KeyguardY = int(DuoPrefs.COL_IOS_V3_KEYGUARD_Y, portrait.iosV3KeyguardY)
                .coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
            iosV3KeyguardScale = int(DuoPrefs.COL_IOS_V3_KEYGUARD_SCALE, portrait.iosV3KeyguardScale)
                .coerceIn(DuoPrefs.MIN_IOS_V3_SCALE, DuoPrefs.MAX_IOS_V3_SCALE),
            iosV3ShadeX = int(DuoPrefs.COL_IOS_V3_SHADE_X, portrait.iosV3ShadeX)
                .coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
            iosV3ShadeY = int(DuoPrefs.COL_IOS_V3_SHADE_Y, portrait.iosV3ShadeY)
                .coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
            iosV3ShadeScale = int(DuoPrefs.COL_IOS_V3_SHADE_SCALE, portrait.iosV3ShadeScale)
                .coerceIn(DuoPrefs.MIN_IOS_V3_SCALE, DuoPrefs.MAX_IOS_V3_SCALE),
            iosV3QsX = int(DuoPrefs.COL_IOS_V3_QS_X, portrait.iosV3QsX)
                .coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
            iosV3QsY = int(DuoPrefs.COL_IOS_V3_QS_Y, portrait.iosV3QsY)
                .coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
            iosV3QsScale = int(DuoPrefs.COL_IOS_V3_QS_SCALE, portrait.iosV3QsScale)
                .coerceIn(DuoPrefs.MIN_IOS_V3_SCALE, DuoPrefs.MAX_IOS_V3_SCALE),
            iosV3CellX = int(DuoPrefs.COL_IOS_V3_CELL_X, portrait.iosV3CellX)
                .coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
            iosV3CellY = int(DuoPrefs.COL_IOS_V3_CELL_Y, portrait.iosV3CellY)
                .coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
            iosV3CellScale = int(DuoPrefs.COL_IOS_V3_CELL_SCALE, portrait.iosV3CellScale)
                .coerceIn(DuoPrefs.MIN_IOS_V3_SCALE, DuoPrefs.MAX_IOS_V3_SCALE),
            iosV3WifiX = int(DuoPrefs.COL_IOS_V3_WIFI_X, portrait.iosV3WifiX)
                .coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
            iosV3WifiY = int(DuoPrefs.COL_IOS_V3_WIFI_Y, portrait.iosV3WifiY)
                .coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
            iosV3WifiScale = int(DuoPrefs.COL_IOS_V3_WIFI_SCALE, portrait.iosV3WifiScale)
                .coerceIn(DuoPrefs.MIN_IOS_V3_SCALE, DuoPrefs.MAX_IOS_V3_SCALE),
            iosV3BatteryX = int(DuoPrefs.COL_IOS_V3_BATTERY_X, portrait.iosV3BatteryX)
                .coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
            iosV3BatteryY = int(DuoPrefs.COL_IOS_V3_BATTERY_Y, portrait.iosV3BatteryY)
                .coerceIn(DuoPrefs.MIN_IOS_V3_OFFSET_DP, DuoPrefs.MAX_IOS_V3_OFFSET_DP),
            iosV3BatteryScale = int(DuoPrefs.COL_IOS_V3_BATTERY_SCALE, portrait.iosV3BatteryScale)
                .coerceIn(DuoPrefs.MIN_IOS_V3_SCALE, DuoPrefs.MAX_IOS_V3_SCALE),
            iosV3Beta = bool(DuoPrefs.COL_IOS_V3_BETA, portrait.iosV3Beta),
            v3PullTrace = bool(DuoPrefs.COL_V3_PULL_TRACE, portrait.v3PullTrace)
        )
    }

    /**
     * Tells the app what the module actually did, for the diagnostics screen. The provider is tried
     * first; only when it fails (the One UI 8 case) does the broadcast bridge carry the report. Never
     * throws.
     */
    fun report(context: Context, status: String) {
        if (refuseSideProcessWrite()) return
        if (!reportViaProvider(context, "status", "status", status)) {
            broadcastToApp(context, SettingsBridge.ACTION_STATUS_PUSH, SettingsBridge.EXTRA_STATUS, status)
        }
    }

    /**
     * Sends the debug diagnostic dump to the app so its "Save status to a file" button can ship it.
     * Separate from [report] because the dump is large and debug-only: the compact status line is the
     * release path. Never throws.
     */
    fun reportDump(context: Context, dump: String) {
        if (refuseSideProcessWrite()) return
        if (!reportViaProvider(context, "dump", "dump", dump)) {
            broadcastToApp(context, SettingsBridge.ACTION_DUMP_PUSH, SettingsBridge.EXTRA_DUMP, dump)
        }
    }

    /**
     * Tells the app the module had to fall back — Rive could not draw, so the simple Canvas element is
     * being used — so the app can ask the user to send the log. An empty [reason] clears the alert (sent
     * at each module load). Never throws.
     */
    fun reportFallback(context: Context, reason: String) {
        if (refuseSideProcessWrite()) return
        if (!reportViaProvider(context, "fallback", "fallback", reason)) {
            broadcastToApp(context, SettingsBridge.ACTION_FALLBACK_PUSH, SettingsBridge.EXTRA_FALLBACK, reason)
        }
    }

    /**
     * Publishes the live stock-icon inventory to the app (A4). The provider is tried first, exactly like
     * [report]; only when it fails (the One UI 8 case) does the broadcast bridge carry the list. Never
     * throws, because this runs inside System UI on attach and on every hiding pass.
     */
    fun reportStockIcons(context: Context, json: String) {
        if (!reportViaProvider(context, "stock_icons", "stock_icons", json)) {
            broadcastToApp(
                context,
                SettingsBridge.ACTION_STOCK_ICONS_PUSH,
                SettingsBridge.EXTRA_STOCK_ICONS,
                json
            )
        }
    }

    /** True when the provider accepted the report; false means the bridge should carry it instead. */
    private fun reportViaProvider(context: Context, method: String, key: String, value: String): Boolean =
        try {
            val extras = Bundle().apply { putString(key, value) }
            context.contentResolver.call(uri, method, null, extras) != null
        } catch (t: Throwable) {
            L.w("$method report failed: ${t.javaClass.simpleName}: ${t.message}")
            false
        }

    /** The provider-independent report path: a broadcast the app's receiver stores. Never throws. */
    private fun broadcastToApp(context: Context, action: String, key: String, value: String) {
        try {
            context.sendBroadcast(
                Intent(action).setPackage(BuildConfig.APPLICATION_ID).putExtra(key, value)
            )
        } catch (t: Throwable) {
            L.w("bridge report: ${t.javaClass.simpleName}: ${t.message}")
        }
    }
}
