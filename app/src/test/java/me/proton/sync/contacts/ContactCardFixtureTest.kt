package me.proton.sync.contacts

import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * The debug fixture's phone-edit (contact-fixture <account> phone-edit, 2.2.10): it added a Note row to each phone fixture
 * at every run, so two runs left two NOTE lines on Proton. Now it sets the contact's note and adds one only when there is
 * none, and removes the notes earlier runs added. Made-up row ids only.
 */
class ContactCardFixtureTest {

    private val edit = ContactCardFixture.EDIT_NOTE

    @Test
    fun `a contact without a note gets one`() {
        val plan = ContactCardFixture.noteEditPlan(emptyList())
        assertNull(plan.update)
        assertEquals(emptyList<Long>(), plan.remove)
    }

    @Test
    fun `a contact's own note is the one set, a second run sets it again`() {
        assertEquals(7L, ContactCardFixture.noteEditPlan(listOf(7L to "A note of its own")).update)
        assertEquals(7L, ContactCardFixture.noteEditPlan(listOf(7L to edit)).update)
        assertEquals(emptyList<Long>(), ContactCardFixture.noteEditPlan(listOf(7L to edit)).remove)
        assertEquals(7L, ContactCardFixture.noteEditPlan(listOf(7L to null)).update)
    }

    @Test
    fun `the notes earlier runs added go, and the one they wrote is the one set`() {
        // Two earlier runs: two of its notes; a contact with a note of its own keeps it beside the fixture's one.
        val twice = ContactCardFixture.noteEditPlan(listOf(3L to edit, 4L to edit))
        assertEquals(3L, twice.update)
        assertEquals(listOf(4L), twice.remove)
        val beside = ContactCardFixture.noteEditPlan(listOf(1L to "A note of its own", 3L to edit, 4L to edit))
        assertEquals(3L, beside.update)
        assertEquals(listOf(4L), beside.remove)
    }

    @Test
    fun `the show report spells out a no-break space, so a name's can be seen in the log`() {
        assertEquals("FN:Sync fixture B-100 pin legacy\\u00A0", ContactCardFixture.visible("FN:Sync fixture B-100 pin legacy\u00A0"))
        assertEquals("plain spaces stay", ContactCardFixture.visible("plain spaces stay"))
        // A line of a card whole, folded or not; a photo by its length and a digest, whichever way its comma is written.
        fun report(vararg lines: String) = me.proton.sync.crypto.VCardLines.read(lines.joinToString("\r\n")).map { ContactCardFixture.reportLine(it) }
        assertEquals(listOf("NOTE:Fixture note folded after a space continued", "item1.X-LABEL:a\\u00A0"), report("NOTE:Fixture note folded after a space ", " continued", "item1.X-LABEL:a\u00A0"))
        val (web, own) = report("PHOTO;PREF=1:data:image/jpeg;base64,/9j/4AAQ", "PHOTO;PREF=1:data:image/jpeg;base64\\,/9j/", " 4AAQ")
        assertEquals(web, own)
        assertTrue(web, Regex("PHOTO;PREF=1:data:image/jpeg;base64,/\\.\\.\\. 31 characters, digest [0-9a-f]{10}").matches(web))
        assertEquals("a\\u0009b", ContactCardFixture.visible("a\tb"))
    }

    @Test
    fun `the show report says how the phone's sync record stands to Proton's modify time`() {
        // 2.2.10 (ContactRecordTimes): an upload of 2.2.9 left it behind or ahead of Proton's by the phone's clock.
        assertEquals("modify time 2000, the phone's sync record the same", ContactCardFixture.recordLine(2_000L, 2_000L))
        assertEquals("modify time 2000, the phone's sync record 360 s behind it", ContactCardFixture.recordLine(2_000L, 1_640L))
        assertEquals("modify time 2000, the phone's sync record 360 s ahead of it", ContactCardFixture.recordLine(2_000L, 2_360L))
        assertEquals("modify time 2000, the phone's sync record none", ContactCardFixture.recordLine(2_000L, null))
        // What record-ahead leaves is a record the next sync looks at again.
        assertTrue(ContactRecordTimes.aheadOfProton(2_000L + ContactCardFixture.RECORD_AHEAD_S, 2_000L))
    }

    @Test
    fun `the fixture's modes for the names and the labels are offered by the script, and write as a user does`() {
        val source = File("src/main/java/me/proton/sync/contacts/ContactCardFixture.kt").readText().replace("\r\n", "\n")
        assertTrue(source.contains("\"name-mode\" -> setNameMode(context, account, shape)"))
        val labels = source.substringAfter("private fun setLabels(").substringBefore("\n    }\n").replace(Regex("\\s+"), " ")
        // The label of a date stays in its row, as AOSP's contacts app leaves it.
        assertTrue(labels, labels.contains("if (mime != Event.CONTENT_ITEM_TYPE) putNull(Data.DATA3)"))
        assertTrue(labels, !labels.contains("asCallerSyncAdapter"))
        val script = File("../tools/debug/sync-debug.sh")
        assumeTrue("tools/debug/sync-debug.sh is not here (a source snapshot)", script.exists())
        val text = script.readText()
        for (mode in ContactNameMode.entries) assertTrue("$mode", Regex("name-mode\\) case \"[^\"]*\" in [a-z|]*${mode.name.lowercase()}").containsMatchIn(text))
        assertTrue(text.contains("phone-label) case \"\${4:-}\" in \"\"|comma|manager|other) ;;"))
        // What the fixture makes on Proton, each shape offered by the script.
        val shapes = Regex("\n            ((?:\"[a-z-]+\"(?:, )?)+) ->").findAll(source.substringAfter("private suspend fun createOnProton(").substringBefore("\n    }\n"))
            .flatMap { Regex("[a-z-]+").findAll(it.groupValues[1]).map { shape -> shape.value } }.toSet()
        assertTrue("$shapes", shapes.containsAll(listOf("tel-uri", "resign-foreign", "photos", "imported")))
        for (shape in shapes) assertTrue(shape, Regex("proton\\) case \"[^\"]*\" in ([a-z|-]*\\|)?$shape[|)]").containsMatchIn(text))
    }

    @Test
    fun `the imported contact holds what Proton web makes of an iCloud file`() {
        val source = File("src/main/java/me/proton/sync/contacts/ContactCardFixture.kt").readText().replace("\r\n", "\n")
        val lines = Regex("\"((?:ITEM\\d\\.ADR|KIND)(?:[^\"\\\\]|\\\\.)*)\"").findAll(source.substringAfter("\"imported\" -> listOf(").substringBefore("\n            )"))
            .map { it.groupValues[1].replace("\\\"", "\"").replace("\\\\", "\\") }.toList()
        val proton = ProtonCopy.of(*lines.toTypedArray())
        val card = proton.card
        assertEquals(listOf(true, true, true), card.addresses.map { WebAddress.isList(it) })
        assertEquals(listOf("Fixture Street 1\nRear House", "Fixture Way 2, Floor 3", "Fixture Lane 3; Rear; Left"), card.addresses.map { it.streetAddress })
        assertEquals(listOf("Sampletown", "Sampletown", "Sampletown"), card.addresses.map { it.locality })
        assertEquals("org", card.kind.value)
        // What the look's line counts of it on rows 2.2.9 left (CON-T18), which phone-old-rows writes.
        val phone = FakePhone().apply { downloadBy229(proton) }
        assertEquals(listOf(null, null, " Left"), phone.column(StructuredPostal.CONTENT_ITEM_TYPE, StructuredPostal.STREET))
        assertEquals("the third alone is of the type Other", listOf("1", "2", "3"), phone.column(StructuredPostal.CONTENT_ITEM_TYPE, StructuredPostal.TYPE))
        assertTrue(source.substringAfter("private fun oldRows(").substringBefore("\n    }\n").contains("put(StructuredPostal.STREET, \" Left\") }, \"\$rowsOf AND \${StructuredPostal.TYPE} = '\${StructuredPostal.TYPE_OTHER}'\""))
        assertEquals(13, phone.look(proton)!!.changes)
    }

    @Test
    fun `phone-edit writes through the plan, as a contacts app edits a note`() {
        val source = File("src/main/java/me/proton/sync/contacts/ContactCardFixture.kt").readText().replace("\r\n", "\n")
        val body = source.substringAfter("private fun editOnPhone(").substringBefore("\n    }\n")
            .lines().joinToString(" ").replace(Regex("\\s+"), " ")
        assertTrue(body, body.contains("val plan = noteEditPlan(notes)"))
        assertTrue(body, body.contains("resolver.update(ContentUris.withAppendedId(Data.CONTENT_URI, plan.update), note, null, null)"))
        assertTrue(body, body.contains("plan.remove.forEach { resolver.delete(ContentUris.withAppendedId(Data.CONTENT_URI, it), null, null) }"))
        // The plain URIs, not the sync adapter's: the contact is marked as edited, so the next sync uploads it.
        assertTrue(body, !body.contains("asCallerSyncAdapter"))
        assertEquals(body, 1, Regex("resolver\\.insert\\(").findAll(body).count())
    }
}
