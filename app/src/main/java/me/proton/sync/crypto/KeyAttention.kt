package me.proton.sync.crypto

/**
 * Keys Proton handed out that the app does not use as they are, and that only the user can put right: the account then says that it needs
 * attention, and why (2.2.12, the owner: "It should at least show that the account needs attention!"). The reasons a sync records, which
 * SyncNotificationHelper.friendlyMessageRes puts into words. Pure, but for the debug builds' [fixture].
 */
internal object KeyAttention {

    /** A calendar's own key is not known to be the account's (CalendarPassphraseSignature.Refused): the calendar is not synced. */
    const val CALENDAR_KEY = "the key of a calendar is not signed by this account"

    /**
     * An address of the account has no key the app can sign and encrypt with, but only ones that just decrypt (SecretKeyLock.Key.decryptsOnly) or
     * were refused for good (AddressKeyToken): nothing goes up to the calendars of that address until it has a new key, which its calendars then take.
     */
    const val ADDRESS_KEY = "an address of this account has no key the app can use to send"

    /** What sync-debug.sh key-fixture made up, "calendar" or "address", to see the messages; never set in a release build. */
    @Volatile var fixture: String? = null

    /**
     * Whether a calendar waits for a key of one of its addresses: none of its [members] (address, and whether it may write) is on an address with a key in use
     * ([own]), and one that may write is on an address with none the app can use ([unusable]). All in lower case.
     */
    fun waits(members: List<Pair<String, Boolean>>, own: Set<String>, unusable: Set<String>): Boolean =
        members.none { it.first in own } && members.any { it.second && it.first in unusable }
}
