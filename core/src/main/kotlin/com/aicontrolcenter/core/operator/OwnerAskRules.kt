package com.aicontrolcenter.core.operator

import com.aicontrolcenter.core.tools.OwnerAsk
import java.util.Locale

/**
 * The one place that decides which calls wait for the owner's yes: the owner's rule of 27 November 2026, applied
 * everywhere on 5 December 2026. The app asks the owner only before
 *  1. a message to another person: sending a text, making a call, sending an email or a chat message ([OwnerAsk.MESSAGE]);
 *  2. buying or paying for anything ([OwnerAsk.PAYMENT]);
 *  3. dangerous Settings pages: factory reset, screen lock and passwords and biometrics, removing accounts, and giving
 *     other apps special powers (device admin, accessibility, notification access, install unknown apps, default apps)
 *     ([OwnerAsk.DANGEROUS_SETTING]).
 * Nothing else asks: agents have every permission their switched-on tools need, and other tool calls run without a
 * question (each is still logged). The owner's own setting "Ask me before each shell command" is the one opt-in
 * ([OwnerAsk.OWNER_SETTING]). Never done, whatever is asked: typing into password fields, operating the lock screen,
 * operating this app; Android's own dialogs (permission prompts, the package installer) stay Android's.
 *
 * The tools call these functions in their assessment and put the answer in
 * [com.aicontrolcenter.core.tools.ActionAssessment.ask]. English words are matched as whole words on a control's own
 * caption ([MESSAGE_WORDS], [PAYMENT_WORDS], [PAYMENT_PHRASES]), so navigation ("Orders", "Calls", "Sort order") does
 * not ask. A word list can miss a control, which is why messaging apps also ask before an unlabelled button or a
 * submitted text, and phone apps before nearly every tap. [ConsequentialControls] keeps the older, wider word list,
 * used only to log what used to ask as "Done without asking".
 */
object OwnerAskRules {
    /**
     * Words that send something to a person when they are the control's own words (a button "Send", "Call", "Dial",
     * "Post"), matched as whole words only, never inside other words ("Recall", "Poster") and never as plural nouns
     * ("Calls", "Posts", "Comments"): those are tabs and lists, not actions.
     */
    val MESSAGE_WORDS: Set<String> = setOf(
        "send", "resend", "post", "repost", "publish", "call", "dial", "redial", "invite", "comment", "tweet", "retweet",
    )

    /** Words that buy, pay or move money, as whole words ([MESSAGE_WORDS] says how they are matched). */
    val PAYMENT_WORDS: Set<String> = setOf(
        "buy", "rebuy", "pay", "prepay", "repay", "purchase", "checkout", "subscribe", "resubscribe", "donate", "upgrade", "bid",
        "sell", "withdraw", "deposit", "rent", "autopay", "paynow", "buynow",
    )

    /**
     * Phrases for buying and paying whose single words are too common to ask on their own: "Orders", "Sort order",
     * "Books", "Tips" and "File transfer" are navigation, "Place order", "Book now" and "Send tip" are not.
     */
    val PAYMENT_PHRASES: List<String> = listOf(
        "place order", "place your order", "order now", "confirm order", "submit order", "complete order", "order again",
        "book now", "book it", "confirm booking", "complete booking", "confirm reservation", "reserve now", "send tip", "tip now",
        "add funds", "add money", "top up", "make payment", "make a payment", "confirm payment", "complete payment",
        "submit payment", "check out", "start trial", "start free trial", "start your free trial", "free trial", "try free",
        "try it free", "transfer now", "confirm transfer", "make transfer", "make a transfer", "transfer money", "transfer funds",
        "send money",
    )

    /** Words that make the word before them a noun, not an action: "Call log", "Call history", "Post settings". */
    private val NOUN_AFTER: Set<String> = setOf(
        "log", "logs", "history", "settings", "details", "forwarding", "waiting", "blocking", "recording", "recordings", "records",
        "list", "screen", "barring", "alerts", "options", "notifications", "info", "id", "type", "limit", "limits",
    )

    /** Words that make the word after them a noun: "Missed call", "New post", "My comment". */
    private val NOUN_BEFORE: Set<String> = setOf(
        "new", "my", "your", "the", "this", "edit", "saved", "draft", "drafts", "last", "missed", "recent", "incoming",
        "outgoing", "all", "group", "no", "previous", "blocked", "rejected", "received", "declined",
    )

    /** A control's own words are a caption only up to this many words; a longer text is a sentence (a message, a summary). */
    private const val MAX_CAPTION_WORDS = 4

    /** "transfer" asks only beside an amount of money ("Transfer 250.00"): "File transfer" is not a payment. */
    private const val TRANSFER = "transfer"

    /** Words of a field that holds a message: pressing the keyboard's action key in it sends. */
    val MESSAGE_FIELD_WORDS: Set<String> = setOf(
        "message", "messages", "chat", "sms", "mms", "text", "email", "mail", "reply", "comment", "tweet", "dm", "compose", "send",
    )

    /** Words of a field for a sum of money: a yes-control under such a field, filled in, asks ([OwnerAsk.PAYMENT]). */
    val AMOUNT_FIELD_WORDS: Set<String> = setOf("amount", "sum", "total", "price", "payment", "pay", "transfer", "betrag", "montant", "importe", "kwota")

    /** Words of a field for a card's security code: entering one can complete a payment by itself. */
    val PAYMENT_CODE_WORDS: Set<String> = setOf("cvv", "cvc", "cvv2", "csc", "otp", "code", "codes", "passcode", "verification", "verify", "tan")

    /** Phone apps: almost every control in them can place a call (a favourite, a recent call, the dial button). */
    val DIALER_PACKAGES: Set<String> = setOf(
        "com.google.android.dialer", "com.android.dialer", "com.samsung.android.dialer", "com.motorola.dialer", "com.oneplus.dialer",
    )

    /** Contacts apps: tapping a phone number there calls it. */
    val CONTACTS_PACKAGES: Set<String> = setOf(
        "com.google.android.contacts", "com.android.contacts", "com.samsung.android.contacts", "com.samsung.android.app.contacts",
    )

    /**
     * Apps whose main job is messages and calls. In them a button without a label may be Send, and the keyboard's
     * action key sends, so those ask too ([OwnerAsk.MESSAGE]).
     */
    val MESSAGING_PACKAGES: Set<String> = DIALER_PACKAGES + CONTACTS_PACKAGES + setOf(
        "com.google.android.apps.messaging", "com.samsung.android.messaging", "com.android.mms", "com.android.messaging",
        "com.motorola.messaging",
        "com.google.android.gm", "com.microsoft.office.outlook", "com.samsung.android.email.provider", "com.yahoo.mobile.client.android.mail",
        "com.whatsapp", "com.whatsapp.w4b", "org.telegram.messenger", "org.thoughtcrime.securesms", "com.facebook.orca",
        "com.facebook.mlite", "com.viber.voip", "com.skype.raider", "com.discord", "com.Slack", "com.snapchat.android",
        "com.instagram.android", "com.twitter.android", "com.google.android.apps.dynamite", "com.google.android.talk",
        "com.microsoft.teams", "jp.naver.line.android", "com.tencent.mm", "com.kakao.talk",
    )

    /** Controls of a phone app that never place a call: its tabs, the keypad and the usual navigation. */
    private val DIALER_NAVIGATION: Set<String> = setOf(
        "favourites", "favorites", "recents", "recent", "contacts", "keypad", "dialpad", "dial pad", "voicemail", "search",
        "search contacts", "search contacts & places", "search contacts and places", "more options", "navigate up", "back",
        "settings", "menu", "close", "cancel", "delete", "backspace", "hide keypad", "show keypad", "open dialpad", "open keypad",
        "close dialpad", "clear", "done", "call history", "home", "spam and call screen", "help & feedback", "help and feedback",
    )

    /** Programs that send a text, place a call or send an email by themselves (Termux:API helpers and mail programs). */
    val MESSAGE_PROGRAMS: Set<String> = setOf(
        "termux-sms-send", "termux-telephony-call", "termux-share", "sendmail", "mail", "mailx", "s-nail", "mutt", "neomutt",
        "msmtp", "ssmtp", "swaks",
    )

    /** Packages of Android's Settings app on common phones; `:device` adds the ones that open Settings pages here. */
    val SETTINGS_PACKAGES: Set<String> = setOf("com.android.settings", "com.samsung.android.settings", "com.motorola.settings")

    /**
     * Phrases that, as a Settings control's own title (never its summary), name a dangerous page or action: opening the
     * page, or doing the thing, asks. Compared on folded, lower-case words with single spaces. Plain menus that only lead
     * further ("Accessibility", "Apps", "Security", "Lock screen" for the wallpaper and clock) are not here: the
     * question comes where the power is given, on the page or in Android's dialog.
     */
    val DANGEROUS_SETTING_PHRASES: List<String> = listOf(
        // Factory reset.
        "factory reset", "factory data reset", "erase all data", "erase all", "reset phone", "reset tablet", "reset to factory",
        "delete all data", "wipe",
        // Screen lock, passwords and biometrics.
        "screen lock", "screen lock type", "set a password", "set password", "change password", "change pin", "change pattern",
        "fingerprint", "fingerprint unlock", "add fingerprint", "face unlock", "face recognition", "face & fingerprint unlock",
        "face and fingerprint unlock", "biometric", "biometrics", "smart lock", "extend unlock", "trust agents", "trusted devices",
        // Accounts.
        "remove account", "remove this account",
        // Special powers for other apps.
        "full control", "device admin", "device admin app", "device admin apps", "device administrator", "device administrators",
        "activate this device admin app", "notification access", "allow notification access", "notification listener",
        "install unknown apps", "unknown sources", "allow from this source", "set as default", "set default", "make default",
        "display over other apps", "appear on top", "modify system settings", "usage access", "permit usage access",
        "all files access", "manage all files", "usb debugging", "wireless debugging",
    )

    /**
     * Headings of Settings pages that list the apps holding a special power: every row and switch there gives or takes
     * that power from an app, so each asks.
     */
    val POWER_PAGES: List<String> = listOf(
        "device admin apps", "device admin", "device administrators", "device administrator", "notification access",
        "device & app notifications", "device and app notifications", "install unknown apps", "unknown apps", "unknown sources",
        "display over other apps", "appear on top", "modify system settings", "usage access", "all files access",
        "manage all files", "default browser app", "default phone app", "default sms app", "default home app",
        "default digital assistant app", "digital assistant app", "browser app", "phone app", "sms app", "home app",
    )

    /**
     * Headings of the other dangerous Settings pages (reset, screen lock, biometrics): on them a switch and a yes-control
     * ask, as does a control titled with [DANGEROUS_SETTING_PHRASES] anywhere; their ordinary rows do not. Accounts are
     * asked about where one is removed ("Remove account"), not for every switch of the Accounts page.
     */
    val DANGEROUS_PAGES: List<String> = listOf(
        "factory reset", "factory data reset", "reset options", "erase all data", "screen lock", "choose screen lock",
        "screen lock type", "fingerprint", "fingerprint unlock", "face unlock", "face & fingerprint unlock",
        "face and fingerprint unlock", "biometrics", "smart lock", "extend unlock", "trust agents",
    )

    /** Descriptions of Settings' own navigation controls, which never ask. */
    private val SETTINGS_NAVIGATION: Set<String> = setOf("navigate up", "back", "search", "search settings", "more options", "help", "help & feedback")

    /** Link schemes that place a call or send a message as soon as the app that opens them starts. */
    val MESSAGE_LINK_SCHEMES: Set<String> = setOf(
        "whatsapp", "tg", "viber", "skype", "facetime", "facetime-audio", "fb-messenger", "sgnl", "callto", "sip", "sips",
        "imessage", "line", "weixin", "kakaotalk", "zoomus", "zoommtg", "msteams", "webex",
    )

    /** Link schemes of payment apps and coins. */
    val PAYMENT_LINK_SCHEMES: Set<String> = setOf(
        "upi", "paytmmp", "phonepe", "gpay", "tez", "paypal", "venmo", "cashme", "cashapp", "bitcoin", "ethereum", "litecoin",
        "lightning", "monero", "dogecoin", "zelle", "alipay", "alipays", "samsungpay", "payment", "pay",
    )

    /** This app's name as Android's Settings shows it: its own pages there are never operated. */
    const val OWN_APP_NAME: String = "AI Control Center"

    /**
     * Why acting on [element] in Settings would control this app itself, or null: the control names this app (its row
     * in a list of apps), or the page is this app's own (its name is among the first texts of the window or in its
     * title). Agents never operate this app, also not through Settings (force stop, uninstall, its permissions).
     */
    fun ownAppIn(element: ScreenElement, window: ScreenSnapshot?): String? {
        fun names(text: String?) = text != null && ConsequentialControls.fold(text).contains(OWN_APP_NAME, ignoreCase = true)
        if (listOf(element.text, element.description, element.label, element.context).any(::names)) {
            return "The control names $OWN_APP_NAME"
        }
        val top = window?.elements?.filter { !it.clickable && !it.editable && !it.text.isNullOrBlank() && it.packageName == window.packageName }
            ?.sortedBy { it.bounds.top }?.take(OWN_PAGE_TEXTS).orEmpty()
        if (names(window?.windowTitle) || top.any { names(it.text) }) return "This is the Settings page of $OWN_APP_NAME"
        return null
    }

    /** How many texts from the top of a Settings window are read for [ownAppIn]. */
    private const val OWN_PAGE_TEXTS = 3

    /** A decision: what is asked and the reason shown to the owner ("the control is labelled with \"send\""). */
    data class Asked(val ask: OwnerAsk, val reason: String)

    /**
     * The first message or payment word or phrase in [text], with its ask, or null. Whole words only, so "Orders",
     * "Recall", "Calls" and "Payload" do not ask; a word followed or preceded by a word that makes it a noun ("Call
     * log", "Missed call", "New post") does not either. With [caption], [text] is read as a control's own words: each
     * part of a merged label ("Title · summary") is read on its own, and a part longer than [MAX_CAPTION_WORDS] words is
     * a sentence (a message preview, a summary), not an action, and is skipped. [amountNearby]: an amount of money is
     * shown with it, so "Transfer" asks too.
     */
    fun askedWord(text: String?, caption: Boolean = false, amountNearby: Boolean = false): Pair<String, OwnerAsk>? {
        if (text.isNullOrBlank()) return null
        val parts = if (caption) text.split(LABEL_SEPARATOR) else listOf(text)
        for (part in parts) {
            val words = words(part)
            if (words.isEmpty() || (caption && words.size > MAX_CAPTION_WORDS)) continue
            val joined = " " + words.joinToString(" ") + " "
            PAYMENT_PHRASES.firstOrNull { joined.contains(" $it ") }?.let { return it to OwnerAsk.PAYMENT }
            words.forEachIndexed { i, word ->
                val ask = when {
                    word in MESSAGE_WORDS -> OwnerAsk.MESSAGE
                    word in PAYMENT_WORDS -> OwnerAsk.PAYMENT
                    word == TRANSFER && amountNearby -> OwnerAsk.PAYMENT
                    else -> return@forEachIndexed
                }
                if (words.getOrNull(i + 1) in NOUN_AFTER || words.getOrNull(i - 1) in NOUN_BEFORE) return@forEachIndexed
                return word to ask
            }
        }
        return null
    }

    /** [askedWord] over the control's own words: its text, description, merged label (part by part) and view id. */
    fun askedWord(element: ScreenElement): Pair<String, OwnerAsk>? {
        val money = listOfNotNull(element.text, element.description, element.label)
            .any { ConsequentialControls.priceIn(it) != null || ConsequentialControls.amountIn(it) != null }
        return askedWord(element.text, caption = true, amountNearby = money)
            ?: askedWord(element.description, caption = true, amountNearby = money)
            ?: askedWord(element.label, caption = true, amountNearby = money)
            ?: askedWord(element.resourceId?.substringAfter(":id/"), amountNearby = money)
    }

    /** True for Android's Settings app: [SETTINGS_PACKAGES] or one [extra] names (resolved on the device). */
    fun isSettings(packageName: String, extra: Set<String> = emptySet()): Boolean = packageName in SETTINGS_PACKAGES || packageName in extra

    /** True for an app made for messages and calls ([MESSAGING_PACKAGES]). */
    fun isMessaging(packageName: String): Boolean = packageName in MESSAGING_PACKAGES

    /** The [DANGEROUS_SETTING_PHRASES] entry [text] contains as whole words, or null. */
    fun dangerousSettingIn(text: String?): String? = phraseIn(text, DANGEROUS_SETTING_PHRASES)

    /**
     * Why tapping or scrolling [element] in [packageName] asks the owner, or null when it runs without asking.
     *  - Settings ([settings]): see [dangerousSetting]: a control titled with a dangerous page or action, a switch or a
     *    row on a page that gives apps special powers, a switch or yes-control on another dangerous page, or a
     *    yes-control of a dialog about one ([OwnerAsk.DANGEROUS_SETTING]).
     *  - Any app, except on a tab: a message or payment word on the control ([askedWord]), or a price on a button.
     *  - A phone app: every control but its tabs, keypad and navigation; a phone or contacts app: a phone number.
     *  - A yes-control answering a window that mentions such a word, or shows a price or an amount of money.
     *  - In a messaging app, a clickable control with no label: it may be Send.
     * [window] is the window the control is in, when it was read.
     */
    fun forControl(element: ScreenElement, window: ScreenSnapshot?, packageName: String, settings: Boolean): Asked? {
        if (settings) dangerousSetting(element, window)?.let { return it }
        val tab = isTab(element)
        if (!tab) {
            askedWord(element)?.let { (word, ask) -> return Asked(ask, "the control is labelled with \"$word\"") }
            ownPrice(element)?.let { return Asked(OwnerAsk.PAYMENT, "the button shows a price (\"${PreviewText.exact(it)}\")") }
        }
        // Not only clickable nodes: a tap on a name's text acts on the tile or row around it. A list that is only scrolled is
        // not, and neither is the field that shows the digits typed so far (some phone apps report it as not editable).
        val scrollOnly = element.scrollable && !element.clickable && !element.checkable
        val field = element.editable || element.role.contains("EditText", ignoreCase = true)
        if (packageName in DIALER_PACKAGES && !field && !tab && !scrollOnly && !dialerNavigation(element)) {
            return Asked(OwnerAsk.MESSAGE, "in a phone app a tap on a contact, a recent call or a button can place a call")
        }
        if (packageName in DIALER_PACKAGES || packageName in CONTACTS_PACKAGES) {
            phoneNumberIn(element)?.let { return Asked(OwnerAsk.MESSAGE, "the control shows a phone number (\"${PreviewText.exact(it)}\"), and tapping it can call") }
        }
        if (element.clickable && ConsequentialControls.isUnlabelled(element) && isMessaging(packageName)) {
            return Asked(OwnerAsk.MESSAGE, "it is a button without a label in a messaging app, so it may send")
        }
        if (ConsequentialControls.isPositive(element)) {
            val around = around(element, window)
            val money = around.any { ConsequentialControls.priceIn(it) != null || ConsequentialControls.amountIn(it) != null }
            around.firstNotNullOfOrNull { askedWord(it, amountNearby = money) }?.let { (word, ask) -> return Asked(ask, "it answers a screen that mentions \"$word\"") }
            val shown = around + shownOnControls(element, window)
            shown.firstNotNullOfOrNull { ConsequentialControls.priceIn(it) }
                ?.let { return Asked(OwnerAsk.PAYMENT, "it answers a screen that shows a price (\"${PreviewText.exact(it)}\")") }
            shown.firstNotNullOfOrNull { ConsequentialControls.amountIn(it) }
                ?.let { return Asked(OwnerAsk.PAYMENT, "it answers a screen that shows an amount (\"${PreviewText.exact(it)}\")") }
            // A sum of money typed into a field of the same window ("Amount: 5000", then Next) is a payment on its way.
            window?.elements?.firstOrNull { field ->
                field.editable && field.packageName == element.packageName && filled(field) &&
                    listOfNotNull(field.hint, field.description, field.label, field.resourceId?.substringAfter(":id/"))
                        .flatMap { words(it) }.any { it in AMOUNT_FIELD_WORDS }
            }?.let { return Asked(OwnerAsk.PAYMENT, "it answers a screen with an amount filled in (\"${PreviewText.exact(it.text.orEmpty())}\")") }
            if (isMessaging(packageName) && window?.elements?.any { it.editable && it.packageName == element.packageName && filled(it) } == true) {
                return Asked(OwnerAsk.MESSAGE, "it answers a screen with a written message in a messaging app")
            }
        }
        return null
    }

    /** Whether [forControl] may need the window around [element] (a yes-control, or anything in Settings). */
    fun needsWindow(element: ScreenElement, settings: Boolean): Boolean = settings || ConsequentialControls.isPositive(element)

    /**
     * Why typing into [field] asks, or null. Typing alone sends nothing, so only:
     *  - a field for a security or one-time code ([PAYMENT_CODE_WORDS]): entering one can complete a payment;
     *  - with [submit] (the keyboard's action key), a field for a message ([MESSAGE_FIELD_WORDS]) or any field of a
     *    messaging app ([OwnerAsk.MESSAGE]), or a field labelled with a payment word ([OwnerAsk.PAYMENT]);
     *  - in Settings, a field titled with a dangerous action, or any field on a dangerous page ([OwnerAsk.DANGEROUS_SETTING]).
     */
    fun forTyping(field: ScreenElement, submit: Boolean, packageName: String, settings: Boolean, window: ScreenSnapshot? = null): Asked? {
        if (settings) {
            listOf(field.hint, field.description, ownTitle(field)).firstNotNullOfOrNull { dangerousSettingIn(it) }
                ?.let { return Asked(OwnerAsk.DANGEROUS_SETTING, "the field is for a dangerous setting (\"$it\")") }
            dangerousPage(window)?.let { return Asked(OwnerAsk.DANGEROUS_SETTING, "this Settings page is about \"$it\"") }
        }
        val id = field.resourceId?.substringAfter(":id/")
        val labels = listOfNotNull(field.hint, field.description, field.label, id)
        val words = labels.flatMap { words(it) }
        words.firstOrNull { it in PAYMENT_CODE_WORDS }?.let {
            return Asked(OwnerAsk.PAYMENT, "the field asks for a code (\"$it\"), and entering one can complete a payment by itself")
        }
        if (!submit) return null
        if (isMessaging(packageName)) return Asked(OwnerAsk.MESSAGE, "pressing the keyboard's action key in a messaging app sends what is typed")
        words.firstOrNull { it in MESSAGE_FIELD_WORDS }?.let {
            return Asked(OwnerAsk.MESSAGE, "pressing the keyboard's action key in a field for a message (\"$it\") sends it")
        }
        labels.firstNotNullOfOrNull { askedWord(it) }?.let { (word, ask) ->
            return Asked(ask, "pressing the keyboard's action key in a field labelled with \"$word\" may ${if (ask == OwnerAsk.PAYMENT) "pay" else "send"}")
        }
        return null
    }

    /**
     * Why opening [link] (scheme [scheme], lower case) asks, or null. Web pages and map links never ask; an app link
     * asks when its scheme belongs to a messaging, calling or payment app, or its text names sending, calling or paying.
     */
    fun forLink(scheme: String, link: String): Asked? {
        if (scheme in setOf("http", "https", "geo")) return null
        if (scheme in PAYMENT_LINK_SCHEMES) return Asked(OwnerAsk.PAYMENT, "a $scheme: link opens a payment")
        if (scheme in MESSAGE_LINK_SCHEMES) return Asked(OwnerAsk.MESSAGE, "a $scheme: link can start a call or send a message")
        val rest = link.substringAfter(':')
        askedWord(rest)?.let { (word, ask) -> return Asked(ask, "the link names \"$word\"") }
        return null
    }

    /**
     * Why a shell or Termux command asks, or null: one of the [programs] it starts (as the shell reader found them), or
     * a Termux:API helper named anywhere in its [text], sends a text, places a call or sends an email ([MESSAGE_PROGRAMS]).
     */
    fun forCommand(programs: Collection<String>, text: String): Asked? {
        programs.map { it.substringAfterLast('/').lowercase(Locale.ROOT) }.firstOrNull { it in MESSAGE_PROGRAMS }
            ?.let { return Asked(OwnerAsk.MESSAGE, "the command runs \"$it\", which sends a text, places a call or sends an email") }
        COMMAND_WORD.findAll(text).map { it.value.substringAfterLast('/').lowercase(Locale.ROOT) }
            .firstOrNull { it.startsWith("termux-") && it in MESSAGE_PROGRAMS }
            ?.let { return Asked(OwnerAsk.MESSAGE, "the command names \"$it\", which sends a text, places a call or shares with another app") }
        return null
    }

    /**
     * Why running code from a file asks, or null (review of 7 December 2026): the file's [text] names a program of
     * [MESSAGE_PROGRAMS] as a word (a command in a script, or a program a script starts: `subprocess.run(["msmtp", ...])`),
     * or uses a mail library or an SMTP address. "mail" alone, an everyday word, counts only where a command starts (at
     * the start of a line, after a pipe, `;`, `&&`, `$(` or a quote) and is given an address, a flag, a variable or `<`. The reason completes "the file ... it runs from ...".
     */
    fun forFile(text: String): Asked? {
        COMMAND_WORD.findAll(text).map { it.value.substringAfterLast('/').lowercase(Locale.ROOT) }
            .firstOrNull { it != "mail" && it in MESSAGE_PROGRAMS }
            ?.let { return Asked(OwnerAsk.MESSAGE, "names \"$it\", which sends a text, places a call, sends an email or shares with another app") }
        if (MAIL_COMMAND.containsMatchIn(text)) return Asked(OwnerAsk.MESSAGE, "runs \"mail\", which sends an email")
        MAIL_CODE.find(text)?.let { return Asked(OwnerAsk.MESSAGE, "uses \"${it.value.lowercase(Locale.ROOT)}\", which sends email") }
        return null
    }

    /**
     * Whether an approval an earlier version raised, for the tool [toolId] with [summary], may still be one of the
     * owner's cases (a message, a payment, a dangerous setting, or a shell command under the owner's own setting).
     * Used at start-up: one that may not be is closed as allowed, the rest are withdrawn as before. When in doubt
     * (a tap on a yes-control, whose window is not known any more), it may be.
     */
    fun mayStillAsk(toolId: String, summary: String, packageName: String?): Boolean {
        val target = packageName ?: ""
        return when (toolId) {
            "scripts.run_shell", "termux.run", "apps.open_link" -> true
            "screen.tap", "screen.type", "screen.scroll" ->
                isSettings(target) || isMessaging(target) || askedWord(summary) != null || ConsequentialControls.priceIn(summary) != null ||
                    ConsequentialControls.amountIn(summary) != null || words(summary).any { it in ConsequentialControls.POSITIVE_WORDS } ||
                    words(summary).any { it in PAYMENT_CODE_WORDS }
            else -> false
        }
    }

    // ---- inside ----

    /**
     * Settings: a control titled with a dangerous page or action; a switch or a row of a page listing the apps that hold a
     * special power ([POWER_PAGES]); a switch, or a control titled with an action, on another dangerous page
     * ([DANGEROUS_PAGES]); a switch whose row names a dangerous action; a yes-control of a window about one. Never a
     * row or a switch only because its summary mentions one ("Apps · Assistant, recent apps, default apps"), and never
     * an ordinary control of a page whose heading merely sounds like one ("Font size" on Accessibility).
     */
    private fun dangerousSetting(element: ScreenElement, window: ScreenSnapshot?): Asked? {
        listOf(ownTitle(element), element.hint).firstNotNullOfOrNull { dangerousSettingIn(it) }
            ?.let { return Asked(OwnerAsk.DANGEROUS_SETTING, "it opens or changes a dangerous setting (\"$it\")") }
        if (element.checkable) dangerousSettingIn(element.context?.substringBefore(LABEL_SEPARATOR))
            ?.let { return Asked(OwnerAsk.DANGEROUS_SETTING, "it switches a dangerous setting (\"$it\")") }
        val navigation = !element.checkable && isSettingsNavigation(element)
        powerPage(window)?.let { page ->
            if ((element.clickable || element.checkable) && !element.editable && !navigation) {
                return Asked(OwnerAsk.DANGEROUS_SETTING, "on the page \"$page\" it gives or takes a special power from an app")
            }
        }
        val positive = ConsequentialControls.isPositive(element)
        dangerousPage(window)?.let { page ->
            if (element.checkable || positive) return Asked(OwnerAsk.DANGEROUS_SETTING, "it changes a setting on the dangerous page \"$page\"")
        }
        if (positive) {
            around(element, window).firstNotNullOfOrNull { dangerousSettingIn(it) }
                ?.let { return Asked(OwnerAsk.DANGEROUS_SETTING, "it answers a Settings screen about \"$it\"") }
        }
        return null
    }

    /** The heading or window title of [window] when it names a page of [POWER_PAGES], or null. */
    private fun powerPage(window: ScreenSnapshot?): String? =
        listOf(heading(window), window?.windowTitle).firstNotNullOfOrNull { exactPhrase(it, POWER_PAGES) }

    /** The heading or window title of [window] when it names a page of [DANGEROUS_PAGES] or [POWER_PAGES], or null. */
    private fun dangerousPage(window: ScreenSnapshot?): String? =
        listOf(heading(window), window?.windowTitle).firstNotNullOfOrNull { exactPhrase(it, DANGEROUS_PAGES) ?: exactPhrase(it, POWER_PAGES) }

    /** The control's own title: its text, else its description, else the first part of its merged label (not the summary). */
    private fun ownTitle(element: ScreenElement): String? =
        element.text?.takeIf { it.isNotBlank() } ?: element.description?.takeIf { it.isNotBlank() }
            ?: element.label?.substringBefore(LABEL_SEPARATOR)?.takeIf { it.isNotBlank() }

    private fun isSettingsNavigation(element: ScreenElement): Boolean =
        listOfNotNull(element.description, element.text).any { normal(it) in SETTINGS_NAVIGATION }

    /** A tab or a navigation bar item: switching between parts of an app never sends or pays. */
    private fun isTab(element: ScreenElement): Boolean =
        element.role.contains("Tab", ignoreCase = true) || element.role.contains("Navigation", ignoreCase = true)

    /** A control of a phone app that does not place a call: a tab, a keypad key, or ordinary navigation ([DIALER_NAVIGATION]). */
    private fun dialerNavigation(element: ScreenElement): Boolean {
        val captions = listOfNotNull(element.text, element.description, element.label?.substringBefore(LABEL_SEPARATOR)).filter { it.isNotBlank() }
        if (captions.isEmpty()) return false
        return captions.any { normal(it) in DIALER_NAVIGATION } || captions.any { KEYPAD_KEY.matches(ConsequentialControls.fold(it).trim()) }
    }

    /** A price on the control's own words, when the control is a button: a product tile showing its price only opens it. */
    private fun ownPrice(element: ScreenElement): String? {
        if (!element.role.contains("Button", ignoreCase = true)) return null
        return ConsequentialControls.priceIn(element.text) ?: ConsequentialControls.priceIn(element.description)
            ?: element.label?.split(LABEL_SEPARATOR)?.firstNotNullOfOrNull { ConsequentialControls.priceIn(it) }
    }

    /** A phone number on the control ("+1 555 0100", "(030) 1234567"), or null; dates and times are not. */
    private fun phoneNumberIn(element: ScreenElement): String? =
        listOfNotNull(element.text, element.description, element.label).firstNotNullOfOrNull { text ->
            PHONE.findAll(ConsequentialControls.fold(text)).map { it.value.trim() }
                .firstOrNull { number -> number.count(Char::isDigit) >= 6 && !DATE.containsMatchIn(number) }
        }

    /** The page's heading: the text highest on the screen that is not a control. */
    private fun heading(window: ScreenSnapshot?): String? =
        window?.elements?.filter { !it.clickable && !it.editable && !(it.text.isNullOrBlank()) && it.packageName == window.packageName }
            ?.minByOrNull { it.bounds.top }?.text

    /** The row, the window title and every text of the window that is not a control. */
    private fun around(element: ScreenElement, window: ScreenSnapshot?): List<String> {
        val sameApp = window?.elements?.filter { it.packageName == element.packageName }.orEmpty()
        return buildList {
            add(element.context)
            add(window?.windowTitle)
            sameApp.filter { !it.clickable && !it.editable }.forEach {
                add(it.text)
                add(it.description)
            }
        }.filterNotNull()
    }

    /** What the tappable controls of the window show: a summary row may carry a total itself. */
    private fun shownOnControls(element: ScreenElement, window: ScreenSnapshot?): List<String> =
        window?.elements?.filter { it.packageName == element.packageName && it.clickable && !it.editable }
            ?.flatMap { listOfNotNull(it.text, it.description, it.label) }.orEmpty()

    /** A field with something typed in it (an empty field may report its hint as its text). */
    private fun filled(field: ScreenElement): Boolean = !field.text.isNullOrBlank() && field.text != field.hint

    /** [text] folded, lower case, words joined by single spaces (keeping "&"). */
    private fun normal(text: String): String =
        ConsequentialControls.fold(text).lowercase(Locale.ROOT).split(NON_LETTER_OR_AMP).filter { it.isNotEmpty() }.joinToString(" ")

    /** The entry of [phrases] that [text] contains as whole words, or null. */
    private fun phraseIn(text: String?, phrases: List<String>): String? {
        if (text.isNullOrBlank()) return null
        val words = " " + normal(text) + " "
        return phrases.firstOrNull { phrase -> words.contains(" $phrase ") }
    }

    /** The entry of [phrases] that [text] is, as a whole (a page's heading), or null. */
    private fun exactPhrase(text: String?, phrases: List<String>): String? {
        if (text.isNullOrBlank()) return null
        val words = normal(text)
        return phrases.firstOrNull { it == words }
    }

    /** Lower-case words of [text], split at anything that is not a letter and at camelCase humps ("sendButton", "btn_send"). */
    private fun words(text: String): List<String> {
        val folded = ConsequentialControls.fold(text)
        return folded.split(NON_LETTER).filter { it.isNotEmpty() }.flatMap { HUMP.split(it) }.filter { it.isNotEmpty() }.map { it.lowercase(Locale.ROOT) }
    }

    private const val LABEL_SEPARATOR = " · "
    private val NON_LETTER = Regex("[^\\p{L}]+")
    private val NON_LETTER_OR_AMP = Regex("[^\\p{L}\\p{N}&]+")
    private val HUMP = Regex("(?<=\\p{Ll})(?=\\p{Lu})")
    private val COMMAND_WORD = Regex("[A-Za-z0-9_./+-]+")
    private val MAIL_COMMAND = Regex("(?m)(?:^|[|;&(`\"'\\[]|\\b(?:then|do|else|exec|sudo|xargs|env|nohup|command))\\s*(?:/[\\w/.-]*/)?mail(?=\\s+[\"']?(?:-[A-Za-z]|\\$|[^\\s\"']*@)|\\s*<)")
    private val MAIL_CODE = Regex("\\b(?:smtplib|nodemailer|net/smtp|smtps?://)", RegexOption.IGNORE_CASE)
    private val KEYPAD_KEY = Regex("[0-9*#+]([\\s,·]+[A-Za-z+]{1,4})?")
    private val PHONE = Regex("(?<![\\p{L}\\p{N}])\\+?\\(?\\d[\\d\\s().-]{4,}\\d(?![\\p{L}\\p{N}])")
    private val DATE = Regex("\\d{1,4}[./]\\d{1,2}[./]\\d{1,4}|\\d{1,2}:\\d{2}")
}
