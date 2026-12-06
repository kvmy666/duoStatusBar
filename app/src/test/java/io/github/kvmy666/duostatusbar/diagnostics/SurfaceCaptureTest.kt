package io.github.kvmy666.duostatusbar.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R37: System UI's own surfaces in the report. The fixture lines keep the exact shapes measured on
 * OxygenOS 16 (`.pm/evidence/gate/p152/duogate-20261206-073838/tree-off-home.txt`); names and payloads
 * are synthetic.
 */
class SurfaceCaptureTest {

    private val bar = """
        @@ view hierarchy
                com.android.systemui.statusbar.window.StatusBarWindowView{878f72 V.E...... ........ 0,0-1272,141 alpha=1.0 viewInfo = }
                  android.widget.FrameLayout{a4d2eb2 V.E...... ........ 0,0-1272,141 #7f0a0d66 app:id/status_bar_container alpha=1.0
                    com.android.systemui.statusbar.phone.PhoneStatusBarView{64424b6 V.E...... ........ 0,0-1272,141 #7f0a0d64 app:id/status_bar alpha=1.0
                      android.widget.ImageView{87b693e G.ED..... ......I. 0,0-0,0 #7f0a0924 app:id/notification_lights_out alpha=0.0
                        android.view.View{1 V.ED..... ........ 0,0-1,1 alpha=1.0
                      android.widget.LinearLayout{a8c1d8b V.E...... ........ 0,0-1272,141 #7f0a0d68 app:id/status_bar_contents alpha=1.0
                        ModernStatusBarWifiView(slot='wifi', isCollecting=true, visibleState=ICON, viewString=com.android.systemui.statusbar.pipeline.wifi.ui.view.ModernStatusBarWifiView{5 V.E...... ........ 10,0-60,94 #7f0a0001 app:id/wifi_combo alpha=1.0})
                        StatusBarIconView(slot='mobile' alpha=1.0 icon=null)
    """.trimIndent()

    private val shade = """
        @@ view hierarchy
                com.android.systemui.shade.NotificationShadeWindowView{f0a4c8 I.E...... ......ID 0,0-1272,2772 #7f0a074b app:id/legacy_window_root alpha=1.0
                  com.android.systemui.shade.NotificationPanelView{4fe9316 I.E...... ......ID 0,0-1272,2772 #7f0a092a app:id/notification_panel alpha=1.0
                    com.android.systemui.statusbar.notification.row.ExpandableNotificationRow{cd93610 VFE...C.. ......ID 0,0-1170,679 #7f0a0501 app:id/expandableNotificationRow alpha=1.0
                    super:com.android.internal.widget.MessagingLayout{3a5aa3c V.E...... ......ID 0,0-1170,284 #1020557 android:id/status_bar_latest_event_content alpha=1.0
                    Hello(this is message text from a friend)
                    msender=Private Sender, height=0
                    com.android.systemui.statusbar.phone.KeyguardStatusBarView{7 V.E...... ........ 0,0-1272,141 #7f0a06f1 app:id/keyguard_header alpha=1.0
                      android.widget.LinearLayout{8 V.E...... ........ 0,0-1272,141 #7f0a0001 app:id/status_icon_area alpha=1.0
                      android.widget.FrameLayout{9 V.E...... ........ 0,0-200,141 #7f0a0002 app:id/system_icons alpha=1.0
        @@ hidden 42
        @@ cut 7
    """.trimIndent()

    @Test
    fun `a standard view line keeps class, visibility, bounds, id and drops the hash and payload`() {
        val node = SurfaceCapture.parseNode(
            2,
            "      android.widget.FrameLayout{a4d2eb2 V.E...... ........ 0,0-1272,141 #7f0a0d66 app:id/status_bar_container alpha=1.0 viewInfo = }"
        )
        assertNotNull(node)
        node!!
        assertEquals("android.widget.FrameLayout", node.className)
        assertEquals('V', node.visibility)
        assertEquals("0,0-1272,141", node.bounds)
        assertEquals("status_bar_container", node.id)
        val rendered = SurfaceCapture.renderNode(node)
        assertFalse("the hash must not be printed: $rendered", rendered.contains("a4d2eb2"))
        assertFalse(rendered.contains("viewInfo"))
    }

    @Test
    fun `a super prefixed platform view parses as the view`() {
        val node = SurfaceCapture.parseNode(
            0,
            "super:com.android.internal.widget.MessagingLayout{3a5 V.E...... ......ID 0,0-1170,284 #1020557 android:id/status_bar_latest_event_content alpha=1.0}, msender=Someone"
        )!!
        assertTrue(node.parsed)
        assertEquals("com.android.internal.widget.MessagingLayout", node.className)
        assertEquals("android:status_bar_latest_event_content", node.id)
    }

    @Test
    fun `a custom toString is named only when it starts like a class`() {
        val custom = SurfaceCapture.parseNode(0, "StatusBarIconView(slot='mobile' alpha=1.0 icon=null)")!!
        assertFalse(custom.parsed)
        assertEquals("StatusBarIconView", custom.className)
        assertEquals("mobile", custom.slot)
        assertNull("free text is payload", SurfaceCapture.parseNode(0, "msender=Private Sender, height=0"))
        assertNull("a plain sentence is payload", SurfaceCapture.parseNode(0, "hello there friend"))
        assertNull(
            "a continuation line is payload",
            SurfaceCapture.parseNode(0, "[super:com.android.internal.widget.MessagingGroup{b15 V.E...... ......I. 0,0-0,0}, msender=X]")
        )
        assertNull(SurfaceCapture.parseNode(0, "@@ hidden 3"))
    }

    @Test
    fun `a notification icon slot naming another app is not printed`() {
        val node = SurfaceCapture.parseNode(0, "StatusBarIconView(slot='com.example.chat/0x1' notification=StatusBarNotification(pkg=com.example.chat))")
        assertNull("a slot with a package key must not match: ${node?.slot}", node?.slot)
    }

    @Test
    fun `a package-like slot never reaches the report`() {
        val node = SurfaceCapture.parseNode(
            0,
            "StatusBarIconView{deadbeef V.ED..... ........ 0,0-0,0 #7f010001 app:id/status_icon slot='com.example.chat' visibleState=VISIBLE}"
        )
        assertNotNull("a regular view line is still a view", node)
        assertNull("a package-like slot must not print: ${node?.slot}", node?.slot)
    }

    @Test
    fun `a free-text payload is not named as a class`() {
        assertNull(SurfaceCapture.parseNode(0, "Alice(sender=bob)"))
        assertNull("a class-like name with only free-text fields is payload", SurfaceCapture.parseNode(0, "StatusBarIconView(sender=com.example.chat)"))
    }

    @Test
    fun `the script retries the bare package when the service form prints no tree`() {
        val script = SurfaceCapture.script()
        assertTrue(script.contains("com.android.systemui/.SystemUIService"))
        assertTrue(
            "the fallback uses the bare package form: $script",
            script.contains("dumpsys activity service com.android.systemui")
        )
        assertTrue(script.contains("case \"\$V\" in"))
        assertFalse("no unexpanded Kotlin template", script.contains("\${'"))
    }

    @Test
    fun `the embedded viewString of a custom view is the trusted part`() {
        val node = SurfaceCapture.parseNode(
            0,
            "ModernStatusBarWifiView(slot='wifi', visibleState=ICON, viewString=com.example.WifiView{5 V.E...... ........ 10,0-60,94 #7f0a0001 app:id/wifi_combo alpha=1.0})"
        )!!
        assertTrue(node.parsed)
        assertEquals("wifi", node.slot)
        assertEquals("ICON", node.state)
        assertEquals("wifi_combo", node.id)
    }

    @Test
    fun `blocks read the shell notes as counts`() {
        val blocks = SurfaceCapture.blocks("$bar\n$shade")
        assertEquals(2, blocks.size)
        assertEquals(0, blocks[0].hidden)
        assertEquals(42, blocks[1].hidden)
        assertEquals(7, blocks[1].cut)
        assertTrue(blocks[1].lines.none { it.contains("@@") })
    }

    @Test
    fun `render puts the small status bar window first and keeps no notification payload`() {
        val out = SurfaceCapture.renderViews("$shade\n$bar")
        val barAt = out.indexOf("StatusBarWindowView")
        val shadeAt = out.indexOf("NotificationShadeWindowView")
        assertTrue("both windows printed: $out", barAt >= 0 && shadeAt >= 0)
        assertTrue("the status bar window is printed first", barAt < shadeAt)
        assertTrue(out.contains("id=status_bar_contents"))
        assertTrue(out.contains("KeyguardStatusBarView"))
        assertTrue("the shell counts are visible: $out", out.contains("42 hidden by the shell"))
        assertTrue(out.contains("7 cut past"))
        listOf("Private Sender", "message text", "friend", "msender", "Hello").forEach {
            assertFalse("payload '$it' leaked: $out", out.contains(it))
        }
    }

    @Test
    fun `a gone view is printed with its subtree counted`() {
        val out = SurfaceCapture.renderViews(bar)
        val gone = out.lines().first { it.contains("notification_lights_out") }
        assertTrue(gone, gone.contains("vis=G") && gone.endsWith("(+1 under gone)"))
        assertFalse("a child of a gone view is not printed", out.contains("0,0-1,1"))
    }

    @Test
    fun `the view section is bounded with a visible cut`() {
        val line = "      android.widget.FrameLayout{a V.E...... ........ 0,0-1,1 #7f0a0d66 app:id/a_long_view_identifier_for_size alpha=1.0"
        val raw = "@@ view hierarchy\n    com.android.systemui.Root{1 V.E...... ........ 0,0-1,1 alpha=1.0\n" +
            (1..3_000).joinToString("\n") { line }
        val out = SurfaceCapture.renderViews(raw)
        assertTrue(out.length <= SurfaceCapture.MAX_VIEW_CHARS + 60)
        assertTrue(out.contains("[truncated"))
    }

    @Test
    fun `a raw capture at the byte cap says the largest window was cut`() {
        val filler = "    android.widget.FrameLayout{a V.E...... ........ 0,0-1,1 alpha=1.0\n"
        val raw = "@@ view hierarchy\n" + filler.repeat(SurfaceCapture.MAX_RAW_VIEW_BYTES / filler.length + 1)
        val out = SurfaceCapture.renderViews(raw.take(SurfaceCapture.MAX_RAW_VIEW_BYTES))
        assertTrue(out.contains("raw capture reached"))
    }

    private val windows = """
          Window #0 Window{73e3a64 u0 ScreenDecorOverlayBottom}:
            mOwnerUid=10189 showForAllUsers=true package=com.android.systemui appop=NONE
            mAttrs={(0,0)(fillxwrap) gr=BOTTOM sim={adjust=pan} ty=NAVIGATION_BAR_PANEL fmt=TRANSLUCENT
            mViewVisibility=0x0 mHaveFrame=true mObscured=false
            Frames: parent=[0,0][1080,2400] display=[0,0][1080,2400] frame=[0,2326][1080,2400] last=[0,2326][1080,2400]
            isVisible=true
          Window #1 Window{2f15d19 u0 com.example.secretchat/com.example.secretchat.ChatWithAlice}:
            mOwnerUid=10198 showForAllUsers=false package=com.example.secretchat appop=NONE
            mAttrs={(0,0)(fillxfill) ty=BASE_APPLICATION fmt=TRANSLUCENT
            mViewVisibility=0x0 mHaveFrame=true mObscured=false
            Frames: parent=[0,0][1080,2400] display=[0,0][1080,2400] frame=[0,0][1080,2400] last=[0,0][1080,2400]
            isVisible=true
          Window #4 Window{9107935 u0 NotificationShade}:
            mOwnerUid=10189 showForAllUsers=true package=com.android.systemui appop=NONE
            mAttrs={(0,0)(fillxfill) ty=NOTIFICATION_SHADE fmt=TRANSLUCENT
            mViewVisibility=0x8 mHaveFrame=true mObscured=false
            Frames: parent=[0,0][1080,2400] display=[0,0][1080,2400] frame=[0,0][1080,2400] last=[0,0][1080,2400]
            isVisible=false
    """.trimIndent()

    @Test
    fun `the window list keeps System UI windows only`() {
        val out = SurfaceCapture.renderWindows(windows)
        assertTrue(out, out.startsWith("systemuiWindows=2 of 3"))
        assertTrue(out.contains("title=ScreenDecorOverlayBottom ty=NAVIGATION_BAR_PANEL frame=[0,2326][1080,2400] viewVisibility=0x0 visible=true"))
        assertTrue(out.contains("title=NotificationShade ty=NOTIFICATION_SHADE"))
        listOf("secretchat", "ChatWithAlice", "BASE_APPLICATION").forEach {
            assertFalse("another app's window leaked '$it': $out", out.contains(it))
        }
    }

    private fun output(views: String, wins: String) =
        "${SurfaceCapture.VIEW_MARKER}\n$views\n${SurfaceCapture.WINDOWS_MARKER}\n$wins\n"

    @Test
    fun `no call is skipped with the reason, in both sections`() {
        val out = SurfaceCapture.sections(null, "no root: not granted")
        assertEquals(listOf(SurfaceCapture.VIEW_TITLE, SurfaceCapture.WINDOWS_TITLE), out.map { it.title })
        out.forEach {
            assertEquals(SectionState.SKIPPED, it.state)
            assertEquals("no root: not granted", it.reason)
        }
    }

    @Test
    fun `a failed call is unreadable with its first line`() {
        val out = SurfaceCapture.sections("root log collection failed: root shell (su) timed out after 20s", "")
        out.forEach {
            assertEquals(SectionState.UNREADABLE, it.state)
            assertTrue(it.reason.contains("timed out"))
        }
    }

    @Test
    fun `a full capture is present in both sections`() {
        val out = SurfaceCapture.sections(output("$bar\n$shade", windows), "")
        assertEquals(SectionState.PRESENT, out[0].state)
        assertTrue(out[0].text.contains("PhoneStatusBarView"))
        assertEquals(SectionState.PRESENT, out[1].state)
        assertTrue(out[1].text.contains("NotificationShade"))
    }

    @Test
    fun `a ROM with no View Hierarchy block is empty with a reason, never silent`() {
        val out = SurfaceCapture.sections(output("", windows), "")
        assertEquals(SectionState.EMPTY, out[0].state)
        assertTrue(out[0].reason.contains("no View Hierarchy"))
        assertEquals(SectionState.PRESENT, out[1].state)
    }

    @Test
    fun `a denied dumpsys is unreadable with the denial`() {
        val denial = "Permission Denial: can't dump ActivityManager from pid=1, uid=2000"
        val out = SurfaceCapture.sections(output(denial, denial), "")
        assertEquals(SectionState.UNREADABLE, out[0].state)
        assertTrue(out[0].reason.contains("Permission Denial"))
        assertEquals(SectionState.UNREADABLE, out[1].state)
    }

    @Test
    fun `the shell program is read-only, bounded and quote-safe`() {
        val script = SurfaceCapture.script()
        assertFalse("a single quote inside the awk program breaks sh -c", SurfaceCapture.AWK_VIEWS.contains('\''))
        assertTrue(script.contains("dumpsys activity service com.android.systemui"))
        assertTrue(script.contains("com.android.systemui/.SystemUIService"))
        assertTrue(script.contains("dumpsys window windows"))
        assertTrue(script.contains("timeout 10"))
        assertTrue(script.contains("head -c ${SurfaceCapture.MAX_RAW_VIEW_BYTES}"))
        assertTrue(script.contains("head -n ${SurfaceCapture.MAX_RAW_WINDOW_LINES}"))
        assertTrue(script.contains("-v M=${SurfaceCapture.MAX_RAW_BLOCK_LINES}"))
        assertTrue("the shell markers are interpolated", script.contains("print \"@@ view hierarchy\""))
        assertFalse("no unexpanded Kotlin template", script.contains("\${'"))
        listOf("am ", "kill", "settings put", "setprop", "rm ", "pm ").forEach {
            assertFalse("the capture must stay read-only: '$it'", script.contains(it))
        }
        // The Shizuku reply is one binder string; the raw byte cap must stay well under 1 MB.
        assertTrue(SurfaceCapture.MAX_RAW_VIEW_BYTES * 2 < 1_000_000)
    }
}
