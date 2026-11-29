package io.github.kvmy666.duostatusbar.hook.rom

import android.content.Context
import io.github.kvmy666.duostatusbar.L

/**
 * R20 M0: the additive shadow log for the capability engine.
 *
 * OxygenOS is the frozen reference, so every line here is suppressed for it: M0 must add zero lines
 * to the CPH2747 dump. A non-OxygenOS family gets exactly two lines — `rom family:` (which the dump
 * also embeds directly) and `capability:` (which the hook records once per process).
 */
internal object CapabilityLog {

    @Volatile
    private var cached: FamilySelection? = null

    /** `rom family: id=... marker=... score=...`, or null on the OxygenOS fast path. */
    fun romFamilyLine(family: String, selection: FamilySelection): String? {
        if (CapabilityTable.isFastPath(family)) return null
        val detected = if (selection.family != family) " detected=${selection.family}" else ""
        return "rom family: id=$family marker=${selection.marker} score=${selection.score}$detected"
    }

    /** `capability: family=... engine=...`, or null for OxygenOS/a blank id. */
    fun capabilityLine(family: String): String? {
        if (family.isBlank() || CapabilityTable.isFastPath(family)) return null
        val ios = CapabilityTable.forFamily(family).ios
        fun status(id: String): String = ios[id]?.status?.name ?: "UNKNOWN"
        return buildString {
            append("capability: family=").append(family)
            append(" engine=").append(status("engine"))
            append(" wifi=").append(status("wifi"))
            append(" cell=").append(status("cell"))
            append(" label=").append(status("label"))
            append(" battery=").append(status("battery"))
            append(" stacked=").append(status("stacked"))
            append(" order=").append(status("order"))
            append(" extras=").append(status("extras"))
            append(" clock=").append(status("clock"))
        }
    }

    /** Both shadow lines, filtered for OxygenOS; a non-OxygenOS family always yields exactly two. */
    fun logLines(family: String, selection: FamilySelection): List<String> =
        listOfNotNull(romFamilyLine(family, selection), capabilityLine(family))

    /**
     * Records the shadow capability line once per process. Returns immediately for OxygenOS without
     * probing, so the reference dump stays byte-identical.
     */
    fun record(context: Context, rom: RomAdapter) {
        if (CapabilityTable.isFastPath(rom.id)) return
        try {
            selectionFor(context, rom)
            L.i(capabilityLine(rom.id) ?: return)
        } catch (_: Throwable) {
            // A missing shadow line must never affect attach.
        }
    }

    /** The cached selection, or a one-shot probe (OxygenOS never probes). */
    fun selectionFor(context: Context, rom: RomAdapter): FamilySelection {
        if (CapabilityTable.isFastPath(rom.id)) return FamilyMarker.fastSelection(rom)
        cached?.let { return it }
        return synchronized(this) {
            cached ?: try {
                FamilyMarker.select(FamilyMarker.probe(context, rom), FamilyMarker.deviceFacts())
                    .also { cached = it }
            } catch (_: Throwable) {
                FamilySelection(rom.id, "fallback", 0).also { cached = it }
            }
        }
    }

    /** Clears the per-process cache; test seam only. */
    fun resetForTest() {
        cached = null
    }
}
