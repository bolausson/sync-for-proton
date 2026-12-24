package me.proton.sync.contacts

import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import ezvcard.Ezvcard
import ezvcard.VCard
import ezvcard.VCardVersion
import ezvcard.property.Address
import ezvcard.property.Telephone
import me.proton.sync.contacts.FakePhone.Companion.addNote
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Proton's own form of the emails, phone numbers and postal addresses a phone edit did not touch (2.2.10, found on a
 * device: a Proton contact whose address had no TYPE, `item1.EMAIL;PREF=1:...`, got TYPE=other on Proton after a phone
 * edit that only added a note). The download makes a typeless field "Other" on the phone, and an upload wrote "Other"
 * back as TYPE=other; now it keeps Proton's TYPE while the phone's type is still the one the download made of it, and an
 * address keeps the parts the phone has no column for. Made-up values only.
 */
class ProtonFieldFormsTest {

    private fun card(vararg lines: String): VCard =
        Ezvcard.parse((listOf("BEGIN:VCARD", "VERSION:4.0", "FN:Sample Person") + lines + "END:VCARD").joinToString("\r\n")).first()

    private fun values(types: List<ezvcard.parameter.VCardParameter>) = types.map { it.value.lowercase() }

    /** The upload step for rows a download of this version wrote; those an older one wrote are LegacyPhoneCopiesTest's. */
    private fun keep(upload: VCard, proton: VCard): Int = ProtonFieldForms.keep(upload, proton, current = true)

    /** For rows a download up to 2.2.9 may have written: they hold no post office box. */
    private fun keepOld(upload: VCard, proton: VCard): Int = ProtonFieldForms.keep(upload, proton, current = false)

    /** The upload's email of [address] for a phone row of [type], as buildVCardFromAndroid makes it. */
    private fun phoneEmail(address: String, type: Int, label: String? = null) =
        ezvcard.property.Email(address).apply { parameters.types.addAll(ContactFieldTypes.emailTypes(type, label)) }

    private fun phoneTel(number: String, type: Int, label: String? = null) =
        Telephone(number).apply { parameters.types.addAll(ContactFieldTypes.phoneTypes(type, label)) }

    private fun phoneAddress(street: String?, city: String?, type: Int, postcode: String? = null, country: String? = null) =
        Address().apply {
            streetAddress = street
            locality = city
            postalCode = postcode
            this.country = country
            parameters.types.addAll(ContactFieldTypes.postalTypes(type, null))
        }

    @Test
    fun `a typeless address the phone left alone goes back up typeless, not as TYPE=other`() {
        val proton = card("item1.EMAIL;PREF=1:fixture-pin-legacy@example.com", "item1.X-PM-ENCRYPT:true")
        // The download: no TYPE is "Other" on the phone.
        assertEquals(Email.TYPE_OTHER, ContactFieldTypes.email(proton.emails.single().parameters.types).type)
        val upload = VCard().apply { addEmail(phoneEmail("fixture-pin-legacy@example.com", Email.TYPE_OTHER)) }
        assertEquals(listOf("other"), values(upload.emails.single().types))
        assertEquals(1, keep(upload, proton))
        assertEquals(emptyList<String>(), values(upload.emails.single().types))
        upload.emails.single().pref = 1
        upload.emails.single().group = "item1"
        val written = Ezvcard.write(upload).version(VCardVersion.V4_0).prodId(false).go()
        assertTrue(written, written.lines().contains("item1.EMAIL;PREF=1:fixture-pin-legacy@example.com"))
    }

    @Test
    fun `a type changed on the phone goes up as the phone has it`() {
        val proton = card("item1.EMAIL:one@example.com", "item2.EMAIL;TYPE=home:two@example.com")
        val upload = VCard().apply {
            addEmail(phoneEmail("one@example.com", Email.TYPE_HOME))
            addEmail(phoneEmail("two@example.com", Email.TYPE_OTHER))
        }
        assertEquals(0, keep(upload, proton))
        assertEquals(listOf(listOf("home"), listOf("other")), upload.emails.map { values(it.types) })
        // A label the user typed is the user's, even on an address Proton has without a TYPE.
        val custom = VCard().apply { addEmail(phoneEmail("one@example.com", Email.TYPE_CUSTOM, "School")) }
        assertEquals(0, keep(custom, proton))
        assertEquals(listOf("school"), values(custom.emails.single().types))
        // So is an address the phone changed: it is no field Proton has.
        val changed = VCard().apply { addEmail(phoneEmail("three@example.com", Email.TYPE_OTHER)) }
        assertEquals(0, keep(changed, proton))
        assertEquals(listOf("other"), values(changed.emails.single().types))
    }

    @Test
    fun `an address is matched without case, and a type no phone type holds stays Proton's`() {
        val proton = card("item1.EMAIL;TYPE=internet,home:Alice@Example.com", "item2.EMAIL;TYPE=x-school:pupil@example.com")
        val upload = VCard().apply {
            addEmail(phoneEmail("alice@example.com", Email.TYPE_HOME))
            addEmail(phoneEmail("pupil@example.com", Email.TYPE_OTHER))
        }
        assertEquals(2, keep(upload, proton))
        assertEquals(listOf(listOf("internet", "home"), listOf("x-school")), upload.emails.map { values(it.types) })
        // The values stay the phone's.
        assertEquals(listOf("alice@example.com", "pupil@example.com"), upload.emails.map { it.value })
    }

    @Test
    fun `phone numbers keep Proton's form the same way, a lone fax no longer becoming a work fax`() {
        val proton = card(
            "TEL;PREF=1:+12025550100", "TEL;TYPE=fax:+12025550101", "TEL;TYPE=cell,voice:+12025550102",
            "TEL;TYPE=voice:+12025550103", "TEL;VALUE=uri:tel:+1-202-555-0104"
        )
        val download = proton.telephoneNumbers.map { ContactFieldTypes.phone(it.parameters.types).type }
        assertEquals(listOf(Phone.TYPE_OTHER, Phone.TYPE_FAX_WORK, Phone.TYPE_MOBILE, Phone.TYPE_OTHER, Phone.TYPE_OTHER), download)
        val upload = VCard().apply {
            proton.telephoneNumbers.forEachIndexed { i, tel -> addTelephoneNumber(phoneTel(ContactsMapper.phoneNumberOf(tel)!!, download[i])) }
        }
        assertEquals(listOf(listOf("other"), listOf("work", "fax"), listOf("cell"), listOf("other"), listOf("other")), upload.telephoneNumbers.map { values(it.types) })
        assertEquals(5, keep(upload, proton))
        assertEquals(
            listOf(emptyList(), listOf("fax"), listOf("cell", "voice"), listOf("voice"), emptyList<String>()),
            upload.telephoneNumbers.map { values(it.types) }
        )
        // Written as text still, as web writes a number.
        assertEquals("+1-202-555-0104", upload.telephoneNumbers.last().text)
        // A number a contacts app formatted anew when it saved the contact is the same number.
        val formatted = VCard().apply { addTelephoneNumber(phoneTel("+1 202-555-0100", Phone.TYPE_OTHER)) }
        assertEquals(1, keep(formatted, proton))
        assertEquals(emptyList<String>(), values(formatted.telephoneNumbers.single().types))
        assertEquals("+1 202-555-0100", formatted.telephoneNumbers.single().text)
        // A changed number, or a changed type, goes up as the phone has it.
        val edited = VCard().apply {
            addTelephoneNumber(phoneTel("+12025550199", Phone.TYPE_OTHER))
            addTelephoneNumber(phoneTel("+12025550101", Phone.TYPE_FAX_HOME))
        }
        assertEquals(0, keep(edited, proton))
        assertEquals(listOf(listOf("other"), listOf("home", "fax")), edited.telephoneNumbers.map { values(it.types) })
    }

    @Test
    fun `a postal address keeps its TYPE and the parts the phone has no column for while the phone left it`() {
        val proton = card(
            "ADR:;;Main Street 1;Sampletown;;12345;Sampleland",
            "ADR;TYPE=home:PO Box 7;Building B;Side Street 2,Second line;Othertown;Region;54321;Sampleland",
        )
        val upload = VCard().apply {
            addAddress(phoneAddress("Main Street 1", "Sampletown", StructuredPostal.TYPE_OTHER, "12345", "Sampleland"))
            addAddress(phoneAddress("Side Street 2", "Othertown", StructuredPostal.TYPE_HOME, "54321", "Sampleland").apply { region = "Region" })
        }
        assertEquals(2, keepOld(upload, proton))
        val (plain, full) = upload.addresses
        assertEquals(emptyList<String>(), values(plain.types))
        assertEquals(listOf("home"), values(full.types))
        assertEquals(listOf("PO Box 7"), full.poBoxes)
        assertEquals(listOf("Building B"), full.extendedAddresses)
        assertEquals(listOf("Side Street 2", "Second line"), full.streetAddresses)
        // The type changed on the phone: the phone's type, Proton's parts all the same.
        val retyped = VCard().apply {
            addAddress(phoneAddress("Side Street 2", "Othertown", StructuredPostal.TYPE_WORK, "54321", "Sampleland").apply { region = "Region" })
        }
        assertEquals(1, keepOld(retyped, proton))
        assertEquals(listOf("work"), values(retyped.addresses.single().types))
        assertEquals(listOf("PO Box 7"), retyped.addresses.single().poBoxes)
        // A part changed on the phone: the phone's address as it is, nothing of Proton's.
        val moved = VCard().apply {
            addAddress(phoneAddress("Side Street 3", "Othertown", StructuredPostal.TYPE_HOME, "54321", "Sampleland").apply { region = "Region" })
        }
        assertEquals(0, keepOld(moved, proton))
        assertEquals(emptyList<String>(), moved.addresses.single().poBoxes)
        assertEquals(listOf("Side Street 3"), moved.addresses.single().streetAddresses)
    }

    @Test
    fun `two addresses alike in every part the phone holds each keep their own parts and type (R7C-FIELDFORMS-MATCH)`() {
        // The review's case: a home and a work address in one street, told apart by the extended address only.
        val proton = card(
            "ADR;TYPE=home:;Apt 4;Main Street 1;Sampletown;;12345;Sampleland",
            "ADR;TYPE=work:;Suite 200;Main Street 1;Sampletown;;12345;Sampleland",
        )
        for (order in listOf(listOf(StructuredPostal.TYPE_HOME, StructuredPostal.TYPE_WORK), listOf(StructuredPostal.TYPE_WORK, StructuredPostal.TYPE_HOME))) {
            val upload = VCard().apply {
                order.forEach { addAddress(phoneAddress("Main Street 1", "Sampletown", it, "12345", "Sampleland")) }
            }
            assertEquals(2, keepOld(upload, proton))
            val byType = upload.addresses.associate { values(it.types).single() to it.extendedAddresses }
            assertEquals(mapOf("home" to listOf("Apt 4"), "work" to listOf("Suite 200")), byType)
        }
        // One of the two changed its type on the phone: the other keeps its own, the changed one takes the one left over.
        val retyped = VCard().apply {
            addAddress(phoneAddress("Main Street 1", "Sampletown", StructuredPostal.TYPE_OTHER, "12345", "Sampleland"))
            addAddress(phoneAddress("Main Street 1", "Sampletown", StructuredPostal.TYPE_WORK, "12345", "Sampleland"))
        }
        assertEquals(2, keepOld(retyped, proton))
        assertEquals(listOf(listOf("other"), listOf("work")), retyped.addresses.map { values(it.types) })
        assertEquals(listOf(listOf("Apt 4"), listOf("Suite 200")), retyped.addresses.map { it.extendedAddresses })
        // One deleted on the phone and the other's type changed: which one is left cannot be told, so neither's parts go up.
        val oneLeft = VCard().apply { addAddress(phoneAddress("Main Street 1", "Sampletown", StructuredPostal.TYPE_OTHER, "12345", "Sampleland")) }
        assertEquals(0, keepOld(oneLeft, proton))
        assertEquals(emptyList<String>(), oneLeft.addresses.single().extendedAddresses)
        assertEquals(listOf("other"), values(oneLeft.addresses.single().types))
    }

    @Test
    fun `of two addresses alike in type and place, one deleted on the phone, the one left takes nothing it may not have had`() {
        val proton = card(
            "ADR;TYPE=home:;Apt 4;Main Street 1;Sampletown;;12345;Sampleland",
            "ADR;TYPE=home:;Apt 5;Main Street 1;Sampletown;;12345;Sampleland",
        )
        val one = VCard().apply { addAddress(phoneAddress("Main Street 1", "Sampletown", StructuredPostal.TYPE_HOME, "12345", "Sampleland")) }
        assertEquals(0, keepOld(one, proton))
        assertEquals(emptyList<String>(), one.addresses.single().extendedAddresses)
        // Both left: each keeps one of the two, as Proton has them.
        val both = VCard().apply {
            repeat(2) { addAddress(phoneAddress("Main Street 1", "Sampletown", StructuredPostal.TYPE_HOME, "12345", "Sampleland")) }
        }
        assertEquals(2, keepOld(both, proton))
        assertEquals(listOf(listOf("Apt 4"), listOf("Apt 5")), both.addresses.map { it.extendedAddresses })
        // Alike in every part too: any of them is the one left, and it keeps the parts they share.
        val alike = card("ADR;TYPE=home:PO Box 7;;Main Street 1;Sampletown;;12345;Sampleland", "ADR;TYPE=home:PO Box 7;;Main Street 1;Sampletown;;12345;Sampleland")
        val single = VCard().apply { addAddress(phoneAddress("Main Street 1", "Sampletown", StructuredPostal.TYPE_HOME, "12345", "Sampleland")) }
        assertEquals(1, keepOld(single, alike))
        assertEquals(listOf("PO Box 7"), single.addresses.single().poBoxes)
    }

    @Test
    fun `the same number or address twice gives each its own TYPE, one Proton field to one of the phone's`() {
        // The review's case: both are "Other" on the phone, and both went up as voice.
        val proton = card("TEL;TYPE=voice:+12025550100", "TEL;TYPE=text:+12025550100")
        val upload = VCard().apply { repeat(2) { addTelephoneNumber(phoneTel("+12025550100", Phone.TYPE_OTHER)) } }
        assertEquals(2, keep(upload, proton))
        assertEquals(listOf(listOf("voice"), listOf("text")), upload.telephoneNumbers.map { values(it.types) })
        // One deleted on the phone: which of the two is left cannot be told, so it goes up as the phone has it.
        val one = VCard().apply { addTelephoneNumber(phoneTel("+12025550100", Phone.TYPE_OTHER)) }
        assertEquals(0, keep(one, proton))
        assertEquals(listOf("other"), values(one.telephoneNumbers.single().types))
        // The same for an address of two types no phone type holds; of two without a TYPE, the one left keeps none.
        val emails = card("item1.EMAIL;TYPE=internet:one@example.com", "item2.EMAIL;TYPE=x-school:one@example.com")
        val both = VCard().apply { repeat(2) { addEmail(phoneEmail("one@example.com", Email.TYPE_OTHER)) } }
        assertEquals(2, keep(both, emails))
        assertEquals(listOf(listOf("internet"), listOf("x-school")), both.emails.map { values(it.types) })
        val typeless = card("item1.EMAIL:one@example.com", "item2.EMAIL:one@example.com")
        val left = VCard().apply { addEmail(phoneEmail("one@example.com", Email.TYPE_OTHER)) }
        assertEquals(1, keep(left, typeless))
        assertEquals(emptyList<String>(), values(left.emails.single().types))
        // A field of Proton's goes to one of the phone's only: a second copy added on the phone keeps its own type.
        val added = VCard().apply { repeat(2) { addTelephoneNumber(phoneTel("+12025550101", Phone.TYPE_OTHER)) } }
        assertEquals(1, keep(added, card("TEL:+12025550101")))
        assertEquals(listOf(emptyList(), listOf("other")), added.telephoneNumbers.map { values(it.types) })
    }

    @Test
    fun `an edit of one field leaves every other line of Proton's as it is, its parameters and its group with it`() {
        // Imported contacts hold more than web shows: a name in several parts, a label in a property of its own that a group
        // ties to its number (item3), a language, a written-out address. A phone edit of anything lost it all.
        val proton = ProtonCopy.of(
            "N;SORT-AS=\"Person,Sample\":Person;Sample;Q.,Public;Dr.,Prof.;Jr.,M.D.",
            "item3.TEL;TYPE=cell,voice;X-NOTE=main:+12025550100", "TEL;TYPE=Reception:+12025550101", "TEL:+12025550102",
            "item4.ADR;TYPE=home;LABEL=\"Main 1\\nTown\";LANGUAGE=en:PO Box 7;Apt 4;Main 1,Rear building;Town;Region;1234;Country",
            "URL;TYPE=work;PREF=1:https://example.test", "item5.URL:https://example.org", "NOTE;LANGUAGE=en:A note", "NOTE:Another",
            "BDAY:19900215", "ANNIVERSARY;CALSCALE=gregorian:20100601", "item6.X-ABDATE;TYPE=pref:2011-05-05",
            "X-ABDATE;X-ABLABEL=Graduation:2012-05-05", "X-SIP;TYPE=home:one@example.test", "X-SIP;VALUE=uri:sip:two@example.test",
            "X-PHONETIC-FIRST-NAME;LANGUAGE=en:Sam", "RELATED;TYPE=spouse:Sample Spouse", "TITLE;LANGUAGE=en:Engineer", "TITLE:Trustee",
            "ORG;SORT-AS=Acme:Acme Samples;R&D;Lab", "ROLE;PREF=1:Lead", "NICKNAME;TYPE=work:Nick,Nack",
        )
        // As the app writes the same card: its parameters in its order.
        val before = proton.lines().toMutableList()
        val phone = FakePhone().apply { download(proton); addNote() }
        val after = phone.upload(proton)
        assertEquals((before + "NOTE:Fixture edit").sorted(), after.lines().sorted())
        // The same from the rows 2.2.9 wrote, and once more.
        val old = FakePhone().apply { downloadBy229(proton); addNote() }
        assertEquals((before + "NOTE:Fixture edit").sorted(), old.upload(proton).lines().sorted())
        old.edit(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to "+12025550199") { it[Phone.NUMBER] == "+12025550102" }
        val next = old.upload(after).lines()
        assertEquals((before + "NOTE:Fixture edit" - "TEL:+12025550102" + "TEL;TYPE=other:+12025550199").sorted(), next.sorted())
    }

    @Test
    fun `an address moved in part keeps its group and takes no written-out form of the old one`() {
        val proton = card("item4.ADR;TYPE=home;LABEL=\"PO Box 7\\nMain 1\";LANGUAGE=en:PO Box 7;;Main 1;Town;;1234;Country")
        val upload = VCard().apply { addAddress(phoneAddress("Main 1", "Town", StructuredPostal.TYPE_WORK, "1234", "Country").apply { poBox = "PO Box 8" }) }
        assertEquals(1, keep(upload, proton))
        val address = upload.addresses.single()
        assertEquals("item4", address.group)
        assertEquals(mapOf("TYPE" to listOf("work"), "LANGUAGE" to listOf("en")), address.parameters.associate { (name, values) -> name to values.toList() })
        assertEquals("PO Box 8", address.poBox)
    }

    @Test
    fun `an email address no upload sends stays on Proton while the phone has it`() {
        val proton = ProtonCopy(
            "BEGIN:VCARD\r\nVERSION:4.0\r\nFN:Sample Person\r\nitem1.EMAIL;PREF=1:sample@example.test\r\nitem2.EMAIL;TYPE=work;PREF=2:admin@server\r\nEND:VCARD",
            "BEGIN:VCARD\r\nVERSION:4.0\r\nEND:VCARD"
        )
        val phone = FakePhone().apply { download(proton); addNote() }
        assertEquals(listOf("sample@example.test", "admin@server"), phone.column(Email.CONTENT_ITEM_TYPE, Email.ADDRESS))
        val after = phone.upload(proton)
        assertEquals(listOf("sample@example.test", "admin@server"), after.card.emails.map { it.value })
        assertEquals("item2.EMAIL;TYPE=work;PREF=2:admin@server", after.lines("EMAIL").last())
        // Deleted there, it goes; and one typed there is none Proton takes.
        phone.delete(Email.CONTENT_ITEM_TYPE) { it[Email.ADDRESS] == "admin@server" }
        phone.add(Email.CONTENT_ITEM_TYPE, Email.ADDRESS to "root@server")
        assertEquals(listOf("sample@example.test"), phone.upload(after).card.emails.map { it.value })
    }

    @Test
    fun `an edit replaces only what the upload writes itself, and KIND is not among it`() {
        // `KIND:org` of an imported company: the upload never wrote one, and any phone edit deleted it on Proton.
        val adapter = File("src/main/java/me/proton/sync/contacts/ContactsSyncAdapter.kt").readText()
        val managed = adapter.substringAfter("private suspend fun preserveServerOnlyProperties(").substringAfter("val managed = setOf(").substringBefore("var carried = 0")
            .let { Regex("ezvcard\\.property\\.(\\w+)::class\\.java").findAll(it).map { found -> found.groupValues[1] }.toSet() }
        assertTrue("$managed", "Telephone" in managed)
        val every = ProtonCopy.of(
            "N:Person;Sample;;;", "TEL:+12025550100", "ADR:;;Main Street 1;;;;", "URL:https://example.test", "NOTE:A note", "TITLE:Engineer", "ROLE:Lead", "ORG:Acme Samples",
            "NICKNAME:Sam", "BDAY:19900215", "ANNIVERSARY:20100601", "RELATED;TYPE=spouse:Sample Spouse", "PHOTO:data:image/jpeg;base64,/9gB", "X-SIP:one@example.test",
        )
        val phone = FakePhone().apply { download(every); add(Email.CONTENT_ITEM_TYPE, Email.ADDRESS to "sample@example.test") }
        val written = phone.card().properties.map { it.javaClass.simpleName }.toSet()
        // The groups, the identity and the pinned keys have steps of their own, and a writer names itself and its time.
        assertEquals(emptySet<String>(), managed - written - setOf("Categories", "Uid", "Key", "ProductId", "Revision"))
        assertEquals(listOf("KIND:org"), ProtonCopy.after(ProtonCopy.of("KIND:org").card).lines("KIND"))
    }

    @Test
    fun `nothing changes for fields already in Proton's form, and PREF stays the upload's`() {
        val proton = card("item1.EMAIL;TYPE=work:one@example.com", "TEL;TYPE=home:+12025550100")
        val upload = VCard().apply {
            addEmail(phoneEmail("one@example.com", Email.TYPE_WORK).apply { pref = 1; group = "item1" })
            addTelephoneNumber(phoneTel("+12025550100", Phone.TYPE_HOME).apply { pref = 1 })
        }
        assertEquals(0, keep(upload, proton))
        assertEquals(1, upload.emails.single().pref)
        assertEquals("item1", upload.emails.single().group)
        assertEquals(1, upload.telephoneNumbers.single().pref)
    }

    @Test
    fun `every TYPE Proton holds survives a round trip through the phone untouched`() {
        // The download makes each one a phone type, the upload a TYPE again, and the keep step gives Proton's back.
        val emailTypes = listOf("", "home", "work", "other", "cell", "internet", "x-custom", "home,internet")
        for (type in emailTypes) {
            val line = if (type.isEmpty()) "item1.EMAIL:one@example.com" else "item1.EMAIL;TYPE=$type:one@example.com"
            val proton = card(line)
            val upload = VCard().apply { addEmail(phoneEmail("one@example.com", ContactFieldTypes.email(proton.emails.single().parameters.types).type)) }
            keep(upload, proton)
            assertEquals(type, values(proton.emails.single().types), values(upload.emails.single().types))
        }
        val telTypes = listOf("", "home", "work", "other", "cell", "main", "fax", "pager", "home,fax", "work,fax", "voice", "text")
        for (type in telTypes) {
            val line = if (type.isEmpty()) "TEL:+12025550100" else "TEL;TYPE=$type:+12025550100"
            val proton = card(line)
            val upload = VCard().apply { addTelephoneNumber(phoneTel("+12025550100", ContactFieldTypes.phone(proton.telephoneNumbers.single().parameters.types).type)) }
            keep(upload, proton)
            assertEquals(type, values(proton.telephoneNumbers.single().types), values(upload.telephoneNumbers.single().types))
        }
        for (type in listOf("", "home", "work", "other", "postal")) {
            val line = if (type.isEmpty()) "ADR:;;Main Street 1;Sampletown;;;" else "ADR;TYPE=$type:;;Main Street 1;Sampletown;;;"
            val proton = card(line)
            val upload = VCard().apply { addAddress(phoneAddress("Main Street 1", "Sampletown", ContactFieldTypes.postal(proton.addresses.single().parameters.types).type)) }
            keep(upload, proton)
            assertEquals(type, values(proton.addresses.single().types), values(upload.addresses.single().types))
        }
    }

    @Test
    fun `the download, the upload and the rows made whole go through the one mapping, and the upload keeps Proton's forms`() {
        fun code(path: String) = File("src/main/java/me/proton/sync/contacts/$path").readText().replace("\r\n", "\n")
            .lines().filterNot { it.trim().startsWith("//") }.joinToString(" ").replace(Regex("\\s+"), " ")
        val mapper = code("ContactsMapper.kt")
        assertTrue(mapper, mapper.contains("for (row in PhoneFields.rowsOf(vCard, nameMode)) insert(row.mimeType, row.columns)"))
        assertFalse(mapper, mapper.contains("Email.TYPE_HOME") || mapper.contains("Phone.TYPE_FAX_HOME") || mapper.contains("vCard.emails"))
        val adapter = code("ContactsSyncAdapter.kt")
        val build = adapter.substringAfter("private fun buildVCardFromAndroid(").substringBefore(" private fun ")
        assertTrue(build, build.contains("val row = PhoneFields.Row { column -> cursor.getString(cursor.getColumnIndexOrThrow(column)) }"))
        assertTrue(build, build.contains("else -> PhoneFields.addTo(vCard, mimeType, row, phone.current)"))
        assertFalse(build, build.contains("vCard.addEmail(") || build.contains("types.add"))
        // Proton's current copy, read for the edit's upload, gives the forms back in ProtonFieldForms.keepAll, after the text a
        // download before 2.2.10 cut (R7C-LEGACY-CUT-VALUES), so that the steps after it see the phone's fields as Proton's.
        val keep = adapter.substringAfter("private fun keepProtonsForms(").substringBefore(" private fun ")
        assertTrue(keep, keep.contains("ProtonFieldForms.keepAll(vCard, serverCard, trimmedCard, phone, recordedServerFn, phone.names.nicknameLayout, ContactsMapper::isShowable, PhotoLikeness::samePicture)"))
        val preserve = adapter.substringAfter("private suspend fun preserveServerOnlyProperties(").substringBefore(" private fun ")
        assertTrue(preserve, preserve.contains("keepProtonsForms(vCard, serverCard, trimmedCard, recordedServerFn, protonContactId, phone)"))
        // A property of some other program's goes up whole, its parameters with it.
        assertTrue(preserve, preserve.contains("if (!ours && name.isNotEmpty()) { vCard.addProperty(property.copy()) continue }"))
        val all = code("ProtonFieldForms.kt").substringAfter("fun keepAll(").substringBefore(" fun keep(")
        val steps = listOf(
            "restoreTrimmed(vCard, serverCard, trimmed)",
            "ContactsSyncAdapter.applyDisplayNameOrder(vCard, serverCard.formattedNames, LegacyPhoneCopies.whole(recordedFn, serverCard, trimmed))",
            "keep(vCard, serverCard, phone.current)", "returnBorrowedNickname(", "ShownFields.Own(vCard)", "carryListed(", "ShownFields.ofUpload(",
            "carryNotDownloaded(vCard, serverCard, phone.current, phone.lookedOnly)", "carryOddEmails(vCard, serverCard, phone.rows.orEmpty())",
        ).map { all.indexOf(it) }
        assertTrue("$steps in $all", steps.none { it < 0 } && steps == steps.sorted())
    }
}
