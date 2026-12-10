package me.proton.sync.crypto

import ezvcard.Ezvcard
import ezvcard.VCard
import ezvcard.VCardVersion
import me.proton.sync.crypto.ContactDecryptor.Companion.addItemGroups
import me.proton.sync.crypto.ContactDecryptor.Companion.cardTexts
import me.proton.sync.crypto.ContactDecryptor.Companion.withoutTrailingSpaces
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B-100: what each contact card's signature covers, and the vCard groups new addresses get. Proton web signs and
 * verifies the signed card (type 2) without trailing spaces and tabs and the encrypted card (type 3) exactly as
 * encrypted; through 2.2.7 the app signed both stripped, so web flagged contacts with a long note folded at a space.
 */
class ContactCardTextsTest {

    private fun card(vararg lines: String) = (listOf("BEGIN:VCARD", "VERSION:4.0") + lines + "END:VCARD").joinToString("\r\n")

    private fun emailLines(out: String) = out.lines().filter { it.contains(".EMAIL", ignoreCase = true) }

    @Test
    fun `the encrypted card is signed exactly as encrypted`() {
        val texts = cardTexts(card("FN:Fixture Name", "UID:urn:uuid:fixture", "NOTE:ends in a space "))
        assertTrue(texts.encrypted.lines().contains("NOTE:ends in a space "))
        assertEquals(texts.encrypted, texts.encryptedSignatureText)
    }

    @Test
    fun `the signed card goes up as it is and is signed without trailing spaces and tabs`() {
        val texts = cardTexts(card("FN:Fixture Name \t", "UID:urn:uuid:fixture"))
        assertTrue(texts.signed.lines().contains("FN:Fixture Name \t"))
        assertEquals(withoutTrailingSpaces(texts.signed), texts.signedSignatureText)
        assertTrue(texts.signedSignatureText.lines().contains("FN:Fixture Name"))
    }

    @Test
    fun `a long note ez-vcard folds keeps the space it folds at`() {
        val vCard = VCard().apply {
            setFormattedName("Fixture")
            addNote(List(30) { "word" }.joinToString(" "))
        }
        val texts = cardTexts(Ezvcard.write(vCard).version(VCardVersion.V4_0).go())
        assertTrue(texts.encrypted.lines().any { it.endsWith(" ") })
        assertEquals(texts.encrypted, texts.encryptedSignatureText)
    }

    @Test
    fun `only spaces, tabs and carriage returns are stripped`() {
        val nbsp = ' '
        assertEquals("FN:A\nNOTE:b$nbsp\n x", withoutTrailingSpaces("FN:A \t\nNOTE:b$nbsp \n x\t\r"))
    }

    @Test
    fun `a cleartext card only with CATEGORIES`() {
        assertNull(cardTexts(card("FN:Fixture", "UID:x")).clear)
        val clear = cardTexts(card("FN:Fixture", "UID:x", "CATEGORIES:Fixture group")).clear
        assertTrue(clear!!.contains("CATEGORIES:Fixture group"))
    }

    @Test
    fun `a new address takes the lowest group the card does not use yet`() {
        val out = addItemGroups(card("FN:Fixture", "item1.EMAIL;PREF=1:one@example.com", "item1.X-PM-ENCRYPT:true", "EMAIL;PREF=2:two@example.com"))
        assertEquals(listOf("item1.EMAIL;PREF=1:one@example.com", "item2.EMAIL;PREF=2:two@example.com"), emailLines(out))
    }

    @Test
    fun `groups compare without case and new ones are written in lower case`() {
        val out = addItemGroups(card("FN:Fixture", "ITEM1.EMAIL:one@example.com", "EMAIL:two@example.com", "EMAIL:three@example.com"))
        assertEquals(listOf("ITEM1.EMAIL:one@example.com", "item2.EMAIL:two@example.com", "item3.EMAIL:three@example.com"), emailLines(out))
    }

    @Test
    fun `a free number is reused and other properties' groups are skipped`() {
        val out = addItemGroups(card("FN:Fixture", "item2.EMAIL:one@example.com", "item3.X-ABLABEL:Other", "EMAIL:two@example.com", "EMAIL:three@example.com"))
        assertEquals(listOf("item2.EMAIL:one@example.com", "item1.EMAIL:two@example.com", "item4.EMAIL:three@example.com"), emailLines(out))
    }

    @Test
    fun `a new contact's addresses are numbered from one and folded lines pass through`() {
        val out = addItemGroups(card("FN:Fixture", "EMAIL:one@example.com", "NOTE:first part", " second part")).lines()
        assertTrue(out.contains("item1.EMAIL:one@example.com"))
        assertTrue(out.contains("NOTE:first part"))
        assertTrue(out.contains(" second part"))
    }

    @Test
    fun `a dot in a parameter value does not count as a group`() {
        val out = addItemGroups(card("FN:Fixture", "EMAIL;TYPE=x.y:one@example.com"))
        assertEquals(listOf("item1.EMAIL;TYPE=x.y:one@example.com"), emailLines(out))
    }
}
