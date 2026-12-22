package me.proton.sync.contacts

import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import me.proton.sync.contacts.filter.RuleField
import me.proton.sync.contacts.filter.VCardContactView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** B-125: names and texts of a contact that an edit of something else on the phone changed on Proton. Made-up values only. */
class ImportedTextsTest {

    private fun FakePhone.note(): FakePhone = apply { add(Note.CONTENT_ITEM_TYPE, Note.NOTE to "Edited") }

    @Test
    fun `a display name the phone shortens stays Proton's beside a title, a middle name or a suffix`() {
        val proton = ProtonCopy.of("N:Sample;Max;Erik;Dr.;", fn = "Dr. Max Erik Sample (Office)")
        for (old in listOf(false, true)) {
            val phone = FakePhone().apply { if (old) downloadBy229(proton) else download(proton) }
            phone.edit(StructuredName.CONTENT_ITEM_TYPE, StructuredName.DISPLAY_NAME to "Max Sample")
            val copy = phone.note().upload(proton)
            assertEquals("Dr. Max Erik Sample (Office)", copy.card.formattedName.value)
            // And with the edit after that, by the name the first one recorded.
            assertEquals("Dr. Max Erik Sample (Office)", phone.note().upload(copy).card.formattedName.value)
        }
        // Renamed on the phone, or its title taken off: the phone's.
        for (edit in listOf(arrayOf(StructuredName.DISPLAY_NAME to "Max Example", StructuredName.FAMILY_NAME to "Example"), arrayOf(StructuredName.DISPLAY_NAME to "Max Sample", StructuredName.PREFIX to null))) {
            val phone = FakePhone().apply { download(proton); edit(StructuredName.CONTENT_ITEM_TYPE, *edit) }
            assertEquals(edit.first().second, phone.upload(proton).card.formattedName.value)
        }
    }

    @Test
    fun `a second last or first name after a plain comma reaches the phone and stays on Proton`() {
        val proton = ProtonCopy.of("N:Doe,Jr.;John,Jack;;;", fn = "John Doe, Jr.")
        val phone = FakePhone().apply { download(proton) }
        assertEquals(listOf("Doe, Jr."), phone.column(StructuredName.CONTENT_ITEM_TYPE, StructuredName.FAMILY_NAME))
        assertEquals(listOf("John, Jack"), phone.column(StructuredName.CONTENT_ITEM_TYPE, StructuredName.GIVEN_NAME))
        assertEquals(listOf("N:Doe,Jr.;John,Jack;;;"), phone.note().upload(proton).lines("N"))
        // Rows of a version that read the first of them only: at every edit, as nothing makes them whole.
        val old = FakePhone().apply { download(proton); edit(StructuredName.CONTENT_ITEM_TYPE, StructuredName.FAMILY_NAME to "Doe", StructuredName.GIVEN_NAME to "John") }
        val copy = old.note().upload(proton)
        assertEquals(listOf("N:Doe,Jr.;John,Jack;;;"), copy.lines("N"))
        assertEquals(listOf("N:Doe,Jr.;John,Jack;;;"), old.note().upload(copy).lines("N"))
        // Renamed on the phone: the phone's.
        phone.edit(StructuredName.CONTENT_ITEM_TYPE, StructuredName.FAMILY_NAME to "Example")
        assertEquals("Example", phone.upload(proton).card.structuredName.family)
        // A comma that belongs to the name was and is one name.
        val escaped = ProtonCopy.of("N:Doe\\, Jr.;John;;;")
        assertEquals("Doe, Jr.", escaped.card.structuredName.family)
        assertEquals("Doe, Jr.", FakePhone().apply { download(escaped) }.note().upload(escaped).card.structuredName.family)
    }

    @Test
    fun `fields vCard 4 has no name for stay on Proton`() {
        val lines = arrayOf("CLASS:PUBLIC", "MAILER:Sample Mail 1.0", "SORT-STRING:Person")
        val text = VCardText.of(ProtonCopy.of(*lines).card.apply { version = ezvcard.VCardVersion.V4_0 })
        for (line in lines) assertTrue(text, text.lines().contains(line))
    }

    @Test
    fun `a name of empty parts is none, so the name mode reaches it`() {
        val proton = ProtonCopy.of("N:;;;;", fn = "app@example.test")
        for ((mode, column) in mapOf(ContactNameMode.GIVEN to StructuredName.GIVEN_NAME, ContactNameMode.FAMILY to StructuredName.FAMILY_NAME)) {
            assertEquals("$mode", listOf("app@example.test"), FakePhone(mode).apply { download(proton) }.column(StructuredName.CONTENT_ITEM_TYPE, column))
        }
        assertEquals("app@example.test", PhoneFields.borrowedNickname(proton.card, ContactNameMode.NICKNAME))
        for (mode in ContactNameMode.entries) {
            val sent = FakePhone(mode).apply { download(proton) }.note().upload(proton)
            assertEquals("$mode", "app@example.test", sent.card.formattedName.value)
            assertFalse("$mode ${sent.lines("N")}", ContactsSyncAdapter.hasStructuredName(sent.card))
            assertEquals("$mode", emptyList<String>(), sent.lines("NICKNAME"))
        }
    }

    @Test
    fun `the only display name keeps its language and label`() {
        val signed = "BEGIN:VCARD\r\nVERSION:4.0\r\nitem5.FN;PREF=1;LANGUAGE=en:Sample Person\r\nUID:proton-web-1234\r\nEND:VCARD"
        val proton = ProtonCopy(signed, "BEGIN:VCARD\r\nVERSION:4.0\r\nN:Person;Sample;;;\r\nEND:VCARD")
        assertEquals(listOf("item5.FN;LANGUAGE=en:Sample Person"), FakePhone().apply { download(proton) }.note().upload(proton).lines("FN"))
    }

    @Test
    fun `a backslash in a labelled field of web's stays`() {
        // With the group web writes the text as it stands, and shows it so.
        val proton = ProtonCopy.of("item3.NOTE:Path C:\\temp and D:\\\\x\\, y", "item4.TITLE:R\\D")
        assertEquals("Path C:\\temp and D:\\x, y", proton.card.notes.single().value)
        val sent = FakePhone().apply { download(proton) }.also { it.add(StructuredPostal.CONTENT_ITEM_TYPE, StructuredPostal.CITY to "Town") }.upload(proton)
        assertEquals("Path C:\\temp and D:\\x, y", sent.card.notes.single().value)
        assertEquals("item4.TITLE:R\\D", sent.lines("TITLE").single())
        // Folded between the backslash and the letter; without a group as vCard has it.
        assertEquals("a\\tb", VCardText.read("BEGIN:VCARD\r\nVERSION:4.0\r\nFN:x\r\nitem1.NOTE:a\\\r\n tb\r\nEND:VCARD")!!.notes.single().value)
        assertEquals("a\nb", VCardText.read("BEGIN:VCARD\r\nVERSION:4.0\r\nFN:x\r\nitem1.NOTE:a\\nb\r\nEND:VCARD")!!.notes.single().value)
    }

    @Test
    fun `an address web keeps as a list is read with a semicolon in its building too`() {
        val line = "ITEM1.ADR:,Building B; Floor 2,Street 1,Town,,1,Land"
        val address = ProtonCopy.of(line).card.addresses.single()
        assertEquals(listOf("Building B; Floor 2", "Street 1", "Town", "1", "Land"), with(address) { listOf(extendedAddress, streetAddress, locality, postalCode, country) })
        assertEquals(listOf(line), FakePhone().apply { download(ProtonCopy.of(line)) }.note().upload(ProtonCopy.of(line)).lines("ADR"))
        // vCard's own form in a group, commas and all, and a list without a group are none of web's.
        for (own in listOf("item1.ADR:;;Street 1,Rear;Town,Village;A,B,C;1;Land", "ADR:,Building B; Floor 2,Street 1,Town,,1,Land")) {
            assertFalse(own, WebAddress.isList(ProtonCopy.of(own).card.addresses.single()))
        }
        assertFalse(VCardText.of(ProtonCopy.of("item1.ADR:;;Street 1;Town;;1;Land").card).contains("X-SFP"))
    }

    @Test
    fun `an escaped colon is a colon, so a labelled website of a Google file stays a link (review of B-125)`() {
        val proton = ProtonCopy.of("ITEM1.URL:http\\://www.example.test/a", "ITEM1.X-ABLABEL:Shop")
        assertEquals("http://www.example.test/a", proton.card.urls.single().value)
        val sent = FakePhone().apply { download(proton) }.note().upload(proton)
        assertEquals("http://www.example.test/a", sent.card.urls.single().value)
        assertEquals("its label stays tied to it", "ITEM1", sent.card.urls.single().group.uppercase())
        // A backslash of the text's own before a colon is written as two, or it would read as the escape.
        val path = ProtonCopy.of("item3.NOTE:Drive C\\\\: old")
        assertEquals("Drive C\\: old", path.card.notes.single().value)
        assertEquals("Drive C\\: old", VCardText.read(VCardText.of(path.card.apply { version = ezvcard.VCardVersion.V4_0 }))!!.notes.single().value)
    }

    @Test
    fun `a display name of all parts is Android's too, and a semicolon in the post office box is read (review of B-125)`() {
        val proton = ProtonCopy.of("N:Sample;Max;Erik;Dr.;Jr.", fn = "Dr. Max Erik Sample Jr. (Office)")
        for (shown in listOf("Dr. Max Erik Sample, Jr.", "Dr. Max Erik Sample Jr.", "Max Sample")) {
            val phone = FakePhone().apply { download(proton); edit(StructuredName.CONTENT_ITEM_TYPE, StructuredName.DISPLAY_NAME to shown) }
            assertEquals(shown, "Dr. Max Erik Sample Jr. (Office)", phone.note().upload(proton).card.formattedName.value)
        }
        val typed = FakePhone().apply { download(proton); edit(StructuredName.CONTENT_ITEM_TYPE, StructuredName.DISPLAY_NAME to "Maxi") }
        assertEquals("Maxi", typed.note().upload(proton).card.formattedName.value)
        val line = "ITEM1.ADR:Box 7; Annex,,Street 1,Town,,1,Land"
        val address = ProtonCopy.of(line).card.addresses.single()
        assertEquals(listOf("Box 7; Annex", "Street 1", "Town"), listOf(address.poBox, address.streetAddress, address.locality))
        assertEquals(listOf(line), FakePhone().apply { download(ProtonCopy.of(line)) }.note().upload(ProtonCopy.of(line)).lines("ADR"))
        // vCard 3's fields go back as they stand, as web takes them so.
        val old = ProtonCopy.of("MAILER:Mail, 1; beta", "SORT-STRING:Person, S")
        assertEquals(setOf("MAILER:Mail, 1; beta", "SORT-STRING:Person, S"), VCardText.of(old.card.apply { version = ezvcard.VCardVersion.V4_0 }).lines().filter { "MAILER" in it || "SORT" in it }.toSet())
    }

    @Test
    fun `a phone edit keeps what older versions had read otherwise (review of B-125)`() {
        val note = ProtonCopy.of("item3.NOTE:Path C:\\temp", "item4.TITLE:R\\D")
        val phone = FakePhone().apply { download(note) }
        phone.edit(Note.CONTENT_ITEM_TYPE, Note.NOTE to "Path C:temp")
        phone.edit(android.provider.ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE, android.provider.ContactsContract.CommonDataKinds.Organization.TITLE to "RD")
        phone.add(StructuredPostal.CONTENT_ITEM_TYPE, StructuredPostal.CITY to "Town")
        val sent = phone.upload(note)
        assertEquals("Path C:\\temp", sent.card.notes.single().value)
        assertEquals("R\\D", sent.card.titles.single().value)
        // Changed on the phone besides: the phone's.
        phone.edit(Note.CONTENT_ITEM_TYPE, Note.NOTE to "Path D:temp")
        assertEquals("Path D:temp", phone.upload(note).card.notes.single().value)

        val line = "ITEM1.ADR:,Building B; Floor 2,Street 1,Town,,1,Land"
        val list = ProtonCopy.of(line)
        fun shown() = FakePhone().apply {
            download(list)
            // As 2.2.10 read it: a piece in the neighbourhood, and nothing else.
            edit(
                StructuredPostal.CONTENT_ITEM_TYPE, StructuredPostal.POBOX to null, StructuredPostal.NEIGHBORHOOD to " Floor 2", StructuredPostal.STREET to null,
                StructuredPostal.CITY to null, StructuredPostal.POSTCODE to null, StructuredPostal.COUNTRY to null
            )
        }
        assertEquals(listOf(line), shown().note().upload(list).lines("ADR"))
        val moved = shown().apply { edit(StructuredPostal.CONTENT_ITEM_TYPE, StructuredPostal.CITY to "Elsewhere") }.upload(list)
        assertEquals("Elsewhere", moved.card.addresses.single().locality)
        // Cut down to its box on the phone, one every version read whole goes up so (second review).
        val whole = ProtonCopy.of("ITEM1.ADR:Box 7,,Street 1,Town,,1,Land")
        val cut = FakePhone().apply {
            download(whole)
            edit(StructuredPostal.CONTENT_ITEM_TYPE, StructuredPostal.STREET to null, StructuredPostal.CITY to null, StructuredPostal.POSTCODE to null, StructuredPostal.COUNTRY to null)
        }.upload(whole).card.addresses.single()
        assertEquals(listOf("Box 7", null, null), listOf(cut.poBox, cut.streetAddress, cut.locality))
    }

    @Test
    fun `an address of a post office box alone is content no rule can overlook, and the rules' test names the contacts it has`() {
        fun other(line: String) = RuleField.OTHER_CONTENT in VCardContactView(ProtonCopy.of(line).card).populated()
        assertTrue(other("ADR:PO Box 7;;;;;;"))
        assertTrue(other("ADR:;Building B;;;;;"))
        assertFalse(other("ADR:PO Box 7;;Street 1;Town;;1;Land"))
        assertFalse(other("ADR:;;;;;;"))
        val preview = File("src/main/java/me/proton/sync/contacts/filter/ContactFilterServerPreview.kt").readText()
        assertTrue(preview.contains("\"only \${needCard.size - missing} of \${needCard.size} contacts could be fetched\""))
    }
}
