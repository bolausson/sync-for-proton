package me.proton.sync.contacts

import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName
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
