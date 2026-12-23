package me.proton.sync.crypto

/**
 * The check of a calendar key passphrase's signature (2.2.10, B-028). Pure, so it is tested without a device.
 *
 * Every member passphrase Proton hands out (GET calendar passphrase, MemberPassphrases[]) comes with a detached signature
 * over the decrypted passphrase, made by the key of the member's own address: when the calendar was made, when a share
 * was accepted or a holiday calendar joined (WebClients calendarKeys.ts signPassphrase, shareProton.ts, holidaysCalendar.ts).
 * Proton's web checks it against that address's keys before it unlocks the calendar key, and does not load the calendar
 * when it fails (calendarBootstrap/keys.ts getCalendarKeyPassphrase, calendarKeys.ts decryptPassphrase). The check is
 * what stops a passphrase made up by someone else, encrypted to the user's public address key with a calendar key of
 * their own, from taking the place of the real one: events written afterwards would be encrypted to that key.
 *
 * Before 2.2.10 the app read the signature and never checked it. It now checks it against the keys of the account's
 * addresses (each address key KeyManager opened; the web takes the member's address only, a subset of these). Through
 * 2.2.11 it only logged a result other than [Verdict.VERIFIED]. Since 2.2.12 (the owner, 2026-12-23) it goes by it ([Use]), as
 * Proton's web and its Android calendar do (CacheCalendarPassphraseUseCase), which do not open such a calendar.
 *
 * The bridge checks with go-crypto at this phone's clock and no margin, which takes a signature made after that clock for
 * expired whoever made it, where Proton's web checks with the server's clock: a phone that runs behind saw the passphrase
 * of a calendar made or shared moments before as not verified. Since 2.2.10 (from the contacts review) such a failure, of
 * a signature dated after the clock read before the check by at most two days (ContactCardSignature.datedAheadOfClock,
 * the contacts side's rule), is [Verdict.DATED_AHEAD]. The dates are the signature's own claim, unchecked, so the key is not
 * taken on them either: every sync checks a refused one again, and takes it once the clock has passed them.
 */
internal object CalendarPassphraseSignature {

    enum class Verdict {
        /** An address key of this account made the signature. */
        VERIFIED,

        /** No signature came with the passphrase. Proton's web refuses such a passphrase. */
        UNSIGNED,

        /** No address key of this account is open to check it with, so nothing was checked. */
        NO_ADDRESS_KEY,

        /** A signature came, and no address key of this account verifies it. Proton's web refuses such a passphrase. */
        NOT_VERIFIED,

        /**
         * A signature came that no address key of this account verifies while it is dated after this phone's clock, by at
         * most two days: go-crypto takes such a one for expired whoever made it, so nothing was decided (2.2.10).
         */
        DATED_AHEAD,

        /** The text is no passphrase of Proton's clients ([looksLikeAPassphrase]), so whose signature it carries says nothing (2.2.12). */
        NO_PASSPHRASE
    }

    /**
     * Whether [passphrase] can be a calendar's: Proton's clients write 32 random octets in base64 (calendarKeys.ts, generatePassphrase; its Android
     * calendar too). An address key signs other texts that Proton can read: the clear part of an event, the list of an address's keys. With
     * their signatures they would pass for the passphrase of a key somebody else made. Only the alphabet is asked for (base64 and hexadecimal
     * digits), as no document says what Proton's servers write for a holiday calendar. The passphrase of another calendar still passes, and
     * one of Proton Drive, here as in Proton's web: the signature does not say what it is for.
     */
    fun looksLikeAPassphrase(passphrase: String): Boolean =
        passphrase.length >= SHORTEST && passphrase.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in "+/=-_" }

    /**
     * The verdict on [signature], given how many address keys there are to check it with ([addressKeys]) and [verifies],
     * which tells whether any of them verifies it over the decrypted passphrase. [verifies] is not called without a
     * signature or a key. [datedAhead] tells whether the signature is dated after this phone's clock, read before the check
     * (ContactCardSignature.datedAheadOfClock), and is asked only when no key verified it.
     */
    fun verdict(
        signature: String?,
        addressKeys: Int,
        verifies: (String) -> Boolean,
        datedAhead: (String) -> Boolean = { false },
        /** [looksLikeAPassphrase] of the decrypted text. */
        aPassphrase: Boolean = true
    ): Verdict = when {
        signature.isNullOrBlank() -> Verdict.UNSIGNED
        !aPassphrase -> Verdict.NO_PASSPHRASE
        addressKeys == 0 -> Verdict.NO_ADDRESS_KEY
        verifies(signature) -> Verdict.VERIFIED
        datedAhead(signature) -> Verdict.DATED_AHEAD
        else -> Verdict.NOT_VERIFIED
    }

    /** Far below the 44 characters of a real one, far above a word. */
    private const val SHORTEST = 16

    /** What a calendar key is used for, by the [verdict] on its passphrase ([use]). */
    enum class Use {
        /** It reads events, and new ones can be encrypted to it. */
        ALL,

        /** It reads events and is never encrypted to. */
        READ,

        /** Not used, and its calendar is not synced ([Refused]). */
        NONE,
    }

    /** The key of a calendar is not taken: nothing says that its passphrase is the account's own. */
    class Refused(calendarId: String) : Exception("The key of cal=$calendarId is not taken: " + KeyAttention.CALENDAR_KEY)

    /**
     * What the key is used for. Only a verified one is ever written to. The calendar's [primary] key, the one events are written to, is
     * refused without that, and the calendar with it. An older key only reads events that lie on Proton already: Proton's web no longer
     * opens it at all where its passphrase was replaced, and refusing it would take those events' texts off the phone for nothing.
     */
    fun use(verdict: Verdict, primary: Boolean): Use = when {
        verdict == Verdict.VERIFIED -> Use.ALL
        primary -> Use.NONE
        else -> Use.READ
    }

    /**
     * The log line for [verdict] on the passphrase of calendar [calendarId], whose key is named by [keyRef] (a hash of the
     * armored key, never the key), with what becomes of the key ([use]). Names no person and no address.
     */
    fun logLine(verdict: Verdict, calendarId: String, keyRef: Int, use: Use): String {
        val subject = "Calendar key passphrase of cal=$calendarId (key $keyRef)"
        val then = when (use) {
            Use.ALL -> ""
            Use.READ -> "; the key only reads"
            Use.NONE -> "; the key is not taken and the calendar not synced"
        }
        return when (verdict) {
            Verdict.VERIFIED -> "$subject is signed by an address key of this account"
            Verdict.UNSIGNED -> "$subject came without a signature$then"
            Verdict.NO_ADDRESS_KEY -> "$subject was not checked: no address key of this account is open$then"
            Verdict.NOT_VERIFIED -> "$subject: its signature is not verified by any address key of this account$then"
            Verdict.DATED_AHEAD -> "$subject was not checked: its signature is dated after this phone's clock, which " +
                "takes it for expired; checked again at the next sync$then"
            Verdict.NO_PASSPHRASE -> "$subject is not in the form of one of Proton's, whatever signed it$then"
        }
    }
}
