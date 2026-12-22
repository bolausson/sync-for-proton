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
 * addresses (each address key KeyManager opened; the web takes the member's address only, a subset of these) and, as
 * the backlog item asks, only logs a result other than [Verdict.VERIFIED] for now: a mistake in the check must not lock a
 * real account out of its calendars. Refusing is a later decision, made from what the logs show.
 *
 * The bridge checks with go-crypto at this phone's clock and no margin, which takes a signature made after that clock for
 * expired whoever made it, where Proton's web checks with the server's clock: a phone that runs behind saw the passphrase
 * of a calendar made or shared moments before as not verified. Since 2.2.10 (from the contacts review) such a failure, of
 * a signature dated after the clock read before the check by at most two days (ContactCardSignature.datedAheadOfClock,
 * the contacts side's rule), is [Verdict.DATED_AHEAD], no failure. The dates are the signature's own claim, unchecked:
 * a refusal built on these verdicts would have to check such a signature again once the clock has passed them.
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
        DATED_AHEAD
    }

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
        datedAhead: (String) -> Boolean = { false }
    ): Verdict = when {
        signature.isNullOrBlank() -> Verdict.UNSIGNED
        addressKeys == 0 -> Verdict.NO_ADDRESS_KEY
        verifies(signature) -> Verdict.VERIFIED
        datedAhead(signature) -> Verdict.DATED_AHEAD
        else -> Verdict.NOT_VERIFIED
    }

    /**
     * The log line for [verdict] on the passphrase of calendar [calendarId], whose key is named by [keyRef] (a hash of the
     * armored key, never the key). Names no person and no address.
     */
    fun logLine(verdict: Verdict, calendarId: String, keyRef: Int): String {
        val subject = "Calendar key passphrase of cal=$calendarId (key $keyRef)"
        return when (verdict) {
            Verdict.VERIFIED -> "$subject is signed by an address key of this account"
            Verdict.UNSIGNED -> "$subject came without a signature; used all the same (B-028: logged, not refused yet)"
            Verdict.NO_ADDRESS_KEY -> "$subject was not checked: no address key of this account is open"
            Verdict.NOT_VERIFIED -> "$subject: its signature is not verified by any address key of this account; " +
                "used all the same (B-028: logged, not refused yet)"
            Verdict.DATED_AHEAD -> "$subject was not checked: its signature is dated after this phone's clock, which " +
                "takes it for expired; checked again when the app next unlocks the key after that date"
        }
    }
}
