package me.proton.sync.contacts

import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Organization
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.Relation
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import me.proton.sync.contacts.FakePhone.Companion.NAMELESS
import me.proton.sync.contacts.FakePhone.Companion.addNote
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Where a contact's display name is on the phone is what its rows say, not the name mode of today (2.2.10,
 * R8E-NAME-MODE-LOSS): the Nickname name mode puts the display name of a contact without a structured one into the nickname
 * row, and once the user chose another mode the first upload of such a contact found no name on it and renamed it on Proton to
 * its email address, or to "Unknown"; its nickname was taken off as the borrowed one, so the name was gone. The upload that
 * goes before the mode's re-apply reads the rows by the layout they have. Through the app's own steps ([FakePhone], in which
 * a contact without a name goes up as [NAMELESS]). Made-up values only.
 */
class NameLayoutTest {

    private val name = "Proton Name"

    /** A contact Proton made from a mail exchange, with the address or, as a number was filed, without one. */
    private fun proton(email: Boolean) = ProtonCopy(
        listOfNotNull("BEGIN:VCARD", "VERSION:4.0", "FN:$name", "UID:proton-web-1234", "item1.EMAIL;PREF=1:someone@example.test".takeIf { email }, "END:VCARD").joinToString("\r\n"),
        listOf("BEGIN:VCARD", "VERSION:4.0", "NOTE:Kept", "END:VCARD").joinToString("\r\n")
    )

    private fun FakePhone.nicknames() = column(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME)

    /** The contact as a download of this version, or of 2.2.9 ([old]: without a record), left it under [mode]. */
    private fun downloaded(mode: ContactNameMode, copy: ProtonCopy, old: Boolean) =
        FakePhone(mode).apply { if (old) downloadBy229(copy) else download(copy) }

    @Test
    fun `a contact keeps its name on Proton whatever the mode was when it came down and is when its edit goes up`() {
        for (before in ContactNameMode.entries) for (after in ContactNameMode.entries) for (email in listOf(true, false)) for (old in listOf(true, false)) {
            val case = "$before, now $after, email $email, rows of 2.2.9 $old"
            val copy = proton(email)
            val phone = downloaded(before, copy, old)
            // Chosen in the settings; the re-apply rides the next sync, which the user's edit starts.
            phone.mode = after
            phone.add(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to "+12025550100")
            var sent = phone.upload(copy)
            assertEquals(case, listOf("FN:$name"), sent.lines("FN"))
            assertEquals(case, emptyList<String>(), sent.lines("NICKNAME"))
            assertEquals(case, listOf("+12025550100"), sent.card.telephoneNumbers.map { it.text })
            assertEquals(case, name, phone.recordedFn)
            // The mode still not applied (the pass was interrupted), and the next edit goes up.
            phone.addNote()
            sent = phone.upload(sent)
            assertEquals(case, listOf("FN:$name") to emptyList<String>(), sent.lines("FN") to sent.lines("NICKNAME"))
            // Then it is, and the phone shows the name where that mode puts it. (Out of a name row the fake phone's upload has
            // an empty N, which the app leaves out, stripInventedName.)
            if (before != ContactNameMode.NICKNAME) continue
            phone.download(sent)
            assertEquals(case, if (after == ContactNameMode.NICKNAME) listOf(name) else emptyList(), phone.nicknames())
        }
    }

    @Test
    fun `a name changed there before the mode was goes up as the name`() {
        for (old in listOf(true, false)) {
            val copy = proton(email = true)
            val phone = downloaded(ContactNameMode.NICKNAME, copy, old)
            phone.edit(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "New Name")
            phone.mode = ContactNameMode.GIVEN
            // The pass left the contact to its edit, so the mode is owed to it (ContactNameReapply): what tells it for rows of 2.2.9.
            phone.modeOwed = true
            val sent = phone.upload(copy)
            assertEquals("rows of 2.2.9 $old", listOf("FN:New Name") to emptyList<String>(), sent.lines("FN") to sent.lines("NICKNAME"))
        }
    }

    @Test
    fun `a nickname the user has beside the name, or instead of it, stays a nickname`() {
        // Beside the borrowed one, first or last: only the borrowed one is the name.
        for (old in listOf(true, false)) {
            val copy = proton(email = true)
            val phone = downloaded(ContactNameMode.NICKNAME, copy, old).apply { mode = ContactNameMode.FAMILY }
            phone.add(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "Buddy")
            if (!old) phone.rows.reverse()
            val sent = phone.upload(copy)
            assertEquals("rows of 2.2.9 $old", listOf("FN:$name", "NICKNAME:Buddy"), sent.lines("FN", "NICKNAME"))
        }
        // One Proton has, the name deleted on the phone: the contact has no name any more, under any mode but Nickname, whose
        // layout such rows are.
        for (copy in listOf(ProtonCopy.of("N:Person;Sample;;;", "NICKNAME:Al"), ProtonCopy.of("NICKNAME:Al", fn = "Al"))) for (old in listOf(true, false)) {
            val phone = downloaded(ContactNameMode.GIVEN, copy, old)
            phone.delete(StructuredName.CONTENT_ITEM_TYPE)
            phone.edit(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "Albert")
            assertEquals(listOf("FN:$NAMELESS", "NICKNAME:Albert"), phone.upload(copy).lines("FN", "NICKNAME"))
        }
    }

    @Test
    fun `a contact made under the Nickname mode has its name in the nickname row too`() {
        val phone = FakePhone(ContactNameMode.NICKNAME).apply { add(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "Al"); add(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to "+12025550100") }
        val made = phone.create()
        assertEquals(listOf("FN:Al"), made.lines("FN", "NICKNAME"))
        phone.mode = ContactNameMode.GIVEN
        phone.edit(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "Albert")
        assertEquals(listOf("FN:Albert"), phone.upload(made).lines("FN", "NICKNAME"))
        // Under another mode a nickname alone is one.
        val other = FakePhone().apply { add(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "Al") }
        val sent = other.create()
        assertEquals(listOf("FN:$NAMELESS", "NICKNAME:Al"), sent.lines("FN", "NICKNAME"))
        other.mode = ContactNameMode.GIVEN
        other.modeOwed = true
        other.addNote()
        assertEquals(listOf("FN:$NAMELESS", "NICKNAME:Al"), other.upload(sent).lines("FN", "NICKNAME"))
    }

    @Test
    fun `a display name 2-2-9 cut in the nickname row is known there at every edit (R8E-BORROWED-DIGEST)`() {
        // A phonetic name puts a name row beside the nickname row, so only the record of the upload says whose the nickname is.
        for (fn in listOf("Office of Samples\u00A0", "Office of the \r\n Samples")) {
            val copy = ProtonCopy(
                "BEGIN:VCARD\r\nVERSION:4.0\r\nFN:$fn\r\nUID:proton-web-1234\r\nEND:VCARD",
                "BEGIN:VCARD\r\nVERSION:4.0\r\nX-PHONETIC-FIRST-NAME:Of-fis\r\nEND:VCARD"
            )
            val whole = copy.card.formattedName.value
            for (phonetic in listOf(true, false)) {
                val phone = FakePhone(ContactNameMode.NICKNAME).apply { downloadBy229(copy) }
                if (!phonetic) phone.rows.removeAll { it.mimeType == StructuredName.CONTENT_ITEM_TYPE }
                assertFalse(whole in phone.nicknames())
                var sent = copy
                repeat(3) {
                    phone.addNote()
                    sent = phone.upload(sent)
                    assertEquals("edit ${it + 1}, phonetic $phonetic", emptyList<String>(), sent.lines("NICKNAME"))
                    assertEquals(listOf("FN:$whole"), sent.lines("FN"))
                    assertEquals("whole on the phone", listOf(whole), phone.nicknames())
                }
            }
        }
    }

    /** What only the phone has of a contact, as typed under 2.2.9, which never sent it: clean, and not on Proton. */
    private fun FakePhone.unsent() {
        edit(StructuredPostal.CONTENT_ITEM_TYPE, StructuredPostal.POBOX to "PO Box 9")
        add(Organization.CONTENT_ITEM_TYPE, Organization.COMPANY to "First Firm", Organization.TITLE to "Engineer")
        add(Relation.CONTENT_ITEM_TYPE, Relation.NAME to "Kin Person", Relation.TYPE to Relation.TYPE_CUSTOM, Relation.LABEL to "Mentor")
        dirty = false
    }

    private val nameKinds = setOf(StructuredName.CONTENT_ITEM_TYPE, Nickname.CONTENT_ITEM_TYPE)
    private fun FakePhone.nameRows() = rows.filter { it.mimeType in nameKinds }.map { row -> row.mimeType to row.columns.filterValues { !it.isNullOrEmpty() } }

    @Test
    fun `a new name mode writes the name alone, and what only the phone has of the contact stays (B-125)`() {
        for (before in ContactNameMode.entries) for (after in ContactNameMode.entries) for (old in listOf(true, false)) for (phonetic in listOf(true, false)) {
            val case = "$before, now $after, rows of 2.2.9 $old, phonetic $phonetic"
            val copy = ProtonCopy.of(*listOfNotNull("ADR;TYPE=home:;;Way 5;City;;;", "ORG:Second Firm", "NOTE:Kept", "X-PHONETIC-FIRST-NAME:Pro-ton".takeIf { phonetic }).toTypedArray(), fn = name)
            val phone = downloaded(before, copy, old).apply { unsent() }
            val others = phone.rows.filter { it.mimeType !in nameKinds }
            phone.mode = after
            phone.takeName(copy)
            // The name as a download under that mode writes it, and every other row the very same.
            assertEquals(case, FakePhone(after).apply { download(copy) }.nameRows(), phone.nameRows())
            assertEquals(case, others, phone.rows.filter { it.mimeType !in nameKinds })
            assertFalse(case, phone.dirty)
            // The next edit sends the name as Proton has it, whichever mode is chosen by then, and what only the phone had.
            phone.mode = before
            phone.modeOwed = true
            phone.addNote()
            val sent = phone.upload(copy)
            assertEquals(case, listOf("FN:$name") to emptyList<String>(), sent.lines("FN") to sent.lines("NICKNAME"))
            assertEquals(case, setOf("ORG:First Firm", "ORG:Second Firm"), sent.lines("ORG").toSet())
            assertTrue(case, sent.lines("ADR").single().contains("PO Box 9") && sent.lines("RELATED").single().contains("Mentor"))
        }
    }

    @Test
    fun `the name mode takes no nickname the user has, and no name a contact rule keeps from Proton (B-125)`() {
        for (before in ContactNameMode.entries) for (after in ContactNameMode.entries) for (old in listOf(true, false)) {
            val case = "$before, now $after, rows of 2.2.9 $old"
            // One Proton has, also where it is the display name; and one beside the name that never went up.
            for (copy in listOf(ProtonCopy.of("NICKNAME:Al", fn = name), ProtonCopy.of("NICKNAME:$name", fn = name), ProtonCopy.of("NOTE:Kept", fn = name))) {
                val phone = downloaded(before, copy, old)
                phone.add(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "Buddy")
                val typed = copy.card.nickname?.values.orEmpty() + "Buddy"
                phone.mode = after
                phone.takeName(copy)
                val borrowed = listOfNotNull(name.takeIf { after == ContactNameMode.NICKNAME && copy.card.nickname == null })
                assertEquals(case, (typed + borrowed).sorted(), phone.nicknames().map { it!! }.sorted())
                // And the name on Proton stays when the contact goes up later, for whatever other edit: the nickname row found first was sent for it.
                phone.addNote()
                assertEquals(case, listOf("FN:$name"), phone.upload(copy).lines("FN"))
            }
            // Typed on the phone and held back by a rule, which leaves the contact clean: Proton has no first and last name.
            val copy = proton(email = true)
            val held = downloaded(before, copy, old)
            if (before == ContactNameMode.NICKNAME) {
                if (old) continue // no record of 2.2.9 says that this row held the name
                held.edit(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "Jane Doe")
            } else held.edit(StructuredName.CONTENT_ITEM_TYPE, StructuredName.GIVEN_NAME to "Jane", StructuredName.FAMILY_NAME to "Doe", StructuredName.DISPLAY_NAME to "Jane Doe")
            val shown = held.nameRows()
            held.mode = after
            held.takeName(copy)
            assertEquals(case, shown, held.nameRows())
        }
    }

    @Test
    fun `a name the repair took off on Proton goes from the phone alone too (B-125)`() {
        for (mode in ContactNameMode.entries) for (old in listOf(true, false)) {
            fun copy(vararg name: String) = ProtonCopy.of(*name, "ADR;TYPE=home:;;Way 5;City;;;", "ORG:Second Firm", fn = "app@example.test")
            val phone = downloaded(mode, copy("N:test;app@example;;;"), old).apply { unsent() }
            assertEquals(listOf<String?>("test"), phone.column(StructuredName.CONTENT_ITEM_TYPE, StructuredName.FAMILY_NAME))
            val repaired = copy()
            phone.mapping = ContactNameRepair.recordAfterRepair(phone.mapping.copy(androidRawContactId = 1, lastModified = 1), "app@example.test", before = 1, after = 2)
            assertEquals(ContactNameRepair.STALE_NAME, phone.mapping.serverLabels)
            val others = phone.rows.filter { it.mimeType !in nameKinds }
            phone.takeName(repaired)
            assertEquals("$mode $old", FakePhone(mode).apply { download(repaired) }.nameRows(), phone.nameRows())
            assertEquals("$mode $old", others, phone.rows.filter { it.mimeType !in nameKinds })
        }
    }

    @Test
    fun `an edit saved while the name is written is no part of it`() {
        val copy = proton(email = true)
        val phone = downloaded(ContactNameMode.NICKNAME, copy, old = false)
        val before = phone.rows.toList()
        val name = PhoneFields.nameRewrite(before, copy.card, ContactNameMode.GIVEN, phone.record, phone.mapping)!!
        phone.mode = ContactNameMode.GIVEN
        phone.takeName(copy)
        assertTrue(name.isAllOf(before, phone.rows))
        assertFalse(name.isAllOf(before, phone.rows + DataRow(99, Phone.CONTENT_ITEM_TYPE, mapOf(Phone.NUMBER to "+12025550100"))))
        assertFalse(name.isAllOf(before, phone.rows.filter { it.mimeType != Note.CONTENT_ITEM_TYPE }))
        // In one step while no edit waits, with the record of where the name is, which goes for the rows written after it.
        val store = File("src/main/java/me/proton/sync/contacts/PhoneCopy.kt").readText().substringAfter("fun writeName(").substringBefore("private fun settleWrite(").replace(Regex("\\s+"), " ")
        assertTrue(store, store.contains("val ops = arrayListOf(ContactsMapper.stillClean(rawContactId, account))"))
        assertTrue(store, store.contains("put(RawContacts.SYNC3, name.recordWith(phone.record))"))
        assertTrue(store, store.contains("write(rawContactId, ops, inserts, shown)"))
    }

    @Test
    fun `the upload reads the names by the contact's rows, its record and the mode owed to it`() {
        fun code(path: String) = File("src/main/java/me/proton/sync/contacts/$path").readText().replace("\r\n", "\n")
            .lines().filterNot { line -> line.trim().let { it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") } }.joinToString(" ").replace(Regex("\\s+"), " ")
        val adapter = code("ContactsSyncAdapter.kt")
        val build = adapter.substringAfter("private fun buildVCardFromAndroid(").substringBefore(" private fun ")
        // Before the fallback to the email address, and by no mode of its own.
        assertTrue(build, build.indexOf("PhoneFields.takeNameFromNickname(vCard, phone)") in 0 until build.indexOf("vCard.emails.isNotEmpty() -> vCard.emails.first().value"))
        assertFalse(build, build.contains("nameMode"))
        val names = adapter.substringAfter("private fun namesOf(").substringBefore(" private ")
        assertTrue(names, names.contains("nicknameMode = nameMode == ContactNameMode.NICKNAME, modeOwed = mapping != null && ContactNameReapply.isOwed("))
        assertTrue(names, names.contains("mapping = mapping,"))
        assertTrue(adapter.contains("copyToSend(provider, account, rawContactId, nameMode, mapping)"))
        assertTrue(adapter.contains("phone.names = namesOf(nameMode, existing)"))
        // A new contact's record says where its name was as well.
        assertTrue(adapter.contains("ShownFields.ofCreate(vCard, PhoneCopy.digestOf(phone.rows), phone.photoRows, phone.borrowed)"))
        // The contacts a pass left are the ones it is owed to, settled before the run's upload.
        val prefs = FakePrefs()
        ContactNameReapply.store(prefs, "work", setOf("c1"))
        assertEquals(listOf(true, false), listOf("c1", "c2").map { ContactNameReapply.isOwed(prefs, "work", it) })
        assertFalse(ContactNameReapply.isOwed(prefs, "home", "c1"))
        val perform = adapter.substringAfter("private suspend fun performContactsSync(").substringBefore(" private ")
        assertTrue(perform, perform.indexOf("settleNameModeReapply(") in 0 until perform.indexOf("uploadDirtyContacts("))
    }
}
