package me.proton.sync.contacts

import me.proton.sync.api.models.ContactMeta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A contact edited on the phone and deleted there before a sync, minutes into its list of edits, comes to it (2.2.10): the
 * provider hides the rows of a deleted contact at once, so through 2.2.9 its card was built from none, said "Unknown" and
 * nothing else, and emptied the contact on Proton, or created one of that name. The sync Android starts for the deletion was
 * skipped as an echo of that run, so on Manual only that lasted until the user synced. Nothing is sent for such a contact now
 * (ContactsSyncAdapter.nothingToSend), and its deletion goes with that sync. Made-up values only.
 */
class DeletedMeanwhileTest {

    /** The checks a run makes before it sends a card: 2.2.9's none, one for the deletion alone as the card is about to be built, and 2.2.10's. */
    private enum class Checks { NONE, DELETION_ONLY, NOW }

    /** One edited contact on the phone, as the provider shows it, and Proton's copy of it, null for none. */
    private class Story(val checks: Checks, var proton: String?) {
        val rows = listOf("name", "number")
        var deleted = false
        var dirty = true
        private var signedDirty: Boolean? = null

        private fun visible() = if (deleted) emptyList() else rows
        private fun card(from: List<String>) = if (from.isEmpty()) "Unknown" else from.joinToString()

        /** One run's upload of it. The user deletes it just before the step [deletedBefore]: 0 the marks, 1 the rows, 2 the card's, 3 the last look, 4 the update, 5 the step after it. */
        fun sync(deletedBefore: Int) {
            fun step(n: Int) { if (n == deletedBefore && !deleted) { deleted = true; dirty = true } }
            val notes = ContactsRunNotes(listOf(ContactMeta(id = "c1", name = "n", uid = "u", size = 1, createTime = 1, modifyTime = 1, labelIds = null)))
            val found = dirty
            notes.uploading(if (found) listOf(1L) else emptyList())
            if (found && deleted) {
                proton = null
                dirty = false
            } else if (found) {
                step(0)
                val marked = deleted
                step(1)
                val copy = visible()
                notes.sending(1, copy.toString())
                step(2)
                val card = card(visible())
                val noRows = visible().isEmpty()
                step(3)
                val left = when (checks) {
                    Checks.NONE -> false
                    Checks.DELETION_ONLY -> marked
                    Checks.NOW -> deleted || noRows
                }
                if (left) notes.foundEdited(1) else {
                    step(4)
                    proton = card
                    step(5)
                    // Cleared where the rows are as they were sent, and never a deletion's (PhoneCopyStore.settle).
                    if (visible() != copy) notes.foundEdited(1)
                    if (visible() == copy && !deleted) dirty = false
                }
            }
            val edited = notes.leavesEdit(if (dirty) listOf(1L) else emptyList()) { _, sent -> sent != null && sent != visible().toString() }
            signedDirty = if (checks != Checks.NONE && edited) null else dirty
        }

        /** The sync Android starts for the deletion, less than half a minute after that run was over. */
        fun followUp() { if (signedDirty != dirty) sync(NEVER) }
    }

    @Test
    fun `whenever it was deleted, Proton keeps the contact as it was or as it was edited, and then loses it`() {
        for (before in listOf("before the edit", null)) for (moment in 0..5) {
            val story = Story(Checks.NOW, before).apply { sync(moment) }
            // The edit goes up where the contact was there until its card was on its way.
            assertEquals("deleted before step $moment", if (moment < 4) before else "name, number", story.proton)
            story.followUp()
            assertNull("deleted before step $moment", story.proton)
            assertFalse(story.dirty)
        }
        // Not deleted at all: sent, and nothing left for a sync to do.
        val kept = Story(Checks.NOW, "before the edit").apply { sync(NEVER) }
        assertEquals("name, number" to false, kept.proton to kept.dirty)
    }

    @Test
    fun `through 2_2_9 it emptied Proton's contact, and a look at the deletion alone leaves the moment between two reads`() {
        val emptied = (0..5).filter { Story(Checks.NONE, "before the edit").apply { sync(it) }.proton == "Unknown" }
        assertEquals(listOf(0, 1, 2), emptied)
        // Its rows were gone as they were read, so they were the same as ones sent: the run signed the deletion off.
        val old = Story(Checks.NONE, null).apply { sync(0); followUp() }
        assertEquals("a new one of that name, until the user synced", "Unknown", old.proton)
        assertEquals(listOf(1, 2), (0..5).filter { Story(Checks.DELETION_ONLY, "before the edit").apply { sync(it) }.proton == "Unknown" })
    }

    // ---- Where it is wired ------------------------------------------------------------------------------------------

    private fun source(name: String) = File("src/main/java/me/proton/sync/contacts/$name.kt").readText().replace("\r\n", "\n")

    private fun body(text: String, signature: String): String {
        assertTrue("$signature not found", text.contains(signature))
        return text.substringAfter(signature).substringBefore("\n    }\n").lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }.joinToString(" ").replace(Regex("\\s+"), " ")
    }

    @Test
    fun `the check comes once every row was read, and before anything is made, sent or cleared for the contact`() {
        val adapter = source("ContactsSyncAdapter")
        val upload = body(adapter, "private suspend fun uploadModifiedContact(")
        val leave = "if (nothingToSend(provider, account, rawContactId, vCard, tally.phone) || vCard == null) {"
        val check = upload.indexOf(leave)
        assertTrue(upload, upload.indexOf("buildVCardFromAndroid(") in 0 until check)
        for (later in listOf("filterSession.uploadVerdict(", "clearContactDirtyFlag(", "pendingCreateUid(", "createMissingLabels(", "encryptContactCards(", "sendUpdate(", "pendingCreates.add("))
            assertTrue(later, upload.indexOf(later) > check)
        // Left as it is: its flag stays, an edit's of a contact whose rows could not be read included, which was cleared through 2.2.9.
        val left = upload.substring(check).substringBefore("return }")
        assertTrue(left, left.contains("syncResult.stats.numSkippedEntries++"))
        val meanwhile = body(adapter, "private fun nothingToSend(")
        assertFalse(left + meanwhile, (left + meanwhile).contains("clearContactDirtyFlag"))
        assertTrue(meanwhile, meanwhile.contains("val deleted = PhoneCopyStore(provider, account).isDeleted(rawContactId) if (card != null && !deleted && !phone.noRows) return false if (deleted || card == null || phone.rows == null) runNotes?.foundEdited(rawContactId)"))
        // Whether the card is built from any row is told by its own read of them, not by the one before it.
        val build = body(adapter, "private fun buildVCardFromAndroid(")
        assertTrue(build, build.contains(") ?: return null phone.noRows = cursor.count == 0"))
        assertTrue(body(source("PhoneCopy"), "private fun marks(rawContactId: Long): Marks? = try {").contains("val deleted = c.getInt(3) != 0 Marks("))
        assertTrue(source("PhoneCopy").contains("fun isDeleted(rawContactId: Long): Boolean = marks(rawContactId)?.deleted == true"))
        // A contact recorded ahead whose rows are gone from the phone still lacks all of Proton's, and comes down again.
        val holds = body(adapter, "private fun phoneHoldsAll(")
        assertTrue(holds, holds.contains("if (phone.rows == null || upload == null) throw android.os.RemoteException("))
        assertFalse(holds, holds.contains("noRows"))
    }

    private companion object {
        const val NEVER = -1
    }
}
