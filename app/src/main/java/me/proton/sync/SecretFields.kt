package me.proton.sync

/**
 * How a credential shows when the object holding it is turned into text (2.2.10, found with B-023's session work): only
 * whether it is there, never the value, its length or a part of it. The same for key material, and for the account's
 * name and addresses, which the log never carries.
 *
 * A data class's generated toString prints every property, so the session (AccountSession), a refresh's new tokens
 * (TokenRefresher.Tokens), the sign-in's result with the password (SrpAuthHandler.LoginResult), the sign-in and refresh
 * models, a backup's account (BackupAccount) and an invitation's event with its session key
 * (CalendarInviteSender.EventInfo) gave their secrets away the moment one of them went into a log line, an exception's
 * message or a crash report. So did the user and address models with their encrypted keys and the key salts (UserInfo,
 * AddressInfo, UserKey, KeySaltInfo, and CalendarKey; review finding SH-3), the pair a password is guessed from offline.
 * Each of them overrides toString with this instead, and SecretFieldsTest holds every data class with such a property
 * to it.
 *
 * The same for personal data since B-117 (2.2.10): the names, addresses and notes of contacts and guests, events' titles
 * and places, the names users gave calendars, groups and rules, the cleartext vCards and iCal parts and lines, and the
 * apps that wrote an event (a line names those only with Verbose logging, LogNames). A model holding one shows its ids,
 * times and counts, which the logs need, and of such a value only whether it is set, of a collection of them only its
 * size. PersonalFieldsTest holds every data class with such a property to that. The account's own name on this phone
 * stays: every log line names its account by it, and LogRedaction masks the address in it. Found with it: the Manage
 * subscription links (billing.ManageLinks.Offered), whose query carries the subscription id, show only as set too.
 */
internal object SecretFields {

    /** What a data class would print for an absent value ("null", or nothing for an empty text), else "<redacted>". */
    fun shown(value: String?): String = when {
        value == null -> "null"
        value.isEmpty() -> ""
        else -> REDACTED
    }

    const val REDACTED = "<redacted>"
}
