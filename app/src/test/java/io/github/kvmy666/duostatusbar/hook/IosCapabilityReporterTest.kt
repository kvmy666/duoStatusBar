package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.v3.IosV3Status
import io.github.kvmy666.duostatusbar.settings.IosCapability
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R6/D13/D14/R33: the module's capability report uses the shared [IosCapability] wire format, maps the
 * live owner/support/route truthfully (v3 is the only route), and does not churn `Settings.Global`
 * when nothing changed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosCapabilityReporterTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun features(owner: BarOwner): FeatureSet = FeatureSet(
        owner = owner,
        renderer = if (owner == BarOwner.DUO) DuoRenderer.RIVE else DuoRenderer.NONE,
        duo = emptySet(),
        shared = SharedHook.entries.toSet()
    )

    @Before
    fun setUp() {
        IosAvailability.resetForTest()
        IosCapabilityReporter.resetForTest()
        IosV3Status.reset()
        Settings.Global.putString(context.contentResolver, IosCapability.KEY, "")
    }

    @After
    fun tearDown() {
        IosV3Status.reset()
        IosAvailability.resetForTest()
    }

    @Test
    fun `the report uses the shared wire format and parses back`() {
        IosV3Status.active = true
        val capability = IosCapabilityReporter.capabilityFor(
            features = features(BarOwner.IOS),
            family = "oxygenos",
            revision = 42L,
            pid = 1234,
            at = 1_700_000_000_000L
        )

        assertEquals(
            "owner=ios family=oxygenos supported=true route=v3 rev=42 pid=1234 at=1700000000000",
            capability.format()
        )
        assertEquals(capability, IosCapability.parse(capability.format()))
    }

    @Test
    fun `owner supported and route follow the live owner and the v3 runtime`() {
        val inactive = IosCapabilityReporter.capabilityFor(
            features = features(BarOwner.DUO),
            family = "samsung",
            revision = 7L,
            pid = 9,
            at = 10L
        )
        assertEquals(IosCapability.OWNER_DUO, inactive.owner)
        // "supported" is deliverability, not ownership: a deliverable family stays supported while Duo owns.
        assertTrue(inactive.supported)
        assertEquals(IosCapability.ROUTE_NONE, inactive.route)

        IosV3Status.active = true
        val active = IosCapabilityReporter.capabilityFor(
            features = features(BarOwner.IOS),
            family = "oxygenos",
            revision = 8L,
            pid = 9,
            at = 10L
        )
        assertEquals(IosCapability.OWNER_IOS, active.owner)
        assertTrue(active.supported)
        assertEquals(IosCapability.ROUTE_V3, active.route)
    }

    @Test
    fun `owner ios with no live v3 reports route none and is not active`() {
        val capability = IosCapabilityReporter.capabilityFor(
            features = features(BarOwner.IOS),
            family = "oxygenos",
            revision = 3L,
            pid = 11,
            at = 12L
        )

        assertTrue(capability.supported)
        assertEquals(IosCapability.ROUTE_NONE, capability.route)
    }

    @Test
    fun `switching ios to duo and back keeps supported on a deliverable device`() {
        IosAvailability.resetForTest()
        IosV3Status.reset()

        val ios = IosCapabilityReporter.capabilityFor(features(BarOwner.IOS), "oxygenos", 1L)
        val duo = IosCapabilityReporter.capabilityFor(features(BarOwner.DUO), "oxygenos", 1L)
        val back = IosCapabilityReporter.capabilityFor(features(BarOwner.IOS), "oxygenos", 1L)

        assertTrue(ios.supported)
        assertTrue(duo.supported)
        assertTrue(back.supported)
        assertEquals(IosCapability.OWNER_IOS, ios.owner)
        assertEquals(IosCapability.OWNER_DUO, duo.owner)
        assertEquals(IosCapability.OWNER_IOS, back.owner)
    }

    @Test
    fun `a real refusal reports unsupported while owner and route stay truthful`() {
        IosAvailability.supported = false
        IosV3Status.active = true

        val refused = IosCapabilityReporter.capabilityFor(features(BarOwner.IOS), "oxygenos", 9L)

        assertFalse(refused.supported)
        assertEquals(IosCapability.OWNER_IOS, refused.owner)
        assertEquals(IosCapability.ROUTE_V3, refused.route)
    }

    @Test
    fun `an unknown family follows the availability seam`() {
        val unknown = IosCapabilityReporter.capabilityFor(features(BarOwner.DUO), "", 1L)
        assertTrue(unknown.supported)

        IosAvailability.supported = false
        val refused = IosCapabilityReporter.capabilityFor(features(BarOwner.DUO), "", 1L)
        assertFalse(refused.supported)
    }

    @Test
    fun `the de-dupe key ignores the wall clock and changes with real state`() {
        val original = IosCapabilityReporter.capabilityFor(
            features = features(BarOwner.DUO),
            family = "aosp",
            revision = 1L,
            supported = false,
            pid = 5,
            at = 100L
        )
        val later = original.copy(at = 200L)

        assertEquals(IosCapabilityReporter.stateKey(original), IosCapabilityReporter.stateKey(later))
        assertFalse(IosCapabilityReporter.shouldWrite(IosCapabilityReporter.stateKey(original), later))

        assertTrue(IosCapabilityReporter.shouldWrite(IosCapabilityReporter.stateKey(original), original.copy(supported = true)))
        assertTrue(IosCapabilityReporter.shouldWrite(IosCapabilityReporter.stateKey(original), original.copy(route = "v3")))
        assertTrue(IosCapabilityReporter.shouldWrite(IosCapabilityReporter.stateKey(original), original.copy(revision = 2L)))
        assertTrue(IosCapabilityReporter.shouldWrite(null, original))
    }

    @Test
    fun `an unchanged live state writes Global once`() {
        val before = Settings.Global.getString(context.contentResolver, IosCapability.KEY)

        IosCapabilityReporter.report(context, features(BarOwner.DUO), "aosp", 3L)
        val first = Settings.Global.getString(context.contentResolver, IosCapability.KEY)
        assertNotEquals(before, first)
        val parsed = IosCapability.parse(first)!!
        assertEquals(IosCapability.OWNER_DUO, parsed.owner)
        assertEquals("aosp", parsed.family)
        assertEquals(IosCapability.ROUTE_NONE, parsed.route)
        assertEquals(3L, parsed.revision)
        assertTrue(parsed.supported)

        // Overwrite with a marker: a second identical report must be a no-op (the marker survives).
        Settings.Global.putString(context.contentResolver, IosCapability.KEY, "marker")
        IosCapabilityReporter.report(context, features(BarOwner.DUO), "aosp", 3L)
        assertEquals("marker", Settings.Global.getString(context.contentResolver, IosCapability.KEY))
    }

    @Test
    fun `a samsung report carries the table pieces`() {
        IosCapabilityReporter.report(context, features(BarOwner.DUO), "samsung", 5L)

        val parsed = IosCapability.parse(
            Settings.Global.getString(context.contentResolver, IosCapability.KEY)
        )!!

        assertEquals("PARTIAL", parsed.pieces["engine"])
        assertEquals("UNSUPPORTED", parsed.pieces["stacked"])
        assertEquals(listOf("extras", "order", "stacked"), parsed.unsupportedPieces())
    }

    @Test
    fun `the frozen oxygenos family publishes no pieces but other families do`() {
        assertTrue(IosCapabilityReporter.piecesFor("oxygenos").isEmpty())
        // An OxygenOS alias resolves to the same frozen object; it must not reintroduce pieces.
        assertTrue(IosCapabilityReporter.piecesFor("oneplus").isEmpty())
        assertEquals("UNSUPPORTED", IosCapabilityReporter.piecesFor("samsung")["stacked"])
    }

    @Test
    fun `an oxygenos report keeps the old wire format without pieces`() {
        IosV3Status.active = true
        IosCapabilityReporter.report(context, features(BarOwner.IOS), "oxygenos", 6L)

        val raw = Settings.Global.getString(context.contentResolver, IosCapability.KEY)!!
        assertFalse("oxygenos report must stay byte-identical (no pieces=): $raw", raw.contains("pieces="))
        assertTrue(IosCapability.parse(raw)!!.pieces.isEmpty())
        assertEquals(IosCapability.ROUTE_V3, IosCapability.parse(raw)!!.route)
    }

    @Test
    fun `a piece status change changes the state key and rewrites`() {
        val base = IosCapabilityReporter.capabilityFor(
            features = features(BarOwner.DUO),
            family = "samsung",
            revision = 1L,
            supported = true,
            pid = 5,
            at = 100L,
            pieces = mapOf("stacked" to "UNSUPPORTED")
        )
        val changed = base.copy(pieces = mapOf("stacked" to "PARTIAL"))

        assertNotEquals(
            IosCapabilityReporter.stateKey(base),
            IosCapabilityReporter.stateKey(changed)
        )
        assertTrue(
            IosCapabilityReporter.shouldWrite(IosCapabilityReporter.stateKey(base), changed)
        )
    }

    @Test
    fun `entering v3 rewrites the report as the active route`() {
        IosCapabilityReporter.report(context, features(BarOwner.IOS), "oxygenos", 4L)
        val before = IosCapability.parse(
            Settings.Global.getString(context.contentResolver, IosCapability.KEY)
        )!!
        assertEquals(IosCapability.ROUTE_NONE, before.route)

        IosV3Status.active = true
        IosCapabilityReporter.report(context, features(BarOwner.IOS), "oxygenos", 4L)

        val parsed = IosCapability.parse(Settings.Global.getString(context.contentResolver, IosCapability.KEY))!!
        assertEquals(IosCapability.OWNER_IOS, parsed.owner)
        assertEquals(IosCapability.ROUTE_V3, parsed.route)
        assertTrue(parsed.supported)
    }
}
