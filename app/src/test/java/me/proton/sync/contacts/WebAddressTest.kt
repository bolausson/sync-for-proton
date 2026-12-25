package me.proton.sync.contacts

import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import ezvcard.VCard
import me.proton.sync.contacts.FakePhone.Companion.addNote
import me.proton.sync.contacts.filter.RuleField
import me.proton.sync.contacts.filter.VCardContactView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Random

/**
 * The addresses of an iCloud or a Google file, which Proton web keeps as one list with commas for the seven parts ([WebAddress],
 * 2.2.10): ez-vcard takes the list for post office boxes, so the phone showed an address without anything in it, and through
 * 2.2.9 the contact's next phone edit put that over Proton's. The lines here are what web's own import code stored of made-up
 * files (WebClients shared/lib/contacts/helpers/import.ts, surgery.ts and vcard.ts, over ICAL.js 1.4), a later save in web
 * included. Made-up values only.
 */
class WebAddressTest {

    private val address = StructuredPostal.CONTENT_ITEM_TYPE

    /** `item1.ADR;type=HOME;type=pref:;;1 Sample Street\nRear House;Sampleton;SR;12345;Exampleland`, as iCloud exports one. */
    private val icloud = "ITEM1.ADR;TYPE=\"HOME,pref\";PREF=1:,,1 Sample Street\\nRear House,Sampleton,SR,12345,Exampleland"

    private val parts = listOf(
        StructuredPostal.POBOX, StructuredPostal.NEIGHBORHOOD, StructuredPostal.STREET, StructuredPostal.CITY, StructuredPostal.REGION,
        StructuredPostal.POSTCODE, StructuredPostal.COUNTRY,
    )

    /** What each address row of the phone holds, part by part. */
    private fun FakePhone.addresses(): List<List<String?>> = rows.filter { it.mimeType == address }.map { row -> parts.map { row[it] } }

    private fun shown(vararg lines: String): List<List<String?>> = FakePhone().apply { download(ProtonCopy.of(*lines)) }.addresses()

    /** The address lines without the PREF an upload numbers, and the "pref" among the types that says the same (WIRE-3). */
    private fun ProtonCopy.lists(): List<String> = lines("ADR").map { it.replace(Regex(";PREF=\\d"), "").replace("\"HOME,pref\"", "HOME") }

    private val none: List<String?> = List(7) { null }

    @Test
    fun `each part shows on the phone, as web stores the list and as its later saves leave it`() {
        val sample = listOf(null, null, "1 Sample Street\nRear House", "Sampleton", "SR", "12345", "Exampleland")
        assertEquals(listOf(sample), shown(icloud))
        // Every save of the contact in web, a new number say, adds six empty values.
        for (saves in 1..3) assertEquals(listOf(sample), shown(icloud + ",,,,,,".repeat(saves)))
        // Written so by the first builds of 2.2.10.
        assertEquals(listOf(sample), shown("$icloud;;;;;;"))
        // A comma or a semicolon inside a part, which web escapes no more than its own commas.
        assertEquals(listOf(listOf(null, null, "Second Way 2, Floor 3", "Sampleton", null, "54321", "Exampleland")), shown("ITEM2.ADR;TYPE=WORK;PREF=1:,,Second Way 2, Floor 3,Sampleton,,54321,Exampleland"))
        assertEquals(listOf(listOf(null, null, "Second Way 2", "Sample; City", null, "54321", "Exampleland")), shown("ITEM2.ADR;TYPE=WORK;PREF=1:,,Second Way 2,Sample; City,,54321,Exampleland"))
        assertEquals(listOf(listOf(null, null, "Way 2; left; 3", "Upper, Town", null, "1", "Land")), shown("ITEM2.ADR:,,Way 2; left; 3,Upper, Town,,1,Land,,,,,,,,,,,,"))
        // Every part, one part, and a Google address with a label, whose type web does not have.
        assertEquals(listOf(listOf("PO Box 7", "Apt 4", "Third 3", "Town", "R", "999", "Land")), shown("ITEM3.ADR;TYPE=WORK;PREF=1:PO Box 7,Apt 4,Third 3,Town,R,999,Land"))
        assertEquals(listOf(listOf(null, null, null, null, null, null, "Exampleland")), shown("ITEM4.ADR;TYPE=HOME;PREF=1:,,,,,,Exampleland"))
        assertEquals(listOf(listOf(null, null, "Fourth 4", "Gtown", "GR", "77777", "Gland")), shown("ITEM1.ADR;PREF=1:,,Fourth 4,Gtown,GR,77777,Gland", "ITEM1.X-ABLABEL:Cabin"))
        // A comma without a space after it cannot be told from web's: all of it shows, as the street, and no part in another's place.
        assertEquals(listOf(listOf(null, null, "Street 8, Rear, Town, 1", null, null, null, null)), shown("ITEM1.ADR;TYPE=HOME:,,Street 8,Rear,Town,,1,"))
        assertEquals(listOf(listOf(null, null, "Street 8, Rear, Town, 1, Land", null, null, null, null)), shown("ITEM1.ADR;TYPE=HOME:,,Street 8,Rear,Town,,1,Land,,,,,,"))
    }

    @Test
    fun `one in a single piece shows as the street, as does one with a space after each part and a comma in it`() {
        val piece = "Flat 12, Sample Apartments, MG Road, Near Station, East End, Sampleton, 400069, Land"
        for (line in listOf("ADR;TYPE=HOME:$piece", "ADR;TYPE=HOME:$piece;;;;;;", "ITEM1.ADR;TYPE=HOME:$piece")) {
            assertEquals(line, listOf(listOf(null, null, piece, null, null, null, null)), shown(line))
        }
        // What web stores of `item1.ADR;type=HOME:; ; Street 1\, Rear; Town; Region; 1; Land`: no contact with it could be read.
        assertEquals(listOf(listOf(null, null, "Street 1, Rear, Town, Region, 1, Land", null, null, null, null)), shown("ITEM1.ADR;TYPE=HOME;PREF=1:, , Street 1, Rear, Town, Region, 1, Land"))
        // Without that comma each value is a part, after a later save too.
        val spaced = listOf<String?>(null, null, " Street 1", " Town", " Region", " 1", " Land")
        for (saves in 0..2) assertEquals(listOf(spaced), shown("ITEM1.ADR;TYPE=HOME;PREF=1:, , Street 1, Town, Region, 1, Land" + ",,,,,,".repeat(saves)))
    }

    @Test
    fun `a semicolon a later save in web made a comma of puts no part in another's place`() {
        // `item1.ADR;type=HOME:;;Street 1\; Rear;Town;;1234;` as imported, and since: a value less is added for the semicolon, so
        // that the number of values is that of a list without one, and the postal code stood where the country does.
        assertEquals(listOf(listOf(null, null, "Street 1; Rear", "Town", null, "1234", null)), shown("ITEM1.ADR;TYPE=HOME;PREF=1:,,Street 1; Rear,Town,,1234,"))
        for (saved in listOf("", ",,,,,,")) {
            assertEquals(listOf(listOf(null, null, "Street 1, Rear, Town, 1234", null, null, null, null)), shown("ITEM1.ADR;TYPE=HOME;PREF=1:,,Street 1, Rear,Town,,1234,,,,,,$saved"))
            assertEquals(listOf(listOf(null, null, "Street 1, Rear, Town, Region", null, null, null, null)), shown("ITEM1.ADR;TYPE=HOME;PREF=1:,,Street 1, Rear,Town,Region,,,,,,,$saved"))
            assertEquals(listOf(listOf(null, null, "Street 1, Rear, Left, Town, Region", null, null, null, null)), shown("ITEM1.ADR;TYPE=HOME;PREF=1:,,Street 1, Rear, Left,Town,Region,,,,,,$saved"))
        }
        // A space typed before a part leaves it where it is.
        for (saves in 0..2) {
            val later = ",,,,,,".repeat(saves)
            assertEquals(listOf(listOf(null, null, "Street 1", " Town", "Region", "1234", "Land")), shown("ITEM1.ADR;TYPE=HOME;PREF=1:,,Street 1, Town,Region,1234,Land$later"))
            assertEquals(listOf(listOf(null, null, "Street 1", "Town", " CA", "12345", null)), shown("ITEM1.ADR;TYPE=HOME;PREF=1:,,Street 1,Town, CA,12345,$later"))
        }
        // As many values as an address has parts are its parts, a postal code among them or not.
        assertEquals(listOf(listOf(null, null, "Street 1", " Town", "Region", null, "Land")), shown("ITEM1.ADR;TYPE=HOME;PREF=1:,,Street 1, Town,Region,,Land"))
    }

    @Test
    fun `whatever an address holds, its contact can be read, and goes up with the text Proton has of a list`() {
        val random = Random(12)
        val pieces = listOf(",", ",", ",", ", ", ", ", ";", "; ", " ", "a", "1", "Town", "\\\\", "\\n", "\\,", "\\;", ":")
        var lists = 0
        repeat(5_000) {
            val value = (0..random.nextInt(23)).joinToString("") { pieces[random.nextInt(pieces.size)] }
            for (name in listOf("ADR;TYPE=HOME", "ITEM1.ADR")) {
                val read = ProtonCopy.of("$name:$value", "NOTE:Kept")
                val address = read.card.addresses.single()
                assertEquals("Kept", read.card.notes.single().value)
                if (WebAddress.isList(address)) {
                    lists++
                    assertEquals("$name:$value", ProtonCopy.after(read.card).lines("ADR").single())
                }
            }
        }
        assertTrue("$lists", lists > 1_000)
    }

    @Test
    fun `any other address is read as before`() {
        val lines = listOf(
            "ADR;TYPE=home:PO Box 7;Apt 4;Street 1;Town;R;1;Land", "ITEM1.ADR:;;Street 1\\, Rear;Town;;1;Land", "ADR:PO Box 7,PO Box 8;;Street 1,Rear;Town;;1;Land",
            "ADR:PO Box 7;;;;;;", "ADR:;;;;;;", "ITEM1.ADR:,,,,,,", "ADR:;;Street 1, Rear, Third, Fourth, Fifth, Sixth, Seventh;Town;;1;Land",
        )
        for (line in lines) {
            val read = ProtonCopy.of(line)
            assertFalse(line, WebAddress.isList(read.card.addresses.single()))
            assertEquals(line, read.by229.addresses.single(), read.card.addresses.single())
        }
    }

    @Test
    fun `the filter, the backup and the name repair read it as the download does`() {
        val card = ProtonCopy.of(icloud).card
        val view = VCardContactView(card)
        assertEquals(listOf("1 Sample Street\nRear House"), view.values(RuleField.ADDRESS_STREET))
        assertEquals(listOf("Sampleton"), view.values(RuleField.ADDRESS_LOCALITY))
        assertEquals(listOf("Exampleland"), view.values(RuleField.ADDRESS_COUNTRY))
        // A contact with a name, an email address and this counted as one with nothing but the first two, as Proton makes one itself.
        assertTrue(view.populated().containsAll(listOf(RuleField.ADDRESS_STREET, RuleField.ADDRESS_LOCALITY, RuleField.ADDRESS_REGION, RuleField.ADDRESS_POSTAL_CODE, RuleField.ADDRESS_COUNTRY)))
        // The name repair writes Proton's whole copy again, and so this line as it is.
        assertEquals(listOf(icloud.replace("\"HOME,pref\"", "HOME")), ProtonCopy.after(card).lines("ADR"))
        // A backup is read by other programs too.
        assertEquals(listOf("ITEM1.ADR;TYPE=HOME;PREF=1:;;1 Sample Street\\nRear House;Sampleton;SR;12345;Exampleland"), ProtonCopy.after(WebAddress.inVCardsForm(card)).lines("ADR"))
        val backup = code("backup/ContactsBackupBuilder.kt")
        assertTrue(backup, backup.contains("VCardText.read(contactDecryptor.decryptAndMergeCards(accountName, id, cards))") && backup.contains("?.let { withPhotosAsImages(WebOrganization.inVCardsForm(WebAddress.inVCardsForm(it))) }"))
        // The one reader: nobody parses Proton's copy past it.
        val parsers = File("src/main/java/me/proton/sync").walkTopDown().filter { it.isFile && it.name.endsWith(".kt") && "Ezvcard.parse(" in it.readText() }.map { it.name }.toSet()
        assertEquals(setOf("VCardText.kt", "ContactCardFixture.kt"), parsers)
        for ((file, reads) in mapOf(
            "contacts/ContactsSyncAdapter.kt" to listOf("return parsedCard(read.vCard)?.let { FetchedCard(it, read) }", "private fun parsedCard(text: String): VCard? = VCardText.read(text)"),
            "contacts/ContactCardResignPass.kt" to listOf("val server = VCardText.read(read.vCard) ?: return", "val trimmed = read.trimmed?.let(VCardText::read)"),
            "contacts/ContactNameRepair.kt" to listOf("VCardText.read(read.vCard)?.let { Copy(it, read.keyFieldCards) }"),
            "contacts/filter/ContactFilterServerPreview.kt" to listOf("val vCard = VCardText.read(merged) ?: return null"),
        )) reads.forEach { assertTrue("$file: $it", code(file).contains(it)) }
    }

    private fun code(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")
        .lines().filterNot { it.trim().let { t -> t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") } }.joinToString(" ").replace(Regex("\\s+"), " ")

    @Test
    fun `one the phone left goes up as Proton has it, character for character, edit after edit`() {
        val odd = "ITEM2.ADR;TYPE=WORK:,,A\\B Street 2, Floor 3,Sample; City,,1,Land,,,,,,"
        val proton = ProtonCopy.of(icloud, odd, "ADR;TYPE=other:;;Third 3;Town;;1;Land")
        val phone = FakePhone().apply { download(proton) }
        var copy = proton
        repeat(3) {
            phone.addNote()
            copy = phone.upload(copy)
            assertEquals(proton.lists(), copy.lists())
            assertTrue("$copy", copy.lines().none { "X-SFP" in it })
        }
        // In the other order too, as a contacts app may write the rows back.
        phone.rows.reverse()
        phone.dirty = true
        assertEquals(proton.lists().sorted(), phone.upload(copy).lists().sorted())
        // What Proton holds under the name the app keeps the text by is nothing the app put there.
        val foreign = ProtonCopy.of("ADR;X-SFP-ADR-TEXT=Elsewhere:;;Street 1;Town;;1;Land", "ITEM1.ADR;X-SFP-ADR-TEXT=Elsewhere:,,Street 2,Town,,2,Land")
        assertEquals(listOf("ADR:;;Street 1;Town;;1;Land", "ITEM1.ADR:,,Street 2,Town,,2,Land"), ProtonCopy.after(foreign.card).lines("ADR"))
    }

    @Test
    fun `one changed on the phone goes up in vCard's own form, with Proton's other parts`() {
        val proton = ProtonCopy.of("ITEM1.ADR;TYPE=HOME:PO Box 7,Apt 4,Street 1, Rear,Town,R,1,Land,,,,,,")
        fun after(edit: FakePhone.() -> Unit) = FakePhone().apply { download(proton); edit() }.upload(proton).lists().singleOrNull()
        assertEquals("ITEM1.ADR;TYPE=HOME:PO Box 8;Apt 4;Street 1\\, Rear;Town;R;1;Land", after { edit(address, StructuredPostal.POBOX to "PO Box 8") })
        assertEquals("ITEM1.ADR;TYPE=HOME:;Apt 4;Street 1\\, Rear;Town;R;1;Land", after { edit(address, StructuredPostal.POBOX to "") })
        assertEquals("ITEM1.ADR;TYPE=HOME:PO Box 7;;Street 1\\, Rear;Town;R;1;Land", after { edit(address, StructuredPostal.NEIGHBORHOOD to null) })
        assertEquals("ITEM1.ADR;TYPE=work:PO Box 7;Apt 4;Street 1\\, Rear;Town;R;1;Land", after { edit(address, StructuredPostal.TYPE to StructuredPostal.TYPE_WORK) })
        assertEquals("ADR;TYPE=home:PO Box 7;Apt 4;Street 2;Town;R;1;Land", after { edit(address, StructuredPostal.STREET to "Street 2") })
        assertNull(after { delete(address) })
        // And reads the same on another phone, and after web's next save has made a list of it again.
        val changed = FakePhone().apply { download(proton); edit(address, StructuredPostal.POBOX to "PO Box 8") }.upload(proton)
        val eight = listOf<String?>("PO Box 8", "Apt 4", "Street 1, Rear", "Town", "R", "1", "Land")
        assertEquals(listOf(eight), FakePhone().apply { download(changed) }.addresses())
        assertEquals(listOf(eight), shown("ITEM1.ADR;TYPE=HOME;PREF=1:PO Box 8,Apt 4,Street 1, Rear,Town,R,1,Land"))
    }

    // ---- The rows a download up to 2.2.9 left empty -----------------------------------------------------------------

    @Test
    fun `the look fills the row 2_2_9 left empty, in place, with nothing sent`() {
        val proton = ProtonCopy.of(icloud, "ADR;TYPE=work:PO Box 9;;;;;;", "ITEM2.ADR:,,Second 2,Town,,2,Land,,,,,,", "TEL;TYPE=cell:+12025550100")
        val phone = FakePhone().apply { downloadBy229(proton) }
        assertEquals(List(3) { none }, phone.addresses())
        val ids = phone.rows.map { it.id }
        val completion = phone.look(proton)
        assertTrue(completion!!.short)
        assertEquals("no row added, none removed", ids, phone.rows.map { it.id })
        assertEquals(FakePhone().apply { download(proton) }.addresses(), phone.addresses())
        assertFalse(phone.dirty)
        assertNull("once", phone.look(proton))
        // The next edit leaves Proton's lines alone.
        phone.addNote()
        assertEquals(proton.lists(), phone.upload(proton).lists())
        // Rows of the first builds of 2.2.10, their own mark on them, count as such rows.
        val built = FakePhone().apply { downloadBy229(proton); mark = "3" }
        assertNotNull(built.look(proton))
        assertEquals(phone.addresses(), built.addresses())
        // One that shows it all has nothing to be filled.
        assertFalse(LegacyPhoneCopies.mayBeShort(ProtonCopy.of("ADR;TYPE=home:;;Street 1;Town;;1;Land").card, null))
        assertTrue(LegacyPhoneCopies.mayBeShort(ProtonCopy.of(icloud).card, null))
    }

    @Test
    fun `an empty row the user deleted does not come back, and the one left gets no address that may not be its own`() {
        val home = "ITEM1.ADR;TYPE=HOME:,,Street 1,Town,,1,Land"
        val work = "ITEM2.ADR;TYPE=WORK:,,Street 2,Town,,2,Land"
        val other = "ITEM3.ADR;TYPE=HOME:,,Street 3,Town,,3,Land"
        fun street(line: String) = listOf<String?>(null, null) + line.substringAfter(":,,").split(",").map { it.ifEmpty { null } }
        /** The rows left of [proton]'s, deleted by [delete] under 2.2.9 where an upload rule kept the edit on the phone, after the look. */
        fun left(vararg proton: String, delete: FakePhone.() -> Unit) = FakePhone().apply {
            downloadBy229(ProtonCopy.of(*proton))
            delete()
            dirty = false
            look(ProtonCopy.of(*proton))
        }.addresses()
        val typed = { row: DataRow -> row[StructuredPostal.TYPE] == StructuredPostal.TYPE_WORK.toString() }
        assertEquals("told by its type", listOf(street(home)), left(home, work) { delete(address) { typed(it) } })
        assertEquals("either could be the one left", listOf(none), left(home, other) { rows.remove(rows.last { it.mimeType == address }) })
        assertEquals("all deleted: none is made", emptyList<List<String?>>(), left(home, other, work) { delete(address) })
        // One of a post office box only is on the phone as an empty row too, so it is counted with them.
        assertEquals(listOf(none), left("ADR;TYPE=home:PO Box 9;;;;;;", home) { rows.remove(rows.first { it.mimeType == address }) })
        // Both left, in Proton's order.
        assertEquals(listOf(street(home), street(other)), left(home, other) {})
        // An empty row of some app's own beside it: the first takes the address, and the other stays as it is.
        assertEquals(listOf(street(home), none), left(home) { add(address, StructuredPostal.TYPE to StructuredPostal.TYPE_HOME) })
    }

    @Test
    fun `the piece 2_2_9 took for the street of one with two semicolons in it never goes up in its place`() {
        val piece = "ITEM1.ADR;TYPE=HOME:,,Street 1; Rear; Left,Town,Region,1234,Land"
        // Beside another of its type, whose row is empty. And folded by web at a space inside that piece, which 2.2.9 cut there.
        val second = "ITEM2.ADR;TYPE=HOME:,,Second 2,Town,,2,Land"
        val cut = "ITEM1.ADR;TYPE=HOME:,,Street 1; Rear House; Left of the Long Garden by the \r\n Station; Floor 3,Town,Region,1234,Land"
        val held = mapOf(listOf(piece) to listOf(" Left"), listOf(piece, second) to listOf(" Left", null), listOf(cut, second) to listOf(" Left of the Long Garden by theStation", null))
        for ((lines, streets) in held) {
            val proton = ProtonCopy.of(*lines.toTypedArray())
            val fresh = FakePhone().apply { download(proton) }.addresses()
            fun by229() = FakePhone().apply { downloadBy229(proton) }.also { assertEquals(streets, it.column(address, StructuredPostal.STREET)) }
            // The edit goes up before the look.
            val edited = by229().apply { addNote() }
            assertEquals(proton.lists(), edited.upload(proton).lists())
            assertEquals(fresh, edited.addresses())
            // The look comes first, and marks the rows, so that the next edit reads them as they are.
            val looked = by229()
            assertTrue(looked.look(proton)!!.short)
            assertEquals(fresh, looked.addresses())
            looked.addNote()
            assertEquals(proton.lists(), looked.upload(proton).lists())
            assertTrue(by229().holdsAll(proton))
        }
        // Its street typed anew is another address, as for a row 2.2.9 left empty.
        val typed = FakePhone().apply { downloadBy229(ProtonCopy.of(piece)); edit(address, StructuredPostal.STREET to "New Street 5") }
        assertEquals(listOf("ADR;TYPE=home:;;New Street 5;;;;"), typed.upload(ProtonCopy.of(piece)).lists())
    }

    @Test
    fun `an edit that goes up before the look keeps the list on Proton and fills the row`() {
        val proton = ProtonCopy.of(icloud, "ITEM2.ADR;TYPE=WORK:,,Second 2,Town,,2,Land")
        val phone = FakePhone().apply { downloadBy229(proton); addNote() }
        val before = phone.rows.filter { it.mimeType == address }.map { it.id }
        val after = phone.upload(proton)
        assertEquals("through 2.2.9 two empty addresses", proton.lists(), after.lists())
        assertEquals(FakePhone().apply { download(proton) }.addresses(), phone.addresses())
        assertEquals(before, phone.rows.filter { it.mimeType == address }.map { it.id })
        assertTrue(ContactsMapper.rowsCurrent(phone.mark))
        // From then on a part cleared, or the address deleted, is the user's doing.
        phone.delete(address) { it[StructuredPostal.TYPE] == StructuredPostal.TYPE_HOME.toString() }
        assertEquals(listOf("ITEM2.ADR;TYPE=WORK:,,Second 2,Town,,2,Land"), phone.upload(after).lists())
        // Its row deleted with that first edit: the address goes from Proton, as any deleted on the phone.
        val gone = FakePhone().apply { downloadBy229(proton); delete(address) { it[StructuredPostal.TYPE] == StructuredPostal.TYPE_WORK.toString() } }
        assertEquals(proton.lists().take(1), gone.upload(proton).lists())
        assertEquals(1, gone.addresses().size)
        // No answer to it: the edit waits, the rows whole all the same.
        val waiting = FakePhone().apply { downloadBy229(proton); addNote() }
        waiting.unanswered(waiting.send(proton).second)
        assertEquals(FakePhone().apply { download(proton) }.addresses(), waiting.addresses())
        // An address typed into the empty row is another one.
        val typed = FakePhone().apply { downloadBy229(ProtonCopy.of(icloud)); edit(address, StructuredPostal.STREET to "New Street 5") }
        assertEquals(listOf("ADR;TYPE=home:;;New Street 5;;;;"), typed.upload(ProtonCopy.of(icloud)).lists())
    }

    @Test
    fun `a contact recorded ahead of Proton holds such an address where its row is the empty one, or whole`() {
        val proton = ProtonCopy.of(icloud, "NOTE:Kept")
        assertTrue(FakePhone().apply { downloadBy229(proton) }.holdsAll(proton))
        assertTrue(FakePhone().apply { download(proton) }.holdsAll(proton))
        assertFalse("moved in web since", FakePhone().apply { download(proton) }.holdsAll(ProtonCopy.of(icloud.replace("Sampleton", "Othertown"), "NOTE:Kept")))
        assertFalse("no row for it", FakePhone().apply { downloadBy229(proton); delete(address) }.holdsAll(proton))
    }

    @Test
    fun `one kept in memory by its text is copied with it, and a list is one for as long as it is Proton's`() {
        val read = ProtonCopy.of(icloud).card.addresses.single()
        assertTrue(WebAddress.isList(read))
        assertTrue(WebAddress.isList(read.copy()))
        val card = VCard().apply { addAddress(read.copy()) }
        assertFalse(WebAddress.isList(WebAddress.inVCardsForm(card).addresses.single()))
        assertTrue("the one it was copied from stays as it is", WebAddress.isList(read))
    }
}
