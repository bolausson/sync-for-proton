package me.proton.sync.contacts

import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.Organization
import android.provider.ContactsContract.CommonDataKinds.Phone
import ezvcard.Ezvcard
import ezvcard.VCard
import ezvcard.VCardVersion
import me.proton.sync.contacts.FakePhone.Companion.addNote
import me.proton.sync.contacts.FakePhone.Companion.job
import me.proton.sync.contacts.FakePhone.Companion.name
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Proton's job titles, roles, organisations and nicknames the phone does not show go up with a phone edit (2.2.10, the
 * eighth review of 2.2.10, R7C-LISTED-FIELDS). The download writes one organisation row of Proton's first ORG, TITLE and
 * ROLE and one nickname row of the first value of Proton's first NICKNAME; Proton web adds further titles, roles and
 * organisations, and an export from another service can hold two ORG and TITLE pairs and a NICKNAME of several values.
 * Through 2.2.9 any phone edit deleted every one the phone did not hold. Which of Proton's the phone showed is its record's
 * to say (ShownFields, R8C-REV-1, R8C-REV-4): one deleted on the phone goes, once, and never takes the next with it.
 * Driven through the app's own steps ([FakePhone]). Made-up values only.
 */
class ListedFieldsTest {

    private fun card(vararg lines: String): VCard =
        Ezvcard.parse((listOf("BEGIN:VCARD", "VERSION:4.0", "FN:Sample Person") + lines + "END:VCARD").joinToString("\r\n")).first()

    private fun ProtonCopy.listed(): List<String> = lines("ORG", "TITLE", "ROLE", "NICKNAME")

    /** Proton's copy: two of each, an organisation of two units, a role in a group with a language, a nickname of two values. */
    private val proton = ProtonCopy.of(
        "ORG:Sample Company;Unit A;Unit B",
        "ORG:Second Company",
        "TITLE:Head of Samples",
        "TITLE:Sample Lead",
        "ROLE:Sampler",
        "item5.ROLE;LANGUAGE=en:Tester",
        "NICKNAME:Sam,Sammy",
        "NICKNAME:S",
    )

    @Test
    fun `a phone edit that did not touch them sends every one Proton holds, as Proton has it`() {
        val phone = FakePhone().apply { download(proton) }
        assertEquals(listOf("Sample Company"), phone.column(Organization.CONTENT_ITEM_TYPE, Organization.COMPANY))
        assertEquals(listOf("Unit A;Unit B"), phone.column(Organization.CONTENT_ITEM_TYPE, Organization.DEPARTMENT))
        assertEquals(listOf("Sam"), phone.column(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME))
        // What the phone's rows give alone: through 2.2.9 the edit sent these only, and Proton dropped the others.
        assertEquals(
            listOf("ORG:Sample Company;Unit A;Unit B", "TITLE:Head of Samples", "ROLE:Sampler", "NICKNAME:Sam"),
            ProtonCopy.after(phone.card()).listed()
        )
        phone.addNote()
        val after = phone.upload(proton)
        assertEquals(proton.listed(), after.listed())
        // Once more on what went up: nothing changes.
        phone.addNote()
        assertEquals(proton.listed(), phone.upload(after).listed())
        // A contact with one of each sends it as before.
        val single = ProtonCopy.of("ORG:Sample Company", "TITLE:Head of Samples", "NICKNAME:Sam")
        val one = FakePhone().apply { download(single); addNote() }
        assertEquals(single.listed(), one.upload(single).listed())
    }

    @Test
    fun `a field changed on the phone stands for the one it showed, and Proton's others stay`() {
        val phone = FakePhone().apply {
            download(proton)
            edit(Organization.CONTENT_ITEM_TYPE, Organization.TITLE to "Chief Sampler", Organization.COMPANY to "Renamed Company")
            edit(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "Samuel")
        }
        val after = phone.upload(proton)
        // The changed company keeps the units the phone joined, split again; the renamed nickname goes up as the phone has it,
        // Proton's value the phone never showed beside it.
        val expected = listOf(
            "ORG:Renamed Company;Unit A;Unit B", "ORG:Second Company", "TITLE:Chief Sampler", "TITLE:Sample Lead",
            "ROLE:Sampler", "item5.ROLE;LANGUAGE=en:Tester", "NICKNAME:Samuel", "NICKNAME:Sammy", "NICKNAME:S",
        )
        assertEquals(expected, after.listed())
        // And stays so with the next edits, no download between them.
        phone.addNote()
        val again = phone.upload(after)
        assertEquals(expected, again.listed())
        // The phone's title changed into Proton's second: it is that one, and the one it replaced is gone.
        phone.edit(Organization.CONTENT_ITEM_TYPE, Organization.TITLE to "Sample Lead")
        assertEquals(listOf("TITLE:Sample Lead"), phone.upload(again).lines("TITLE"))
    }

    @Test
    fun `fields deleted on the phone go once, and the edits after it delete nothing more (R8C-REV-1)`() {
        val service = ProtonCopy.of(
            "ORG:Acme Samples", "ORG:Beta Samples", "TITLE:Engineer", "TITLE:Manager", "TITLE:Trustee", "NICKNAME:Al,Bert", "NICKNAME:Cee",
        )
        val phone = FakePhone().apply {
            download(service)
            delete(Organization.CONTENT_ITEM_TYPE)
            delete(Nickname.CONTENT_ITEM_TYPE)
        }
        val left = listOf("ORG:Beta Samples", "TITLE:Manager", "TITLE:Trustee", "NICKNAME:Bert", "NICKNAME:Cee")
        var copy = phone.upload(service)
        assertEquals(left, copy.listed())
        // The review's case: a number added, then another edit, and another, with no download between them, as the uploads
        // record the contact as in step. Each took one more of them, until nothing was left.
        phone.add(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to "+12025550100", Phone.TYPE to Phone.TYPE_HOME)
        repeat(3) {
            copy = phone.upload(copy)
            assertEquals("edit ${it + 2}", left, copy.listed())
            phone.addNote()
        }
        // The next download shows the first of what is left, and one deleted then goes the same way.
        phone.download(copy)
        assertEquals(listOf("Manager"), phone.column(Organization.CONTENT_ITEM_TYPE, Organization.TITLE))
        phone.edit(Organization.CONTENT_ITEM_TYPE, Organization.TITLE to "")
        copy = phone.upload(copy)
        assertEquals(listOf("TITLE:Trustee"), copy.lines("TITLE"))
        phone.addNote()
        assertEquals(listOf("TITLE:Trustee"), phone.upload(copy).lines("TITLE"))
    }

    @Test
    fun `of two jobs and nicknames typed on the phone the second can be deleted and changed there (R8C-REV-4)`() {
        fun made() = FakePhone().apply {
            name("Sample", "Person")
            job("Acme Samples", "Engineer")
            job("Beta Samples", "Manager")
            add(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "Al")
            add(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "Bert")
        }
        val second = { row: DataRow -> row[Organization.COMPANY] == "Beta Samples" || row[Nickname.NAME] == "Bert" }
        val deleted = made()
        var copy = deleted.create()
        assertEquals(
            listOf("ORG:Acme Samples", "ORG:Beta Samples", "TITLE:Engineer", "TITLE:Manager", "NICKNAME:Al", "NICKNAME:Bert"), copy.listed()
        )
        deleted.delete(Organization.CONTENT_ITEM_TYPE, second)
        deleted.delete(Nickname.CONTENT_ITEM_TYPE, second)
        copy = deleted.upload(copy)
        assertEquals(listOf("ORG:Acme Samples", "TITLE:Engineer", "NICKNAME:Al"), copy.listed())
        deleted.addNote()
        assertEquals(listOf("ORG:Acme Samples", "TITLE:Engineer", "NICKNAME:Al"), deleted.upload(copy).listed())
        // Changed instead, after another edit: the new ones, and no old one beside them.
        val changed = made()
        copy = changed.create()
        changed.addNote()
        copy = changed.upload(copy)
        changed.edit(Organization.CONTENT_ITEM_TYPE, Organization.COMPANY to "Gamma Samples", Organization.TITLE to "Director", which = second)
        changed.edit(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "Berta", which = second)
        assertEquals(
            listOf("ORG:Acme Samples", "ORG:Gamma Samples", "TITLE:Engineer", "TITLE:Director", "NICKNAME:Al", "NICKNAME:Berta"),
            changed.upload(copy).listed()
        )
    }

    @Test
    fun `a job added on the phone goes up beside Proton's, each of Proton's once`() {
        val phone = FakePhone().apply { download(proton); job("Third Company", "Added Title") }
        val after = phone.upload(proton)
        assertEquals(
            listOf("ORG:Sample Company;Unit A;Unit B", "ORG:Third Company", "ORG:Second Company", "TITLE:Head of Samples", "TITLE:Added Title", "TITLE:Sample Lead"),
            after.lines("ORG", "TITLE")
        )
        phone.delete(Organization.CONTENT_ITEM_TYPE) { it[Organization.COMPANY] == "Third Company" }
        assertEquals(proton.lines("ORG", "TITLE"), phone.upload(after).lines("ORG", "TITLE"))
        // A title Proton holds twice: the phone's stands for the first of them, and deleted there, that one goes.
        val twice = ProtonCopy.of("TITLE:Sampler", "TITLE:Sampler")
        val both = FakePhone().apply { download(twice); addNote() }
        val still = both.upload(twice)
        assertEquals(listOf("TITLE:Sampler", "TITLE:Sampler"), still.lines("TITLE"))
        both.delete(Organization.CONTENT_ITEM_TYPE)
        assertEquals(listOf("TITLE:Sampler"), both.upload(still).lines("TITLE"))
    }

    @Test
    fun `after Keep mine the upload tells what the phone never showed from what it did, whatever Proton's web changed`() {
        val before = ProtonCopy.of("TITLE:Engineer", "TITLE:Manager", "TITLE:Trustee")
        fun titlesAfter(vararg web: String): List<String> {
            val phone = FakePhone().apply { download(before); addNote() }
            return phone.upload(ProtonCopy.of(*web)).lines("TITLE")
        }
        // Web deleted the first: the phone's goes up again, and Proton's first is now one the phone never showed.
        assertEquals(listOf("TITLE:Engineer", "TITLE:Manager", "TITLE:Trustee"), titlesAfter("TITLE:Manager", "TITLE:Trustee"))
        // Web changed the first: the phone's stands for it, as the answer says.
        assertEquals(listOf("TITLE:Engineer", "TITLE:Manager", "TITLE:Trustee"), titlesAfter("TITLE:Lead Engineer", "TITLE:Manager", "TITLE:Trustee"))
        // Web added one, or changed one the phone never showed: it stays.
        assertEquals(
            listOf("TITLE:Engineer", "TITLE:Chair", "TITLE:Trustee", "TITLE:Added"),
            titlesAfter("TITLE:Engineer", "TITLE:Chair", "TITLE:Trustee", "TITLE:Added")
        )
    }

    @Test
    fun `an emptied text is no field, and a department alone stays a department (R8C-REV-12)`() {
        // A contacts app leaves an emptied field as an empty text in a row that holds another.
        val phone = FakePhone().apply {
            name("Sample", "Person")
            add(Organization.CONTENT_ITEM_TYPE, Organization.COMPANY to "", Organization.DEPARTMENT to "Sales", Organization.TITLE to "", Organization.JOB_DESCRIPTION to " ")
            add(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "")
        }
        val copy = phone.create()
        // Through 2.2.9 ORG:Sales, which came back as the company.
        assertEquals(listOf("ORG:;Sales"), copy.listed())
        phone.download(copy)
        assertEquals(listOf<String?>(null), phone.column(Organization.CONTENT_ITEM_TYPE, Organization.COMPANY))
        assertEquals(listOf("Sales"), phone.column(Organization.CONTENT_ITEM_TYPE, Organization.DEPARTMENT))
        phone.addNote()
        assertEquals(listOf("ORG:;Sales"), phone.upload(copy).listed())
        // Proton's own form of one stays, its parameters and an empty unit at its end included.
        val web = ProtonCopy.of("item3.ORG;SORT-AS=sample:Sample Company;")
        val edited = FakePhone().apply { download(web); addNote() }
        assertEquals(web.listed(), edited.upload(web).listed())
    }

    @Test
    fun `the download writes every SIP address and the label of a date, and the upload builder adds every row`() {
        val copy = ProtonCopy.of("X-SIP:one@example.test", "X-SIP:two@example.test", "X-ABDATE;X-ABLABEL=Graduation:2001-06-30", "X-ABDATE:2002-07-01")
        val phone = FakePhone().apply { download(copy); addNote() }
        // The upload writes one X-SIP per row, and the download wrote the first only, so a second went at the next phone edit.
        assertEquals(copy.lines("X-SIP", "X-ABDATE"), phone.upload(copy).lines("X-SIP", "X-ABDATE"))
        val event = android.provider.ContactsContract.CommonDataKinds.Event.CONTENT_ITEM_TYPE
        assertEquals(
            listOf(android.provider.ContactsContract.CommonDataKinds.Event.TYPE_CUSTOM, android.provider.ContactsContract.CommonDataKinds.Event.TYPE_OTHER).map { "$it" },
            phone.column(event, android.provider.ContactsContract.CommonDataKinds.Event.TYPE)
        )
        fun code(path: String) = File("src/main/java/me/proton/sync/contacts/$path").readText().replace("\r\n", "\n")
            .lines().filterNot { it.trim().startsWith("//") }.joinToString(" ").replace(Regex("\\s+"), " ")
        val adapter = code("ContactsSyncAdapter.kt")
        val build = adapter.substringAfter("private fun buildVCardFromAndroid(").substringBefore(" private fun ")
        assertFalse(build, build.contains("vCard.organization =") || build.contains("vCard.nickname ="))
        // The nickname mode gives back the borrowed row only, never a nickname row the user added (NameLayoutTest).
        assertTrue(build, build.contains("PhoneFields.takeNameFromNickname(vCard, phone) if (vCard.formattedName == null"))
        // The record goes with the rows of a download, in its one batch.
        val ops = code("ContactsMapper.kt").substringAfter("fun mapToAndroidOps(").substringBefore(" private fun addDataOps(")
        assertEquals(2, Regex("\\.withValue\\(RawContacts\\.SYNC3, shownBy\\(vCard, nameMode, portrait = false\\)\\.text\\(\\)\\)").findAll(ops).count())
    }

    @Test
    fun `web's own form of what is written reads back as it was sent`() {
        // Written with a unit that holds a semicolon, a comma and a line break: ez-vcard escapes them, and reads them back.
        val phone = FakePhone().apply { name("Sample", "Person"); job("Acme; Samples, Inc\nOne", "Head, of; samples") }
        val copy = phone.create()
        assertEquals("Acme; Samples, Inc\nOne", copy.card.organization.values.single())
        phone.addNote()
        assertEquals(copy.listed(), phone.upload(copy).listed())
        assertEquals("Head, of; samples", card(copy.lines("TITLE").single()).titles.single().value)
        assertEquals(VCardVersion.V4_0, card().version)
    }
}
