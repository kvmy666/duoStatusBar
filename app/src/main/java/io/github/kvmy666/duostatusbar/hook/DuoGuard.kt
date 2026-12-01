package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.provider.Settings
import io.github.kvmy666.duostatusbar.L
import io.github.kvmy666.duostatusbar.ProcessIdentity
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import java.util.UUID

/**
 * Where one [SettingsSnapshot] came from.
 *
 * [PROVIDER] and [BRIDGE] are both *authoritative answers* from the app (the bridge is an answer that
 * arrived over the broadcast when the provider could not be queried, not an outage). [ADB_OVERRIDE] is
 * the developer kill switch, which wins without asking the app. [LAST_GOOD] means the provider could
 * not be reached, so the previous authoritative settings are kept. [NONE] means no authoritative answer
 * has ever been read, so the caller must wait rather than decide the module is off.
 */
internal enum class SettingsSource {
    PROVIDER,
    BRIDGE,
    ADB_OVERRIDE,
    LAST_GOOD,
    NONE
}

/**
 * One immutable settings decision per apply, so a bar cannot read half of one revision and half of the
 * next. Callers inspect [source] instead of inferring intent from a bare stage number.
 *
 * [settings] is null **only** when no authoritative answer was ever read ([SettingsSource.NONE]); it is
 * never [ModuleSettings.DEFAULT] used as a stand-in for "unreachable" (C11).
 */
internal data class SettingsSnapshot(
    val settings: ModuleSettings?,
    val stage: Int,
    val override: Int?,
    val source: SettingsSource,
    val unreachable: Boolean,
    val revision: Long
) {
    /** True when the app or adb actually answered, as opposed to keeping a stale/last-good value. */
    val authoritative: Boolean
        get() = source == SettingsSource.PROVIDER ||
            source == SettingsSource.BRIDGE ||
            source == SettingsSource.ADB_OVERRIDE

    /** True when this snapshot carries settings a caller may apply. */
    val usable: Boolean get() = settings != null
}

/**
 * One provider/bridge answer: the settings **and** the two flags that describe how they were obtained,
 * captured together. Passing this through a seam means `session()` never has to consult the client's
 * mutable globals after the fact and cannot mix an answer with a later read's flags.
 */
internal data class SettingsReadResult(
    val settings: ModuleSettings,
    val unreachable: Boolean,
    val fromBridge: Boolean
)

/** The read seam behind [DuoGuard.session]; the default wraps [DuoSettingsClient.read]. */
internal fun interface SettingsReader {
    fun read(context: Context): SettingsReadResult
}

/**
 * The safety valve for a failure that `try`/`catch` cannot reach.
 *
 * Everything in this module is guarded, but the first Phase 3 attempt proved the limit of that: Rive's
 * native renderer died with a SIGSEGV, and a native signal tears the process down before any Kotlin
 * `catch` runs. SystemUI then restarted, ran the same code, and looped. No in-process handler can fix
 * that, so the protection lives outside the process — in two `Settings.Global` entries, which is the
 * store that actually works here:
 *
 *     duo_statusbar_stage           0 = off (default), 1 = icons only, 2 = icons + Rive
 *     duo_statusbar_rive_attempts   written *before* Rive is created, cleared after it survives
 *
 * Control, no root and no app needed:
 *
 *     adb shell settings put global duo_statusbar_stage 1   # icons only  (no native code at all)
 *     adb shell settings put global duo_statusbar_stage 2   # icons + Rive
 *     adb shell settings put global duo_statusbar_stage 0   # off
 *     adb shell settings put global duo_statusbar_rive_attempts 0   # clear the crash breaker
 *
 * Why not a file: the first version used files under SystemUI's own data dir, and the device refused it
 * from every direction — the module (running as SystemUI's uid) may write there, but `su -c` cannot, so
 * *I* could not enable or disable the module from a shell; root is `u:r:ksu:s0` with SELinux enforcing
 * and `ls /data/user_de/0/com.android.systemui` is denied outright. A gate nobody can operate is not a
 * safety valve. Settings have neither problem: adb writes them with no permission, `Settings.Global`
 * reads are unrestricted, and SystemUI already holds `WRITE_SECURE_SETTINGS` (verified `granted=true` on
 * the device), so the module can write the counter back.
 *
 * Off is the default, so a freshly installed build does nothing at all until `stage` says otherwise.
 * And if Rive dies twice the counter says so and stage 2 is refused — one boot is enough to stop a loop.
 *
 * The stage can also come from the user's settings in the app (over the provider, because a normal app
 * cannot write global settings). Precedence is in [stage]: an explicit `duo_statusbar_stage` wins, then the
 * app's settings, then off — so adb always has the last word and the app cannot quietly re-enable something
 * that was switched off for diagnosis.
 */
internal class DuoGuard(private val context: Context) {

    /** The exact command that turns the full element on; logged so nobody has to guess. */
    val enableHint: String = "adb shell settings put global $KEY_STAGE $RIVE"

    /**
     * The stage that is actually in force, resolved in this order:
     *
     *   1. `Settings.Global` `duo_statusbar_stage` **when present** (0/1/2). This is the developer override
     *      and the kill switch: `adb shell settings put global duo_statusbar_stage 0` must always be able to
     *      switch the module off no matter what the app's settings say.
     *   2. otherwise the user's settings from the app (`enabled` + `useRive`).
     *   3. otherwise off.
     *
     * The app cannot write global settings (no `WRITE_SECURE_SETTINGS` for a normal app), which is why the
     * user path arrives over the provider instead — see `settings/DuoPrefs.kt`.
     *
     * This is now the stage half of [session]; callers that also need to know whether the value was an
     * authoritative answer or a kept last-good snapshot must call [session] instead.
     */
    fun stage(iosAvailable: Boolean = IosAvailability.effective()): Int =
        session(iosAvailable).stage

    /**
     * One immutable settings snapshot per apply (R26-R10).
     *
     * The reader is called **exactly once**, then [resolveSnapshot] decides in one place. An unreachable
     * provider never becomes [ModuleSettings.DEFAULT] or stage 0 when a good snapshot exists: the previous
     * authoritative settings are kept with [SettingsSource.LAST_GOOD] (C11 — "unreachable" is not "off").
     * Only an authoritative answer replaces the process last-good (the latest observed one wins, whatever
     * its revision); an adb override never reads the provider and never overwrites it.
     *
     * The read result carries the settings and the two flags together ([SettingsReadResult]), so the
     * decision cannot mix one read's settings with another read's `unreachable`/`fromBridge` state. The
     * default reader still has to read the client's two process-wide flags immediately after the one
     * read; the truly atomic fix is a `DuoSettingsClient.readResult()` that returns all three (lane-2
     * request below). The process last-good read→resolve→write is guarded by [lastGoodLock], so every
     * `session()` caller shares one serialised owner; the existing production reads are on the main thread,
     * where the client's flags cannot be overwritten mid-session by this module.
     *
     * [reader] is injectable for tests; [override] defaults to the live `Settings.Global` value and is
     * injectable so the "override never reads the provider" rule is testable without touching global
     * settings.
     */
    fun session(
        iosAvailable: Boolean = IosAvailability.effective(),
        reader: SettingsReader = defaultReader,
        override: Int? = globalStage()
    ): SettingsSnapshot {
        if (override != null) {
            // One owner decision: the override is fed through featureSetFor, exactly like the runtime.
            L.i("stage $override (adb override)")
            // An override never reads the provider, and it must not replace the last authoritative
            // snapshot: turning the override back off must let the real settings reappear.
            val previous = synchronized(lastGoodLock) { lastGood }
            return overrideSnapshot(previous, override, iosAvailable)
        }

        val read = reader.read(context)
        // Read the previous snapshot, resolve and update under one lock: two bars applying at once can no
        // longer lose each other's authoritative answer, so the latest observed authoritative answer
        // always wins. The revision is deliberately NOT compared: after an app data clear/reinstall the
        // provider legitimately returns revision 1, and keeping an older revision 50 last-good would make
        // the next outage resurrect the previous install (the opposite of C11-safe). The remaining race is
        // an external DuoSettingsClient.read() overwriting its process-wide flags mid-session; lane 2's
        // readResult() removes it, and production will run one main-thread session per apply.
        val resolved = synchronized(lastGoodLock) {
            val previous = lastGood
            val snapshot = resolveSnapshot(
                previous = previous,
                read = read.settings,
                unreachable = read.unreachable,
                fromBridge = read.fromBridge,
                iosAvailable = iosAvailable
            )
            if (snapshot.authoritative) {
                lastGood = snapshot
            }
            snapshot
        }

        if (!resolved.authoritative) {
            // Exactly one warning per process, whichever outage state we are in first (C11).
            when (resolved.source) {
                SettingsSource.LAST_GOOD -> if (settingsWarningLogged.compareAndSet(false, true)) {
                    L.w("settings unreachable - keeping last good snapshot (rev ${resolved.revision})")
                }
                SettingsSource.NONE -> if (settingsWarningLogged.compareAndSet(false, true)) {
                    L.w("no settings yet - waiting for the provider/bridge")
                }
                else -> Unit
            }
        }

        if (resolved.authoritative) {
            val settings = resolved.settings
            if (settings != null) {
                if (effectiveIosMode(settings.iosMode, iosAvailable)) {
                    L.i("stage ${resolved.stage} (iOS mode on - Duo element off)")
                } else {
                    L.i("stage ${resolved.stage} (app settings rev ${settings.revision}, enabled=${settings.enabled}, engine=${settings.engineMode})")
                }
            }
        }
        return resolved
    }

    /**
     * The adb/developer override in force (0/1/2), or null when absent. Exposed for the diagnostic dump so
     * a report can tell "the module is off" from "an override is pinning it off" without adb access.
     */
    fun override(): Int? = globalStage()

    /** The adb/developer override, or null when it has not been set (absent means "ask the app"). */
    private fun globalStage(): Int? = try {
        Settings.Global.getInt(context.contentResolver, KEY_STAGE, ABSENT).let { value ->
            if (value == ABSENT) null else if (value in OFF..RIVE) value else null
        }
    } catch (t: Throwable) {
        L.w("stage override unreadable (${t.javaClass.simpleName}) - using app settings")
        null
    }

    /**
     * False once Rive has died often enough that we stop trying. Checked before every Rive creation,
     * which is what breaks the loop: the mark is written *before* the crash, so a death count that never
     * gets cleared makes the next boot stop instead of repeating it.
     */
    fun riveAllowed(): Boolean {
        // Once this process has already created a Rive view and is still alive to ask again, the risk
        // has been taken: a native fault would have killed the process with it. The count is per process
        // *by design* ([noteRiveAttempt]), so the later bars must not be blocked by the first bar's own
        // attempt. They were: the main bar raised the counter to MAX, and the keyguard bar and the shade
        // header then fell back to Canvas in the same process (measured on OxygenOS 16), so the lock
        // screen drew a different element than the home bar with no visible reason.
        val attempted = notedThisProcess.get()
        val attempts = attempts()
        val age = lastAttemptAgeMs()
        if (shouldAllowRive(attempts, attempted, age)) {
            // A full count that allowed through is a *stale* count, not a live crash loop, so clear it:
            // the breaker is a crash-loop guard, not a life sentence (the old code blocked forever).
            if (!attempted && attempts >= MAX_ATTEMPTS) {
                L.i("Rive attempts stale (${age / 1000}s old) - clearing the breaker and trying Rive again")
                clearRiveAttempts()
            }
            return true
        }
        L.w("Rive refused: $attempts failed attempts recorded - clear with: adb shell settings put global $KEY_ATTEMPTS 0")
        return false
    }

    /** How many Rive process deaths are recorded (the crash breaker's counter). */
    fun attempts(): Int = try {
        Settings.Global.getInt(context.contentResolver, KEY_ATTEMPTS, 0)
    } catch (_: Throwable) {
        0
    }

    /** How long ago the last attempt was recorded; [Long.MAX_VALUE] when there is no timestamp. */
    private fun lastAttemptAgeMs(): Long = try {
        val at = Settings.Global.getLong(context.contentResolver, KEY_ATTEMPT_AT, 0L)
        if (at <= 0L) Long.MAX_VALUE else System.currentTimeMillis() - at
    } catch (_: Throwable) {
        Long.MAX_VALUE
    }

    /**
     * Call immediately before handing the .riv to Rive: a crash after this point is counted.
     *
     * Counted once per process, not once per view. There are three status bars now (main, keyguard,
     * shade header) and each gets an element, so counting creations tripped the breaker at two and
     * dropped every bar to Canvas. A crash takes the whole process with it, so the risk has been taken
     * the moment the first view is created - the later ones add nothing to count.
     */
    fun noteRiveAttempt() {
        if (!notedThisProcess.compareAndSet(false, true)) return
        put(KEY_ATTEMPTS, attempts() + 1)
        putLong(KEY_ATTEMPT_AT, System.currentTimeMillis())
    }

    /** Call once the drawing has survived its first seconds: the counter only ever counts deaths. */
    fun clearRiveAttempts() {
        put(KEY_ATTEMPTS, 0)
        putLong(KEY_ATTEMPT_AT, 0L)
    }

    /** Set once per process; see [noteRiveAttempt]. */
    private val notedThisProcess = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Records that the module's code actually ran inside SystemUI, with the wall-clock time.
     *
     * Written as early as possible — before the stage gate — because the app's diagnostics can otherwise
     * not tell the two failure modes apart: "LSPosed never injected the module" and "the module ran but is
     * switched off". A normal app can read `Settings.Global`, so the settings screen can say which one it
     * is instead of showing a blank report.
     */
    fun noteLoaded() {
        putLong(KEY_LAST_LOAD, System.currentTimeMillis())
        noteHeartbeat()
        // Materialise the shared install id now so an app report can read the same global value later.
        // The id is opaque and is never logged; it must never be derived from ANDROID_ID/serial/IMEI.
        try {
            installId()
        } catch (_: Throwable) {
            // A report key is not a status-bar dependency - never propagate.
        }
    }

    /**
     * The stable, opaque install id shared with the app through `Settings.Global`.
     *
     * The app owns the report, but both sides must name the same install. This reads the global value,
     * accepts it only when it is a real UUID, and otherwise generates one and writes it **once per
     * process**. It is deliberately random: building it from `ANDROID_ID`, a serial or an IMEI would make
     * it a stable device identifier instead of an opaque report key.
     */
    fun installId(): String {
        cachedInstallId?.let { return it }
        synchronized(installIdLock) {
            cachedInstallId?.let { return it }
            val existing = try {
                Settings.Global.getString(context.contentResolver, DuoPrefs.KEY_INSTALL_ID)
            } catch (_: Throwable) {
                null
            }
            val id = if (existing != null && UUID_SHAPE.matches(existing)) {
                existing
            } else {
                UUID.randomUUID().toString().also { generated ->
                    try {
                        Settings.Global.putString(context.contentResolver, DuoPrefs.KEY_INSTALL_ID, generated)
                    } catch (_: Throwable) {
                        // Losing the write only means a later process may generate its own id; never throw.
                    }
                }
            }
            cachedInstallId = id
            return id
        }
    }

    /**
     * The stable epoch for the iOS counters: this process, the moment it was activated, and how many
     * times it has been (re)activated. A counter value is only comparable inside the same epoch, so a
     * process restart or a re-activation cannot inherit a stale count.
     */
    fun epoch(activatedAtMs: Long, generation: Int): String =
        formatEpoch(ProcessIdentity.pid(), activatedAtMs, generation)

    /**
     * Updates the "the module is running right now" stamp. [noteLoaded] writes it once at load; the
     * process-wide loop in `DuoHook.start` keeps it fresh in every owner/stage while the process lives.
     * The app reads it to tell "the module is gone" (just unscoped and System UI restarted) from "the
     * module is here and healthy" — without it, a report taken after unscoping shipped the *previous*
     * run's dump and status and looked like it had loaded fine.
     */
    fun noteHeartbeat() {
        putLong(KEY_HEARTBEAT, System.currentTimeMillis())
    }

    private fun put(key: String, value: Int) {
        try {
            Settings.Global.putInt(context.contentResolver, key, value)
        } catch (t: Throwable) {
            // Losing the counter costs the breaker, not the status bar - so never propagate.
            L.w("guard write $key=$value: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun putLong(key: String, value: Long) {
        try {
            Settings.Global.putLong(context.contentResolver, key, value)
        } catch (t: Throwable) {
            L.w("guard write $key=$value: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    companion object {
        private const val TAG = "DuoSB"
        const val OFF = 0
        const val ICONS_ONLY = 1
        const val RIVE = 2
        const val KEY_STAGE = "duo_statusbar_stage"
        const val KEY_ATTEMPTS = "duo_statusbar_rive_attempts"

        /** Wall-clock ms of the last Rive attempt, so the breaker can recognise a stale count. */
        const val KEY_ATTEMPT_AT = "duo_statusbar_rive_attempt_at"

        /** Wall-clock ms of the last time the module ran inside SystemUI; 0 means it never has. */
        const val KEY_LAST_LOAD = "duo_statusbar_last_load"

        /** Wall-clock ms the module last proved it is alive; refreshed by the DuoHook process loop. */
        const val KEY_HEARTBEAT = "duo_statusbar_heartbeat"
        /** How many *processes* may die to Rive before it is given up on. */
        private const val MAX_ATTEMPTS = 2

        /**
         * How long a full attempt count stays armed. A crash loop retries inside this window and stays
         * blocked; a device that has been healthy longer than this re-arms Rive on its next start.
         */
        private const val CRASH_WINDOW_MS = 120_000L

        /** Sentinel for "the user never set an override": `getInt` cannot return null, so it needs one. */
        private const val ABSENT = -1

        /** The previous authoritative snapshot, kept across reads inside this process. C11. */
        @Volatile
        private var lastGood: SettingsSnapshot? = null

        /** Owner of the last-good read→resolve→write; the @Volatile copy is only a fast companion. */
        private val lastGoodLock = Any()

        /**
         * One settings warning per process, shared by both outage states: LAST_GOOD keeps the bar alive,
         * NONE means there is nothing to apply yet. One latch, so an outage cannot flood the log and the
         * two messages can never both fire.
         */
        private val settingsWarningLogged = java.util.concurrent.atomic.AtomicBoolean(false)

        /**
         * The default read seam.
         *
         * [DuoSettingsClient.read] returns the settings and publishes `providerUnreachable`/
         * `servedFromBridge` as process-wide fields. Reading them immediately after the one read is the
         * best that can be done from this side; a truly atomic answer needs the client to return all
         * three together.
         *
         * TODO(lane 2 request): add `DuoSettingsClient.readResult(): SettingsReadResult` (or an equivalent
         * settings+flags return) and make this reader call it, so a concurrent read elsewhere cannot
         * overwrite the flags between the settings read and the flag reads. Until then, the production
         * read sites are on the main thread, and [session] still funnels every caller through one lock.
         */
        internal val defaultReader: SettingsReader = SettingsReader { ctx ->
            val settings = DuoSettingsClient.read(ctx)
            val fromBridge = DuoSettingsClient.servedFromBridge
            SettingsReadResult(
                settings = settings,
                unreachable = DuoSettingsClient.providerUnreachable && !fromBridge,
                fromBridge = fromBridge
            )
        }

        private val installIdLock = Any()

        /** The id is generated once per process at most, even when several bars ask for it. */
        @Volatile
        private var cachedInstallId: String? = null

        /** A real UUID and nothing else; the install id is opaque, never a device identifier. */
        private val UUID_SHAPE =
            Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

        /**
         * The one pure settings decision behind [session]. No Android calls, so the C11 contract is
         * unit-tested off the phone.
         *
         * Rules:
         *  - A provider answer, or a bridge answer, is authoritative: source PROVIDER/BRIDGE, stage from
         *    that settings value, `unreachable=false`, revision from the read.
         *  - An unreachable provider with a prior good snapshot keeps that snapshot (LAST_GOOD) and its
         *    revision, still `unreachable=true`; it never substitutes [ModuleSettings.DEFAULT].
         *  - An unreachable provider with no prior answer returns NONE with null settings, `usable=false`
         *    and stage OFF, so a caller waits instead of tearing the bar down.
         *
         * A bridge is an answer, not an outage: `fromBridge=true` is authoritative even if the raw
         * provider flag is set, because the session computes `unreachable = providerUnreachable &&
         * !servedFromBridge` in the first place.
         */
        internal fun resolveSnapshot(
            previous: SettingsSnapshot?,
            read: ModuleSettings,
            unreachable: Boolean,
            fromBridge: Boolean,
            iosAvailable: Boolean
        ): SettingsSnapshot {
            if (!unreachable || fromBridge) {
                return SettingsSnapshot(
                    settings = read,
                    stage = stageOf(featureSetFor(read, null, iosAvailable, false)),
                    override = null,
                    source = if (fromBridge) SettingsSource.BRIDGE else SettingsSource.PROVIDER,
                    unreachable = false,
                    revision = read.revision
                )
            }
            val lastGood = previous?.settings
            if (lastGood != null) {
                return SettingsSnapshot(
                    settings = lastGood,
                    stage = stageOf(featureSetFor(lastGood, null, iosAvailable, false)),
                    override = null,
                    source = SettingsSource.LAST_GOOD,
                    unreachable = true,
                    revision = previous.revision
                )
            }
            return SettingsSnapshot(
                settings = null,
                stage = OFF,
                override = null,
                source = SettingsSource.NONE,
                unreachable = true,
                revision = 0L
            )
        }

        /**
         * What a refresh should re-apply: the resolved snapshot when it carries settings, otherwise the
         * settings already in force. A NONE snapshot must not blank a live element (C11).
         */
        internal fun resolveRefresh(
            previous: ModuleSettings?,
            snapshot: SettingsSnapshot
        ): ModuleSettings? = snapshot.settings ?: previous

        /** The override snapshot: keeps the last authoritative settings/revision but applies the stage. */
        internal fun overrideSnapshot(
            previous: SettingsSnapshot?,
            override: Int,
            iosAvailable: Boolean
        ): SettingsSnapshot = SettingsSnapshot(
            settings = previous?.settings,
            stage = stageOf(featureSetFor(null, override, iosAvailable, false)),
            override = override,
            source = SettingsSource.ADB_OVERRIDE,
            unreachable = false,
            revision = previous?.revision ?: 0L
        )

        /** The stable epoch shape `pid:activatedAtMs:generation`, pure for tests. */
        internal fun formatEpoch(pid: Int, activatedAtMs: Long, generation: Int): String =
            "$pid:$activatedAtMs:$generation"

        /** Test seam: every test starts with no last-good snapshot, no warning latch and no cached id. */
        internal fun resetForTest() {
            synchronized(lastGoodLock) {
                lastGood = null
            }
            settingsWarningLogged.set(false)
            synchronized(installIdLock) {
                cachedInstallId = null
            }
        }

        /**
         * The iOS mode that may actually run in this build. A saved ON is ignored when the capability
         * seam says the drawing is unavailable, so it can never switch Duo off for a mode that would
         * draw nothing (rule 5). This build ships the drawing, so the default resolves ON.
         */
        internal fun effectiveIosMode(
            iosMode: Boolean,
            drawingReady: Boolean = true
        ): Boolean = iosMode && drawingReady

        /** The stage resolution actually used by [stage]: an unavailable iOS mode falls through to Duo. */
        internal fun resolvedStage(
            enabled: Boolean,
            iosMode: Boolean,
            engineMode: String,
            useRive: Boolean,
            drawingReady: Boolean = true
        ): Int = stageForSettings(enabled, iosMode, engineMode, useRive, drawingReady)

        /**
         * The pure resolution behind [stage], so the gate is unit-tested without a settings provider.
         *
         * It is the same one owner decision as the runtime: [featureSetFor] resolves the owner and the
         * renderer, and [stageOf] maps that to the three adb stages. There is no second matrix here.
         *
         * [iosAvailable] is the live [IosAvailability.effective] value; when it is false an iOS request
         * resolves to the Duo stage instead of OFF, so the bar keeps an owner (D13/D14).
         *
         * The adb override is resolved before this function is called, so an explicit
         * `duo_statusbar_stage` still wins (C10): override 2 with iOS mode on means Duo draws and iOS is
         * suppressed.
         */
        internal fun stageFor(
            enabled: Boolean,
            iosMode: Boolean,
            engineMode: String,
            useRive: Boolean,
            iosAvailable: Boolean = IosAvailability.effective()
        ): Int = stageForSettings(enabled, iosMode, engineMode, useRive, iosAvailable)

        private fun stageForSettings(
            enabled: Boolean,
            iosMode: Boolean,
            engineMode: String,
            useRive: Boolean,
            iosAvailable: Boolean
        ): Int {
            val settings = ModuleSettings.DEFAULT.copy(
                enabled = enabled,
                iosMode = iosMode,
                engineMode = engineMode,
                useRive = useRive
            )
            return stageOf(
                featureSetFor(
                    settings,
                    adbOverride = null,
                    iosDrawingReady = iosAvailable,
                    otherOrientationEnabled = false
                )
            )
        }

        /** The single owner/renderer -> stage mapping shared by [stage] and [stageFor]. */
        internal fun stageOf(features: FeatureSet): Int = when (features.owner) {
            BarOwner.NONE, BarOwner.IOS -> OFF
            BarOwner.DUO -> if (features.renderer == DuoRenderer.RIVE) RIVE else ICONS_ONLY
        }

        /**
         * The pure decision behind [riveAllowed], so the boundary is unit-tested off the phone: Rive is
         * allowed when this process has already taken the risk, or the counter has room, or the count is
         * old enough to be stale rather than a live crash loop.
         */
        fun shouldAllowRive(attempts: Int, attemptedThisProcess: Boolean, attemptAgeMs: Long): Boolean {
            if (attemptedThisProcess) return true
            if (attempts < MAX_ATTEMPTS) return true
            return attemptAgeMs > CRASH_WINDOW_MS
        }
    }
}
