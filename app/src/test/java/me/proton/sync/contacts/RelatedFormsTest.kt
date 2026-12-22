package me.proton.sync.contacts

import android.provider.ContactsContract.CommonDataKinds.Relation
import me.proton.sync.contacts.FakePhone.Companion.addNote
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A contact's relations (RELATED) keep their form through a phone edit (2.2.10, the eighth review of 2.2.10,
 * R7C-RELATED-FORM). The download makes Proton's type one of the phone's relation types, or a custom one labelled with it
 * (ContactFieldTypesTest); through 2.2.9 the upload ignored that label and sent every custom relation as "contact" (a label
 * the user typed, or Proton's co-worker, came back as "contact"), and sent each name as text where Proton holds it as a URI
 * (web's RELATED;TYPE=spouse:Name). Now a custom relation goes up with its label, and one the phone left as the download
 * wrote it goes up as Proton has it (ProtonFieldForms.keep). Made-up values only.
 */
class RelatedFormsTest {

    private val proton = ProtonCopy.of(
        "RELATED;TYPE=spouse:Sample Spouse",
        "RELATED;TYPE=co-worker,emergency:Sample Coworker",
        "RELATED;VALUE=text;TYPE=friend:Sample Friend",
        "RELATED:urn:uuid:00000000-0000-4000-8000-000000000001",
        "RELATED;TYPE=kin:Sample Kin",
        "RELATED;TYPE=Colleague:Sample Colleague",
        "item2.RELATED;TYPE=sibling;PREF=1:Sample Sibling",
    )

    /** Proton's lines as ez-vcard writes them: the parameters in its order. */
    private val kept = listOf(
        "RELATED;TYPE=spouse:Sample Spouse",
        "RELATED;TYPE=co-worker,emergency:Sample Coworker",
        "RELATED;TYPE=friend;VALUE=text:Sample Friend",
        "RELATED:urn:uuid:00000000-0000-4000-8000-000000000001",
        "RELATED;TYPE=kin:Sample Kin",
        "RELATED;TYPE=Colleague:Sample Colleague",
        "item2.RELATED;TYPE=sibling;PREF=1:Sample Sibling",
    )

    @Test
    fun `every relation Proton holds goes up as Proton has it when the phone left it`() {
        val phone = FakePhone().apply { download(proton) }
        assertEquals(
            listOf(Relation.TYPE_SPOUSE, Relation.TYPE_CUSTOM, Relation.TYPE_FRIEND, Relation.TYPE_CUSTOM, Relation.TYPE_CUSTOM, Relation.TYPE_CUSTOM, Relation.TYPE_RELATIVE)
                .map { "$it" },
            phone.column(Relation.CONTENT_ITEM_TYPE, Relation.TYPE)
        )
        assertEquals(listOf(null, "co-worker", null, "other", "kin", "Colleague", null), phone.column(Relation.CONTENT_ITEM_TYPE, Relation.LABEL))
        // What the phone's rows give alone: each name as text.
        assertEquals("RELATED;TYPE=spouse;VALUE=text:Sample Spouse", ProtonCopy.after(phone.card()).lines("RELATED").first())
        phone.addNote()
        val after = phone.upload(proton)
        assertEquals(kept, after.lines("RELATED"))
        phone.addNote()
        assertEquals(kept, phone.upload(after).lines("RELATED"))
        // The same for the rows a download up to 2.2.9 wrote, which called the last two an assistant and a relative.
        val old = FakePhone().apply { downloadBy229(proton); addNote() }
        assertEquals(Relation.TYPE_ASSISTANT.toString(), old.column(Relation.CONTENT_ITEM_TYPE, Relation.TYPE)[5])
        assertEquals(kept, old.upload(proton).lines("RELATED"))
    }

    @Test
    fun `a label typed on the phone goes up as that label, and a relation changed there as the phone has it`() {
        val phone = FakePhone().apply {
            download(proton)
            edit(Relation.CONTENT_ITEM_TYPE, Relation.TYPE to Relation.TYPE_CUSTOM, Relation.LABEL to "Mentor") { it[Relation.LABEL] == "co-worker" }
            edit(Relation.CONTENT_ITEM_TYPE, Relation.NAME to "Sample Spouse Renamed")
            edit(Relation.CONTENT_ITEM_TYPE, Relation.LABEL to "colleague") { it[Relation.LABEL] == "Colleague" }
        }
        val after = phone.upload(proton)
        assertEquals(
            listOf(
                "RELATED;TYPE=spouse;VALUE=text:Sample Spouse Renamed", "RELATED;TYPE=Mentor;VALUE=text:Sample Coworker", kept[2], kept[3], kept[4],
                // The case of a label is the user's to change; this one is what 2.2.9 sent for an assistant, so it goes up apart.
                "RELATED;TYPE=colleague\u00A0;VALUE=text:Sample Colleague", kept[6],
            ),
            after.lines("RELATED")
        )
        phone.download(after)
        assertEquals(listOf("Mentor", "colleague"), listOf(1, 5).map { phone.column(Relation.CONTENT_ITEM_TYPE, Relation.LABEL)[it] })
    }

    @Test
    fun `the same relation twice gives each its own form, and one deleted on the phone takes none`() {
        val twice = ProtonCopy.of("RELATED;TYPE=child:Sample Child", "RELATED;TYPE=child;PREF=1:Sample Child")
        val both = FakePhone().apply { download(twice); addNote() }
        assertEquals(twice.lines("RELATED"), both.upload(twice).lines("RELATED"))
        val one = FakePhone().apply { download(twice); rows.remove(rows.last { it.mimeType == Relation.CONTENT_ITEM_TYPE }) }
        assertEquals(listOf("RELATED;TYPE=child;VALUE=text:Sample Child"), one.upload(twice).lines("RELATED"))
    }

    @Test
    fun `a relation's name a version before 2_2_10 cut goes back up as Proton has it`() {
        // A name folded right after a space: the reading before 2.2.10 took that space.
        val copy = ProtonCopy.of("RELATED;TYPE=spouse:Sample Spouse With A Name Long Enough To Be Folded Right After A ", " Space")
        val whole = "Sample Spouse With A Name Long Enough To Be Folded Right After A Space"
        val phone = FakePhone().apply { downloadBy229(copy); addNote() }
        assertEquals(listOf(whole.replace("A Space", "ASpace")), phone.column(Relation.CONTENT_ITEM_TYPE, Relation.NAME))
        assertEquals(listOf("RELATED;TYPE=spouse:$whole"), phone.upload(copy).lines("RELATED"))
        // And the phone shows it whole once its edit is up (LegacyPhoneCopies).
        assertEquals(listOf(whole), phone.column(Relation.CONTENT_ITEM_TYPE, Relation.NAME))
    }
}
