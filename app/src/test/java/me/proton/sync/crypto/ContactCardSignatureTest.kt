package me.proton.sync.crypto

import me.proton.sync.api.models.ContactCard
import me.proton.sync.crypto.ContactCardSignature.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File

/**
 * Contact card signatures are checked as Proton's web checks them and the outcome is logged (ContactCardSignature,
 * 2.2.10, B-120). Before, ContactDecryptor verified types 2 and 3 and threw the result away, the type 2 card over its
 * text as stored, trailing spaces included. Logged by ids only, at most once an hour per account and kind, and nothing
 * is refused. Checked with the user keys only, as the web (review F8). An upload built on Proton's copy carries its pinned
 * keys and encryption settings only from cards the user keys vouched for: a phone edit leaves out those of a card that
 * failed and waits while one could not be checked, and the name repair leaves such a contact alone (review F3, decided
 * by the owner on 2026-12-19: "Leave those keys out").
 * native/gopenpgp-bridge/contact_signature_test.go signs cards as the web does, with a v4 and a v6 user key, and checks
 * them through the bridge as the app does. Made-up ids only.
 */
class ContactCardSignatureTest {

    private companion object {
        const val CONTACT = "contactTestId0123456789=="
        const val SIGNATURE = "-----BEGIN PGP SIGNATURE-----\n\nmadeup\n-----END PGP SIGNATURE-----"
        const val CR = "\r"
        const val LF = "\n"
        const val CRLF = CR + LF
    }

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")

    /** [text] without comment lines, its whitespace runs made one space, for checking the shape of code. */
    private fun code(text: String) = text.lines()
        .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
        .joinToString(" ").replace(Regex("\\s+"), " ")

    /** [text] as prose: each line without the KDoc star that starts it, the whitespace runs made one space. */
    private fun prose(text: String) = text.lines().joinToString(" ") { it.trim().removePrefix("*").trim() }.replace(Regex("\\s+"), " ")

    /** The code of the function that starts with [signature] in [file], up to its closing brace at four spaces. */
    private fun body(file: String, signature: String): String {
        val text = source(file)
        assertTrue("$signature not found in $file", text.contains(signature))
        return code(text.substringAfter(signature).substringBefore("\n    }\n"))
    }

    @Test
    fun `only the signed card and the encrypted and signed card are checked`() {
        assertTrue(ContactCardSignature.isSigned(ContactCard.TYPE_SIGNED))
        assertTrue(ContactCardSignature.isSigned(ContactCard.TYPE_ENCRYPTED_AND_SIGNED))
        // Proton's web reads a type 1 card without a signature check, and a type 0 card has none.
        assertFalse(ContactCardSignature.isSigned(ContactCard.TYPE_CLEARTEXT))
        assertFalse(ContactCardSignature.isSigned(ContactCard.TYPE_ENCRYPTED))
        assertFalse(ContactCardSignature.isSigned(4))
    }

    @Test
    fun `the signed card is checked without trailing spaces and tabs, the encrypted one as it decrypts`() {
        // As Proton's web: readSigned with stripTrailingSpaces (spaces, tabs and carriage returns at each line's end, the
        // lines joined by LF; a text signature then canonicalises them to CRLF), decryptSigned over the text as is.
        val stored = "BEGIN:VCARD${CRLF}VERSION:4.0${CRLF}FN:Sample Person ${CRLF}EMAIL:a@example.test\t${CRLF}END:VCARD"
        assertEquals(
            "BEGIN:VCARD${LF}VERSION:4.0${LF}FN:Sample Person${LF}EMAIL:a@example.test${LF}END:VCARD",
            ContactCardSignature.coveredText(ContactCard.TYPE_SIGNED, stored)
        )
        assertEquals(stored, ContactCardSignature.coveredText(ContactCard.TYPE_ENCRYPTED_AND_SIGNED, stored))
        // The same texts an upload is signed over (ContactDecryptor.cardTexts, B-100).
        val texts = ContactDecryptor.cardTexts("BEGIN:VCARD\nVERSION:4.0\nFN:Sample Person \nNOTE:folded \n line\nEND:VCARD")
        assertEquals(texts.signedSignatureText, ContactCardSignature.coveredText(ContactCard.TYPE_SIGNED, texts.signed))
        assertEquals(texts.encryptedSignatureText, ContactCardSignature.coveredText(ContactCard.TYPE_ENCRYPTED_AND_SIGNED, texts.encrypted))
    }

    @Test
    fun `the verdicts, and nothing is checked without a signature`() {
        var asked = 0
        fun verdict(signature: String?, answer: Boolean?) = ContactCardSignature.verdict(signature) { asked++; answer }

        assertEquals(Verdict.VERIFIED, verdict(SIGNATURE, true))
        assertEquals(Verdict.NOT_VERIFIED, verdict(SIGNATURE, false))
        // No user key of the account on the phone: nothing was checked, which is no mismatch.
        assertEquals(Verdict.NOT_CHECKED, verdict(SIGNATURE, null))
        assertEquals(3, asked)
        // A signed card without a signature: Proton's web flags it ("Missing signature").
        assertEquals(Verdict.UNSIGNED, verdict(null, true))
        assertEquals(Verdict.UNSIGNED, verdict(" ", true))
        assertEquals(3, asked)
        // Every outcome but a verified signature is a warning: a failed check, or one not made.
        assertFalse(ContactCardSignature.warns(Verdict.VERIFIED))
        for (verdict in listOf(Verdict.NOT_CHECKED, Verdict.UNSIGNED, Verdict.NOT_VERIFIED)) {
            assertTrue(verdict.name, ContactCardSignature.warns(verdict))
        }
    }

    @Test
    fun `the log lines name the contact's id and the card type only, and say a failed check is not refused`() {
        assertEquals(
            "Contact card of contact=$CONTACT (type 2): no user key of this account verifies its signature, which Proton's " +
                "web flags on the contact; used all the same (B-120: logged, not refused)",
            ContactCardSignature.logLine(Verdict.NOT_VERIFIED, CONTACT, 2, 0)
        )
        assertEquals(
            "Contact card of contact=$CONTACT (type 3) came without a signature, which Proton's web flags on the contact; " +
                "used all the same (B-120: logged, not refused)",
            ContactCardSignature.logLine(Verdict.UNSIGNED, CONTACT, 3, 0)
        )
        // A user key of the account that did not load here may be the one that signed (a post-quantum account's v6 user key).
        assertEquals(
            "Contact card of contact=$CONTACT (type 2): no user key of this account on this phone verifies its signature, " +
                "and not every user key of the account is open here, so Proton's web may well verify it; used all the same " +
                "(B-120: logged, not refused)",
            ContactCardSignature.logLine(Verdict.NOT_VERIFIED, CONTACT, 2, 0, userKeysIncomplete = true)
        )
        assertEquals(
            "Contact card of contact=$CONTACT (type 3) was not checked: no user key of this account is open on this phone",
            ContactCardSignature.logLine(Verdict.NOT_CHECKED, CONTACT, 3, 0)
        )
        // A signature dated after this phone's clock (the second B-120 review, CLOCK-SKEW-LEAVE-OUT) says so.
        assertEquals(
            "Contact card of contact=$CONTACT (type 2) was not checked: its signature is dated after this phone's clock, " +
                "which takes it for expired; checked again once the clock has passed that date",
            ContactCardSignature.logLine(Verdict.NOT_CHECKED, CONTACT, 2, 0, datedAhead = true)
        )
        val held = ContactCardSignature.logLine(Verdict.VERIFIED, CONTACT, 3, 41)
        assertEquals(
            "Contact card of contact=$CONTACT (type 3) is signed by a user key of this account " +
                "(41 more like it on this account since the last such line)",
            held
        )
        for (verdict in Verdict.values()) {
            for (userKeysIncomplete in listOf(false, true)) {
                for (datedAhead in listOf(false, true)) {
                    val line = ContactCardSignature.logLine(verdict, CONTACT, 2, 0, userKeysIncomplete, datedAhead)
                    assertTrue(line, line.startsWith("Contact card of contact=$CONTACT (type 2)"))
                    assertFalse(line, line.contains("@"))
                }
            }
        }
        // Only a failed check reads differently with a user key missing, and only one not checked with a date ahead.
        for (verdict in listOf(Verdict.VERIFIED, Verdict.NOT_CHECKED, Verdict.UNSIGNED)) {
            assertEquals(
                ContactCardSignature.logLine(verdict, CONTACT, 2, 0),
                ContactCardSignature.logLine(verdict, CONTACT, 2, 0, userKeysIncomplete = true)
            )
        }
        for (verdict in listOf(Verdict.VERIFIED, Verdict.NOT_VERIFIED, Verdict.UNSIGNED)) {
            assertEquals(
                ContactCardSignature.logLine(verdict, CONTACT, 2, 0),
                ContactCardSignature.logLine(verdict, CONTACT, 2, 0, datedAhead = true)
            )
        }
        assertEquals("acct|NOT_VERIFIED", ContactCardSignature.logKey("acct", Verdict.NOT_VERIFIED))
    }

    // ---- The pinned keys and encryption settings an upload signs again (review F3) -------------------------------------

    @Test
    fun `the key fields are the ones Proton's web puts in the signed card besides the name, UID and addresses`() {
        // WebClients contacts/constants.ts VCARD_KEY_FIELDS.
        assertEquals(
            setOf("KEY", "X-PM-MIMETYPE", "X-PM-ENCRYPT", "X-PM-ENCRYPT-UNTRUSTED", "X-PM-SIGN", "X-PM-SCHEME", "X-PM-TLS"),
            ContactCardSignature.KEY_FIELDS
        )
        // And the ones an upload puts in the signed card (ContactDecryptor.cardTexts) and keeps out of the encrypted one.
        val card = "BEGIN:VCARD\nVERSION:4.0\nFN:Sample Person\nitem1.EMAIL:a@example.test\n" +
            ContactCardSignature.KEY_FIELDS.joinToString("") { "item1.$it:x\n" } + "NOTE:n\nX-PM-LABEL:other\nEND:VCARD"
        val texts = ContactDecryptor.cardTexts(card)
        for (field in ContactCardSignature.KEY_FIELDS) {
            assertTrue(field, texts.signed.lines().any { it.startsWith("item1.$field:") })
            assertFalse(field, texts.encrypted.lines().any { it.startsWith("item1.$field:") })
        }
        assertTrue(ContactCardSignature.isKeyField("KEY"))
        assertTrue(ContactCardSignature.isKeyField("item3.x-pm-encrypt"))
        assertTrue(ContactCardSignature.isKeyField(" X-PM-SIGN"))
        assertFalse(ContactCardSignature.isKeyField("X-PM-LABEL"))
        assertFalse(ContactCardSignature.isKeyField("KEYS"))
        assertFalse(ContactCardSignature.isKeyField("EMAIL"))
        assertFalse(ContactCardSignature.isKeyField(null))
    }

    @Test
    fun `a card holds key fields when one of its properties is one, a folded line or a value never counts`() {
        assertTrue(ContactCardSignature.hasKeyFields("BEGIN:VCARD${CRLF}item1.KEY;PREF=1:data:application/pgp-keys;base64,AAAA${CRLF}END:VCARD"))
        assertTrue(ContactCardSignature.hasKeyFields("BEGIN:VCARD\nITEM2.X-PM-ENCRYPT:true\nEND:VCARD"))
        assertFalse(ContactCardSignature.hasKeyFields("BEGIN:VCARD\nNOTE:KEY:not a key\n KEY:folded\n\tX-PM-SIGN:folded\nEND:VCARD"))
        assertFalse(ContactCardSignature.hasKeyFields("BEGIN:VCARD\nFN:Sample Person\nitem1.EMAIL:a@example.test\nEND:VCARD"))
        assertFalse(ContactCardSignature.hasKeyFields(""))
        // Read as ez-vcard reads the text the upload is built on (VCardLines, the second B-120 review): a lone CR ends a
        // line, a name split by a fold is the name unfolded, and a fold of a line that is no property joins it.
        assertTrue(ContactCardSignature.hasKeyFields("BEGIN:VCARD${CR}item1.EMAIL:a@example.test${CR}item1.X-PM-ENCRYPT:true${CR}END:VCARD"))
        assertTrue(ContactCardSignature.hasKeyFields("BEGIN:VCARD${CRLF}item1.K${CRLF} EY:data:application/pgp-keys;base64,AAAA${CRLF}END:VCARD"))
        assertTrue(ContactCardSignature.hasKeyFields("BEGIN:VCARD${CRLF}garbage${CRLF} item1.KEY:data:application/pgp-keys;base64,AAAA${CRLF}END:VCARD"))
        // A fold of VERSION or BEGIN is no property, here as for ez-vcard (which joins it to that line).
        assertFalse(ContactCardSignature.hasKeyFields("BEGIN:VCARD${CRLF}VERSION:4.0${CRLF} item1.KEY:data:application/pgp-keys;base64,AAAA${CRLF}END:VCARD"))
    }

    @Test
    fun `an upload carries the key fields only when every card that holds them verified (Leave those keys out)`() {
        val carry = ContactCardSignature.KeyFieldsUse.CARRY
        val leaveOut = ContactCardSignature.KeyFieldsUse.LEAVE_OUT
        val wait = ContactCardSignature.KeyFieldsUse.WAIT
        // No card holds any, or every one that does verified: as before.
        for (userKeysIncomplete in listOf(false, true)) {
            assertEquals(carry, ContactCardSignature.keyFieldsUse(emptyList(), userKeysIncomplete))
            assertEquals(carry, ContactCardSignature.keyFieldsUse(listOf(Verdict.VERIFIED, Verdict.VERIFIED), userKeysIncomplete))
        }
        // A card that failed with every key loaded, or one no signature covers: that card's are left out.
        assertEquals(leaveOut, ContactCardSignature.keyFieldsUse(listOf(Verdict.NOT_VERIFIED), userKeysIncomplete = false))
        assertEquals(leaveOut, ContactCardSignature.keyFieldsUse(listOf(Verdict.VERIFIED, Verdict.UNSIGNED), userKeysIncomplete = false))
        // No signature covers it whatever keys are loaded.
        assertEquals(leaveOut, ContactCardSignature.keyFieldsUse(listOf(Verdict.UNSIGNED), userKeysIncomplete = true))
        // Could not be checked: no user key open, or a key missing here that may be the one that signed. Nothing is dropped.
        assertEquals(wait, ContactCardSignature.keyFieldsUse(listOf(Verdict.NOT_CHECKED), userKeysIncomplete = false))
        assertEquals(wait, ContactCardSignature.keyFieldsUse(listOf(Verdict.NOT_VERIFIED), userKeysIncomplete = true))
        // A card that could not be checked decides first.
        assertEquals(wait, ContactCardSignature.keyFieldsUse(listOf(Verdict.UNSIGNED, Verdict.NOT_CHECKED), userKeysIncomplete = false))
        assertEquals(wait, ContactCardSignature.keyFieldsUse(listOf(Verdict.VERIFIED, Verdict.NOT_VERIFIED), userKeysIncomplete = true))

        assertTrue(ContactCardSignature.unvouched(Verdict.NOT_VERIFIED))
        assertTrue(ContactCardSignature.unvouched(Verdict.UNSIGNED))
        assertFalse(ContactCardSignature.unvouched(Verdict.VERIFIED))
        assertFalse(ContactCardSignature.unvouched(Verdict.NOT_CHECKED))
    }

    @Test
    fun `a signed card versions up to 2_2_7 signed vouches for its own key fields, nothing else changes (second review)`() {
        var asked = 0
        fun legacy(answer: Boolean?): () -> Boolean? = { asked++; answer }
        // A type 2 card that failed and holds key fields: its signature over the text those versions signed decides.
        assertEquals(Verdict.VERIFIED, ContactCardSignature.keyFieldsVerdict(ContactCard.TYPE_SIGNED, Verdict.NOT_VERIFIED, true, legacy(true)))
        assertEquals(Verdict.NOT_VERIFIED, ContactCardSignature.keyFieldsVerdict(ContactCard.TYPE_SIGNED, Verdict.NOT_VERIFIED, true, legacy(false)))
        // No user key open any more for the second check: no verdict, so the upload waits rather than leave them out.
        assertEquals(Verdict.NOT_CHECKED, ContactCardSignature.keyFieldsVerdict(ContactCard.TYPE_SIGNED, Verdict.NOT_VERIFIED, true, legacy(null)))
        assertEquals(3, asked)
        // Never asked otherwise: a card that verified or was not checked, an unsigned one, a type 3 card (those versions
        // never put key fields in it), or a card without key fields.
        for ((type, verdict, holds) in listOf(
            Triple(ContactCard.TYPE_SIGNED, Verdict.VERIFIED, true),
            Triple(ContactCard.TYPE_SIGNED, Verdict.NOT_CHECKED, true),
            Triple(ContactCard.TYPE_SIGNED, Verdict.UNSIGNED, true),
            Triple(ContactCard.TYPE_ENCRYPTED_AND_SIGNED, Verdict.NOT_VERIFIED, true),
            Triple(ContactCard.TYPE_SIGNED, Verdict.NOT_VERIFIED, false),
        )) {
            assertEquals(verdict, ContactCardSignature.keyFieldsVerdict(type, verdict, holds, legacy(true)))
        }
        assertEquals(null, ContactCardSignature.keyFieldsVerdict(ContactCard.TYPE_CLEARTEXT, null, true, legacy(true)))
        assertEquals(3, asked)
        // The text those versions signed differs from what Proton's web checks only at line ends: a no-break space, say.
        val card = "BEGIN:VCARD\nVERSION:4.0\nFN:Sample Person\u00A0\nitem1.EMAIL:a@example.test\nitem1.X-PM-ENCRYPT:true\nEND:VCARD"
        assertNotEquals(ContactCardSignature.coveredText(ContactCard.TYPE_SIGNED, card), ContactCardResign.legacySignedText(card))
        assertEquals(ContactCardSignature.coveredText(ContactCard.TYPE_SIGNED, card).replace("\u00A0", ""), ContactCardResign.legacySignedText(card))
    }

    @Test
    fun `a signature dated after this phone's clock is no verdict, within two days (second review)`() {
        val now = 1_767_225_600L
        // go-crypto takes it for expired whoever made it, where Proton's web checks with the server's clock.
        assertTrue(ContactCardSignature.datedAheadOfClock(listOf(now + 1), now))
        assertTrue(ContactCardSignature.datedAheadOfClock(listOf(now + 180), now))
        assertTrue(ContactCardSignature.datedAheadOfClock(listOf(now + ContactCardSignature.CLOCK_AHEAD_LIMIT_S), now))
        // Not ahead: a failure is a failure.
        assertFalse(ContactCardSignature.datedAheadOfClock(listOf(now), now))
        assertFalse(ContactCardSignature.datedAheadOfClock(listOf(now - 3600), now))
        assertFalse(ContactCardSignature.datedAheadOfClock(emptyList(), now))
        // So far ahead no clock explains it: a server could otherwise hold an edit back for good with a date years ahead.
        assertFalse(ContactCardSignature.datedAheadOfClock(listOf(now + ContactCardSignature.CLOCK_AHEAD_LIMIT_S + 1), now))
        assertFalse(ContactCardSignature.datedAheadOfClock(listOf(now + 10L * 365 * 24 * 3600), now))
        assertEquals(2L * 24 * 3600, ContactCardSignature.CLOCK_AHEAD_LIMIT_S)
        // One packet of several within the bound is enough: it may be the one a user key made.
        assertTrue(ContactCardSignature.datedAheadOfClock(listOf(now - 60, now + 60), now))
    }

    @Test
    fun `a card without its key fields keeps every other line as it was, folded ones included, its lines joined by CRLF`() {
        val card = "BEGIN:VCARD${CRLF}VERSION:4.0${CRLF}FN:Sample Person${CRLF}item1.EMAIL;PREF=1:a@example.test${CRLF}" +
            "item1.KEY;PREF=1:data:application/pgp-keys;base64,AAAA${CRLF} BBBB${CRLF}\tCCCC${CRLF}item1.x-pm-encrypt:true${CRLF}" +
            "NOTE:KEY:not a key${CRLF} X-PM-SIGN:folded, part of the note${CRLF}X-PM-LABEL:other${CRLF}END:VCARD"
        assertEquals(
            "BEGIN:VCARD${CRLF}VERSION:4.0${CRLF}FN:Sample Person${CRLF}item1.EMAIL;PREF=1:a@example.test${CRLF}" +
                "NOTE:KEY:not a key${CRLF} X-PM-SIGN:folded, part of the note${CRLF}X-PM-LABEL:other${CRLF}END:VCARD",
            ContactCardSignature.withoutKeyFields(card)
        )
        // Rebuilt from the card's lines as read (VCardLines): LF and lone CR line ends come out as CRLF, an empty line goes.
        val lf = "BEGIN:VCARD\nX-PM-SCHEME:pgp-mime\nX-PM-TLS:required\nFN:Sample Person\nEND:VCARD"
        assertEquals("BEGIN:VCARD${CRLF}FN:Sample Person${CRLF}END:VCARD", ContactCardSignature.withoutKeyFields(lf))
        assertEquals("BEGIN:VCARD${CRLF}FN:Sample Person${CRLF}END:VCARD", ContactCardSignature.withoutKeyFields("BEGIN:VCARD\nFN:Sample Person\n\nEND:VCARD"))
        assertFalse(ContactCardSignature.hasKeyFields(ContactCardSignature.withoutKeyFields(card)))
        // Key lines after lone CRs go (the first review's case a: the removal used to split at LF only and kept them).
        val loneCr = "BEGIN:VCARD${CR}VERSION:4.0${CR}FN:Sample Person${CR}item1.EMAIL:a@example.test${CR}item1.X-PM-ENCRYPT:true${CR}" +
            "item1.KEY:data:application/pgp-keys;base64,AAAA${CR}END:VCARD"
        assertEquals(
            "BEGIN:VCARD${CRLF}VERSION:4.0${CRLF}FN:Sample Person${CRLF}item1.EMAIL:a@example.test${CRLF}END:VCARD",
            ContactCardSignature.withoutKeyFields(loneCr)
        )
        // A fold of no property goes too, so ez-vcard cannot join it to whatever line comes before it any more.
        assertEquals(
            "BEGIN:VCARD${CRLF}VERSION:4.0${CRLF}FN:Sample Person${CRLF}END:VCARD",
            ContactCardSignature.withoutKeyFields("BEGIN:VCARD${CRLF}VERSION:4.0${CRLF} item1.X-PM-ENCRYPT:true${CRLF}FN:Sample Person${CRLF}END:VCARD")
        )
    }

    @Test
    fun `the read leaves out only the key fields of the cards that failed, never those of a card that verified`() {
        val signed = "BEGIN:VCARD\nVERSION:4.0\nFN:Sample Person\nUID:proton-web-0123\nitem1.EMAIL:a@example.test\n" +
            "item1.X-PM-ENCRYPT:true\nEND:VCARD"
        val encrypted = "BEGIN:VCARD\nVERSION:4.0\nTEL:+12025550100\nitem2.KEY:data:application/pgp-keys;base64,AAAA\nEND:VCARD"
        val clear = "BEGIN:VCARD\nVERSION:4.0\nCATEGORIES:Team\nX-PM-SIGN:true\nEND:VCARD"
        val parts = listOf(ContactCard.TYPE_CLEARTEXT to clear, ContactCard.TYPE_SIGNED to signed, ContactCard.TYPE_ENCRYPTED_AND_SIGNED to encrypted)

        // Every signed card verified: the type 0 card's setting is UNSIGNED (no signature covers it), and only it goes.
        val read = ContactDecryptor.readOf(parts, listOf(null, Verdict.VERIFIED, Verdict.VERIFIED))
        assertEquals(
            listOf(ContactCard.TYPE_CLEARTEXT to Verdict.UNSIGNED, ContactCard.TYPE_SIGNED to Verdict.VERIFIED, ContactCard.TYPE_ENCRYPTED_AND_SIGNED to Verdict.VERIFIED),
            read.keyFieldCards
        )
        assertTrue(read.vCard, read.vCard.contains("X-PM-SIGN:true"))
        assertFalse(read.vouchedVCard, read.vouchedVCard.contains("X-PM-SIGN"))
        assertTrue(read.vouchedVCard, read.vouchedVCard.contains("item1.X-PM-ENCRYPT:true"))
        assertTrue(read.vouchedVCard, read.vouchedVCard.contains("item2.KEY:data:application/pgp-keys;base64,AAAA"))
        // Everything else of the card stays.
        for (line in listOf("FN:Sample Person", "item1.EMAIL:a@example.test", "TEL:+12025550100", "CATEGORIES:Team")) {
            assertTrue(line, read.vouchedVCard.contains(line))
        }

        // The signed card failed: its setting goes, the verified encrypted card's pinned key stays.
        val failed = ContactDecryptor.readOf(parts.drop(1), listOf(Verdict.NOT_VERIFIED, Verdict.VERIFIED))
        assertFalse(failed.vouchedVCard, failed.vouchedVCard.contains("X-PM-ENCRYPT"))
        assertTrue(failed.vouchedVCard, failed.vouchedVCard.contains("item2.KEY:data:application/pgp-keys;base64,AAAA"))
        assertTrue(failed.vouchedVCard, failed.vouchedVCard.contains("item1.EMAIL:a@example.test"))

        // Nothing failed: the same text, and a card that was not checked is no failure (the upload waits instead).
        val clean = ContactDecryptor.readOf(parts.drop(1), listOf(Verdict.VERIFIED, Verdict.NOT_CHECKED))
        assertTrue(clean.vouchedVCard === clean.vCard)
        val noKeys = ContactDecryptor.readOf(listOf(ContactCard.TYPE_SIGNED to "BEGIN:VCARD\nFN:Sample Person\nEND:VCARD"), listOf(Verdict.NOT_VERIFIED))
        assertEquals(emptyList<Pair<Int, Verdict>>(), noKeys.keyFieldCards)
        assertTrue(noKeys.vouchedVCard === noKeys.vCard)
    }

    @Test
    fun `the lines name the contact's id and the card types only`() {
        assertEquals(
            "Contact card of contact=$CONTACT: this upload leaves out the pinned keys and encryption settings of Proton's " +
                "copy that failed the signature check (type 2: no user key of this account verifies it; type 0: no signature " +
                "covers it) and sends the rest of the edit; Proton Mail used none of them while that card failed (B-120: left out)",
            ContactCardSignature.leftOutLine(
                CONTACT, listOf(2 to Verdict.NOT_VERIFIED, 3 to Verdict.VERIFIED, 0 to Verdict.UNSIGNED)
            )
        )
        val waiting = ContactCardSignature.waitReason(CONTACT, userKeysIncomplete = true)
        assertEquals(
            "Proton's copy of contact $CONTACT: the signature of the card holding its pinned keys and encryption settings " +
                "could not be checked (not every user key of the account is open here), so the edit waits for a sync that " +
                "can check it, as for a card that could not be decrypted (B-120)",
            waiting
        )
        assertTrue(ContactCardSignature.waitReason(CONTACT, userKeysIncomplete = false).contains(
            "(no user key of this account is open on this phone, or the signature is dated after this phone's clock)"
        ))
        // The reason picks the text the user reads: a key of the account missing (sign in again if it lasts).
        for (userKeysIncomplete in listOf(false, true)) {
            assertTrue(me.proton.sync.DecryptionFailures.matches(ContactCardSignature.waitReason(CONTACT, userKeysIncomplete)))
            assertFalse(ContactCardSignature.waitReason(CONTACT, userKeysIncomplete).contains("@"))
        }
    }

    // ---- Where it is wired ---------------------------------------------------------------------------------------------

    @Test
    fun `the decryptor checks both signed card types after reading them all and logs the outcome instead of throwing it away`() {
        val decryptor = code(source("crypto/ContactDecryptor.kt"))
        // No result discarded any more, and the user keys only (review F8).
        assertFalse(decryptor, decryptor.contains("verifySignature("))
        assertFalse(decryptor, decryptor.contains("keyManager.checkSignature("))
        assertTrue(decryptor, decryptor.contains(
            "fun decryptAndMergeCards(accountName: String, contactId: String, cards: List<ContactCard>): String = " +
                "readCards(accountName, contactId, cards).vCard"
        ))
        val read = decryptor.substringAfter("internal fun readCards(accountName: String, contactId: String, cards: List<ContactCard>): ReadCards {")
            .substringBefore("private val signatureLog")
        assertTrue(read, read.contains("if (ContactCardSignature.isSigned(card.type)) signedCards.add(card to vCardParts.lastIndex)"))
        // Checked once every card is read, so a contact that does not decrypt logs no signature line; each verdict as the
        // key fields go by it (a signed card versions up to 2.2.7 signed vouches for its own, keyFieldsVerdict).
        val checks = read.indexOf(
            "for ((card, part) in signedCards) { val text = vCardParts[part].second verdicts[part] = " +
                "keyFieldsVerdict(accountName, contactId, card, text, checkSignature(accountName, contactId, card, text)) }"
        )
        assertTrue(read, checks > read.indexOf("vCardParts.add(card.type to vCardData)"))
        assertTrue(read, checks < read.indexOf("return readOf(vCardParts, verdicts.asList())"))
        // The key fields' verdicts: every card that holds some, a card no signature covers as UNSIGNED (readOf, tested above).
        val readOf = decryptor.substringAfter("internal fun readOf(").substringBefore("internal fun mergeVCards(")
        assertTrue(readOf, readOf.contains(
            "val keyFieldCards = holding.map { parts[it].first to (verdicts[it] ?: ContactCardSignature.Verdict.UNSIGNED) }"
        ))
        // A card of an unknown type is left out as before, and said so.
        assertTrue(read, read.contains("else -> { logUnknownType(accountName, contactId, card.type) continue }"))

        val check = decryptor.substringAfter("private fun checkSignature(").substringBefore("internal fun resignPlan(")
        val legacy = decryptor.substringAfter("private fun keyFieldsVerdict(").substringBefore("private val signatureLog")
        assertTrue(legacy, legacy.contains(
            "keyManager.checkCardSignature(accountName, ContactCardResign.legacySignedText(text), card.signature.orEmpty())"
        ))
        assertTrue(legacy, legacy.contains("ContactCardSignature.keyFieldsVerdict(card.type, verdict, holds) {"))
        assertTrue(check, check.contains("val covered = ContactCardSignature.coveredText(card.type, text)"))
        assertTrue(check, check.contains(
            "val verdict = ContactCardSignature.verdict(card.signature) { keyManager.checkCardSignature(accountName, covered, it) }"
        ))
        assertTrue(check, check.contains("signatureLog.admit(ContactCardSignature.logKey(accountName, verdict),"))
        // The user keys alone count: the address keys sign no card (the second B-120 review, KEYS-INCOMPLETE-SCOPE).
        assertTrue(check, check.contains(
            "val userKeysIncomplete = verdict == ContactCardSignature.Verdict.NOT_VERIFIED && SyncUtils.userKeysIncomplete(accountName)"
        ))
        assertFalse(check, check.contains("SyncUtils.keysIncomplete("))
        assertTrue(check, check.contains(
            "ContactCardSignature.datedAheadOfClock(SignatureTimes.created(card.signature), System.currentTimeMillis() / 1000)"
        ))
        assertTrue(check, check.contains("ContactCardSignature.logLine(verdict, contactId, card.type, heldBack, userKeysIncomplete, datedAhead)"))
        assertTrue(check, check.contains("if (ContactCardSignature.warns(verdict)) SyncLog.w(TAG, line) else SyncLog.d(TAG, line)"))
        // Nothing is refused: the check answers a verdict and catches whatever it meets.
        assertTrue(check, check.contains("} catch (e: Throwable) {"))
        assertTrue(check, check.contains("ContactCardSignature.Verdict.NOT_CHECKED }"))
        assertFalse(check, check.contains("throw "))
        assertTrue(decryptor, decryptor.contains("private val signatureLog = EventPartSignature.LogThrottle(60 * 60 * 1000L)"))
    }

    @Test
    fun `every reader of a contact's cards names the contact by its id`() {
        val callers = mapOf(
            "contacts/ContactsSyncAdapter.kt" to listOf(
                // The download's: its merged card, and the older reading for one looked at again (lookAgain, 2.2.10).
                "contactDecryptor.readCards( parentAccountName, contactDetail.id, contactDetail.cards )",
                "contactDecryptor.readCards(accountName, protonContactId, detail.cards)",
                // The phone rows without a number filled in from Proton's copy (B-100): read for the phone, sent nowhere.
                "contactDecryptor.readCards(accountName, mapping.protonContactId, detail.cards)",
            ),
            "backup/ContactsBackupBuilder.kt" to listOf("contactDecryptor.decryptAndMergeCards(accountName, id, cards)"),
            "contacts/ContactNameRepair.kt" to listOf(
                "contactDecryptor.readCards(accountName, protonId, cards)",
                "decode(account.name, protonId, list)?.vCard",
                "decode(account.name, finding.protonId, it)",
            ),
            "contacts/filter/ContactFilterServerPreview.kt" to listOf("contactDecryptor.decryptAndMergeCards(accountName, meta.id, cards)"),
        )
        var calls = 0
        for ((file, expected) in callers) {
            val text = code(source(file))
            expected.forEach { assertTrue("$file: $it", text.contains(it)) }
            calls += Regex("contactDecryptor\\.(decryptAndMergeCards|readCards)\\(").findAll(text).count()
        }
        assertEquals(6, calls)
    }

    @Test
    fun `a phone edit leaves out the key fields of a card that failed, and waits while one could not be checked`() {
        // The text the edit is built on comes from keyFieldsToCarry, nothing is carried before it is parsed.
        val preserve = body("contacts/ContactsSyncAdapter.kt", "private suspend fun preserveServerOnlyProperties(")
        assertTrue(preserve, preserve.contains("val (storedUid, serverCard, trimmedCard) = try {"))
        assertTrue(preserve, preserve.contains("serverCopyOf(accountName, protonContactId, detail.uid, read) } catch (e: ServerCardUnavailable) {"))
        assertTrue(preserve, preserve.indexOf("serverCopyOf(") < preserve.indexOf("for (key in serverCard.keys) {"))
        val copy = body("contacts/ContactsSyncAdapter.kt", "private fun serverCopyOf(")
        assertTrue(copy, copy.contains("val card = parsedCard(keyFieldsToCarry(accountName, protonContactId, read))"))
        assertTrue(code(source("contacts/ContactsSyncAdapter.kt")).contains("private fun parsedCard(text: String): VCard? = VCardText.read(text)"))
        assertTrue(code(source("contacts/VCardText.kt")).contains(
            "fun read(text: String): VCard? = Ezvcard.parse(groupedAsWeb(text.replace(ESCAPED_BASE64, \"base64,\"))) " +
                ".register(WebAddress.scribe).register(GenderAsWritten).register(ListedName.scribe).first()"
        ))
        // The card as read before 2.2.10 gives back texts only (ProtonFieldForms.restoreTrimmed), never a key field.
        assertTrue(copy, copy.contains("read.trimmedVCard()?.let(::parsedCard)"))
        assertTrue(copy, copy.contains("return ServerCopy(uid, card, trimmed)"))
        // A wait thrown from inside the read is rethrown as it is (the loop's holdEditOfUnreadableCopy: transient, no strike).
        assertTrue(preserve, preserve.contains("} catch (e: ServerCardUnavailable) { if (e.newer) recordAtMostListed(accountName, protonContactId) throw e }"))
        val carry = body("contacts/ContactsSyncAdapter.kt", "private fun keyFieldsToCarry(")
        assertTrue(carry, carry.contains(
            "return when (ContactCardSignature.keyFieldsUse(read.keyFieldCards.map { it.second }, userKeysIncomplete)) {"
        ))
        assertTrue(carry, carry.contains("ContactCardSignature.KeyFieldsUse.CARRY -> read.vCard"))
        assertTrue(carry, carry.contains(
            "ContactCardSignature.KeyFieldsUse.LEAVE_OUT -> { SyncLog.w(TAG, ContactCardSignature.leftOutLine(protonContactId, read.keyFieldCards)) read.vouchedVCard }"
        ))
        assertTrue(carry, carry.contains(
            "ContactCardSignature.KeyFieldsUse.WAIT -> { SyncUtils.invalidateKeyCache(accountName) " +
                "throw ServerCardUnavailable(ContactCardSignature.waitReason(protonContactId, userKeysIncomplete), transient = true) }"
        ))
        // The user keys alone count (the second B-120 review): an address key that did not open says nothing of a card.
        assertTrue(carry, carry.contains("val userKeysIncomplete = SyncUtils.userKeysIncomplete(accountName)"))
        // Nothing signs unvouched key fields with a log line any more.
        val noting = File("src/main/java/me/proton/sync").walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }
            .filter { it.readText().contains("noteResignedKeyFields") || it.readText().contains("resignsUnvouched") }.map { it.name }.toList()
        assertEquals(emptyList<String>(), noting)
    }

    @Test
    fun `the name repair leaves such a contact alone, as it promises to change the name only`() {
        val repair = body("contacts/ContactNameRepair.kt", "suspend fun repair(")
        val skip = repair.indexOf("if (leavesKeyFieldsAlone(account.name, finding.protonId, copy.keyFieldCards)) { failed++ continue }")
        assertTrue(repair, skip > repair.indexOf("if (copy == null || inventedName(finding.protonId, copy.vCard) == null) {"))
        assertTrue(repair, skip < repair.indexOf("vCard.structuredName = null"))
        assertTrue(repair, skip < repair.indexOf("contactDecryptor.encryptContactCards(account.name, VCardText.of(vCard))"))
        val leaves = body("contacts/ContactNameRepair.kt", "private fun leavesKeyFieldsAlone(")
        assertTrue(leaves, leaves.contains(
            "val use = ContactCardSignature.keyFieldsUse(keyFieldCards.map { it.second }, userKeysIncomplete)"
        ))
        assertTrue(leaves, leaves.contains("val userKeysIncomplete = SyncUtils.userKeysIncomplete(accountName)"))
        assertTrue(leaves, leaves.contains("if (use == ContactCardSignature.KeyFieldsUse.CARRY) return false"))
        assertTrue(leaves, leaves.contains("\"Name repair leaves contact=\$protonId alone:"))
    }

    @Test
    fun `only the uploads, the name repair and the one-time re-sign write a contact Proton has back`() {
        // PhotoSizeCalibrator updates only the probe contact it made itself.
        val writers = File("src/main/java/me/proton/sync").walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }
            .filter { it.readText().contains("apiClient.updateContact(") }.map { it.name }.toSortedSet()
        assertEquals(
            sortedSetOf("ContactCardResignPass.kt", "ContactNameRepair.kt", "ContactsSyncAdapter.kt", "PhotoSizeCalibrator.kt"),
            writers
        )
    }

    @Test
    fun `cards are checked with the user keys only, v4 and v6, never the account ring (review F8)`() {
        val check = body("crypto/KeyManager.kt", "fun checkCardSignature(accountName: String, data: String, armoredSignature: String): Boolean? {")
        assertTrue(check, check.contains("val ring = goCardCheckRings[accountName] ?: return null"))
        assertTrue(check, check.contains("if (ring.verifyDetachedArmored(data, armoredSignature)) return true"))
        // A ring a sign-out closed meanwhile holds no keys: not checked, rather than a mismatch.
        assertTrue(check, check.contains("if (ring.countKeys() <= 0) return null"))
        // Nor a signature dated after this phone's clock, read before the check (the second B-120 review, CLOCK-SKEW).
        assertTrue(check, check.contains(
            "return if (ContactCardSignature.datedAheadOfClock(SignatureTimes.created(armoredSignature), now)) null else false"
        ))
        assertTrue(check, check.indexOf("val now = System.currentTimeMillis() / 1000") in 0 until check.indexOf("ring.verifyDetachedArmored("))
        assertFalse(check, check.contains("goKeyRings"))

        // The card check ring holds the public half of every user key that goes into the account ring, and nothing else.
        val keys = code(source("crypto/KeyManager.kt"))
        assertEquals(keys, 4, Regex("addCardCheckKey\\(accountName, armoredPrivateKey, ").findAll(keys).count())
        val unlock = body("crypto/KeyManager.kt", "fun unlockUserKeyWithMailboxPassword(")
        assertTrue(unlock, unlock.contains("addCardCheckKey(accountName, armoredPrivateKey, opened = opened)"))
        val writes = body("crypto/KeyManager.kt", "fun useUserKeyForWrites(")
        assertTrue(writes, writes.contains("addCardCheckKey(accountName, armoredPrivateKey, opened = ring)"))
        val further = body("crypto/KeyManager.kt", "fun addUserKey(")
        assertTrue(further, further.contains(
            "if (inRing) addCardCheckKey(accountName, armoredPrivateKey, passphrase = String(mailboxPassword))"
        ))
        assertTrue(keys, keys.contains(
            "addKeyToGoRing(accountName, armoredPrivateKey, String(mailboxPassword), \"user\").also { inRing -> " +
                "if (inRing) addCardCheckKey(accountName, armoredPrivateKey, passphrase = String(mailboxPassword)) }"
        ))
        val add = body("crypto/KeyManager.kt", "private fun addCardCheckKey(")
        // Public halves only; a ring opened for one is closed at once.
        assertTrue(add, add.contains("val publicKey = opened?.armoredPublicKey() ?: openedAsRead(SecretKeyLock.require(armoredKey, mayLeaveOut = false), passphrase ?: return)"))
        assertTrue(add, add.contains("try { single.armoredPublicKey() } finally { single.close() }"))
        assertTrue(add, add.contains(
            "if (ring == null) goCardCheckRings[accountName] = bridge.Bridge.newPublicKeyRing(publicKey) else ring.addPublicKey(publicKey)"
        ))
        // Installed only while the account ring is there, under the lock clearKeyRing takes too (review F6).
        assertTrue(add, add.contains("synchronized(goCardCheckRings) { if (!goKeyRings.containsKey(accountName) || mark in goCardCheckKeysAdded) return"))
        assertTrue(add, add.contains("} catch (e: Throwable) {"))
        // A restarted app opens the key cards are written with before the others: its ring gives its public half, so the
        // v6 key of a post-quantum account is not opened once more for it.
        val load = code(source("SyncUtils.kt").substringAfter("private suspend fun loadAllUserKeys(").substringBefore("\n    }\n"))
        assertTrue(load, load.indexOf("keyManager.useUserKeyForWrites(") in 0 until load.indexOf("keyManager.addUserKeyWithMailboxPassword("))
    }

    @Test
    fun `a missing user key, never an address key, makes a failed card no verdict (second review)`() {
        // KEYS-INCOMPLETE-SCOPE: SyncUtils.keysIncomplete also counts the address keys, which sign no card, and leaves out
        // an active user key this build cannot read, which may have signed one. The card decisions count the user keys in
        // the ring cards are checked with, every one (the phone edit, the name repair, the log line) or every one this
        // build can read (the one-time re-sign).
        val unlock = code(source("SyncUtils.kt").substringAfter("private fun doEnsureKeysUnlocked(").substringBefore("\n    }\n"))
        assertTrue(unlock, unlock.contains("userKeysIncompleteByAccount[account.name] = userKeysLoad?.allInCardCheck != true"))
        assertTrue(unlock, unlock.contains("readableUserKeysIncompleteByAccount[account.name] = userKeysLoad?.readableInCardCheck != true"))
        assertTrue(unlock, unlock.contains("keysIncompleteByAccount[account.name] = !(userKeysComplete && addressKeysComplete)"))
        val load = code(source("SyncUtils.kt").substringAfter("private suspend fun loadAllUserKeys(").substringBefore("\n    }\n"))
        assertTrue(load, load.contains("return userKeysLoad(account.name, active, candidates.map { it.readable }, opened, keyManager)"))
        val answer = code(source("SyncUtils.kt").substringAfter("private fun userKeysLoad(").substringBefore("\n    }\n"))
        assertTrue(answer, answer.contains("allInCardCheck = active.all { keyManager.hasCardCheckKey(accountName, it.privateKey) }"))
        assertTrue(answer, answer.contains("readableInCardCheck = readableKeys.all { keyManager.hasCardCheckKey(accountName, it.privateKey) }"))
        assertTrue(answer, answer.contains("complete = opened >= readableKeys.size"))
        // The mark asked about is the one addCardCheckKey sets once a key's public half is in that ring.
        val keys = code(source("crypto/KeyManager.kt"))
        assertTrue(keys, keys.contains("val mark = \"\$accountName:\${armoredKey.hashCode()}\" if (mark in goCardCheckKeysAdded) return"))
        assertTrue(keys, keys.contains(
            "fun hasCardCheckKey(accountName: String, armoredKey: String): Boolean = \"\$accountName:\${armoredKey.hashCode()}\" in goCardCheckKeysAdded"
        ))
        // Every reader of the card decisions asks the user keys, none the account's keys as a whole.
        for ((file, start) in listOf(
            "contacts/ContactsSyncAdapter.kt" to "private fun keyFieldsToCarry(",
            "contacts/ContactNameRepair.kt" to "private fun leavesKeyFieldsAlone(",
            "contacts/ContactCardResignPass.kt" to "suspend fun run(accountName: String, rowDirty: (Long) -> Boolean, ownsSession: () -> Boolean): Tally? {",
        )) {
            val fn = body(file, start)
            assertFalse("$file: $fn", fn.contains("SyncUtils.keysIncomplete("))
            assertTrue("$file: $fn", fn.contains("SyncUtils.userKeysIncomplete(") || fn.contains("SyncUtils.readableUserKeysIncomplete("))
        }
    }

    @Test
    fun `the debug report checks a card as the sync does`() {
        val fixture = code(source("contacts/ContactCardFixture.kt"))
        assertTrue(fixture, fixture.contains("val covered = ContactCardSignature.coveredText(card.type, text)"))
        assertTrue(fixture, fixture.contains("when (km.checkCardSignature(account.name, covered, it))"))
    }

    @Test
    fun `the notes the later refuse-or-not decision is made from say what Proton's web does with such a contact (F4)`() {
        val kdoc = prose(source("crypto/ContactCardSignature.kt"))
        // The first round said Proton's web refused nothing and showed such a contact as any other.
        assertFalse(kdoc, kdoc.contains("It refuses nothing."))
        assertFalse(kdoc, kdoc.contains("as Proton's web shows it"))
        assertTrue(kdoc, kdoc.contains("Its bulk export leaves the contact out and counts it as failed"))
        assertTrue(kdoc, kdoc.contains("Proton Mail does not send to an address of such a contact"))
        assertTrue(kdoc, kdoc.contains("a type 3 card that fails, or a type 2 card without a signature, stays flagged"))
        assertTrue(kdoc, kdoc.contains("every subscriber of a holiday calendar"))
        assertFalse(prose(source("crypto/ContactDecryptor.kt")).contains("as Proton's web shows it"))
    }

    @Test
    fun `the manifests say what is checked, what Proton's web does with a failed card and that nothing is refused`() {
        val contacts = File("../docs/PROTON_CONTACTS_MANIFEST.md")
        val calendar = File("../docs/PROTON_CALENDAR_MANIFEST.md")
        // The documents are not part of the public source, whose build runs these tests from app/ alone.
        Assume.assumeTrue("no docs folder in this source tree", contacts.isFile && calendar.isFile)
        val manifest = contacts.readText().replace(Regex("\\s+"), " ")
        val section = manifest.substringAfter("### Signature check (Reading), 2.2.10, B-120").substringBefore(" --- ")
        assertTrue(section, section.contains("against the user keys of the account, every one and nothing else"))
        assertTrue(section, section.contains("used all the same (B-120: logged, not refused)"))
        assertTrue(section, section.contains("v6 user key"))
        // F4: the web shows it under a warning, leaves it out of a bulk export, and Proton Mail asks to re-sign it.
        assertFalse(section, section.contains("is still shown and exported"))
        assertFalse(section, section.contains("Nothing is refused."))
        assertTrue(section, section.contains("leaves it out of a bulk export and counts it as failed"))
        assertTrue(section, section.contains("\"Re-sign contact\""))
        // F5: Re-sign re-signs type 2 cards that have a signature, and nothing else.
        assertTrue(section, section.contains("skips a contact whose type 2 card has no signature"))
        // F3, as the owner decided it (2026-12-19), and F8.
        assertFalse(section, section.contains("this upload signs again pinned keys or encryption settings of Proton's copy that no"))
        assertTrue(section, section.contains("(\"Leave those keys out\")"))
        assertTrue(section, section.contains(
            "this upload leaves out the pinned keys and encryption settings of Proton's copy that failed the signature check"
        ))
        assertTrue(section, section.contains("nothing is dropped, the edit waits for a sync that can check it"))
        assertTrue(section, section.contains("Name repair leaves contact=ID alone"))
        assertTrue(section, section.contains("every subscriber of a holiday calendar"))
        // B-100's cards re-signed once, only on the proof the user's key wrote them.
        val resign = section.substringAfter("### One-time re-sign of the encrypted cards up to 2.2.7 signed (2.2.10, B-100, B-120)")
        assertTrue(section, resign.length < section.length)
        assertTrue(resign, resign.contains("(\"Re-sign them once\")"))
        assertTrue(resign, resign.contains("a card is re-signed only when its own signature verifies, with the user keys of the account"))
        assertTrue(resign, resign.contains("byte for byte (nothing of the phone's)"))
        assertTrue(resign, resign.contains("never while a user key of the account is missing"))
        // The second review: the look resumes, and the key fields are read as ez-vcard reads them.
        assertTrue(resign, resign.contains("rather than read every contact again"))
        assertTrue(section, section.contains("by the one reading the check, the removal, the merge and the stray-UID drop share (`crypto.VCardLines`"))
        // The third review (CON-UID-FOLD-KEY): and on the very texts the merge reads, the stray UIDs dropped first.
        assertTrue(section, section.contains("the check and the removal read the very texts the merge reads"))
        assertFalse(section, section.contains("by the one reading the check, the removal and the merge share"))
        assertTrue(section, section.contains("is no verdict but NOT_CHECKED"))
        assertTrue(section, section.contains("`SyncUtils.userKeysIncomplete`"))
        assertTrue(resign, resign.contains("is left to that edit's upload"))
        assertTrue(manifest, manifest.contains("since 2.2.10 the app re-signs those cards once per account with Proton's own content"))
        assertTrue(manifest, manifest.contains("the result was thrown away up to 2.2.9, and is logged since 2.2.10 (B-120"))
        // F5: a contact the app flagged through 2.2.7 is cleared by its next upload only, never by web's Re-sign.
        assertFalse(manifest, manifest.contains("stay flagged until their next upload or a Re-sign in web"))
        assertTrue(manifest, manifest.contains(
            "stay flagged until their next upload (an edit on the phone or on Proton's web); web's Re-sign only re-signs type 2 cards and cannot clear it"
        ))
        val calendarText = calendar.readText().replace(Regex("\\s+"), " ")
        assertFalse(calendarText, calendarText.contains("`ContactDecryptor` still ignores it"))
        assertTrue(calendarText, calendarText.contains("and so does `ContactDecryptor` for contact cards (B-120;"))
        assertTrue(calendarText, calendarText.contains("D \"... was not checked: no key of this account is open on this phone\""))
    }
}
