package io.github.kvmy666.duostatusbar.hook.diag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exact line shapes for the R26 logging upgrade (logging-upgrade.md §3.1-§3.12). Every non-verdict line
 * must fit 240 characters, the verdict 320, no value may be empty and no value may contain a raw space:
 * a report parser splits on spaces, so a space inside a value corrupts the line.
 */
class IosDiagFormatTest {

    private fun assertWellFormed(line: String, max: Int) {
        assertTrue("line too long (${line.length} > $max): $line", line.length <= max)
        assertTrue("line must not be blank", line.isNotBlank())
        // No empty value: '=' followed by end, whitespace or a separator.
        assertFalse("empty value in: $line", line.contains(Regex("=(?=\$|[\\s,])")))
        // Everything after the first '=' is key=value pairs; a space in a value would leave a bare token.
        val eq = line.indexOf('=')
        if (eq >= 0) {
            for (token in line.substring(eq).split(' ')) {
                assertTrue("bare token '$token' means a value contains a space: $line", token.contains('='))
            }
        }
    }

    @Test
    fun `surface root lines`() {
        val attached = IosDiagFormat.surfaceRoot("home", true, "android.widget.FrameLayout")
        assertEquals("ios surface root: surface=home state=attached class=FrameLayout", attached)
        val missing = IosDiagFormat.surfaceRoot("keyguard", false, "android.widget.FrameLayout")
        assertEquals("ios surface root: surface=keyguard state=missing class=none", missing)
        assertWellFormed(attached, 240)
        assertWellFormed(missing, 240)
    }

    @Test
    fun `surface roots summary`() {
        val line = IosDiagFormat.surfaceRoots(
            listOf(
                IosSurfaceFact("home", true, "android.widget.FrameLayout"),
                IosSurfaceFact("keyguard", false, "android.widget.FrameLayout"),
                IosSurfaceFact("shade", true, "android.widget.LinearLayout")
            )
        )
        assertEquals(
            "ios surface roots: home=attached keyguard=missing shade=attached header=missing qs=missing",
            line
        )
        assertWellFormed(line, 240)
    }

    @Test
    fun `surface registry line`() {
        val line = IosDiagFormat.surfaceRegistry(
            owner = "hook",
            surface = "keyguard",
            generation = 3L,
            live = true,
            element = false,
            root = "FrameLayout#system_icons_container"
        )
        assertEquals(
            "ios surface registry: owner=hook surface=keyguard generation=3 live=yes element=no " +
                "root=FrameLayout#system_icons_container",
            line
        )
        assertWellFormed(line, 240)
    }

    @Test
    fun `surface registry line names the host shade header distinctly`() {
        val line = IosDiagFormat.surfaceRegistry("host", "shade", 1L, false, true, "none")
        assertEquals(
            "ios surface registry: owner=host surface=shade generation=1 live=no element=yes root=none",
            line
        )
        assertWellFormed(line, 240)
    }

    @Test
    fun `slot inventory line`() {
        val line = IosDiagFormat.slotInventory(
            IosSlotFact(
                surface = "home",
                slot = "wifi",
                role = "wifi",
                occ = 1,
                view = "StatusBarIconView",
                drawable = "LayerDrawable",
                compose = false,
                boxW = 24,
                boxH = 24,
                vis = 0,
                slotSrc = "field",
                cd = "wifi_signal_full"
            )
        )
        assertEquals(
            "ios slot inventory: surface=home slot=wifi role=wifi occ=1 view=StatusBarIconView " +
                "drawable=LayerDrawable compose=no box=24x24 vis=0 slotSrc=field cd=wifi_signal_full",
            line
        )
        assertWellFormed(line, 240)
    }

    @Test
    fun `slot inventory with no slot and no drawable`() {
        val line = IosDiagFormat.slotInventory(
            IosSlotFact("home", "", "battery", 2, "ImageView", "", false, 20, 10, 8, "class", "")
        )
        assertEquals(
            "ios slot inventory: surface=home slot=- role=battery occ=2 view=ImageView " +
                "drawable=none compose=no box=20x10 vis=8 slotSrc=class cd=none",
            line
        )
        assertWellFormed(line, 240)
    }

    @Test
    fun `slot summary line`() {
        val line = IosDiagFormat.slotSummary("home", total = 20, shown = 16, trunc = true)
        assertEquals("ios slot summary: surface=home total=20 shown=16 trunc=yes", line)
        assertWellFormed(line, 240)
    }

    @Test
    fun `stock line`() {
        val line = IosDiagFormat.stock(
            IosStockFact(
                surface = "home",
                slot = "mobile",
                occ = 1,
                sub = "1",
                level = "3",
                max = "4",
                bars = "3",
                cd = "5g",
                label = "5g",
                res = "stat_sys_data_type_5g",
                view = "StatusBarIconView",
                drawable = "LayerDrawable"
            )
        )
        assertEquals(
            "ios stock: surface=home slot=mobile occ=1 sub=1 level=3/max=4 bars=3 cd=5g label=5g " +
                "res=stat_sys_data_type_5g view=StatusBarIconView drawable=LayerDrawable",
            line
        )
        assertWellFormed(line, 240)
    }

    @Test
    fun `stock line uses dashes for unreadable values`() {
        val line = IosDiagFormat.stock(
            IosStockFact("home", "mobile", 1, "", "", "", "", "", "", "", "ImageView", "")
        )
        assertEquals(
            "ios stock: surface=home slot=mobile occ=1 sub=- level=-/max=- bars=- cd=none label=none " +
                "res=none view=ImageView drawable=none",
            line
        )
        assertWellFormed(line, 240)
    }

    @Test
    fun `hide line`() {
        val line = IosDiagFormat.hide(
            IosHideFact(
                surface = "home",
                slot = "wifi",
                occ = 1,
                route = "view",
                state = "proven",
                reason = "agree",
                culprit = "StatusBarIconView#7",
                reasserts = 0,
                blacklist = "present",
                honored = "yes"
            )
        )
        assertEquals(
            "ios hide: surface=home slot=wifi occ=1 route=view state=proven reason=agree " +
                "culprit=StatusBarIconView#7 reasserts=0 blacklist=present honored=yes",
            line
        )
        assertWellFormed(line, 240)
    }

    @Test
    fun `hide failed line`() {
        val line = IosDiagFormat.hideFailed("home", "wifi", "proof_failed", "android.widget.ImageView")
        assertEquals("hide failed slot=wifi surface=home reason=proof_failed culprit=ImageView", line)
        assertWellFormed(line, 240)
    }

    @Test
    fun `blacklist line`() {
        val line = IosDiagFormat.blacklist(
            IosBlacklistFact(readable = true, keys = listOf("wifi", "mobile"), count = 2, honored = "no")
        )
        assertEquals(
            "ios blacklist: readable=yes value=wifi,mobile count=2 owned=2 total=2 battery=no " +
                "wifi=yes mobile=yes airplane=no honored=no",
            line
        )
        assertWellFormed(line, 240)
    }

    @Test
    fun `blacklist line with no keys`() {
        val line = IosDiagFormat.blacklist(
            IosBlacklistFact(readable = false, keys = emptyList(), count = 0, honored = "unknown")
        )
        assertEquals(
            "ios blacklist: readable=no value=none count=0 owned=0 total=0 battery=no wifi=no " +
                "mobile=no airplane=no honored=unknown",
            line
        )
        assertWellFormed(line, 240)
    }

    @Test
    fun `blacklist line reports owned slot names but never unknown tokens`() {
        val line = IosDiagFormat.blacklist(
            IosBlacklistFact(
                readable = true,
                keys = listOf("battery", "airplane"),
                count = 5,
                honored = "unknown"
            )
        )
        assertEquals(
            "ios blacklist: readable=yes value=battery,airplane count=2 owned=2 total=5 " +
                "battery=yes wifi=no mobile=no airplane=yes honored=unknown",
            line
        )
        // The reported count/owned must agree with `value=` and with the four booleans; the raw total
        // exposes the two unknown tokens without ever printing them.
        assertTrue("count is the owned key count: $line", line.contains("count=2"))
        assertTrue("owned is the owned key count: $line", line.contains("owned=2"))
        assertTrue("total is the raw parsed token count: $line", line.contains("total=5"))
        assertEquals("2 of the 4 booleans are yes", 2,
            listOf("battery", "wifi", "mobile", "airplane").count { line.contains("$it=yes") })
        assertFalse("unknown tokens must never leak: $line", line.contains("unknown_token"))
        assertWellFormed(line, 240)
    }

    @Test
    fun `tint line`() {
        val line = IosDiagFormat.tint(
            IosTintFact("home", "onDarkChanged", "BLACK", "0.5", "1", "StatusBarIconView#1", 3)
        )
        assertEquals(
            "ios tint: surface=home source=onDarkChanged color=BLACK intensity=0.5 areas=1 " +
                "owner=StatusBarIconView#1 commits=3",
            line
        )
        assertWellFormed(line, 240)
    }

    @Test
    fun `tint line with no callback`() {
        val line = IosDiagFormat.tint(IosTintFact("home", "", "", "", "", "", 0))
        assertEquals(
            "ios tint: surface=home source=none color=none intensity=- areas=- owner=none commits=0",
            line
        )
        assertWellFormed(line, 240)
    }

    @Test
    fun `a seed source is a closed tint source`() {
        val line = IosDiagFormat.tint(
            IosTintFact("keyguard", "seed", "WHITE", "-", "0", "FrameLayout#7", 1)
        )
        assertTrue("a seeded fact must keep its source: $line", line.contains("source=seed"))
        assertTrue("a seeded fact carries its colour: $line", line.contains("color=WHITE"))
        assertWellFormed(line, 240)
    }

    @Test
    fun `state line`() {
        val line = IosDiagFormat.state(
            IosStateFact("cell", "both", "LTE", "5g", "api", true, "vendor_override")
        )
        assertEquals(
            "ios state: piece=cell source=both api=LTE stock=5g chosen=api disagree=1 reason=vendor_override",
            line
        )
        assertWellFormed(line, 240)
    }

    @Test
    fun `readers line`() {
        val line = IosDiagFormat.readers(IosReadersFact("live", "live", "live", "stock", 2))
        assertEquals("ios readers: wifi=live cell=live battery=live label=stock subs=2", line)
        assertWellFormed(line, 240)
    }

    @Test
    fun `surface line`() {
        val line = IosDiagFormat.surface(
            IosSurfaceLineFact("home", "FrameLayout", true, false, "proven", "none")
        )
        assertEquals(
            "ios surface: surface=home root=FrameLayout attached=yes row=no hide=proven reason=none",
            line
        )
        assertWellFormed(line, 240)
    }

    @Test
    fun `compose line`() {
        val line = IosDiagFormat.compose(
            IosComposeFact(
                "home", "SingleBindableStatusBarComposeIconView", "-", true,
                "StatusBarComposeIconView"
            )
        )
        assertEquals(
            "ios compose: surface=home host=SingleBindableStatusBarComposeIconView slot=- whole=yes " +
                "view=StatusBarComposeIconView",
            line
        )
        assertWellFormed(line, 240)
    }

    private fun v2Facts(): IosVerdictFacts = IosVerdictFacts(
        family = "samsung",
        route = "v2",
        iosRequested = true,
        supportedFamily = true,
        moduleLoaded = true,
        surfaces = emptyMap(),
        hide = "proven",
        pieces = listOf(
            IosPieceFact("wifi", 3, 3, true, false, 0, 0),
            IosPieceFact("cell", 2, 2, true, false, 0, 0),
            IosPieceFact("label", 1, 1, true, false, 0, 0),
            IosPieceFact("battery", 1, 1, true, true, 2, 0)
        ),
        doubled = emptyList(),
        blanks = emptyList(),
        readers = IosReadersFact("live", "live", "live", "stock", 2),
        tint = "ok",
        reason = "none"
    )

    private fun v3Facts(): IosVerdictFacts = v2Facts().copy(
        route = "v3",
        surfaces = mapOf("home" to "ok", "keyguard" to "ok", "shade" to "ok", "qs" to "na"),
        tint = "ok"
    )

    @Test
    fun `verdict line v2`() {
        val result = IosVerdict.evaluate(v2Facts())
        val expected =
            "ios verdict: family=samsung route=v2 beta=off v3SharedShadeQs=false device=works " +
                "surfaces=home:na,keyguard:na,shade:na," +
                "qs:na hide=proven pieces=wifi:ok,cell:ok,label:ok,battery:ok doubled=none blanks=none " +
                "readers=wifi:ok,cell:ok,battery:ok,label:ok tint=na reason=none"
        assertEquals(expected, result.line)
        assertWellFormed(result.line, 360)
    }

    @Test
    fun `verdict line v3`() {
        val result = IosVerdict.evaluate(v3Facts())
        val expected =
            "ios verdict: family=samsung route=v3 beta=off v3SharedShadeQs=false device=works " +
                "surfaces=home:ok,keyguard:ok,shade:ok," +
                "qs:na hide=proven pieces=wifi:ok,cell:ok,label:ok,battery:ok doubled=none blanks=none " +
                "readers=wifi:ok,cell:ok,battery:ok,label:ok tint=ok reason=none"
        assertEquals(expected, result.line)
        assertWellFormed(result.line, 360)
    }

    @Test
    fun `verdict line names the beta flag and the shared shade qs flag`() {
        val off = IosVerdict.evaluate(v2Facts())
        assertTrue("beta off: ${off.line}", off.line.contains("route=v2 beta=off v3SharedShadeQs=false device="))
        val on = IosVerdict.evaluate(v3Facts().copy(beta = true))
        assertTrue("beta on: ${on.line}", on.line.contains("route=v3 beta=on v3SharedShadeQs=false device="))
        val shared = IosVerdict.evaluate(v3Facts().copy(beta = true, sharedShadeQs = true))
        assertTrue("shared: ${shared.line}", shared.line.contains("v3SharedShadeQs=true"))
        assertTrue("the field sits before device: ${shared.line}",
            shared.line.contains("v3SharedShadeQs=true device="))
    }

    @Test
    fun `a report taken with no module load is well formed`() {
        val result = IosVerdict.evaluate(v2Facts().copy(moduleLoaded = false))
        assertEquals("no_evidence", result.device)
        assertWellFormed(result.line, 320)
    }

    @Test
    fun `a Duo mode report renders n a instead of a failed hide`() {
        val result = IosVerdict.evaluate(v2Facts().copy(iosRequested = false))
        val expected =
            "ios verdict: family=samsung route=n/a beta=off v3SharedShadeQs=false device=n/a " +
                "surfaces=home:na,keyguard:na,shade:na,qs:na hide=n/a pieces=n/a doubled=none blanks=none " +
                "readers=wifi:ok,cell:ok,battery:ok,label:ok tint=n/a reason=not_observed"
        assertEquals(expected, result.line)
        assertWellFormed(result.line, 360)
    }

    @Test
    fun `verdict carries the install id and stays bounded`() {
        val install = "12345678-1234-1234-1234-123456789abc"
        val result = IosVerdict.evaluate(v2Facts().copy(install = install))
        assertTrue("install must be appended: ${result.line}", result.line.endsWith(" install=$install"))
        assertTrue("verdict must stay <= 400: ${result.line.length}", result.line.length <= 400)
        assertWellFormed(result.line, 400)
    }

    @Test
    fun `verdict omits a blank install id`() {
        val result = IosVerdict.evaluate(v2Facts())
        assertFalse("the historical line must not gain install=: ${result.line}",
            result.line.contains("install="))
    }
}
