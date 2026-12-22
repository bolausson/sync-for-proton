package me.proton.sync.crypto

import me.proton.sync.calendar.canonicalizeEmailByGuess

/**
 * The check of a calendar event part's signature (2.2.10, the event side of B-028). Pure, so it is tested without a
 * device.
 *
 * Proton's clients sign each signed part of an event (types 2 and 3 of SharedEvents, CalendarEvents and the rest) with the
 * key of the address that wrote it, which the part names as its Author. Proton's web fetches that author's public keys
 * (packages/calendar/author.ts getAuthorPublicKeysMap) and checks every part against them (crypto/decrypt.ts
 * verifySignedCard and decryptCard); when the bytes do not verify and the text has the trailing spaces or bare line feeds
 * older clients signed it with, it checks again in that legacy text form (getNeedsLegacyVerification, getVerifiedLegacy).
 * A signature that does not verify, or that it has no key to check, it shows without refusing the event. A signed part
 * without a signature it refuses: decryptAndVerifyCalendarEvent throws ("Signed card is missing signature", "Encrypted and
 * signed card is missing signature"), so the event does not open there (corrected in the second 2.2.10 round's review, F5).
 *
 * Until 2.2.10 CalendarDecryptor checked the signature against this account's keys and threw the result away. Now the
 * outcome is logged where it needs a look, by ids only, at most once an hour per calendar and kind ([LogThrottle]), so a
 * bad key cannot flood the log, and the part is used all the same, as B-028 does for calendar key passphrases: a mistake in
 * the check must not cost anyone an event. The app holds only this account's keys, so a part written by someone else (an
 * invitation's organiser, another member of a calendar shared with the account) cannot be checked here and is
 * [Verdict.NOT_CHECKED], never a mismatch; a part one of the account's own addresses wrote that no key of the account
 * verifies, in the legacy form either, is [Verdict.NOT_VERIFIED], and a signed part without a signature
 * [Verdict.UNSIGNED], an event Proton's web would not open. Both are used by B-028's rule (logged, not refused); refusing
 * either is a later decision, made from what the logs show.
 *
 * The check runs on the account ring (KeyManager.checkSignature), which tells a check not made from a failed one: with no
 * key of the account open on this phone, none loaded or a sign-out closing them during the check, nothing was checked
 * ([Verdict.NO_KEYS]). Until the B-120 review (F7) a missing ring read as verified and a closed one as a mismatch. The
 * bridge checks with go-crypto at this phone's clock and no margin, which takes a signature made after that clock for
 * expired whoever made it, where Proton's web checks with the server's clock: a phone that runs behind saw a part signed
 * moments before as one no key of the account verifies. Since 2.2.10 (from the contacts review) such a failure, of a
 * signature dated after the clock read before the check by at most two days (ContactCardSignature.datedAheadOfClock, the
 * contacts side's rule, the dates read by SignatureTimes), is no verdict but [Verdict.DATED_AHEAD], neither a failure
 * nor [Verdict.NO_KEYS]. The dates are the signature's own claim, unchecked, so a refusal built on these verdicts would
 * have to check such a signature again once the clock has passed them. That
 * ring holds the account's user, address and calendar keys, and a calendar key is held by others too (every member of a
 * calendar shared with the account, every subscriber of a holiday calendar), so a part one of them signed passes here
 * where Proton's web, which checks a part against its author's address keys only, would flag it. While the verdict only
 * decides a log line that is no harm; a refusal built on it would have to check against the address keys alone.
 */
internal object EventPartSignature {

    /** Who wrote a part, as its Author names it: one of this account's addresses, someone else, or nobody named. */
    enum class Author { OWN, OTHER, UNKNOWN }

    enum class Verdict {
        /** A key of this account verifies the signature over the part as Proton holds it. */
        VERIFIED,

        /** A key of this account verifies it over the legacy text form older Proton clients signed ([legacyText]). */
        VERIFIED_LEGACY,

        /** Written by an address that is not this account's (or none is named): its key is not on this phone. */
        NOT_CHECKED,

        /**
         * No key of this account is open on this phone to check it with: none loaded, or a sign-out closed them during the
         * check (KeyManager.checkSignature answers null). Nothing was checked, which is no mismatch.
         */
        NO_KEYS,

        /**
         * This account's own part whose signature did not verify while dated after this phone's clock, by at most two
         * days (ContactCardSignature.datedAheadOfClock): go-crypto takes such a one for expired whoever made it, where
         * Proton's web checks with the server's clock, so nothing was decided (2.2.10). Its next read after that date
         * checks it.
         */
        DATED_AHEAD,

        /** A signed part (type 2 or 3) without a signature. Proton's clients sign every one, and its web does not open such an event. */
        UNSIGNED,

        /** Written by one of this account's addresses, and no key of the account verifies it, as signed or in the legacy form. */
        NOT_VERIFIED
    }

    /**
     * Whether a verdict is logged as a warning: the two that need a look. The others are logged as debug lines, a check
     * not made ([Verdict.NOT_CHECKED], [Verdict.NO_KEYS], [Verdict.DATED_AHEAD]) among them.
     */
    fun warns(verdict: Verdict): Boolean = verdict == Verdict.UNSIGNED || verdict == Verdict.NOT_VERIFIED

    /**
     * The forms of this account's addresses ([addresses]) an Author is compared in: as written, lowercased, and as Proton
     * canonicalises them (canonicalizeEmailByGuess: on Proton's own domains without dots, hyphens, underscores and the
     * plus alias, the form web looks the author's keys up by).
     */
    fun ownForms(addresses: Collection<String>): Set<String> =
        addresses.map { it.trim() }.filter { it.isNotEmpty() }
            .flatMap { listOf(it.lowercase(), canonicalizeEmailByGuess(it)) }
            .toSet()

    /** Who wrote a part whose Author is [author], given this account's address forms ([ownForms]). */
    fun author(author: String?, ownForms: Set<String>): Author {
        val named = author?.trim()?.takeIf { it.contains('@') } ?: return Author.UNKNOWN
        return if (named.lowercase() in ownForms || canonicalizeEmailByGuess(named) in ownForms) Author.OWN else Author.OTHER
    }

    /**
     * The verdict on a part's [signature]. [verifies] checks it over the part's text with the keys of this account,
     * [verifiesLegacy] over [legacyText] of it; the latter only for a part this account wrote ([author]) whose text has the
     * legacy form at all ([legacyForm], from [needsLegacy]), as Proton's web tries it only when the first check fails.
     * Either answers null when no key of the account is open on this phone to check with ([Verdict.NO_KEYS]). Neither is
     * called without a signature. [datedAhead] tells whether the signature is dated after this phone's clock, read before
     * the checks (ContactCardSignature.datedAheadOfClock): asked only of this account's own part whose check failed, which
     * is then [Verdict.DATED_AHEAD], with no legacy check, which the clock fails the same way.
     */
    fun verdict(
        signature: String?,
        author: Author,
        legacyForm: Boolean,
        verifies: (String) -> Boolean?,
        verifiesLegacy: (String) -> Boolean?,
        datedAhead: (String) -> Boolean = { false }
    ): Verdict {
        if (signature.isNullOrBlank()) return Verdict.UNSIGNED
        return when (verifies(signature)) {
            true -> Verdict.VERIFIED
            null -> Verdict.NO_KEYS
            false -> when {
                author != Author.OWN -> Verdict.NOT_CHECKED
                datedAhead(signature) -> Verdict.DATED_AHEAD
                !legacyForm -> Verdict.NOT_VERIFIED
                else -> when (verifiesLegacy(signature)) {
                    true -> Verdict.VERIFIED_LEGACY
                    null -> Verdict.NO_KEYS
                    false -> Verdict.NOT_VERIFIED
                }
            }
        }
    }

    /**
     * Whether [text] has what older clients changed before signing it as text: a space before a CRLF, or a line feed
     * without its carriage return (Proton's web, crypto/decrypt.ts getNeedsLegacyVerification).
     */
    fun needsLegacy(text: String): Boolean = text.contains(" \r\n") || text.replace("\r\n", "").contains('\n')

    /**
     * [text] as those clients signed it: each line without its trailing spaces, tabs and carriage returns, the lines joined
     * by CRLF (OpenPGP.js removeTrailingSpaces, then its line-ending canonicalisation for text data).
     */
    fun legacyText(text: String): String = text.split('\n').joinToString("\r\n") { it.trimEnd(' ', '\t', '\r') }

    /** The log key of a verdict: one calendar of one account and one kind of outcome, each throttled on its own. */
    fun logKey(accountName: String, calendarId: String, verdict: Verdict): String = "$accountName|$calendarId|${verdict.name}"

    /**
     * The log line for [verdict] on part type [partType] of event [eventId] in calendar [calendarId], with the number of
     * like outcomes of that calendar [suppressed] since the last such line. Ids only: never the Author, an address or text.
     */
    fun logLine(verdict: Verdict, eventId: String, partType: Int, calendarId: String, suppressed: Int): String {
        val part = "Event part of event=$eventId (type $partType, cal=$calendarId)"
        val line = when (verdict) {
            Verdict.VERIFIED -> "$part is signed by a key of this account"
            Verdict.VERIFIED_LEGACY -> "$part is signed by a key of this account, in the legacy text form older Proton clients signed"
            Verdict.NOT_CHECKED -> "$part was not checked: an address that is not this account's wrote it (an invitation's " +
                "organiser, another member of a shared calendar), and this phone has no key of it"
            Verdict.NO_KEYS -> "$part was not checked: no key of this account is open on this phone"
            Verdict.DATED_AHEAD -> "$part was not checked: its signature is dated after this phone's clock, which takes it " +
                "for expired; its next read after that date checks it"
            Verdict.UNSIGNED -> "$part came without a signature, which Proton's web refuses; used all the same (B-028: logged, not refused)"
            Verdict.NOT_VERIFIED -> "$part was written by an address of this account, and no key of the account verifies its " +
                "signature; used all the same (B-028: logged, not refused)"
        }
        return if (suppressed > 0) "$line ($suppressed more like it in this calendar since the last such line)" else line
    }

    /**
     * At most one line an [intervalMillis] per key ([logKey]): [admit] answers the number of lines held back since the last
     * one it let through, or null to hold this one back. Thread-safe; [now] is the caller's monotonic clock.
     */
    class LogThrottle(private val intervalMillis: Long) {
        private class Slot(val loggedAt: Long, var heldBack: Int)

        private val slots = HashMap<String, Slot>()

        @Synchronized
        fun admit(key: String, now: Long): Int? {
            val slot = slots[key]
            if (slot != null && now >= slot.loggedAt && now - slot.loggedAt < intervalMillis) {
                slot.heldBack++
                return null
            }
            slots[key] = Slot(now, 0)
            return slot?.heldBack ?: 0
        }
    }
}
