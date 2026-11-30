package io.github.kvmy666.duostatusbar.hook.rom

import android.content.Context
import android.os.Build

/**
 * The single resolver for "which ROM family is this" (R15).
 *
 * Before this the hook, the icon host and the diagnostic dump each assembled the same call by hand, so a
 * change to the inputs (a profile list, a marker read) could reach one path and not the others. The hook
 * keeps its pre-context fallback field (see `DuoHook.rom`) because no context exists that early; every
 * context-bound caller goes through [resolve].
 */
internal object RomResolver {

    /**
     * R17D: the markers read once at install time from the host SystemUI classloader.
     *
     * That loader is the only place the Oplus SystemUI classes are visible before a context exists. It
     * is recorded here so every context resolver (hook start, icon host, Diag, iOS report) merges the
     * same record: a context read that cannot repeat the marker must not contradict the family the
     * one-shot iOS hooks were installed for.
     */
    @Volatile
    private var installMarkers: RomMarkers = RomMarkers.UNKNOWN

    /**
     * R20 M2: the marker-first selection, computed once per process. `selectionResolved` distinguishes
     * "not computed yet" from "computed and deliberately null" (a probe failure keeps the legacy brand
     * adapter rather than guessing a family).
     */
    @Volatile
    private var selectionCache: FamilySelection? = null

    @Volatile
    private var selectionResolved: Boolean = false

    /**
     * R17D: records the install-time markers for every later [resolve] call.
     *
     * R20 M2: the probe seeds from the merged markers, so a resolve that ran before this call would
     * cache a selection computed without them. Drop the cache; the next resolve recomputes once.
     */
    fun noteInstallMarkers(markers: RomMarkers) {
        installMarkers = markers
        resetSelection()
    }

    fun resolve(context: Context): RomAdapter {
        val manufacturer = Build.MANUFACTURER.orEmpty()
        val brand = Build.BRAND.orEmpty()
        val product = Build.PRODUCT.orEmpty()
        val display = Build.DISPLAY.orEmpty()
        val api = Build.VERSION.SDK_INT
        val markers = mergeMarkers(RomMarkerSource.read(context), installMarkers)
        val profiles = RomProfiles.load(context)
        // The legacy adapter seeds the probe (its marker/container ids) and is also the result when the
        // probe proves nothing. It is computed without a selection so the probe has a stable input.
        val legacy = RomDetection.forThisRom(
            manufacturer, brand, product, display, profiles, api, markers
        )
        val selection = selectionFor(context, legacy)
        return RomDetection.forThisRom(
            manufacturer, brand, product, display, profiles, api, markers, selection
        )
    }

    /**
     * R20 M2: probe once per process and select the family from the marker vector.
     *
     * OxygenOS is never probed (its adapter is already proven and frozen). A probe that cannot see the
     * SystemUI classloader (the app process) yields no class evidence; that is treated as a probe
     * failure and returns `null`, so the legacy brand adapter is kept instead of a wrong family. The
     * module process sees the SystemUI loader and probes normally.
     */
    private fun selectionFor(context: Context, legacy: RomAdapter): FamilySelection? {
        if (CapabilityTable.isFastPath(legacy.id)) return null
        if (selectionResolved) return selectionCache
        synchronized(this) {
            if (!selectionResolved) {
                selectionCache = try {
                    selectionFromVector(FamilyMarker.probe(context, legacy), FamilyMarker.deviceFacts())
                } catch (_: Throwable) {
                    null
                }
                selectionResolved = true
            }
            return selectionCache
        }
    }

    /**
     * R25: a marker vector without SystemUI class evidence is a probe failure, not a family.
     *
     * An ids-only vector (the app process cannot see the SystemUI classloader) must keep the legacy
     * brand adapter instead of selecting AOSP over Samsung/HyperOS. `signatures` is never filled by
     * [FamilyMarker.probe], so only the measured classes can authorize a selection.
     */
    internal fun selectionFromVector(vector: MarkerVector, facts: DeviceFacts): FamilySelection? =
        if (vector.classes.isEmpty()) null else FamilyMarker.select(vector, facts)

    private fun resetSelection() = synchronized(this) {
        selectionResolved = false
        selectionCache = null
    }

    /** Clears the per-process selection cache; test seam only. */
    internal fun resetSelectionForTest() = resetSelection()

    /**
     * R17D: merges the context read with the install-time markers.
     *
     * The install marker only fills a context read that could not repeat it (blank [RomMarkers.oplusMarker]);
     * every other field, including a real context marker, is owned by the context read. The filled record
     * reports [RomMarkers.read] so the source/class it already carries can still prove non-MIUI, while a
     * marker alone (like the install-only UNKNOWN read) proves nothing about MIUI.
     */
    internal fun mergeMarkers(read: RomMarkers, install: RomMarkers): RomMarkers =
        if (read.oplusMarker.isBlank() && install.oplusMarker.isNotBlank()) {
            read.copy(oplusMarker = install.oplusMarker, read = true)
        } else {
            read
        }

    internal fun resolve(
        manufacturer: String,
        brand: String,
        product: String,
        display: String,
        api: Int,
        markers: RomMarkers,
        profiles: List<RomAdapter> = emptyList(),
        selection: FamilySelection? = null
    ): RomAdapter =
        RomDetection.forThisRom(
            manufacturer, brand, product, display, profiles, api, markers, selection
        )
}
