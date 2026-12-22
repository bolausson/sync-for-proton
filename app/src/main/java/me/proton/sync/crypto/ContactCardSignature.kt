package me.proton.sync.crypto

import me.proton.sync.api.models.ContactCard

/**
 * The check of a contact card's signature (2.2.10, B-120, the contacts side of B-028). Pure, so it is tested without a
 * device.
 *
 * Proton's clients sign the signed card (type 2) and the encrypted and signed card (type 3) of a contact with the
 * account's primary user key (WebClients contacts/hooks/useSaveVCardContact.tsx: prepareVCardContacts(..., userKeysList[0]);
 * contacts/encrypt.ts prepareCardsFromVCard). A contact is always the account's own, so unlike an event part
 * ([EventPartSignature]) there is no author to look up: a signature no user key of the account verifies is a mismatch.
 * On a post-quantum account Proton's web writes cards with the v6 user key, and every card written before the opt-in
 * stays signed by the v4 one (B-061, B-113). Proton's web checks both kinds against the user keys of the account, every
 * one and nothing else (contacts/decrypt.ts, hooks/useVCardContact.tsx splitKeys(userKeysList)): the type 2 card over its
 * text without the spaces, tabs and carriage returns at its lines' ends (readSigned, stripTrailingSpaces), the type 3
 * card over its text as it decrypts (decryptSigned).
 *
 * What Proton does with a contact whose card fails, a signed card without a signature included (corrected in the B-120
 * review, F4: the first text said its web refused nothing). Its contact view shows the contact under the warning "The
 * verification of the contact details' signature failed." with a Re-sign button (contacts/view/ContactViewErrors.tsx).
 * Re-sign signs again, with the primary user key, the type 2 card of every contact whose type 2 card has a signature
 * that fails, and nothing else (contacts/globalOperations.ts resignAllContacts, resign.ts): a type 3 card that fails, or
 * a type 2 card without a signature, stays flagged until the contact is saved again. Its bulk export leaves the contact
 * out and counts it as failed (shared/lib/contacts/helpers/export.ts exportContact throws on any error); only the export
 * of the one contact open in its view keeps it. And Proton Mail does not send to an address of such a contact while its
 * type 2 card, the one that holds the pinned keys and encryption settings, fails: it asks "Re-sign contact" and removes
 * the recipient when the user declines (mail/encryptionPreferences.ts CONTACT_SIGNATURE_NOT_VERIFIED, mail-composer
 * useSendInfo.tsx).
 *
 * Until 2.2.10 ContactDecryptor checked both kinds and threw the result away, the type 2 card over its text as stored,
 * trailing spaces included, which is not what its signature covers. Now it checks them as Proton's web does
 * ([coveredText]) with the user keys of the account on this phone, v4 and v6 (KeyManager.checkCardSignature). Not with
 * the account ring (B-120 review F8): that one also holds the address keys and the calendar keys, among them keys other
 * people hold too, every member of a calendar shared with the account and every subscriber of a holiday calendar, so a
 * card one of them signed passed there. It logs the outcome by ids only, at most once an hour per account and kind
 * ([logKey], EventPartSignature.LogThrottle). The card is used whatever the outcome (B-120: logged, not refused).
 *
 * Two uploads are built on Proton's copy and sign what they take from it with the primary user key, after which Proton
 * Mail uses its pinned keys and encryption settings ([KEY_FIELDS]) without asking: a phone edit's upload, which carries
 * them over from Proton's copy, and the name repair, which uploads Proton's copy again. Until the owner's decision of
 * 2026-12-19 ("Leave those keys out") they were carried whatever the check said, with a log line (B-120 review F3). Now
 * [keyFieldsUse] decides from the cards that hold them: carried when every such card verified; those of a card that
 * failed left out (the phone edit sends the rest of the edit; the name repair, which promises to change the name only,
 * leaves such a contact alone); and when one could not be checked, the edit waits for a sync that can check it. Which
 * lines of a card are key fields is read as ez-vcard reads the text the upload is built on ([VCardLines], the second
 * review), and a signed card versions up to 2.2.7 signed vouches for its own ([keyFieldsVerdict]). Whether a user key is
 * missing here counts the user keys only, which alone sign contact cards (SyncUtils.userKeysIncomplete). A phone whose
 * clock runs behind sees a card signed moments before as not verified (go-crypto takes a signature made after the
 * phone's time for expired, where Proton's web checks with the server's time): such a check is no verdict
 * ([datedAheadOfClock]), so nothing is left out for it.
 */
internal object ContactCardSignature {

    enum class Verdict {
        /** A user key of this account verifies the signature over the text it covers. */
        VERIFIED,

        /**
         * Nothing was decided: no user key of this account is open on this phone to check it with, or its signature is
         * dated after this phone's clock, which go-crypto takes for expired whoever signed it ([datedAheadOfClock]).
         */
        NOT_CHECKED,

        /**
         * A signed card (type 2 or 3) without a signature: Proton's clients sign every one, and its web flags the contact.
         * For the key fields ([keyFieldsUse]) also a card no signature covers (type 0 or 1) that holds some.
         */
        UNSIGNED,

        /** No user key of this account verifies the signature. Proton's web flags the contact. */
        NOT_VERIFIED
    }

    /**
     * A contact's pinned keys and per-address encryption settings, which Proton Mail uses once the card that holds them
     * verifies (getPublicKeysVcardHelper reads them from the type 2 card): WebClients contacts/constants.ts
     * VCARD_KEY_FIELDS, the fields Proton's web puts in the signed card with FN, UID and EMAIL (SIGNED_FIELDS), as
     * ContactDecryptor.cardTexts does.
     */
    val KEY_FIELDS = setOf("KEY", "X-PM-MIMETYPE", "X-PM-ENCRYPT", "X-PM-ENCRYPT-UNTRUSTED", "X-PM-SIGN", "X-PM-SCHEME", "X-PM-TLS")

    /** Whether a property named [name] (with or without its vCard group, in any case) is one of the [KEY_FIELDS]. */
    fun isKeyField(name: String?): Boolean = name != null && name.trim().substringAfter('.').uppercase() in KEY_FIELDS

    /**
     * Whether a card's [text] holds one of the [KEY_FIELDS]: a property, read as ez-vcard reads it ([VCardLines]: its
     * line unfolded, a lone CR a line end), whose name is one. A value never counts.
     */
    fun hasKeyFields(text: String): Boolean =
        VCardLines.read(text).any { it.kind == VCardLines.Kind.PROPERTY && isKeyField(it.name) }

    /** Whether a card of [type] carries a signature Proton's web checks: the signed card and the encrypted and signed one. */
    fun isSigned(type: Int): Boolean = type == ContactCard.TYPE_SIGNED || type == ContactCard.TYPE_ENCRYPTED_AND_SIGNED

    /**
     * What the signature of a card of [type] covers, given the card's [text] (a type 3 card's as it decrypts): the signed
     * card without the spaces, tabs and carriage returns at its lines' ends, as Proton's web signs and checks it
     * (stripTrailingSpaces), the encrypted card exactly as it decrypts. The same texts ContactDecryptor.cardTexts signs
     * an upload over.
     */
    fun coveredText(type: Int, text: String): String =
        if (type == ContactCard.TYPE_SIGNED) ContactDecryptor.withoutTrailingSpaces(text) else text

    /**
     * The verdict on a signed card's [signature]. [check] answers whether a user key of the account verifies it over the
     * text it covers, or null when the account has no user key on this phone to check it with. It is not called without
     * a signature.
     */
    fun verdict(signature: String?, check: (String) -> Boolean?): Verdict {
        if (signature.isNullOrBlank()) return Verdict.UNSIGNED
        return when (check(signature)) {
            true -> Verdict.VERIFIED
            false -> Verdict.NOT_VERIFIED
            null -> Verdict.NOT_CHECKED
        }
    }

    /**
     * What an upload built on Proton's copy of a contact does with that copy's pinned keys and encryption settings
     * ([KEY_FIELDS]), the owner's decision of 2026-12-19 for B-120 ("Leave those keys out"): the upload signs what it
     * carries with the primary user key, and from then on Proton Mail uses it without asking, where it asks to re-sign a
     * contact whose signed card fails and uses none of its pins meanwhile.
     */
    enum class KeyFieldsUse {
        /** Every card that holds some verified, or no card holds any: they go up as before. */
        CARRY,

        /**
         * A card that holds some failed its check ([unvouched]: no user key verifies it with every key of the account
         * loaded, or no signature covers it): that card's are left out, the rest of the edit goes up as before.
         */
        LEAVE_OUT,

        /**
         * A card that holds some could not be checked ([Verdict.NOT_CHECKED], or [Verdict.NOT_VERIFIED] while a key of
         * the account is missing here, which may be the one that signed): nothing is dropped, the edit waits for a sync
         * that can check it.
         */
        WAIT
    }

    /** Whether the key fields of a card with [verdict] are not vouched for: the check failed, or no signature covers them. */
    fun unvouched(verdict: Verdict): Boolean = verdict == Verdict.NOT_VERIFIED || verdict == Verdict.UNSIGNED

    /**
     * What an upload does with the key fields of Proton's copy ([KeyFieldsUse]): [cards] is the verdict on each card of
     * that copy that holds some ([Verdict.UNSIGNED] for a type 0 or 1 card, which no signature covers; ContactDecryptor
     * .ReadCards.keyFieldCards, after [keyFieldsVerdict]), [userKeysIncomplete] whether the account's last key load left
     * one of its active user keys out of the ring cards are checked with (SyncUtils.userKeysIncomplete: the address keys
     * sign no card). A card that could not be checked decides first: leaving out what may well verify once every user key
     * is loaded would drop the user's own pins.
     */
    fun keyFieldsUse(cards: Collection<Verdict>, userKeysIncomplete: Boolean): KeyFieldsUse = when {
        cards.any { it == Verdict.NOT_CHECKED || (it == Verdict.NOT_VERIFIED && userKeysIncomplete) } -> KeyFieldsUse.WAIT
        cards.any { unvouched(it) } -> KeyFieldsUse.LEAVE_OUT
        else -> KeyFieldsUse.CARRY
    }

    /**
     * The verdict a card's key fields go by ([keyFieldsUse]): the card's own [verdict], except for a signed card (type
     * [type] 2) that holds some ([holdsKeyFields]) and failed: versions up to 2.2.7 signed that card over its text with
     * each line's end trimmed of every whitespace character (ContactCardResign.legacySignedText), where Proton's web trims
     * spaces, tabs and carriage returns only, so such a card fails whenever a line of it ends in a no-break space, say.
     * When its signature verifies over that text ([legacy]: true), the user's own key wrote its pins, and they are carried
     * as a verified card's (Proton's web flags the card all the same, and it is logged as failing); null (no user key open
     * any more) is no verdict. [legacy] is asked only then.
     */
    fun keyFieldsVerdict(type: Int, verdict: Verdict?, holdsKeyFields: Boolean, legacy: () -> Boolean?): Verdict? {
        if (type != ContactCard.TYPE_SIGNED || verdict != Verdict.NOT_VERIFIED || !holdsKeyFields) return verdict
        return when (legacy()) {
            true -> Verdict.VERIFIED
            false -> Verdict.NOT_VERIFIED
            null -> Verdict.NOT_CHECKED
        }
    }

    /**
     * A card's [text] without its key fields, rebuilt from its lines as read ([VCardLines], as ez-vcard reads them): every
     * property that is one ([isKeyField]) goes with its folds, and so do a fold of no property and every empty line; every
     * other line stays as it stood, folds included, the lines joined by CRLF (a lone CR ends a line here as it does for
     * ez-vcard). For the cards whose key fields an upload leaves out ([KeyFieldsUse.LEAVE_OUT]).
     */
    fun withoutKeyFields(text: String): String =
        VCardLines.read(text).filterNot { it.kind == VCardLines.Kind.PROPERTY && isKeyField(it.name) }
            .flatMap { it.raw }.joinToString("\r\n")

    /**
     * How far ahead of this phone's clock a signature may be dated and still be taken for one the clock cannot judge yet
     * ([datedAheadOfClock]): two days, far more than a phone that sets its time from the network is ever off by. Further
     * ahead, no clock explains it, and a server could otherwise hold an edit back for good with a signature dated years
     * ahead.
     */
    const val CLOCK_AHEAD_LIMIT_S = 2L * 24 * 60 * 60

    /**
     * Whether a card signature that did not verify was dated after this phone's clock ([nowSeconds], read before the
     * check), by at most [CLOCK_AHEAD_LIMIT_S]: [created] are the creation times its signature packets claim
     * (SignatureTimes). go-crypto takes such a signature for expired whoever made it, where Proton's web checks with the
     * server's clock, so the check is no verdict (KeyManager.checkCardSignature answers null): an upload built on the card
     * waits rather than leave out pins Proton Mail verifies and uses (B-120 review, CLOCK-SKEW-LEAVE-OUT), and the
     * one-time re-sign looks again later. The dates are the signature's own claim, unchecked: only ever a reason to wait.
     */
    fun datedAheadOfClock(created: List<Long>, nowSeconds: Long): Boolean =
        created.any { it > nowSeconds && it - nowSeconds <= CLOCK_AHEAD_LIMIT_S }

    /**
     * The line a phone edit's upload logs when it leaves out the key fields of the cards that failed
     * ([KeyFieldsUse.LEAVE_OUT]), once per contact and run (one upload). [cards] as for [keyFieldsUse], with each card's
     * type. Ids and card types only.
     */
    fun leftOutLine(contactId: String, cards: List<Pair<Int, Verdict>>): String {
        val failed = cards.filter { unvouched(it.second) }.joinToString("; ") { (type, verdict) ->
            "type $type: " + if (verdict == Verdict.UNSIGNED) "no signature covers it" else "no user key of this account verifies it"
        }
        return "Contact card of contact=$contactId: this upload leaves out the pinned keys and encryption settings of " +
            "Proton's copy that failed the signature check ($failed) and sends the rest of the edit; Proton Mail used " +
            "none of them while that card failed (B-120: left out)"
    }

    /**
     * Why an edit waits ([KeyFieldsUse.WAIT]): the line its hold logs, once per contact and run, and the reason its run
     * fails with. It holds DecryptionFailures' phrase, which picks the text the user reads (a key of the account missing:
     * sign in again if it lasts), as an edit waiting for such a key does. [userKeysIncomplete] as for [keyFieldsUse]. Ids only.
     */
    fun waitReason(contactId: String, userKeysIncomplete: Boolean): String =
        "Proton's copy of contact $contactId: the signature of the card holding its pinned keys and encryption settings " +
            "could not be checked (" +
            (if (userKeysIncomplete) "not every user key of the account is open here" else
                "no user key of this account is open on this phone, or the signature is dated after this phone's clock") +
            "), so the edit waits for a sync that can check it, as for a card that ${me.proton.sync.DecryptionFailures.MARKER} (B-120)"

    /** Whether a verdict is logged as a warning: every one but [Verdict.VERIFIED], a failed check or one not made. */
    fun warns(verdict: Verdict): Boolean = verdict != Verdict.VERIFIED

    /** The log key of a verdict: one account and one kind of outcome, each throttled on its own. */
    fun logKey(accountName: String, verdict: Verdict): String = "$accountName|${verdict.name}"

    /**
     * The log line for [verdict] on card type [cardType] of contact [contactId] (Proton's id), with the number of like
     * outcomes on the account [suppressed] since the last such line. Ids only: never a name, an address or a value.
     * [userKeysIncomplete] (SyncUtils.userKeysIncomplete: the account's last key load left one of its active user keys out
     * of the ring cards are checked with) turns a [Verdict.NOT_VERIFIED] into what it then is: the key that signed may be
     * the one missing here, a post-quantum account's v6 user key say, and Proton's web, which holds them all, may well
     * verify it. [datedAhead] ([datedAheadOfClock]) says why a [Verdict.NOT_CHECKED] was not checked.
     */
    fun logLine(
        verdict: Verdict,
        contactId: String,
        cardType: Int,
        suppressed: Int,
        userKeysIncomplete: Boolean = false,
        datedAhead: Boolean = false,
    ): String {
        val card = "Contact card of contact=$contactId (type $cardType)"
        val line = when (verdict) {
            Verdict.VERIFIED -> "$card is signed by a user key of this account"
            Verdict.NOT_CHECKED -> if (datedAhead) {
                "$card was not checked: its signature is dated after this phone's clock, which takes it for expired; " +
                    "checked again once the clock has passed that date"
            } else {
                "$card was not checked: no user key of this account is open on this phone"
            }
            Verdict.UNSIGNED -> "$card came without a signature, which Proton's web flags on the contact; " +
                "used all the same (B-120: logged, not refused)"
            Verdict.NOT_VERIFIED -> if (userKeysIncomplete) {
                "$card: no user key of this account on this phone verifies its signature, and not every user key of the " +
                    "account is open here, so Proton's web may well verify it; used all the same (B-120: logged, not refused)"
            } else {
                "$card: no user key of this account verifies its signature, which Proton's web flags on the contact; " +
                    "used all the same (B-120: logged, not refused)"
            }
        }
        return if (suppressed > 0) "$line ($suppressed more like it on this account since the last such line)" else line
    }
}
