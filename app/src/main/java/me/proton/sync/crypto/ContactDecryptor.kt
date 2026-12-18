package me.proton.sync.crypto

import me.proton.sync.SyncLog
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
     * Decrypt and merge all contact cards into a single vCard string.
     *
     * @param accountName The account whose key ring to use for decryption
     * @param cards The contact's card array from the API
     * @return Merged vCard string containing all properties from all cards, the UID from the signed
     *   card when it has one ([withoutStrayUids])
     */
    fun decryptAndMergeCards(accountName: String, cards: List<ContactCard>): String {
        val vCardParts = mutableListOf<Pair<Int, String>>()

        for (card in cards) {
            val vCardData = when (card.type) {
                ContactCard.TYPE_CLEARTEXT -> {
                    card.data
                }
                ContactCard.TYPE_SIGNED -> {
                    // Verify signature, return plaintext data
                    if (card.signature != null) {
                        keyManager.verifySignature(accountName, card.data, card.signature)
                    }
                    card.data
                }
                ContactCard.TYPE_ENCRYPTED -> {
                    // Decrypt PGP message (check if actually encrypted first)
                    if (card.data.trimStart().startsWith("-----BEGIN PGP")) {
                        decryptCard(accountName, card.data)
                    } else {
                        // Data is plaintext despite type=1 flag
                        card.data
                    }
                }
                ContactCard.TYPE_ENCRYPTED_AND_SIGNED -> {
                    // Decrypt, then verify signature
                    if (card.data.trimStart().startsWith("-----BEGIN PGP")) {
                        val decrypted = decryptCard(accountName, card.data)
                        if (card.signature != null) {
                            keyManager.verifySignature(accountName, decrypted, card.signature)
                        }
                        decrypted
                    } else {
                        card.data
                    }
                }
                else -> continue
            }
            vCardParts.add(card.type to vCardData)
        }

        return mergeVCards(withoutStrayUids(vCardParts))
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
            SyncLog.e("ContactDecryptor", "Refusing to upload a contact unencrypted", e)
            throw EncryptionUnavailable(e)
        }
        return cards
    }

    companion object {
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
         * Merge multiple vCard strings into one.
         * Proton splits contact data across cards, so we need to combine
         * all properties into a single vCard for Android's ContactsContract.
         */
        internal fun mergeVCards(vCards: List<String>): String {
            if (vCards.isEmpty()) return ""
            // One card is taken as it is, unless it holds several display names: those are put in PREF order (B-100).
            if (vCards.size == 1 && vCards.first().lines().count { propertyName(it) == "FN" } < 2) return vCards.first()

            val allProperties = mutableListOf<String>()
            var version = "4.0"

            for (vCard in vCards) {
                val lines = vCard.lines()
                for (line in lines) {
                    // Folded continuation lines start with space or tab: append to the previous property
                    if ((line.startsWith(" ") || line.startsWith("\t")) && allProperties.isNotEmpty()) {
                        allProperties[allProperties.lastIndex] = allProperties.last() + line.substring(1)
                        continue
                    }
                    val trimmed = line.trim()
                    when {
                        trimmed.equals("BEGIN:VCARD", ignoreCase = true) -> {}
                        trimmed.equals("END:VCARD", ignoreCase = true) -> {}
                        trimmed.startsWith("VERSION:", ignoreCase = true) -> {
                            version = trimmed.substringAfter(":")
                        }
                        trimmed.isNotEmpty() -> allProperties.add(trimmed)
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
         * card has one.
         */
        internal fun withoutStrayUids(parts: List<Pair<Int, String>>): List<String> {
            val plainUid = parts.any { (type, data) -> type !in ENCRYPTED_TYPES && hasUid(data, nonBlank = true) }
            return parts.map { (type, data) ->
                if (plainUid && type in ENCRYPTED_TYPES && hasUid(data)) dropUid(data) else data
            }
        }

        private fun isUidLine(line: String) =
            line.substringBefore(":").substringBefore(";").trim().equals("UID", ignoreCase = true)

        private fun hasUid(vCard: String, nonBlank: Boolean = false) = vCard.lineSequence().any {
            !it.startsWith(" ") && !it.startsWith("\t") && isUidLine(it) && (!nonBlank || it.substringAfter(":").isNotBlank())
        }

        /** [vCard] without its UID lines, folded continuations included. */
        private fun dropUid(vCard: String): String {
            val kept = mutableListOf<String>()
            var dropping = false
            for (line in vCard.lines()) {
                if (!line.startsWith(" ") && !line.startsWith("\t")) dropping = isUidLine(line)
                if (!dropping) kept.add(line)
            }
            return kept.joinToString("\r\n")
        }
    }
}
