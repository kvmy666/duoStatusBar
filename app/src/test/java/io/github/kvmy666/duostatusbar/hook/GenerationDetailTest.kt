package io.github.kvmy666.duostatusbar.hook

import android.content.Context
import android.telephony.TelephonyManager
import androidx.test.core.app.ApplicationProvider
import java.util.AbstractList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * L2-3: the data-type label must follow the active data subscription, not slot 0.
 *
 * Every case below is transcribed from a measured dual-SIM dump (`.pm/evidence/u1130/...`). The old
 * reader asked the plain default `TelephonyManager` for its `dataNetworkType`, which on these reports
 * is the default/voice line, so the label could name the wrong SIM's generation (3G/4G instead of 5G).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GenerationDetailTest {

    private fun sample(slot: Int, subId: Int) = CellSample(
        slot = slot,
        subscriptionId = subId,
        raw = 4,
        count = 5,
        maxIndex = 4,
        rat = "Lte",
        dbm = -90,
        metric = "rsrp",
        dots = 4,
        src = SignalMapping.SRC_PER_SUB,
        airplane = false
    )

    /** The two active subs from each report, in SIM-slot order. */
    private fun dual(sub0: Int, sub1: Int) = listOf(sample(0, sub0), sample(1, sub1))

    private fun choose(
        defaultSub: Int,
        samples: List<CellSample>,
        data: Map<Int, Int>,
        voice: Map<Int, Int> = emptyMap(),
        enabled: Boolean = true,
        nr: Map<Int, Boolean> = emptyMap()
    ): GenerationDetail = chooseGeneration(
        defaultSub = defaultSub,
        samples = samples,
        dataTypeOf = { sub -> data[sub] ?: 0 },
        voiceTypeOf = { sub -> voice[sub] ?: 0 },
        dataEnabledOf = { enabled },
        nrConnectedOf = { sub -> nr[sub] ?: false }
    )

    /**
     * The monitor overload must use the sub captured in the same snapshot as `cell pick`, not re-read
     * `SubscriptionManager`'s default. Robolectric's platform default is not 7, so a re-read fails.
     */
    @Test
    fun `the monitor overload echoes the supplied snapshot sub`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        CellReader.networkGeneration(
            context = context,
            airplane = false,
            samples = emptyList(),
            defaultSub = 7,
            current = ""
        )
        assertEquals(7, CellReader.lastGenerationDetail()?.subId)
    }

    /**
     * L2-3: when `createForSubscriptionId` cannot be reflected (or returns null), the default instance
     * must be used. Returning null used to blank a single-SIM label on ROMs without the reflection.
     */
    @Test
    fun `an unreadable per-sub reflection falls back to the base telephony manager`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val base = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager

        assertSame(base, CellReader.perSubscription(base, 5) { _, _, _ -> null })
        assertSame(
            base,
            CellReader.perSubscription(base, 5) { _, _, _ ->
                throw IllegalStateException("per-sub reflection unavailable")
            }
        )
    }

    /**
     * L2-3: a failed monitor read returns the caller's current value but must not leave the previous
     * read's sub/netType looking current in the label line. The throwing list makes the snapshot read
     * fail inside `chooseGeneration`, exercising the `generation()` catch.
     */
    @Test
    fun `a failed store read clears the previous generation detail`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        CellReader.networkGeneration(
            context = context,
            airplane = false,
            samples = emptyList(),
            defaultSub = 7,
            current = ""
        )
        assertEquals(7, CellReader.lastGenerationDetail()?.subId)

        val throwing = object : AbstractList<CellSample>() {
            override val size: Int get() = 1
            override fun get(index: Int): CellSample =
                throw IllegalStateException("monitor read failed")
        }
        val returned = CellReader.networkGeneration(
            context = context,
            airplane = false,
            samples = throwing,
            defaultSub = 7,
            current = "STALE"
        )
        assertEquals("STALE", returned)
        assertNull(
            "a failed store read must clear the stale detail",
            CellReader.lastGenerationDetail()
        )
    }

    // 20261130-153728: slot0/sub2 Lte, slot1/sub1 Lte, defaultSub=2 -> 4G from sub2.
    @Test
    fun `T153728 default sub 2 is labelled 4G from sub 2`() {
        val detail = choose(
            defaultSub = 2,
            samples = dual(sub0 = 2, sub1 = 1),
            data = mapOf(2 to 13, 1 to 13)
        )
        assertEquals(2, detail.subId)
        assertEquals(0, detail.slot)
        assertEquals(13, detail.type)
        assertEquals("4G", detail.gen)
        assertEquals("per-sub-data", detail.src)
    }

    // 20261130-060454: slot0/sub2 Wcdma, slot1/sub1 Nr, defaultSub=1 -> 5G, never slot0's 3G.
    @Test
    fun `SAM060454 default sub 1 is labelled 5G not slot 0's 3G`() {
        val detail = choose(
            defaultSub = 1,
            samples = dual(sub0 = 2, sub1 = 1),
            data = mapOf(2 to 3, 1 to 20)
        )
        assertEquals(1, detail.subId)
        assertEquals(1, detail.slot)
        assertEquals(20, detail.type)
        assertEquals("5G", detail.gen)
        assertEquals("per-sub-data", detail.src)
    }

    // 20261130-192045: slot0/sub3 Lte, slot1/sub2 Nr, defaultSub=2 -> 5G, never slot0's 4G.
    @Test
    fun `SAM192045 default sub 2 is labelled 5G not slot 0's 4G`() {
        val detail = choose(
            defaultSub = 2,
            samples = dual(sub0 = 3, sub1 = 2),
            data = mapOf(3 to 13, 2 to 20)
        )
        assertEquals(2, detail.subId)
        assertEquals(1, detail.slot)
        assertEquals(20, detail.type)
        assertEquals("5G", detail.gen)
        assertEquals("per-sub-data", detail.src)
    }

    /**
     * The real cross-sub discriminator the old `assertNotEquals` could not be: the other sub is on a
     * usable 3G/4G line, but the default sub itself reports neither a data nor a voice type. A leak from
     * the other sub would print its generation; the chooser must print empty/none instead.
     */
    @Test
    fun `an unknown default sub never borrows the other sub's 3G or 4G`() {
        val other3g = choose(
            defaultSub = 2,
            samples = dual(sub0 = 2, sub1 = 1),
            data = mapOf(2 to 0, 1 to 13),
            voice = mapOf(2 to 0, 1 to 3)
        )
        assertEquals(2, other3g.subId)
        assertEquals(0, other3g.slot)
        assertEquals(0, other3g.type)
        assertEquals("", other3g.gen)
        assertEquals("none", other3g.src)

        val other4g = choose(
            defaultSub = 1,
            samples = dual(sub0 = 2, sub1 = 1),
            data = mapOf(1 to 0, 2 to 13),
            voice = mapOf(1 to 0, 2 to 13)
        )
        assertEquals(1, other4g.subId)
        assertEquals(1, other4g.slot)
        assertEquals(0, other4g.type)
        assertEquals("", other4g.gen)
        assertEquals("none", other4g.src)
    }

    /**
     * The positive half of the same discriminator: when the default sub's own data line is LTE, the
     * source is the per-sub data read and the slot is that sub's explicit slot, not the other SIM's.
     */
    @Test
    fun `default sub data LTE is sourced per-sub-data at its own slot`() {
        val detail = choose(
            defaultSub = 2,
            samples = dual(sub0 = 2, sub1 = 1),
            data = mapOf(2 to 13, 1 to 3),
            voice = mapOf(2 to 0, 1 to 3)
        )
        assertEquals(2, detail.subId)
        assertEquals(0, detail.slot)
        assertEquals(13, detail.type)
        assertEquals("4G", detail.gen)
        assertEquals("per-sub-data", detail.src)
    }

    @Test
    fun `unknown data type falls back to the same sub's voice type`() {
        val detail = choose(
            defaultSub = 2,
            samples = dual(sub0 = 2, sub1 = 1),
            data = mapOf(2 to 0, 1 to 0),
            voice = mapOf(2 to 13, 1 to 3)
        )
        assertEquals(13, detail.type)
        assertEquals("4G", detail.gen)
        assertEquals("per-sub-voice", detail.src)
    }

    @Test
    fun `another sub's voice type never becomes this sub's label`() {
        val detail = choose(
            defaultSub = 1,
            samples = dual(sub0 = 2, sub1 = 1),
            data = mapOf(1 to 0, 2 to 0),
            // Only the non-default sub has a usable voice type.
            voice = mapOf(2 to 13, 1 to 0)
        )
        assertEquals(1, detail.subId)
        assertEquals(0, detail.type)
        assertEquals("", detail.gen)
        assertEquals("none", detail.src)
    }

    @Test
    fun `data disabled blanks the label even when the radio type is known`() {
        val detail = choose(
            defaultSub = 2,
            samples = dual(sub0 = 2, sub1 = 1),
            data = mapOf(2 to 13, 1 to 20),
            enabled = false
        )
        assertEquals(13, detail.type)
        assertEquals("", detail.gen)
        assertEquals(false, detail.dataEnabled)
    }

    @Test
    fun `NR state on the same sub reports 5G for an LTE data type`() {
        val detail = choose(
            defaultSub = 2,
            samples = dual(sub0 = 2, sub1 = 1),
            data = mapOf(2 to 13, 1 to 13),
            nr = mapOf(2 to true)
        )
        assertEquals("5G", detail.gen)
    }

    @Test
    fun `an unreadable sub falls back to the default instance`() {
        val detail = choose(
            defaultSub = -1,
            samples = emptyList(),
            data = mapOf(-1 to 13),
            voice = mapOf(-1 to 0)
        )
        assertEquals(-1, detail.subId)
        assertEquals(-1, detail.slot)
        assertEquals("4G", detail.gen)
        assertEquals("default", detail.src)
    }

    @Test
    fun `the label diagnostic line names sub slot numeric net type generation source and data state`() {
        val detail = GenerationDetail(
            subId = 1,
            slot = 1,
            type = 20,
            gen = "5G",
            src = "per-sub-data",
            dataEnabled = true
        )
        assertEquals(
            "cell label sub=1 slot=1 netType=20 gen=5G src=per-sub-data dataEnabled=true",
            detail.line()
        )
    }

    @Test
    fun `an off label prints off and the unknown net type prints zero`() {
        val detail = GenerationDetail(
            subId = 2,
            slot = 0,
            type = 0,
            gen = "",
            src = "none",
            dataEnabled = false
        )
        assertEquals(
            "cell label sub=2 slot=0 netType=0 gen=off src=none dataEnabled=false",
            detail.line()
        )
    }

    @Test
    fun `single SIM keeps the legacy cell raw line and emits no label line`() {
        val reading = CellReading(
            samples = listOf(sample(0, 1)),
            count = 5,
            defaultRaw = 4,
            defaultMaxIndex = 4,
            defaultDots = 4,
            defaultSub = 1,
            defaultSrc = SignalMapping.SRC_DEFAULT,
            airplane = false
        )
        assertEquals(
            "cell raw level=4 levels=[4] generation=5G max=5 subs=[1] airplane=false",
            CellReader.diagnostic(reading, level = 4, levels = listOf(4), generation = "5G")
        )
        val detail = GenerationDetail(1, 0, 20, "5G", "per-sub-data", true)
        assertNull(CellReader.labelLine(reading, detail))
    }

    @Test
    fun `dual SIM appends exactly one label line after the legacy line`() {
        val reading = CellReading(
            samples = dual(sub0 = 2, sub1 = 1),
            count = 5,
            defaultRaw = 4,
            defaultMaxIndex = 4,
            defaultDots = 4,
            defaultSub = 2,
            defaultSrc = SignalMapping.SRC_DEFAULT,
            airplane = false
        )
        assertEquals(
            "cell raw level=4 levels=[4, 3] generation=4G max=5 subs=[2, 1] airplane=false",
            CellReader.diagnostic(reading, level = 4, levels = listOf(4, 3), generation = "4G")
        )
        val detail = GenerationDetail(2, 0, 13, "4G", "per-sub-data", true)
        assertEquals(
            "cell label sub=2 slot=0 netType=13 gen=4G src=per-sub-data dataEnabled=true",
            CellReader.labelLine(reading, detail)
        )
    }
}
