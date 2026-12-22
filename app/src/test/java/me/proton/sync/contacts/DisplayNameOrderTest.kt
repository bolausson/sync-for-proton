package me.proton.sync.contacts

import ezvcard.Ezvcard
import ezvcard.VCard
import ezvcard.VCardVersion
import me.proton.sync.contacts.ContactsSyncAdapter.Companion.addressGroups
import me.proton.sync.contacts.ContactsSyncAdapter.Companion.applyDisplayNameOrder
import me.proton.sync.contacts.ContactsSyncAdapter.Companion.displayNameOrder
import me.proton.sync.contacts.ContactsSyncAdapter.Companion.recordedDisplayName
import me.proton.sync.contacts.ContactsSyncAdapter.Companion.unreadNumbersToCarry
import me.proton.sync.contacts.ContactsSyncAdapter.Companion.withoutGroupCollisions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** B-100: the display names a phone-side upload sends, and addresses that shared a vCard group. */
class DisplayNameOrderTest {

    /** The upload's names: the phone's own for -1. */
    private fun sent(server: List<String?>, phone: String?, recorded: String?): List<String?>? =
        displayNameOrder(server, phone, recorded)?.map { if (it < 0) phone else server[it] }

    @Test
    fun `one display name on Proton goes up as Proton has it unless the phone renamed it`() {
        assertEquals(listOf(0), displayNameOrder(listOf("Full"), "Full", "Full"))
        assertNull(displayNameOrder(listOf("Full"), "Renamed", null))
        assertNull(displayNameOrder(emptyList(), "Full", null))
        assertNull(displayNameOrder(listOf("Full"), null, "Full"))
    }

    @Test
    fun `a name the phone did not rename goes up byte for byte as Proton has it, a no-break space at its end included`() {
        // Found on a device (2.2.10): the pin-legacy fixture's name ends in a no-break space, which Kotlin's trim() takes;
        // the merge dropped it on its way to the phone, and the phone's name then went up without it.
        val proton = "Sync fixture B-100 pin legacy\u00A0"
        val phone = "Sync fixture B-100 pin legacy"
        assertEquals(listOf(proton), sent(listOf(proton), phone, phone))
        assertEquals(listOf(" Spaced Name "), sent(listOf(" Spaced Name "), "Spaced Name", null))
        assertEquals(listOf(proton, "Other"), sent(listOf(proton, "Other"), phone, proton))
        assertEquals(listOf("Other", proton), sent(listOf("Other", proton), phone, phone))
        // A rename still goes up as the phone has it (null: the phone's one name, as always).
        assertNull(displayNameOrder(listOf(proton), "Renamed", proton))
        assertEquals(listOf(-1, 1), displayNameOrder(listOf(proton, "Other"), "Renamed", proton))
    }

    /** Proton's display names as its card holds them, each FN line as given. */
    private fun serverFns(vararg lines: String) =
        Ezvcard.parse((listOf("BEGIN:VCARD", "VERSION:4.0") + lines + "END:VCARD").joinToString("\r\n")).first().formattedNames

    /** An upload built from the phone's rows, with the phone's one display name [phone]. */
    private fun upload(phone: String) = VCard().apply { setFormattedName(phone) }

    /** The FN lines ez-vcard writes for [vCard], as the upload sends them. */
    private fun fnLines(vCard: VCard): List<String> =
        Ezvcard.write(vCard).version(VCardVersion.V4_0).prodId(false).go().lines().filter { it.startsWith("FN") }

    @Test
    fun `the upload sends Proton's one name byte for byte when the phone did not rename it, without PREF (R7C-B2-UPLOAD-UNTESTED)`() {
        // The device case (2.2.10): the phone's name without the no-break space Proton's ends in. Through 2.2.9 the phone's
        // went up and Proton lost the no-break space; one name goes up without PREF.
        val vCard = upload("Sync fixture B-100 pin legacy")
        assertEquals(0, applyDisplayNameOrder(vCard, serverFns("FN:Sync fixture B-100 pin legacy\u00A0"), "Sync fixture B-100 pin legacy"))
        assertEquals(listOf("Sync fixture B-100 pin legacy\u00A0"), vCard.formattedNames.map { it.value })
        assertNull(vCard.formattedName.pref)
        assertEquals(listOf("FN:Sync fixture B-100 pin legacy\u00A0"), fnLines(vCard))
        // Proton's own PREF on its one name does not go up either.
        val prefd = upload("Name")
        applyDisplayNameOrder(prefd, serverFns("FN;PREF=1:Name\u00A0"), null)
        assertEquals(listOf("FN:Name\u00A0"), fnLines(prefd))
    }

    @Test
    fun `the upload sends the phone's name when the phone renamed it, and changes nothing without Proton's names`() {
        val renamed = upload("Renamed")
        assertEquals(0, applyDisplayNameOrder(renamed, serverFns("FN:Name\u00A0"), "Name"))
        assertEquals(listOf("FN:Renamed"), fnLines(renamed))
        val none = upload("Only the phone's")
        assertEquals(0, applyDisplayNameOrder(none, emptyList(), null))
        assertEquals(listOf("FN:Only the phone's"), fnLines(none))
    }

    @Test
    fun `several names go up in Proton's order with Proton's texts, numbered PREF 1 to n`() {
        val kept = upload("Full")
        assertEquals(1, applyDisplayNameOrder(kept, serverFns("FN;PREF=1:Full\u00A0", "FN;PREF=2:Short"), "Full"))
        assertEquals(listOf("FN;PREF=1:Full\u00A0", "FN;PREF=2:Short"), fnLines(kept))
        // Renamed: the phone's first, Proton's others after it, the renamed one left out.
        val renamed = upload("Renamed")
        assertEquals(1, applyDisplayNameOrder(renamed, serverFns("FN;PREF=1:Full", "FN;PREF=2:Short"), "Full"))
        assertEquals(listOf("FN;PREF=1:Renamed", "FN;PREF=2:Short"), fnLines(renamed))
        // A phone written through 2.2.7 shows the least preferred: Proton's order stays all the same.
        val legacy = upload("Short")
        assertEquals(1, applyDisplayNameOrder(legacy, serverFns("FN;PREF=1:Full", "FN;PREF=2:Short"), "Short"))
        assertEquals(listOf("FN;PREF=1:Full", "FN;PREF=2:Short"), fnLines(legacy))
        assertTrue(legacy.formattedNames.all { it.pref != null })
    }

    @Test
    fun `not renamed keeps Proton's names in Proton's order`() {
        assertEquals(listOf("Full", "Short"), sent(listOf("Full", "Short"), "Full", "Full"))
        // Proton's own names, every one of them: none is the phone's (-1).
        assertEquals(listOf(0, 1), displayNameOrder(listOf("Full", "Short"), "Full", "Full"))
    }

    @Test
    fun `a record from before this fix keeps Proton's order`() {
        // The merge kept Proton's least preferred name, so the phone shows Short and the record says Short
        assertEquals(listOf(0, 1), displayNameOrder(listOf("Full", "Short"), "Short", "Short"))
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
    fun `each of Proton's address groups goes to one of the phone's addresses, an address held twice keeping both`() {
        // Matched without case and the whitespace at either end; an address Proton has no group for takes none.
        assertEquals(
            listOf("item1", null, "item2"),
            addressGroups(listOf("Alice@Example.test ", "new@example.test", "bob@example.test"),
                listOf("alice@example.test" to "item1", "bob@example.test" to "item2", "plain@example.test" to null)),
        )
        // Held twice on Proton and on the phone: each keeps its own group (through 2.2.9 both took item2, the repeat lost
        // it, and item1's pinned key and settings were dropped as those of an address gone).
        val twice = listOf("same@example.test" to "item1", "same@example.test" to "item2")
        assertEquals(listOf("item1", "item2"), addressGroups(listOf("same@example.test", "same@example.test"), twice))
        // One of the two deleted on the phone: the one left takes a group of the address; a copy added on it takes none.
        assertEquals(listOf("item1"), addressGroups(listOf("same@example.test"), twice))
        assertEquals(listOf("item1", null), addressGroups(listOf("one@example.test", "one@example.test"), listOf("one@example.test" to "item1")))
        assertEquals(listOf<String?>(null), addressGroups(listOf(null), listOf<Pair<String?, String?>>(null to "item1", " " to "item2")))
    }

    @Test
    fun `a path that does not rewrite the phone keeps the recorded name while the card still has it`() {
        // A phone written through 2.2.7 shows Proton's least preferred name; the record stays with it
        assertEquals("Jane A.", recordedDisplayName("Jane A.", listOf("Jane Appleseed", "Jane A.")))
        assertEquals("Jane Appleseed", recordedDisplayName("Gone", listOf("Jane Appleseed", "Jane A.")))
        assertEquals("Jane Appleseed", recordedDisplayName(null, listOf("Jane Appleseed", "Jane A.")))
        // With the record kept, the next upload keeps Proton's order instead of dropping the preferred name
        assertEquals(listOf(0, 1), displayNameOrder(listOf("Jane Appleseed", "Jane A."), "Jane A.", "Jane A."))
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
