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
 * [com.aicontrolcenter.core.tools.ActionAssessment.ask]. Words are matched on the English stems of
 * [ConsequentialControls]; a word list can miss a control, which is why messaging apps also ask before an unlabelled
 * button or a submitted text.
 */
object OwnerAskRules {
    /** Stems of [ConsequentialControls.WORDS] and [ConsequentialControls.WHOLE_WORDS] that send something to people. */
    val MESSAGE_STEMS: Set<String> = setOf("send", "post", "publish", "reply", "call", "forward", "comment", "invite")

    /** Stems that buy, pay or move money. */
    val PAYMENT_STEMS: Set<String> = setOf(
        "buy", "pay", "purchase", "order", "checkout", "subscribe", "transfer", "sell", "bid", "withdraw", "swap", "donate",
        "tip", "upgrade", "trial", "book", "reserve",
    )

    /** Words of a field that holds a message: pressing the keyboard's action key in it sends. */
    val MESSAGE_FIELD_WORDS: Set<String> = setOf(
        "message", "messages", "chat", "sms", "mms", "text", "email", "mail", "reply", "comment", "tweet", "dm", "compose", "send",
    )

    /** Words of a field for a sum of money: a yes-control under such a field, filled in, asks ([OwnerAsk.PAYMENT]). */
    val AMOUNT_FIELD_WORDS: Set<String> = setOf("amount", "sum", "total", "price", "payment", "pay", "transfer", "betrag", "montant", "importe", "kwota")

    /** Words of a field for a card's security code: entering one can complete a payment by itself. */
    val PAYMENT_CODE_WORDS: Set<String> = setOf("cvv", "cvc", "cvv2", "csc", "otp", "code", "codes", "passcode", "verification", "verify", "tan")

    /**
     * Apps whose main job is messages and calls. In them a button without a label may be Send, and the keyboard's
     * action key sends, so those ask too ([OwnerAsk.MESSAGE]).
     */
    val MESSAGING_PACKAGES: Set<String> = setOf(
        "com.google.android.apps.messaging", "com.samsung.android.messaging", "com.android.mms", "com.android.messaging",
        "com.motorola.messaging", "com.google.android.dialer", "com.android.dialer", "com.samsung.android.dialer",
        "com.google.android.gm", "com.microsoft.office.outlook", "com.samsung.android.email.provider", "com.yahoo.mobile.client.android.mail",
        "com.whatsapp", "com.whatsapp.w4b", "org.telegram.messenger", "org.thoughtcrime.securesms", "com.facebook.orca",
        "com.facebook.mlite", "com.viber.voip", "com.skype.raider", "com.discord", "com.Slack", "com.snapchat.android",
        "com.instagram.android", "com.twitter.android", "com.google.android.apps.dynamite", "com.google.android.talk",
        "com.microsoft.teams", "jp.naver.line.android", "com.tencent.mm", "com.kakao.talk",
    )

    /** Packages of Android's Settings app on common phones; `:device` adds the one that opens Settings here. */
    val SETTINGS_PACKAGES: Set<String> = setOf("com.android.settings", "com.samsung.android.settings", "com.motorola.settings")

    /**
     * Phrases that name a dangerous Settings page or action, compared on folded, lower-case text with single spaces.
     * One entry per page family of the owner's list.
     */
    val DANGEROUS_SETTING_PHRASES: List<String> = listOf(
        // Factory reset.
        "factory reset", "factory data reset", "erase all data", "erase all", "reset phone", "reset tablet", "reset options",
        "reset to factory", "delete all data", "wipe",
        // Screen lock, passwords and biometrics.
        "screen lock", "lock screen", "set a password", "change password", "password", "passwords", "passcode", "pin",
        "pattern", "fingerprint", "face unlock", "face recognition", "biometric", "biometrics", "smart lock", "extend unlock",
        "trust agents", "trusted devices",
        // Accounts.
        "remove account", "accounts", "account",
        // Special powers for other apps.
        "device admin", "device administrator", "device admin apps", "device administrators", "accessibility",
        "notification access", "notification listener", "notification read", "device & app notifications",
        "device and app notifications", "install unknown apps", "unknown sources", "unknown apps", "default apps",
        "default app", "special app access", "display over other apps", "appear on top", "modify system settings",
        "usage access", "all files access", "manage all files", "developer options", "usb debugging", "wireless debugging",
    )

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

    /** The [OwnerAsk] of a stem of [ConsequentialControls], or null: other stems no longer ask. */
    fun askOfStem(stem: String): OwnerAsk? = when (stem) {
        in MESSAGE_STEMS -> OwnerAsk.MESSAGE
        in PAYMENT_STEMS -> OwnerAsk.PAYMENT
        else -> null
    }

    /** The first message or payment word in [text], with its ask, or null. */
    fun askedWord(text: String?): Pair<String, OwnerAsk>? {
        if (text.isNullOrBlank()) return null
        // matchedWord returns the first stem of any kind; look for one of ours word by word, as it reads them.
        val folded = ConsequentialControls.fold(text)
        val parts = folded.split(NON_LETTER).filter { it.isNotEmpty() } + splitHumps(folded)
        for (part in parts) {
            val stem = ConsequentialControls.matchedWord(part) ?: continue
            askOfStem(stem)?.let { return stem to it }
        }
        // Two words read as one ("Check out", "Pay pal").
        val words = folded.split(NON_LETTER).filter { it.isNotEmpty() }
        for (i in 0 until words.size - 1) {
            val stem = ConsequentialControls.matchedWord(words[i] + words[i + 1]) ?: continue
            askOfStem(stem)?.let { return stem to it }
        }
        return null
    }

    /** [askedWord] over everything that labels a control: text, description, merged label, view id. */
    fun askedWord(element: ScreenElement): Pair<String, OwnerAsk>? =
        askedWord(element.text) ?: askedWord(element.description) ?: askedWord(element.label)
            ?: askedWord(element.resourceId?.substringAfter(":id/"))

    /** True for Android's Settings app: [SETTINGS_PACKAGES] or one [extra] names (resolved on the device). */
    fun isSettings(packageName: String, extra: Set<String> = emptySet()): Boolean = packageName in SETTINGS_PACKAGES || packageName in extra

    /** True for an app made for messages and calls ([MESSAGING_PACKAGES]). */
    fun isMessaging(packageName: String): Boolean = packageName in MESSAGING_PACKAGES

    /** The [DANGEROUS_SETTING_PHRASES] entry [text] contains as whole words, or null. */
    fun dangerousSettingIn(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val words = " " + ConsequentialControls.fold(text).lowercase(Locale.ROOT).split(NON_LETTER_OR_AMP).filter { it.isNotEmpty() }.joinToString(" ") + " "
        return DANGEROUS_SETTING_PHRASES.firstOrNull { phrase -> words.contains(" $phrase ") }
    }

    /**
     * Why tapping or scrolling [element] in [packageName] asks the owner, or null when it runs without asking.
     *  - Settings ([settings]): the control names a dangerous page or action, the page's heading does, or it is a
     *    yes-control (OK, Continue…) of a window whose texts do ([OwnerAsk.DANGEROUS_SETTING]).
     *  - Any app: a message or payment word on the control, or a price on it ([OwnerAsk.MESSAGE], [OwnerAsk.PAYMENT]).
     *  - A yes-control answering a window that mentions such a word, or shows a price or an amount of money.
     *  - In a messaging app, a clickable control with no label: it may be Send.
     * [window] is the window the control is in, when it was read.
     */
    fun forControl(element: ScreenElement, window: ScreenSnapshot?, packageName: String, settings: Boolean): Asked? {
        if (settings) dangerousSetting(element, window)?.let { return it }
        askedWord(element)?.let { (word, ask) -> return Asked(ask, "the control is labelled with \"$word\"") }
        ConsequentialControls.priceIn(element)?.let { return Asked(OwnerAsk.PAYMENT, "the control shows a price (\"${PreviewText.exact(it)}\")") }
        if (element.clickable && ConsequentialControls.isUnlabelled(element) && isMessaging(packageName)) {
            return Asked(OwnerAsk.MESSAGE, "it is a button without a label in a messaging app, so it may send")
        }
        if (ConsequentialControls.isPositive(element)) {
            val around = around(element, window)
            around.firstNotNullOfOrNull { askedWord(it) }?.let { (word, ask) -> return Asked(ask, "it answers a screen that mentions \"$word\"") }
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
     *  - in Settings, a field on a dangerous page ([OwnerAsk.DANGEROUS_SETTING]).
     */
    fun forTyping(field: ScreenElement, submit: Boolean, packageName: String, settings: Boolean, window: ScreenSnapshot? = null): Asked? {
        if (settings) dangerousSetting(field, window)?.let { return it }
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

    // ---- inside ----

    private fun dangerousSetting(element: ScreenElement, window: ScreenSnapshot?): Asked? {
        listOf(element.text, element.description, element.label, element.hint).firstNotNullOfOrNull { dangerousSettingIn(it) }
            ?.let { return Asked(OwnerAsk.DANGEROUS_SETTING, "it opens or changes a dangerous setting (\"$it\")") }
        heading(window)?.let { dangerousSettingIn(it) }?.let { return Asked(OwnerAsk.DANGEROUS_SETTING, "this Settings page is about \"$it\"") }
        dangerousSettingIn(window?.windowTitle)?.let { return Asked(OwnerAsk.DANGEROUS_SETTING, "this Settings page is about \"$it\"") }
        // A switch is judged by its own row; a yes-control (OK, Continue) by the window it answers, often a small dialog.
        if (element.checkable) dangerousSettingIn(element.context)?.let { return Asked(OwnerAsk.DANGEROUS_SETTING, "it switches a dangerous setting (\"$it\")") }
        if (ConsequentialControls.isPositive(element)) {
            around(element, window).firstNotNullOfOrNull { dangerousSettingIn(it) }
                ?.let { return Asked(OwnerAsk.DANGEROUS_SETTING, "it answers a Settings screen about \"$it\"") }
        }
        return null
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

    private fun words(text: String): List<String> =
        (ConsequentialControls.fold(text).split(NON_LETTER_OR_DIGIT) + splitHumps(ConsequentialControls.fold(text)))
            .filter { it.isNotEmpty() }.map { it.lowercase(Locale.ROOT) }

    /** camelCase humps of [text] as separate words ("sendButton" → "send", "Button"). */
    private fun splitHumps(text: String): List<String> = HUMP.split(text).flatMap { it.split(NON_LETTER) }.filter { it.isNotEmpty() }

    private val NON_LETTER = Regex("[^\\p{L}]+")
    private val NON_LETTER_OR_DIGIT = Regex("[^\\p{L}\\p{N}]+")
    private val NON_LETTER_OR_AMP = Regex("[^\\p{L}\\p{N}&]+")
    private val HUMP = Regex("(?<=\\p{Ll})(?=\\p{Lu})")
}
