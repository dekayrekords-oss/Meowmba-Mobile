package com.example.meowmba.core.flow.sources

/**
 * The important notifications Flow otherwise drops. People (messages, calls) and packages already
 * become Flow items; this picks the money, security, travel and time-sensitive alerts from the rest
 * and counts what is left. On-phone wording rules only: nothing is sent anywhere, and a notification
 * that matches no rule is counted, never shown, so a wrong guess hides nothing the user would lose.
 */
object FlowUpdates {
    /** Declared most pressing first; that order ranks the list. */
    enum class Reason(val label: String) {
        SECURITY("Account security"), MONEY("Money"), TRAVEL("Travel"), TIME("Time-sensitive"), HEALTH("Health"),
    }

    data class Update(val notificationKey: String, val appLabel: String, val sender: String, val text: String,
        val reason: Reason, val at: Long) {
        /** Shown under "Why am I seeing this?". */
        val why: String get() = "$appLabel posted a notification whose wording looks like ${reason.label.lowercase()}."
    }

    data class Result(val updates: List<Update>, val others: Int) {
        companion object { val EMPTY = Result(emptyList(), 0) }
    }

    const val MAX_AGE_MS = 48 * 60 * 60 * 1000L
    private val NOISE_CATEGORIES = setOf("promo", "recommendation", "progress", "transport", "service", "sys", "navigation")
    private val PROMO = Regex("(?i)(\\d+ ?% off|\\bsale\\b|\\bdeals?\\b|limited time|shop now|free shipping|\\bcoupon\\b|don't miss|\\brewards?\\b|\\bearn\\b)")
    private val GIVEAWAY_PROMO = Regex(
        "(?i)(?:\\b(?:we(?:'re| are)|they(?:'re| are)|i(?:'m| am))\\s+giving\\s+you\\s+(?:a\\s+)?(?:\\$\\s?\\d|free|bonus|credit|cash|money|gift)|" +
            "\\bgiving\\s+you\\s+(?:a\\s+)?\\$\\s?\\d|" +
            "\\b(?:claim|unlock|redeem|grab|enjoy|win|won)\\s+(?:your\\s+)?(?:free\\s+)?(?:\\$\\s?\\d|bonus|cash ?back|credit|gift|prize|voucher|rebate)|" +
            "\\b(?:get|here(?:'s| is)|you(?:'ve| have)?\\s+got)\\s+(?:a\\s+)?\\$\\s?\\d|" +
            "\\b(?:cash ?back|giveaway|sweepstakes|gift card|store credit|promo credit|referral bonus|sign[- ]?up bonus|welcome bonus|voucher|rebate|save\\s+\\$\\s?\\d|\\$\\s?\\d+(?:\\.\\d{2})?\\s+off)\\b|" +
            "\\bcredit\\s+(?:toward|towards|off)\\s+(?:your\\s+)?(?:next\\s+)?(?:bill|order|purchase|ride|stay)\\b)"
    )
    private val SECURITY = Regex(
        "(?i)\\b(?:verification code|security code|one-time (?:code|passcode)|new (?:sign[- ]?in|log[- ]?in)|" +
            "(?:sign[- ]?in|log[- ]?in) attempt|new device (?:(?:is|was|has been) )?(?:signed|logged) in|" +
            "password (?:was |has been )?(?:changed|reset)|password reset (?:request|link)|" +
            "(?:suspicious|unusual) (?:sign[- ]?in|log[- ]?in|activity on your account|account activity)|" +
            "security alert|fraud (?:alert|attempt)|account (?:was |has been )?(?:locked|suspended))\\b"
    )
    private val RULES = listOf(
        Reason.MONEY to Regex("(?i)(payment (is |was |has been |has )?(due|failed|declined|overdue|received)|unable to process your payment|card (was |has been )?declined|overdraft|low balance|past due|" +
            "\\bbill\\b|\\binvoice\\b|\\brefund|\\bcharged\\b|\\bduplicate charges?\\b|\\b(?:price|rate) (?:increase|change)\\b|\\brenew(s|al|ing)?\\b|subscription|statement (is )?(ready|available)|" +
            "direct deposit|\\bwithdrawal\\b)"),
        Reason.TRAVEL to Regex("(?i)(\\bflight\\b|\\bboarding\\b|\\bgate\\b.*\\b(change|now)\\b|check-?in (is )?(open|now)|\\b(delayed|cancell?ed)\\b.*\\b(flight|train|trip)\\b|" +
            "\\b(flight|train|trip)\\b.*\\b(delayed|cancell?ed)\\b)"),
        Reason.HEALTH to Regex("(?i)(prescription|\\brefill\\b|pharmacy|test results?|lab results?)"),
        Reason.TIME to Regex("(?i)(due (today|tomorrow|tonight|in \\d)|\\bexpires?\\b|\\bexpiring\\b|\\bdeadline\\b|\\bappointment\\b|last (day|chance) to|" +
            "\\breminder\\b|starts in \\d)"),
    )
    private val TIME_CATEGORIES = setOf("reminder", "alarm", "event")

    /**
     * Apps whose notifications mostly relay what other people posted. Many of them post without a
     * category, so a friend's post that names a price or says "bill" used to read as the user's own money.
     */
    val SOCIAL_PACKAGES = setOf(
        "com.facebook.katana", "com.facebook.lite", "com.facebook.orca", "com.facebook.mlite", "com.facebook.pages.app",
        "com.instagram.android", "com.instagram.lite", "com.instagram.barcelona", "com.twitter.android", "com.zhiliaoapp.musically",
        "com.ss.android.ugc.trill", "com.snapchat.android", "com.reddit.frontpage", "com.linkedin.android", "com.pinterest",
        "com.discord", "com.nextdoor", "org.joinmastodon.android", "xyz.blueskyweb.app", "com.tumblr", "com.google.android.youtube",
        "tv.twitch.android.app", "com.whatsapp", "com.whatsapp.w4b", "org.telegram.messenger", "org.thoughtcrime.securesms",
    )
    /** Wording that says another person did something, in any app. Kept narrow: "a payment posted" must not match. */
    private val SOCIAL_ACTIVITY = Regex(
        "(?i)(?:\\b(?:commented on|replied to (?:your|a|his|her|their)|reacted to|mentioned you|tagged you|liked your|likes your|loves your|" +
            "shared (?:a|an|his|her|their|your|\\d+) (?:new )?(?:posts?|photos?|videos?|links?|reels?|memor(?:y|ies)|stor(?:y|ies))|" +
            "posted in (?:the |a |your )?(?!(?:jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\\b)(?-i:[A-Z])|posted on (?:his|her|their|your) (?:timeline|page|wall|profile)|posted (?:a|an|\\d+) (?:new )?(?:photos?|videos?|reels?|updates?|posts?|links?|comments?)|" +
            "added (?:a|an|\\d+) (?:new )?(?:photos?|videos?|reels?|posts?)|added to (?:his|her|their) story|updated (?:his|her|their) status|" +
            "is live now|went live|sent you a friend request|accepted your friend request|started following you|invited you to|" +
            "people you may know|suggested for you|new (?:post|reel|story) from|has a new (?:post|reel|story|video)|in your group|" +
            "you have memories|see what (?:he|she|they) (?:said|posted|shared))\\b)"
    )
    /** A social app speaking to the user about the user's own account, not relaying a post. */
    private val OWN_ACCOUNT_MONEY = Regex(
        "(?i)\\byour (?:ad |ads |marketplace |shop |meta pay |creator )?(?:payment|payout|card|order|refund|purchase|invoice|bill|subscription|" +
            "ad account|billing|balance|earnings|membership|listing (?:sold|was sold))\\b|" +
            "\\bpayment (?:has |was |is )?(?:failed|declined|due|overdue|received)\\b|\\bcard (?:was |has been )?declined\\b"
    )

    /**
     * Other people's posts, comments and reactions. They never become a money, travel, health or dated
     * update on wording alone. A security alert is never chatter, and a social app's notice about the
     * user's own payment, payout or order still counts.
     */
    fun isSocialChatter(packageName: String?, text: String, sender: String? = null, appLabel: String? = null): Boolean {
        if (isSecurityNotice(text)) return false
        if (SOCIAL_ACTIVITY.containsMatchIn(text)) return true
        if (packageName !in SOCIAL_PACKAGES) return false
        // Titled with a person or a group, it relays their words. Only the app speaking as itself can mean the user's account.
        val fromApp = sender == null || sender.isBlank() || (appLabel != null && sender.trim().equals(appLabel.trim(), ignoreCase = true))
        return !(fromApp && OWN_ACCOUNT_MONEY.containsMatchIn(text))
    }

    fun isSecurityNotice(text: String): Boolean = SECURITY.containsMatchIn(text)

    fun isTimedCategory(category: String?): Boolean = category in TIME_CATEGORIES

    fun isMeowPackage(packageName: String?): Boolean =
        packageName == "com.meow.meowmba" || packageName?.startsWith("com.meow.meowmba.") == true ||
            packageName == "com.example.meowmba" || packageName?.startsWith("com.example.meowmba.") == true

    fun reasonFor(category: String?, text: String, packageName: String? = null, sender: String? = null, appLabel: String? = null): Reason? {
        if (text.isBlank()) return null
        if (isSecurityNotice(text)) return Reason.SECURITY
        if (isNoise(category, text) || isSocialChatter(packageName, text, sender, appLabel)) return null
        return RULES.firstOrNull { it.second.containsMatchIn(text) }?.first
            ?: Reason.TIME.takeIf { category in TIME_CATEGORIES }
    }

    /** Promotions and background chatter. A security alert is never noise, whatever its category. */
    fun isNoise(category: String?, text: String): Boolean =
        !isSecurityNotice(text) && (category in NOISE_CATEGORIES || PROMO.containsMatchIn(text) || GIVEAWAY_PROMO.containsMatchIn(text))

    fun pick(posted: List<FlowNotificationHub.Posted>, now: Long, ownPackage: String,
        dismissed: Set<String> = emptySet(), limit: Int = 5): Result {
        val candidates = posted.filter { it.packageName != ownPackage && !isMeowPackage(it.packageName) }
        val important = candidates.asSequence()
            .filter { it.notificationKey !in dismissed && now - it.at in 0..MAX_AGE_MS }
            // Flow already turns these into its own items.
            .filter { it.delivery == null && it.category !in FlowNotificationHub.PEOPLE_CATEGORIES }
            .mapNotNull { p ->
                reasonFor(p.category, "${p.sender} ${p.text}", p.packageName, p.sender, p.appLabel)?.let { Update(p.notificationKey, p.appLabel, p.sender.trim(), p.text.trim(), it, p.at) }
            }
            .sortedWith(compareBy<Update> { it.reason.ordinal }.thenByDescending { it.at })
            // An app that repeats itself gets one row, its most pressing.
            .distinctBy { it.appLabel to it.sender }
            .take(limit.coerceAtLeast(0)).toList()
        return Result(important, candidates.size - important.size)
    }
}
