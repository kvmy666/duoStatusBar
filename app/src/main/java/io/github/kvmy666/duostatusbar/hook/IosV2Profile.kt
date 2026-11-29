package io.github.kvmy666.duostatusbar.hook

import io.github.kvmy666.duostatusbar.hook.rom.CapabilityTable

/**
 * How iOS mode is delivered on the current ROM.
 *
 * [V2] is the only iOS route: the system-native resource engine + battery hook. There is no pre-R7
 * host fallback any more; [NONE] is not iOS mode at all. The route is pure so the matrix is
 * unit-tested instead of being discovered on a device.
 */
internal enum class IosRoute { NONE, V2 }

/**
 * R4: the class family that owns the battery icon on a v2 family.
 *
 * The resource engine covers both families, but the battery is a separate owner: OxygenOS uses the
 * measured Oplus `StatBatteryMeterView`/`BatteryViewBinder`, Samsung uses the AOSP-shaped
 * `BatteryMeterView`. A hook from the other owner must never count, or Samsung would appear
 * installed after only the (absent) Oplus probe and the route would pick a battery that never binds.
 */
internal enum class IosBatteryOwner { OPLUS, AOSP }

/**
 * The families the R7 v2 engine covers.
 *
 * Family ids are exactly the ones [io.github.kvmy666.duostatusbar.hook.rom.RomAdapter] uses.
 * OxygenOS is the measured reference (resource map + Oplus battery owner). Samsung has the
 * resource map and the AOSP battery owner, but its runtime is unverified. ColorOS/realme is a
 * non-measured Oplus family: it reuses the measured Oplus resource names and battery owner, and the
 * route is only deliverable when the Oplus battery constructor hook actually installs. Unresolved
 * resource names/binders there stay stock with the existing per-piece miss/coverage logs. Every other
 * family keeps the stock bar, and its resource table is dormant (R13).
 */
internal object IosV2Profile {

    /**
     * The resource engine owns Wi-Fi/cell/type replacement only on these families.
     *
     * R20 M1: the table is the owner; this wrapper keeps the historical call sites and their exact
     * boolean answer. Every other family is DORMANT (R13) measured data, not unsupported hardware: its
     * resource table is kept so a later route flip needs no new evidence, but no live route activates it.
     */
    fun engineFamily(id: String): Boolean = CapabilityTable.legacyGate(id, "engine")

    /** The battery hook is needed whenever the engine is (one owner per icon). */
    fun batteryFamily(id: String): Boolean = CapabilityTable.legacyGate(id, "battery")

    /**
     * R4: the single battery owner per family, or null when iOS battery mode is not delivered there.
     * OxygenOS and ColorOS/realme -> the measured Oplus view/binder; Samsung -> the AOSP
     * `BatteryMeterView`.
     *
     * R20 M1: the capability table names the battery owner `IMAGE`, which is the drawn-image owner, not
     * the OPLUS/AOSP constructor split this function decides. The route/install gates therefore stay
     * on the old owner split: it is the freeze-safe rule and changing owner terms here would change
     * which hook satisfies the family.
     */
    fun batteryOwner(id: String): IosBatteryOwner? = when (id) {
        "oxygenos", "coloros" -> IosBatteryOwner.OPLUS
        "samsung" -> IosBatteryOwner.AOSP
        else -> null
    }

    /**
     * R17D: ColorOS must prove the Oplus `BatteryViewBinder` too, not just the battery view; OxygenOS
     * keeps its measured view-only rule. A view hook alone leaves ColorOS's binder free to push its own
     * drawable back, so the family is only installed when both parts really hooked.
     */
    fun requiresOplusBinder(id: String): Boolean = id == "coloros"

    /**
     * R4: true only when the family's **own** battery owner installed. A constructor hook from the
     * other family never satisfies this family (the R4 rule: Samsung with only the Oplus hook is off).
     *
     * R17D: an Oplus family that [requiresOplusBinder] (ColorOS) also needs the Oplus binder hook;
     * OxygenOS keeps its measured view-only rule and the default `true` keeps old call sites unchanged.
     */
    fun batteryOwnerInstalled(
        id: String,
        oplusHooked: Boolean,
        aospHooked: Boolean,
        oplusBinderHooked: Boolean = true
    ): Boolean = when (batteryOwner(id)) {
        IosBatteryOwner.OPLUS -> oplusHooked && (!requiresOplusBinder(id) || oplusBinderHooked)
        IosBatteryOwner.AOSP -> aospHooked
        null -> false
    }

    /**
     * R4/R8: the two-SIM cluster is a measured Oplus binder. ColorOS/realme shares the same Oplus
     * binder classes as OxygenOS; every hook is guarded and logs a per-piece miss when a class is
     * absent, so the stock bar is kept.
     */
    fun stackedFamily(id: String): Boolean = CapabilityTable.legacyGate(id, "stacked")

    /**
     * R4/R8: the hide-extras leaves are measured Oplus binders. ColorOS/realme shares the same Oplus
     * binder classes as OxygenOS; every hook is guarded and logs a per-piece miss when a class is
     * absent, so the stock bar is kept.
     */
    fun extrasFamily(id: String): Boolean = CapabilityTable.legacyGate(id, "extras")

    /**
     * R4: the route-unavailable battery line.
     *
     * OxygenOS keeps the 2.1.1 string byte-for-byte (`v2 missing class=IosBatteryV2 - stock bar
     * kept`); every other family names its own missing owner so Samsung reports `aosp`, not the
     * generic any-class wording.
     */
    fun unavailableBatteryLine(id: String): String =
        if (id == "oxygenos") {
            "v2 missing class=IosBatteryV2 - stock bar kept"
        } else {
            val owner = batteryOwner(id)?.name?.lowercase() ?: "none"
            "v2 missing battery owner=$owner - stock bar kept"
        }

    /** Data-type placement (OxygenOS `mobile_type` child) is measured only here. */
    fun typePlacementFamily(id: String): Boolean = CapabilityTable.legacyGate(id, "type")

    /**
     * The order path is enabled only on OxygenOS, where the swap is measured. Samsung exposes the same
     * `StatusBarIconList`/`StatusIconContainer` class names but the permutation is UNVERIFIED there;
     * ColorOS is UNVERIFIED too, and enabling it could desynchronise slot/view indices. Every other
     * family keeps stock order.
     */
    fun orderFamily(id: String): Boolean = CapabilityTable.legacyGate(id, "order")
}

/**
 * The single route decision for iOS mode.
 *
 * V2 requires iOS mode, a covered family, and **both** process-wide hooks installed. Anything else
 * that is iOS mode is unsupported, so the stock bar is kept and the route is [IosRoute.NONE];
 * iOS off is [IosRoute.NONE] too.
 */
internal fun iosRoute(
    iosRuntime: Boolean,
    familyId: String,
    engineInstalled: Boolean,
    batteryInstalled: Boolean
): IosRoute = when {
    !iosRuntime -> IosRoute.NONE
    CapabilityTable.legacyGate(familyId, "engine") && engineInstalled && batteryInstalled ->
        IosRoute.V2
    else -> IosRoute.NONE
}
