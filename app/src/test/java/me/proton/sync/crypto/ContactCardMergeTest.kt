package me.proton.sync.crypto

import ezvcard.Ezvcard
import me.proton.sync.crypto.ContactDecryptor.Companion.mergeVCards
import org.junit.Assert.assertEquals
import org.junit.Test

/** B-100: Proton keeps several display names (FN) and shows the first by PREF; the merge kept only the last one. */
class ContactCardMergeTest {

    private fun card(vararg lines: String) = (listOf("BEGIN:VCARD", "VERSION:4.0") + lines + "END:VCARD").joinToString("\r\n")

    private fun names(merged: String) = Ezvcard.parse(merged).first().formattedNames.map { it.value }

    @Test
    fun `every display name survives the merge, the preferred one first`() {
        val signed = card("FN;PREF=1:Fixture Preferred", "FN;PREF=2:Fixture Other", "UID:proton-web-fixture", "item1.EMAIL;PREF=1:one@example.com")
        val encrypted = card("TEL;PREF=1:+15550100")
        val merged = mergeVCards(listOf(encrypted, signed))
        assertEquals(listOf("Fixture Preferred", "Fixture Other"), names(merged))
        assertEquals("Fixture Preferred", Ezvcard.parse(merged).first().formattedName.value)
    }

    @Test
    fun `display names are put in PREF order across cards`() {
        val merged = mergeVCards(listOf(card("FN;PREF=2:Fixture Other", "UID:x"), card("FN;PREF=1:Fixture Preferred", "NOTE:n")))
        assertEquals(listOf("Fixture Preferred", "Fixture Other"), names(merged))
    }

    @Test
    fun `display names keep the cards' order when one has no PREF`() {
        val merged = mergeVCards(listOf(card("FN:Fixture First"), card("FN;PREF=1:Fixture Second")))
        assertEquals(listOf("Fixture First", "Fixture Second"), names(merged))
    }

    @Test
    fun `a grouped single-valued property is still single-valued, the last one kept`() {
        val merged = mergeVCards(listOf(card("FN:Fixture", "item1.N:A;B;;;"), card("N:C;D;;;")))
        assertEquals(listOf("N:C;D;;;"), merged.lines().filter { it.contains(".N:") || it.startsWith("N:") })
    }

    @Test
    fun `a single card with one display name comes back as it was`() {
        val c = card("FN:Fixture", "NOTE:n")
        assertEquals(c, mergeVCards(listOf(c)))
    }

    @Test
    fun `a single card with several display names has them in PREF order`() {
        val merged = mergeVCards(listOf(card("FN;PREF=2:Fixture Other", "FN;PREF=1:Fixture Preferred")))
        assertEquals(listOf("Fixture Preferred", "Fixture Other"), names(merged))
    }
}
