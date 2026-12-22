package me.proton.sync.crypto

import me.proton.sync.SyncLog
import me.proton.sync.SyncUtils
import me.proton.sync.api.models.ContactCard
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Decrypts Proton contact cards and merges them into a single vCard string.
 *
 * Proton contacts store data across multiple cards:
 * - Type 0 (Cleartext): plaintext vCard, no signature
 * - Type 1 (Encrypted): PGP-encrypted vCard (rare)
 * - Type 2 (Signed): plaintext vCard with detached PGP signature
 * - Type 3 (Encrypted+Signed): PGP-encrypted vCard with detached signature
 *
 * Typically Type 3 contains sensitive fields (phone, address, notes)
 * while Type 0/2 contains email+name for server-side search.
 */

/**
 * A contact card that did not decrypt (ContactDecryptor, 2.2.9): the contact is left as it is on the phone, and the run
 * counts it as a failure and says so (me.proton.sync.DecryptionFailures) instead of reporting success. The usual cause is
 * a user key of the account that is not loaded.
 */
class ContactDecryptionFailed(message: String, cause: Throwable) : Exception(message, cause)

@Singleton
class ContactDecryptor @Inject constructor(
    private val keyManager: KeyManager
) {
    /**
     * Decrypt and merge all contact cards into a single vCard string, and check the signed cards' signatures
     * ([checkSignature]: logged, never refused). [readCards] with the merged card only.
     *
     * @param accountName The account whose key ring to use for decryption
     * @param contactId Proton's id of the contact, which a signature check's log line names (never its name)
     * @param cards The contact's card array from the API
     * @return Merged vCard string containing all properties from all cards, the UID from the signed
     *   card when it has one ([withoutStrayUids])
     */
    fun decryptAndMergeCards(accountName: String, contactId: String, cards: List<ContactCard>): String =
        readCards(accountName, contactId, cards).vCard

    /**
     * What [readCards] read of a contact (2.2.10, B-120): its merged card ([decryptAndMergeCards]), and for an upload built
     * on it (ContactCardSignature.KeyFieldsUse, the owner's "Leave those keys out") [keyFieldCards], the type and verdict of
     * each card that holds pinned keys or encryption settings (ContactCardSignature.KEY_FIELDS; UNSIGNED for a type 0 or 1
     * card, which no signature covers; empty when no card holds any), and [vouchedVCard], the merged card without those of
     * the cards that failed (ContactCardSignature.unvouched), [vCard] itself when none failed.
     */
    internal class ReadCards(
        val vCard: String,
        val keyFieldCards: List<Pair<Int, ContactCardSignature.Verdict>>,
        val vouchedVCard: String,
        /** The cards' texts the merges read ([readOf]). */
        private val texts: List<String>,
    ) {
        /**
         * [vCard] as the merges read the cards until 2.2.10 ([trimmedReading]), for an upload built on the contact's copy
         * to give back the text such a download cut on the phone (ProtonFieldForms.restoreTrimmed); null where it reads
         * the same, as nearly every card does. Read only when asked.
         */
        fun trimmedVCard(): String? = trimmedReading(texts).takeIf { it != vCard }
    }

    /**
     * [decryptAndMergeCards] with what an upload built on the contact's copy needs to know of its key fields
     * ([ReadCards.keyFieldCards], [ReadCards.vouchedVCard]).
     */
    internal fun readCards(accountName: String, contactId: String, cards: List<ContactCard>): ReadCards {
        val vCardParts = mutableListOf<Pair<Int, String>>()
        // The signed cards (types 2 and 3) with their place among the parts, a type 3 card's text as it decrypts, for the
        // signature check.
        val signedCards = mutableListOf<Pair<ContactCard, Int>>()

        for (card in cards) {
            val vCardData = when (card.type) {
                ContactCard.TYPE_CLEARTEXT, ContactCard.TYPE_SIGNED -> card.data
                ContactCard.TYPE_ENCRYPTED, ContactCard.TYPE_ENCRYPTED_AND_SIGNED -> {
                    // Decrypted when it is a PGP message; one that is plaintext despite its type is read as it is
                    if (card.data.trimStart().startsWith("-----BEGIN PGP")) decryptCard(accountName, card.data) else card.data
                }
                else -> {
                    logUnknownType(accountName, contactId, card.type)
                    continue
                }
            }
            vCardParts.add(card.type to vCardData)
            if (ContactCardSignature.isSigned(card.type)) signedCards.add(card to vCardParts.lastIndex)
        }
        // Once every card has been read: a contact that does not decrypt fails as before, with no line about its signatures.
        // Each signed card's verdict as its key fields go by it: a signed card versions up to 2.2.7 signed vouches for its own.
        val verdicts = arrayOfNulls<ContactCardSignature.Verdict>(vCardParts.size)
        for ((card, part) in signedCards) {
            val text = vCardParts[part].second
            verdicts[part] = keyFieldsVerdict(accountName, contactId, card, text, checkSignature(accountName, contactId, card, text))
        }
        return readOf(vCardParts, verdicts.asList())
    }

    /**
     * The verdict the key fields of a signed [card] go by (ContactCardSignature.keyFieldsVerdict, the second B-120 review):
     * its own [verdict], or VERIFIED for a signed card (type 2) whose signature fails over the text Proton's web checks but
     * verifies over the one versions up to 2.2.7 signed it over (ContactCardResign.legacySignedText, the user keys only):
     * the user's own key wrote its pins. Asked only of a type 2 card that failed and holds key fields. Logged by ids only,
     * as throttled as the signature lines; nothing here throws.
     */
    private fun keyFieldsVerdict(
        accountName: String,
        contactId: String,
        card: ContactCard,
        text: String,
        verdict: ContactCardSignature.Verdict,
    ): ContactCardSignature.Verdict? {
        val holds = card.type == ContactCard.TYPE_SIGNED && verdict == ContactCardSignature.Verdict.NOT_VERIFIED && ContactCardSignature.hasKeyFields(text)
        val keyVerdict = ContactCardSignature.keyFieldsVerdict(card.type, verdict, holds) {
            try {
                keyManager.checkCardSignature(accountName, ContactCardResign.legacySignedText(text), card.signature.orEmpty())
            } catch (e: Throwable) {
                null
            }
        }
        if (keyVerdict == ContactCardSignature.Verdict.VERIFIED && verdict != keyVerdict &&
            signatureLog.admit("$accountName|LEGACY_SIGNED", android.os.SystemClock.elapsedRealtime()) != null
        ) {
            SyncLog.d(TAG, "Contact card of contact=$contactId (type 2) verifies over the text versions up to 2.2.7 signed: its pinned keys and encryption settings are the user's own (B-120)")
        }
        return keyVerdict
    }

    /** At most one line an hour per account and kind of outcome ([ContactCardSignature.logKey]); one for the whole app. */
    private val signatureLog = EventPartSignature.LogThrottle(60 * 60 * 1000L)

    /**
     * Check a signed card's signature over the text it covers ([ContactCardSignature.coveredText]; [text] is a type 3
     * card's as it decrypts) with the user keys of the account (KeyManager.checkCardSignature, as Proton's web), log the
     * outcome and answer it (ContactCardSignature, 2.2.10, B-120). Until 2.2.10 the result was thrown away. Logged by ids
     * only and at most once an hour per account and kind ([signatureLog]); the card is used whatever the outcome (B-120:
     * logged, not refused, though Proton's web flags such a contact and Proton Mail asks to re-sign it before it sends to
     * it; see ContactCardSignature), and nothing here throws: a check that throws is [ContactCardSignature.Verdict.NOT_CHECKED],
     * as is one of a signature dated after this phone's clock, which the line says.
     */
    private fun checkSignature(accountName: String, contactId: String, card: ContactCard, text: String): ContactCardSignature.Verdict = try {
        val covered = ContactCardSignature.coveredText(card.type, text)
        val verdict = ContactCardSignature.verdict(card.signature) { keyManager.checkCardSignature(accountName, covered, it) }
        signatureLog.admit(ContactCardSignature.logKey(accountName, verdict), android.os.SystemClock.elapsedRealtime())?.let { heldBack ->
            // A user key missing here may have signed it; the address keys sign no card (SyncUtils.userKeysIncomplete)
            val userKeysIncomplete = verdict == ContactCardSignature.Verdict.NOT_VERIFIED && SyncUtils.userKeysIncomplete(accountName)
            val datedAhead = verdict == ContactCardSignature.Verdict.NOT_CHECKED &&
                ContactCardSignature.datedAheadOfClock(SignatureTimes.created(card.signature), System.currentTimeMillis() / 1000)
            val line = ContactCardSignature.logLine(verdict, contactId, card.type, heldBack, userKeysIncomplete, datedAhead)
            if (ContactCardSignature.warns(verdict)) SyncLog.w(TAG, line) else SyncLog.d(TAG, line)
        }
        verdict
    } catch (e: Throwable) {
        if (signatureLog.admit("$accountName|ERROR", android.os.SystemClock.elapsedRealtime()) != null) {
            SyncLog.w(TAG, "Contact card of contact=$contactId (type ${card.type}): its signature could not be checked: ${e.message}")
        }
        ContactCardSignature.Verdict.NOT_CHECKED
    }

    /**
     * The one-time re-sign's look at a contact's cards (ContactCardResign, B-100, the owner's "Re-sign them once"): each
     * encrypted and signed card (type 3) decrypted and judged ([ContactCardResign.verdict]) with the user keys of the account
     * only (KeyManager.checkCardSignature, as the sync checks a card), over its text as it decrypts and over the text
     * versions up to 2.2.7 signed instead. Only an armored PGP message can be one they wrote: a card that is plaintext
     * despite its type is never re-signed. A type 3 card that no key of the account opens makes the contact one never
     * touched ([ContactCardResign.Plan.undecryptable]). One that did not decrypt because the account's keys were not
     * there (no ring on this phone, or one a sign-out or a restore over the account closed meanwhile:
     * KeyManager.decryptWithOpenKeys) is no verdict, [ContactCardResign.Verdict.NOT_CHECKED], which stops the pass with the
     * contact still owed (2.2.10, the third B-120 review, RESIGN-UNDECRYPTABLE-SETTLED: it used to settle the contact for
     * good). No other card is read, nothing is logged, and nothing is sent.
     */
    internal fun resignPlan(accountName: String, cards: List<ContactCard>): ContactCardResign.Plan {
        val verdicts = HashMap<Int, ContactCardResign.Verdict>()
        val texts = HashMap<Int, String>()
        val decrypted = HashMap<Int, String>()
        for ((place, card) in cards.withIndex()) {
            if (card.type != ContactCard.TYPE_ENCRYPTED_AND_SIGNED) continue
            val armored = card.data.trimStart().startsWith("-----BEGIN PGP")
            val text = if (!armored) card.data else try {
                keyManager.decryptWithOpenKeys(accountName, card.data)
            } catch (e: Exception) {
                return ContactCardResign.Plan(verdicts, emptyMap(), undecryptable = true)
            }
            if (text == null) {
                verdicts[place] = ContactCardResign.Verdict.NOT_CHECKED
                return ContactCardResign.Plan(verdicts, emptyMap(), undecryptable = false)
            }
            decrypted[place] = text
            val signature = card.signature.orEmpty()
            val verdict = ContactCardResign.verdict(card.signature, text) { keyManager.checkCardSignature(accountName, it, signature) }
                .let { if (it == ContactCardResign.Verdict.RESIGN && !armored) ContactCardResign.Verdict.LEAVE else it }
            verdicts[place] = verdict
            if (verdict == ContactCardResign.Verdict.RESIGN) texts[place] = text
        }
        return ContactCardResign.Plan(verdicts, texts, undecryptable = false, decrypted = decrypted)
    }

    /**
     * Proton's copy of a contact as this version's download reads it ([vCard]), and as every download up to 2.2.9 read
     * it ([trimmed]: [trimmedReading], null where that reads the same). Without its images and pinned keys, which are
     * large and which neither reading changes; [photos], a card with its photos alone, only where one of them is neither a
     * data URI nor a link, null for every other contact (contacts.ContactsMapper.isPlainImage).
     */
    internal class LegacyReading(val vCard: String, val trimmed: String?, val photos: String?)

    /**
     * Both readings of a contact's [cards], for the phone copies a download before 2.2.10 left short (2.2.10, the eighth
     * review of 2.2.10; the one-time look of contacts.ContactCardResignPass, contacts.LegacyPhoneCopies). [decrypted]: the
     * encrypted cards' texts decrypted already, by their place ([resignPlan]'s), so none is decrypted twice; the others
     * decrypt with the keys open on this phone (KeyManager.decryptWithOpenKeys). Null when one does not decrypt: a contact
     * that cannot be read is left alone. A card of a type no Proton client writes is left out, as the merge leaves it out.
     * Reads only, logs nothing, checks no signature.
     */
    internal fun legacyReading(accountName: String, cards: List<ContactCard>, decrypted: Map<Int, String>): LegacyReading? {
        val parts = mutableListOf<Pair<Int, String>>()
        for ((place, card) in cards.withIndex()) {
            val text = when (card.type) {
                ContactCard.TYPE_CLEARTEXT, ContactCard.TYPE_SIGNED -> card.data
                ContactCard.TYPE_ENCRYPTED, ContactCard.TYPE_ENCRYPTED_AND_SIGNED -> decrypted[place] ?: openText(accountName, card) ?: return null
                else -> continue
            }
            parts.add(card.type to text)
        }
        return legacyReadingOf(parts)
    }

    /**
     * An encrypted [card]'s text for [legacyReading]: decrypted with the keys open on this phone when it is a PGP
     * message, as it is when not (as [readCards] reads one); null when it does not decrypt.
     */
    private fun openText(accountName: String, card: ContactCard): String? {
        if (!card.data.trimStart().startsWith("-----BEGIN PGP")) return card.data
        return try {
            keyManager.decryptWithOpenKeys(accountName, card.data)
        } catch (e: Exception) {
            null
        }
    }

    /**
     * [cards] with each card [texts] names (by its place) re-signed (ContactCardResign.resignedCards): its decrypted text,
     * unchanged, encrypted and signed as [encryptContactCards] encrypts and signs a type 3 card (to and with the primary user
     * key, the signature over the text exactly as encrypted); every other card as Proton has it.
     *
     * @throws EncryptionUnavailable if a card cannot be signed or encrypted
     */
    internal fun resignedCards(accountName: String, cards: List<ContactCard>, texts: Map<Int, String>): List<ContactCard> = try {
        ContactCardResign.resignedCards(
            cards, texts,
            encrypt = { keyManager.encrypt(accountName, it) },
            sign = { keyManager.signWithUserKey(accountName, it) },
        )
    } catch (e: Exception) {
        throw EncryptionUnavailable(e)
    }

    /**
     * A card of a type no Proton client writes is left out of the merge, as before, and now said so (2.2.10, B-120): it
     * used to go without a word, and Proton's web does not read one either ("Unknown card type", contacts/decrypt.ts).
     * Throttled as the signature lines are.
     */
    private fun logUnknownType(accountName: String, contactId: String, type: Int) {
        if (signatureLog.admit("$accountName|UNKNOWN_TYPE", android.os.SystemClock.elapsedRealtime()) != null) {
            SyncLog.w(TAG, "Contact card of contact=$contactId has type $type, which no Proton client writes; left out")
        }
    }

    /** One encrypted card's text, or [ContactDecryptionFailed] when no key in the account's ring opens it. */
    private fun decryptCard(accountName: String, armored: String): String = try {
        keyManager.decrypt(accountName, armored)
    } catch (e: Exception) {
        throw ContactDecryptionFailed("A contact card could not be decrypted: ${e.message}", e)
    }

    /** Thrown rather than silently downgrading a contact to cleartext; see the catch below. */
    class EncryptionUnavailable(cause: Throwable) :
        Exception("Contact cards could not be signed or encrypted", cause)

    /**
     * Create encrypted contact cards from a vCard string for upload.
     * Proton expects:
     * - Card Type 0 (Cleartext): VERSION, PRODID, CATEGORIES, only when the contact has CATEGORIES
     * - Card Type 2 (Signed): cleartext vCard with FN, UID, EMAIL and the key properties (for server
     *   search)
     * - Card Type 3 (Signed+Encrypted): everything else, including all sensitive data
     *
     * @throws EncryptionUnavailable if the cards cannot be signed or encrypted
     */
    fun encryptContactCards(accountName: String, vCardString: String): List<ContactCard> {
        val texts = cardTexts(vCardString)
        val cards = mutableListOf<ContactCard>()
        // Card Type 0: VERSION, PRODID, CATEGORIES, only when the contact has CATEGORIES
        texts.clear?.let { cards.add(ContactCard(type = ContactCard.TYPE_CLEARTEXT, data = it, signature = null)) }
        try {
            // Signed, and encrypted, with the PRIMARY USER KEY, as Proton web does (WebClients
            // contacts/hooks/useSaveVCardContact.tsx: prepareVCardContacts(..., userKeysList[0]))
            cards.add(ContactCard(
                type = ContactCard.TYPE_SIGNED,
                data = texts.signed,
                signature = keyManager.signWithUserKey(accountName, texts.signedSignatureText)
            ))
            cards.add(ContactCard(
                type = ContactCard.TYPE_ENCRYPTED_AND_SIGNED,
                data = keyManager.encrypt(accountName, texts.encrypted),
                signature = keyManager.signWithUserKey(accountName, texts.encryptedSignatureText)
            ))
        } catch (e: Exception) {
            // Deliberately fatal. This used to fall back to uploading the whole card as cleartext,
            // notes and addresses included, and return it looking like an ordinary success: a key
            // ring that hiccuped once published that contact to the server unencrypted and told
            // nobody. Callers are expected to leave the contact dirty and try again rather than
            // trade the user's privacy for a completed sync.
            SyncLog.e(TAG, "Refusing to upload a contact unencrypted", e)
            throw EncryptionUnavailable(e)
        }
        return cards
    }

    companion object {
        private const val TAG = "ContactDecryptor"

        /** One upload's card texts: each card's Data, and the exact text each signature covers. */
        internal class CardTexts(
            /** Type 0: VERSION, PRODID and CATEGORIES, only when the contact has CATEGORIES. */
            val clear: String?,
            /** Type 2: FN, EMAIL, UID, VERSION, PRODID and the key properties. */
            val signed: String,
            val signedSignatureText: String,
            /** Type 3: everything else. */
            val encrypted: String,
            val encryptedSignatureText: String,
        )

        /**
         * Splits a contact into Proton's cards as its web client does (WebClients contacts/encrypt.ts
         * prepareCardsFromVCard), and says what each signature covers. The signed card: its text without trailing
         * spaces and tabs, as web signs and verifies it (signMessage and readSigned with stripTrailingSpaces). The
         * encrypted card: exactly as encrypted, as web signs and verifies it (encryptMessage, decryptSigned). Through
         * 2.2.7 the encrypted card was signed stripped too, so Proton web flagged an uploaded contact whose encrypted
         * card had a line ending in a space or tab, which ez-vcard's folding gives whenever a long note or address
         * folds next to a space (B-100).
         */
        internal fun cardTexts(vCardString: String): CardTexts {
            val grouped = addItemGroups(vCardString)
            val signed = extractMinimalVCard(grouped)
            val encrypted = stripType2Properties(grouped)
            return CardTexts(
                clear = if (grouped.lines().any { propertyName(it) == "CATEGORIES" }) extractClearTextVCard(grouped) else null,
                signed = signed,
                signedSignatureText = withoutTrailingSpaces(signed),
                encrypted = encrypted,
                encryptedSignatureText = encrypted,
            )
        }

        /**
         * [text] without the spaces, tabs and carriage returns at the end of each line, which is what OpenPGP.js
         * signs and verifies with stripTrailingSpaces (removeTrailingSpaces). Nothing else: a no-break space at a
         * line's end stays, as it does for Proton (Kotlin's trimEnd() would take it). Lines stay joined by LF.
         */
        internal fun withoutTrailingSpaces(text: String): String =
            text.split('\n').joinToString("\n") { it.trimEnd(' ', '\t', '\r') }

        /** A content line's property name in upper case, without its group (`item1.EMAIL;PREF=1:x` gives EMAIL). */
        private fun propertyName(line: String): String =
            line.substringBefore(":").substringBefore(";").substringAfter('.').uppercase()

        /** Whether a [line] of a card as read is a property named [name] ([propertyName]). */
        private fun isProperty(line: VCardLines.Line, name: String): Boolean =
            line.kind == VCardLines.Kind.PROPERTY && propertyName(line.unfolded) == name

        /**
         * Gives every EMAIL without a vCard group the lowest item<N> no property of the card uses yet, in lower case,
         * as Proton web does before every save (WebClients contacts/surgery.ts prepareForSaving, properties.ts
         * generateNewGroupName). Proton ties an address's pinned keys and encryption settings (KEY, X-PM-*) to it by
         * that group alone (keyProperties.ts), so a new address must never share one: through 2.2.7 every new address
         * got ITEM1 and up by position, the group of an address Proton already had (B-100). Groups compare without
         * case (RFC 6350 3.3; web reads them in lower case through ICAL.js), and every property's group counts, not
         * only the addresses' as in web, so a new address never takes the group of a pin or a label either. Proton
         * requires the group ("Contact email must have a unique group"); TEL and ADR need none.
         */
        internal fun addItemGroups(vCardString: String): String {
            val lines = vCardString.lines()
            val taken = lines.asSequence()
                .filter { it.isNotEmpty() && !it.startsWith(" ") && !it.startsWith("\t") }
                .map { it.substringBefore(":").substringBefore(";") }
                .filter { '.' in it }
                .map { it.substringBefore('.').lowercase() }
                .toMutableSet()
            var next = 1
            return buildString {
                for (line in lines) {
                    if (line.isEmpty()) continue
                    // Continuation lines (folded) start with a space or tab: passed through unchanged
                    if (line.startsWith(" ") || line.startsWith("\t")) {
                        appendLine(line)
                        continue
                    }
                    // An ungrouped EMAIL only: a grouped one's name holds its group ("item1.EMAIL")
                    if (line.substringBefore(":").substringBefore(";").equals("EMAIL", ignoreCase = true)) {
                        while ("item$next" in taken) next++
                        taken += "item$next"
                        appendLine("item$next.$line")
                    } else {
                        appendLine(line)
                    }
                }
            }.trimEnd()
        }

        /**
         * Extract a minimal vCard for the signed card: FN, EMAIL, UID, VERSION, PRODID and the key
         * properties. N and other fields go in the encrypted card only.
         */
        private fun extractMinimalVCard(vCardString: String): String {
            // As Proton's web client splits a card (WebClients SIGNED_FIELDS), the Type 2 signed card
            // holds FN, EMAIL, UID, VERSION, PRODID, KEY, X-PM-MIMETYPE, X-PM-ENCRYPT,
            // X-PM-ENCRYPT-UNTRUSTED, X-PM-SIGN, X-PM-SCHEME, X-PM-TLS
            val keepPrefixes = setOf("FN", "EMAIL", "UID", "VERSION", "PRODID",
                "KEY", "X-PM-MIMETYPE", "X-PM-ENCRYPT", "X-PM-ENCRYPT-UNTRUSTED",
                "X-PM-SIGN", "X-PM-SCHEME", "X-PM-TLS")
            var keeping = false
            return buildString {
                appendLine("BEGIN:VCARD")
                for (line in vCardString.lines()) {
                    if (line.isEmpty()) continue
                    // Continuation lines belong to the previous property
                    if (line.startsWith(" ") || line.startsWith("\t")) {
                        if (keeping) appendLine(line)
                        continue
                    }
                    if (line.equals("BEGIN:VCARD", ignoreCase = true) ||
                        line.equals("END:VCARD", ignoreCase = true)) {
                        keeping = false
                        continue
                    }
                    // Handle ITEM-grouped properties like ITEM1.EMAIL
                    var propName = line.substringBefore(":").substringBefore(";").uppercase()
                    if (propName.contains(".")) {
                        propName = propName.substringAfter(".")
                    }
                    keeping = propName in keepPrefixes
                    if (keeping) {
                        appendLine(line)
                    }
                }
                appendLine("END:VCARD")
            }
        }

        /**
         * Extract a cleartext vCard containing only VERSION, PRODID, and CATEGORIES for the Type 0 card.
         * As in Proton's web client, the Type 0 card is only created when CATEGORIES exists.
         */
        private fun extractClearTextVCard(vCardString: String): String {
            val keepPrefixes = setOf("VERSION", "PRODID", "CATEGORIES")
            var keeping = false
            return buildString {
                appendLine("BEGIN:VCARD")
                appendLine("VERSION:4.0")
                for (line in vCardString.lines()) {
                    if (line.isEmpty()) continue
                    if (line.startsWith(" ") || line.startsWith("\t")) {
                        if (keeping) appendLine(line)
                        continue
                    }
                    if (line.equals("BEGIN:VCARD", ignoreCase = true) ||
                        line.equals("END:VCARD", ignoreCase = true)) {
                        keeping = false
                        continue
                    }
                    var propName = line.substringBefore(":").substringBefore(";").uppercase()
                    if (propName.contains(".")) propName = propName.substringAfter(".")
                    // Skip VERSION (already added above) and only keep PRODID + CATEGORIES
                    keeping = propName in keepPrefixes && propName != "VERSION"
                    if (keeping) appendLine(line)
                }
                appendLine("END:VCARD")
            }
        }

        /**
         * Strip properties that are already in the type 2 (signed) or type 0 (clear) card
         * to avoid duplicates when Proton merges all cards on export.
         * Removes: FN, EMAIL, UID, PRODID, CATEGORIES and the key properties. Keeps everything else.
         */
        private fun stripType2Properties(vCardString: String): String {
            // Strip properties already in the type-2 card, UID included: Proton's web client puts UID
            // in the signed card only, never in type-3
            val stripPrefixes = setOf("FN", "EMAIL", "UID", "PRODID", "CATEGORIES",
                "KEY", "X-PM-MIMETYPE", "X-PM-ENCRYPT", "X-PM-ENCRYPT-UNTRUSTED",
                "X-PM-SIGN", "X-PM-SCHEME", "X-PM-TLS")
            var stripping = false
            return buildString {
                for (line in vCardString.lines()) {
                    if (line.isEmpty()) continue
                    // Continuation lines belong to the previous property
                    if (line.startsWith(" ") || line.startsWith("\t")) {
                        if (!stripping) appendLine(line)
                        continue
                    }
                    // Handle ITEM-grouped properties like ITEM1.EMAIL
                    var propName = line.substringBefore(":").substringBefore(";").uppercase()
                    if (propName.contains(".")) {
                        propName = propName.substringAfter(".")
                    }
                    stripping = propName in stripPrefixes
                    if (!stripping) {
                        appendLine(line)
                    }
                }
            }.trimEnd()
        }

        /** The PREF parameter of a content line, or null when it has none or not a number. */
        private fun prefOf(line: String): Int? =
            line.substringBefore(":").split(';').drop(1)
                .firstOrNull { it.trim().startsWith("PREF=", ignoreCase = true) }
                ?.substringAfter('=')?.trim()?.trim('"')?.toIntOrNull()

        /**
         * [lines] with its [name] lines in the order Proton web shows them, the other lines where they were. Web sorts a
         * multi-valued property by PREF and keeps the parse order when a line lacks one (WebClients
         * contacts/properties.ts getSortedProperties, compareVCardPropertyByPref), and shows the first FN as the name
         * (ContactSummary.tsx). Sorted here only when every such line has a PREF, ties in card order; otherwise the card
         * order stands, which is web's order whenever one of two lines lacks a PREF.
         */
        internal fun inPrefOrder(lines: List<String>, name: String): List<String> {
            val slots = lines.indices.filter { propertyName(lines[it]) == name }
            if (slots.size < 2) return lines
            val prefs = slots.map { prefOf(lines[it]) ?: return lines }
            val sorted = slots.indices.sortedBy { prefs[it] }.map { lines[slots[it]] }
            return lines.toMutableList().also { out -> slots.forEachIndexed { i, slot -> out[slot] = sorted[i] } }
        }

        /**
         * [readCards] once every card is read: [parts] are the cards' types and texts in Proton's order, [verdicts] the
         * verdict each signed card's key fields go by (types 2 and 3: the signature check's, ContactCardSignature
         * .keyFieldsVerdict), null for the others. A card no signature covers (type 0 or 1) that holds key fields counts as
         * UNSIGNED: nothing of the account vouched for them. The vouched text leaves out only the key fields of the cards
         * that failed, never those of a card that verified (2.2.10, B-120: "the KEY pins and X-PM-* settings that came from
         * that failing card"). Which lines are key fields, and what the merge takes, are read alike (VCardLines), and from
         * the same texts: the cards as the merge takes them, an encrypted card's stray UID dropped first ([withoutStrayUids]).
         * Until the third B-120 review (CON-UID-FOLD-KEY) the check read the cards as they came and the merges read them
         * after that drop, which kept a fold of the UID it dropped (an empty line between them ended the UID for it): the
         * merge joined that fold to the line before the UID, so a card a server wrote could make it a KEY or an X-PM-*
         * setting the check never saw, and a phone edit signed it. Pure.
         */
        internal fun readOf(parts: List<Pair<Int, String>>, verdicts: List<ContactCardSignature.Verdict?>): ReadCards {
            val texts = withoutStrayUids(parts)
            val vCard = mergeVCards(texts)
            val holding = texts.indices.filter { ContactCardSignature.hasKeyFields(texts[it]) }
            val keyFieldCards = holding.map { parts[it].first to (verdicts[it] ?: ContactCardSignature.Verdict.UNSIGNED) }
            val failed = holding.filterIndexed { i, _ -> ContactCardSignature.unvouched(keyFieldCards[i].second) }.toSet()
            if (failed.isEmpty()) return ReadCards(vCard, keyFieldCards, vCard, texts)
            val vouched = texts.mapIndexed { i, text -> if (i in failed) ContactCardSignature.withoutKeyFields(text) else text }
            return ReadCards(vCard, keyFieldCards, mergeVCards(vouched), texts)
        }

        /**
         * [legacyReading] of [parts], a contact's cards (type and text, in Proton's order), from the texts [readOf] reads
         * ([withoutStrayUids]), so an edit's upload ([ReadCards.trimmedVCard]) finds the same text cut. Pure.
         */
        internal fun legacyReadingOf(parts: List<Pair<Int, String>>): LegacyReading {
            val cards = withoutStrayUids(parts).map { VCardLines.read(it) }
            fun texts(taken: (VCardLines.Line) -> Boolean) = cards.map { lines -> lines.filter(taken).flatMap { it.raw }.joinToString("\r\n") }
            val texts = texts { line -> LARGE.none { isProperty(line, it) } }
            val vCard = mergeVCards(texts)
            fun isPhoto(line: VCardLines.Line) = isProperty(line, "PHOTO")
            val plain = cards.any { lines -> lines.any { line -> isPhoto(line) && line.unfolded.let { "data:" !in it && "://" !in it } } }
            val photos = if (plain) mergeVCards(texts { it.kind != VCardLines.Kind.PROPERTY || isPhoto(it) }) else null
            return LegacyReading(vCard, trimmedReading(texts).takeIf { it != vCard }, photos)
        }

        /** The properties [LegacyReading] leaves out of its two readings. */
        private val LARGE = setOf("PHOTO", "LOGO", "SOUND", "KEY")

        /**
         * [texts] merged as every merge of a contact's cards read them until 2.2.10 (found on a device; the seventh review
         * of 2.2.10, R7C-LEGACY-CUT-VALUES): the first line of each property trimmed of every whitespace character (Kotlin's
         * trim()) before its folds were joined to it, and a card taken as it is when it was the only one and held fewer
         * than two display names ([mergeVCards] otherwise). What a phone that synced the contact then still holds, as long
         * as Proton's copy has not changed: a value folded right after a space lost that space (ez-vcard, which writes this
         * app's uploads, moves a fold that falls on whitespace past it, and Proton's web folds every 75 octets), and a
         * value ending in whitespace lost it (a display name ending in a no-break space, the pin-legacy fixture's). A line
         * of whitespace only stays as it is, as no merge took it for a property. Pure.
         */
        internal fun trimmedReading(texts: List<String>): String {
            if (texts.size == 1 && VCardLines.read(texts.first()).count { isProperty(it, "FN") } < 2) return texts.first()
            return mergeVCards(texts.map { text ->
                VCardLines.read(text).joinToString("\r\n") { line ->
                    val first = line.raw.first()
                    val read = if (line.kind == VCardLines.Kind.PROPERTY && first.isNotBlank()) first.trim() else first
                    (listOf(read) + line.raw.drop(1)).joinToString("\r\n")
                }
            })
        }

        /**
         * Merge multiple vCard strings into one.
         * Proton splits contact data across cards, so we need to combine
         * all properties into a single vCard for Android's ContactsContract.
         */
        internal fun mergeVCards(vCards: List<String>): String {
            if (vCards.isEmpty()) return ""
            // One card is taken as it is, unless it holds several display names: those are put in PREF order (B-100).
            if (vCards.size == 1 && VCardLines.read(vCards.first()).count { isProperty(it, "FN") } < 2) return vCards.first()

            val allProperties = mutableListOf<String>()
            var version = "4.0"

            // Each card's lines as ContactCardSignature reads them for the key fields (VCardLines, the second B-120 review):
            // a fold joins a property of its own card only, never one of the card before, and a fold of BEGIN, END or
            // VERSION is dropped, where it used to be taken as a property of its own. Each property is taken as ez-vcard
            // reads it (VCardLines.Line.unfolded), nothing trimmed (2.2.10): a display name ending in a no-break space lost
            // it here, and a value folded right after a space lost that space. A line of whitespace only is no property,
            // for ez-vcard either (it has no colon).
            for (vCard in vCards) {
                for (line in VCardLines.read(vCard)) {
                    when (line.kind) {
                        VCardLines.Kind.BEGIN, VCardLines.Kind.END -> {}
                        VCardLines.Kind.VERSION -> version = line.unfolded.substringAfter(":").trim()
                        VCardLines.Kind.PROPERTY -> line.unfolded.let { if (it.isNotBlank()) allProperties.add(it) }
                    }
                }
            }

            // Single-valued properties keep their last value, in the first one's place. The group does not count
            // (WebClients contacts/vcard.ts drops it before it looks the name up), so item1.N is single-valued too.
            // FN is not single-valued: Proton keeps several and shows the first by PREF (B-100); through 2.2.7 the
            // merge kept the last FN, Proton's least preferred, and a phone edit then uploaded only that one.
            val singleValueProps = setOf("N", "BDAY", "ANNIVERSARY", "GENDER", "REV", "UID", "PRODID")
            val seen = mutableMapOf<String, Int>()
            val deduped = mutableListOf<String>()

            for (prop in allProperties) {
                val propName = propertyName(prop)
                if (propName in singleValueProps) {
                    val existingIndex = seen[propName]
                    if (existingIndex != null) {
                        deduped[existingIndex] = prop
                    } else {
                        seen[propName] = deduped.size
                        deduped.add(prop)
                    }
                } else {
                    deduped.add(prop)
                }
            }

            return buildString {
                appendLine("BEGIN:VCARD")
                appendLine("VERSION:$version")
                for (prop in inPrefOrder(deduped, "FN")) {
                    appendLine(prop)
                }
                appendLine("END:VCARD")
            }
        }

        private val ENCRYPTED_TYPES = setOf(ContactCard.TYPE_ENCRYPTED, ContactCard.TYPE_ENCRYPTED_AND_SIGNED)

        /**
         * The decrypted cards with the UID left where it belongs, in the signed card, the one Proton
         * stores. Proton Mail for Android 4.x also wrote a second, random UID into the encrypted card,
         * and [mergeVCards] keeps the last UID it meets, so such a contact came out under a UID Proton
         * does not have, and a name repair or a backup carried it on. Proton web drops UIDs from
         * encrypted cards on read for the same reason. An encrypted card keeps its UID when no other
         * card has one. The cards are read here as the merge reads them (VCardLines), and what this
         * gives is what [readOf] checks for key fields (2.2.10, the third B-120 review, CON-UID-FOLD-KEY).
         */
        internal fun withoutStrayUids(parts: List<Pair<Int, String>>): List<String> {
            val plainUid = parts.any { (type, data) -> type !in ENCRYPTED_TYPES && hasUid(data, nonBlank = true) }
            return parts.map { (type, data) ->
                if (plainUid && type in ENCRYPTED_TYPES && hasUid(data)) dropUid(data) else data
            }
        }

        /**
         * Whether [line] of a card as read is a UID: a property whose name, trimmed and without its group, is UID in any
         * case, as the merge takes a UID (item1.UID included, which it keeps as the one UID).
         */
        private fun isUid(line: VCardLines.Line) =
            line.kind == VCardLines.Kind.PROPERTY && line.name.trim().substringAfter('.').equals("UID", ignoreCase = true)

        private fun hasUid(vCard: String, nonBlank: Boolean = false) = VCardLines.read(vCard).any {
            isUid(it) && (!nonBlank || it.unfolded.substringAfter(":").isNotBlank())
        }

        /**
         * [vCard] without its UIDs, each with every line it holds (its folds), read as the merge and ez-vcard read them
         * (VCardLines): an empty line between a UID and its fold leaves the fold with the UID. Until the third B-120
         * review (CON-UID-FOLD-KEY) this read the lines on its own, an empty line ended the UID, and the fold stayed for
         * the merge to join to the line before the UID. The other lines as they stood, joined by CRLF (as
         * ContactCardSignature.withoutKeyFields rebuilds a card); the empty lines and a fold of no property go, which no
         * reader takes for a property.
         */
        private fun dropUid(vCard: String): String =
            VCardLines.read(vCard).filterNot { isUid(it) }.flatMap { it.raw }.joinToString("\r\n")
    }
}
