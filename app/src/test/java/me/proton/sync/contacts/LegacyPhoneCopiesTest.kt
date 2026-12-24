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
import me.proton.sync.api.models.ContactCard
import me.proton.sync.contacts.FakePhone.Companion.addNote
import me.proton.sync.contacts.FakePhone.Companion.job
import me.proton.sync.contacts.FakePhone.Companion.name
import me.proton.sync.crypto.ContactCardSignature.Verdict
import me.proton.sync.crypto.ContactDecryptor
import me.proton.sync.db.entities.ContactSyncEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The phone shows Proton's copy where a download before 2.2.10 left it short, made whole in place (2.2.10, the eighth
 * review of 2.2.10): text it cut (R7C-CUT-REPAIR), a post office box, a second SIP address and a label it did not write
 * (R7C-PO-BOX, R8C-REV-3, R8C-REV-9). The one-time look of the re-sign pass does it for each contact without an edit
 * waiting, an edit's upload for the contact it sent (LegacyPhoneCopies). Nothing the phone alone has is touched, which the
 * first form of this repair, a download of the contact, deleted (R8C-REV-3). Driven through the app's own steps
 * ([FakePhone]). Made-up values only.
 */
class LegacyPhoneCopiesTest {

    /** Proton's copy, with a note, a street and a last name folded right after a space, as web and ez-vcard fold one. */
    private val proton = ProtonCopy.of(
        "N:Family Name Long Enough for the Fold Which Comes Right After the Space in ", " It;Sample;;;",
        "TEL;TYPE=Reception:+12025550100",
        "TEL;TYPE=work,cell:+12025550101",
        "TEL;TYPE=voice:+12025550102",
        "ADR;TYPE=Workshop:PO Box 7;Building B;Long Street Name of the Sample Town Written for a Fold ", " 12;Sampletown;;12345;Sampleland",
        "ORG:Sample Company;Unit ", " A", "TITLE:Head of ", " Samples", "ROLE:Sampler", "NICKNAME:Sam the ", " Sampler",
        "NOTE:Meet at the ", " station by the clock.", "URL:https://example.test/page",
        "RELATED;TYPE=parent,father:Sample Father", "X-SIP:one@example.test", "X-SIP:two@example.test",
        "X-ABDATE;X-ABLABEL=Graduation:2001-06-30",
        fn = "Sample Family Name Long Enough for the Fold Which Comes Right After the Space in It",
    )

    /** The phone's rows as text, without their ids. */
    private fun FakePhone.held(): List<String> = rows.map { "${it.mimeType} ${it.columns.filterValues { value -> !value.isNullOrEmpty() }.toSortedMap()}" }

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")

    private fun code(text: String) = text.lines()
        .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
        .joinToString(" ").replace(Regex("\\s+"), " ")

    private fun body(text: String, signature: String, indent: String = "    "): String {
        assertTrue("$signature not found", text.contains(signature))
        return code(text.substringAfter(signature).substringBefore("\n$indent}\n"))
    }

    @Test
    fun `the look makes a clean contact whole, as this version's download writes it`() {
        val phone = FakePhone().apply { downloadBy229(proton) }
        assertEquals(listOf("Meet at thestation by the clock."), phone.column(Note.CONTENT_ITEM_TYPE, Note.NOTE))
        assertEquals(listOf(Phone.TYPE_OTHER, Phone.TYPE_WORK, Phone.TYPE_OTHER).map { "$it" }, phone.column(Phone.CONTENT_ITEM_TYPE, Phone.TYPE))
        assertEquals(1, phone.rows.count { it.mimeType == PhoneFields.SIP_ROW })
        val completion = phone.look(proton)
        assertNotNull(completion)
        assertTrue(completion!!.short)
        val fresh = FakePhone().apply { download(proton) }
        assertEquals(fresh.held().sorted(), phone.held().sorted())
        assertFalse(phone.dirty)
        // Once: its rows are this version's now, and Proton's copy says nothing more.
        assertTrue(ContactsMapper.rowsCurrent(phone.mark))
        assertNull(phone.look(proton))
        // The names the sync record keeps follow, so the next upload reads the phone's name as unchanged.
        assertEquals("Family Name Long Enough for the Fold Which Comes Right After the Space in It", phone.mapping.serverFamily)
        assertEquals(fresh.mapping, phone.mapping)
        // A name that is not the cut one is another version's of the contact, and stays; without a cut there is nothing to do.
        val mapping = ContactSyncEntity(accountName = "a@example.test", protonContactId = "c1", androidRawContactId = 1L, serverFn = "Other", serverGiven = "Sample", serverFamily = "Other")
        assertEquals(mapping, LegacyPhoneCopies.recorded(mapping, proton.card, proton.trimmed))
        assertEquals(mapping, LegacyPhoneCopies.recorded(mapping, proton.card, null))
    }

    @Test
    fun `what the phone alone has stays, where a download would have deleted it (R8C-REV-3)`() {
        // Made on the phone under 2.2.9, with a note long enough for ez-vcard to fold after a space: 2.2.9 sent the last
        // organisation and nickname only, no post office box, the relation as "contact" and the number's label in lower case.
        val phone = FakePhone().apply {
            name("Sample", "Person")
            job("Acme Samples", "Engineer")
            job("Beta Samples", "Manager")
            add(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "Al")
            add(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "Bert")
            add(StructuredPostal.CONTENT_ITEM_TYPE, StructuredPostal.POBOX to "PO Box 5", StructuredPostal.STREET to "Main Street 1", StructuredPostal.TYPE to StructuredPostal.TYPE_HOME)
            add(Relation.CONTENT_ITEM_TYPE, Relation.NAME to "Sample Mentor", Relation.TYPE to Relation.TYPE_CUSTOM, Relation.LABEL to "Mentor")
            add(Relation.CONTENT_ITEM_TYPE, Relation.NAME to "Sample Mother", Relation.TYPE to Relation.TYPE_MOTHER)
            add(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to "+12025550100", Phone.TYPE to Phone.TYPE_CUSTOM, Phone.LABEL to "Reception")
            add(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to "+12025550101", Phone.TYPE to Phone.TYPE_WORK_MOBILE)
            add(Note.CONTENT_ITEM_TYPE, Note.NOTE to "Meet at the station by the clock.")
            dirty = false
        }
        val sent = ProtonCopy.of(
            "N:Person;Sample;;;", "ORG:Beta Samples", "TITLE:Engineer", "TITLE:Manager", "NICKNAME:Bert", "ADR;TYPE=home:;;Main Street 1;;;;",
            "RELATED;TYPE=contact;VALUE=text:Sample Mentor", "RELATED;TYPE=contact;VALUE=text:Sample Mother", "TEL;TYPE=reception:+12025550100",
            "TEL:+12025550101", "NOTE:Meet at the ", " station by the clock.",
        )
        assertNotNull("the review's look takes such a contact for a cut one", sent.trimmed)
        val before = phone.held()
        val completion = phone.look(sent)
        assertEquals(before, phone.held())
        // Nothing is short; the look notes only that, and that both titles are on the phone.
        assertFalse(completion!!.short)
        assertEquals(0, completion.changes)
        assertTrue(ContactsMapper.rowsCurrent(phone.mark))
        // The next edit sends what 2.2.9 did not, and deletes nothing.
        phone.addNote()
        val after = phone.upload(sent)
        assertEquals(before, phone.held().filterNot { "Fixture edit" in it })
        assertEquals(listOf("ORG:Acme Samples", "ORG:Beta Samples", "TITLE:Engineer", "TITLE:Manager", "NICKNAME:Al", "NICKNAME:Bert"), after.lines("ORG", "TITLE", "NICKNAME"))
        assertEquals("PO Box 5", after.card.addresses.single().poBox)
        assertEquals(listOf(listOf("Mentor"), listOf("parent", "mother")), after.card.relations.map { it.parameters.types.toList() })
        assertEquals(listOf(listOf("Reception"), listOf("work", "cell")), after.card.telephoneNumbers.map { it.parameters.types.toList() })
        // And its second job, deleted now, goes, though no download of this version ever wrote the contact.
        phone.delete(Organization.CONTENT_ITEM_TYPE) { it[Organization.COMPANY] == "Beta Samples" }
        assertEquals(listOf("TITLE:Engineer"), phone.upload(after).lines("TITLE"))
    }

    @Test
    fun `a contact with an edit waiting is left to it, and its upload makes the rest whole and keeps the edit`() {
        val phone = FakePhone().apply {
            downloadBy229(proton)
            edit(Phone.CONTENT_ITEM_TYPE, Phone.TYPE to Phone.TYPE_CUSTOM, Phone.LABEL to "Front desk") { it[Phone.NUMBER] == "+12025550102" }
            edit(Organization.CONTENT_ITEM_TYPE, Organization.COMPANY to "Renamed Company")
        }
        val before = phone.held()
        assertNull(phone.look(proton))
        assertEquals(before, phone.held())
        val after = phone.upload(proton)
        // The review's case B: the label just typed stays, where the download that upload asked for made it "Other".
        assertEquals("Front desk", phone.column(Phone.CONTENT_ITEM_TYPE, Phone.LABEL).last())
        assertEquals(listOf("Reception", null, "Front desk"), phone.column(Phone.CONTENT_ITEM_TYPE, Phone.LABEL))
        assertEquals(listOf("Renamed Company"), phone.column(Organization.CONTENT_ITEM_TYPE, Organization.COMPANY))
        // The title beside the changed company was cut, and is whole on both sides.
        assertEquals(listOf("Head of Samples"), phone.column(Organization.CONTENT_ITEM_TYPE, Organization.TITLE))
        assertEquals(listOf("Head of Samples"), after.card.titles.map { it.value })
        assertEquals(listOf("PO Box 7"), phone.column(StructuredPostal.CONTENT_ITEM_TYPE, StructuredPostal.POBOX))
        assertEquals(proton.lines("NOTE", "NICKNAME", "URL", "RELATED", "X-SIP", "N"), after.lines("NOTE", "NICKNAME", "URL", "RELATED", "X-SIP", "N"))
        assertEquals("Family Name Long Enough for the Fold Which Comes Right After the Space in It", phone.column(StructuredName.CONTENT_ITEM_TYPE, StructuredName.FAMILY_NAME).single())
        // The next edit sends the same: what was cut is read from Proton's copy before the first one only.
        phone.addNote()
        val again = phone.upload(after)
        for (name in listOf("N", "ORG", "TITLE", "NICKNAME", "TEL", "ADR", "RELATED", "X-SIP", "URL")) assertEquals(name, after.lines(name), again.lines(name))
    }

    @Test
    fun `a display name cut on the phone is whole after its edit's upload, and goes up whole with the next one`() {
        // Of a contact Proton has no structured name for, in each name mode.
        val long = "Office of the Sample Department for Folds That Fall Right After the Space in the Name"
        val copy = ProtonCopy(
            listOf("BEGIN:VCARD", "VERSION:4.0", "FN:" + long.removeSuffix("in the Name"), " in the Name", "UID:proton-web-1234", "END:VCARD").joinToString("\r\n"),
            listOf("BEGIN:VCARD", "VERSION:4.0", "TEL:+12025550100", "END:VCARD").joinToString("\r\n")
        )
        assertEquals(long, copy.card.formattedName.value)
        val cut = long.replace("Space in", "Spacein")
        assertEquals(cut, copy.trimmed!!.formattedName.value)
        for (mode in ContactNameMode.entries) {
            val phone = FakePhone(mode).apply { downloadBy229(copy) }
            val fresh = FakePhone(mode).apply { download(copy) }
            assertNotNull("$mode", phone.look(copy))
            assertEquals("$mode", fresh.held(), phone.held())
            // The same after an edit's upload; and the record the next upload reads the name by is Proton's name.
            phone.downloadBy229(copy)
            phone.addNote()
            var after = phone.upload(copy)
            assertEquals("$mode", listOf("FN:$long"), after.lines("FN"))
            assertEquals("$mode", long, phone.recordedFn)
            phone.addNote()
            after = phone.upload(after)
            assertEquals("$mode", listOf("FN:$long"), after.lines("FN"))
            assertEquals("$mode", emptyList<String>(), after.lines("NICKNAME"))
        }
    }

    @Test
    fun `whitespace at the end of a text is nothing the phone lacks, but is written with the mark`() {
        val spaced = ProtonCopy.of("NOTE:Call back ", "TITLE:Head of Samples\u00A0", "TEL:+12025550100")
        val looked = FakePhone().apply { downloadBy229(spaced) }
        assertEquals(listOf("Call back"), looked.column(Note.CONTENT_ITEM_TYPE, Note.NOTE))
        assertNotNull(spaced.trimmed)
        // Not counted among the contacts the look made whole, as nobody sees it.
        assertFalse(looked.look(spaced)!!.short)
        assertEquals(listOf("Call back "), looked.column(Note.CONTENT_ITEM_TYPE, Note.NOTE))
        assertTrue(ContactsMapper.rowsCurrent(looked.mark))
        // An edit's upload keeps Proton's, and gives it to the phone, whose rows then count as this version's.
        val phone = FakePhone().apply { downloadBy229(spaced) }
        phone.addNote()
        val after = phone.upload(spaced)
        assertEquals(listOf("NOTE:Call back ", "NOTE:Fixture edit"), after.lines("NOTE"))
        assertEquals("Call back ", phone.column(Note.CONTENT_ITEM_TYPE, Note.NOTE).first())
        // So a space the user takes off there stays off (R8C-REV-13): this version's download cuts nothing.
        phone.edit(Note.CONTENT_ITEM_TYPE, Note.NOTE to "Call back")
        assertEquals(listOf("NOTE:Call back", "NOTE:Fixture edit"), phone.upload(after).lines("NOTE"))
        val fresh = FakePhone().apply { download(spaced); edit(Note.CONTENT_ITEM_TYPE, Note.NOTE to "Call back") }
        assertEquals(listOf("NOTE:Call back"), fresh.upload(spaced).lines("NOTE"))
    }

    /** The type "Other" without a label, as a contacts app writes it into a row of [mimeType]: DATA2 and DATA3 of each kind. */
    private fun other(mimeType: String): Array<Pair<String, Any?>> =
        arrayOf(Phone.TYPE to if (mimeType == Phone.CONTENT_ITEM_TYPE) Phone.TYPE_OTHER else Email.TYPE_OTHER, Phone.LABEL to null)

    /** A contact made on the phone under 2.2.9 and sent by it, with a label on a number, an address and an email address. */
    private fun labelledBy229() = FakePhone().apply {
        name("Sample", "Person")
        add(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to "+12025550100", Phone.TYPE to Phone.TYPE_CUSTOM, Phone.LABEL to "Nanny")
        add(Email.CONTENT_ITEM_TYPE, Email.ADDRESS to "sample@example.test", Email.TYPE to Email.TYPE_CUSTOM, Email.LABEL to "School")
        add(
            StructuredPostal.CONTENT_ITEM_TYPE, StructuredPostal.STREET to "Main Street 1", StructuredPostal.TYPE to StructuredPostal.TYPE_CUSTOM,
            StructuredPostal.LABEL to "Workshop"
        )
        add(PhoneFields.SIP_ROW, *PhoneFields.sipColumns("one@example.test").toList().toTypedArray())
        add(PhoneFields.SIP_ROW, *PhoneFields.sipColumns("two@example.test").toList().toTypedArray())
    }

    @Test
    fun `an edit after the look is the user's, on a contact the look found whole too (R8E-LOOK-UNMARKED, UPD-1)`() {
        for ((mimeType, property) in listOf(Phone.CONTENT_ITEM_TYPE to "TEL", Email.CONTENT_ITEM_TYPE to "EMAIL", StructuredPostal.CONTENT_ITEM_TYPE to "ADR")) {
            val phone = labelledBy229()
            val proton = phone.uploadBy229()
            assertTrue(property, proton.lines(property).single().contains(Regex("TYPE=(nanny|school|workshop)")))
            assertFalse("2.2.9 sent all of it", phone.look(proton)!!.short)
            // Weeks later the label goes: read as rows of 2.2.9, "Other" was what a download made of it, and it came back.
            phone.edit(mimeType, *other(mimeType))
            val after = phone.upload(proton)
            assertTrue(property, after.lines(property).single().contains("TYPE=other"))
            assertEquals(property, listOf<String?>(null), phone.column(mimeType, Phone.LABEL))
        }
        // The second of two SIP addresses, which an older download did not write.
        val sips = labelledBy229()
        val proton = sips.uploadBy229()
        assertEquals(listOf("X-SIP:one@example.test", "X-SIP:two@example.test"), proton.lines("X-SIP"))
        sips.look(proton)
        sips.delete(PhoneFields.SIP_ROW) { PhoneFields.sip(it) == "two@example.test" }
        assertEquals(listOf("X-SIP:one@example.test"), sips.upload(proton).lines("X-SIP"))
        assertEquals(1, sips.rows.count { it.mimeType == PhoneFields.SIP_ROW })
        // A birthday Proton holds as a date-time in UTC, on the phone since 2.2.1.
        val born = ProtonCopy.of("BDAY:19900215T000000Z", "NOTE:Kept")
        val phone = FakePhone().apply { downloadBy229(born) }
        assertFalse(phone.look(born)!!.short)
        phone.delete(Event.CONTENT_ITEM_TYPE)
        assertEquals(emptyList<String>(), phone.upload(born).lines("BDAY"))
        assertEquals(0, phone.rows.count { it.mimeType == Event.CONTENT_ITEM_TYPE })
        // Not looked at, such a row can still be one an older download left short, and Proton's stays.
        val unseen = labelledBy229()
        val copy = unseen.uploadBy229()
        unseen.edit(Phone.CONTENT_ITEM_TYPE, *other(Phone.CONTENT_ITEM_TYPE))
        assertTrue(unseen.upload(copy).lines("TEL").single().contains("TYPE=nanny"))
    }

    @Test
    fun `over many contacts lived with under 2-2-9, no change made after the look is undone`() {
        var labels = 0
        var deleted = 0
        val typed = setOf(Phone.CONTENT_ITEM_TYPE, StructuredPostal.CONTENT_ITEM_TYPE)
        val dropped = setOf(PhoneFields.SIP_ROW, Event.CONTENT_ITEM_TYPE)
        for (seed in 0 until 600) {
            val random = kotlin.random.Random(seed)
            val first = ProtonCopy.of(*UntouchedFieldsTest.MadeUp(random).lines().toTypedArray())
            val phone = FakePhone().apply { downloadBy229(first) }
            if (random.nextBoolean()) {
                // A label typed on the phone and sent by 2.2.9, taken off after the look.
                val row = phone.rows.filter { it.mimeType in typed }.randomOrNull(random) ?: continue
                phone.edit(row.mimeType, Phone.TYPE to Phone.TYPE_CUSTOM, Phone.LABEL to "Label $seed") { it.id == row.id }
                val sent = phone.uploadBy229()
                assertTrue("contact $seed", sent.lines("TEL", "ADR").any { "label $seed" in it })
                phone.look(sent)
                phone.edit(row.mimeType, *other(row.mimeType)) { it.id == row.id }
                assertTrue("contact $seed", phone.upload(sent).lines("TEL", "ADR").none { "label $seed" in it })
                assertEquals("contact $seed", other(row.mimeType).map { it.second?.toString() }, phone.rows.single { it.id == row.id }.let { listOf(it[Phone.TYPE], it[Phone.LABEL]) })
                labels++
            } else {
                // A row an older download can have left out, deleted after it.
                val sent = if (random.nextBoolean()) first else {
                    phone.add(PhoneFields.SIP_ROW, *PhoneFields.sipColumns("typed$seed@example.test").toList().toTypedArray())
                    phone.uploadBy229()
                }
                phone.look(sent)
                val row = phone.rows.filter { it.mimeType in dropped }.randomOrNull(random) ?: continue
                phone.delete(row.mimeType) { it.id == row.id }
                val before = phone.held().sorted()
                phone.upload(sent)
                assertEquals("contact $seed: nothing came back on the phone", before, phone.held().sorted())
                deleted++
            }
        }
        assertTrue("$labels labels, $deleted deletions", labels > 150 && deleted > 150)
    }

    @Test
    fun `the names of a contact made whole go into its record before its rows are, and back when these were not written (UPD-4)`() {
        val mapping = ContactSyncEntity(
            accountName = "a@example.test", protonContactId = "c1", androidRawContactId = 1L, serverFn = proton.trimmed!!.formattedName.value, serverHasN = 1,
            serverGiven = "Sample", serverFamily = proton.trimmed!!.structuredName.family, lastModified = 7L
        )
        val steps = mutableListOf<String>()
        var stored = mapping
        /** The phone as the look's store sees it: [writes] false for one whose contact was edited in the meantime. */
        class Book(val phone: FakePhone, val writes: Boolean = true) : LegacyPhoneCopies.AddressBook by phone {
            override fun complete(rawContactId: Long, completion: LegacyPhoneCopies.Completion): Boolean {
                steps += "rows"
                return writes && phone.complete(rawContactId, completion)
            }
        }
        fun repair(book: Book) = kotlinx.coroutines.runBlocking {
            LegacyPhoneCopies.repairWithNames(book, mapping, proton.card, proton.trimmed) { stored = it; steps += "names" }
        }
        val phone = FakePhone().apply { downloadBy229(proton) }
        assertTrue(repair(Book(phone))!!.short)
        // The app ending between the two leaves rows without the mark, which the look, resumed, makes whole.
        assertEquals(listOf("names", "rows"), steps)
        assertEquals("Family Name Long Enough for the Fold Which Comes Right After the Space in It", stored.serverFamily)
        assertEquals(mapping.copy(serverFamily = stored.serverFamily), stored)
        // Refused: the record says what the rows still hold, by which an upload tells a name Android made (stripInventedName).
        steps.clear()
        assertNull(repair(Book(FakePhone().apply { downloadBy229(proton) }, writes = false)))
        assertEquals(listOf("names", "rows", "names"), steps)
        assertEquals(mapping, stored)
        // A name that was not cut is nobody's to write.
        steps.clear()
        val plain = ProtonCopy.of("N:Person;Sample;;;", "TEL;TYPE=Reception:+12025550100")
        val other = Book(FakePhone().apply { downloadBy229(plain) })
        assertNotNull(kotlinx.coroutines.runBlocking { LegacyPhoneCopies.repairWithNames(other, mapping, plain.card, plain.trimmed) { steps += "names" } })
        assertEquals(listOf("rows"), steps)
    }

    @Test
    fun `a contact marked as edited for what the look wrote is told from one the user edited (UPD-3)`() {
        val phone = FakePhone().apply { downloadBy229(proton) }
        val before = phone.rows.toList()
        val completion = LegacyPhoneCopies.completion(before, proton.card, proton.trimmed)
        // Without the rows it adds, for which the edit flag is cleared anyway.
        val updates = LegacyPhoneCopies.Completion(before, completion.updates, emptyList(), completion.short, completion.shown)
        fun written(row: DataRow, more: Map<String, String?> = emptyMap()) = updates.updates.firstOrNull { it.id == row.id }.let { update ->
            DataRow(row.id, row.mimeType, row.columns + update?.values.orEmpty().mapValues { it.value?.toString() } + more)
        }
        val after = before.map { written(it) }
        assertTrue(updates.updates.size > 5)
        assertTrue(updates.isAllOf(after))
        assertTrue("in any order", updates.isAllOf(after.reversed()))
        // What the provider fills in by itself beside an updated column, the address written out say, is no edit.
        assertTrue(updates.isAllOf(before.map { written(it, if (it.mimeType == StructuredPostal.CONTENT_ITEM_TYPE) mapOf("data1" to "PO Box 7, Long Street") else emptyMap()) }))
        // Another value, a row added, a row gone: the user's, which stays pending. And rows that cannot be read say nothing.
        val sip = after.first { it.mimeType == PhoneFields.SIP_ROW }
        assertFalse(updates.isAllOf(after.map { if (it === sip) DataRow(it.id, it.mimeType, it.columns + ("data1" to "new@example.test")) else it }))
        val note = after.first { it.mimeType == Note.CONTENT_ITEM_TYPE }
        assertFalse(updates.isAllOf(after.map { if (it === note) DataRow(it.id, it.mimeType, it.columns + ("data1" to "Changed")) else it }))
        assertFalse(updates.isAllOf(after + DataRow(99, Note.CONTENT_ITEM_TYPE, mapOf("data1" to "Added"))))
        assertFalse(updates.isAllOf(after.drop(1)))
        assertFalse(updates.isAllOf(null))
        // Read back after a completion that only updated rows, and cleared only then; the look writes no more copies.
        val clear = body(source("contacts/PhoneCopy.kt"), "private fun clearOwnMark(rawContactId: Long, completion: LegacyPhoneCopies.Completion) {")
        assertTrue(clear, clear.contains(
            "if (completion.inserts.isEmpty()) { if (completion.updates.isEmpty() || marks(rawContactId)?.clean != false || !completion.isAllOf(rows(rawContactId))) return marksUpdates = true"
        ))
        assertTrue(clear, clear.trimEnd().endsWith("SyncUtils.clearContactDirtyFlag(provider, account, rawContactId, TAG, onlyIfNotDeleted = true)"))
        val store = code(source("contacts/PhoneCopy.kt"))
        assertTrue(store.contains("override fun isShort(rawContactId: Long): Boolean = !marksUpdates && marks(rawContactId)?.let {"))
        assertTrue(store.contains("completion, marked(shown)) clearOwnMark(rawContactId, completion) true }"))
        assertTrue(store.contains("if (settled.unchanged && whole && settled.completion != null) clearOwnMark(rawContactId, settled.completion)"))
    }

    @Test
    fun `nothing is written into a raw contact of another account, whose id a stale sync record names (UPD-2)`() {
        val store = source("contacts/PhoneCopy.kt")
        val marks = body(store, "private fun marks(rawContactId: Long): Marks? = try {")
        assertTrue(marks, marks.contains(
            "\"\${RawContacts._ID} = ? AND \${RawContacts.ACCOUNT_NAME} = ? AND \${RawContacts.ACCOUNT_TYPE} = ?\", arrayOf(rawContactId.toString(), account.name, account.type), null"
        ))
        // The look, the lost answer's record and the step after an upload: each through the one batch, bound to the account too.
        val whole = body(store, "override fun complete(rawContactId: Long, completion: LegacyPhoneCopies.Completion): Boolean = try {")
        assertTrue(whole, whole.contains("write(rawContactId, listOf(ContactsMapper.stillClean(rawContactId, account)), completion, marked(shown))"))
        assertEquals("the one place that writes a raw contact's marks", 1, Regex("provider\\.applyBatch\\(").findAll(code(store)).count())
        assertFalse(code(store).contains("provider.update("))
    }

    @Test
    fun `numbers that came as tel links fill the rows they left empty, and a date in UTC gets its row`() {
        val links = ProtonCopy.of("TEL;VALUE=uri;TYPE=cell:tel:+1-202-555-0100", "TEL:+12025550101", "TEL;VALUE=uri;TYPE=home:tel:+1-202-555-0102", "BDAY:19900215T000000Z")
        val phone = FakePhone().apply {
            downloadBy229(links)
            // 2.2.7's rows: the links' numbers empty, their types there; no birthday.
            for (number in listOf("+1-202-555-0100", "+1-202-555-0102")) edit(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to null) { it[Phone.NUMBER] == number }
            delete(Event.CONTENT_ITEM_TYPE)
            dirty = false
        }
        assertNotNull(phone.look(links))
        assertEquals(FakePhone().apply { download(links) }.held().sorted(), phone.held().sorted())
        // An empty row Proton has no number for stays: some app's own.
        val none = ProtonCopy.of("TEL:+12025550101", "NOTE:Meet at the ", " station")
        val other = FakePhone().apply { downloadBy229(none); add(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to null); dirty = false }
        assertNotNull(other.look(none))
        assertEquals(listOf("+12025550101", null), other.column(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER))
    }

    @Test
    fun `an edit keeps Proton's second SIP address and unread dates for rows an older download wrote (R8C-REV-9)`() {
        val copy = ProtonCopy.of("X-SIP:one@example.test", "X-SIP;TYPE=work:two@example.test", "BDAY:19900215T000000Z", "ANNIVERSARY:T102200")
        val phone = FakePhone().apply { downloadBy229(copy); delete(Event.CONTENT_ITEM_TYPE); addNote() }
        val after = phone.upload(copy)
        assertEquals(copy.lines("X-SIP"), after.lines("X-SIP"))
        assertEquals(1, after.lines("BDAY").size)
        assertEquals(copy.lines("ANNIVERSARY"), after.lines("ANNIVERSARY"))
        // Both on the phone now, where the one deleted goes; a date no download can write stays with every edit.
        phone.delete(PhoneFields.SIP_ROW) { PhoneFields.sip(it) == "two@example.test" }
        phone.delete(Event.CONTENT_ITEM_TYPE)
        val gone = phone.upload(after)
        assertEquals(listOf("X-SIP:one@example.test"), gone.lines("X-SIP"))
        assertEquals(emptyList<String>(), gone.lines("BDAY"))
        assertEquals(copy.lines("ANNIVERSARY"), gone.lines("ANNIVERSARY"))
    }

    /** Up to 1.6.22 no download wrote a date without a year, and the contact's next edit took it off Proton (B-125, 2.2.14). */
    @Test
    fun `a birthday without a year an old download left off the phone is no deletion`() {
        for (date in listOf("BDAY:--0215", "ANNIVERSARY:--0704")) {
            val copy = ProtonCopy.of(date, "NOTE:Kept")
            fun old() = FakePhone().apply { downloadBy229(copy); delete(Event.CONTENT_ITEM_TYPE); dirty = false }
            val phone = old().apply { addNote() }
            val after = phone.upload(copy)
            assertEquals(listOf(date), after.lines("BDAY", "ANNIVERSARY"))
            // The phone has it from then on, and deleted there now it goes.
            assertEquals(FakePhone().apply { download(copy) }.column(Event.CONTENT_ITEM_TYPE, Event.START_DATE), phone.column(Event.CONTENT_ITEM_TYPE, Event.START_DATE))
            phone.delete(Event.CONTENT_ITEM_TYPE)
            assertEquals(date, emptyList<String>(), phone.upload(after).lines("BDAY", "ANNIVERSARY"))
            // The one-time look brings it too.
            val looked = old()
            assertNotNull(date, looked.look(copy))
            assertEquals(1, looked.rows.count { it.mimeType == Event.CONTENT_ITEM_TYPE })
        }
        // One the look of 2.2.10 to 2.2.13 had marked as whole for something else, without knowing of the date (the review).
        val folded = ProtonCopy.of("BDAY:--0215", "NOTE:Meet at the ", " station", "TITLE:Sampler", "TITLE:Tester")
        val marked = FakePhone().apply { downloadBy229(folded); assertNotNull(look(folded)); mark = "4"; delete(Event.CONTENT_ITEM_TYPE); dirty = false }
        val kept = marked.apply { addNote() }.upload(folded)
        assertEquals(listOf("BDAY:--0215"), kept.lines("BDAY"))
        assertEquals(listOf<String?>("--02-15"), marked.column(Event.CONTENT_ITEM_TYPE, Event.START_DATE))
        assertFalse(marked.dirty)
        assertTrue(ContactsMapper.lookKnewYearless(marked.mark))
        // What this version's look brought, or a download of 2.2.10 to 2.2.13 wrote, and the user deleted, goes at once.
        val now = FakePhone().apply { downloadBy229(folded); assertNotNull(look(folded)); delete(Event.CONTENT_ITEM_TYPE) }
        assertEquals(emptyList<String>(), now.upload(folded).lines("BDAY"))
        val written = FakePhone().apply { download(folded); mark = "4"; delete(Event.CONTENT_ITEM_TYPE) }
        assertEquals(emptyList<String>(), written.upload(folded).lines("BDAY"))
        marked.delete(Event.CONTENT_ITEM_TYPE)
        assertEquals(emptyList<String>(), marked.upload(kept).lines("BDAY"))
        // A date in UTC that look did bring, deleted since, goes at once.
        val utc = ProtonCopy.of("BDAY:19900215T000000Z", "NOTE:Kept")
        val brought = FakePhone().apply { downloadBy229(utc); assertNotNull(look(utc)); delete(Event.CONTENT_ITEM_TYPE) }
        assertEquals(emptyList<String>(), brought.upload(utc).lines("BDAY"))
        // One this version wrote and the user deleted goes, and a date with no day is no row.
        val copy = ProtonCopy.of("BDAY:--0215", "NOTE:Kept")
        val phone = FakePhone().apply { download(copy); delete(Event.CONTENT_ITEM_TYPE) }
        assertEquals(emptyList<String>(), phone.upload(copy).lines("BDAY"))
        val month = ProtonCopy.of("BDAY:1990-02", "NOTE:Meet at the ", " station")
        val short = FakePhone().apply { downloadBy229(month); addNote() }
        assertEquals(month.lines("BDAY"), short.upload(month).lines("BDAY"))
        assertEquals(0, short.rows.count { it.mimeType == Event.CONTENT_ITEM_TYPE })
    }

    /** Such a contact stays known as one only the old look marked until the date is on the phone (the second look at B-125). */
    @Test
    fun `a birthday without a year outlives a lost answer and rows that could not be written`() {
        val copy = ProtonCopy.of("BDAY:--0215", "NOTE:Meet at the ", " station", "TITLE:Sampler", "TITLE:Tester")
        fun marked() = FakePhone().apply { downloadBy229(copy); assertNotNull(look(copy)); mark = "4"; delete(Event.CONTENT_ITEM_TYPE); addNote() }
        // The answer is lost: the next sync takes the noted record (PhoneCopyStore.showing), and the edit goes up again.
        val lost = marked()
        val (taken, sent) = lost.send(copy)
        lost.record = ShownFields.read(sent.after?.text())
        assertEquals(listOf("BDAY:--0215"), lost.upload(taken).lines("BDAY"))
        assertEquals(1, lost.rows.count { it.mimeType == Event.CONTENT_ITEM_TYPE })
        // The step after the upload fails with the row and goes through without it (PhoneCopyStore.settle).
        val failed = marked()
        val (after, phone) = failed.send(copy)
        phone.server = null
        failed.settle(phone)
        failed.addNote()
        assertEquals(listOf("BDAY:--0215"), failed.upload(after).lines("BDAY"))
        // Once it is there, the word is back and a deletion holds.
        failed.delete(Event.CONTENT_ITEM_TYPE)
        assertEquals(emptyList<String>(), failed.upload(after).lines("BDAY"))
    }

    @Test
    fun `an edit made on the phone while its upload runs stays pending, and the rows are made whole all the same`() {
        val phone = FakePhone().apply { downloadBy229(proton); addNote() }
        val after = phone.upload(proton) { edit(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to "+12025550199") }
        // Through 2.2.9 it was cleared with the edit that was sent, and never reached Proton.
        assertTrue(phone.dirty)
        assertEquals(listOf("+12025550100", "+12025550101", "+12025550102"), after.card.telephoneNumbers.map { it.text })
        assertEquals(listOf("Meet at the station by the clock.", "Fixture edit"), phone.column(Note.CONTENT_ITEM_TYPE, Note.NOTE))
        val next = phone.upload(after)
        assertFalse(phone.dirty)
        assertEquals("+12025550199", next.card.telephoneNumbers.first().text)
        assertEquals(after.lines("NOTE", "ADR", "X-SIP"), next.lines("NOTE", "ADR", "X-SIP"))
        // Rows a contacts app wrote anew with the same content are no edit.
        phone.addNote()
        phone.upload(next) { rows.replaceAll { DataRow(it.id + 100, it.mimeType, it.columns) } }
        assertFalse(phone.dirty)
    }

    @Test
    fun `the look asks the phone only about contacts whose Proton copy can have been cut short`() {
        fun may(vararg lines: String) = ProtonCopy.of(*lines).let { LegacyPhoneCopies.mayBeShort(it.card, it.trimmed) }
        assertFalse(may("N:Person;Sample;;;", "TEL;TYPE=cell:+12025550100", "ADR;TYPE=home:;;Main Street 1;Sampletown;;;", "NOTE:Meet at the station", "TITLE:Sampler", "X-SIP:one@example.test"))
        assertFalse(may("TEL;TYPE=voice:+12025550100", "RELATED;TYPE=co-worker:Sample Coworker", "BDAY:19900215", "X-ABDATE:2001-06-30", "ADR: ;;Main Street 1;;;;"))
        for (line in listOf(
            "NOTE:Call back ", "ADR:PO Box 7;;;;;;", "ADR:;Apt 4;Main Street 1;;;;", "TEL;TYPE=Reception:+12025550100", "TEL;VALUE=uri:tel:+12025550100", "RELATED;TYPE=parent,mother:Sample Mother",
            "BDAY:19900215T000000Z", "X-ABDATE;X-ABLABEL=Graduation:2001-06-30",
        )) assertTrue(line, may(line))
        assertTrue(may("X-SIP:one@example.test", "X-SIP:two@example.test"))
        assertTrue(may("TITLE:Sampler", "TITLE:Tester"))
    }

    @Test
    fun `the look reads a contact as an edit's upload does, without its photos`() {
        val parts = listOf(ContactCard.TYPE_SIGNED to proton.signed, ContactCard.TYPE_ENCRYPTED_AND_SIGNED to proton.encrypted.replace("NOTE:", "PHOTO:data:image/jpeg;base64,\r\n /9gB\r\nNOTE:"))
        val read = ContactDecryptor.legacyReadingOf(parts)
        val upload = ContactDecryptor.readOf(parts, parts.map { Verdict.VERIFIED })
        assertFalse(read.vCard.contains("PHOTO"))
        assertEquals(upload.vCard.lines().filterNot { it.startsWith("PHOTO") }, read.vCard.lines())
        assertEquals(upload.trimmedVCard()!!.lines().filterNot { it.startsWith("PHOTO") }, read.trimmed!!.lines())
        // No line of the cards ends in whitespace: nothing was cut.
        assertNull(ProtonCopy.of("NOTE:Meet at the station by the clock.").trimmed)
    }

    @Test
    fun `the re-sign pass's look writes each contact as it judges it, and the debug verb's show only reads`() {
        val pass = source("contacts/ContactCardResignPass.kt")
        val judge = body(pass, "private suspend fun judge(")
        assertTrue(judge, judge.contains("if (verdict == ContactCardResign.ContactVerdict.NOT_CHECKED) return false"))
        assertTrue(judge, judge.contains("if (plan != null && !plan.undecryptable) completeCopy(accountName, id, cards, plan, look) look.judged(id, verdict)"))
        val complete = body(pass, "private suspend fun completeCopy(")
        // The encrypted cards are decrypted once: the re-sign's plan keeps their texts.
        assertTrue(complete, complete.contains("contactDecryptor.legacyReading(accountName, cards, plan.decrypted) ?: return"))
        // One that lacks its photo alone is asked about too (R12C-REV-3); FakePhone.look goes by the same.
        assertTrue(complete, complete.contains("if (!LegacyPhoneCopies.asksPhone(server, trimmed, photos)) return val mapping = "))
        assertTrue(complete, complete.contains(
            "if (look.dryRun) LegacyPhoneCopies.repair(phone, raw, server, trimmed, write = false) " +
                "else LegacyPhoneCopies.repairWithNames(phone, mapping, server, trimmed) { dao.upsert(it) } " +
                "val photo = photos != null && phone.showPhoto(raw, photos, write = !look.dryRun) if (completion?.short != true && !photo) return look.completed++"
        ))
        val decryptor = source("crypto/ContactDecryptor.kt")
        assertTrue(body(decryptor, "internal fun resignPlan(").contains("decrypted[place] = text"))
        assertTrue(body(decryptor, "internal fun legacyReading(").contains("decrypted[place] ?: openText(accountName, card) ?: return null"))
        // Show keeps nothing, which makes its look a dry run.
        assertTrue(body(pass, "suspend fun scan(").contains("val look = Look(from, dryRun = keep == null)"))
        assertTrue(body(pass, "private suspend fun show(").contains("val scan = scan(accountName, allContactIds(accountName))"))
        // A dry run answers and writes nothing.
        val phone = FakePhone().apply { downloadBy229(proton) }
        val before = phone.held()
        assertNotNull(LegacyPhoneCopies.repair(phone, 1L, proton.card, proton.trimmed, write = false))
        assertEquals(before, phone.held())
        assertNull(phone.mark)
    }

    @Test
    fun `no record is set back for a download any more, and what the provider writes is one step (R8C-REV-6, R8C-REV-14)`() {
        val adapter = source("contacts/ContactsSyncAdapter.kt")
        // A record at 0 whose download did not come through made the next phone edit one on both sides.
        assertFalse(code(adapter).contains("copy(lastModified = 0L)"))
        val glue = body(adapter, "private suspend fun resignLegacyCards(")
        assertTrue(glue, glue.contains("if (syncResult.stats.numIoExceptions == 0L) fillEmptyNumbers(parentAccountName, phone)"))
        val fill = body(adapter, "private suspend fun fillEmptyNumbers(")
        // Only the contacts a run takes count as tried: the rest of a long list waits for the next run, not for a restart.
        assertTrue(fill, fill.contains("phone.withEmptyNumbers().asSequence().filter { emptyNumbersTried.add(\"\$accountName|\$it\") } for (rawId in untried.take(MAX_FILLED_PER_RUN).toList())"))
        assertTrue(fill, fill.contains(
            "val completion = LegacyPhoneCopies.repairWithNames(phone, mapping, server, read.trimmedVCard()?.let(::parsedCard)) { contactSyncDao.upsert(it) } " +
                "if (completion?.short == true) filled++"
        ))
        // An update: Proton's copy as before the edit, the marks and the cleared edit together.
        val upload = body(adapter, "private suspend fun uploadModifiedContact(")
        assertTrue(upload, upload.indexOf("tally.phone = copyToSend(provider, account, rawContactId, ") in 0 until upload.indexOf("buildVCardFromAndroid("))
        assertTrue(code(adapter).contains(
            "PhoneCopyStore(provider, account).read(rawContactId).also { it.names = namesOf(nameMode, mapping) runNotes?.sending(rawContactId, it.digest) }"
        ))
        assertTrue(upload, upload.contains("recordAfterUpload(mapping, rawContactId, vCard, response.body(), tally.phone)"))
        assertTrue(code(adapter).contains("serverFn = phone.ownFn,"))
        assertTrue(upload, upload.contains("settleUpload(provider, account, rawContactId, tally.phone) editReachedProton("))
        // A create: the marks before it is sent, so that the cleared edit is the last write.
        assertTrue(upload, upload.contains("pendingCreateUid(provider, account, parentAccountName, rawContactId, vCard, tally.phone) ?: newContactUid()"))
        val uid = body(adapter, "private fun pendingCreateUid(")
        assertTrue(uid, uid.contains("put(ContactsContract.RawContacts.SYNC2, ContactsMapper.ROWS_VERSION) put(ContactsContract.RawContacts.SYNC3, shown.text())"))
        val store = source("contacts/PhoneCopy.kt")
        val settle = body(store, "fun settle(rawContactId: Long, phone: PhoneCopy): Boolean {")
        assertTrue(settle, settle.contains("phone.after?.let { put(RawContacts.SYNC3, it.text()) } if (settled.unchanged) put(RawContacts.DIRTY, 0) }"))
        assertTrue(settle, settle.contains("ContentValues(values).apply { if (completion != null) put(RawContacts.SYNC2, ContactsMapper.ROWS_VERSION) } write(rawContactId, emptyList(), completion, marked)"))
        val write = body(store, "private fun write(rawContactId: Long, before: List<ContentProviderOperation>, completion: LegacyPhoneCopies.Completion?, values: ContentValues) {")
        assertTrue(write, write.contains(".withExpectedCount(1)"))
        assertTrue(write, write.contains(
            ".withSelection( \"\${RawContacts.DELETED} = 0 AND \${RawContacts.ACCOUNT_NAME} = ? AND \${RawContacts.ACCOUNT_TYPE} = ?\", arrayOf(account.name, account.type) ) " +
                ".withValues(values).build() ) provider.applyBatch(ops)"
        ))
        // The sync an edit made meanwhile asked for is no echo of this one.
        val run = body(adapter, "private fun doPerformSync(")
        assertTrue(run, run.contains("val signature = localUploadSignature(account, provider, notes)"))
        assertTrue(body(adapter, "private fun keepLaterEdit(").contains("runNotes?.foundEdited(rawContactId)"))
    }

    @Test
    fun `its lines name contacts by their ids and give counts only`() {
        val account = "legacy-a@example.test"
        val line = LegacyPhoneCopies.lookLine(account, 3)
        assertTrue(line, line.startsWith("Contact copies from before 2.2.10: 3 contact(s) of $account "))
        val completion = FakePhone().apply { downloadBy229(proton) }.look(proton)!!
        assertEquals(
            "Contact copy from before 2.2.10: contact=c-1 (raw contact 7) made whole on the phone, ${completion.changes} value(s) (R7C-CUT-REPAIR, R7C-PO-BOX)",
            LegacyPhoneCopies.line("c-1", 7L, completion)
        )
        assertTrue(LegacyPhoneCopies.line("c-1", 7L, completion, dryRun = true).contains("shows less than Proton has"))
        // Email rows are typed as the others; one without a cut or a label asks for nothing.
        val email = ProtonCopy("BEGIN:VCARD\r\nVERSION:4.0\r\nFN:Sample Person\r\nitem1.EMAIL;TYPE=School:sample@example.test\r\nEND:VCARD", "BEGIN:VCARD\r\nVERSION:4.0\r\nEND:VCARD")
        val phone = FakePhone().apply { downloadBy229(email) }
        assertNotNull(phone.look(email))
        assertEquals(listOf("School"), phone.column(Email.CONTENT_ITEM_TYPE, Email.LABEL))
    }
}
