package me.proton.sync.contacts

import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Event
import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Organization
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.Relation
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import android.provider.ContactsContract.Data
import me.proton.sync.contacts.FakePhone.Companion.addNote
import me.proton.sync.contacts.FakePhone.Companion.job
import me.proton.sync.contacts.FakePhone.Companion.name
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * What no upload up to 2.2.9 sent of a contact goes onto its new copy after a start-over (2.2.10, R13-CON-1), and nothing
 * else does. All names and numbers here are made up.
 */
class UnsentDetailsTest {

    /** What [copy] gets of [old], as the start-over works it out. */
    private fun details(old: FakePhone, copy: FakePhone) = UnsentDetails.of(old.rows, copy.rows, StartOverContacts.contentOf(copy.rows).letters)

    /** The same, written into [copy] as the start-over writes it: as the sync adapter, so the contact stays clean. */
    private fun take(old: FakePhone, copy: FakePhone) {
        val details = details(old, copy)
        copy.rows.replaceAll { row -> details.changes[row.id]?.let { DataRow(row.id, row.mimeType, row.columns + it) } ?: row }
        for (row in details.rows) copy.add(row.mimeType, *row.columns.toList().toTypedArray())
        if (details.written.isNotEmpty()) copy.record = ShownFields.read(copy.record?.withRows(details.written)?.text())
        copy.dirty = false
    }

    /** The phone's rows as what they say: by kind, each column that holds something; the label of a custom type only. */
    private fun FakePhone.told(vararg kinds: String): List<String> = rows.filter { it.mimeType in kinds }.map { row ->
        val custom = row["data2"] == "0"
        "${row.mimeType.substringAfter('/')}: " + row.columns.filter { (column, value) -> !value.isNullOrBlank() && (custom || column != "data3") }.toSortedMap()
    }.sorted()

    private val synced = arrayOf(
        Phone.CONTENT_ITEM_TYPE, Email.CONTENT_ITEM_TYPE, StructuredPostal.CONTENT_ITEM_TYPE, Organization.CONTENT_ITEM_TYPE,
        Nickname.CONTENT_ITEM_TYPE, Relation.CONTENT_ITEM_TYPE, Event.CONTENT_ITEM_TYPE,
    )

    private fun UnsentDetails.Details.isEmpty() = changes.isEmpty() && rows.isEmpty()

    /** A contact typed on a phone under 2.2.9, in step with what 2.2.9 sent of it. */
    private fun typed(more: FakePhone.() -> Unit) = FakePhone().apply {
        name("Sample", "Person")
        more()
    }

    private fun FakePhone.number(number: String, type: Int, label: String? = null) =
        add(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to number, Phone.TYPE to type, Phone.LABEL to label)

    /** One of the numbers kept for made-up people: +1 202 555 0100 to 0199. */
    private fun fiction(n: Int) = "+12025550100".dropLast(2) + "%02d".format(n)

    private fun FakePhone.relation(name: String, type: Int, label: String? = null) =
        add(Relation.CONTENT_ITEM_TYPE, Relation.NAME to name, Relation.TYPE to type, Relation.LABEL to label)

    private fun FakePhone.nickname(name: String) = add(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to name)

    private fun FakePhone.place(vararg columns: Pair<String, Any?>) =
        add(StructuredPostal.CONTENT_ITEM_TYPE, StructuredPostal.TYPE to StructuredPostal.TYPE_HOME, *columns)

    @Test
    fun `each detail 2-2-9 never sent goes along, and the contact is there once with all of it`() {
        for ((what, more) in listOf<Pair<String, FakePhone.() -> Unit>>(
            "a work mobile" to { number("+12025550111", Phone.TYPE_WORK_MOBILE) },
            "an assistant's number" to { number("+12025550111", Phone.TYPE_ASSISTANT) },
            "a car" to { number("+12025550111", Phone.TYPE_CAR) },
            "a work pager" to { number("+12025550111", Phone.TYPE_WORK_PAGER) },
            "another fax" to { number("+12025550111", Phone.TYPE_OTHER_FAX) },
            "a callback" to { number("+12025550111", Phone.TYPE_CALLBACK) },
            "a label as typed" to { number("+12025550111", Phone.TYPE_CUSTOM, "Beach House") },
            "a label that reads as a type" to { number("+12025550111", Phone.TYPE_CUSTOM, "Fax") },
            "an address's label" to { add(Email.CONTENT_ITEM_TYPE, Email.ADDRESS to "sample@example.test", Email.TYPE to Email.TYPE_CUSTOM, Email.LABEL to "Choir") },
            "a post office box" to { place(StructuredPostal.STREET to "Way 5", StructuredPostal.CITY to "City", StructuredPostal.POBOX to "PO Box 9") },
            "a flat" to { place(StructuredPostal.STREET to "Way 5", StructuredPostal.CITY to "City", StructuredPostal.NEIGHBORHOOD to "Apt 4") },
            "a post office box alone" to { place(StructuredPostal.POBOX to "PO Box 9") },
            "a first job" to { job("First Firm", "Engineer"); job("Second Firm", "Manager") },
            "a department of the first" to { add(Organization.CONTENT_ITEM_TYPE, Organization.DEPARTMENT to "Tests"); job("Second Firm", null) },
            "a first job without a title" to { job("First Firm", null); job("Second Firm", "Manager"); job("Third Firm", "Director") },
            "a first nickname" to { nickname("Nick One"); nickname("Nick Two") },
            "what is no address" to {
                add(Email.CONTENT_ITEM_TYPE, Email.ADDRESS to "ask@home", Email.TYPE to Email.TYPE_HOME)
                add(Email.CONTENT_ITEM_TYPE, Email.ADDRESS to "sample@example.test", Email.TYPE to Email.TYPE_WORK)
            },
            // One word of the contact's name (review of R13-CON-1: it counted as said by the name).
            "a nickname that is part of the name" to { nickname("Sample"); nickname("Sam") },
            "a relation's label" to { relation("Kin Person", Relation.TYPE_CUSTOM, "Mentor") },
            "a mother" to { relation("Kin Person", Relation.TYPE_MOTHER) },
            "a brother" to { relation("Kin Person", Relation.TYPE_BROTHER) },
            "a manager" to { relation("Kin Person", Relation.TYPE_MANAGER) },
            "a first anniversary" to {
                for (date in listOf("2001-06-10", "2011-07-11", "2015-08-12")) add(Event.CONTENT_ITEM_TYPE, Event.START_DATE to date, Event.TYPE to Event.TYPE_ANNIVERSARY)
            },
        )) {
            val old = typed(more)
            val proton = old.uploadBy229()
            val copy = FakePhone().apply { download(proton) }
            assertNotEquals("$what: the copy from Proton is short of it", old.told(*synced), copy.told(*synced))
            fun content(phone: FakePhone) = StartOverContacts.contentOf(phone.rows)
            assertEquals("$what: found by what it is told by", mapOf(1L to 11L), StartOverContacts.copies(mapOf(1L to content(old)), mapOf(11L to content(copy))))
            take(old, copy)
            assertEquals(what, old.told(*synced), copy.told(*synced))
            // Once: the next sync, should the old copy have stayed, finds nothing more to take.
            assertTrue(what, details(old, copy).isEmpty())
            // The contact's next edit sends it, as it would have from the old rows, and nothing twice.
            assertEquals(what, typed(more).apply { addNote() }.upload(proton).fields(), copy.apply { addNote() }.upload(proton).fields())
        }
    }

    /** The lines of a contact but its note, each anniversary's among them, in one order. */
    private fun ProtonCopy.fields() = lines("TEL", "EMAIL", "ADR", "ORG", "TITLE", "ROLE", "NICKNAME", "RELATED", "ANNIVERSARY", "X-ABDATE").sorted()

    @Test
    fun `what 2-2-9 sent as a download reads it back needs nothing`() {
        val old = typed {
            for ((i, type) in listOf(Phone.TYPE_HOME, Phone.TYPE_WORK, Phone.TYPE_MOBILE, Phone.TYPE_FAX_HOME, Phone.TYPE_FAX_WORK, Phone.TYPE_PAGER, Phone.TYPE_MAIN, Phone.TYPE_OTHER).withIndex()) {
                number(fiction(i), type)
            }
            number("+12025550199", Phone.TYPE_CUSTOM, "beach house")
            for ((i, type) in listOf(Relation.TYPE_SPOUSE, Relation.TYPE_CHILD, Relation.TYPE_PARENT, Relation.TYPE_FRIEND, Relation.TYPE_RELATIVE, Relation.TYPE_ASSISTANT).withIndex()) {
                relation("Kin Person $i", type)
            }
            place(StructuredPostal.STREET to "Way 5", StructuredPostal.CITY to "City")
            job("Firm", "Engineer")
            nickname("Nick")
            // A type column left empty, and a custom one without a label: no type at all, for either version.
            add(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to "+12025550198")
            number("+12025550197", Phone.TYPE_CUSTOM, " ")
        }
        assertTrue(details(old, FakePhone().apply { download(old.uploadBy229()) }).isEmpty())
        // The words themselves, against the copy of 2.2.9's upload the tests keep (FakePhone.uploadBy229).
        fun sent(mimeType: String, type: Int, label: String?): List<String> {
            val value = if (mimeType == Email.CONTENT_ITEM_TYPE) "sample@example.test" else "Sample 1"
            val card = FakePhone().apply { add(mimeType, "data1" to value, "data2" to type, "data3" to label) }.uploadBy229().card
            return (card.telephoneNumbers + card.emails + card.addresses + card.relations).single().parameters.types.toList()
        }
        for (type in 0..20) for (label in listOf(null, "Beach House", "Desk, home")) {
            assertEquals("$type", sent(Phone.CONTENT_ITEM_TYPE, type, label), ContactFieldTypes.phoneTypesUpTo229(type, label))
            if (type <= Email.TYPE_MOBILE) assertEquals("$type", sent(Email.CONTENT_ITEM_TYPE, type, label), ContactFieldTypes.emailTypesUpTo229(type, label))
            if (type <= StructuredPostal.TYPE_OTHER) assertEquals("$type", sent(StructuredPostal.CONTENT_ITEM_TYPE, type, label), ContactFieldTypes.postalTypesUpTo229(type, label))
            if (type <= Relation.TYPE_SPOUSE) assertEquals("$type", sent(Relation.CONTENT_ITEM_TYPE, type, label), ContactFieldTypes.relationTypesUpTo229(type))
        }
    }

    @Test
    fun `what somebody changed on Proton since stands, and keeps no old copy (review of R13-CON-1)`() {
        val proton = listOf(
            "TEL;TYPE=work,cell:+12025550111", "TEL;TYPE=Reception:+12025550112", "ADR;TYPE=home:PO Box 9;Apt 4;Way 5;City;;;", "ORG:Old Firm;Old Unit",
            "TITLE:Engineer", "NICKNAME:Nick", "RELATED;TYPE=Mentor:Kin Person", "ANNIVERSARY:20010610",
        )
        fun changed(from: String, to: String?) = ProtonCopy.of(*proton.mapNotNull { if (it == from) to else it }.toTypedArray().also { check(from in proton) })
        for (now in listOf(
            changed("ORG:Old Firm;Old Unit", "ORG:New Firm;Old Unit"), changed("ORG:Old Firm;Old Unit", "ORG:Old Firm;New Unit"), changed("ORG:Old Firm;Old Unit", null),
            changed("NICKNAME:Nick", "NICKNAME:Nicky"), changed("NICKNAME:Nick", null), changed("RELATED;TYPE=Mentor:Kin Person", "RELATED;TYPE=Coach:Kin Person"),
            changed("ADR;TYPE=home:PO Box 9;Apt 4;Way 5;City;;;", "ADR;TYPE=home:PO Box 10;Apt 7;Way 5;City;;;"),
            changed("ADR;TYPE=home:PO Box 9;Apt 4;Way 5;City;;;", "ADR;TYPE=home:;;Other Way 6;City;;;"), changed("ADR;TYPE=home:PO Box 9;Apt 4;Way 5;City;;;", null),
            changed("TITLE:Engineer", "TITLE:Director"), changed("ANNIVERSARY:20010610", "ANNIVERSARY:20020610"),
            changed("TEL;TYPE=work,cell:+12025550111", "TEL;TYPE=home:+12025550111"), changed("TEL;TYPE=Reception:+12025550112", "TEL;TYPE=Desk:+12025550112"),
        )) {
            val copy = FakePhone().apply { download(now) }
            for (old in listOf(FakePhone().apply { downloadBy229(ProtonCopy.of(*proton.toTypedArray())) }, FakePhone().apply { download(ProtonCopy.of(*proton.toTypedArray())) })) {
                assertTrue(now.lines().toString(), details(old, copy).isEmpty())
            }
        }
        // A detail typed under 2.2.9 beside a value changed there since: the detail goes along, the change stands.
        val old = typed { nickname("Nick One"); nickname("Nick Two"); number("+12025550111", Phone.TYPE_WORK_MOBILE); job("Old Firm", "Engineer") }
        val sent = old.uploadBy229()
        val copy = FakePhone().apply { download(ProtonCopy(sent.signed, sent.encrypted.replace("ORG:Old Firm", "ORG:New Firm").replace("NICKNAME:Nick Two", "NICKNAME:Nicky"))) }
        take(old, copy)
        assertEquals(listOf("New Firm"), copy.column(Organization.CONTENT_ITEM_TYPE, Organization.COMPANY))
        assertEquals(listOf("Nicky", "Nick One"), copy.column(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME))
        assertEquals(listOf("${Phone.TYPE_WORK_MOBILE}"), copy.column(Phone.CONTENT_ITEM_TYPE, Phone.TYPE))
    }

    @Test
    fun `a contact in step with Proton gives its new copy nothing, whichever version wrote it, in each name mode`() {
        for (seed in 0 until 300) {
            val random = Random(seed)
            val proton = ProtonCopy.of(*UntouchedFieldsTest.MadeUp(random).lines().toTypedArray())
            for (mode in ContactNameMode.entries) for (copyMode in ContactNameMode.entries) {
                val copy = FakePhone(copyMode).apply { download(proton) }
                for (old in listOf(FakePhone(mode).apply { downloadBy229(proton) }, FakePhone(mode).apply { download(proton) })) {
                    assertTrue("contact $seed, $mode, $copyMode", details(old, copy).isEmpty())
                }
            }
        }
    }

    @Test
    fun `over many contacts typed under 2-2-9, the new copy has all of the old one, and the next edit sends it`() {
        val labels = listOf("Beach House", "Fax", "Work", "other", "x-ray lab", "Nanny, weekdays", "Desk, home", "Work,desk", "\u00DCbergabe")
        var short = 0
        for (seed in 0 until 600) {
            fun made() = Random(seed).let { random ->
                typed {
                    repeat(random.nextInt(4)) { i -> number(fiction(i), random.nextInt(21), labels.random(random)) }
                    repeat(random.nextInt(3)) { i -> add(Email.CONTENT_ITEM_TYPE, Email.ADDRESS to "sample$i@example.test", Email.TYPE to random.nextInt(5), Email.LABEL to labels.random(random)) }
                    repeat(random.nextInt(3)) { i ->
                        add(
                            StructuredPostal.CONTENT_ITEM_TYPE, StructuredPostal.STREET to "Way $i", StructuredPostal.CITY to "City", StructuredPostal.TYPE to random.nextInt(4),
                            StructuredPostal.LABEL to labels.random(random), StructuredPostal.POBOX to "PO Box $i".takeIf { random.nextBoolean() }, StructuredPostal.NEIGHBORHOOD to "Apt $i".takeIf { random.nextBoolean() },
                        )
                    }
                    repeat(random.nextInt(4)) { i -> job("Firm $i", "Title $i".takeIf { random.nextBoolean() }) }
                    repeat(random.nextInt(4)) { i -> nickname("Nick $i") }
                    repeat(random.nextInt(4)) { i -> relation("Kin Person $i", random.nextInt(15), labels.random(random)) }
                    repeat(random.nextInt(3)) { i -> add(Event.CONTENT_ITEM_TYPE, Event.START_DATE to "2001-06-1$i", Event.TYPE to Event.TYPE_ANNIVERSARY) }
                }
            }
            val old = made()
            val proton = old.uploadBy229()
            val copy = FakePhone().apply { download(proton) }
            if (old.told(*synced) != copy.told(*synced)) short++
            take(old, copy)
            assertEquals("contact $seed", old.told(*synced), copy.told(*synced))
            assertTrue("contact $seed", details(old, copy).isEmpty())
            // What the old rows would have sent on a phone that is only updated.
            assertEquals("contact $seed", old.apply { addNote() }.upload(proton).fields(), copy.apply { addNote() }.upload(proton).fields())
        }
        assertTrue("$short of the copies were short of something", short > 400)
    }

    @Test
    fun `a sync that cannot read Proton's groups does nothing yet, so no detail and no group is lost (review findings CON-C-2 and CON-D-1)`() {
        val old = typed { job("First Firm", "Engineer"); job("Second Firm", "Manager"); nickname("Nick One"); nickname("Nick Two"); number("+12025550111", Phone.TYPE_WORK_MOBILE) }
        val proton = old.uploadBy229()
        // The contact is in one of Proton's groups, whose group on the phone is row 7.
        val labels = listOf("friends"); val links = mapOf("friends" to 7L)
        for (answers in listOf(listOf(true), listOf(false, true, true), listOf(false, false, true, true))) {
            var before: FakePhone? = old
            var copy: FakePhone? = null; var groups: List<Long> = emptyList(); var recorded: String? = null
            for (groupsRead in answers) {
                if (StartOverContacts.waitsForGroups(marked = before != null, groupsRead, anyInGroup = labels.isNotEmpty())) continue
                // The download: a new contact, or one whose groups on Proton are others than the recorded ones, is written anew.
                val drift = ContactsSyncAdapter.groupDrift(ContactsSyncAdapter.labelKey(labels), recorded, edited = false)
                if (copy == null || groupsRead && drift == ContactsSyncAdapter.Companion.GroupDrift.FETCH) {
                    val (rows, record) = ContactGroupLinks.membershipWrite(
                        ContactGroupLinks.memberships(labels, links, groupsRead, emptySet()), labels, newRow = copy == null, recorded
                    )
                    copy = FakePhone().apply { download(proton) }
                    groups = rows ?: groups; recorded = record
                }
                // The comparison after it: the copy gets what 2.2.9 never sent, and the old contact goes.
                before?.let { take(it, copy!!) }
                before = null
            }
            assertEquals("groups read: $answers", old.told(*synced), copy!!.told(*synced))
            assertEquals("groups read: $answers", listOf(7L), groups)
        }
    }

    @Test
    fun `an emptied last job or nickname was the one 2-2-9 sent, and the first is still the phone's alone (review finding CON-A-2)`() {
        // Emptied in a contacts app, which left an empty text: 2.2.9 took a company that is there, blank or not, and sent that.
        val old = typed {
            job("First Firm", "Engineer")
            add(Organization.CONTENT_ITEM_TYPE, Organization.COMPANY to "", Organization.TITLE to "Manager")
            nickname("Nick One")
            nickname("")
        }
        val proton = old.uploadBy229()
        assertEquals(emptyList<String>(), proton.lines("ORG", "NICKNAME").filter { "First" in it || "Nick One" in it })
        val copy = FakePhone().apply { download(proton) }
        take(old, copy)
        assertTrue(copy.told(*synced).toString(), "First Firm" in copy.column(Organization.CONTENT_ITEM_TYPE, Organization.COMPANY))
        assertTrue(copy.told(*synced).toString(), "Nick One" in copy.column(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME))
    }

    @Test
    fun `a department without a company is no company after signing in again (B-125)`() {
        fun FakePhone.department(text: String, title: String? = null) = add(Organization.CONTENT_ITEM_TYPE, Organization.DEPARTMENT to text, Organization.TITLE to title)
        for ((what, more) in listOf<Pair<String, FakePhone.() -> Unit>>(
            "alone" to { department("Sales") },
            "with a title" to { department("Sales", "Manager") },
            "of several units" to { department("Sales;North, West") },
            "after another job" to { job("First Firm", "Engineer"); department("Sales", "Manager") },
        )) {
            val old = typed(more)
            val proton = old.uploadBy229()
            val copy = FakePhone().apply { download(proton) }
            assertTrue("$what: 2.2.9 sent it as the company", copy.column(Organization.CONTENT_ITEM_TYPE, Organization.COMPANY).single()!!.startsWith("Sales"))
            take(old, copy)
            assertEquals(what, old.told(*synced), copy.told(*synced))
            assertTrue(what, details(old, copy).isEmpty())
            // The next edit puts it right on Proton, as on a phone that is only updated.
            val sent = copy.apply { addNote() }.upload(proton)
            assertEquals(what, typed(more).apply { addNote() }.upload(proton).fields(), sent.fields())
            assertTrue(sent.lines("ORG").toString(), sent.lines("ORG").any { it.startsWith("ORG:;Sales") } && "ORG:Sales" !in sent.lines("ORG"))
        }
        // What Proton has otherwise stands: a department given it there since, one that is there as such, another company, and a
        // company the user has under that very name.
        for (org in listOf("ORG:Sales;Support", "ORG:Sales Ltd;Sales", "ORG:;Sales", "ORG:New Firm")) {
            assertTrue(org, details(typed { department("Sales") }, FakePhone().apply { download(ProtonCopy.of(org)) }).isEmpty())
        }
        val both = typed { job("Sales", null); department("Sales") }
        assertTrue(details(both, FakePhone().apply { download(ProtonCopy.of("ORG:Sales")) }).isEmpty())
    }

    @Test
    fun `an edit of what the old contact brought along replaces it on Proton, and a deletion takes it off (B-125)`() {
        fun title(text: String) = { row: DataRow -> row[Organization.TITLE] == text }
        fun company(text: String) = { row: DataRow -> row[Organization.COMPANY] == text }
        /** The contact after signing in again, edited so: what Proton has then. */
        fun edited(old: FakePhone, proton: ProtonCopy, change: (FakePhone) -> Unit): ProtonCopy =
            FakePhone().apply { download(proton); take(old, this) }.also(change).upload(proton)
        // 2.2.9 sent the last company and nickname, and every title, of which a download shows the first: with the first job on the
        // phone again it shows both.
        val typed229 = typed { job("First Firm", "Engineer"); job("Second Firm", "Manager"); nickname("Nick One"); nickname("Nick Two") }
        val by229 = typed229.uploadBy229()
        for ((was, other) in listOf("Manager" to "Engineer", "Engineer" to "Manager")) {
            val sent = edited(typed229, by229) { it.edit(Organization.CONTENT_ITEM_TYPE, Organization.TITLE to "Director", which = title(was)) }
            assertEquals(was, setOf("TITLE:Director", "TITLE:$other"), sent.lines("TITLE").toSet())
        }
        val left = edited(typed229, by229) { it.delete(Organization.CONTENT_ITEM_TYPE, company("Second Firm")) }
        assertEquals(listOf("ORG:First Firm", "TITLE:Engineer"), left.lines("ORG", "TITLE"))
        // This version sends every one, so of three the second is Proton's too; the third, which the phone does not show, stays there.
        val typedNow = typed {
            job("First Firm", "Engineer"); job("Second Firm", "Manager"); job("Third Firm", "Captain")
            nickname("Nick One"); nickname("Nick Two"); nickname("Nick Three")
        }
        val now = edited(typedNow, typedNow.create()) { phone ->
            phone.edit(Organization.CONTENT_ITEM_TYPE, Organization.COMPANY to "Other Firm", Organization.TITLE to "Director", which = company("Second Firm"))
            phone.edit(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "Nick New") { it[Nickname.NAME] == "Nick Two" }
        }
        assertEquals(
            setOf("ORG:First Firm", "ORG:Other Firm", "ORG:Third Firm", "TITLE:Engineer", "TITLE:Director", "TITLE:Captain", "NICKNAME:Nick One", "NICKNAME:Nick New", "NICKNAME:Nick Three"),
            now.lines("ORG", "TITLE", "NICKNAME").toSet()
        )
        // What neither the copy nor the old contact shows of Proton's stays there, by its digest.
        val old = typed { job("First Firm", "Engineer"); job("Second Firm", "Manager") }
        val more = ProtonCopy.of("ORG:Second Firm", "TITLE:Engineer", "TITLE:Web title", "TITLE:Manager", "TITLE:Last title")
        val copy = FakePhone().apply { download(more) }
        take(old, copy)
        copy.edit(Organization.CONTENT_ITEM_TYPE, Organization.TITLE to "Director", which = title("Manager"))
        assertEquals(setOf("TITLE:Engineer", "TITLE:Director", "TITLE:Web title", "TITLE:Last title"), copy.upload(more).lines("TITLE").toSet())
    }

    @Test
    fun `a type an upload before 1-4-27 left out goes along too, for want of any on Proton`() {
        // Those sent no type at all, not even "Mobile": every number of such a contact was "Other" after signing in again.
        val old = typed { number("+12025550111", Phone.TYPE_MOBILE); number("+12025550112", Phone.TYPE_WORK); add(Email.CONTENT_ITEM_TYPE, Email.ADDRESS to "sample@example.test", Email.TYPE to Email.TYPE_HOME) }
        val copy = FakePhone().apply { download(ProtonCopy.of("TEL:+12025550111", "TEL:+12025550112", "EMAIL:sample@example.test")) }
        take(old, copy)
        assertEquals(old.told(*synced), copy.told(*synced))
        // "Other" chosen in Proton web stands: with another of the contact's fields typed there, its uploads did send types.
        val chosen = FakePhone().apply { download(ProtonCopy.of("TEL;TYPE=other:+12025550111", "TEL;TYPE=work:+12025550112", "EMAIL;TYPE=home:sample@example.test")) }
        assertTrue(details(old, chosen).isEmpty())
        // A type Proton has stands, another one than the phone's too.
        val typed = FakePhone().apply { download(ProtonCopy.of("TEL;TYPE=home:+12025550111", "TEL;TYPE=work:+12025550112", "EMAIL;TYPE=work:sample@example.test")) }
        assertTrue(details(old, typed).isEmpty())
    }

    @Test
    fun `rows this version sent come down as they are, and a third job of them goes in once`() {
        val old = typed { job("First Firm", "Engineer"); job("Second Firm", "Manager"); job("Third Firm", null); nickname("Nick One"); nickname("Nick Two"); nickname("Nick Three"); number("+12025550111", Phone.TYPE_WORK_MOBILE) }
        val proton = old.create()
        val copy = FakePhone().apply { download(proton) }
        take(old, copy)
        assertEquals(listOf("First Firm", "Second Firm"), copy.column(Organization.CONTENT_ITEM_TYPE, Organization.COMPANY))
        assertEquals(listOf("Nick One", "Nick Two"), copy.column(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME))
        // Those the phone does not show are still Proton's after its next edit, each once.
        assertEquals(proton.fields(), copy.apply { addNote() }.upload(proton).fields())
    }

    @Test
    fun `the number and the address Android uses unasked stay the chosen ones`() {
        val old = typed {
            number("+12025550111", Phone.TYPE_MOBILE)
            number("+12025550112", Phone.TYPE_WORK)
            number("+12025550112", Phone.TYPE_WORK_MOBILE)
            add(Email.CONTENT_ITEM_TYPE, Email.ADDRESS to "sample@example.test", Email.TYPE to Email.TYPE_HOME)
            edit(Phone.CONTENT_ITEM_TYPE, Data.IS_SUPER_PRIMARY to 1) { it[Phone.TYPE] == "${Phone.TYPE_WORK}" }
            edit(Email.CONTENT_ITEM_TYPE, Data.IS_SUPER_PRIMARY to 1)
        }
        val copy = FakePhone().apply { download(old.uploadBy229()) }
        take(old, copy)
        assertEquals(listOf("+12025550112" to "${Phone.TYPE_WORK}"), copy.rows.filter { it.mimeType == Phone.CONTENT_ITEM_TYPE && it[Data.IS_SUPER_PRIMARY] == "1" }.map { it[Phone.NUMBER] to it[Phone.TYPE] })
        assertEquals(listOf<String?>("1"), copy.column(Email.CONTENT_ITEM_TYPE, Data.IS_SUPER_PRIMARY))
        // A number Proton does not have any more takes no choice along.
        val gone = FakePhone().apply { download(ProtonCopy.of("TEL;TYPE=cell:+12025550111")) }
        assertTrue(details(old, gone).changes.isEmpty())
    }

    @Test
    fun `the display name in the nickname row is no nickname that Proton lacks`() {
        // The Nickname name mode's layout, with a nickname typed beside it, and its copy in either mode.
        val proton = ProtonCopy.of("TEL:+12025550111", fn = "Sample Restaurant")
        for (copyMode in ContactNameMode.entries) {
            val old = FakePhone(ContactNameMode.NICKNAME).apply { download(proton); nickname("Sammy") }
            assertEquals(listOf<String?>("Sample Restaurant", "Sammy"), old.column(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME))
            assertTrue("$copyMode", details(old, FakePhone(copyMode).apply { download(proton) }).isEmpty())
        }
        assertEquals("sampleperson", UnsentDetails.letters(" Sample-Person "))
        assertEquals("an emoji is told as it is", "\uD83C\uDF82", UnsentDetails.letters(" \uD83C\uDF82 "))
        assertEquals("", UnsentDetails.letters(null))
        assertTrue(Note.CONTENT_ITEM_TYPE !in UnsentDetails.KINDS && StructuredName.CONTENT_ITEM_TYPE !in UnsentDetails.KINDS)
    }
}
