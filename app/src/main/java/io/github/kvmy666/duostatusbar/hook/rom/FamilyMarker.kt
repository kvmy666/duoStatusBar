package io.github.kvmy666.duostatusbar.hook.rom

import android.content.Context
import android.os.Build

/** The device facts (design a.1 layer 4). They are tie-breakers only; they never select a family. */
internal data class DeviceFacts(
    val brand: String = "",
    val product: String = "",
    val model: String = "",
    val sdk: Int = 0
)

/** The probe result. [signatures] carries structural ids from a decoded/inflated tree. */
internal data class MarkerVector(
    val classes: Set<String> = emptySet(),
    val ids: Set<String> = emptySet(),
    val signatures: Set<String> = emptySet()
) {
    /** Signature ids are id names too; selection reads both so a tree proof and a live probe agree. */
    val allIds: Set<String> get() = if (signatures.isEmpty()) ids else ids + signatures
}

/** The chosen family plus the marker that proved it and the required-marker score. */
internal data class FamilySelection(
    val family: String,
    val marker: String,
    val score: Int
)

/**
 * R20 M0: marker-first family selection.
 *
 * The fixed order is **hyperos → vivo → honor → nothing → samsung → oplus group → motorola →
 * lineage → aosp**. The first family whose required markers all hit and whose negative markers all
 * miss wins. Brand is consulted only inside an already-proven Oplus group; it never selects a family.
 * An unmatched/empty vector falls back to AOSP with marker `fallback`, so a port still attaches by
 * role instead of being mislabelled as a vendor.
 */
internal object FamilyMarker {

    // Oplus-specific literals from design a.2/b.4. StatBatteryMeterView et al. are vendor-unique
    // Oplus components; a generic BatteryMeterView is deliberately not in this set.
    private val OPLUS_GROUP_CLASSES = setOf(
        "StatBatteryMeterView",
        "StatClock",
        "EndSideContentLayout",
        "KeyguardEndSideContentLayout",
        "BatteryViewBinder"
    )
    private val OPLUS_CLASS_PREFIXES = listOf("Oplus")
    private val OPLUS_ID_PREFIXES = listOf("oplus_")

    /** A negative marker: every listed class prefix, exact class and id prefix must miss. */
    private class Negative(
        val classPrefixes: List<String> = emptyList(),
        val exactClasses: Set<String> = emptySet(),
        val idPrefixes: List<String> = emptyList()
    ) {
        fun hit(vector: MarkerVector): Boolean =
            vector.classes.any { name ->
                exactClasses.contains(name) || classPrefixes.any { name.startsWith(it) }
            } || vector.allIds.any { id -> idPrefixes.any { id.startsWith(it) } }
    }

    /** One required/optional group: any one of its literals satisfies it. */
    private class Group(
        val classes: List<String> = emptyList(),
        val ids: List<String> = emptyList()
    ) {
        fun hit(vector: MarkerVector): String? {
            classes.firstOrNull { vector.classes.contains(it) }?.let { return "class:$it" }
            ids.firstOrNull { vector.allIds.contains(it) }?.let { return "id:$it" }
            return null
        }
    }

    private class Spec(
        val family: String,
        val required: List<Group>,
        val optional: List<Group>,
        val negatives: List<Negative>
    )

    private val NEG_OPLUS = Negative(
        classPrefixes = OPLUS_CLASS_PREFIXES,
        exactClasses = OPLUS_GROUP_CLASSES,
        idPrefixes = OPLUS_ID_PREFIXES
    )
    private val NEG_MIUI = Negative(classPrefixes = listOf("Miui"))
    private val NEG_SAMSUNG = Negative(classPrefixes = listOf("IndicatorGarden"))
    private val NEG_VIVO = Negative(classPrefixes = listOf("Vivo"))
    private val NEG_HONOR = Negative(classPrefixes = listOf("Hw"))
    private val NEG_NOTHING = Negative(classPrefixes = listOf("NT"))
    private val NEG_MOTOROLA = Negative(
        idPrefixes = listOf(
            "mobile_combo_dual", "mobile_group_slot", "mobile_type_slot", "mobile_signal_slot"
        )
    )

    private val HYPEROS = Spec(
        "hyperos",
        required = listOf(
            Group(
                classes = listOf(
                    "MiuiSystemUIApplication", "MiuiStatusBatteryContainer", "MiuiStatusIconContainer"
                )
            )
        ),
        optional = listOf(
            Group(classes = listOf("MiuiBatteryMeterView", "MiuiNotificationShadeHeader")),
            Group(ids = listOf("system_icons", "statusIcons", "battery"))
        ),
        negatives = listOf(NEG_OPLUS, NEG_SAMSUNG, NEG_VIVO, NEG_HONOR, NEG_NOTHING)
    )

    private val VIVO = Spec(
        "vivo",
        required = listOf(
            Group(
                classes = listOf(
                    "VivoBatteryMeterView", "VivoQsStatusContainer", "VivoSplitQsStatusBarContainer"
                )
            ),
            Group(ids = listOf("vivo_qs_status_icons"))
        ),
        optional = listOf(
            Group(
                classes = listOf(
                    "PanelDarkIconDispatcher", "VivoBatteryIconBaseView"
                )
            )
        ),
        negatives = listOf(NEG_OPLUS, NEG_MIUI, NEG_SAMSUNG, NEG_HONOR, NEG_NOTHING)
    )

    private val HONOR = Spec(
        "honor",
        required = listOf(
            Group(
                classes = listOf(
                    "HwSystemIcons", "HwStatusBarBatteryView", "HwPhoneStatusBarView"
                )
            ),
            Group(ids = listOf("system_icons", "statusIcons", "system_icon_area_fixed"))
        ),
        optional = listOf(
            Group(
                classes = listOf(
                    "HwSystemIconsMore", "HwQuickStatusBarHeader", "HwStatusBarClock"
                )
            )
        ),
        negatives = listOf(NEG_OPLUS, NEG_MIUI, NEG_SAMSUNG, NEG_VIVO, NEG_NOTHING)
    )

    private val NOTHING = Spec(
        "nothing",
        required = listOf(
            Group(classes = listOf("NTStatusBarContentExt", "NTSignalDrawable")),
            Group(ids = listOf("system_icons"))
        ),
        optional = listOf(
            Group(
                classes = listOf("BatteryMeterViewEx", "ShadeHeaderController")
            )
        ),
        negatives = listOf(NEG_OPLUS, NEG_MIUI, NEG_SAMSUNG, NEG_VIVO, NEG_HONOR)
    )

    private val SAMSUNG = Spec(
        "samsung",
        required = listOf(
            Group(
                classes = listOf(
                    "IndicatorGardenPresenter",
                    "IndicatorGardenModel",
                    "IndicatorGardenMaxWidthLinearLayout",
                    "SamsungBatteryState",
                    "SlimIndicatorViewMediator"
                )
            ),
            Group(ids = listOf("system_icon_area", "system_icons", "statusIcons", "battery"))
        ),
        optional = listOf(
            Group(
                classes = listOf("CombinedStatusView"),
                ids = listOf("batteryRemainingIcon", "keyguard_header", "shade_header_system_icons")
            )
        ),
        negatives = listOf(NEG_OPLUS, NEG_MIUI, NEG_VIVO, NEG_HONOR, NEG_NOTHING)
    )

    private val MOTOROLA = Spec(
        "motorola",
        required = listOf(
            Group(ids = listOf("mobile_combo_dual")),
            Group(ids = listOf("mobile_group_slot1")),
            Group(ids = listOf("mobile_group_slot2")),
            Group(ids = listOf("mobile_type_slot1", "mobile_signal_slot1"))
        ),
        optional = listOf(
            Group(
                classes = listOf(
                    "ModernStatusBarMobileView", "MotoWifiConfig", "CarrierIcons\$DataTypeGroup"
                )
            )
        ),
        negatives = listOf(NEG_OPLUS, NEG_MIUI, NEG_SAMSUNG, NEG_VIVO, NEG_HONOR, NEG_NOTHING)
    )

    /**
     * LineageOS / AOSP-based (design row 8). The measured proof is the traffic-holder id group, not a
     * class: the R35 tree carries `LineageStatusBarItemHolder id=network_traffic_holder_start`
     * (`.pm/evidence/u1129/duo-report-20261128-184522/diagnostics.txt:129`) and the LGE LM-V600 carries
     * the same ids (`.pm/evidence/u1130/duo-report-20261130-105014/diagnostics.txt:184,189,237`). No
     * Lineage SystemUI FQCN has been read, so `LineageStatusBarItemHolder` is only an optional class
     * marker rather than an invented requirement.
     */
    private val LINEAGE = Spec(
        "lineage",
        required = listOf(
            Group(
                ids = listOf(
                    "network_traffic_holder_start",
                    "network_traffic_holder_center",
                    "network_traffic_holder_end"
                )
            ),
            Group(ids = listOf("system_icons"))
        ),
        optional = listOf(
            Group(classes = listOf("LineageStatusBarItemHolder")),
            Group(ids = listOf("status_bar_end_side_content"))
        ),
        negatives = listOf(
            NEG_OPLUS, NEG_MIUI, NEG_SAMSUNG, NEG_VIVO, NEG_HONOR, NEG_NOTHING, NEG_MOTOROLA
        )
    )

    private val AOSP = Spec(
        "aosp",
        required = listOf(
            Group(classes = listOf("StatusIconContainer")),
            Group(classes = listOf("BatteryMeterView")),
            Group(ids = listOf("system_icons"))
        ),
        optional = listOf(
            Group(
                ids = listOf(
                    "system_icons_container", "battery", "clock"
                )
            )
        ),
        negatives = listOf(
            NEG_OPLUS, NEG_MIUI, NEG_SAMSUNG, NEG_VIVO, NEG_HONOR, NEG_NOTHING, NEG_MOTOROLA
        )
    )

    /** The OxygenOS required markers (design a.2, row 6a), in report order. */
    private val OOS_REQUIRED = listOf(
        Group(classes = listOf("StatBatteryMeterView")),
        Group(classes = listOf("StatClock")),
        Group(classes = listOf("EndSideContentLayout")),
        Group(classes = listOf("OplusQSSimpleHeader", "OplusSplitShadeHeaderControllerExImpl")),
        Group(classes = listOf("KeyguardEndSideContentLayout")),
        Group(
            ids = listOf(
                "oplus_qs_tile_icon_bg", "oplus_background_mask", "oplus_fake_clock_container"
            )
        )
    )

    private val OPLUS_NEGATIVES =
        listOf(NEG_MIUI, NEG_SAMSUNG, NEG_VIVO, NEG_HONOR, NEG_NOTHING)

    /**
     * The pure selector. Required groups are all-or-nothing; optional hits only feed the reported
     * score; a negative hit vetoes the family. The fixed order below is the decision, not a brand.
     */
    fun select(vector: MarkerVector, facts: DeviceFacts): FamilySelection {
        pick(HYPEROS, vector)?.let { return it }
        pick(VIVO, vector)?.let { return it }
        pick(HONOR, vector)?.let { return it }
        pick(NOTHING, vector)?.let { return it }
        pick(SAMSUNG, vector)?.let { return it }
        selectOplus(vector, facts)?.let { return it }
        pick(MOTOROLA, vector)?.let { return it }
        pick(LINEAGE, vector)?.let { return it }
        pick(AOSP, vector)?.let { return it }
        return FamilySelection("aosp", "fallback", 0)
    }

    private fun pick(spec: Spec, vector: MarkerVector): FamilySelection? {
        if (spec.negatives.any { it.hit(vector) }) return null
        val hits = spec.required.mapNotNull { it.hit(vector) }
        if (hits.size != spec.required.size) return null
        val optionalHits = spec.optional.count { it.hit(vector) != null }
        return FamilySelection(spec.family, hits.first(), score(hits.size, spec.required.size, optionalHits))
    }

    private fun selectOplus(vector: MarkerVector, facts: DeviceFacts): FamilySelection? {
        val groupMarker = firstOplusMarker(vector) ?: return null
        if (OPLUS_NEGATIVES.any { it.hit(vector) }) return null

        val oosHits = OOS_REQUIRED.mapNotNull { it.hit(vector) }
        val oosComplete = oosHits.size == OOS_REQUIRED.size
        val brand = facts.brand.lowercase()
        val colorosBrand = brand.contains("oppo") || brand.contains("realme") ||
            brand.contains("oplus") || brand.contains("coloros")

        // Documented rule: a complete OxygenOS required set is structural proof and wins over brand.
        // Brand is only a tie-break inside an incomplete Oplus group, and only toward ColorOS; a
        // OnePlus/oxygen brand alone may not invent OxygenOS from partial markers.
        val family = when {
            oosComplete -> "oxygenos"
            colorosBrand -> "coloros"
            else -> return null
        }
        val marker = if (family == "oxygenos" && oosHits.isNotEmpty()) oosHits.first() else groupMarker
        return FamilySelection(family, marker, score(oosHits.size, OOS_REQUIRED.size, 0))
    }

    private fun firstOplusMarker(vector: MarkerVector): String? {
        vector.classes.firstOrNull { name ->
            OPLUS_GROUP_CLASSES.contains(name) || OPLUS_CLASS_PREFIXES.any { name.startsWith(it) }
        }?.let { return "class:$it" }
        vector.allIds.firstOrNull { id -> OPLUS_ID_PREFIXES.any { id.startsWith(it) } }
            ?.let { return "id:$it" }
        return null
    }

    private fun score(hits: Int, total: Int, optionalHits: Int): Int =
        if (total == 0) optionalHits else (hits * 100 / total) + optionalHits

    /**
     * Read-only runtime probe. It never throws and never probes on the OxygenOS fast path. Classes
     * come from the legacy adapter's proven [RomAdapter.marker] plus [CLASS_PROBES], whose FQCNs were
     * read from reverse/decoded layouts/smali; no class name is invented.
     */
    fun probe(context: Context, rom: RomAdapter): MarkerVector {
        if (CapabilityTable.isFastPath(rom.id)) return MarkerVector()
        return try {
            val classes = LinkedHashSet<String>()
            val ids = LinkedHashSet<String>()
            parseMarker(rom.marker, classes, ids)

            val loader = try {
                context.classLoader
            } catch (_: Throwable) {
                null
            }
            if (loader != null) {
                for (fqcn in CLASS_PROBES) {
                    try {
                        Class.forName(fqcn, false, loader)
                        classes += fqcn.substringAfterLast('.')
                    } catch (_: Throwable) {
                        // This class is absent on this SystemUI; a miss is a value, not a failure.
                    }
                }
            }

            val names = LinkedHashSet<String>()
            names += rom.containerIds
            if (rom.batteryId.isNotBlank()) names += rom.batteryId
            if (rom.clockId.isNotBlank()) names += rom.clockId
            names += PROBE_IDS
            for (name in names) {
                if (name.isBlank()) continue
                try {
                    if (RomResources.id(context, rom, name) != 0) ids += name
                } catch (_: Throwable) {
                    // One unreadable id proves nothing; keep probing the rest.
                }
            }
            MarkerVector(classes = classes, ids = ids)
        } catch (_: Throwable) {
            MarkerVector()
        }
    }

    /** Build facts from the process identity, guarded so a broken Build field cannot abort selection. */
    fun deviceFacts(): DeviceFacts = try {
        DeviceFacts(
            brand = Build.BRAND.orEmpty(),
            product = Build.PRODUCT.orEmpty(),
            model = Build.MODEL.orEmpty(),
            sdk = Build.VERSION.SDK_INT
        )
    } catch (_: Throwable) {
        DeviceFacts()
    }

    /** The OxygenOS selection without a probe: the family is already proven and prebuilt. */
    fun fastSelection(rom: RomAdapter): FamilySelection {
        val marker = rom.marker.ifBlank { CapabilityTable.forFamily("oxygenos").marker }
        return FamilySelection("oxygenos", marker, 100)
    }

    /**
     * FQCNs read from the reverse/decoded trees. Each comment names the decoded layout/smali that
     * proves it; names without such a source (Lineage, OplusSplitShadeHeaderControllerExImpl) are
     * deliberately absent rather than invented.
     */
    private val CLASS_PROBES = listOf(
        // reverse/smali/oneplus/smali_classes6/...:1
        "com.oplus.systemui.statusbar.pipeline.battery.ui.view.StatBatteryMeterView",
        // reverse/decoded/oneplus/res/layout/status_bar.xml:13
        "com.oplus.systemui.statusbar.widget.StatClock",
        // reverse/decoded/oneplus/res/layout/status_bar.xml:29
        "com.oplus.systemui.statusbar.widget.EndSideContentLayout",
        // reverse/decoded/oneplus/res/layout/keyguard_status_bar.xml:7
        "com.oplus.systemui.statusbar.widget.KeyguardEndSideContentLayout",
        // reverse/decoded/oneplus/res/layout/oplus_qs_simple_header.xml:2
        "com.oplus.systemui.separate.OplusQSSimpleHeader",
        // reverse/decoded/xiaomi/res/layout/system_icons.xml:2
        "com.android.systemui.statusbar.views.MiuiStatusBatteryContainer",
        // reverse/decoded/xiaomi/res/layout/system_icons.xml:4
        "com.android.systemui.statusbar.views.MiuiStatusIconContainer",
        // reverse/decoded/vivo/res/layout/system_icons.xml:5
        "com.vivo.systemui.battery.VivoBatteryMeterView",
        // reverse/decoded/honor/res/layout/hw_status_bar_battery.xml:2
        "com.android.systemui.battery.HwStatusBarBatteryView",
        // reverse/decoded/nothing/res/layout/status_bar.xml:5
        "com.nothing.systemui.statusbar.widgets.NTStatusBarContentExt",
        // reverse/decoded/samsung/res/layout/status_bar.xml:29
        "com.android.systemui.statusbar.phone.IndicatorGardenMaxWidthLinearLayout",
        // reverse/decoded/samsung/res/layout/system_icons.xml:4
        "com.android.systemui.statusbar.phone.StatusIconContainer",
        // reverse/decoded/samsung/res/layout/system_icons.xml:5
        "com.android.systemui.battery.BatteryMeterView"
    )

    /** Evidence-backed ids from design a.2/b.4. These are names, never numeric resource values. */
    private val PROBE_IDS = listOf(
        "system_icons",
        "system_icon_area",
        "statusIcons",
        "battery",
        "battery_icon_view",
        "system_icons_container",
        "oplus_qs_tile_icon_bg",
        "oplus_background_mask",
        "oplus_fake_clock_container",
        "vivo_qs_status_icons",
        "mobile_combo_dual",
        "mobile_group_slot1",
        "mobile_group_slot2",
        "mobile_type_slot1",
        "mobile_signal_slot1",
        "network_traffic_holder_start",
        "network_traffic_holder_center",
        "network_traffic_holder_end",
        "status_bar_end_side_content"
    )

    private fun parseMarker(marker: String, classes: MutableSet<String>, ids: MutableSet<String>) {
        if (marker.isBlank()) return
        for (token in marker.split('+')) {
            when {
                token.startsWith("class:") -> {
                    val fqcn = token.removePrefix("class:")
                    if (fqcn.isNotBlank()) {
                        classes += fqcn
                        classes += fqcn.substringAfterLast('.')
                    }
                }
                token.startsWith("id:") -> {
                    val id = token.removePrefix("id:")
                    if (id.isNotBlank()) ids += id
                }
            }
        }
    }
}
