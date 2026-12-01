package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.ProcessIdentity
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
        fromBridge: Boolean = false
    ): SettingsReadResult = SettingsReadResult(settings, unreachable, fromBridge)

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

    private fun session(reader: SettingsReader, override: Int? = null): SettingsSnapshot =
        DuoGuard(context).session(iosAvailable = false, reader = reader, override = override)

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

    // ---------------------------------------------------------------- install id / epoch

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

    private companion object {
        /** The same strict UUID shape the guard accepts; intentionally not weakened. */
        val UUID_SHAPE =
            Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
    }
}
