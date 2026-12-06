package io.github.kvmy666.duostatusbar.settings

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.kvmy666.duostatusbar.L

/**
 * The settings channel that does not depend on the ContentProvider being visible.
 *
 * On most ROMs the module reads settings from the app's provider, which works. On One UI 8 the provider
 * is invisible to System UI (`Unknown authority …`), so the module read nothing and stayed off. This
 * bridge carries the **same values** the provider would return as a broadcast between the two processes,
 * in the bridge layout: the legacy prefix first, then the R2 tail (see [DuoPrefs.BRIDGE_COLUMNS]).
 *
 *  - app → System UI: a settings "push" (on every write, on app start, and on request),
 *  - System UI → app: a status/dump/fallback "push", so the app still shows real diagnostics.
 *
 * The module registers its receiver with [PERMISSION], a signature permission this app defines and
 * holds, so only this app can push settings; other apps cannot drive the status bar.
 */
internal object SettingsBridge {

    const val ACTION_SETTINGS_PUSH = "io.github.kvmy666.duostatusbar.action.SETTINGS_PUSH"
    const val ACTION_SETTINGS_REQUEST = "io.github.kvmy666.duostatusbar.action.SETTINGS_REQUEST"
    const val ACTION_STATUS_PUSH = "io.github.kvmy666.duostatusbar.action.STATUS_PUSH"
    const val ACTION_DUMP_PUSH = "io.github.kvmy666.duostatusbar.action.DUMP_PUSH"
    const val ACTION_FALLBACK_PUSH = "io.github.kvmy666.duostatusbar.action.FALLBACK_PUSH"
    const val ACTION_STOCK_ICONS_PUSH = "io.github.kvmy666.duostatusbar.action.STOCK_ICONS_PUSH"

    /** The bridge row, serialized as `ArrayList<Any>` (ints, longs, strings), in [DuoPrefs.BRIDGE_COLUMNS]. */
    const val EXTRA_VALUES = "values"

    /**
     * Advisory handshake extras for the same push (R26 review R10/A5). Schema 2 keeps the fixed anchors:
     * the row carries [DuoPrefs.COL_WIRE_SCHEMA] at [DuoPrefs.BRIDGE_COLUMNS] 107 and
     * [DuoPrefs.COL_INSTALL_ID] at 108, *before* the appended v3 pairs (109..156). These extras let a
     * newer module read the schema and install id without parsing the row. Older modules ignore both
     * extras and truncate the row at their own count; a schema-1 reader sees the schema at 107.
     */
    const val EXTRA_WIRE_SCHEMA = "wire_schema"
    const val EXTRA_INSTALL_ID = "install_id"

    const val EXTRA_STATUS = "status"
    const val EXTRA_DUMP = "dump"
    const val EXTRA_FALLBACK = "fallback"

    /** The live stock-icon list as the compact JSON from [StockIconInventory]. */
    const val EXTRA_STOCK_ICONS = "stock_icons"

    const val PERMISSION = "io.github.kvmy666.duostatusbar.permission.SETTINGS"
    const val SYSTEMUI = "com.android.systemui"

    /**
     * Publishes one full settings row to System UI, in the bridge layout: the pre-v3 anchors (indices
     * 0..106), the fixed wire metadata (107/108), then the appended v3 portrait+landscape pairs (109..156).
     * Never throws. A schema-1 module truncates at its own count and sees the schema at 107, so it rejects
     * rather than misreading; [EXTRA_WIRE_SCHEMA]/[EXTRA_INSTALL_ID] are advisory hints for a newer module.
     */
    fun push(context: Context) {
        try {
            val portrait = DuoPrefs.read(context, DuoOrientation.PORTRAIT)
            val landscape = DuoPrefs.read(context, DuoOrientation.LANDSCAPE)
            val revision = DuoPrefs.revision(context)
            val installId = DuoPrefs.installId(context)
            val row = DuoSettingsProvider.bridgeRowFor(
                portrait,
                revision,
                landscape,
                wireSchema = DuoPrefs.WIRE_SCHEMA,
                installId = installId
            )
            context.sendBroadcast(
                Intent(ACTION_SETTINGS_PUSH).setPackage(SYSTEMUI)
                    .putExtra(EXTRA_VALUES, ArrayList<Any>(row.toList()))
                    .putExtra(EXTRA_WIRE_SCHEMA, DuoPrefs.WIRE_SCHEMA)
                    .putExtra(EXTRA_INSTALL_ID, installId)
            )
            L.i("settings bridge: pushed rev $revision")
        } catch (t: Throwable) {
            L.w("settings bridge push: ${t.javaClass.simpleName}: ${t.message}")
        }
    }
}

/**
 * Push the settings once after a reboot or an app update, so the module has them without waiting for
 * the app to open, and reconcile the automatic-report schedule for the new build.
 */
class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED ||
            intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            val app = context.applicationContext
            SettingsBridge.push(app)
            // R37: name the wake-up in the queued report. A package replace is not an app open.
            val cause = when (intent.action) {
                Intent.ACTION_BOOT_COMPLETED -> "boot"
                Intent.ACTION_MY_PACKAGE_REPLACED -> "package-replace"
                else -> "app-open"
            }
            AutoReportManager.apply(app, cause)
        }
    }
}

/** System UI asks for the settings (it has no row yet); the app answers with a push. */
class SettingsRequestReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == SettingsBridge.ACTION_SETTINGS_REQUEST) {
            SettingsBridge.push(context.applicationContext)
        }
    }
}

/** System UI reports its status/dump/fallback; the app stores them for the About screen. */
class StatusBridgeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        try {
            when (intent.action) {
                SettingsBridge.ACTION_STATUS_PUSH ->
                    intent.getStringExtra(SettingsBridge.EXTRA_STATUS)
                        ?.let { DuoPrefs.writeStatus(app, it) }
                SettingsBridge.ACTION_DUMP_PUSH ->
                    intent.getStringExtra(SettingsBridge.EXTRA_DUMP)
                        ?.let { DuoPrefs.writeDump(app, it) }
                SettingsBridge.ACTION_FALLBACK_PUSH ->
                    intent.getStringExtra(SettingsBridge.EXTRA_FALLBACK)
                        ?.let { DuoPrefs.writeFallback(app, it) }
                SettingsBridge.ACTION_STOCK_ICONS_PUSH ->
                    intent.getStringExtra(SettingsBridge.EXTRA_STOCK_ICONS)
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { DuoPrefs.writeStockIcons(app, it) }
            }
        } catch (t: Throwable) {
            L.w("status bridge: ${t.javaClass.simpleName}: ${t.message}")
        }
    }
}
