package me.proton.sync.backup

import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Event
import android.provider.ContactsContract.CommonDataKinds.GroupMembership
import android.provider.ContactsContract.CommonDataKinds.Im
import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Organization
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.Photo
import android.provider.ContactsContract.CommonDataKinds.Relation
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import android.provider.ContactsContract.CommonDataKinds.Website
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.Groups
import android.provider.ContactsContract.RawContacts
import ezvcard.Ezvcard
import ezvcard.VCard
import ezvcard.parameter.ImageType
import ezvcard.property.Anniversary
import ezvcard.property.RawProperty
import ezvcard.property.Related
import me.proton.sync.contacts.ContactNameMode
import me.proton.sync.contacts.ContactsMapper
import me.proton.sync.contacts.DataRow
import me.proton.sync.contacts.PhoneFields
import me.proton.sync.contacts.ShownFields
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/**
 * The contacts of the phone's copy (PhoneCopyContacts, 2.2.10): every kind of row a contacts app writes, from its columns
 * to the vCard text and back through ez-vcard, as another program reads the file. Made-up values only.
 */
class PhoneCopyContactsTest {

    private var nextId = 1L

    private fun row(mimeType: String, vararg columns: Pair<String, Any?>) =
        DataRow(nextId++, mimeType, PhoneCopyContacts.DATA_COLUMNS.associateWith { null } + columns.associate { (c, v) -> c to v?.toString() })

    /** What the reader asks only for the columns the writer selects: any other fails the test. */
    private fun columns(allowed: Array<String>, vararg values: Pair<String, Any?>) = PhoneFields.Row { column ->
        assertTrue("$column is not selected", column in allowed)
        values.toMap()[column]?.toString()
    }

    private fun contact(vararg values: Pair<String, Any?>) =
        PhoneCopyContacts.Contact(columns(PhoneCopyContacts.COLUMNS, RawContacts._ID to 7, *values))

    private fun name(display: String?, given: String? = null, family: String? = null, vararg more: Pair<String, Any?>) = row(
        StructuredName.CONTENT_ITEM_TYPE, StructuredName.DISPLAY_NAME to display, StructuredName.GIVEN_NAME to given,
        StructuredName.FAMILY_NAME to family, *more,
    )

    private fun text(
        rows: List<DataRow>, contact: PhoneCopyContacts.Contact = contact(), groups: Map<Long, String> = emptyMap(),
        image: (DataRow) -> ByteArray? = { null },
    ): String = VCardRepair.write(PhoneCopyContacts.card(contact, rows, groups, image)).text!!

    /** What another program reads of the file. */
    private fun read(rows: List<DataRow>, contact: PhoneCopyContacts.Contact = contact(), groups: Map<Long, String> = emptyMap(), image: (DataRow) -> ByteArray? = { null }): VCard {
        val text = text(rows, contact, groups, image)
        val cards = Ezvcard.parse(text).all()
        assertEquals(1, cards.size)
        return cards.single()
    }

    /** A property under its own name, whatever vCard version knows it. */
    private fun VCard.raw(name: String): String? = when (val property = properties.single { p -> p is RawProperty && p.propertyName == name || p.javaClass.simpleName.equals(name, true) }) {
        is RawProperty -> property.value
        is Anniversary -> property.date?.toString() ?: property.text
        is Related -> property.text ?: property.uri
        else -> property.toString()
    }

    @Test
    fun `every kind of row goes into the card and comes back`() {
        val card = read(
            listOf(
                name(
                    "Dr. Ada Sample Jr.", "Ada", "Sample", StructuredName.PREFIX to "Dr.", StructuredName.MIDDLE_NAME to "B.",
                    StructuredName.SUFFIX to "Jr.", StructuredName.PHONETIC_GIVEN_NAME to "Eyda",
                ),
                row(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to "+1 555 0100", Phone.TYPE to Phone.TYPE_MOBILE),
                row(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to "555-0101", Phone.TYPE to Phone.TYPE_CUSTOM, Phone.LABEL to "Best \"friend\""),
                row(Email.CONTENT_ITEM_TYPE, Email.ADDRESS to "ada@example.test", Email.TYPE to Email.TYPE_WORK),
                row(
                    StructuredPostal.CONTENT_ITEM_TYPE, StructuredPostal.STREET to "1 Sample Street", StructuredPostal.CITY to "Sampleton",
                    StructuredPostal.POSTCODE to "12345", StructuredPostal.REGION to "SA", StructuredPostal.COUNTRY to "Sampleland",
                    StructuredPostal.POBOX to "PO 9", StructuredPostal.TYPE to StructuredPostal.TYPE_HOME,
                ),
                row(
                    Organization.CONTENT_ITEM_TYPE, Organization.COMPANY to "Sample Ltd", Organization.DEPARTMENT to "Research",
                    Organization.TITLE to "Engineer", Organization.JOB_DESCRIPTION to "Builds samples",
                ),
                row(Note.CONTENT_ITEM_TYPE, Note.NOTE to "Likes tea;\nand, coffee"),
                row(Event.CONTENT_ITEM_TYPE, Event.START_DATE to "1990-02-15", Event.TYPE to Event.TYPE_BIRTHDAY),
                row(Event.CONTENT_ITEM_TYPE, Event.START_DATE to "2015-06-01", Event.TYPE to Event.TYPE_ANNIVERSARY),
                row(Event.CONTENT_ITEM_TYPE, Event.START_DATE to "2020-03-04", Event.TYPE to Event.TYPE_CUSTOM, Event.LABEL to "First day"),
                row(Relation.CONTENT_ITEM_TYPE, Relation.NAME to "Bo Sample", Relation.TYPE to Relation.TYPE_SPOUSE),
                row(Website.CONTENT_ITEM_TYPE, Website.URL to "https://example.test/ada"),
                row(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "Addy"),
                row(PhoneFields.SIP_ROW, Data.DATA1 to "ada@sip.example.test"),
            )
        )
        assertEquals("Dr. Ada Sample Jr.", card.formattedName.value)
        assertEquals("Ada", card.structuredName.given)
        assertEquals("Sample", card.structuredName.family)
        assertEquals(listOf("Dr."), card.structuredName.prefixes)
        assertEquals(listOf("B."), card.structuredName.additionalNames)
        assertEquals("Eyda", card.getExtendedProperty("X-PHONETIC-FIRST-NAME").value)
        assertEquals(listOf("+1 555 0100", "555-0101"), card.telephoneNumbers.map { it.text })
        assertEquals(listOf(listOf("cell"), listOf("Best \"friend\"")), card.telephoneNumbers.map { it.parameters.types.toList() })
        assertEquals("ada@example.test", card.emails.single().value)
        assertEquals(listOf("work"), card.emails.single().parameters.types.toList())
        val address = card.addresses.single()
        assertEquals(
            listOf("PO 9", "1 Sample Street", "Sampleton", "SA", "12345", "Sampleland"),
            listOf(address.poBox, address.streetAddress, address.locality, address.region, address.postalCode, address.country)
        )
        assertEquals(listOf("Sample Ltd", "Research"), card.organization.values)
        assertEquals("Engineer", card.titles.single().value)
        assertEquals("Builds samples", card.roles.single().value)
        assertEquals("Likes tea;\nand, coffee", card.notes.single().value)
        assertEquals(LocalDate.of(1990, 2, 15), card.birthday.date)
        assertEquals("2015-06-01", card.raw("ANNIVERSARY"))
        val date = card.getExtendedProperty(PhoneFields.DATE_PROPERTY)
        assertEquals("2020-03-04", date.value)
        assertEquals("First day", date.getParameter(PhoneFields.DATE_LABEL))
        assertEquals("Bo Sample", card.raw("RELATED"))
        assertEquals("https://example.test/ada", card.urls.single().value)
        assertEquals(listOf("Addy"), card.nickname.values)
        assertEquals("ada@sip.example.test", card.getExtendedProperty(PhoneFields.SIP_PROPERTY).value)
    }

    @Test
    fun `long text, umlauts and emoji survive the folding, and a file of several cards reads as several`() {
        val note = "Grüße aus Köln 🎉 ".repeat(40) + "Ende"
        val file = text(listOf(name("Zoë Beispiel 🐈"), row(Note.CONTENT_ITEM_TYPE, Note.NOTE to note))) +
            text(listOf(name("Second Sample")))
        // No line longer than a reader has to take, and the bytes are UTF-8 as they stand.
        assertTrue(file.split("\r\n").all { it.length <= 76 })
        val cards = Ezvcard.parse(String(file.toByteArray(), Charsets.UTF_8)).all()
        assertEquals(listOf("Zoë Beispiel 🐈", "Second Sample"), cards.map { it.formattedName.value })
        assertEquals(note, cards[0].notes.single().value)
        // Not 4.0, which Android's own contacts app is known to refuse (REG-T08b).
        assertEquals(2, Regex("VERSION:3\\.0\r\n").findAll(file).count())
    }

    @Test
    fun `the photo goes in at its full size, as the kind of image it is, Samsung's portrait marked beside it`() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()) + ByteArray(40_000) { it.toByte() }
        val png = byteArrayOf(0x89.toByte()) + "PNG\r\n".toByteArray() + ByteArray(300) { 7 }
        val photo = row(Photo.CONTENT_ITEM_TYPE, Photo.PHOTO_FILE_ID to 42)
        val portrait = row(ContactsMapper.SAMSUNG_PROFILE_CARD_MIMETYPE, Data.DATA2 to 43)
        assertEquals(42L, PhoneCopyContacts.imageFile(photo))
        assertEquals(43L, PhoneCopyContacts.imageFile(portrait))
        assertNull("a photo as small as its thumbnail has no file", PhoneCopyContacts.imageFile(row(Photo.CONTENT_ITEM_TYPE)))
        val card = read(listOf(name("Ada Sample"), portrait, photo), image = { if (it === photo) jpeg else png })
        assertEquals(2, card.photos.size)
        // Proton web shows the first photo of a contact. A download writes the photo's row anew, after the portrait's.
        assertFalse("the contact photo first", ContactsMapper.isPortraitPhoto(card.photos.first()))
        val (avatar, other) = card.photos.partition { !ContactsMapper.isPortraitPhoto(it) }
        assertArrayEquals(jpeg, avatar.single().data)
        assertEquals(ImageType.JPEG, avatar.single().contentType)
        assertArrayEquals(png, other.single().data)
        assertEquals(ImageType.PNG, other.single().contentType)
        // One that cannot be read costs the contact nothing else.
        assertTrue(read(listOf(name("Ada Sample"), photo)).photos.isEmpty())
        val webp = "RIFF1234WEBPVP8 ".toByteArray()
        assertTrue(text(listOf(name("Ada Sample"), photo), image = { webp }).contains("PHOTO;ENCODING=b;TYPE=webp:"))
    }

    @Test
    fun `the groups are categories by the name the phone shows, without the phone's own ones`() {
        fun group(vararg values: Pair<String, Any?>) = PhoneCopyContacts.groupName(columns(PhoneCopyContacts.GROUP_COLUMNS, *values))
        assertEquals("Climbing, friends", group(Groups._ID to 3, Groups.TITLE to "Climbing, friends", Groups.DELETED to 0, Groups.SYSTEM_ID to null))
        assertNull(group(Groups.TITLE to "Gone", Groups.DELETED to 1))
        assertNull(group(Groups.TITLE to "My contacts", Groups.SYSTEM_ID to "Contacts"))
        assertNull(group(Groups.TITLE to "Everyone", Groups.AUTO_ADD to 1))
        assertNull(group(Groups.TITLE to "Starred", Groups.FAVORITES to 1))
        assertNull(group(Groups.TITLE to " "))
        val rows = listOf(name("Ada Sample")) + listOf(3, 4, 5, 3).map { row(GroupMembership.CONTENT_ITEM_TYPE, GroupMembership.GROUP_ROW_ID to it) }
        val card = read(rows, groups = mapOf(3L to "Climbing, friends", 4L to "Work"))
        assertEquals(listOf("Climbing, friends", "Work"), card.categories.values)
        assertNull(read(listOf(name("Ada Sample"))).categories)
    }

    @Test
    fun `a contact without a name is called what the phone calls it`() {
        val number = row(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to "555-0102", Phone.TYPE to Phone.TYPE_HOME)
        assertEquals("Sample Ltd", read(listOf(number), contact(RawContacts.DISPLAY_NAME_PRIMARY to "Sample Ltd")).formattedName.value)
        assertEquals("555-0102", read(listOf(number)).formattedName.value)
        assertEquals("ada@example.test", read(listOf(number, row(Email.CONTENT_ITEM_TYPE, Email.ADDRESS to "ada@example.test"))).formattedName.value)
        // A row for a name that holds none is no name either.
        assertEquals("Shown", read(listOf(name(" ")), contact(RawContacts.DISPLAY_NAME_PRIMARY to "Shown")).formattedName.value)
        assertEquals("Unknown", read(emptyList()).formattedName.value)
    }

    @Test
    fun `the label left in an Other date's row counts only in rows an older version wrote`() {
        val other = row(Event.CONTENT_ITEM_TYPE, Event.START_DATE to "2020-03-04", Event.TYPE to Event.TYPE_OTHER, Event.LABEL to "First day")
        fun label(vararg marks: Pair<String, Any?>) = read(listOf(other), contact(*marks)).getExtendedProperty("X-ABDATE").getParameter("X-ABLABEL")
        assertEquals("a download up to 2.2.9 wrote every labelled date so", "First day", label())
        // A contacts app leaves the old label there when the user makes a date an "Other" one (R8E-DATE-LABEL-OTHER).
        assertNull(label(RawContacts.SYNC2 to ContactsMapper.ROWS_VERSION))
        assertTrue(RawContacts.SYNC2 in PhoneCopyContacts.COLUMNS)
    }

    @Test
    fun `a nickname the sync only borrowed for the display name is none, and one the user typed stays`() {
        val proton = Ezvcard.parse("BEGIN:VCARD\r\nVERSION:4.0\r\nFN:ada@example.test\r\nEND:VCARD\r\n").first()
        val record = ShownFields.ofDownload(proton, PhoneFields.borrowedNickname(proton, ContactNameMode.NICKNAME), false, false).text()
        val nickname = row(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "ada@example.test")
        val borrowed = read(listOf(nickname), contact(RawContacts.SYNC3 to record, RawContacts.DISPLAY_NAME_PRIMARY to "ada@example.test"))
        assertEquals("ada@example.test", borrowed.formattedName.value)
        assertNull(borrowed.nickname)
        val typed = row(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "Addy")
        assertEquals(listOf("Addy"), read(listOf(typed), contact(RawContacts.SYNC3 to record)).nickname.values)
        assertEquals(listOf("ada@example.test"), read(listOf(nickname)).nickname.values)
    }

    @Test
    fun `what an upload leaves out for Proton's sake is in the copy`() {
        val card = read(
            listOf(
                name("Ada Sample"),
                row(Email.CONTENT_ITEM_TYPE, Email.ADDRESS to "ada at example", Email.TYPE to Email.TYPE_HOME),
                row(Im.CONTENT_ITEM_TYPE, Im.DATA to "ada@chat.example.test", Im.PROTOCOL to Im.PROTOCOL_JABBER),
                row(Im.CONTENT_ITEM_TYPE, Im.DATA to "ada sample", Im.PROTOCOL to Im.PROTOCOL_CUSTOM, Im.CUSTOM_PROTOCOL to "Chat 2"),
                row(Im.CONTENT_ITEM_TYPE, Im.DATA to " "),
            )
        )
        // Not as an EMAIL: Proton refuses a contact with an address that is none.
        assertTrue(card.emails.isEmpty())
        assertEquals("ada at example", card.getExtendedProperty("X-EMAIL").value)
        assertEquals(listOf("home"), card.getExtendedProperty("X-EMAIL").parameters.types.toList())
        assertEquals(listOf("xmpp:ada@chat.example.test", "chat:ada%20sample"), card.impps.map { it.uri.toString() })
    }

    @Test
    fun `a contact made on this phone keeps the UID it goes to Proton with, and no other has one`() {
        assertEquals("urn:uuid:1234", read(listOf(name("Ada Sample")), contact(RawContacts.SYNC1 to "urn:uuid:1234")).uid.value)
        assertNull(read(listOf(name("Ada Sample"))).uid)
    }

    @Test
    fun `characters no contacts app shows cost neither the field nor the contact`() {
        val bell = "\u0007"
        val card = read(
            listOf(
                name("Ada${bell} Sample"), row(Note.CONTENT_ITEM_TYPE, Note.NOTE to "a${bell}b\tc"),
                row(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to "555-0103", Phone.TYPE to Phone.TYPE_CUSTOM, Phone.LABEL to "Sch${bell}ool\nyard"),
            )
        )
        assertEquals("Ada Sample", card.formattedName.value)
        assertEquals("ab\tc", card.notes.single().value)
        assertEquals("555-0103", card.telephoneNumbers.single().text)
        assertEquals(listOf("School\nyard"), card.telephoneNumbers.single().parameters.types.toList())
    }

    @Test
    fun `however many addresses there are, all are there in the phone's order`() {
        val rows = listOf(name("Ada Sample")) + (1..120).map { row(Email.CONTENT_ITEM_TYPE, Email.ADDRESS to "ada$it@example.test") }
        assertEquals((1..120).map { "ada$it@example.test" }, read(rows).emails.map { it.value })
    }

    private fun date(type: Int, text: String, label: String? = null) =
        row(Event.CONTENT_ITEM_TYPE, Event.START_DATE to text, Event.TYPE to type, Event.LABEL to label)

    /** The lines of a contact with [rows], beyond those every contact has. */
    private fun lines(vararg rows: DataRow) = text(listOf(name("Ada Sample", "Ada")) + rows).split("\r\n")
        .filterNot { it.isEmpty() || it.substringBefore(':') in setOf("BEGIN", "VERSION", "PRODID", "N", "FN", "END") }

    @Test
    fun `what vCard 3 has no word for is there by its name in vCard 4`() {
        assertEquals(
            listOf(
                "RELATED;TYPE=parent,father;VALUE=text:Bo Sample", "RELATED;TYPE=Best pal;VALUE=text:Cy\\; Sample\\, Jr.\\nand Di",
                "ANNIVERSARY;VALUE=date:2015-06-01"
            ),
            lines(
                date(Event.TYPE_ANNIVERSARY, "2015-06-01"), row(Relation.CONTENT_ITEM_TYPE, Relation.NAME to "Bo Sample", Relation.TYPE to Relation.TYPE_FATHER),
                row(Relation.CONTENT_ITEM_TYPE, Relation.NAME to "Cy; Sample, Jr.\nand Di", Relation.TYPE to Relation.TYPE_CUSTOM, Relation.LABEL to "Best pal"),
            ).sortedByDescending { it.first() }
        )
        // A birthday without a year: Apple's way to write one, which this app reads back as the phone has it.
        for ((phone, day) in listOf("--06-01" to "06-01", "--0601" to "06-01", "--02-29" to "02-29")) {
            assertEquals(listOf("BDAY;X-APPLE-OMIT-YEAR=1604:1604-$day"), lines(date(Event.TYPE_BIRTHDAY, phone)))
            assertEquals("--$day", ContactsMapper.parseDateProperty(read(listOf(date(Event.TYPE_BIRTHDAY, phone))).birthday))
        }
        assertEquals(listOf("BDAY:1990-02-15"), lines(date(Event.TYPE_BIRTHDAY, "19900215")))
        assertEquals(listOf("BDAY:in spring"), lines(date(Event.TYPE_BIRTHDAY, "in spring")))
        assertEquals(listOf("ANNIVERSARY;VALUE=text:--06-01"), lines(date(Event.TYPE_ANNIVERSARY, "--06-01")))
        // A name of its parts is there also where the phone has none.
        assertTrue(text(emptyList(), contact(RawContacts.DISPLAY_NAME_PRIMARY to "555-0102")).contains("\r\nN:\r\n"))
    }

    /**
     * The way back over Proton: its web takes the file, and a download brings the contact to a phone. The stored card is what
     * web's own import made of these very lines (its import, surgery and encrypt code of 2026-12-21, run on them).
     */
    @Test
    fun `what Proton web makes of the file is on a phone as it was`() {
        val relation = "Bo Sample; \\ Jr.,\nand Di"
        val link = "https://example.test/?q=52.5,13.4;z=1"
        val note = "Likes tea;\nand, coffee \\o/"
        assertEquals(
            listOf(
                "TEL;TYPE=Best ^'friend^':555-0101", "X-ABDATE;X-ABLABEL=First day:2020-03-04", "ANNIVERSARY;VALUE=date:2015-06-01",
                "RELATED;TYPE=spouse;VALUE=text:Bo Sample\\; \\\\ Jr.\\,\\nand Di", "URL:$link", "ADR;TYPE=home:;;1 Sample Street\\, Flat 2;Sampleton",
                "NOTE:Likes tea;\\nand\\, coffee \\\\o/", "BDAY;X-APPLE-OMIT-YEAR=1604:1604-02-29",
            ),
            lines(
                row(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to "555-0101", Phone.TYPE to Phone.TYPE_CUSTOM, Phone.LABEL to "Best \"friend\""),
                date(Event.TYPE_BIRTHDAY, "--02-29"), date(Event.TYPE_ANNIVERSARY, "2015-06-01"), date(Event.TYPE_CUSTOM, "2020-03-04", "First day"),
                row(Relation.CONTENT_ITEM_TYPE, Relation.NAME to relation, Relation.TYPE to Relation.TYPE_SPOUSE),
                row(Website.CONTENT_ITEM_TYPE, Website.URL to link),
                row(
                    StructuredPostal.CONTENT_ITEM_TYPE, StructuredPostal.STREET to "1 Sample Street, Flat 2", StructuredPostal.CITY to "Sampleton",
                    StructuredPostal.TYPE to StructuredPostal.TYPE_HOME,
                ),
                row(Note.CONTENT_ITEM_TYPE, Note.NOTE to note),
            )
        )
        val stored = Ezvcard.parse(
            """
            BEGIN:VCARD
            VERSION:4.0
            N:;Ada;;;
            TEL;TYPE=Best ^'friend^';VALUE=phone-number;PREF=1:555-0101
            X-ABDATE;X-ABLABEL=First day:2020-03-04
            ANNIVERSARY;VALUE=date:20150601
            RELATED;TYPE=spouse;VALUE=text:Bo Sample; \\ Jr.\,\nand Di
            URL:https://example.test/?q=52.5\,13.4;z=1
            ADR;TYPE=home;PREF=1:;;1 Sample Street\, Flat 2;Sampleton;;;
            NOTE:Likes tea;\nand\, coffee \\o/
            BDAY;X-APPLE-OMIT-YEAR=1604;VALUE=date:16040229
            END:VCARD
            """.trimIndent()
        ).first()
        val number = PhoneFields.columnsOf(stored.telephoneNumbers.single())
        assertEquals(listOf("555-0101", "Best \"friend\""), listOf(number[Phone.NUMBER], number[Phone.LABEL]))
        assertEquals("--02-29", ContactsMapper.parseDateProperty(stored.birthday))
        assertEquals("2015-06-01", ContactsMapper.parseDateProperty(stored.anniversary))
        assertEquals("2020-03-04", stored.getExtendedProperty(PhoneFields.DATE_PROPERTY).value)
        val related = PhoneFields.columnsOf(stored.relations.single())
        assertEquals(listOf(relation, Relation.TYPE_SPOUSE), listOf(related[Relation.NAME], related[Relation.TYPE]))
        assertEquals(link, stored.urls.single().value)
        assertEquals("1 Sample Street, Flat 2", stored.addresses.single().streetAddress)
        assertEquals(note, stored.notes.single().value)
    }

    @Test
    fun `a card ez-vcard refuses is written repaired, and one it cannot write at all is said so`() {
        val card = PhoneCopyContacts.card(contact(), listOf(name("Ada Sample")), emptyMap()) { null }
        assertNull(VCardRepair.write(card).refusal)
        card.addExtendedProperty("x.y", "kept")
        val repaired = VCardRepair.write(card)
        assertEquals(1, repaired.repairs)
        assertTrue(repaired.refusal is IllegalArgumentException)
        assertTrue(repaired.text!!.contains("x-y:kept"))
        val hopeless = PhoneCopyContacts.card(contact(), listOf(name("Ada Sample")), emptyMap()) { null }
        hopeless.addTelephoneNumber("555-0104").parameters.put(null, "no name")
        val refused = VCardRepair.write(hopeless)
        assertNull(refused.text)
        assertTrue(refused.refusal is IllegalArgumentException)
    }
}
