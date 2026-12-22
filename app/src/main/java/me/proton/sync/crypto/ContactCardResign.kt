package me.proton.sync.crypto

import me.proton.sync.api.models.ContactCard

/**
 * Which encrypted and signed contact cards (type 3) the one-time re-sign takes (2.2.10, B-100, the owner's decision of
 * 2026-12-19 "Re-sign them once"; contacts.ContactCardResignPass runs it). Pure, so it is tested without a device.
 *
 * Versions up to 2.2.7 encrypted a contact's type 3 card over one text and signed it over another: the text with every
 * line's end trimmed ([legacySignedText]; KeyManager.signWithUserKey(..., stripTrailingSpaces = true) through 2.2.7, a
 * binary signature with the primary user key, see the B-100 fix, commit afdf0acc). Proton's web checks that signature
 * over the text exactly as it decrypts, so every such card with a line ending in a space or a tab (a long note or address
 * folded next to a space) shows "signature could not be verified" in Proton Mail until the contact is saved again, and
 * web's Re-sign, which signs type 2 cards only, cannot clear it.
 *
 * A server can put content of its own into a type 3 card, since encrypting needs only the account's public key, but it
 * cannot sign it. So a card is re-signed only when its own signature verifies, with the user keys of the account
 * (KeyManager.checkCardSignature, as the sync checks a card), over its decrypted text transformed the way those versions
 * transformed it before signing: that proves the user's own key wrote it ([Verdict.RESIGN]). And only a text those
 * versions could have encrypted ([couldBeLegacyText]: lines joined by LF, no whitespace at its end), which leaves a server
 * no other freedom than the whitespace at the ends of its lines, which their signature never covered either. Every other
 * card that fails is left alone ([Verdict.LEAVE]), and Proton Mail keeps warning about it, as it should. A card that
 * verifies already is never touched ([Verdict.VERIFIES]). The re-signed card keeps its decrypted text byte for byte,
 * nothing of the phone's, encrypted and signed again as the app encrypts and signs a type 3 card ([resignedCards]); the
 * contact's other cards go up as Proton has them.
 */
internal object ContactCardResign {

    /**
     * What versions up to 2.2.7 signed a type 3 card's [text] over: each line, split at CRLF, LF or CR, without the
     * whitespace at its end (Kotlin's trimEnd(): every character isWhitespace() takes, the no-break space included), the
     * lines joined by LF. Exactly their KeyManager.signWithUserKey(data, stripTrailingSpaces = true).
     */
    fun legacySignedText(text: String): String = text.lines().joinToString("\n") { it.trimEnd() }

    /**
     * Whether [text] could be a type 3 card's text as versions up to 2.2.7 encrypted it (ContactDecryptor
     * .stripType2Properties then: its lines joined by LF by appendLine, the whole trimmed at its end): no CR anywhere and
     * no whitespace at its end. A text that differs only there from one they encrypted signs the same ([legacySignedText]),
     * so without this a server could re-encrypt such a card with other line ends and have them signed.
     */
    fun couldBeLegacyText(text: String): Boolean = '\r' !in text && (text.isEmpty() || !text.last().isWhitespace())

    enum class Verdict {
        /** Its signature verifies over its text as it decrypts, as Proton's web checks it: nothing to do. */
        VERIFIES,

        /** Its signature verifies only over [legacySignedText] of a text those versions could have written: re-signed. */
        RESIGN,

        /** It has no signature, or its signature verifies over neither text: content no user key vouches for, left alone. */
        LEAVE,

        /**
         * No user key of the account could check it, or its signature is dated after this phone's clock (go-crypto takes
         * it for expired whoever made it; ContactCardSignature.datedAheadOfClock), or the account's keys were not there to
         * decrypt it (ContactDecryptor.resignPlan: no ring, or one a sign-out or a restore closed meanwhile): nothing is
         * decided.
         */
        NOT_CHECKED
    }

    /**
     * The verdict on a type 3 card with [signature] and decrypted [text]. [check] answers whether a user key of the account
     * verifies the signature over the text it is given, or null when it cannot tell (no user key open to check with, or a
     * signature dated after this phone's clock: KeyManager.checkCardSignature); it is never called without a signature,
     * and over [legacySignedText] only when the text itself failed and could be one of theirs.
     */
    fun verdict(signature: String?, text: String, check: (String) -> Boolean?): Verdict {
        if (signature.isNullOrBlank()) return Verdict.LEAVE
        when (check(text)) {
            true -> return Verdict.VERIFIES
            null -> return Verdict.NOT_CHECKED
            false -> Unit
        }
        if (!couldBeLegacyText(text)) return Verdict.LEAVE
        val legacy = legacySignedText(text)
        if (legacy == text) return Verdict.LEAVE
        return when (check(legacy)) {
            true -> Verdict.RESIGN
            false -> Verdict.LEAVE
            null -> Verdict.NOT_CHECKED
        }
    }

    /**
     * One contact's type 3 cards as ContactDecryptor.resignPlan judged them: [verdicts] by the card's place in the contact's
     * cards, [texts] the decrypted text of each card to re-sign, by its place; [undecryptable] when a type 3 card did not
     * decrypt, which keeps the whole contact untouched; [decrypted] every type 3 card's text as it decrypted, by its place,
     * for what the look makes of phone copies versions up to 2.2.9 left short (2.2.10, ContactDecryptor.legacyReading), so
     * no card is decrypted twice. Never printed: no toString of its own, as a data class would print the texts.
     */
    class Plan(
        val verdicts: Map<Int, Verdict>,
        val texts: Map<Int, String>,
        val undecryptable: Boolean,
        val decrypted: Map<Int, String> = emptyMap(),
    )

    /** What the pass does with a contact ([of]). */
    enum class ContactVerdict {
        /** Every type 3 card verifies (or it has none): nothing to do. */
        CLEAN,

        /** A type 3 card is one to re-sign: those cards are, every other card goes up as Proton has it. */
        RESIGN,

        /** A type 3 card fails and is no card versions up to 2.2.7 signed: left alone. */
        LEAVE,

        /** A type 3 card did not decrypt: never touched. */
        UNDECRYPTABLE,

        /** A card could not be checked: nothing is decided, and the pass stops. */
        NOT_CHECKED
    }

    /**
     * What the pass does with the contact [plan] judged: UNDECRYPTABLE when a card did not decrypt, else NOT_CHECKED when
     * one could not be checked, else RESIGN when one is to be re-signed (a card left alone beside it goes up as it is),
     * else LEAVE when one fails, else CLEAN.
     */
    fun of(plan: Plan): ContactVerdict = when {
        plan.undecryptable -> ContactVerdict.UNDECRYPTABLE
        plan.verdicts.values.any { it == Verdict.NOT_CHECKED } -> ContactVerdict.NOT_CHECKED
        plan.verdicts.values.any { it == Verdict.RESIGN } -> ContactVerdict.RESIGN
        plan.verdicts.values.any { it == Verdict.LEAVE } -> ContactVerdict.LEAVE
        else -> ContactVerdict.CLEAN
    }

    /**
     * The cards an update sends for a contact re-signed: [cards] in Proton's order, each card [texts] names (by its place)
     * replaced by a type 3 card of its decrypted text, unchanged, [encrypt]ed and [sign]ed (the signature over that same
     * text, as ContactDecryptor.cardTexts signs a type 3 card); every other card as Proton has it, its data and signature
     * included.
     */
    fun resignedCards(
        cards: List<ContactCard>,
        texts: Map<Int, String>,
        encrypt: (String) -> String,
        sign: (String) -> String,
    ): List<ContactCard> = cards.mapIndexed { place, card ->
        val text = texts[place] ?: return@mapIndexed card
        ContactCard(type = ContactCard.TYPE_ENCRYPTED_AND_SIGNED, data = encrypt(text), signature = sign(text))
    }
}
