package io.github.kvmy666.duostatusbar.hook.diag

import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.provider.Settings
import android.view.View
import android.widget.FrameLayout
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * §3.6: the read-only `icon_blacklist` evidence. The vendor setting is parsed through [IconBlacklist],
 * unknown tokens are counted but not named, and `honored` is the tri-state proof. The module must
 * never write the setting, so a sentinel value is asserted unchanged after every read.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IosBlacklistDiagTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val activity: Activity =
        Robolectric.buildActivity(Activity::class.java).setup().get()

    @Before
    fun setUp() {
        Settings.Secure.putString(context.contentResolver, "icon_blacklist", "")
    }

    @After
    fun tearDown() {
        Settings.Secure.putString(context.contentResolver, "icon_blacklist", "")
    }

    private fun fact(
        surface: String = "home",
        slot: String,
        role: String,
        occ: Int = 1
    ): IosSlotFact = IosSlotFact(
        surface = surface,
        slot = slot,
        role = role,
        occ = occ,
        view = "View",
        drawable = "none",
        compose = false,
        boxW = 0,
        boxH = 0,
        vis = 0,
        slotSrc = "field",
        cd = "none"
    )

    private fun scan(surface: String, vararg slots: Pair<IosSlotFact, View>): IosScan = IosScan(
        surface = surface,
        slots = slots.map { IosScannedSlot(it.first, it.second) },
        total = slots.size,
        truncated = false,
        compose = emptyList()
    )

    /** A view attached to a real window, so the hide proof can report DRAWN/HIDDEN (not DETACHED). */
    private fun attached(width: Int = 20, height: Int = 20, alpha: Float = 1f): View {
        val root = FrameLayout(activity)
        val view = View(activity)
        root.addView(view, FrameLayout.LayoutParams(width, height))
        activity.setContentView(root)
        root.layout(0, 0, 100, 100)
        view.layout(0, 0, width, height)
        view.alpha = alpha
        return view
    }

    @Test
    fun `known keys are listed and unknown tokens are counted but not printed`() {
        Settings.Secure.putString(context.contentResolver, "icon_blacklist", "wifi,mobile,unknown_token")

        val read = IosBlacklistDiag.read(context)

        assertTrue(read.readable)
        assertEquals(listOf("wifi", "mobile"), read.keys)
        assertEquals("unknown tokens are counted", 3, read.count)
        assertFalse(read.keys.contains("unknown_token"))
        assertFalse(IosDiagFormat.blacklist(read).contains("unknown_token"))
    }

    @Test
    fun `airplane is a reported slot name and unknown tokens stay unnamed`() {
        Settings.Secure.putString(context.contentResolver, "icon_blacklist", "airplane,wifi,secret_ssid")

        val read = IosBlacklistDiag.read(context)
        assertEquals(listOf("airplane", "wifi"), read.keys)
        assertEquals("every distinct parsed token is counted", 3, read.count)

        val line = IosDiagFormat.blacklist(read)
        assertTrue("airplane must be reported: $line", line.contains("airplane=yes"))
        assertTrue("wifi must be reported: $line", line.contains("wifi=yes"))
        assertTrue("an absent slot is no: $line", line.contains("battery=no"))
        assertFalse("an unknown token must never be printed: $line", line.contains("secret_ssid"))
    }

    @Test
    fun `blank and literal null are readable with no keys`() {
        for (raw in listOf("", "  ", "null")) {
            Settings.Secure.putString(context.contentResolver, "icon_blacklist", raw)
            val read = IosBlacklistDiag.read(context)
            assertTrue("'$raw' must be readable", read.readable)
            assertTrue(read.keys.isEmpty())
            assertEquals(0, read.count)
        }
    }

    @Test
    fun `an unreadable setting is unknown`() {
        val denied = object : ContextWrapper(context) {
            override fun getContentResolver(): ContentResolver = throw SecurityException("denied")
        }
        val read = IosBlacklistDiag.read(denied)
        assertFalse(read.readable)
        assertTrue(read.keys.isEmpty())
        assertEquals(0, read.count)
        assertEquals(
            "unknown",
            IosBlacklistDiag.honored(
                read,
                emptyList()
            ) { false }
        )
    }

    @Test
    fun `honored yes when a keyed slot is hidden without a view hide`() {
        val read = IosBlacklistFact(true, listOf("wifi"), 1, "unknown")
        val hidden = attached(alpha = 0f)
        val scans = listOf(scan("home", fact(slot = "wifi", role = "wifi") to hidden))

        assertEquals("yes", IosBlacklistDiag.honored(read, scans) { false })
    }

    @Test
    fun `honored ignores the reported airplane key it does not own`() {
        val read = IosBlacklistFact(true, listOf("airplane", "wifi"), 2, "unknown")
        val hidden = attached(alpha = 0f)
        val scans = listOf(scan("home", fact(slot = "wifi", role = "wifi") to hidden))

        assertEquals("yes", IosBlacklistDiag.honored(read, scans) { false })
    }

    @Test
    fun `honored no when the keyed slot is still drawn`() {
        val read = IosBlacklistFact(true, listOf("wifi"), 1, "unknown")
        val drawn = attached()
        val scans = listOf(scan("home", fact(slot = "wifi", role = "wifi") to drawn))

        assertEquals("no", IosBlacklistDiag.honored(read, scans) { false })
    }

    @Test
    fun `honored no outranks a hidden key`() {
        val read = IosBlacklistFact(true, listOf("wifi", "battery"), 2, "unknown")
        val scans = listOf(
            scan(
                "home",
                fact(slot = "wifi", role = "wifi") to attached(alpha = 0f),
                fact(slot = "battery", role = "battery") to attached()
            )
        )

        assertEquals("no", IosBlacklistDiag.honored(read, scans) { false })
    }

    @Test
    fun `honored unknown when no scan matches the key`() {
        val read = IosBlacklistFact(true, listOf("battery"), 1, "unknown")
        val scans = listOf(scan("home", fact(slot = "wifi", role = "wifi") to attached()))

        assertEquals("unknown", IosBlacklistDiag.honored(read, scans) { false })
    }

    @Test
    fun `reading never writes the setting`() {
        Settings.Secure.putString(context.contentResolver, "icon_blacklist", "wifi")
        val read = IosBlacklistDiag.read(context)
        IosBlacklistDiag.honored(read, emptyList()) { false }

        assertEquals(
            "wifi",
            Settings.Secure.getString(context.contentResolver, "icon_blacklist")
        )
    }
}
