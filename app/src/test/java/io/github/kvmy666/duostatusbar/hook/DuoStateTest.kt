package io.github.kvmy666.duostatusbar.hook

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * R36b-L2: one process-wide [DuoState] source.
 *
 * The tests are deliberately split between the real production read path (Robolectric's sticky
 * `ACTION_BATTERY_CHANGED`, so M7 is proven on the code that ships) and a fake [Sources] seam for the
 * platform reads the JVM cannot provide (Wi-Fi, cellular, telephony generation). The source pins at
 * the bottom are the M6/M12 guard: the class must reuse [WifiReader]/[CellReader]/[SignalMapping] and
 * `DeviceStateReader`, never its own thresholds and never a ringer path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DuoStateTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `M7 sticky battery seeds 43 not the old 100 default`() {
        sendStickyBattery(level = 43, plugged = true, status = BatteryManager.BATTERY_STATUS_CHARGING)
        val state = DuoState(context, log = {})
        try {
            state.start()
            val visual = state.currentVisual()
            assertTrue("the charging visual must be on", visual.charging)
            // DuoMapping hides the digits while the bolt owns the gap; the level still drives the
            // level geometry and the charging tint, which is what this seed gate pins.
            assertEquals(
                RingGeometry.batteryLineStart(43),
                visual.batteryLineStart,
                0f
            )
            val closed = RingGeometry.gapClosed(charging = true, showPercent = true)
            assertEquals(RingGeometry.trimLeft(43, true, closed), visual.trimLeftEnd, 0f)
            assertEquals(RingGeometry.trimRight(43, true, closed), visual.trimRightEnd, 0f)
            assertEquals(
                "the charging tint proves the level is charging",
                DuoMapping.GREEN_CHARGING,
                visual.tint
            )
            assertNotEquals(
                "there must be no 100 default behind the seed",
                RingGeometry.batteryLineStart(100),
                visual.batteryLineStart
            )

            // With the bolt switched off the same seed must surface the number itself.
            val shown = DuoState(context, DuoState.Settings(showCharging = false), log = {})
            try {
                shown.start()
                val withDigits = shown.currentVisual()
                assertEquals("43", withDigits.percentText.trim())
                assertEquals(DuoMapping.GREEN_CHARGING, withDigits.tint)
            } finally {
                shown.stop()
            }
        } finally {
            state.stop()
        }
    }

    @Test
    fun `the sticky seed is read through ACTION_BATTERY_CHANGED`() {
        val code = code("DuoState.kt")
        assertTrue(
            "the production path must ask the platform for the sticky battery broadcast",
            code.contains("Intent.ACTION_BATTERY_CHANGED")
        )
        assertTrue(
            "the sticky read must use registerReceiver(null, filter)",
            code.contains("registerReceiver(null")
        )
    }

    @Test
    fun `F8 fan-out delivers one instance to every subscriber`() {
        val sources = DuoTestSources().apply {
            seed = BatterySeed(43, plugged = true, status = BatteryManager.BATTERY_STATUS_CHARGING)
            wifi = WifiSample(
                rssi = -55, calc5 = 4, stockBars = 4, dots = 3,
                on = true, active = true, validated = true, source = "test"
            )
            cells = reading(dots = 4)
            generation = "5G"
        }
        val state = DuoState(context, sources = sources, log = {})
        state.start()
        try {
            val first = mutableListOf<DuoVisual>()
            val second = mutableListOf<DuoVisual>()
            val third = mutableListOf<DuoVisual>()
            val a = state.subscribe { first += it }
            val b = state.subscribe { second += it }
            val c = state.subscribe { third += it }
            first.clear()
            second.clear()
            third.clear()

            state.applyBattery(44, plugged = true, status = BatteryManager.BATTERY_STATUS_CHARGING)

            assertEquals(1, first.size)
            assertEquals(1, second.size)
            assertEquals(1, third.size)
            assertSame("one visual instance must fan out to every row", first[0], second[0])
            assertSame(first[0], third[0])
            assertSame("currentVisual is the dispatched instance", first[0], state.currentVisual())
            a.close()
            b.close()
            c.close()
        } finally {
            state.stop()
        }
    }

    @Test
    fun `wifi and cell reads map through DuoMapping`() {
        val sources = DuoTestSources().apply {
            seed = BatterySeed(43, plugged = false, status = 0)
            wifi = WifiSample(
                rssi = -55, calc5 = 4, stockBars = 4, dots = 2,
                on = true, active = true, validated = true, source = "test"
            )
            cells = reading(dots = 4)
            generation = "5G"
        }
        val state = DuoState(context, sources = sources, log = {})
        state.start()
        try {
            val wifi = state.currentVisual()
            assertEquals(2, wifi.wifiLevel)
            assertEquals(4, wifi.cellLevel)
            assertEquals(DuoMapping.MIDDLE_WIFI, wifi.middleMode)
            assertEquals(1f, wifi.cell4Opacity, 0f)

            // Wi-Fi off hands the slot to the generation, exactly as DuoMapping decides it.
            sources.wifi = WifiSample(
                rssi = -127, calc5 = 0, stockBars = 0, dots = 0,
                on = false, active = false, validated = false, source = "off"
            )
            state.refresh()
            val cell = state.currentVisual()
            assertEquals(DuoMapping.MIDDLE_NETWORK, cell.middleMode)
            assertEquals("5G", cell.networkText)
        } finally {
            state.stop()
        }
    }

    @Test
    fun `changing only DND emits exactly one update`() {
        val sources = DuoTestSources().apply {
            seed = BatterySeed(43, plugged = false, status = 0)
            cells = reading(dots = 4)
        }
        val state = DuoState(context, sources = sources, log = {})
        state.start()
        try {
            var updates = 0
            val token = state.subscribe { updates++ }
            updates = 0 // drop the immediate delivery

            state.applyDnd(true)
            assertEquals("one real DND change is one update", 1, updates)
            assertEquals(DuoMapping.MIDDLE_DND, state.currentVisual().middleMode)

            state.applyDnd(true)
            assertEquals("an unchanged DND value is not a second update", 1, updates)
            token.close()
        } finally {
            state.stop()
        }
    }

    @Test
    fun `DND goes through DeviceStateReader, never a ringer path`() {
        val code = code("DuoState.kt")
        assertTrue(
            "DND must reuse DeviceStateReader.isDndOn",
            code.contains("DeviceStateReader.isDndOn")
        )
        assertFalse("a silenced ringer is not DND", code.contains("RINGER_MODE"))
        assertFalse("no AudioManager ringer path", code.contains("AudioManager"))
        // The pure boundary itself: silent/all is off, a real zen filter is on.
        assertFalse(DeviceStateReader.interruptionFilterIsDnd(NotificationManager.INTERRUPTION_FILTER_ALL))
        assertTrue(DeviceStateReader.interruptionFilterIsDnd(NotificationManager.INTERRUPTION_FILTER_PRIORITY))
    }

    @Test
    fun `the readers are reused, not re-invented`() {
        val code = code("DuoState.kt")
        assertTrue("Wi-Fi must reuse WifiReader.sample", code.contains("WifiReader.sample"))
        assertTrue("cell must reuse CellReader.read", code.contains("CellReader.read"))
        assertTrue("the SIM choice must reuse SignalMapping.selectCell", code.contains("SignalMapping.selectCell"))
        assertTrue("the generation must reuse CellReader.networkGeneration", code.contains("CellReader.networkGeneration"))
        assertFalse("no fixed RSSI threshold may live here", code.contains("-70"))
        assertFalse("no fixed RSSI threshold may live here", code.contains("-80"))
        assertFalse("no hand-rolled RSSI comparison", Regex("""rssi\s*>""").containsMatchIn(code))
    }

    @Test
    fun `start registers every action and stop unregisters`() {
        val sources = DuoTestSources().apply {
            seed = BatterySeed(43, plugged = false, status = 0)
            cells = reading(dots = 4)
        }
        val state = DuoState(context, sources = sources, log = {})
        state.start()
        try {
            assertTrue("start must register", sources.registered)
            val filter = sources.lastFilter ?: error("no filter captured")
            for (action in EXPECTED_ACTIONS) {
                assertTrue("missing receiver action $action", filter.hasAction(action))
            }

            var updates = 0
            val token = state.subscribe { updates++ }
            updates = 0

            state.stop()
            assertTrue("stop must unregister", sources.unregistered)
            assertFalse(sources.registered)

            state.applyBattery(56, plugged = false, status = 0)
            assertEquals("no emission after stop", 0, updates)

            val late = mutableListOf<DuoVisual>()
            val lateToken = state.subscribe { late += it }
            assertEquals("a subscriber after stop still gets the current value", 1, late.size)
            assertSame(state.currentVisual(), late[0])
            lateToken.close()
            token.close()
        } finally {
            state.stop()
        }
    }

    @Test
    fun `battery is seeded before start so a pre-start subscriber sees the sticky level`() {
        val sources = DuoTestSources().apply {
            seed = BatterySeed(61, plugged = true, status = BatteryManager.BATTERY_STATUS_CHARGING)
            cells = reading(dots = 4)
        }
        val state = DuoState(context, sources = sources, log = {})
        try {
            assertFalse("the receiver must not be registered until start", sources.registered)
            val before = state.currentVisual()
            assertEquals(
                "the constructor must already carry the sticky level, not 0",
                RingGeometry.batteryLineStart(61),
                before.batteryLineStart,
                0f
            )
            assertEquals(shouldShowCharging(61, true, BatteryManager.BATTERY_STATUS_CHARGING), before.charging)
            assertTrue("a charging seed must show the charging visual", before.charging)
            assertNotEquals(
                "there must be no 0 default before start",
                RingGeometry.batteryLineStart(0),
                before.batteryLineStart
            )

            val delivered = mutableListOf<DuoVisual>()
            val token = state.subscribe { delivered += it }
            try {
                assertEquals("subscribe delivers the seeded visual immediately", 1, delivered.size)
                assertSame(before, delivered[0])
                assertEquals(RingGeometry.batteryLineStart(61), delivered[0].batteryLineStart, 0f)
                assertEquals(before.charging, delivered[0].charging)
            } finally {
                token.close()
            }
        } finally {
            state.stop()
        }
    }

    @Test
    fun `start is idempotent and stop unregisters exactly once`() {
        val sources = DuoTestSources().apply {
            seed = BatterySeed(61, plugged = false, status = 0)
            cells = reading(dots = 4)
        }
        val state = DuoState(context, sources = sources, log = {})
        try {
            state.start()
            state.start()
            assertEquals("two starts must register one receiver", 1, sources.registerCount)

            var updates = 0
            val token = state.subscribe { updates++ }
            updates = 0

            state.stop()
            state.stop()
            assertEquals("two stops must unregister once", 1, sources.unregisterCount)
            assertFalse(sources.registered)

            state.applyBattery(56, plugged = false, status = 0)
            assertEquals("no emission after stop", 0, updates)
            token.close()
        } finally {
            state.stop()
        }
    }

    @Test
    fun `updateSettings emits once and remaps the visual`() {
        val sources = DuoTestSources().apply {
            seed = BatterySeed(43, plugged = false, status = 0)
            cells = reading(dots = 4)
        }
        val state = DuoState(context, sources = sources, log = {})
        state.start()
        try {
            var updates = 0
            val token = state.subscribe { updates++ }
            updates = 0

            state.updateSettings(
                DuoState.Settings(showPercent = false, fgColor = DuoMapping.BLACK)
            )
            assertEquals("a settings change is one update", 1, updates)
            val visual = state.currentVisual()
            assertEquals(0f, visual.percentOpacity, 0f)
            assertEquals(DuoMapping.BLACK, visual.fgColor)

            state.updateSettings(
                DuoState.Settings(showPercent = false, fgColor = DuoMapping.BLACK)
            )
            assertEquals("an identical settings value is not another update", 1, updates)
            token.close()
        } finally {
            state.stop()
        }
    }

    @Test
    fun `a pre-start apply notifies an already subscribed subscriber`() {
        val sources = DuoTestSources().apply {
            seed = BatterySeed(43, plugged = false, status = 0)
            cells = reading(dots = 4)
        }
        val state = DuoState(context, sources = sources, log = {})
        try {
            assertFalse("the receiver must not be registered until start", sources.registered)
            val seen = mutableListOf<DuoVisual>()
            val token = state.subscribe { seen += it }
            seen.clear() // drop subscribe's immediate delivery

            state.applyBattery(57, plugged = false, status = 0)

            assertEquals("a pre-start change still reaches a subscribed row", 1, seen.size)
            assertSame("the dispatched instance is the current visual", state.currentVisual(), seen[0])
            token.close()
        } finally {
            state.stop()
        }
    }

    @Test
    fun `a failed registration is never unregistered`() {
        val sources = DuoTestSources().apply {
            seed = BatterySeed(43, plugged = false, status = 0)
            cells = reading(dots = 4)
            failRegister = true
        }
        val state = DuoState(context, sources = sources, log = {})
        try {
            state.start()
            assertEquals("start attempted the one registration", 1, sources.registerCount)
            assertFalse("a thrown registration must not mark the receiver registered", sources.registered)

            state.stop()
            assertEquals(
                "stop must not unregister a receiver that never registered",
                0,
                sources.unregisterCount
            )
            assertFalse(sources.unregistered)
        } finally {
            state.stop()
        }
    }

    private fun sendStickyBattery(level: Int, plugged: Boolean, status: Int) {
        val intent = Intent(Intent.ACTION_BATTERY_CHANGED).apply {
            putExtra(BatteryManager.EXTRA_SCALE, 100)
            putExtra(BatteryManager.EXTRA_LEVEL, level)
            putExtra(BatteryManager.EXTRA_PLUGGED, if (plugged) BatteryManager.BATTERY_PLUGGED_USB else 0)
            putExtra(BatteryManager.EXTRA_STATUS, status)
        }
        @Suppress("DEPRECATION")
        context.sendStickyBroadcast(intent)
    }

    private fun code(name: String): String = file(
        "src/main/java/io/github/kvmy666/duostatusbar/hook/$name"
    )

    private fun file(rel: String): String {
        val file = listOf(File(rel), File("app/$rel"), File("../$rel")).firstOrNull { it.isFile }
            ?: throw AssertionError("$rel not found from ${File(".").absolutePath}")
        return file.readText()
    }

    private companion object {
        val EXPECTED_ACTIONS = listOf(
            Intent.ACTION_BATTERY_CHANGED,
            android.os.PowerManager.ACTION_POWER_SAVE_MODE_CHANGED,
            Intent.ACTION_AIRPLANE_MODE_CHANGED,
            NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED,
            android.net.wifi.WifiManager.RSSI_CHANGED_ACTION,
            android.net.wifi.WifiManager.WIFI_STATE_CHANGED_ACTION,
            android.net.ConnectivityManager.CONNECTIVITY_ACTION,
            "android.intent.action.SERVICE_STATE",
            "android.intent.action.ANY_DATA_STATE"
        )

        fun reading(dots: Int): CellReading = CellReading(
            samples = emptyList(),
            count = 5,
            defaultRaw = dots,
            defaultMaxIndex = 4,
            defaultDots = dots,
            defaultSub = -1,
            defaultSrc = SignalMapping.SRC_DEFAULT,
            airplane = false
        )
    }
}

/**
 * The fake platform behind [DuoState] for the reads Robolectric cannot supply. Everything defaults to
 * unreadable/neutral, and every method records whether the real receiver was registered.
 */
internal class DuoTestSources : Sources {
    var seed: BatterySeed? = null
    var wifi: WifiSample = WifiSample(
        rssi = -127, calc5 = 0, stockBars = 0, dots = 0,
        on = true, active = true, validated = true, source = "test"
    )
    var cells: CellReading = CellReading(
        samples = emptyList(),
        count = 5,
        defaultRaw = 0,
        defaultMaxIndex = 4,
        defaultDots = 0,
        defaultSub = -1,
        defaultSrc = SignalMapping.SRC_DEFAULT,
        airplane = false
    )
    var generation: String = ""
    var saver: Boolean = false
    var airplane: Boolean = false
    var dnd: Boolean = false
    var registered: Boolean = false
    var unregistered: Boolean = false
    var registerCount: Int = 0
    var unregisterCount: Int = 0
    var failRegister: Boolean = false
    var lastFilter: IntentFilter? = null

    override fun stickyBattery(context: Context): BatterySeed? = seed
    override fun isPowerSaveOn(context: Context): Boolean = saver
    override fun isAirplaneOn(context: Context): Boolean = airplane
    override fun isDndOn(context: Context): Boolean = dnd
    override fun wifiSample(
        context: Context,
        currentLevel: Int,
        currentOn: Boolean,
        currentActive: Boolean,
        currentValidated: Boolean
    ): WifiSample = wifi

    override fun cellRead(context: Context, airplane: Boolean, fallbackDots: Int): CellReading = cells
    override fun networkGeneration(
        context: Context,
        airplane: Boolean,
        samples: List<CellSample>,
        defaultSub: Int,
        current: String
    ): String = generation

    override fun registerReceiver(context: Context, receiver: BroadcastReceiver, filter: IntentFilter) {
        registerCount++
        if (failRegister) throw IllegalStateException("register boom")
        registered = true
        lastFilter = filter
    }

    override fun unregisterReceiver(context: Context, receiver: BroadcastReceiver) {
        unregisterCount++
        registered = false
        unregistered = true
    }
}
