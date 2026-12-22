package me.proton.sync.contacts

import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.Relation
import android.provider.ContactsContract.CommonDataKinds.Website
import ezvcard.Ezvcard
import ezvcard.VCard
import ezvcard.VCardVersion
import me.proton.sync.contacts.FakePhone.Companion.addNote
import me.proton.sync.contacts.FakePhone.Companion.job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the app writes reads in Proton web as it is meant (2.2.10, the review of rounds 8 and 10): web reads a contact with
 * ICAL.js 1.5, which knows no property with a group and unescapes less than vCard allows. An upload keeps Proton's groups and
 * every TYPE value since 2.2.10, so what ez-vcard makes of them put backslashes into numbers and links (WIRE-1), gave web
 * another number (WIRE-2) and another order (WIRE-3), of fields the phone edit never touched. [web] reads a line as ICAL.js
 * does; checked against ICAL.js itself when this was written. Made-up values only.
 */
class VCardTextTest {

    /** A property as web has it: its name with the group, its parameters and its value. */
    private data class Property(val name: String, val parameters: Map<String, List<String>>, val value: String)

    /** [line], unfolded, as ICAL.js 1.5 reads it with its vCard 4 design (parse.js _handleContentLine, _parseParameters). */
    private fun web(line: String): Property {
        fun unescaped(text: String, sign: Char, from: Int): Int {
            var i = text.indexOf(sign, from)
            while (i > 0 && text[i - 1] == '\\') i = text.indexOf(sign, i + 1)
            return i
        }
        val colon = line.indexOf(':')
        val start = line.indexOf(';').takeIf { it in 0 until colon }
        val name = line.substring(0, start ?: colon).lowercase()
        val parameters = linkedMapOf<String, List<String>>()
        var value = line.substring(colon + 1)
        if (start != null) {
            val rest = line.substring(start)
            var last = 0
            var valueAt = 0
            var length = 0
            var equals = unescaped(rest, '=', 1)
            while (equals != -1) {
                val key = rest.substring(last + 1, equals).lowercase()
                val text: String
                var next: Int
                if (rest[equals + 1] == '"') {
                    valueAt = equals + 2
                    val quote = unescaped(rest, '"', valueAt)
                    text = rest.substring(valueAt, quote)
                    next = unescaped(rest, ';', quote)
                } else {
                    valueAt = equals + 1
                    val semicolon = unescaped(rest, ';', valueAt)
                    val end = unescaped(rest, ':', valueAt)
                    next = if (semicolon == -1 || semicolon > end) -1 else semicolon
                    text = rest.substring(valueAt, if (next == -1) end else next)
                }
                val values = if (key == "type") text.split(',') else listOf(text)
                // Of several values ICAL.js takes their number for the length of the text, and looks for the ':' from there.
                length = if (values.size > 1) values.size else text.length
                parameters[key] = values
                if (next == -1) break
                last = next
                equals = unescaped(rest, '=', next)
            }
            value = rest.substring(rest.indexOf(':', valueAt + length) + 1)
        }
        // A property it does not know by its name, one with a group among them, is text only where VALUE says so.
        val known = name in setOf("fn", "note", "title", "role", "url", "tel", "email", "nickname", "categories", "related")
        if (known || parameters["value"]?.single()?.lowercase() == "text") {
            value = Regex("""\\\\|\\,|\\[Nn]""").replace(value) { if (it.value.lowercase() == "\\n") "\n" else it.value.drop(1) }
        }
        return Property(name, parameters - "value", value)
    }

    private fun ProtonCopy.inWeb(name: String): List<Property> = lines(name).map { web(it) }

    @Test
    fun `a value in a group reads in web after a phone edit as it did before (WIRE-1)`() {
        // As web's import writes them: with a group it takes a value as it stands, and writes it so.
        val proton = ProtonCopy.of(
            "ITEM3.TEL;PREF=1:+12025550100,,123#", "ITEM3.X-ABLABEL:Conference", "ITEM1.URL:https://example.test/maps/@52.1,13.4,15z",
            "ITEM4.NOTE:Ring twice, then wait; it is slow", "ITEM5.TITLE:Head of Samples, North", "ITEM6.ROLE:Sampler; Tester", "TEL:+12025550101\\,\\,5",
        )
        for (old in listOf(false, true)) {
            val phone = FakePhone().apply { if (old) downloadBy229(proton) else download(proton); addNote() }
            val after = phone.upload(proton)
            for (name in listOf("TEL", "URL", "TITLE", "ROLE")) assertEquals(name, proton.inWeb(name), after.inWeb(name))
            assertEquals(proton.inWeb("NOTE") + Property("note", emptyMap(), "Fixture edit"), after.inWeb("NOTE"))
            assertEquals("+12025550100,,123#", after.inWeb("TEL").first().value)
            // And on another phone.
            val other = FakePhone().apply { download(after) }
            assertEquals(listOf("+12025550100,,123#", "+12025550101,,5"), other.column(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER))
            assertEquals(listOf("https://example.test/maps/@52.1,13.4,15z"), other.column(Website.CONTENT_ITEM_TYPE, Website.URL))
            assertEquals(listOf("Ring twice, then wait; it is slow", "Fixture edit"), other.column(Note.CONTENT_ITEM_TYPE, Note.NOTE))
        }
    }

    @Test
    fun `what a user types on the phone reads in web and on another phone as it was typed`() {
        val text = "One, two; three\\four: \"five\"\nand six"
        val phone = FakePhone().apply {
            add(Note.CONTENT_ITEM_TYPE, Note.NOTE to text)
            add(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to "+12025550100,,12;3#")
            add(Email.CONTENT_ITEM_TYPE, Email.ADDRESS to "one@example.test, two@example.test")
            add(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "Sam, the Sampler; Sr")
            add(Website.CONTENT_ITEM_TYPE, Website.URL to "https://example.test/a;b,c")
            add(Relation.CONTENT_ITEM_TYPE, Relation.NAME to "Person, Sample; Jr", Relation.TYPE to Relation.TYPE_CUSTOM, Relation.LABEL to "Mentor")
            job(null, text)
        }
        val copy = phone.create()
        assertEquals(text, copy.inWeb("NOTE").single().value)
        assertEquals(text, copy.inWeb("TITLE").single().value)
        assertEquals("+12025550100,,12;3#", copy.inWeb("TEL").single().value)
        // Its group comes with the split into cards.
        assertEquals("item1.email" to "one@example.test, two@example.test", copy.inWeb("EMAIL").single().let { it.name to it.value })
        assertEquals("NICKNAME:Sam\\, the Sampler; Sr", copy.lines("NICKNAME").single())
        assertEquals("https://example.test/a;b,c", copy.inWeb("URL").single().value)
        assertEquals("Person, Sample; Jr", copy.inWeb("RELATED").single().value)
        val other = FakePhone().apply { download(copy) }
        for ((mimeType, column) in listOf(
            Note.CONTENT_ITEM_TYPE to Note.NOTE, Phone.CONTENT_ITEM_TYPE to Phone.NUMBER, Email.CONTENT_ITEM_TYPE to Email.ADDRESS,
            Nickname.CONTENT_ITEM_TYPE to Nickname.NAME, Website.CONTENT_ITEM_TYPE to Website.URL, Relation.CONTENT_ITEM_TYPE to Relation.NAME,
        )) assertEquals(mimeType, phone.column(mimeType, column), other.column(mimeType, column))
        // The display name and the groups, of which the phone's name row and memberships are not read here.
        val card = VCard(VCardVersion.V4_0).apply { setFormattedName("Sample; Person, Jr"); setCategories("Friends, old", "Work; new") }
        val lines = VCardText.of(card).lines()
        assertTrue("$lines", "FN:Sample; Person\\, Jr" in lines && "CATEGORIES:Friends\\, old,Work; new" in lines)
        assertEquals(listOf("Friends, old", "Work; new"), Ezvcard.parse(lines.joinToString("\r\n")).first().categories.values)
    }

    @Test
    fun `a relation as web writes it, without VALUE, reads in web after a phone edit as it did before`() {
        val proton = ProtonCopy.of(
            "RELATED;TYPE=spouse:CORP\\\\nina", "RELATED;TYPE=friend:Person\\, Sample; Jr", "ITEM2.RELATED;TYPE=parent:Person, Sample",
            "RELATED;VALUE=uri:https://example.test/@52.1\\,13.4", "RELATED;VALUE=text:Smith\\, Ann",
        )
        val names = listOf("CORP\\nina", "Person, Sample; Jr", "Person, Sample", "https://example.test/@52.1,13.4", "Smith, Ann")
        assertEquals(names.toSet(), proton.inWeb("RELATED").map { it.value }.toSet())
        for (old in listOf(false, true)) {
            val phone = FakePhone().apply { if (old) downloadBy229(proton) else download(proton); addNote() }
            val after = phone.upload(proton)
            assertEquals(proton.inWeb("RELATED").map { it.value }.toSet(), after.inWeb("RELATED").map { it.value }.toSet())
            assertEquals(names.toSet(), FakePhone().apply { download(after) }.column(Relation.CONTENT_ITEM_TYPE, Relation.NAME).toSet())
        }
    }

    @Test
    fun `several types one of which holds a colon or a semicolon leave the value whole in web (WIRE-2)`() {
        // As web stores what a vCard 3 file holds as TYPE=WORK;TYPE="Direct: desk".
        val proton = ProtonCopy.of(
            "TEL;TYPE=\"WORK,Direct: desk\";X-NOTE=main;PREF=1:+12025550100", "TEL;TYPE=\"HOME,a;b\";PREF=2:+12025550101", "TEL;TYPE=\"Direct: desk\";PREF=3:+12025550102",
            "ADR;TYPE=\"WORK,Site: 2\";PREF=1:;;Main Street 1;Sampletown;;;",
        )
        val numbers = listOf(
            Property("tel", mapOf("type" to listOf("WORK", "Direct: desk"), "x-note" to listOf("main"), "pref" to listOf("1")), "+12025550100"),
            Property("tel", mapOf("type" to listOf("HOME", "a;b"), "pref" to listOf("2")), "+12025550101"),
            Property("tel", mapOf("type" to listOf("Direct: desk"), "pref" to listOf("3")), "+12025550102"),
        )
        assertEquals(numbers, proton.inWeb("TEL"))
        // Whichever way round the parameters are on the card: the name repair and a backup write what they read.
        for (card in listOf(proton.card, Ezvcard.parse(proton.encrypted.replace(Regex("(TYPE=\"[^\"]*\");(.*?)(PREF=\\d)"), "$3;$2$1")).first())) {
            assertEquals(numbers, ProtonCopy.after(card).inWeb("TEL").map { p -> p.copy(parameters = p.parameters.toSortedMap(compareBy { listOf("type", "x-note", "pref").indexOf(it) })) })
            // The card in memory keeps its list, which the rest of an upload goes by.
            assertEquals(listOf("WORK", "Direct: desk"), card.telephoneNumbers.first().parameters.types.toList())
        }
        val after = ProtonCopy.after(proton.card)
        assertEquals("ADR;TYPE=\"WORK,Site: 2\";PREF=1:;;Main Street 1;Sampletown;;;", after.lines("ADR").single())
        assertEquals(listOf("WORK", "Direct: desk"), after.card.telephoneNumbers.first().parameters.types.toList())
        // Through the phone, whose upload keeps Proton's types and numbers them anew.
        val phone = FakePhone().apply { download(proton); addNote() }
        assertEquals(listOf("+12025550100", "+12025550101", "+12025550102"), phone.upload(proton).inWeb("TEL").map { it.value })
    }

    @Test
    fun `an import's pref among the types changes no order (WIRE-3)`() {
        val proton = ProtonCopy.of(
            "TEL;PREF=1:+12025550100", "TEL;TYPE=home;PREF=2:+12025550101", "TEL;TYPE=\"CELL,pref\";PREF=3:+12025550102",
            "ADR;PREF=1:;;Main Street 1;;;;", "ADR;TYPE=\"dom,HOME,pref\";PREF=2:;;Main Street 2;;;;",
        )
        val upload = VCard().apply {
            // The upload's own numbers, by the phone's order.
            proton.card.telephoneNumbers.forEachIndexed { i, tel ->
                addTelephoneNumber(ezvcard.property.Telephone(tel.text).apply { parameters.types.addAll(ContactFieldTypes.phoneTypes(ContactFieldTypes.phone(tel.parameters.types).type, null)); pref = i + 1 })
            }
        }
        ProtonFieldForms.keep(upload, proton.card, current = true)
        assertEquals(proton.card.telephoneNumbers.map { it.parameters.types.toList() }, upload.telephoneNumbers.map { it.parameters.types.toList() })
        val written = ProtonCopy.after(upload).inWeb("TEL")
        assertEquals(listOf("1", "2", "3"), written.map { it.parameters.getValue("pref").single() })
        assertEquals(listOf("CELL"), written.last().parameters["type"])
        // A backup and the name repair write Proton's card itself.
        assertEquals(listOf("1", "2"), ProtonCopy.after(proton.card).inWeb("ADR").map { it.parameters.getValue("pref").single() })
        assertEquals(listOf("dom", "HOME"), ProtonCopy.after(proton.card).inWeb("ADR").last().parameters["type"])
        // Without a PREF the word is the preference, which vCard 4 writes as PREF=1.
        assertEquals("TEL;TYPE=home;PREF=1:+12025550103", ProtonCopy.after(ProtonCopy.of("TEL;TYPE=\"home,pref\":+12025550103").card).lines("TEL").single())
    }

    @Test
    fun `a card and many are written alike, and one that needs nothing is not copied`() {
        val cards = listOf(ProtonCopy.of("ITEM3.TEL:+12025550100,,1"), ProtonCopy.of("TEL;TYPE=\"WORK,Direct: desk\";PREF=1:+12025550101")).map { it.card }
        assertEquals(cards.joinToString("") { VCardText.of(it) }, VCardText.of(cards))
        // Its photo, which can be large, with it.
        val card = ProtonCopy.of("PHOTO:data:image/jpeg;base64,/9gB", "TEL;TYPE=\"WORK,Direct: desk\";PREF=1:+12025550101").card
        val photo = card.photos.single()
        VCardText.of(card)
        assertSame(photo, card.photos.single())
        assertEquals(photo.data.toList(), Ezvcard.parse(VCardText.of(card)).first().photos.single().data.toList())
    }

    @Test
    fun `the gender goes back as Proton web wrote it (B-125)`() {
        // Web's field is free text. ez-vcard reads it in capitals, and every phone edit sent "FEMALE" back for "Female".
        for (gender in listOf("Female", "nonbinary", "M", "F;Ms", "Sample \\, text", ";only text", "O;a\\;b", "a;b;c", "plain, text", "back\\\\slash")) {
            val card = "BEGIN:VCARD\r\nVERSION:4.0\r\nFN:Sample Person\r\nGENDER:$gender\r\nEND:VCARD\r\n"
            assertTrue(gender, VCardText.of(VCardText.read(card)!!).lines().contains("GENDER:$gender"))
        }
    }
}
