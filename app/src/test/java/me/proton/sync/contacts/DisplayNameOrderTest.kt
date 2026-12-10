package me.proton.sync.contacts

import ezvcard.Ezvcard
import me.proton.sync.contacts.ContactsSyncAdapter.Companion.displayNameOrder
import me.proton.sync.contacts.ContactsSyncAdapter.Companion.recordedDisplayName
import me.proton.sync.contacts.ContactsSyncAdapter.Companion.unreadNumbersToCarry
import me.proton.sync.contacts.ContactsSyncAdapter.Companion.withoutGroupCollisions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** B-100: the display names a phone-side upload sends, and addresses that shared a vCard group. */
class DisplayNameOrderTest {

    /** The upload's names: the phone's own for -1. */
    private fun sent(server: List<String?>, phone: String?, recorded: String?): List<String?>? =
        displayNameOrder(server, phone, recorded)?.map { if (it < 0) phone else server[it] }

    @Test
    fun `one display name on Proton changes nothing`() {
        assertNull(displayNameOrder(listOf("Full"), "Full", "Full"))
        assertNull(displayNameOrder(listOf("Full"), "Renamed", null))
    }

    @Test
    fun `not renamed keeps Proton's names in Proton's order`() {
        assertEquals(listOf("Full", "Short"), sent(listOf("Full", "Short"), "Full", "Full"))
    }

    @Test
    fun `a record from before this fix keeps Proton's order`() {
        // The merge kept Proton's least preferred name, so the phone shows Short and the record says Short
        assertEquals(listOf(0, -1), displayNameOrder(listOf("Full", "Short"), "Short", "Short"))
        assertEquals(listOf("Full", "Short"), sent(listOf("Full", "Short"), "Short", "Short"))
    }

    @Test
    fun `without a record the phone's name stands for the one equal to it`() {
        assertEquals(listOf("Full", "Short"), sent(listOf("Full", "Short"), "Short", null))
        assertEquals(listOf("Full", "Short"), sent(listOf("Full", "Short"), "Short", "Gone From Proton"))
    }

    @Test
    fun `a rename replaces the recorded name and goes first`() {
        assertEquals(listOf("Renamed", "Short"), sent(listOf("Full", "Short"), "Renamed", "Full"))
        assertEquals(listOf("Renamed", "Full"), sent(listOf("Full", "Short"), "Renamed", "Short"))
        assertEquals(listOf("Renamed", "Short"), sent(listOf("Full", "Short"), "Renamed", null))
    }

    @Test
    fun `blank names are dropped and a name equal to the phone's is not repeated`() {
        assertEquals(listOf("Short", "Third"), sent(listOf("Full", "Short", " ", null, "Third"), "Short", "Full"))
    }

    @Test
    fun `a phone without a display name changes nothing`() {
        assertNull(displayNameOrder(listOf("Full", "Short"), null, "Full"))
        assertNull(displayNameOrder(listOf("Full", "Short"), " ", "Full"))
    }

    @Test
    fun `groups that differ only in case keep the lower-case one`() {
        assertEquals(listOf("item1", null), withoutGroupCollisions(listOf("item1", "ITEM1")))
        assertEquals(listOf(null, "item1"), withoutGroupCollisions(listOf("ITEM1", "item1")))
    }

    @Test
    fun `distinct and missing groups stay`() {
        assertEquals(listOf("item1", "item2", null), withoutGroupCollisions(listOf("item1", "item2", null)))
        assertEquals(listOf("ITEM1", null), withoutGroupCollisions(listOf("ITEM1", "Item1")))
    }

    @Test
    fun `a path that does not rewrite the phone keeps the recorded name while the card still has it`() {
        // A phone written through 2.2.7 shows Proton's least preferred name; the record stays with it
        assertEquals("Jane A.", recordedDisplayName("Jane A.", listOf("Jane Appleseed", "Jane A.")))
        assertEquals("Jane Appleseed", recordedDisplayName("Gone", listOf("Jane Appleseed", "Jane A.")))
        assertEquals("Jane Appleseed", recordedDisplayName(null, listOf("Jane Appleseed", "Jane A.")))
        // With the record kept, the next upload keeps Proton's order instead of dropping the preferred name
        assertEquals(listOf(0, -1), displayNameOrder(listOf("Jane Appleseed", "Jane A."), "Jane A.", "Jane A."))
    }

    private fun tels(vararg lines: String) =
        Ezvcard.parse((listOf("BEGIN:VCARD", "VERSION:4.0", "FN:Fixture") + lines + "END:VCARD").joinToString("\r\n"))
            .first().telephoneNumbers

    @Test
    fun `numbers that reached the phone empty go up with an edit`() {
        val server = tels("TEL;VALUE=uri;TYPE=cell:tel:+1-555-0100", "TEL;TYPE=home:+1 555 0101", "TEL:tel:+1-555-0102")
        assertEquals(emptyList<String>(), unreadNumbersToCarry(server, setOf("+1 555 0101"), 0).map { it.uri.number })
        assertEquals(listOf("+1-555-0100"), unreadNumbersToCarry(server, setOf("+1 555 0101"), 1).map { it.uri.number })
        assertEquals(listOf("+1-555-0100", "+1-555-0102"), unreadNumbersToCarry(server, emptySet(), 3).map { it.uri.number })
        // One the phone already has (as a 2.2.8 download writes it) is not added again
        assertEquals(listOf("+1-555-0102"), unreadNumbersToCarry(server, setOf("+1-555-0100"), 2).map { it.uri.number })
    }
}
