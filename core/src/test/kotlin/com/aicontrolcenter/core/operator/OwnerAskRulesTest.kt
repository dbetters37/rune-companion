package com.aicontrolcenter.core.operator

import com.aicontrolcenter.core.tools.OwnerAsk
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The owner's list, control by control: the app asks only before a message to someone (a text, a call, an email),
 * buying or paying, and dangerous Settings pages, and never for ordinary navigation that merely shares a word with them.
 */
class OwnerAskRulesTest {
    private val shop = "com.example.shop"
    private val dialer = "com.google.android.dialer"
    private val contacts = "com.google.android.contacts"
    private val whatsapp = "com.whatsapp"
    private val settings = "com.android.settings"

    private var top = 0

    private fun control(
        pkg: String,
        text: String? = null,
        description: String? = null,
        label: String? = null,
        role: String = "Button",
        clickable: Boolean = true,
        checkable: Boolean = false,
        context: String? = null,
    ): ScreenElement {
        top += 60
        return ScreenElement(
            snapshotId = 1, number = top / 60, packageName = pkg, role = role, text = text, description = description, label = label,
            context = context, bounds = ScreenBounds(0, top, 400, top + 50), clickable = clickable, checkable = checkable,
        )
    }

    private fun heading(pkg: String, text: String) = ScreenElement(
        snapshotId = 1, number = 0, packageName = pkg, role = "TextView", text = text, bounds = ScreenBounds(0, 0, 400, 40),
    )

    private fun window(pkg: String, vararg elements: ScreenElement, title: String? = null) =
        ScreenSnapshot(1, pkg, title, elements.toList(), withheld = 0, truncated = false, capturedAt = 0)

    private fun ask(element: ScreenElement, window: ScreenSnapshot? = null) =
        OwnerAskRules.forControl(element, window, element.packageName, OwnerAskRules.isSettings(element.packageName))?.ask

    @Test
    fun `the dial button, a favourite, a recent call and a contact's number ask before they call`() {
        assertEquals(OwnerAsk.MESSAGE, ask(control(dialer, description = "dial")))
        assertEquals(OwnerAsk.MESSAGE, ask(control(dialer, description = "Redial")))
        // A favourite tile and a recent call row carry only a name: in a phone app a tap on them calls.
        assertEquals(OwnerAsk.MESSAGE, ask(control(dialer, role = "FrameLayout", label = "Alice Smith")))
        assertEquals(OwnerAsk.MESSAGE, ask(control(dialer, role = "LinearLayout", label = "Bob · Mobile · 10 min ago")))
        // A phone number row in a contacts app calls.
        assertEquals(OwnerAsk.MESSAGE, ask(control(contacts, role = "LinearLayout", label = "+1 555-010-0199 · Mobile")))
        assertEquals(OwnerAsk.MESSAGE, ask(control("com.samsung.android.app.contacts", role = "LinearLayout", text = "(030) 1234567")))
    }

    @Test
    fun `a phone app's tabs, keypad and navigation, and a contact's name in a contacts app, do not ask`() {
        assertNull(ask(control(dialer, text = "Favorites", role = "TabView")))
        assertNull(ask(control(dialer, description = "Keypad")))
        assertNull(ask(control(dialer, text = "2", label = "2 · ABC")))
        assertNull(ask(control(dialer, description = "Navigate up", role = "ImageButton")))
        assertNull(ask(control(dialer, role = "EditText", text = "555", clickable = false)))
        assertNull(ask(control(contacts, role = "LinearLayout", label = "Alice Smith")))
        // Scrolling the list of favourites places no call.
        assertNull(ask(control(dialer, role = "RecyclerView", clickable = false).copy(scrollable = true)))
        // The name's own text in a favourite tile: the tap lands on the tile, which calls.
        assertEquals(OwnerAsk.MESSAGE, ask(control(dialer, role = "TextView", text = "Alice Smith", clickable = false)))
        assertNull(ask(control(contacts, role = "TextView", text = "Birthday 12.05.1990")))
    }

    @Test
    fun `navigation that shares a word with buying or sending does not ask`() {
        val plain = listOf(
            "Orders", "Sort order", "Recorder", "Border", "Tips", "Books", "File transfer", "Payload", "Calls", "Recall", "Posts",
            "Poster", "Comments", "Reply", "Call log", "Call history", "Missed call", "New post", "Display", "Facebook", "Order #1234",
        )
        for (text in plain) {
            assertNull(ask(control(shop, text = text)), text)
            assertNull(ask(control(whatsapp, text = text)), "$text in a messaging app")
        }
        assertNull(ask(control(shop, text = "Orders", role = "TabView")))
        // A message preview in a chat list row is a sentence, not a button.
        assertNull(ask(control(whatsapp, role = "LinearLayout", label = "Alice · Call me when you can, I'll pay you back · 10:30")))
        // A product tile showing its price opens the product; the Buy button on its page asks.
        assertNull(ask(control(shop, role = "FrameLayout", label = "Running shoes · $49.99")))
    }

    @Test
    fun `sending, calling, buying, booking and paying ask`() {
        val asked = mapOf(
            "Send" to OwnerAsk.MESSAGE, "Call" to OwnerAsk.MESSAGE, "Video call" to OwnerAsk.MESSAGE, "Post" to OwnerAsk.MESSAGE,
            "Invite" to OwnerAsk.MESSAGE, "Buy now" to OwnerAsk.PAYMENT, "Place order" to OwnerAsk.PAYMENT, "Order now" to OwnerAsk.PAYMENT,
            "Book now" to OwnerAsk.PAYMENT, "Send tip" to OwnerAsk.PAYMENT, "Subscribe" to OwnerAsk.PAYMENT, "Pay" to OwnerAsk.PAYMENT,
            "Check out" to OwnerAsk.PAYMENT, "Start free trial" to OwnerAsk.PAYMENT, "Transfer 250.00" to OwnerAsk.PAYMENT,
        )
        for ((text, expected) in asked) assertEquals(expected, ask(control(shop, text = text)), text)
        assertEquals(OwnerAsk.MESSAGE, ask(control(shop, role = "ImageButton", description = "Send message")))
        assertEquals(OwnerAsk.MESSAGE, ask(control(shop, role = "ImageButton", description = "Start a video call")))
        assertEquals(OwnerAsk.PAYMENT, ask(control(shop, text = "$4.99")))
        assertEquals(OwnerAsk.MESSAGE, OwnerAskRules.forControl(control(shop, role = "ImageButton").copy(resourceId = "$shop:id/sendButton"), null, shop, false)?.ask)
        // A yes-control answers its window.
        val pay = control(shop, text = "Continue")
        assertEquals(OwnerAsk.PAYMENT, ask(pay, window(shop, heading(shop, "Confirm purchase of 3 items"), pay)))
    }

    @Test
    fun `ordinary Settings rows and switches do not ask, even on pages whose heading or summary sounds dangerous`() {
        val fontSize = control(settings, text = "Font size", role = "TextView")
        assertNull(ask(fontSize, window(settings, heading(settings, "Accessibility"), fontSize)))
        val dark = control(settings, text = "Dark theme", role = "Switch", checkable = true)
        assertNull(ask(dark, window(settings, heading(settings, "Accessibility"), dark)))
        val apps = control(settings, role = "LinearLayout", label = "Apps · Assistant, recent apps, default apps")
        assertNull(ask(apps, window(settings, heading(settings, "Settings"), apps)))
        val clock = control(settings, text = "Double-line clock", role = "Switch", checkable = true)
        assertNull(ask(clock, window(settings, heading(settings, "Lock screen"), clock)))
        val accessibility = control(settings, role = "LinearLayout", label = "Accessibility · Display, interaction, audio")
        assertNull(ask(accessibility, window(settings, heading(settings, "Settings"), accessibility)))
    }

    @Test
    fun `dangerous Settings pages and the controls that give special powers ask`() {
        val reset = control(settings, text = "Erase all data (factory reset)")
        assertEquals(OwnerAsk.DANGEROUS_SETTING, ask(reset, window(settings, heading(settings, "Reset options"), reset)))
        val lock = control(settings, role = "LinearLayout", label = "Screen lock · PIN")
        assertEquals(OwnerAsk.DANGEROUS_SETTING, ask(lock, window(settings, heading(settings, "Security"), lock)))
        val remove = control(settings, text = "Remove account")
        assertEquals(OwnerAsk.DANGEROUS_SETTING, ask(remove, window(settings, heading(settings, "Google"), remove)))
        // Every app row on a page that lists who holds a special power.
        val chrome = control(settings, role = "LinearLayout", label = "Chrome · Not allowed")
        assertEquals(OwnerAsk.DANGEROUS_SETTING, ask(chrome, window(settings, heading(settings, "Install unknown apps"), chrome)))
        val admin = control(settings, text = "Find My Device", role = "CheckBox", checkable = true)
        assertEquals(OwnerAsk.DANGEROUS_SETTING, ask(admin, window(settings, heading(settings, "Device admin apps"), admin)))
        val listener = control(settings, role = "LinearLayout", label = "Example Watch")
        assertEquals(OwnerAsk.DANGEROUS_SETTING, ask(listener, window(settings, heading(settings, "Device & app notifications"), listener)))
        // Android's own dialog for an accessibility service.
        val allow = control(settings, text = "Allow")
        val dialog = window(settings, heading(settings, "Allow TalkBack to have full control of your device?"), allow)
        assertEquals(OwnerAsk.DANGEROUS_SETTING, ask(allow, dialog))
        // The navigation of such a page does not.
        val up = control(settings, description = "Navigate up", role = "ImageButton")
        assertNull(ask(up, window(settings, heading(settings, "Install unknown apps"), up)))
    }

    @Test
    fun `a command that texts, calls or emails asks, other commands do not`() {
        assertEquals(OwnerAsk.MESSAGE, OwnerAskRules.forCommand(listOf("termux-sms-send"), "termux-sms-send -n +15551234 hi")?.ask)
        assertEquals(OwnerAsk.MESSAGE, OwnerAskRules.forCommand(emptyList(), "x=1; /data/data/com.termux/files/usr/bin/termux-telephony-call +1555")?.ask)
        assertEquals(OwnerAsk.MESSAGE, OwnerAskRules.forCommand(listOf("mail"), "mail -s hi bob@example.com < body.txt")?.ask)
        assertNull(OwnerAskRules.forCommand(listOf("cat"), "cat mail.txt"))
        assertNull(OwnerAskRules.forCommand(listOf("python3"), "python3 --version"))
    }

    @Test
    fun `a program file that mails, texts or calls asks, a file that only mentions mail does not`() {
        // Review of 7 December 2026: the files a Termux command runs were not read for mail programs.
        assertEquals(OwnerAsk.MESSAGE, OwnerAskRules.forFile("#!/bin/sh\nprintf 'hi' | msmtp bob@example.com\n")?.ask)
        assertEquals(OwnerAsk.MESSAGE, OwnerAskRules.forFile("echo body | sendmail bob@example.com")?.ask)
        assertEquals(OwnerAsk.MESSAGE, OwnerAskRules.forFile("cat report.txt | mail -s done bob@example.com")?.ask)
        assertEquals(OwnerAsk.MESSAGE, OwnerAskRules.forFile("import smtplib\nsmtplib.SMTP('smtp.example.com')")?.ask)
        assertEquals(OwnerAsk.MESSAGE, OwnerAskRules.forFile("const n = require('nodemailer')")?.ask)
        assertNull(OwnerAskRules.forFile("# read the mail settings\nprint('mail count:', 3)\n"))
        assertNull(OwnerAskRules.forFile("python3 count.py data.csv"))
    }

    @Test
    fun `an old approval is judged by whether it may still be one of the owner's cases`() {
        assertFalse(OwnerAskRules.mayStillAsk("scripts.run_js", "Run JavaScript (12 lines)", null))
        assertFalse(OwnerAskRules.mayStillAsk("workspace.empty_trash", "Empty the trash (3 items)", null))
        assertFalse(OwnerAskRules.mayStillAsk("screen.tap", "Tap \"Delete\" in \"Gallery\" (com.example.gallery)", "com.example.gallery"))
        assertTrue(OwnerAskRules.mayStillAsk("screen.tap", "Tap \"Send\" in \"Shop\" (com.example.shop)", shop))
        assertTrue(OwnerAskRules.mayStillAsk("screen.tap", "Tap \"OK\" in \"Shop\" (com.example.shop)", shop))
        assertTrue(OwnerAskRules.mayStillAsk("screen.tap", "Tap \"Details\" in \"Messages\"", "com.google.android.apps.messaging"))
        assertTrue(OwnerAskRules.mayStillAsk("scripts.run_shell", "Run the shell command \"ls\"", null))
    }
}
