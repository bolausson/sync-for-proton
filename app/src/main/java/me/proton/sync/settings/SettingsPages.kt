package me.proton.sync.settings

import me.proton.sync.billing.SubscriptionState

/**
 * A page over the settings overview (B-143, 2.3.3): one account ([PageKind.ACCOUNT]), from it its contacts, its calendar
 * and its emails to guests, and two that belong to the app, the subscription and "App & data". One shows at a time, so
 * everything on the screen belongs to what the toolbar names. No page: the overview.
 */
internal data class SettingsPage(val kind: PageKind, val account: String? = null) {

    init {
        require(kind.ofAccount == (account != null)) { "$kind with account ${account != null}" }
    }

    /** Where Back goes: from a page inside an account to the account, from every other to the overview (null). */
    fun parent(): SettingsPage? = if (kind.ofAccount && kind != PageKind.ACCOUNT) SettingsPage(PageKind.ACCOUNT, account) else null

    /** This page once the account [from] is called [to]. */
    fun renamed(from: String, to: String): SettingsPage = if (account == from) copy(account = to) else this

    /** For the saved instance state: the kind, then the account's name, which can hold any character. */
    fun encode(): String = kind.name + SEPARATOR + account.orEmpty()

    companion object {
        private const val SEPARATOR = '|'

        /** The page [encode] wrote, or null: none, or one this version does not know. */
        fun decode(text: String?): SettingsPage? {
            val kind = PageKind.entries.firstOrNull { it.name == text?.substringBefore(SEPARATOR) } ?: return null
            val account = text!!.substringAfter(SEPARATOR, "").ifEmpty { null }
            return if (kind.ofAccount == (account != null)) SettingsPage(kind, account) else null
        }

        /** [page] while there is something to show on it: an account's only while the phone has that account. */
        fun shown(page: SettingsPage?, accounts: Collection<String>): SettingsPage? =
            page?.takeIf { accounts.isNotEmpty() && (it.account == null || it.account in accounts) }
    }
}

/** The kinds of [SettingsPage]; [ofAccount]: it shows one account's settings. */
internal enum class PageKind(val ofAccount: Boolean) {
    ACCOUNT(true), CONTACTS(true), CALENDAR(true), EMAILS(true), SUBSCRIPTION(false), APP(false)
}

/** How many contacts and events of one account are on this phone; null where the phone would not say (no access). */
internal data class AccountCounts(val contacts: Int?, val events: Int?) {
    companion object {
        /**
         * The counts by account name. [contactOwners]: the address book account of each contact row, null: no access.
         * [calendars]: each calendar's id and account; [eventCalendars]: the calendar id of each event row, null as above.
         * An event of a calendar that is not in [calendars] (one that went between the two reads) counts for nobody.
         */
        fun of(contactOwners: List<String>?, calendars: Map<Long, String>, eventCalendars: List<Long>?, accounts: List<Owner>): Map<String, AccountCounts> {
            val contacts = contactOwners?.groupingBy { it }?.eachCount()
            val events = eventCalendars?.mapNotNull { calendars[it] }?.groupingBy { it }?.eachCount()
            return accounts.associate { a ->
                a.name to AccountCounts(contacts?.let { it[a.addressBook] ?: 0 }, events?.let { it[a.name] ?: 0 })
            }
        }

        /**
         * All of [counts] together, one for each account; null where any of them is, and for an account not counted yet
         * (just renamed or imported): a total without it would be wrong, and one of no account at all would say 0.
         */
        fun total(counts: Collection<AccountCounts?>): AccountCounts {
            fun sum(of: (AccountCounts) -> Int?): Int? =
                if (counts.isEmpty()) null else counts.map { c -> c?.let(of) ?: return null }.sum()
            return AccountCounts(sum { it.contacts }, sum { it.events })
        }
    }

    /** An account by its [name], and the name of the address book account its contacts are kept under. */
    data class Owner(val name: String, val addressBook: String) {
        override fun toString(): String = "Owner(${me.proton.sync.SecretFields.shown(name)}, ${me.proton.sync.SecretFields.shown(addressBook)})"
    }
}

/**
 * Whether the subscription card belongs on the overview: while it asks for something or says why nothing syncs. While the
 * subscription runs, trial included, the overview has only the row that opens its page.
 */
internal fun subscriptionNeedsUser(state: SubscriptionState): Boolean = when (state) {
    is SubscriptionState.Trial -> false
    is SubscriptionState.Active -> state.paymentFailed
    else -> true
}

/**
 * Whether a sync asked for on the settings screen at [asked] still waits to start: until its type has a result from after that
 * ([lastResult]), and a minute at the most. Not longer, and not by Android's own word for it: isSyncPending stays true after the
 * sync has ended on Android 14 and later.
 */
internal fun stillAskedFor(asked: Long, now: Long, lastResult: Long): Boolean = now - asked <= 60_000L && lastResult < asked

/** Contacts or calendar of one account for [needsAttention]: whether it syncs, and when it last did and last failed (0: never). */
internal data class TypeState(val on: Boolean, val synced: Long, val failed: Long)

/** One account for [needsAttention]. */
internal data class AccountState(val signInNeeded: Boolean, val types: List<TypeState>)

/**
 * Whether the overview's status asks the user to look: a type that is on failed after it last synced, or an account that
 * syncs anything must sign in again, which until 2.3.2 left the status at "Everything's synced".
 */
internal fun needsAttention(accounts: List<AccountState>): Boolean = accounts.any { a ->
    a.types.any { it.on && (a.signInNeeded || it.failed > 0L && it.failed > it.synced) }
}
