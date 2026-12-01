package io.github.kvmy666.duostatusbar.hook.diag

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The privacy boundary of the new dump: content descriptions are reduced to a fixed status vocabulary,
 * resource entry names to a closed data-type token, and every free-form value to a single bounded token.
 * A carrier, phone number, email, SSID or account must never survive this sanitiser.
 */
class IosSanitizeTest {

    // ---- contentDescription: privacy drops -------------------------------------------------------

    @Test
    fun `carrier names are dropped`() {
        assertEquals("none", IosSanitize.contentDescription("Verizon Wireless"))
        assertEquals("none", IosSanitize.contentDescription("T-Mobile"))
        assertEquals("none", IosSanitize.contentDescription("AT&T"))
    }

    @Test
    fun `phone numbers are dropped`() {
        assertEquals("none", IosSanitize.contentDescription("Call 555-123-4567"))
        assertEquals("none", IosSanitize.contentDescription("5551234567"))
    }

    @Test
    fun `emails are dropped`() {
        assertEquals("none", IosSanitize.contentDescription("user@example.com"))
    }

    @Test
    fun `ssids and accounts are dropped`() {
        assertEquals("none", IosSanitize.contentDescription("MyHomeNetwork"))
        assertEquals("none", IosSanitize.contentDescription("Home_Network"))
        assertEquals("none", IosSanitize.contentDescription("john.doe"))
    }

    // ---- contentDescription: the allowed vocabulary ----------------------------------------------

    @Test
    fun `known status words survive`() {
        assertEquals("wi-fi_signal_full", IosSanitize.contentDescription("Wi-Fi signal full"))
        assertEquals("mobile_network_signal", IosSanitize.contentDescription("Mobile network signal"))
        assertEquals("battery_charging", IosSanitize.contentDescription("Battery charging"))
        assertEquals("no_service", IosSanitize.contentDescription("No service"))
        assertEquals("airplane", IosSanitize.contentDescription("Airplane mode"))
        assertEquals("sim_roaming", IosSanitize.contentDescription("SIM roaming"))
    }

    @Test
    fun `numbers survive only next to a percent or bars`() {
        assertEquals("battery_80%", IosSanitize.contentDescription("Battery at 80%"))
        assertEquals("signal_4_bars", IosSanitize.contentDescription("Signal 4 bars"))
        // A bare number with no %/bars context is dropped.
        assertEquals("none", IosSanitize.contentDescription("12345678"))
    }

    @Test
    fun `the result is capped at 48 characters`() {
        val text = (1..20).joinToString(" ") { "signal" }
        val out = IosSanitize.contentDescription(text)
        assertEquals(true, out.length <= 48)
        assertEquals(false, out.isEmpty())
    }

    @Test
    fun `empty or null becomes none`() {
        assertEquals("none", IosSanitize.contentDescription(null))
        assertEquals("none", IosSanitize.contentDescription(""))
        assertEquals("none", IosSanitize.contentDescription("!!!@@@"))
    }

    // ---- label: the closed data-type token --------------------------------------------------------

    @Test
    fun `resource entry names reduce to a closed label token`() {
        assertEquals("5g_plus", IosSanitize.label("stat_sys_data_type_at_signal_area_5g_plus"))
        assertEquals("lte_plus", IosSanitize.label("stat_sys_data_type_lte_plus"))
        assertEquals("lte", IosSanitize.label("stat_sys_data_type_lte"))
        assertEquals("3g", IosSanitize.label("stat_sys_data_type_3g"))
        assertEquals("h_plus", IosSanitize.label("stat_sys_data_type_h_plus"))
        assertEquals("h", IosSanitize.label("stat_sys_data_type_h"))
        assertEquals("evdo", IosSanitize.label("stat_sys_data_type_evdo"))
        assertEquals("1x", IosSanitize.label("stat_sys_data_type_1x"))
    }

    @Test
    fun `an unknown resource name is other and null is none`() {
        assertEquals("other", IosSanitize.label("stat_sys_foo_bar"))
        assertEquals("none", IosSanitize.label(null))
        assertEquals("none", IosSanitize.label(""))
    }

    // ---- token and className -----------------------------------------------------------------------

    @Test
    fun `token becomes a single bounded token`() {
        assertEquals("a_b_c", IosSanitize.token("  a\tb\nc  "))
        assertEquals("none", IosSanitize.token(null))
        assertEquals("none", IosSanitize.token("   "))
        assertEquals("fallback", IosSanitize.token("", "fallback"))
        assertEquals(5, IosSanitize.token("abcdefgh", max = 5).length)
    }

    @Test
    fun `className drops the package and falls back to none`() {
        assertEquals("ImageView", IosSanitize.className("android.widget.ImageView"))
        assertEquals("none", IosSanitize.className(null))
        assertEquals("none", IosSanitize.className(""))
        assertEquals(true, IosSanitize.className("a".repeat(100)).length <= 64)
    }
}
