package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.ProcessIdentity
import io.github.kvmy666.duostatusbar.settings.DuoPrefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

/**
 * R26-R10: one immutable settings snapshot per apply, and "provider unreachable" never becomes
 * [ModuleSettings.DEFAULT]/stage 0 (C11).
 *
 * The first group pins [DuoGuard.resolveSnapshot], [DuoGuard.resolveRefresh] and
 * [DuoGuard.overrideSnapshot] purely. The session group drives the real [DuoGuard.session] through the
 * injectable [SettingsReader], so the read-once / last-good / monotonic behaviour is tested at the seam
 * that production uses, not only in the pure resolver. The last test touches `Settings.Global` (install
 * id / epoch), which is why the class runs under Robolectric.
 *
 * Evidence (outside this worktree at `/home/abdulkarim/duoStatusBar/.pm/evidence`):
 *  - u1130/duo-report-20261129-200423/module-log.txt:50-67 — repeated
 *    `settings provider unreachable (attempt n/5)` and `stage 0`, then the bridge push and
 *    `settings read in 2 ms (rev 5019, portrait)` / `stage 2 (app settings rev 5019, enabled=true,
 *    engine=rive)`.
 *  - u1201/duo-report-20261201-045912-8035637925957783487/module-log.txt:48-50 — a successful
 *    `settings read in 3840 ms (rev 2, portrait)` followed by `stage 2`, then another read; the slow
 *    answer must survive a later outage.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsSessionTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        DuoGuard.resetForTest()
        ProcessIdentity.resetForTest()
        // Every install-id test starts with no shared id, exactly like a fresh module process.
        Settings.Global.putString(context.contentResolver, DuoPrefs.KEY_INSTALL_ID, "")
    }

    @After
    fun tearDown() {
        DuoGuard.resetForTest()
        ProcessIdentity.resetForTest()
    }

    // ---------------------------------------------------------------- fixtures

    /** A real enabled snapshot: Duo owns the bar with Rive, so the stage is [DuoGuard.RIVE]. */
    private fun enabled(revision: Long = 11L): ModuleSettings =
        ModuleSettings.DEFAULT.copy(enabled = true, useRive = true, revision = revision)

    private fun off(revision: Long = 12L): ModuleSettings =
        ModuleSettings.DEFAULT.copy(enabled = false, iosMode = false, revision = revision)

    private fun answer(
        settings: ModuleSettings,
        unreachable: Boolean = false,
        fromBridge: Boolean = false,
        wireSchema: Int = DuoPrefs.WIRE_SCHEMA,
        installId: String? = null,
        rejected: Boolean = false
    ): SettingsReadResult = SettingsReadResult(
        settings = settings,
        unreachable = unreachable,
        fromBridge = fromBridge,
        wireSchema = wireSchema,
        installId = installId,
        rejected = rejected
    )

    private fun readerFor(result: SettingsReadResult): SettingsReader = SettingsReader { result }

    private fun sequenceReader(vararg results: SettingsReadResult): SettingsReader {
        var index = 0
        return SettingsReader { results[index++] }
    }

    private fun provider(read: ModuleSettings, previous: SettingsSnapshot? = null): SettingsSnapshot =
        DuoGuard.resolveSnapshot(
            previous = previous,
            read = read,
            unreachable = false,
            fromBridge = false,
            iosAvailable = false
        )

    private fun session(
        reader: SettingsReader,
        override: Int? = null,
        epoch: String = ""
    ): SettingsSnapshot =
        DuoGuard(context).session(iosAvailable = false, reader = reader, override = override, epoch = epoch)

    // ---------------------------------------------------------------- pure resolution

    @Test
    fun `u1130 200423 gated-off sequence keeps the last good snapshot across five unreachable reads`() {
        var snapshot = provider(enabled(revision = 11L))
        assertEquals(DuoGuard.RIVE, snapshot.stage)
        assertEquals(SettingsSource.PROVIDER, snapshot.source)
        assertTrue(snapshot.authoritative)

        repeat(5) { attempt ->
            snapshot = DuoGuard.resolveSnapshot(
                previous = snapshot,
                read = ModuleSettings.DEFAULT,
                unreachable = true,
                fromBridge = false,
                iosAvailable = false
            )
            assertEquals("attempt $attempt must keep stage 2", DuoGuard.RIVE, snapshot.stage)
            assertEquals(SettingsSource.LAST_GOOD, snapshot.source)
            assertTrue(snapshot.unreachable)
            assertTrue("the module stays enabled", snapshot.settings!!.enabled)
            assertEquals(11L, snapshot.revision)
            assertNotEquals(ModuleSettings.DEFAULT, snapshot.settings)
        }

        snapshot = DuoGuard.resolveSnapshot(
            previous = snapshot,
            read = enabled(revision = 12L),
            unreachable = false,
            fromBridge = true,
            iosAvailable = false
        )
        assertEquals(SettingsSource.BRIDGE, snapshot.source)
        assertFalse(snapshot.unreachable)
        assertEquals(DuoGuard.RIVE, snapshot.stage)
        assertEquals(12L, snapshot.revision)
    }

    @Test
    fun `u1201 045912 slow successful read then unreachable keeps the first settings and stage`() {
        val slowButGood = enabled(revision = 21L)
        val first = provider(slowButGood)
        assertEquals(DuoGuard.RIVE, first.stage)

        val second = DuoGuard.resolveSnapshot(
            previous = first,
            read = ModuleSettings.DEFAULT,
            unreachable = true,
            fromBridge = false,
            iosAvailable = false
        )
        assertSame(slowButGood, second.settings)
        assertEquals(first.stage, second.stage)
        assertEquals(SettingsSource.LAST_GOOD, second.source)
        assertNotEquals(ModuleSettings.DEFAULT, second.settings)
    }

    @Test
    fun `an authoritative off from the provider is applied`() {
        val snapshot = provider(off(revision = 5L))

        assertEquals(DuoGuard.OFF, snapshot.stage)
        assertFalse(snapshot.settings!!.enabled)
        assertEquals(SettingsSource.PROVIDER, snapshot.source)
        assertTrue(snapshot.authoritative)
        assertFalse(snapshot.unreachable)
    }

    @Test
    fun `a bridge off is authoritative even while the provider is unreachable`() {
        val snapshot = DuoGuard.resolveSnapshot(
            previous = null,
            read = off(revision = 6L),
            unreachable = true,
            fromBridge = true,
            iosAvailable = false
        )

        assertEquals(DuoGuard.OFF, snapshot.stage)
        assertEquals(SettingsSource.BRIDGE, snapshot.source)
        assertFalse(snapshot.unreachable)
        assertTrue(snapshot.authoritative)
    }

    @Test
    fun `unreachable with no prior read waits instead of claiming an off`() {
        val snapshot = DuoGuard.resolveSnapshot(
            previous = null,
            read = ModuleSettings.DEFAULT,
            unreachable = true,
            fromBridge = false,
            iosAvailable = false
        )

        assertNull(snapshot.settings)
        assertEquals(SettingsSource.NONE, snapshot.source)
        assertEquals(DuoGuard.OFF, snapshot.stage)
        assertFalse(snapshot.authoritative)
        assertFalse(snapshot.usable)
        assertTrue(snapshot.unreachable)
        assertEquals(0L, snapshot.revision)
    }

    @Test
    fun `resolveRefresh keeps the previous settings for a NONE snapshot and applies a present one`() {
        val previous = enabled(revision = 31L)
        val none = DuoGuard.resolveSnapshot(
            previous = null,
            read = ModuleSettings.DEFAULT,
            unreachable = true,
            fromBridge = false,
            iosAvailable = false
        )
        assertSame(previous, DuoGuard.resolveRefresh(previous, none))

        val fresh = off(revision = 32L)
        assertSame(fresh, DuoGuard.resolveRefresh(previous, provider(fresh)))
    }

    @Test
    fun `override snapshot keeps the last good settings and revision while applying the stage`() {
        val lastGood = provider(enabled(revision = 41L))
        val overridden = DuoGuard.overrideSnapshot(lastGood, DuoGuard.ICONS_ONLY, iosAvailable = false)

        assertEquals(SettingsSource.ADB_OVERRIDE, overridden.source)
        assertEquals(DuoGuard.ICONS_ONLY, overridden.stage)
        assertSame(lastGood.settings, overridden.settings)
        assertEquals(41L, overridden.revision)
        assertFalse(overridden.unreachable)
        assertTrue(overridden.authoritative)
    }

    @Test
    fun `formatEpoch is pid colon activated-at colon generation`() {
        assertEquals("4242:1796000614725:3", DuoGuard.formatEpoch(4242, 1796000614725L, 3))
    }

    // ---------------------------------------------------------------- session (reader seam)

    @Test
    fun `u1130 200423 session keeps the last good across five unreachable reads and then takes the bridge`() {
        val reader = sequenceReader(
            answer(enabled(revision = 11L)),
            answer(ModuleSettings.DEFAULT, unreachable = true),
            answer(ModuleSettings.DEFAULT, unreachable = true),
            answer(ModuleSettings.DEFAULT, unreachable = true),
            answer(ModuleSettings.DEFAULT, unreachable = true),
            answer(ModuleSettings.DEFAULT, unreachable = true),
            answer(enabled(revision = 12L), unreachable = true, fromBridge = true)
        )

        var snapshot = session(reader)
        assertEquals(SettingsSource.PROVIDER, snapshot.source)
        assertEquals(DuoGuard.RIVE, snapshot.stage)

        repeat(5) {
            snapshot = session(reader)
            assertEquals(DuoGuard.RIVE, snapshot.stage)
            assertEquals(SettingsSource.LAST_GOOD, snapshot.source)
            assertTrue(snapshot.unreachable)
            assertTrue(snapshot.settings!!.enabled)
            assertEquals(11L, snapshot.revision)
            assertNotEquals(ModuleSettings.DEFAULT, snapshot.settings)
        }

        snapshot = session(reader)
        assertEquals(SettingsSource.BRIDGE, snapshot.source)
        assertFalse(snapshot.unreachable)
        assertEquals(DuoGuard.RIVE, snapshot.stage)
        assertEquals(12L, snapshot.revision)
    }

    @Test
    fun `u1201 045912 session keeps the slow successful answer when the next read is unreachable`() {
        val slowButGood = enabled(revision = 21L)
        val reader = sequenceReader(
            answer(slowButGood),
            answer(ModuleSettings.DEFAULT, unreachable = true)
        )

        val first = session(reader)
        assertEquals(DuoGuard.RIVE, first.stage)
        assertEquals(SettingsSource.PROVIDER, first.source)

        val second = session(reader)
        assertEquals(SettingsSource.LAST_GOOD, second.source)
        assertSame(slowButGood, second.settings)
        assertEquals(first.stage, second.stage)
        assertNotEquals(ModuleSettings.DEFAULT, second.settings)
    }

    @Test
    fun `session applies an authoritative off read`() {
        assertEquals(
            SettingsSource.PROVIDER,
            session(readerFor(answer(enabled(revision = 11L)))).source
        )

        val offSnapshot = session(readerFor(answer(off(revision = 12L))))
        assertEquals(SettingsSource.PROVIDER, offSnapshot.source)
        assertEquals(DuoGuard.OFF, offSnapshot.stage)
        assertTrue(offSnapshot.authoritative)
        assertFalse(offSnapshot.unreachable)
        assertFalse(offSnapshot.settings!!.enabled)
    }

    @Test
    fun `session treats a bridge off as an authoritative answer`() {
        val snapshot = session(
            readerFor(answer(off(revision = 6L), unreachable = true, fromBridge = true))
        )
        assertEquals(SettingsSource.BRIDGE, snapshot.source)
        assertEquals(DuoGuard.OFF, snapshot.stage)
        assertTrue(snapshot.authoritative)
        assertFalse(snapshot.unreachable)
    }

    @Test
    fun `session with no prior answer and an unreachable read keeps waiting`() {
        val reader = readerFor(answer(ModuleSettings.DEFAULT, unreachable = true))

        val first = session(reader)
        assertNull(first.settings)
        assertEquals(SettingsSource.NONE, first.source)
        assertEquals(DuoGuard.OFF, first.stage)
        assertFalse(first.authoritative)
        assertFalse(first.usable)
        assertTrue(first.unreachable)

        val second = session(reader)
        assertNull(second.settings)
        assertEquals(SettingsSource.NONE, second.source)
        assertEquals(DuoGuard.OFF, second.stage)
        assertFalse(second.authoritative)
    }

    @Test
    fun `session override never reads and keeps the last good settings and revision`() {
        val good = enabled(revision = 9L)
        session(readerFor(answer(good)))

        var calls = 0
        val counting = SettingsReader { calls++; answer(off(revision = 99L)) }
        val snapshot = session(counting, override = DuoGuard.RIVE)

        assertEquals("the override must not read", 0, calls)
        assertEquals(SettingsSource.ADB_OVERRIDE, snapshot.source)
        assertEquals(DuoGuard.RIVE, snapshot.stage)
        assertEquals(good, snapshot.settings)
        assertEquals(9L, snapshot.revision)
    }

    @Test
    fun `a reinstalled app at revision 1 replaces an older revision 50 last good`() {
        // App data clear / reinstall: the provider legitimately restarts at revision 1 while the previous
        // install's revision 50 is still last-good. The fresh authoritative answer must become last-good
        // too, or the next outage resurrects the old install's enabled settings. C11-safe means "serve the
        // latest good answer", not "serve the highest revision".
        val oldInstall = enabled(revision = 50L)
        session(readerFor(answer(oldInstall)))

        val reinstalled = off(revision = 1L)
        val applied = session(readerFor(answer(reinstalled)))
        val appliedSettings = applied.settings!!
        assertEquals(SettingsSource.PROVIDER, applied.source)
        assertEquals(DuoGuard.OFF, applied.stage)
        assertEquals(1L, appliedSettings.revision)
        assertTrue(applied.authoritative)
        assertFalse(appliedSettings.enabled)

        val unreachable = session(readerFor(answer(ModuleSettings.DEFAULT, unreachable = true)))
        val keptSettings = unreachable.settings!!
        assertEquals(SettingsSource.LAST_GOOD, unreachable.source)
        assertEquals(1L, unreachable.revision)
        assertEquals(1L, keptSettings.revision)
        assertFalse("the old install must not resurrect", keptSettings.enabled)
    }

    @Test
    fun `every session calls the reader exactly once`() {
        var calls = 0
        val reader = SettingsReader { calls++; answer(enabled(revision = 42L)) }

        val snapshot = session(reader)

        assertEquals(1, calls)
        assertEquals(42L, snapshot.revision)
        assertEquals(SettingsSource.PROVIDER, snapshot.source)
    }

    // ---------------------------------------------------------------- R27 cross-lane wiring

    @Test
    fun `u1130 200423 five unreachable reads never choose a teardown and the bridge restores authority`() {
        val reader = sequenceReader(
            answer(enabled(revision = 11L)),
            answer(ModuleSettings.DEFAULT, unreachable = true),
            answer(ModuleSettings.DEFAULT, unreachable = true),
            answer(ModuleSettings.DEFAULT, unreachable = true),
            answer(ModuleSettings.DEFAULT, unreachable = true),
            answer(ModuleSettings.DEFAULT, unreachable = true),
            answer(enabled(revision = 12L), unreachable = true, fromBridge = true)
        )

        var snap = session(reader)
        assertEquals(SettingsSource.PROVIDER, snap.source)
        assertEquals(DuoGuard.RIVE, snap.stage)

        repeat(5) { attempt ->
            snap = session(reader)
            assertEquals("attempt $attempt", SettingsSource.LAST_GOOD, snap.source)
            assertEquals("the stage stays last-good", DuoGuard.RIVE, snap.stage)
            assertFalse(snap.authoritative)
            val action = settingsApplyAction(
                stage = snap.stage,
                stageFromAdbOverride = snap.override != null,
                providerUnreachable = snap.unreachable,
                servedFromBridge = snap.source == SettingsSource.BRIDGE,
                hasElement = true,
                iosLive = false,
                authoritative = snap.authoritative
            )
            assertNotEquals("an outage must never tear the live element down", SettingsApplyAction.TEARDOWN, action)
            assertEquals(SettingsApplyAction.REFRESH, action)
        }

        snap = session(reader)
        assertEquals(SettingsSource.BRIDGE, snap.source)
        assertTrue(snap.authoritative)
        assertEquals(DuoGuard.RIVE, snap.stage)
        assertEquals(12L, snap.revision)
    }

    @Test
    fun `a rejected snapshot is non-authoritative, stage OFF and keeps the last good untouched`() {
        val good = session(readerFor(answer(enabled(revision = 11L))))
        assertEquals(SettingsSource.PROVIDER, good.source)

        val rejected = session(
            readerFor(
                answer(
                    ModuleSettings.DEFAULT,
                    wireSchema = DuoPrefs.WIRE_SCHEMA + 1,
                    rejected = true
                )
            )
        )
        assertEquals(SettingsSource.REJECTED, rejected.source)
        assertNull(rejected.settings)
        assertEquals(DuoGuard.OFF, rejected.stage)
        assertFalse(rejected.authoritative)
        assertEquals(DuoPrefs.WIRE_SCHEMA + 1, rejected.wireSchema)

        // The last good snapshot was not replaced by the rejection.
        val outage = session(readerFor(answer(ModuleSettings.DEFAULT, unreachable = true)))
        assertEquals(SettingsSource.LAST_GOOD, outage.source)
        assertEquals(11L, outage.revision)
        assertTrue(outage.settings!!.enabled)
    }

    // ---------------------------------------------------------------- install id / epoch

    @Test
    fun `noteLoaded does not generate an install id before the first authoritative session`() {
        assertEquals("", Settings.Global.getString(context.contentResolver, DuoPrefs.KEY_INSTALL_ID))

        DuoGuard(context).noteLoaded()

        assertEquals(
            "loading must not write a new id before the app's first answer is adopted",
            "",
            Settings.Global.getString(context.contentResolver, DuoPrefs.KEY_INSTALL_ID)
        )
    }

    @Test
    fun `an authoritative session adopts the provider install id when the global is absent`() {
        val providerId = UUID.randomUUID().toString()

        val snap = session(readerFor(answer(enabled(revision = 11L), installId = providerId)))

        assertEquals(providerId, snap.installId)
        assertEquals(
            "the module must share the app's id instead of generating a second one",
            providerId,
            Settings.Global.getString(context.contentResolver, DuoPrefs.KEY_INSTALL_ID)
        )
        assertEquals(providerId, DuoGuard(context).installId())
    }

    @Test
    fun `a valid global install id is never overwritten by the provider id`() {
        val globalId = UUID.randomUUID().toString()
        val providerId = UUID.randomUUID().toString()
        Settings.Global.putString(context.contentResolver, DuoPrefs.KEY_INSTALL_ID, globalId)

        val snap = session(readerFor(answer(enabled(revision = 11L), installId = providerId)))

        assertEquals(globalId, snap.installId)
        assertEquals(
            globalId,
            Settings.Global.getString(context.contentResolver, DuoPrefs.KEY_INSTALL_ID)
        )
    }

    @Test
    fun `session carries epoch and install through LAST_GOOD and ADB_OVERRIDE`() {
        val providerId = UUID.randomUUID().toString()
        val reader = sequenceReader(
            answer(enabled(revision = 11L), installId = providerId),
            answer(ModuleSettings.DEFAULT, unreachable = true)
        )

        val first = session(reader, epoch = "100:200:1")
        assertEquals(providerId, first.installId)
        assertEquals("100:200:1", first.epoch)

        val lastGood = session(reader, epoch = "100:200:1")
        assertEquals(SettingsSource.LAST_GOOD, lastGood.source)
        assertEquals(providerId, lastGood.installId)
        assertEquals("100:200:1", lastGood.epoch)

        val overridden = session(
            readerFor(answer(enabled(revision = 99L))),
            override = DuoGuard.RIVE,
            epoch = "100:200:2"
        )
        assertEquals(SettingsSource.ADB_OVERRIDE, overridden.source)
        assertEquals(providerId, overridden.installId)
        assertEquals("the settings' epoch survives an override", "100:200:1", overridden.epoch)
    }

    @Test
    fun `the settings apply path reads one session and no provider directly`() {
        val code = hookSource("DuoHook.kt")
        val start = code.indexOf("private val settingsApply = Runnable")
        assertTrue("settingsApply not found", start >= 0)
        val end = code.indexOf("\n    private fun scheduleSettingsReread", start)
        assertTrue("settingsApply end not found", end > start)
        val block = code.substring(start, end)

        assertEquals("exactly one session per apply", 1, Regex("guard\\.session\\(").findAll(block).count())
        assertEquals(0, Regex("DuoSettingsClient\\.read\\(").findAll(block).count())
        assertEquals(0, Regex("guard\\.stage\\(").findAll(block).count())
        assertEquals(0, Regex("guard\\.override\\(").findAll(block).count())
    }

    @Test
    fun `a refused v3 enter stops the feature set before any v3 call`() {
        val code = hookSource("DuoHook.kt")
        val starts = Regex("if \\(!proof\\.built\\) \\{").findAll(code)
            .map { it.range.first }
            .toList()
        assertEquals("both v3 beta branches must handle a refused enter", 2, starts.size)

        for (start in starts) {
            // R34/B4: settingsApply's refusal now lives in a local function, so it returns from that
            // function; the boot branch still returns from the guard. Either way the refusal ends the
            // branch before any v3 call.
            val end = Regex("\\breturn(?:@guard)?\\b").find(code, start)?.range?.first
                ?: throw AssertionError("a refusal must return from its branch")
            assertTrue("a refusal must return from the apply/boot guard", end > start)
            val branch = code.substring(start, end)
            assertTrue("the stale runtime must be dropped: $branch", branch.contains("v3 = null"))
            assertTrue(
                "the live status must stop claiming v3: $branch",
                branch.contains("IosV3Status.active = false")
            )
            assertTrue(
                "the committed features must be stopped, not IOS: $branch",
                branch.contains(".stopped()")
            )
            assertFalse("no v3 method may run after a refusal: $branch", branch.contains("v3?."))
        }

        // applySettings already runs the attach pass; the beta branches must not attach a second time.
        assertEquals(
            "only v3Attach may call attachPass directly",
            1,
            Regex("v3\\?\\.attachPass\\(\\)").findAll(code).count()
        )
    }

    @Test
    fun `a LAST_GOOD or NONE snapshot keeps the applied settings`() {
        val appliedSettings = enabled(revision = 11L)
        val providerSnap = DuoGuard.resolveSnapshot(
            previous = null,
            read = appliedSettings,
            unreachable = false,
            fromBridge = false,
            iosAvailable = false
        )
        assertEquals(appliedSettings, providerSnap.settings)

        val lastGood = DuoGuard.resolveSnapshot(
            previous = providerSnap,
            read = ModuleSettings.DEFAULT,
            unreachable = true,
            fromBridge = false,
            iosAvailable = false
        )
        assertEquals(SettingsSource.LAST_GOOD, lastGood.source)
        assertEquals("a LAST_GOOD snapshot keeps the applied settings", appliedSettings, lastGood.settings)
        assertNotEquals("a LAST_GOOD snapshot must not reset to DEFAULT", ModuleSettings.DEFAULT, lastGood.settings)

        val none = DuoGuard.resolveSnapshot(
            previous = null,
            read = ModuleSettings.DEFAULT,
            unreachable = true,
            fromBridge = false,
            iosAvailable = false
        )
        assertEquals(SettingsSource.NONE, none.source)
        assertEquals(
            "a NONE snapshot keeps the settings already in force",
            appliedSettings,
            DuoGuard.resolveRefresh(appliedSettings, none)
        )
    }

    @Test
    fun `install id is a stable UUID and epoch has the pid colon time colon generation shape`() {
        ProcessIdentity.forceForTest("com.android.systemui", 4242)
        val guard = DuoGuard(context)

        val first = guard.installId()
        assertTrue("install id must be a real UUID: $first", UUID_SHAPE.matches(first))
        assertEquals("the second call returns the cached id", first, guard.installId())

        val epoch = guard.epoch(1796000614725L, 3)
        assertEquals("4242:1796000614725:3", epoch)
        assertTrue(
            "epoch must be pid:activatedAt:generation: $epoch",
            Regex("^[0-9]+:[0-9]+:[0-9]+$").matches(epoch)
        )
    }

    /** Reads a main-source file from the test working directory or its parents. */
    private fun hookSource(name: String): String {
        val rel = "src/main/java/io/github/kvmy666/duostatusbar/hook/$name"
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("$name not found from ${File(".").absolutePath}")
        return file.readText()
    }

    private companion object {
        /** The same strict UUID shape the guard accepts; intentionally not weakened. */
        val UUID_SHAPE =
            Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
    }
}
