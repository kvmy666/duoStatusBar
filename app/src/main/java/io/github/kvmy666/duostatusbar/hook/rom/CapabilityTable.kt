package io.github.kvmy666.duostatusbar.hook.rom

/**
 * R20 M0: the shipped capability table.
 *
 * The rows are transcribed from `.pm/out-r20/matrix.md` and `design.md` b.2/b.3/b.4; they are data,
 * not a guess. `oxygenos` is the only measured family and is built once. Every other family is
 * unmeasured: its pieces may be vendor-static or partial, but no row may claim a measured tier or a
 * measured status. `forFamily(unknown)` intentionally returns the AOSP row so an unrecognised build
 * still resolves to the generic capabilities.
 */
internal object CapabilityTable {

    // Evidence-key prefixes: every runtime evidence string names its report path, not just a line.
    private const val E29 = ".pm/evidence/u1129/duo-report-20261127-201948/diagnostics-dump.txt"
    private const val R44 = ".pm/evidence/u1129/duo-report-20261129-135502/diagnostics-dump.txt"
    private const val R02 = ".pm/evidence/u1127/duo-report-20261127-010210/diagnostics-dump.txt"
    private const val R06 = ".pm/evidence/u1127/duo-report-20261127-043651/diagnostics-dump.txt"
    private const val R25 = ".pm/evidence/u1129/duo-report-20261128-000830/diagnostics-dump.txt"
    private const val R35 = ".pm/evidence/u1129/duo-report-20261128-184522/diagnostics-dump.txt"
    private const val R21 = ".pm/evidence/u1127/new-duo-report-20261127-175643/diagnostics-dump.txt"
    private const val R37 = ".pm/evidence/u1129/duo-report-20261128-222111/diagnostics-dump.txt"
    private const val R12 = ".pm/evidence/u1127/duo-report-20261127-132747/diagnostics-dump.txt"

    // u1130 field reports (2026-11-29/30), transcribed line-for-line; see each row's quote.
    private const val A182617 = ".pm/evidence/u1130/duo-report-20261130-182617/diagnostics-dump.txt"
    private const val A194635 = ".pm/evidence/u1130/duo-report-20261129-194635/diagnostics-dump.txt"
    private const val A082846 = ".pm/evidence/u1130/duo-report-20261130-082846/diagnostics-dump.txt"
    private const val A102916 = ".pm/evidence/u1130/duo-report-20261130-102916/diagnostics-dump.txt"
    private const val A174406 = ".pm/evidence/u1130/duo-report-20261130-174406/diagnostics-dump.txt"
    private const val A103421 = ".pm/evidence/u1130/duo-report-20261130-103421/diagnostics-dump.txt"
    private const val A093242 = ".pm/evidence/u1130/duo-report-20261130-093242/diagnostics-dump.txt"
    private const val A105014 = ".pm/evidence/u1130/duo-report-20261130-105014/diagnostics-dump.txt"
    private const val A090914 = ".pm/evidence/u1130/duo-report-20261130-090914/diagnostics-dump.txt"
    private const val A104835 = ".pm/evidence/u1130/duo-report-20261130-104835/diagnostics-dump.txt"

    private const val OOS = "oxygenos"
    private const val COLOROS = "coloros"
    private const val SAMSUNG = "samsung"
    private const val HYPEROS = "hyperos"
    private const val VIVO = "vivo"
    private const val HONOR = "honor"
    private const val MOTOROLA = "motorola"
    private const val NOTHING = "nothing"
    private const val AOSP = "aosp"
    private const val LINEAGE = "lineage"

    /** All families in report order; `lineage` is the generic tenth row beyond the nine canonical ids. */
    private val FAMILY_ORDER = listOf(
        OOS, COLOROS, SAMSUNG, HYPEROS, VIVO, HONOR, MOTOROLA, NOTHING, AOSP, LINEAGE
    )

    private val oxygenos: RomCapability = family(
        id = OOS,
        aliases = listOf("oxygenos", "oneplus", "oxygen"),
        measured = true,
        marker = "class:StatBatteryMeterView",
        ios = listOf(
            piece(
                "engine", CapabilityStatus.MEASURED, CapabilityOwner.RESOURCE, CapabilityTier.MEASURED,
                "$E29:2079 \"specs=113 resolved=111\"", gate = true,
                classes = listOf(
                    "StatBatteryMeterView", "StatClock", "EndSideContentLayout",
                    "OplusQSSimpleHeader", "OplusSplitShadeHeaderControllerExImpl",
                    "KeyguardEndSideContentLayout"
                ),
                ids = listOf("oplus_qs_tile_icon_bg", "oplus_background_mask", "oplus_fake_clock_container")
            ),
            piece(
                "wifi", CapabilityStatus.MEASURED, CapabilityOwner.RESOURCE, CapabilityTier.MEASURED,
                "$E29:2026 \"resolved=5/5\"", gate = true
            ),
            piece(
                "cell", CapabilityStatus.MEASURED, CapabilityOwner.RESOURCE, CapabilityTier.MEASURED,
                "$E29:2027 \"resolved=41/41\"", gate = true
            ),
            piece(
                "label", CapabilityStatus.MEASURED, CapabilityOwner.RESOURCE, CapabilityTier.MEASURED,
                "$E29:2028 \"resolved=48/48\"", gate = true
            ),
            piece(
                "battery", CapabilityStatus.MEASURED, CapabilityOwner.IMAGE, CapabilityTier.MEASURED,
                "$E29:2011 \"views=6 installs=5\"", gate = true,
                classes = listOf("StatBatteryMeterView", "BatteryViewBinder"),
                ids = listOf("battery_icon_view", "battery")
            ),
            piece(
                "stacked", CapabilityStatus.PARTIAL, CapabilityOwner.BINDER, CapabilityTier.MEASURED,
                "$E29:2088 \"classes=5 methods=5 missing=3\"", gate = true,
                classes = listOf("OplusStatusBarMobileViewBinder"),
                ids = listOf("mobile_combo", "mobile_group_slot1", "mobile_group_slot2")
            ),
            piece(
                "order", CapabilityStatus.MEASURED, CapabilityOwner.NONE, CapabilityTier.MEASURED,
                "$E29:2013 \"orderMoves=0\"; stock order kept (owner NONE)", gate = true,
                ids = listOf("statusIcons")
            ),
            piece(
                "extras", CapabilityStatus.MEASURED, CapabilityOwner.BINDER, CapabilityTier.MEASURED,
                "$E29:2013 \"extrasHidden=17\"", gate = true,
                classes = listOf("OplusStatusBarIconViewExImpl"),
                ids = listOf(
                    "vpn", "airplane", "flashlight", "alarm", "headset", "volume", "bt", "hotspot",
                    "satellite", "data_saver", "ethernet", "sim", "sensors"
                )
            ),
            piece(
                "clock", CapabilityStatus.UNVERIFIED, CapabilityOwner.NONE, CapabilityTier.MEASURED,
                "$E29:2020 \"clock cap=32px\" (host clock; iOS clock not drawn, design b.3 U/NON)",
                gate = false,
                ids = listOf("keyguard_status_bar_clock", "clock")
            )
        ),
        duo = listOf(
            piece(
                "container", CapabilityStatus.MEASURED, CapabilityOwner.VIEW, CapabilityTier.MEASURED,
                "$E29:122 \"system_icons 229x63\"", gate = false
            ),
            piece(
                "battery", CapabilityStatus.MEASURED, CapabilityOwner.VIEW, CapabilityTier.MEASURED,
                "$E29:173 \"battery 89x63\"", gate = false
            ),
            piece(
                "wifi", CapabilityStatus.MEASURED, CapabilityOwner.VIEW, CapabilityTier.MEASURED,
                "$E29:2069 \"features: owner=ios ...\"; Duo wifi off while iOS owns the bar",
                gate = false
            ),
            piece(
                "cell", CapabilityStatus.MEASURED, CapabilityOwner.VIEW, CapabilityTier.MEASURED,
                "$E29:2069 \"features: owner=ios ...\"; Duo cell off while iOS owns the bar",
                gate = false
            ),
            piece(
                "percent", CapabilityStatus.MEASURED, CapabilityOwner.VIEW, CapabilityTier.MEASURED,
                "$E29:2069 \"features: owner=ios ...\"; Duo percent off while iOS owns the bar",
                gate = false
            ),
            piece(
                "renderer", CapabilityStatus.MEASURED, CapabilityOwner.VIEW, CapabilityTier.MEASURED,
                "$E29:2069 \"features: owner=ios renderer=none\"", gate = false
            ),
            piece(
                "clock", CapabilityStatus.MEASURED, CapabilityOwner.TEXT, CapabilityTier.MEASURED,
                "$E29:2020 \"clock cap=32px\"", gate = false
            )
        )
    )

    private val coloros: RomCapability = family(
        id = COLOROS,
        aliases = listOf("coloros", "realme", "oppo", "oplus"),
        measured = false,
        // Measured A103421:17 names the battery view class, but it is the same class OxygenOS uses,
        // so this marker overlaps the OxygenOS row and is documentation-only here. The marker string is
        // read only at FamilyMarker.kt:389 for the OxygenOS fast path (verified), so the ColorOS value
        // does not affect runtime resolution; FamilyMarker / RomAdapter own that resolution.
        marker = "class:StatBatteryMeterView",
        ios = listOf(
            piece(
                "engine", CapabilityStatus.UNVERIFIED, CapabilityOwner.RESOURCE, CapabilityTier.FIELD,
                "$R21:980 \"family=none active=false\"; $A103421:1146 " +
                    "\"family=none active=false ... map=0\"", gate = true
            ),
            piece(
                "wifi", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.RESOURCE,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/oppo/res/layout/oppo_signal_cluster_view.xml:12 \"wifi_signal\"",
                gate = true
            ),
            piece(
                "cell", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.RESOURCE,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/oppo/res/layout/mobile_signal_group.xml:11 \"mobile_signal\"",
                gate = true
            ),
            piece(
                "label", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.RESOURCE,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/oppo/res/layout/mobile_signal_group.xml:8 \"mobile_type\"",
                gate = true
            ),
            piece(
                "battery", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.IMAGE,
                CapabilityTier.VENDOR_STATIC,
                "reverse/smali/oppo/smali/com/android/systemui/BatteryMeterView.smali:89 " +
                    "\"mOppoBatteryView:ProgressBar\"",
                gate = true,
                classes = listOf("BatteryMeterView"),
                ids = listOf("mOppoBatteryView")
            ),
            piece(
                "stacked", CapabilityStatus.UNVERIFIED, CapabilityOwner.BINDER,
                CapabilityTier.VENDOR_STATIC,
                ".pm/out-r20/matrix.md:364 \"N [VT:66 \\\"stacked N\\\"]\"", gate = true
            ),
            piece(
                "order", CapabilityStatus.UNSUPPORTED, CapabilityOwner.NONE,
                CapabilityTier.VENDOR_STATIC,
                ".pm/out-r20/matrix.md:364 \"A [VT:67 \\\"order A\\\"]\"; gate only oxygenos",
                gate = false
            ),
            piece(
                "extras", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.BINDER,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/oppo/res/layout/oppo_signal_cluster_view.xml:8 \"id/airplane\"",
                gate = true
            ),
            piece(
                "clock", CapabilityStatus.UNVERIFIED, CapabilityOwner.TEXT, CapabilityTier.VENDOR_STATIC,
                ".pm/out-r20/matrix.md:364 \"N [VT:270 \\\"which bar is inflated is N\\\"]\"",
                gate = false
            )
        ),
        duo = listOf(
            piece(
                "container", CapabilityStatus.PARTIAL, CapabilityOwner.VIEW, CapabilityTier.FIELD,
                "$A103421:28 \"system_icons ... 406x80 vis=0\"", gate = false
            ),
            piece(
                "battery", CapabilityStatus.PARTIAL, CapabilityOwner.PROGRESS, CapabilityTier.FIELD,
                "$A103421:40 \"battery -> ...StatBatteryMeterView 154x80 vis=0\"; " +
                    "$A103421:1276 \"stage=2 · renderer=Canvas · attached=true\"",
                gate = false
            )
        )
    )

    private val samsung: RomCapability = family(
        id = SAMSUNG,
        aliases = listOf("samsung", "oneui"),
        measured = false,
        marker = "class:IndicatorGarden*",
        ios = listOf(
            piece(
                "engine", CapabilityStatus.PARTIAL, CapabilityOwner.RESOURCE, CapabilityTier.FIELD,
                "$R44:1543 \"specs=178 resolved=148\"; " +
                    "$A182617:1640 \"specs=178 resolved=178\"; " +
                    "$A182617:1545 \"calls=64 hits=0 misses=64\"; " +
                    "$A194635:2675 \"map=149 calls=460 hits=6 misses=454\"", gate = true
            ),
            piece(
                "wifi", CapabilityStatus.PARTIAL, CapabilityOwner.RESOURCE, CapabilityTier.FIELD,
                "$R44:1464 \"resolved=25/30\"; $A182617:1562 \"piece=wifi resolved=30/30\"; " +
                    "$A194635:2690 \"piece=wifi resolved=30/30\"", gate = true
            ),
            piece(
                "cell", CapabilityStatus.PARTIAL, CapabilityOwner.RESOURCE, CapabilityTier.FIELD,
                "$R44:1466 \"resolved=34/34\"; $A194635:2691 \"piece=cell resolved=18/34\"; " +
                    "$A182617:1563 \"piece=cell resolved=34/34\"", gate = true
            ),
            piece(
                "label", CapabilityStatus.PARTIAL, CapabilityOwner.RESOURCE, CapabilityTier.FIELD,
                "$R44:1467 \"resolved=89/114\"; $A194635:2693 \"piece=label resolved=101/114\"; " +
                    "$A182617:1564 \"piece=label resolved=114/114\"", gate = true
            ),
            piece(
                "battery", CapabilityStatus.PARTIAL, CapabilityOwner.IMAGE, CapabilityTier.FIELD,
                "$R44:1452 \"views=3 installs=0\"; $R44:1456 \"battery(outer=80x53 leaf=64x31)\"; " +
                    "$A194635:2678 \"views=3 installs=3\"; " +
                    "$A182617:1548 \"views=5 installs=5\"",
                gate = true,
                classes = listOf("BatteryMeterView", "mBatteryIconView")
            ),
            piece(
                "stacked", CapabilityStatus.UNSUPPORTED, CapabilityOwner.BINDER, CapabilityTier.FIELD,
                "$R44:1515 \"gate.stacked: unsupported family=samsung\"", gate = false
            ),
            piece(
                "order", CapabilityStatus.UNSUPPORTED, CapabilityOwner.NONE, CapabilityTier.FIELD,
                "$R44:1454 \"order=stock orderMoves=0\"; gate only oxygenos",
                gate = false
            ),
            piece(
                "extras", CapabilityStatus.UNSUPPORTED, CapabilityOwner.BINDER, CapabilityTier.FIELD,
                "$R44:1516 \"gate.extras: unsupported family=samsung\"", gate = false
            ),
            piece(
                "clock", CapabilityStatus.PARTIAL, CapabilityOwner.TEXT, CapabilityTier.FIELD,
                "$R44:1458 \"clock cap=30px\"; $A194635:2684 \"clock cap=22px\" " +
                    "(host clock; iOS clock not drawn)", gate = false
            )
        ),
        duo = listOf(
            piece(
                "container", CapabilityStatus.PARTIAL, CapabilityOwner.VIEW, CapabilityTier.FIELD,
                "$R44:27 \"system_icons ... 267x60 vis=0\"; " +
                    "$A194635:27 \"system_icons ... 122x45 vis=0\"; " +
                    "$A182617:28 \"system_icons ... 189x55 vis=0\"", gate = false
            ),
            piece(
                "battery", CapabilityStatus.PARTIAL, CapabilityOwner.VIEW, CapabilityTier.FIELD,
                "$R44:39 \"battery ... 80x53 vis=0\"; " +
                    "$A194635:39 \"battery ... 45x26 vis=8\"; " +
                    "$A182617:40 \"battery ... 83x53 vis=0\"", gate = false
            )
        )
    )

    private val hyperos: RomCapability = family(
        id = HYPEROS,
        aliases = listOf("hyperos", "xiaomi", "redmi", "poco"),
        measured = false,
        marker = "class:MiuiStatusBatteryContainer",
        ios = listOf(
            piece(
                "engine", CapabilityStatus.UNVERIFIED, CapabilityOwner.RESOURCE, CapabilityTier.FIELD,
                "$R02:1361 \"family=none active=false\"; $A082846:1077 " +
                    "\"family=none active=false ... map=0\"; $A102916:1082 " +
                    "\"family=none active=false ... map=0\"", gate = false
            ),
            piece(
                "wifi", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.RESOURCE,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/xiaomi/res/layout/status_bar_wifi_group_inner.xml:5 \"wifi_signal\"",
                gate = false
            ),
            piece(
                "cell", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.RESOURCE,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/xiaomi/res/values/ids.xml:2011 \"mobile_combo\"", gate = false
            ),
            piece(
                "label", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.RESOURCE,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/xiaomi/res/values/ids.xml:2032 \"mobile_type\"", gate = false
            ),
            piece(
                "battery", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.IMAGE,
                CapabilityTier.VENDOR_STATIC,
                "reverse/smali/xiaomi/smali_classes3/com/android/systemui/statusbar/views/" +
                    "MiuiBatteryMeterView.smali:33 \"mBatteryIconView\"",
                gate = false
            ),
            piece(
                "stacked", CapabilityStatus.UNSUPPORTED, CapabilityOwner.BINDER,
                CapabilityTier.VENDOR_STATIC,
                ".pm/out-r20/matrix.md:271 \"N [VT:66 \\\"stacked N\\\"]\"", gate = false
            ),
            piece(
                "order", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.VIEW,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/xiaomi/res/values/arrays.xml:1093 \"config_statusBarIcons\"",
                gate = false
            ),
            piece(
                "extras", CapabilityStatus.UNSUPPORTED, CapabilityOwner.BINDER,
                CapabilityTier.VENDOR_STATIC,
                ".pm/out-r20/matrix.md:271 \"A [VT:68 \\\"extras A\\\"]\"", gate = false
            ),
            piece(
                "clock", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.TEXT,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/xiaomi/res/layout/status_bar.xml:12 \"MiuiClock\"", gate = false
            )
        ),
        duo = listOf(
            piece(
                "container", CapabilityStatus.PARTIAL, CapabilityOwner.VIEW, CapabilityTier.FIELD,
                "$R02:27 \"MiuiStatusBatteryContainer 507x94\"; " +
                    "$A082846:28 \"MiuiStatusBatteryContainer 450x80 vis=0\"; " +
                    "$A102916:28 \"MiuiStatusBatteryContainer 446x80 vis=0\"", gate = false
            ),
            piece(
                "battery", CapabilityStatus.PARTIAL, CapabilityOwner.VIEW, CapabilityTier.FIELD,
                "$R02:39 \"MiuiBatteryMeterView 91x94\"; " +
                    "$A082846:40 \"MiuiBatteryMeterView 144x80 vis=4\"; " +
                    "$A102916:40 \"MiuiBatteryMeterView 74x80 vis=0\"", gate = false
            )
        )
    )

    private val vivo: RomCapability = family(
        id = VIVO,
        aliases = listOf("vivo", "originos", "iqoo"),
        measured = false,
        marker = "class:Vivo*",
        ios = listOf(
            piece(
                "engine", CapabilityStatus.UNVERIFIED, CapabilityOwner.RESOURCE,
                CapabilityTier.VENDOR_STATIC,
                ".pm/out-r20/matrix.md:283 \"A [VT:60 \\\"Rive/iOS engine A\\\"]\"", gate = false
            ),
            piece(
                "wifi", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.RESOURCE,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/vivo/res/values/ids.xml:2952 \"wifi_combo\"", gate = false
            ),
            piece(
                "cell", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.RESOURCE,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/vivo/res/values/ids.xml:1498 \"mobile_combo\"", gate = false
            ),
            piece(
                "label", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.RESOURCE,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/vivo/res/values/ids.xml:1512 \"mobile_type\"", gate = false
            ),
            piece(
                "battery", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.IMAGE,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/vivo/res/layout/system_icons.xml:5 " +
                    "\"VivoBatteryMeterView @id/battery visibility=gone\"",
                gate = false
            ),
            piece(
                "stacked", CapabilityStatus.UNSUPPORTED, CapabilityOwner.BINDER,
                CapabilityTier.VENDOR_STATIC,
                ".pm/out-r20/matrix.md:283 \"N [VT:66 \\\"stacked N\\\"]\"", gate = false
            ),
            piece(
                "order", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.VIEW,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/vivo/res/values/arrays.xml:427 \"config_statusBarIcons\"", gate = false
            ),
            piece(
                "extras", CapabilityStatus.UNSUPPORTED, CapabilityOwner.BINDER,
                CapabilityTier.VENDOR_STATIC,
                ".pm/out-r20/matrix.md:283 \"A [VT:68 \\\"extras A\\\"]\"", gate = false
            ),
            piece(
                "clock", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.TEXT,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/vivo/res/layout/status_bar.xml:12 \"policy.Clock\"", gate = false
            )
        ),
        duo = listOf(
            piece(
                "container", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.VIEW,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/vivo/res/layout/status_bar.xml:21 \"status_bar_end_side_container\"",
                gate = false
            ),
            piece(
                "battery", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.VIEW,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/vivo/res/layout/system_icons.xml:5 \"VivoBatteryMeterView @id/battery\"",
                gate = false
            )
        )
    )

    private val honor: RomCapability = family(
        id = HONOR,
        aliases = listOf("honor", "magicos"),
        measured = false,
        marker = "class:Hw*",
        ios = listOf(
            piece(
                "engine", CapabilityStatus.UNSUPPORTED, CapabilityOwner.NONE,
                CapabilityTier.VENDOR_STATIC,
                ".pm/out-r20/matrix.md:294 \"A [VT:60 \\\"Rive/iOS engine A\\\"]\"", gate = false
            ),
            piece(
                "wifi", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.RESOURCE,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/honor/res/layout/hw_signal_cluster_view_normal.xml:10 \"wifi_signal\"",
                gate = false
            ),
            piece(
                "cell", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.RESOURCE,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/honor/res/layout/hw_signal_cluster_view_normal.xml:20 " +
                    "\"mobile_signal_group\"",
                gate = false
            ),
            piece(
                "label", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.RESOURCE,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/honor/res/layout/signal_unit_normal_view.xml:8 \"mobile_type\"",
                gate = false
            ),
            piece(
                "battery", CapabilityStatus.UNSUPPORTED, CapabilityOwner.IMAGE,
                CapabilityTier.VENDOR_STATIC,
                "reverse/smali/honor/smali/com/android/systemui/battery/" +
                    "HwStatusBarBatteryView.smali:14 \"mBorderView\"",
                gate = false
            ),
            piece(
                "stacked", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.BINDER,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/honor/res/layout/hw_signal_cluster_view_normal.xml:20 " +
                    "\"mobile_signal_group\"",
                gate = false
            ),
            piece(
                "order", CapabilityStatus.UNSUPPORTED, CapabilityOwner.NONE,
                CapabilityTier.VENDOR_STATIC,
                ".pm/out-r20/matrix.md:294 \"N [VT:26 \\\"no res/values\\\"]\"", gate = false
            ),
            piece(
                "extras", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.VIEW,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/honor/res/layout/hw_signal_cluster_view_normal.xml:4 \"id/vpn\"",
                gate = false
            ),
            piece(
                "clock", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.TEXT,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/honor/res/layout/hw_status_bar_clock.xml:2 \"HwStatusBarClock\"",
                gate = false
            )
        ),
        duo = listOf(
            piece(
                "container", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.VIEW,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/honor/res/layout/hw_system_icons.xml:2 \"system_icons\"",
                gate = false
            ),
            piece(
                "battery", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.VIEW,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/honor/res/layout/hw_status_bar_battery.xml:2 " +
                    "\"HwStatusBarBatteryView @id/battery\"",
                gate = false
            )
        )
    )

    private val motorola: RomCapability = family(
        id = MOTOROLA,
        aliases = listOf("motorola", "myos"),
        measured = false,
        marker = "id:mobile_combo_dual",
        ios = listOf(
            piece(
                "engine", CapabilityStatus.UNVERIFIED, CapabilityOwner.RESOURCE, CapabilityTier.FIELD,
                "$R06:1155 \"family=none active=false\"", gate = false
            ),
            piece(
                "wifi", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.RESOURCE,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/motorola/res/layout/new_status_bar_wifi_group.xml:2 \"wifi_combo\"",
                gate = false
            ),
            piece(
                "cell", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.RESOURCE,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/motorola/res/values/ids.xml:1489 \"mobile_combo\"", gate = false
            ),
            piece(
                "label", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.RESOURCE,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/motorola/res/values/ids.xml:1513 \"mobile_type\"", gate = false
            ),
            piece(
                "battery", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.IMAGE,
                CapabilityTier.VENDOR_STATIC,
                "reverse/smali/motorola/smali/com/android/systemui/battery/" +
                    "BatteryMeterView.smali:16 \"mBatteryIconView:ImageView\"",
                gate = false
            ),
            piece(
                "stacked", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.BINDER,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/motorola/res/layout/status_bar_mobile_signal_group_dual_new.xml:18 " +
                    "\"mobile_group_slot2\"",
                gate = false
            ),
            piece(
                "order", CapabilityStatus.UNSUPPORTED, CapabilityOwner.NONE,
                CapabilityTier.VENDOR_STATIC,
                ".pm/out-r20/matrix.md:320 \"A [VT:67 \\\"order A\\\"]\"", gate = false
            ),
            piece(
                "extras", CapabilityStatus.UNSUPPORTED, CapabilityOwner.BINDER,
                CapabilityTier.VENDOR_STATIC,
                ".pm/out-r20/matrix.md:320 \"A [VT:68 \\\"extras A\\\"]\"", gate = false
            ),
            piece(
                "clock", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.TEXT,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/motorola/res/layout/status_bar.xml:11 \"policy.Clock\"", gate = false
            )
        ),
        duo = listOf(
            piece(
                "container", CapabilityStatus.PARTIAL, CapabilityOwner.VIEW, CapabilityTier.FIELD,
                "$R06:27 \"176x36 vis=0\"", gate = false
            ),
            piece(
                "battery", CapabilityStatus.PARTIAL, CapabilityOwner.VIEW, CapabilityTier.FIELD,
                "$R25:40 \"battery -> no such id\"", gate = false
            )
        )
    )

    private val nothing: RomCapability = family(
        id = NOTHING,
        aliases = listOf("nothing", "nothingos"),
        measured = false,
        marker = "class:NTStatusBarContentExt",
        ios = listOf(
            piece(
                "engine", CapabilityStatus.UNVERIFIED, CapabilityOwner.RESOURCE, CapabilityTier.FIELD,
                "$R37:996 \"family=none active=false\"", gate = false
            ),
            piece(
                "wifi", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.RESOURCE,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/nothing/res/layout/new_status_bar_wifi_group.xml:2 \"wifi_combo\"",
                gate = false
            ),
            piece(
                "cell", CapabilityStatus.UNSUPPORTED, CapabilityOwner.NONE,
                CapabilityTier.VENDOR_STATIC,
                "reverse/smali/nothing/smali_classes5/com/android/systemui/statusbar/pipeline/" +
                    "mobile/ui/binder/MobileIconBinder.smali:182 \"new-instance ... NTSignalDrawable\"",
                gate = false
            ),
            piece(
                "label", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.RESOURCE,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/nothing/res/values/ids.xml:1300 \"mobile_type\"", gate = false
            ),
            piece(
                "battery", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.IMAGE,
                CapabilityTier.VENDOR_STATIC,
                "reverse/smali/nothing/smali_classes3/com/android/systemui/battery/" +
                    "BatteryMeterView.smali:35 \"mBatteryIconView\"",
                gate = false
            ),
            piece(
                "stacked", CapabilityStatus.UNSUPPORTED, CapabilityOwner.BINDER,
                CapabilityTier.VENDOR_STATIC,
                ".pm/out-r20/matrix.md:343 \"N [VT:66 \\\"stacked N\\\"]\"", gate = false
            ),
            piece(
                "order", CapabilityStatus.UNSUPPORTED, CapabilityOwner.NONE,
                CapabilityTier.VENDOR_STATIC,
                ".pm/out-r20/matrix.md:343 \"A [VT:67 \\\"order A\\\"]\"", gate = false
            ),
            piece(
                "extras", CapabilityStatus.UNSUPPORTED, CapabilityOwner.BINDER,
                CapabilityTier.VENDOR_STATIC,
                ".pm/out-r20/matrix.md:343 \"A [VT:68 \\\"extras A\\\"]\"", gate = false
            ),
            piece(
                "clock", CapabilityStatus.VENDOR_STATIC, CapabilityOwner.TEXT,
                CapabilityTier.VENDOR_STATIC,
                "reverse/decoded/nothing/res/layout/status_bar.xml:11 \"policy.Clock\"", gate = false
            )
        ),
        duo = listOf(
            piece(
                "container", CapabilityStatus.PARTIAL, CapabilityOwner.VIEW, CapabilityTier.FIELD,
                "$R37:27 \"351x55 vis=0\"", gate = false
            ),
            piece(
                "battery", CapabilityStatus.PARTIAL, CapabilityOwner.VIEW, CapabilityTier.FIELD,
                "$R37:39 \"55x40 vis=0\"", gate = false
            )
        )
    )

    private val aosp: RomCapability = family(
        id = AOSP,
        aliases = emptyList(),
        measured = false,
        marker = "class:StatusIconContainer+class:BatteryMeterView",
        ios = listOf(
            piece(
                "engine", CapabilityStatus.UNSUPPORTED, CapabilityOwner.NONE, CapabilityTier.FIELD,
                "$R12:1320 \"family=none active=false\"; " +
                    "$A174406:749 \"stage=2 · renderer=Rive · attached=true\"", gate = false
            ),
            piece(
                "wifi", CapabilityStatus.UNSUPPORTED, CapabilityOwner.NONE, CapabilityTier.FIELD,
                ".pm/out-r20/matrix.md:376 \"off F (iOS off)\"", gate = false
            ),
            piece(
                "cell", CapabilityStatus.UNSUPPORTED, CapabilityOwner.NONE, CapabilityTier.FIELD,
                ".pm/out-r20/matrix.md:376 \"off F (iOS off)\"", gate = false
            ),
            piece(
                "label", CapabilityStatus.UNSUPPORTED, CapabilityOwner.NONE, CapabilityTier.FIELD,
                "$R12:1337 \"unsupported family=aosp\"", gate = false
            ),
            piece(
                "battery", CapabilityStatus.UNSUPPORTED, CapabilityOwner.NONE, CapabilityTier.FIELD,
                "$R12:1336 \"unsupported family=aosp\"", gate = false
            ),
            piece(
                "stacked", CapabilityStatus.UNSUPPORTED, CapabilityOwner.NONE, CapabilityTier.FIELD,
                ".pm/out-r20/matrix.md:376 \"U F (placement gated)\"", gate = false
            ),
            piece(
                "order", CapabilityStatus.UNSUPPORTED, CapabilityOwner.NONE, CapabilityTier.FIELD,
                ".pm/out-r20/matrix.md:376 \"U F\"", gate = false
            ),
            piece(
                "extras", CapabilityStatus.UNSUPPORTED, CapabilityOwner.NONE, CapabilityTier.FIELD,
                ".pm/out-r20/matrix.md:376 \"U F\"", gate = false
            ),
            piece(
                "clock", CapabilityStatus.UNSUPPORTED, CapabilityOwner.NONE, CapabilityTier.FIELD,
                ".pm/out-r20/matrix.md:376 \"U F\"", gate = false
            )
        ),
        duo = listOf(
            piece(
                "container", CapabilityStatus.PARTIAL, CapabilityOwner.VIEW, CapabilityTier.FIELD,
                "$R12:27 \"243x44 vis=0\"; $A174406:28 \"system_icons ... 264x58\"; " +
                    "$A093242:28 \"system_icons ... 393x74\"; " +
                    "$A105014:28 \"system_icons ... 30x63\"; " +
                    "$A090914:28 \"system_icons ... 107x55\"; " +
                    "$A104835:28 \"system_icons ... 240x58\"", gate = false
            ),
            piece(
                "battery", CapabilityStatus.PARTIAL, CapabilityOwner.VIEW, CapabilityTier.FIELD,
                "$R12:39 \"TrBatteryMeterView 40x44 vis=0\"; " +
                    "$A174406:40 \"battery -> no such id\"; " +
                    "$A174406:126 \"ComposeView id=battery_composable_view 70x34\"; " +
                    "$A093242:40 \"BatteryMeterView 70x43\"; " +
                    "$A105014:40 \"BatteryMeterView 0x0 vis=8\"; " +
                    "$A090914:40 \"BatteryMeterView 19x33\"; " +
                    "$A104835:40 \"battery -> no such id\"; " +
                    "$A104835:264 \"ComposeView id=battery_meter_composable_view 73x34\"",
                gate = false
            )
        )
    )

    private val lineage: RomCapability = family(
        id = LINEAGE,
        aliases = emptyList(),
        measured = false,
        marker = "class:LineageStatusBarItemHolder",
        ios = listOf(
            piece(
                "engine", CapabilityStatus.UNSUPPORTED, CapabilityOwner.NONE, CapabilityTier.FIELD,
                "$R35:737 \"family=none active=false\"", gate = false
            ),
            piece(
                "wifi", CapabilityStatus.UNSUPPORTED, CapabilityOwner.NONE, CapabilityTier.FIELD,
                ".pm/out-r20/matrix.md:440 \"off F (iOS off)\"", gate = false
            ),
            piece(
                "cell", CapabilityStatus.UNSUPPORTED, CapabilityOwner.NONE, CapabilityTier.FIELD,
                ".pm/out-r20/matrix.md:440 \"off F (iOS off)\"", gate = false
            ),
            piece(
                "label", CapabilityStatus.UNSUPPORTED, CapabilityOwner.NONE, CapabilityTier.FIELD,
                ".pm/out-r20/matrix.md:440 \"off F (iOS off)\"", gate = false
            ),
            piece(
                "battery", CapabilityStatus.UNSUPPORTED, CapabilityOwner.NONE, CapabilityTier.FIELD,
                ".pm/out-r20/matrix.md:440 \"off F (iOS off)\"", gate = false
            ),
            piece(
                "stacked", CapabilityStatus.UNSUPPORTED, CapabilityOwner.NONE, CapabilityTier.FIELD,
                ".pm/out-r20/matrix.md:440 \"U F (placement gated)\"", gate = false
            ),
            piece(
                "order", CapabilityStatus.UNSUPPORTED, CapabilityOwner.NONE, CapabilityTier.FIELD,
                ".pm/out-r20/matrix.md:440 \"U F\"", gate = false
            ),
            piece(
                "extras", CapabilityStatus.UNSUPPORTED, CapabilityOwner.NONE, CapabilityTier.FIELD,
                ".pm/out-r20/matrix.md:440 \"U F\"", gate = false
            ),
            piece(
                "clock", CapabilityStatus.UNSUPPORTED, CapabilityOwner.NONE, CapabilityTier.FIELD,
                ".pm/out-r20/matrix.md:440 \"U F\"", gate = false
            )
        ),
        duo = listOf(
            piece(
                "container", CapabilityStatus.PARTIAL, CapabilityOwner.VIEW, CapabilityTier.FIELD,
                "$R35:27 \"230x47 vis=0\"", gate = false
            ),
            piece(
                "battery", CapabilityStatus.PARTIAL, CapabilityOwner.VIEW, CapabilityTier.FIELD,
                "$R35:39 \"BatteryMeterView 24x47 vis=0\"", gate = false
            )
        )
    )

    private val families: Map<String, RomCapability> = linkedMapOf(
        OOS to oxygenos,
        COLOROS to coloros,
        SAMSUNG to samsung,
        HYPEROS to hyperos,
        VIVO to vivo,
        HONOR to honor,
        MOTOROLA to motorola,
        NOTHING to nothing,
        AOSP to aosp,
        LINEAGE to lineage
    )

    /**
     * Alias index: every table row's canonical id plus its declared aliases. OxygenOS carries its own
     * brand spellings (`oneplus`/`oxygen`) so the fast path, [forFamily] and [legacyGate] resolve the
     * same object for every spelling.
     */
    private val byAlias: Map<String, RomCapability> = buildMap {
        FAMILY_ORDER.map { families.getValue(it) }.forEach { capability ->
            put(capability.family, capability)
            capability.aliases.forEach { alias ->
                put(RomFamilies.canonical(alias), capability)
            }
        }
    }

    private fun resolve(family: String): RomCapability? =
        byAlias[RomFamilies.canonical(family)]

    /** True when [family] resolves to the prebuilt OxygenOS object, before any probe. */
    fun isFastPath(family: String): Boolean = resolve(family) === oxygenos

    /** The table for [family], alias-aware; an unknown id falls back to AOSP. */
    fun forFamily(family: String): RomCapability = resolve(family) ?: aosp

    /** All ten rows (nine canonical ids plus generic Lineage), in report order. */
    fun allFamilies(): List<RomCapability> = FAMILY_ORDER.map { families.getValue(it) }

    /** iOS piece id -> status name, sorted by id (Lane B's per-piece UI feed). */
    fun uiPieces(family: String): Map<String, String> =
        forFamily(family).ios.entries
            .sortedBy { it.key }
            .associate { it.key to it.value.status.name }

    /**
     * The historical `IosV2Profile` answer for [id]/[piece] (frozen table data, retained for the MERGE
     * deep-dead-code pass, not called by production). `type` has no table row of its own (it is a
     * placement, not a drawn capability), so it is resolved from the same rule the old profile used:
     * OxygenOS only. An unknown family or piece returns false; it never falls back to AOSP.
     */
    fun legacyGate(id: String, piece: String): Boolean {
        val family = resolve(id) ?: return false
        if (piece == "type") return family.family == OOS
        return family.ios[piece]?.legacyGate ?: false
    }

    private fun family(
        id: String,
        aliases: List<String>,
        measured: Boolean,
        marker: String,
        ios: List<CapabilityPiece>,
        duo: List<CapabilityPiece>
    ): RomCapability = RomCapability(
        family = id,
        aliases = aliases,
        measured = measured,
        marker = marker,
        duo = duo.associateBy { it.id },
        ios = ios.associateBy { it.id }
    )

    private fun piece(
        id: String,
        status: CapabilityStatus,
        owner: CapabilityOwner,
        tier: CapabilityTier,
        evidence: String,
        gate: Boolean,
        classes: List<String> = emptyList(),
        methods: List<String> = emptyList(),
        ids: List<String> = emptyList(),
        resources: List<String> = emptyList()
    ): CapabilityPiece = CapabilityPiece(
        id = id,
        status = status,
        owner = owner,
        tier = tier,
        evidence = evidence,
        legacyGate = gate,
        classes = classes,
        methods = methods,
        ids = ids,
        resources = resources
    )
}
