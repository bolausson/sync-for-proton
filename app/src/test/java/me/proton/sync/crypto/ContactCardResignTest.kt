package me.proton.sync.crypto

import me.proton.sync.api.models.ContactCard
import me.proton.sync.crypto.ContactCardResign.ContactVerdict
import me.proton.sync.crypto.ContactCardResign.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which encrypted cards the one-time re-sign takes (2.2.10, B-100, the owner's "Re-sign them once"; ContactCardResign).
 * Versions up to 2.2.7 signed a type 3 card over its text with each line's end trimmed and encrypted it untrimmed, so
 * Proton Mail flags every such card with a line ending in a space. A card is re-signed only when its own signature
 * verifies over that trimmed text of a text those versions could have written: a server can encrypt content of its own
 * into a card, never sign it. The signature checks here are stand-ins ([covers]: a signature over exactly one text); the
 * bridge's real ones are native/gopenpgp-bridge/contact_resign_test.go. Made-up values only.
 */
class ContactCardResignTest {

    private companion object {
        const val SIGNATURE = "-----BEGIN PGP SIGNATURE-----\n\nmadeup\n-----END PGP SIGNATURE-----"
        const val NBSP = "\u00A0"
    }

    /** A check that verifies a signature made over exactly [signedOver], and counts what it was asked about. */
    private class Covers(private val signedOver: String) : (String) -> Boolean? {
        val asked = mutableListOf<String>()
        override fun invoke(text: String): Boolean? {
            asked += text
            return text == signedOver
        }
    }

    private fun covers(signedOver: String) = Covers(signedOver)

    /** A type 3 card's text as versions up to 2.2.7 encrypted it: the app's split of a contact (unchanged since then). */
    private val legacyText: String = ContactDecryptor.cardTexts(
        "BEGIN:VCARD\r\nVERSION:4.0\r\nUID:urn:uuid:00000000-0000-0000-0000-000000000000\r\nFN:Sample Person\r\n" +
            "TEL:+12025550100\r\nNOTE:A long note that ez-vcard folded after a \r\n space, as it does\r\nEND:VCARD\r\n"
    ).encrypted

    @Test
    fun `the text versions up to 2_2_7 signed is each line trimmed at its end, the lines joined by LF`() {
        // Exactly their KeyManager.signWithUserKey(data, stripTrailingSpaces = true): lines() splits at CRLF, LF and CR,
        // trimEnd() takes every whitespace character at a line's end, the no-break space too; nothing else changes.
        assertEquals("A\n B\n\tC\nD\nE\nF", ContactCardResign.legacySignedText("A \n B\t\n\tC$NBSP\r\nD \rE\u2003\nF"))
        assertEquals("x y\nz", ContactCardResign.legacySignedText("x y\nz"))
        assertEquals("", ContactCardResign.legacySignedText(""))
        // The card: its folded note line ends in a space, which is why Proton Mail flags it.
        assertTrue(legacyText, legacyText.lines().any { it.endsWith(" ") })
        assertNotEquals(legacyText, ContactCardResign.legacySignedText(legacyText))
        assertEquals(legacyText.replace("after a \n", "after a\n"), ContactCardResign.legacySignedText(legacyText))
    }

    @Test
    fun `only a text those versions could have encrypted can be theirs`() {
        assertTrue(legacyText, ContactCardResign.couldBeLegacyText(legacyText))
        assertFalse(legacyText, legacyText.contains('\r'))
        // They joined lines by LF and trimmed the end of the whole text.
        assertFalse(ContactCardResign.couldBeLegacyText(legacyText.replace("\n", "\r\n")))
        assertFalse(ContactCardResign.couldBeLegacyText(legacyText.replaceFirst("\n", "\r")))
        assertFalse(ContactCardResign.couldBeLegacyText("$legacyText\n"))
        assertFalse(ContactCardResign.couldBeLegacyText("$legacyText "))
        assertFalse(ContactCardResign.couldBeLegacyText("$legacyText$NBSP"))
        assertTrue(ContactCardResign.couldBeLegacyText(""))
    }

    @Test
    fun `a card signed the 2_2_7 way is re-signed, one that verifies is not touched`() {
        val legacy = covers(ContactCardResign.legacySignedText(legacyText))
        assertEquals(Verdict.RESIGN, ContactCardResign.verdict(SIGNATURE, legacyText, legacy))
        assertEquals(listOf(legacyText, ContactCardResign.legacySignedText(legacyText)), legacy.asked)

        // Signed over its text as it is, as Proton's web and the app since 2.2.8 sign it: never touched.
        val exact = covers(legacyText)
        assertEquals(Verdict.VERIFIES, ContactCardResign.verdict(SIGNATURE, legacyText, exact))
        assertEquals(listOf(legacyText), exact.asked)
        // A card without a line ending in whitespace signed the 2.2.7 way verifies already: the two texts are one.
        val plain = "BEGIN:VCARD\nVERSION:4.0\nTEL:+12025550100\nEND:VCARD"
        assertEquals(Verdict.VERIFIES, ContactCardResign.verdict(SIGNATURE, plain, covers(ContactCardResign.legacySignedText(plain))))
    }

    @Test
    fun `a failing card whose signature does not verify over the 2_2_7 text is left alone`() {
        // Content a server put in: it can encrypt to the account's key, but the old signature covers none of it.
        val injected = legacyText.replace("\nEND:VCARD", "\nURL:https://example.test/\nEND:VCARD")
        val signature = covers(ContactCardResign.legacySignedText(legacyText))
        assertEquals(Verdict.LEAVE, ContactCardResign.verdict(SIGNATURE, injected, signature))
        // Signed by a key not of the account, or over something else altogether.
        assertEquals(Verdict.LEAVE, ContactCardResign.verdict(SIGNATURE, legacyText) { false })
        // No signature at all: nothing proves the user's key wrote it, and nothing is asked.
        for (none in listOf(null, "", "  ")) {
            val nothing = covers(legacyText)
            assertEquals(Verdict.LEAVE, ContactCardResign.verdict(none, legacyText, nothing))
            assertEquals(emptyList<String>(), nothing.asked)
        }
    }

    @Test
    fun `a text those versions could not have encrypted is left alone even when the trimmed text verifies`() {
        // The same lines with other line ends sign the same trimmed text: a server re-encrypting the card that way gets
        // no new signature over its choice.
        val signedOver = ContactCardResign.legacySignedText(legacyText)
        for (other in listOf(legacyText.replace("\n", "\r\n"), legacyText.replace("\n", "\r"), "$legacyText\n", "$legacyText \t")) {
            assertEquals(signedOver, ContactCardResign.legacySignedText(other).trimEnd('\n', ' ', '\t'))
            val check = covers(signedOver)
            assertEquals(other, Verdict.LEAVE, ContactCardResign.verdict(SIGNATURE, other, check))
            assertEquals("asked over its own text only", listOf(other), check.asked)
        }
        // What it cannot tell apart: a space more or less at a line's end within, which the trimmed text does not hold.
        val spaced = legacyText.replace("\nEND:VCARD", " \nEND:VCARD")
        assertEquals(Verdict.RESIGN, ContactCardResign.verdict(SIGNATURE, spaced, covers(signedOver)))
    }

    @Test
    fun `nothing is decided without a user key to check with`() {
        assertEquals(Verdict.NOT_CHECKED, ContactCardResign.verdict(SIGNATURE, legacyText) { null })
        // The text itself fails, and no key is open for the trimmed one (a ring a sign-out closed meanwhile).
        var calls = 0
        assertEquals(Verdict.NOT_CHECKED, ContactCardResign.verdict(SIGNATURE, legacyText) { if (calls++ == 0) false else null })
    }

    @Test
    fun `a contact is re-signed for its 2_2_7 cards, never touched with a card that does not decrypt`() {
        fun plan(vararg verdicts: Verdict, undecryptable: Boolean = false) =
            ContactCardResign.Plan(verdicts.withIndex().associate { it.index to it.value }, emptyMap(), undecryptable)

        assertEquals(ContactVerdict.CLEAN, ContactCardResign.of(plan()))
        assertEquals(ContactVerdict.CLEAN, ContactCardResign.of(plan(Verdict.VERIFIES)))
        assertEquals(ContactVerdict.RESIGN, ContactCardResign.of(plan(Verdict.VERIFIES, Verdict.RESIGN)))
        // A foreign card beside one to re-sign goes up as Proton has it.
        assertEquals(ContactVerdict.RESIGN, ContactCardResign.of(plan(Verdict.LEAVE, Verdict.RESIGN)))
        assertEquals(ContactVerdict.LEAVE, ContactCardResign.of(plan(Verdict.LEAVE, Verdict.VERIFIES)))
        assertEquals(ContactVerdict.NOT_CHECKED, ContactCardResign.of(plan(Verdict.RESIGN, Verdict.NOT_CHECKED)))
        assertEquals(ContactVerdict.UNDECRYPTABLE, ContactCardResign.of(plan(Verdict.RESIGN, undecryptable = true)))
        assertEquals(ContactVerdict.UNDECRYPTABLE, ContactCardResign.of(plan(Verdict.NOT_CHECKED, undecryptable = true)))
    }

    @Test
    fun `the re-signed card is its decrypted text, encrypted and signed as is, every other card as Proton has it`() {
        val clear = ContactCard(ContactCard.TYPE_CLEARTEXT, "BEGIN:VCARD\nVERSION:4.0\nCATEGORIES:Team\nEND:VCARD", null)
        val signed = ContactCard(ContactCard.TYPE_SIGNED, "BEGIN:VCARD\nFN:Sample Person\nEND:VCARD", "type 2 signature")
        val legacy = ContactCard(ContactCard.TYPE_ENCRYPTED_AND_SIGNED, "-----BEGIN PGP MESSAGE-----\nold\n", "old signature")
        val foreign = ContactCard(ContactCard.TYPE_ENCRYPTED_AND_SIGNED, "-----BEGIN PGP MESSAGE-----\nother\n", "other signature")
        val encrypted = mutableListOf<String>()
        val signedTexts = mutableListOf<String>()

        val cards = ContactCardResign.resignedCards(
            listOf(clear, signed, legacy, foreign), mapOf(2 to legacyText),
            encrypt = { encrypted += it; "-----BEGIN PGP MESSAGE-----\nnew\n" },
            sign = { signedTexts += it; "new signature" },
        )

        // Byte for byte the text it decrypted to, encrypted and signed over that same text (no trimming, nothing added).
        assertEquals(listOf(legacyText), encrypted)
        assertEquals(listOf(legacyText), signedTexts)
        assertEquals(4, cards.size)
        assertEquals(ContactCard(ContactCard.TYPE_ENCRYPTED_AND_SIGNED, "-----BEGIN PGP MESSAGE-----\nnew\n", "new signature"), cards[2])
        // Every other card in its place, its data and signature as Proton has them.
        assertSame(clear, cards[0])
        assertSame(signed, cards[1])
        assertSame(foreign, cards[3])
    }

    @Test
    fun `nothing is sent when no card is to be re-signed`() {
        val card = ContactCard(ContactCard.TYPE_ENCRYPTED_AND_SIGNED, "-----BEGIN PGP MESSAGE-----\nold\n", "old signature")
        val cards = ContactCardResign.resignedCards(listOf(card), emptyMap(), encrypt = { error("encrypted") }, sign = { error("signed") })
        assertSame(card, cards.single())
    }
}
