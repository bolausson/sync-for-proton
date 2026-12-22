package me.proton.sync.contacts

import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Event
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.Relation
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import ezvcard.Ezvcard
import me.proton.sync.contacts.ContactFieldTypes.RowType
import me.proton.sync.contacts.FakePhone.Companion.addNote
import me.proton.sync.contacts.filter.RuleField
import me.proton.sync.contacts.filter.VCardContactView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Every type a contacts app offers, and every label typed in one, comes back from Proton as it went up (2.2.10, the eighth
 * review of 2.2.10, R8C-REV-2, R8C-REV-3, R8C-REV-10), and each of Proton's own types keeps its form through a phone edit.
 * Through 2.2.9 a custom label came back as "Other", a relation's as "contact", a manager as an assistant. Each round trip
 * runs the app's own steps ([FakePhone]), through the text the app writes and splits. Made-up values only.
 */
class ContactFieldTypesTest {

    /** A field typed on the phone, sent to Proton, and downloaded again: its type and label then. */
    private fun roundTrip(mimeType: String, value: String, type: Int, label: String?): RowType {
        // Every typed kind keeps its value in DATA1, its type in DATA2 and its label in DATA3, the street of an address aside.
        val phone = FakePhone().apply { add(mimeType, Phone.NUMBER to value, StructuredPostal.STREET to value, Phone.TYPE to type, Phone.LABEL to label) }
        phone.download(phone.create())
        val row = phone.rows.single { it.mimeType == mimeType }
        return RowType(row[Phone.TYPE]!!.toInt(), row[Phone.LABEL])
    }

    private fun relation(type: Int, label: String? = null) = roundTrip(Relation.CONTENT_ITEM_TYPE, "Sample Relative", type, label)

    private fun number(type: Int, label: String? = null) = roundTrip(Phone.CONTENT_ITEM_TYPE, "+12025550100", type, label)

    @Test
    fun `every relation type of Android's comes back as itself (R8C-REV-10)`() {
        for (type in 1..14) assertEquals("$type", RowType(type), relation(type))
        assertEquals("every type is tried", 14, Relation.TYPE_SPOUSE)
        // For other programs, the nearest word vCard has goes first.
        assertEquals(listOf("colleague", "manager"), ContactFieldTypes.relationTypes(Relation.TYPE_MANAGER, null))
        assertEquals(listOf("colleague", "assistant"), ContactFieldTypes.relationTypes(Relation.TYPE_ASSISTANT, null))
        assertEquals(listOf("parent", "father"), ContactFieldTypes.relationTypes(Relation.TYPE_FATHER, null))
        assertEquals(listOf("sibling", "sister"), ContactFieldTypes.relationTypes(Relation.TYPE_SISTER, null))
        assertEquals(listOf("kin", "relative"), ContactFieldTypes.relationTypes(Relation.TYPE_RELATIVE, null))
        assertEquals(listOf("spouse"), ContactFieldTypes.relationTypes(Relation.TYPE_SPOUSE, null))
        assertEquals(listOf("domestic-partner"), ContactFieldTypes.relationTypes(Relation.TYPE_DOMESTIC_PARTNER, null))
        // Other programs' order, and what this app sent through 2.2.9 for an assistant and a relative.
        assertEquals(RowType(Relation.TYPE_FATHER), ContactFieldTypes.relation(listOf("FATHER", "parent")))
        assertEquals(RowType(Relation.TYPE_ASSISTANT), ContactFieldTypes.relation(listOf("colleague")))
        assertEquals(RowType(Relation.TYPE_RELATIVE), ContactFieldTypes.relation(listOf("sibling")))
        assertEquals(RowType(Relation.TYPE_CUSTOM, "contact"), ContactFieldTypes.relation(listOf("contact")))
        assertEquals(RowType(Relation.TYPE_CUSTOM, "other"), ContactFieldTypes.relation(emptyList()))
    }

    @Test
    fun `every number type of Android's comes back as itself, and so do an address's and an email address's`() {
        for (type in 1..20) assertEquals("$type", RowType(type), number(type))
        assertEquals("every type is tried", 20, Phone.TYPE_MMS)
        for (type in 1..3) {
            assertEquals("$type", RowType(type), roundTrip(StructuredPostal.CONTENT_ITEM_TYPE, "Sample Street 1", type, null))
        }
        for (type in 1..4) assertEquals("$type", RowType(type), roundTrip(Email.CONTENT_ITEM_TYPE, "sample@example.test", type, null))
        // A type of a later Android goes up without one, as before.
        assertEquals(RowType(Phone.TYPE_OTHER), number(99))
    }

    /** Labels a user may type, with what ez-vcard refuses to write or takes for more than one value. */
    private val labels = listOf(
        "Reception", "Mentor", "Best \"friend\"", "Line\nbreak", "caret ^n and ^'", "friend, old", "Nanny, weekdays", "semi;colon", "co:lon",
        "Übergröße", "X-ray lab", "Father-in-law", "Colleague", "Sibling",
        // Words TYPE has a meaning of its own for: these came back as "Other", as a work fax, a relative and an assistant.
        "Text", "VOICE", "internet", "x-school", "Fax", "sibling", "colleague",
    )

    @Test
    fun `a label comes back as typed, whatever it holds (R8C-REV-2, R8C-REV-3)`() {
        for (label in labels) {
            assertEquals(label, RowType(Relation.TYPE_CUSTOM, label), relation(Relation.TYPE_CUSTOM, label))
            assertEquals(label, RowType(Phone.TYPE_CUSTOM, label), number(Phone.TYPE_CUSTOM, label))
            assertEquals(label, RowType(Email.TYPE_CUSTOM, label), roundTrip(Email.CONTENT_ITEM_TYPE, "sample@example.test", Email.TYPE_CUSTOM, label))
            assertEquals(label, RowType(StructuredPostal.TYPE_CUSTOM, label), roundTrip(StructuredPostal.CONTENT_ITEM_TYPE, "Sample Street 1", StructuredPostal.TYPE_CUSTOM, label))
        }
        // Whitespace around it is none of it, and a blank one is no label.
        assertEquals(RowType(Phone.TYPE_CUSTOM, "Reception"), number(Phone.TYPE_CUSTOM, " Reception "))
        assertEquals(RowType(Phone.TYPE_OTHER), number(Phone.TYPE_CUSTOM, " "))
        assertEquals(RowType(Relation.TYPE_CUSTOM, "contact"), relation(Relation.TYPE_CUSTOM, null))
        // One that names a type is that type, as the phone shows it.
        assertEquals(RowType(Phone.TYPE_HOME), number(Phone.TYPE_CUSTOM, "Home"))
        assertEquals(RowType(Phone.TYPE_OTHER), number(Phone.TYPE_CUSTOM, "Other"))
        assertEquals(RowType(Relation.TYPE_FATHER), relation(Relation.TYPE_CUSTOM, "Father"))
    }

    @Test
    fun `a contact filter rule reads a label as it was typed`() {
        val phone = FakePhone().apply {
            add(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to "+12025550100", Phone.TYPE to Phone.TYPE_CUSTOM, Phone.LABEL to "Nanny, weekdays")
            add(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to "+12025550101", Phone.TYPE to Phone.TYPE_WORK_MOBILE)
            add(Email.CONTENT_ITEM_TYPE, Email.ADDRESS to "sample@example.test", Email.TYPE to Email.TYPE_CUSTOM, Email.LABEL to "Text")
        }
        val view = VCardContactView(phone.create().card)
        assertEquals(listOf("nanny, weekdays", "work", "cell"), view.values(RuleField.PHONE_TYPE))
        assertEquals(listOf("text"), view.values(RuleField.EMAIL_TYPE))
    }

    @Test
    fun `an edit goes up whatever its labels hold, and leaves them as they are`() {
        for (label in labels) {
            val phone = FakePhone().apply {
                add(Relation.CONTENT_ITEM_TYPE, Relation.NAME to "Sample Relative", Relation.TYPE to Relation.TYPE_CUSTOM, Relation.LABEL to label)
                add(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to "+12025550100", Phone.TYPE to Phone.TYPE_CUSTOM, Phone.LABEL to label)
            }
            val copy = phone.create()
            phone.addNote()
            assertEquals(label, copy.lines("RELATED", "TEL"), phone.upload(copy).lines("RELATED", "TEL"))
            // And after a download, which reads them back.
            phone.download(copy)
            phone.addNote()
            assertEquals(label, copy.lines("RELATED", "TEL"), phone.upload(copy).lines("RELATED", "TEL"))
        }
    }

    @Test
    fun `a date made an Other one on the phone loses its label on Proton, though its row still holds it (R8E-DATE-LABEL-OTHER)`() {
        // AOSP's contacts app writes the type column alone when another type is picked, and leaves the label in the row.
        val proton = ProtonCopy.of("X-ABDATE;X-ABLABEL=Graduation:2001-06-30", "X-ABDATE;X-ABLABEL=Wedding;LANGUAGE=en:2010-06-01", "TEL;TYPE=Reception:+12025550100")
        val phone = FakePhone().apply { download(proton) }
        assertEquals(listOf("Graduation", "Wedding"), phone.column(Event.CONTENT_ITEM_TYPE, Event.LABEL))
        phone.edit(Event.CONTENT_ITEM_TYPE, Event.TYPE to Event.TYPE_OTHER)
        phone.edit(Phone.CONTENT_ITEM_TYPE, Phone.TYPE to Phone.TYPE_OTHER)
        val after = phone.upload(proton)
        assertEquals(listOf("X-ABDATE:2001-06-30", "X-ABDATE;X-ABLABEL=Wedding;LANGUAGE=en:2010-06-01", "TEL;TYPE=other:+12025550100"), after.lines("X-ABDATE", "TEL"))
        // So the next download shows it as the user left it.
        phone.download(after)
        assertEquals(listOf(Event.TYPE_OTHER, Event.TYPE_CUSTOM).map { "$it" }, phone.column(Event.CONTENT_ITEM_TYPE, Event.TYPE))
        // A download up to 2.2.9 wrote every labelled date as an Other one: its label is Proton's, and stays with any edit.
        val old = FakePhone().apply { downloadBy229(proton); addNote() }
        assertEquals(List(2) { "${Event.TYPE_OTHER}" }, old.column(Event.CONTENT_ITEM_TYPE, Event.TYPE))
        assertEquals(proton.lines("X-ABDATE"), old.upload(proton).lines("X-ABDATE"))
        // A label of nothing is none, and Proton's line stays as it is.
        val blank = ProtonCopy.of("X-ABDATE;X-ABLABEL=;LANGUAGE=en:2001-06-30")
        val kept = FakePhone().apply { download(blank); addNote() }
        assertEquals(blank.lines("X-ABDATE"), kept.upload(blank).lines("X-ABDATE"))
    }

    @Test
    fun `a parameter with an escape Proton holds is written again, where ez-vcard alone refuses`() {
        // Web's ICAL.js writes and reads RFC 6868's escapes too.
        val copy = ProtonCopy.of(
            "TITLE;X-NOTE=the ^'chief^':Head of Samples", "TITLE:Sample Lead", "ORG;X-NOTE=a^nb:Sample Company", "NICKNAME;X-NOTE=c^^d:Sam",
            "RELATED;X-NOTE=^'e^';TYPE=co-worker:Sample Coworker",
        )
        val phone = FakePhone().apply { download(copy); addNote() }
        val after = phone.upload(copy)
        assertEquals(copy.lines("TITLE", "ORG", "NICKNAME"), after.lines("TITLE", "ORG", "NICKNAME"))
        assertEquals("\"e\"", after.card.relations.single().getParameter("X-NOTE"))
        try {
            Ezvcard.write(copy.card).go()
            fail("ez-vcard writes such a parameter without the escapes now")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty(), e.message.orEmpty().contains("X-NOTE"))
        }
    }

    @Test
    fun `what is no label stays none`() {
        for (types in listOf(listOf("voice"), listOf("INTERNET"), listOf("pref"), listOf("x-school"), listOf("other"), listOf("text"), listOf(""), emptyList())) {
            assertEquals("$types", RowType(Phone.TYPE_OTHER), ContactFieldTypes.phone(types))
            assertEquals("$types", RowType(Email.TYPE_OTHER), ContactFieldTypes.email(types))
            assertEquals("$types", RowType(StructuredPostal.TYPE_OTHER), ContactFieldTypes.postal(types))
        }
        assertEquals(RowType(StructuredPostal.TYPE_OTHER), ContactFieldTypes.postal(listOf("dom", "postal", "parcel")))
        // A label beside one of them is found.
        assertEquals(RowType(Phone.TYPE_CUSTOM, "Reception"), ContactFieldTypes.phone(listOf("voice", "Reception")))
        // A label that is such a word is told by the no-break space after it, and only such a one gets it.
        assertEquals(listOf("Text\u00A0"), ContactFieldTypes.phoneTypes(Phone.TYPE_CUSTOM, "Text"))
        assertEquals(listOf("Fax\u00A0"), ContactFieldTypes.phoneTypes(Phone.TYPE_CUSTOM, "Fax"))
        assertEquals(listOf("Reception"), ContactFieldTypes.phoneTypes(Phone.TYPE_CUSTOM, "Reception"))
        assertEquals(listOf("Fax"), ContactFieldTypes.emailTypes(Email.TYPE_CUSTOM, "Fax"))
        assertEquals(listOf("contact"), ContactFieldTypes.relationTypes(Relation.TYPE_CUSTOM, "contact"))
        // A known type wins over a label, in any case, and home over a work mobile, as before.
        assertEquals(RowType(Phone.TYPE_MOBILE), ContactFieldTypes.phone(listOf("Reception", "CELL")))
        assertEquals(RowType(Phone.TYPE_HOME), ContactFieldTypes.phone(listOf("work", "home", "cell")))
        assertEquals(RowType(Phone.TYPE_FAX_WORK), ContactFieldTypes.phone(listOf("fax")))
    }

    @Test
    fun `what a download up to 2_2_9 made of the same types is what its code did`() {
        // ContactsMapper of 2.2.9, over every type an upload of 2.2.9 or Proton's web gives.
        fun phone229(types: List<String>): Int {
            fun has(t: String) = types.any { it.equals(t, ignoreCase = true) }
            return when {
                has("fax") && has("home") -> Phone.TYPE_FAX_HOME
                has("fax") -> Phone.TYPE_FAX_WORK
                has("home") -> Phone.TYPE_HOME
                has("work") -> Phone.TYPE_WORK
                has("cell") -> Phone.TYPE_MOBILE
                has("pager") -> Phone.TYPE_PAGER
                has("main") -> Phone.TYPE_MAIN
                else -> Phone.TYPE_OTHER
            }
        }
        val words = listOf("home", "work", "cell", "fax", "pager", "main", "other", "voice", "car", "assistant", "Reception", "x-y")
        for (a in words) for (b in words) {
            assertEquals("$a,$b", RowType(phone229(listOf(a, b))), ContactFieldTypes.phoneUpTo229(listOf(a, b)))
        }
        assertEquals(RowType(Phone.TYPE_OTHER), ContactFieldTypes.phoneUpTo229(emptyList()))
        for ((types, type) in listOf(
            listOf("home", "work") to Email.TYPE_HOME, listOf("work") to Email.TYPE_WORK, listOf("mobile") to Email.TYPE_MOBILE,
            listOf("School") to Email.TYPE_OTHER, emptyList<String>() to Email.TYPE_OTHER,
        )) assertEquals("$types", RowType(type), ContactFieldTypes.emailUpTo229(types))
        assertEquals(RowType(StructuredPostal.TYPE_OTHER), ContactFieldTypes.postalUpTo229(listOf("Workshop")))
        assertEquals(RowType(StructuredPostal.TYPE_WORK), ContactFieldTypes.postalUpTo229(listOf("WORK", "home".take(0))))
        for ((types, row) in listOf(
            listOf("Spouse") to RowType(Relation.TYPE_SPOUSE), listOf("parent", "father") to RowType(Relation.TYPE_PARENT),
            listOf("father", "parent") to RowType(Relation.TYPE_CUSTOM, "father"), listOf("Colleague") to RowType(Relation.TYPE_ASSISTANT),
            listOf("sibling") to RowType(Relation.TYPE_RELATIVE), listOf("Mentor") to RowType(Relation.TYPE_CUSTOM, "mentor"),
            emptyList<String>() to RowType(Relation.TYPE_CUSTOM, "other"),
        )) assertEquals("$types", row, ContactFieldTypes.relationUpTo229(types))
    }

    @Test
    fun `a label never shows in a line`() {
        assertEquals("RowType(type=0, label=<redacted>)", RowType(0, "Label PERSONAL").toString())
        assertFalse(RowType(0, "Label PERSONAL") == RowType(0, "Label personal"))
    }
}
