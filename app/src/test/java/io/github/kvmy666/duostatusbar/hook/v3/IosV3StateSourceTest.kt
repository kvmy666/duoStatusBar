package io.github.kvmy666.duostatusbar.hook.v3

import android.content.Context
import android.os.BatteryManager
import android.telephony.TelephonyManager
import androidx.test.core.app.ApplicationProvider
import io.github.kvmy666.duostatusbar.hook.IosBatteryReading
import io.github.kvmy666.duostatusbar.hook.IosMapping
import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The source owns one gateway and fans a deduped state out to listeners.
 *
 * The fake gateway proves the source contract without touching Android broadcast internals:
 * start is idempotent, equal states do not notify, stop clears listeners, and a stopped source
 * ignores a late gateway trigger. The fixtures are the same measured report values as
 * [IosV3StateTest] (`.pm/evidence/u1129`, `.pm/evidence/u1130`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosV3StateSourceTest {

    private val direct = Executor { it.run() }

    private fun raw(level: Int = 100): IosV3Raw = IosV3Raw(
        battery = IosBatteryReading(level, plugged = true, status = BatteryManager.BATTERY_STATUS_CHARGING),
        powerSave = false,
        airplane = false,
        sims = listOf(
            IosV3RawSim(slot = 1, subId = 101, level = 4, service = IosV3Service.IN_SERVICE, dataSub = true)
        ),
        wifi = null,
        displayOverride = 0,
        dataNetworkType = TelephonyManager.NETWORK_TYPE_LTE,
        nrConnected = false,
        dataEnabled = true,
        tint = 0xFF000000.toInt()
    )

    private class FakeGateway(@Volatile var raw: IosV3Raw) : IosV3Gateway {
        var startCount = 0
        var stopCount = 0
        var callback: (() -> Unit)? = null

        override fun start(onChange: () -> Unit) {
            startCount++
            callback = onChange
            onChange()
        }

        override fun stop() {
            stopCount++
            callback = null
        }

        override fun read(): IosV3Raw = raw

        fun trigger() {
            callback?.invoke()
        }
    }

    private class ThrowingGateway(
        @Volatile var raw: IosV3Raw,
        private val throwOnStart: Boolean = false,
        private val throwOnStop: Boolean = false,
        private val throwOnRead: Boolean = false
    ) : IosV3Gateway {
        var startCount = 0
        var stopCount = 0
        var callback: (() -> Unit)? = null

        override fun start(onChange: () -> Unit) {
            startCount++
            if (throwOnStart) throw IllegalStateException("start failed")
            callback = onChange
        }

        override fun stop() {
            stopCount++
            callback = null
            if (throwOnStop) throw IllegalStateException("stop failed")
        }

        override fun read(): IosV3Raw {
            if (throwOnRead) throw IllegalStateException("read failed")
            return raw
        }

        fun trigger() {
            callback?.invoke()
        }
    }

    @Test
    fun `a throwing gateway start leaves the source stopped and silent`() {
        val gateway = ThrowingGateway(raw(), throwOnStart = true)
        val source = IosV3StateSource(gateway, IosV3Surface.HOME, IosMapping.FALLBACK_LOW_THRESHOLD, direct)
        var count = 0
        source.addListener { count++ }
        source.start()
        assertFalse(source.isStarted)
        assertEquals(0, count)
    }

    @Test
    fun `a throwing gateway stop still clears listeners and allows a second stop`() {
        val gateway = ThrowingGateway(raw(), throwOnStop = true)
        val source = IosV3StateSource(gateway, IosV3Surface.HOME, IosMapping.FALLBACK_LOW_THRESHOLD, direct)
        source.addListener { }
        source.start()
        source.stop()
        assertFalse(source.isStarted)
        assertEquals(0, source.listenerCount)
        source.stop()
        assertEquals(1, gateway.stopCount)
    }

    @Test
    fun `a throwing read on a trigger does not crash`() {
        val gateway = ThrowingGateway(raw(), throwOnRead = true)
        val source = IosV3StateSource(gateway, IosV3Surface.HOME, IosMapping.FALLBACK_LOW_THRESHOLD, direct)
        var count = 0
        source.addListener { count++ }
        source.start()
        assertEquals(0, count)
        gateway.trigger()
        assertEquals(0, count)
        source.stop()
    }

    @Test
    fun `the real gateway starts and stops on a Robolectric context`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val gateway = AndroidIosV3Gateway(context)
        gateway.start { }
        gateway.stop()
        gateway.stop()
    }

    @Test
    fun `start and stop are idempotent`() {
        val gateway = FakeGateway(raw())
        val source = IosV3StateSource(gateway, IosV3Surface.HOME, IosMapping.FALLBACK_LOW_THRESHOLD, direct)
        source.start()
        source.start()
        assertEquals(1, gateway.startCount)
        assertTrue(source.isStarted)
        source.stop()
        source.stop()
        assertEquals(1, gateway.stopCount)
        assertFalse(source.isStarted)
    }

    @Test
    fun `equal state does not notify`() {
        val gateway = FakeGateway(raw())
        val source = IosV3StateSource(gateway, IosV3Surface.HOME, IosMapping.FALLBACK_LOW_THRESHOLD, direct)
        var count = 0
        source.addListener { count++ }
        source.start()
        assertEquals(1, count)
        gateway.trigger()
        gateway.trigger()
        assertEquals(1, count)
    }

    @Test
    fun `one notify per real change`() {
        val gateway = FakeGateway(raw())
        val source = IosV3StateSource(gateway, IosV3Surface.HOME, IosMapping.FALLBACK_LOW_THRESHOLD, direct)
        var count = 0
        source.addListener { count++ }
        source.start()
        assertEquals(1, count)
        gateway.raw = raw(level = 99)
        gateway.trigger()
        assertEquals(2, count)
        gateway.trigger()
        assertEquals(2, count)
    }

    @Test
    fun `stop clears listeners and ignores a late trigger`() {
        val gateway = FakeGateway(raw())
        val source = IosV3StateSource(gateway, IosV3Surface.HOME, IosMapping.FALLBACK_LOW_THRESHOLD, direct)
        var count = 0
        source.addListener { count++ }
        source.start()
        val late = gateway.callback
        assertEquals(1, count)
        source.stop()
        assertEquals(0, source.listenerCount)
        late?.invoke()
        assertEquals(1, count)
    }

    @Test
    fun `addListener handle removes only its own listener`() {
        val gateway = FakeGateway(raw())
        val source = IosV3StateSource(gateway, IosV3Surface.HOME, IosMapping.FALLBACK_LOW_THRESHOLD, direct)
        var first = 0
        var second = 0
        val handle = source.addListener { first++ }
        source.addListener { second++ }
        assertEquals(2, source.listenerCount)
        handle.remove()
        assertEquals(1, source.listenerCount)
        source.start()
        assertEquals(0, first)
        assertEquals(1, second)
    }

    @Test
    fun `snapshot projects the current gateway read without starting`() {
        val gateway = FakeGateway(raw(level = 23))
        val source = IosV3StateSource(gateway, IosV3Surface.SHADE, 25, direct)
        val snapshot = source.snapshot()
        assertEquals(IosV3Surface.SHADE, snapshot.surface)
        assertEquals(23, snapshot.battery.level)
        assertTrue(snapshot.battery.low)
        assertEquals(0, gateway.startCount)
    }

    @Test
    fun `revision advances only on a real change`() {
        val gateway = FakeGateway(raw())
        val source = IosV3StateSource(gateway, IosV3Surface.HOME, IosMapping.FALLBACK_LOW_THRESHOLD, direct)
        var revision = 0L
        source.addListener { revision = it.revision }
        source.start()
        val first = revision
        gateway.trigger()
        assertEquals(first, revision)
        gateway.raw = raw(level = 50)
        gateway.trigger()
        assertTrue(revision > first)
    }

    @Test
    fun `a null battery read keeps the last battery and does not notify`() {
        val gateway = FakeGateway(raw(level = 100))
        val source = IosV3StateSource(gateway, IosV3Surface.HOME, IosMapping.FALLBACK_LOW_THRESHOLD, direct)
        var count = 0
        source.addListener { count++ }
        source.start()
        val before = source.snapshot().battery
        gateway.raw = raw(level = 0).copy(battery = null)
        gateway.trigger()
        assertEquals(before, source.snapshot().battery)
        assertEquals(1, count)
    }
}
