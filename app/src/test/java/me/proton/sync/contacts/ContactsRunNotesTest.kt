package me.proton.sync.contacts

import me.proton.sync.api.models.ContactMeta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * An edit the user makes on the phone while a contacts sync works on that contact (2.2.10, round 10): through 2.2.9 one
 * made while its upload ran lost its DIRTY flag with the version that went up, so it never reached Proton, and one made
 * while its download was fetched was written over by Proton's version. Both are kept now (what tells the first from the edit
 * that was sent is PhoneCopy's, LegacyPhoneCopiesTest), and the sync Android starts for the edit is not skipped as an echo
 * of the run it was made in ([ContactsRunNotes]). Made-up ids only.
 */
class ContactsRunNotesTest {

    private fun header(id: String, modifyTime: Long) =
        ContactMeta(id = id, name = "n", uid = "u", size = 1, createTime = 1, modifyTime = modifyTime, labelIds = null)

    private fun notes(vararg headers: ContactMeta) = ContactsRunNotes(headers.toList())

    @Test
    fun `it gives Proton's modify time of a contact this run listed, and tells a later version from that one`() {
        val notes = notes(header("c1", 100), header("c2", 200))
        assertEquals(200L, notes.modifyTimeOf("c2"))
        assertNull(notes.modifyTimeOf("gone"))
        // Read again as its edit goes up (R10-REV-1): the listed version, one changed since, one this run did not list.
        assertFalse(notes.changedSinceListed("c2", 200))
        assertTrue(notes.changedSinceListed("c2", 201))
        assertFalse("an answer without a time says nothing", notes.changedSinceListed("c2", 0))
        assertFalse(notes.changedSinceListed("gone", 201))
    }

    @Test
    fun `it knows which contacts the user was asked about`() {
        val notes = ContactsRunNotes(listOf(header("c1", 100)), asked = setOf("c1"))
        assertTrue(notes.askedAbout("c1"))
        assertFalse(notes.askedAbout("c2"))
        assertFalse(notes(header("c1", 100)).askedAbout("c1"))
    }

    @Test
    fun `it knows the contacts edited while the run worked on them, and no others`() {
        val notes = notes()
        notes.foundEdited(2)
        assertTrue(notes.editedMeanwhile(2))
        assertFalse(notes.editedMeanwhile(1))
    }

    /** What each contact's rows hold when the run is over, as PhoneCopyStore.changedSince compares it: null for unreadable ones. */
    private fun rowsHold(vararg now: Pair<Long, String?>): (Long, String?) -> Boolean =
        { id, copy -> now.toMap()[id].let { copy != null && it != null && it != copy } }

    @Test
    fun `a run leaves an edit behind when it was made on a contact it worked on, or after its upload had looked`() {
        val notes = notes()
        val rows = rowsHold()
        // The upload has not looked (held this run, or not reached): nothing is known of what is dirty.
        assertFalse(notes.leavesEdit(listOf(1, 2), rows))
        notes.uploading(listOf(1, 2))
        // Left so on purpose: a collision waiting for its answer, an edit Proton refused.
        assertFalse(notes.leavesEdit(listOf(1, 2), rows))
        assertFalse(notes.leavesEdit(emptyList(), rows))
        assertTrue("made after the upload had looked", notes.leavesEdit(listOf(1, 3), rows))
        notes.foundEdited(2)
        assertTrue("made while its download was fetched, or while its upload ran", notes.leavesEdit(listOf(2), rows))
        assertFalse("sent since", notes.leavesEdit(listOf(1), rows))
    }

    @Test
    fun `and when a contact the upload took holds something else than it did then, whatever became of the upload (R10-REV-7)`() {
        val notes = notes()
        notes.uploading(listOf(1, 2, 3, 4))
        for (id in 1L..3L) notes.sending(id, "copy $id")
        notes.sending(4, null)
        assertEquals("copy 2", notes.sentCopy(2))
        assertNull(notes.sentCopy(4))
        assertNull("not taken: held for a collision, say", notes.sentCopy(5))
        // Refused and left as it was; marked by the provider after it had gone through: the same rows either way.
        assertFalse(notes.leavesEdit(listOf(1, 2), rowsHold(1L to "copy 1", 2L to "copy 2")))
        assertTrue("corrected after Proton had refused it", notes.leavesEdit(listOf(1, 2), rowsHold(1L to "copy 1", 2L to "corrected")))
        assertFalse("not dirty any more", notes.leavesEdit(listOf(1), rowsHold(1L to "copy 1", 2L to "corrected")))
        // Rows that could not be read, then or now, tell nothing.
        assertFalse(notes.leavesEdit(listOf(3, 4), rowsHold(3L to null, 4L to "copy 4")))
    }

    @Test
    fun `it keeps what the download left in each contact, none for one edited before that was done`() {
        val notes = notes()
        notes.downloaded(1, PhoneCopyStore.Downloaded(edited = false, copy = "copy 1"))
        notes.downloaded(2, PhoneCopyStore.Downloaded(edited = true, copy = null))
        assertEquals("copy 1", notes.downloadLeft(1)?.copy)
        assertNull(notes.downloadLeft(2)?.copy)
        assertFalse("nothing to compare: taken for edited", notes.downloadLeft(2)!!.isLeft(emptyList()))
        assertNull(notes.downloadLeft(3))
    }

    // ---- Replayed sync after sync -----------------------------------------------------------------------------------

    /**
     * One contact on the phone and on Proton, as the adapter's steps treat it: text for its content, a version that every
     * write of its row raises, and its record. [keeps]: 2.2.10's rules; without them, 2.2.9's.
     */
    private inner class Phone(val keeps: Boolean) {
        var phone = "one"
        var version = 1
        var dirty = false
        var proton = "one"
        var protonTime = 100L
        var recorded = 100L
        var asked = false
        /** What the last run signed off as left on purpose, and whether it finished: a sync just after it then is an echo. */
        private var signedDirty: Boolean? = null

        fun editOnPhone(text: String) { phone = text; version++; dirty = true }
        fun editOnProton(text: String) { proton = text; protonTime += 10 }

        /** The sync Android starts for an edit, half a minute after it and less than that after the last run. */
        fun followUp() { if (signedDirty != dirty) sync() }

        /**
         * [ruleHolds]: a contact rule excludes it, and its question waits, so nothing is fetched for it. [fetchFails]: Proton
         * answered its read with an error. [whileUploading]: before the upload reads Proton's copy, which its card is built on.
         * [whileFinishing]: once its rows are written, while its photo is stored. [resync]: under a Remote to Local full
         * re-sync, which settles what it downloaded once [restOfTheBook] is down too. [refused]: Proton refuses the update;
         * [lateInTheRun]: after that.
         */
        fun sync(
            whileFetching: () -> Unit = {}, whileSending: () -> Unit = {}, afterUploadLooked: () -> Unit = {},
            whileUploading: () -> Unit = {}, fetchFails: Boolean = false, ruleHolds: Boolean = false,
            whileFinishing: () -> Unit = {}, resync: Boolean = false, restOfTheBook: () -> Unit = {},
            refused: Boolean = false, lateInTheRun: () -> Unit = {},
        ) {
            val listed = protonTime
            val dirtyAtStart = dirty
            asked = recorded < listed && dirtyAtStart
            val notes = ContactsRunNotes(listOf(header("c1", listed)), asked = if (asked) setOf("c1") else emptySet())
            // Through 2.2.9 a collision alone held the upload; now every version of Proton's this run did not write does.
            var held = if (keeps) recorded < listed else asked
            if (recorded < listed && !asked) {
                val fetched = proton to listed
                whileFetching()
                if (keeps && dirty) notes.foundEdited(1) else if (!fetchFails && !ruleHolds) {
                    phone = fetched.first; version++; recorded = fetched.second
                    held = false
                    val left = version
                    whileFinishing()
                    val edited = keeps && version != left
                    if (edited) notes.foundEdited(1) else dirty = false
                    notes.downloaded(1, PhoneCopyStore.Downloaded(edited, if (edited) null else "$version"))
                }
            }
            restOfTheBook()
            if (resync && dirty && !dirtyAtStart && (!keeps || notes.downloadLeft(1)?.copy == "$version")) dirty = false
            val found = dirty
            notes.uploading(if (found) listOf(1L) else emptyList())
            afterUploadLooked()
            if (found && held && !notes.askedAbout("c1")) notes.foundEdited(1)
            if (found && !held) {
                val card = phone
                val sent = version
                notes.sending(1, "$sent")
                whileUploading()
                if (keeps && notes.changedSinceListed("c1", protonTime)) notes.foundEdited(1) else {
                    whileSending()
                    if (!refused) {
                        proton = card; protonTime += 10; recorded = protonTime
                        if (!keeps || version == sent) dirty = false else notes.foundEdited(1)
                    }
                }
            }
            lateInTheRun()
            val left = if (dirty) listOf(1L) else emptyList()
            signedDirty = if (keeps && notes.leavesEdit(left) { _, copy -> copy != null && copy != "$version" }) null else dirty
        }
    }

    @Test
    fun `an edit made while its contact goes up is sent by the next sync`() {
        val phone = Phone(keeps = true)
        phone.editOnPhone("two")
        phone.sync(whileSending = { phone.editOnPhone("three") })
        assertEquals("two", phone.proton)
        assertTrue(phone.dirty)
        phone.followUp()
        assertEquals("three", phone.proton)
        assertFalse(phone.dirty)

        // Through 2.2.9 it stayed on the phone alone, until Proton's next change replaced it there.
        val old = Phone(keeps = false)
        old.editOnPhone("two")
        old.sync(whileSending = { old.editOnPhone("three") })
        old.followUp()
        old.sync()
        assertEquals("two" to "three", old.proton to old.phone)
        old.editOnProton("four")
        old.sync()
        assertEquals("four", old.phone)
    }

    @Test
    fun `an edit made while Proton's version is fetched is kept, and asked about`() {
        val phone = Phone(keeps = true)
        phone.editOnProton("two")
        phone.sync(whileFetching = { phone.editOnPhone("three") })
        assertEquals("neither version replaced the other", "two" to "three", phone.proton to phone.phone)
        assertFalse(phone.asked)
        phone.followUp()
        assertTrue("changed on both sides", phone.asked)
        assertEquals("two" to "three", phone.proton to phone.phone)

        val old = Phone(keeps = false)
        old.editOnProton("two")
        old.sync(whileFetching = { old.editOnPhone("three") })
        assertEquals("lost without a word", "two" to "two", old.proton to old.phone)
        assertFalse(old.dirty)
    }

    @Test
    fun `an edit made meanwhile never replaces a version of Proton's the run did not take (R10-REV-1)`() {
        // Its read answered HTTP 500; or a contact rule's question holds it, with Proton's newer version not taken on purpose.
        for (held in listOf<Phone.(() -> Unit) -> Unit>({ edit -> sync(whileFetching = edit, fetchFails = true) }, { edit -> sync(whileFetching = edit, ruleHolds = true) })) {
            val phone = Phone(keeps = true)
            phone.editOnProton("two")
            phone.held { phone.editOnPhone("three") }
            assertEquals("neither version replaced the other", "two" to "three", phone.proton to phone.phone)
            assertTrue(phone.dirty)
            phone.followUp()
            assertTrue("changed on both sides", phone.asked)
            assertEquals("two" to "three", phone.proton to phone.phone)

            val old = Phone(keeps = false)
            old.editOnProton("two")
            old.held { old.editOnPhone("three") }
            assertEquals("Proton's change was gone without a question", "three" to "three", old.proton to old.phone)
        }
        // Not edited: tried again by the next sync, as before.
        val clean = Phone(keeps = true)
        clean.editOnProton("two")
        clean.sync(fetchFails = true)
        clean.sync()
        assertEquals("two" to false, clean.phone to clean.dirty)
    }

    @Test
    fun `a change on Proton after the run listed the contact is asked about, not replaced (R10-REV-1)`() {
        // Minutes into a Local to Remote upload of many contacts, say.
        val phone = Phone(keeps = true)
        phone.editOnPhone("two")
        phone.sync(whileUploading = { phone.editOnProton("three") })
        assertEquals("three" to "two", phone.proton to phone.phone)
        assertTrue(phone.dirty)
        assertFalse(phone.asked)
        phone.followUp()
        assertTrue(phone.asked)
        assertEquals("three" to "two", phone.proton to phone.phone)

        val old = Phone(keeps = false)
        old.editOnPhone("two")
        old.sync(whileUploading = { old.editOnProton("three") })
        assertEquals("two", old.proton)
    }

    @Test
    fun `an edit saved while a download is finished goes up, where its flag went with the photo's (R10-REV-3)`() {
        val phone = Phone(keeps = true)
        phone.editOnProton("two")
        phone.sync(whileFinishing = { phone.editOnPhone("three") })
        assertEquals("the phone had taken Proton's version, so nothing is asked", "three" to false, phone.proton to phone.dirty)

        val old = Phone(keeps = false)
        old.editOnProton("two")
        old.sync(whileFinishing = { old.editOnPhone("three") })
        old.followUp()
        old.sync()
        assertEquals("on this phone alone, until Proton's next change", "two" to "three", old.proton to old.phone)
    }

    @Test
    fun `an edit made during a Remote to Local re-sync goes up, the provider's own marks do not (R10-REV-2)`() {
        val phone = Phone(keeps = true)
        phone.editOnProton("two")
        phone.sync(resync = true, restOfTheBook = { phone.editOnPhone("three") })
        assertEquals("three" to false, phone.proton to phone.dirty)
        // Saved while its photo was stored, before the settle: the same.
        phone.editOnProton("four")
        phone.sync(resync = true, whileFinishing = { phone.editOnPhone("five") })
        assertEquals("five", phone.proton)
        // The provider marks what the download wrote: settled, nothing goes up.
        phone.editOnProton("six")
        val before = phone.protonTime
        phone.sync(resync = true, restOfTheBook = { phone.dirty = true })
        assertEquals(before to false, phone.protonTime to phone.dirty)

        val old = Phone(keeps = false)
        old.editOnProton("two")
        old.sync(resync = true, restOfTheBook = { old.editOnPhone("three") })
        assertEquals("signed off unsent", "two" to false, old.proton to old.dirty)
        assertEquals("three", old.phone)
    }

    @Test
    fun `an edit Proton refused, corrected before the run is over, goes up with the sync Android starts (R10-REV-7)`() {
        val phone = Phone(keeps = true)
        phone.editOnPhone("refused")
        phone.sync(refused = true, lateInTheRun = { phone.editOnPhone("corrected") })
        phone.followUp()
        assertEquals("corrected", phone.proton)
        // Left as it was, it is an echo's: nothing to send that is not refused again.
        phone.editOnPhone("refused")
        phone.sync(refused = true)
        phone.followUp()
        assertEquals("corrected", phone.proton)
        phone.sync()
        // Edited again after it had gone through: the flag is set as at the upload's look, and that edit goes up too.
        phone.editOnPhone("sent")
        phone.sync(lateInTheRun = { phone.editOnPhone("later") })
        phone.followUp()
        assertEquals("later", phone.proton)

        val old = Phone(keeps = false)
        old.editOnPhone("refused")
        old.sync(refused = true, lateInTheRun = { old.editOnPhone("corrected") })
        old.followUp()
        assertEquals("one", old.proton)
    }

    @Test
    fun `an edit made late in a run goes up with the sync Android starts for it`() {
        val phone = Phone(keeps = true)
        phone.sync(afterUploadLooked = { phone.editOnPhone("two") })
        assertEquals("one", phone.proton)
        phone.followUp()
        assertEquals("two", phone.proton)

        // Through 2.2.9 that sync was taken for the echo of the run, and the edit waited for the next scheduled one.
        val old = Phone(keeps = false)
        old.sync(afterUploadLooked = { old.editOnPhone("two") })
        old.followUp()
        assertEquals("one", old.proton)
        old.sync()
        assertEquals("two", old.proton)
    }

    // ---- Where it is wired ------------------------------------------------------------------------------------------

    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    private val adapter = File("src/main/java/me/proton/sync/contacts/ContactsSyncAdapter.kt").readText().replace("\r\n", "\n")

    private fun body(signature: String): String {
        assertTrue("$signature not found", adapter.contains(signature))
        return squash(code(adapter.substringAfter(signature).substringBefore("\n    }\n")))
    }

    @Test
    fun `an edit found while its contact went up, by an update or a create, is one the run leaves`() {
        for (settle in listOf("private fun settleUpload(", "private fun createdOnProton(")) {
            val text = body(settle)
            assertTrue(text, text.contains("PhoneCopyStore(provider, account).settle"))
            assertTrue(text, text.contains(") keepLaterEdit(rawContactId)"))
        }
        assertTrue(body("private fun keepLaterEdit(").contains("runNotes?.foundEdited(rawContactId)"))
        // Plain functions, off the upload's suspend functions (the ART limits).
        for (name in listOf(
            "settleUpload", "createdOnProton", "keepLaterEdit", "leaveToItsEdit", "listedCopy", "passesConflictGate", "copyToSend",
            "settleDownload", "recordCreateRefusal",
        )) {
            assertFalse(name, adapter.contains("suspend fun $name("))
        }
    }

    @Test
    fun `a download never writes into a row edited since, and a contact changed on Proton as well waits for the question`() {
        val target = body("private fun downloadTargetFor(")
        assertTrue(target, target.contains("if (state.deleted == 0 && state.dirty != 1) return rawContactId if (state.dirty == 1) { " +
            "if (state.deleted == 0) runNotes?.foundEdited(rawContactId)"))
        assertEquals("the one way a mapped row is written", 1, Regex("return rawContactId").findAll(target).count())
        val write = body("private suspend fun writeFetchedContact(")
        assertTrue(write, write.contains(
            "val target = downloadTargetFor(provider, account, existing?.androidRawContactId) ?: return leaveToItsEdit(provider, account, existing, memberships)"
        ))
        assertTrue(write, write.indexOf("return leaveToItsEdit(") < write.indexOf("ContactsMapper.writeContact("))
        // A contact this download was to bring back into Proton's groups gets them all the same, or its upload would take
        // it out of them: added only, as the sync adapter, and only where the row waits for them. Never for one that waits to
        // lose the name the repair took off (R10-REV-4): Proton's groups there undid an edit that took it out of one.
        val leave = body("private fun leaveToItsEdit(")
        assertTrue(leave, leave.contains(
            "if (runNotes?.editedMeanwhile(rawContactId) != true) return ContactStep.HELD " +
                "val memberOf = if (existing.serverLabels != ContactGroupLinks.STALE_GROUPS) null else ContactGroupRows.groupsOf(provider, account, rawContactId) " +
                "if (memberOf != null) ContactGroupRows.addMemberships(provider, account, rawContactId, memberships.groupRowIds - memberOf) return ContactStep.EDITED"
        ))
    }

    @Test
    fun `the upload waits for every version of Proton's this run did not write, a deletion's too (R10-REV-1)`() {
        // Held from the header pass on, before any step can leave the contact as it is on the phone; a "Keep mine" and a
        // written contact release it, and nothing else does.
        val plan = body("private suspend fun planHeaders(")
        val hold = "if (existing?.androidRawContactId != null && existing.lastModified < contactMeta.modifyTime) activeConflictIds += contactMeta.id"
        assertTrue(plan, plan.indexOf(hold) in 0 until plan.indexOf("judgeHeaderFilter("))
        assertEquals(2, Regex(Regex.escape("activeConflictIds -= contactMeta.id")).findAll(code(adapter)).count())
        val mine = body("internal fun routeHeader(").substringAfter("ConflictResolutionReceiver.DECISION_LOCAL -> {").substringBefore("DECISION_REMOTE ->")
        assertTrue(mine, mine.contains("activeConflictIds -= contactMeta.id tally.answered += contactMeta.id"))
        assertTrue(body("private suspend fun applyFetchedContacts(").contains("written += contactMeta.id activeConflictIds -= contactMeta.id }"))
        // The upload comes after the download, and asks the gate before it sends anything, a deletion included.
        val perform = body("private suspend fun performContactsSync(")
        assertTrue(perform, perform.indexOf("applyFetchedContacts(") in 0 until perform.indexOf("uploadDirtyContacts("))
        val loop = body("private suspend fun uploadDirtyContacts(")
        val gate = loop.indexOf("if (!passesConflictGate(dc, mapping, activeConflictIds)) continue")
        assertTrue(loop, gate in 0 until loop.indexOf("uploadLocalDeletion("))
        assertTrue(loop, gate < loop.indexOf("uploadModifiedContact("))
        // One held without a question is the next sync's to ask about, which must not pass for an echo of this one.
        val passes = body("private fun passesConflictGate(")
        assertTrue(passes, passes.contains("} else { runNotes?.foundEdited(contact.rawContactId)"))
    }

    @Test
    fun `an update is built on the version this run listed, and one changed since waits without a strike`() {
        assertTrue(body("private suspend fun preserveServerOnlyProperties(").contains(
            "val detail = listedCopy(protonContactId, apiClient.getContact(accountName, protonContactId))"
        ))
        val copy = body("private fun listedCopy(")
        assertTrue(copy, copy.contains("if (runNotes?.changedSinceListed(protonContactId, detail.modifyTime) == true) { throw ServerCardUnavailable("))
        assertTrue(copy, copy.contains("transient = false, newer = true)"))
        val hold = body("private fun holdEditOfUnreadableCopy(").substringAfter("if (e.newer) {").substringBefore("return }")
        assertTrue(hold, hold.contains("runNotes?.foundEdited(rawContactId)"))
        for (never in listOf("numIoExceptions", "reportEditNotSent", "recordSwallowedFailure")) assertFalse(never, hold.contains(never))
    }

    @Test
    fun `a deletion waits for a change Proton got after this run listed the contact, and for no failed look`() {
        val deletion = body("private suspend fun uploadLocalDeletion(")
        val look = deletion.indexOf(
            "if (changedBeforeDeletion(parentAccountName, rawContactId, mapping.protonContactId)) { syncResult.stats.numSkippedEntries++ return }"
        )
        assertTrue(deletion, look in 0 until deletion.indexOf("apiClient.deleteContacts("))
        val changed = body("private suspend fun changedBeforeDeletion(")
        // Gone from Proton, or not readable: the deletion goes, and its own answer counts as before.
        assertTrue(changed, changed.contains("val copy = apiClient.getContact(parentAccountName, protonContactId).body()?.contact ?: return false"))
        assertTrue(changed, changed.contains("if (runNotes?.changedSinceListed(protonContactId, copy.modifyTime) != true) return false"))
        assertTrue(changed, changed.trimEnd().endsWith("runNotes?.foundEdited(rawContactId) return true"))
        for (never in listOf("numIoExceptions", "recordSwallowedFailure", "reportDeletionNotSent")) assertFalse(never, changed.contains(never))
    }

    private fun source(name: String) = squash(code(File("src/main/java/me/proton/sync/contacts/$name.kt").readText().replace("\r\n", "\n")))

    @Test
    fun `a download's batch refuses itself for a contact edited since, and one edited while it was finished keeps its flag (R10-REV-3)`() {
        val mapper = source("ContactsMapper")
        // First of all: the next thing the batch does is to delete the contact's rows. Not for a new contact, which some
        // providers mark as edited when the sync adapter inserts it.
        assertTrue(mapper.contains("if (existingRawContactId != null) ops.add(0, stillClean(existingRawContactId, account)) val sizes = ops.map { parcelBytes(it) }"))
        assertTrue(mapper.contains(
            "ContentProviderOperation.newAssertQuery(RawContacts.CONTENT_URI) " +
                ".withSelection( \"\${RawContacts._ID} = ? AND \${RawContacts.ACCOUNT_NAME} = ? AND \${RawContacts.ACCOUNT_TYPE} = ? AND \" + " +
                "\"\${RawContacts.DIRTY} = 0 AND \${RawContacts.DELETED} = 0\", arrayOf(rawContactId.toString(), account.name, account.type) ) .withExpectedCount(1)"
        ))
        assertEquals("both ways to write an existing contact", 2, Regex("WriteOutcome\\.RowChanged\\(e\\)").findAll(mapper).count())
        val write = body("private suspend fun writeFetchedContact(")
        assertTrue(write, write.contains(
            "if (outcome is ContactsMapper.WriteOutcome.RowChanged) { if (downloadTargetFor(provider, account, target) == target) throw outcome.cause " +
                "return leaveToItsEdit(provider, account, existing, memberships) }"
        ))
        // What the batch left, read before the photos take their time; the flag cleared last, against it.
        val copy = write.indexOf("val writtenCopy = phoneCopies.written(rawContactId)")
        assertTrue(write, copy in 0 until write.indexOf("ContactsMapper.writePhotos("))
        assertTrue(write, write.trimEnd().endsWith("settleDownload(provider, account, rawContactId, writtenCopy, photoStored) return ContactStep.WRITTEN"))
        assertFalse(write, write.contains("clearContactDirtyFlag"))
        val settle = body("private fun settleDownload(")
        assertTrue(settle, settle.contains("noteDownload(rawContactId, PhoneCopyStore(provider, account).settleDownload(rawContactId, writtenCopy, photoStored))"))
        val note = body("private fun noteDownload(")
        assertTrue(note, note.contains("if (left.edited) { runNotes?.foundEdited(rawContactId)"))
        assertTrue(note, note.contains("runNotes?.downloaded(rawContactId, left)"))
        val store = source("PhoneCopy").substringAfter("fun settleDownload(rawContactId: Long, written: String?, photoStored: Boolean): Downloaded {")
        assertTrue(store, store.contains("now -> written == null || PhoneCopy.digestWithoutPhotos(now) == written }"))
        // Cleared only while the contact is still of the version its rows were looked at in (2.2.13; KeptOnPhoneTest plays it through).
        assertTrue(store, store.contains("PhoneCopy.clearUnlessEdited({ PhoneCopy.Look(version(rawContactId), rows(rawContactId)) }, isLeft) { version -> " +
            "SyncUtils.clearContactDirtyFlag(provider, account, rawContactId, TAG, onlyIfNotDeleted = true, version = version) } ?: return Downloaded(edited = true, copy = null, photoStored)"))
    }

    @Test
    fun `a photo's row tells nothing of an edit while the download stores it, and everything else does`() {
        fun row(id: Long, mimeType: String, text: String, version: Long = 1) = DataRow(id, mimeType, mapOf("data1" to text), version)
        val note = android.provider.ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE
        val photo = android.provider.ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE
        val written = listOf(row(1, note, "from Proton"), row(2, photo, ""))
        val stored = listOf(row(1, note, "from Proton"), row(2, photo, "", version = 2), row(3, ContactsMapper.SAMSUNG_PROFILE_CARD_MIMETYPE, "{}"))
        assertEquals(PhoneCopy.digestWithoutPhotos(written), PhoneCopy.digestWithoutPhotos(stored))
        assertTrue("told apart once they are stored", PhoneCopy.digestOf(written) != PhoneCopy.digestOf(stored))
        assertTrue(PhoneCopy.digestWithoutPhotos(written) != PhoneCopy.digestWithoutPhotos(stored + row(4, note, "an edit")))
        assertNull(PhoneCopy.digestWithoutPhotos(null))
    }

    @Test
    fun `a photo the provider stores after its contact was downloaded is no edit, and anything else is (R10B-REV-3)`() {
        val note = android.provider.ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE
        val photo = android.provider.ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE
        fun rows(text: String, photoVersion: Long) = listOf(DataRow(1, note, mapOf("data1" to text)), DataRow(2, photo, mapOf("data14" to "$photoVersion"), photoVersion))
        val left = rows("from Proton", 1)
        // Not stored within the two seconds the download waits: it comes while other contacts are written, and marks this one.
        val late = PhoneCopyStore.Downloaded(edited = false, copy = PhoneCopy.digestWithoutPhotos(left), photoStored = false)
        assertTrue(late.isLeft(left))
        assertTrue("through its smaller copy this replaced Proton's photo", late.isLeft(rows("from Proton", 2)))
        assertFalse("edited since", late.isLeft(rows("edited", 2)))
        // Stored in time, the photo tells an edit as every other row does.
        val stored = PhoneCopyStore.Downloaded(edited = false, copy = PhoneCopy.digestOf(left))
        assertTrue(stored.isLeft(left))
        assertFalse(stored.isLeft(rows("from Proton", 2)))
        assertFalse(stored.isLeft(null))
        // From the wait for the photo to the settle.
        val mapper = source("ContactsMapper")
        assertTrue(mapper.contains("!written || awaitPhotoStored(provider, rawContactId, rowBefore) } catch (e: Exception) {"))
        val wait = mapper.substringAfter("private fun awaitPhotoStored(").substringBefore(" private fun rowVersion(")
        assertEquals(wait, 1, Regex("return true").findAll(wait).count())
        assertTrue(wait, wait.trimEnd().endsWith("} return false }"))
        val photos = mapper.substringAfter("fun writePhotos(").substringBefore(" private fun writeDisplayPhotoFromVCard(")
        assertTrue(photos, photos.contains("val stored = writeDisplayPhotoFromVCard(provider, rawContactId, vCard, account)"))
        assertEquals(photos, 2, Regex("return stored").findAll(photos).count())
        val write = body("private suspend fun writeFetchedContact(")
        assertTrue(write, write.contains("val photoStored = ContactsMapper.writePhotos(provider, rawContactId, vCard, account, nameMode)"))
        assertTrue(source("PhoneCopy").contains("return Downloaded(edited = false, copy = if (photoStored) PhoneCopy.digestOf(left.rows) else PhoneCopy.digestWithoutPhotos(left.rows), photoStored)"))
    }

    @Test
    fun `in any sync such a photo goes on record before the run looks for edits, and a photo of the user's does not`() {
        val notes = notes()
        notes.downloaded(1, PhoneCopyStore.Downloaded(edited = false, copy = "copy 1"))
        notes.downloaded(2, PhoneCopyStore.Downloaded(edited = false, copy = "copy 2", photoStored = false))
        assertEquals(setOf(2L), notes.latePhotos().keys)
        // As ContactsMapper.writePhotos records it: with the row of the thumbnail, the photo itself still on its way.
        val mimeType = android.provider.ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE
        fun row(id: Long, version: Long) = DataRow(id, mimeType, emptyMap(), version)
        val card = ezvcard.VCard().apply { addPhoto(ezvcard.property.Photo(byteArrayOf(1, 2, 3), ezvcard.parameter.ImageType.JPEG)) }
        val proton = card.photos.single()
        fun recorded(rows: Map<ShownFields.Kind, DataRow>) =
            ShownFields.read(ShownFields.ofDownload(card, "Sample Person", avatar = true, portrait = false, photoRows = rows).text())!!
        val before = recorded(mapOf(ShownFields.Kind.AVATAR to row(7, 1)))
        assertFalse("the contact's next edit sent the phone's smaller copy", before.unchangedPhoto(ShownFields.Kind.AVATAR, row(7, 2), proton))
        val stored = ShownFields.read(before.withStoredPhoto(row(7, 2))!!.text())!!
        assertTrue(stored.unchangedPhoto(ShownFields.Kind.AVATAR, row(7, 2), proton))
        assertFalse("changed by the user since", stored.unchangedPhoto(ShownFields.Kind.AVATAR, row(7, 3), proton))
        assertEquals("the rest of the record stays", true, stored.isBorrowed("Sample Person"))
        // Not there yet, a photo the user set after it, another row, none, and a contact without a photo on record.
        for (other in listOf(row(7, 1), row(7, 3), row(8, 2), null)) assertNull(before.withStoredPhoto(other))
        assertNull(recorded(emptyMap()).withStoredPhoto(row(7, 2)))
        // At the start of every upload, before its look; the mark goes only where the rows hold what the download left.
        val look = body("private fun snapshotDirtyContacts(")
        val settled = look.indexOf("for ((rawContactId, left) in runNotes?.latePhotos().orEmpty()) PhoneCopyStore(provider, account).settleLatePhoto(rawContactId, left)")
        assertTrue(look, settled in 0 until look.indexOf("provider.query("))
        val store = source("PhoneCopy").substringAfter("fun settleLatePhoto(").substringBefore(" fun settleDownload(")
        assertTrue(store, store.contains("?.withStoredPhoto(now?.firstOrNull { it.photoKind == ShownFields.Kind.AVATAR }) ?: return val untouched = left.isLeft(now)"))
        assertTrue(store, store.contains("put(RawContacts.SYNC3, shown.text()); if (untouched) put(RawContacts.DIRTY, 0)"))
        // One edited before its photo was even waited out has its photo on record too, and its flag stays.
        assertFalse(PhoneCopyStore.Downloaded(edited = true, copy = null, photoStored = false).isLeft(listOf(row(7, 2))))
    }

    @Test
    fun `a re-sync settles only contacts that hold what it downloaded, each looked at right before (R10-REV-2)`() {
        val glue = body("private suspend fun settleResyncContacts(")
        assertTrue(glue, glue.contains(
            "FullResyncContacts.settle(provider, account, record, written, dirtyAtStart, TAG) { rawContactId -> " +
                "runNotes?.downloadLeft(rawContactId)?.let { phone.holds(rawContactId, it) } == true }"
        ))
        val settle = source("FullResyncContacts").substringAfter("fun settle(")
        assertTrue(settle, settle.contains("for (some in settled.chunked(CHUNK)) { val chunk = some.filter(untouched) if (chunk.isEmpty()) continue cleared += provider.update("))
    }

    @Test
    fun `a new contact corrected while its last attempt ran is not given up (R10-REV-7)`() {
        assertTrue(body("private suspend fun uploadModifiedContact(").contains("tally.phone = copyToSend(provider, account, rawContactId, "))
        val refusal = body("private fun recordCreateRefusal(")
        val corrected = refusal.indexOf(
            "if (attempt >= ContactUploadRefusals.MAX_ATTEMPTS && PhoneCopyStore(provider, account).changedSince(rawContactId, runNotes?.sentCopy(rawContactId))) {"
        )
        assertTrue(refusal, corrected in 0 until refusal.indexOf("ContactUploadRefusals.markRefused("))
        val kept = refusal.substring(corrected).substringBefore("return }")
        assertTrue(kept, kept.contains("ContactUploadRefusals.forget(prefs, parentAccountName, rawContactId)"))
        assertTrue(kept, kept.contains("runNotes?.foundEdited(rawContactId)"))
        assertFalse(kept, kept.contains("clearContactDirtyFlag") || kept.contains("refused +="))
        // Its attempts start again, and with them its place in the notice.
        val prefs = FakePrefs()
        repeat(3) { ContactUploadRefusals.recordStrike(prefs, "work", 7, "refused") }
        ContactUploadRefusals.forget(prefs, "work", 7)
        assertEquals(emptyList<Pair<Long, String>>(), ContactUploadRefusals.tracked(prefs, "work"))
        assertEquals(1, ContactUploadRefusals.recordStrike(prefs, "work", 7, "refused"))
    }

    @Test
    fun `the run signs off only what it left on the phone on purpose`() {
        val run = body("private fun doPerformSync(")
        assertTrue(run, run.contains("val notes = runNotes runNotes = null if (err == null) {"))
        assertTrue(run, run.contains("val signature = localUploadSignature(account, provider, notes)"))
        val signature = body("private fun localUploadSignature(")
        assertTrue(signature, signature.contains("if (notes?.leavesEdit(dirtyIds, PhoneCopyStore(provider, account)::changedSince) == true) {"))
        assertTrue(signature, signature.indexOf("return null }", signature.indexOf("notes?.leavesEdit(")) > 0)
        // The check of a later sync compares what it finds with that, and knows of no run.
        assertTrue(body("private fun isRedundantFollowUp(").contains("localUploadSignature(account, provider) ?: return false"))
        assertTrue(body("private fun snapshotDirtyContacts(").trimEnd().endsWith(
            "runNotes?.uploading(dirtyContacts.map { it.rawContactId }) return dirtyContacts"
        ))
    }

    @Test
    fun `a group renamed or deleted on the phone while the run worked is left for a sync of its own (B-125)`() {
        fun group(id: Long, title: String, synced: String? = title, deleted: Boolean = false, source: String? = "l$id") =
            ContactGroupLinks.PhoneGroup(id, title, source, synced, deleted, dirty = true)
        val notes = ContactsRunNotes(emptyList())
        assertFalse("groups not read", notes.leavesGroupChange(listOf(group(1, "B", "A"))))
        notes.groupsRead = listOf(group(1, "A"), group(2, "Refused", "Old"), group(3, "C", deleted = true), group(4, "D"))
        // As the run read them: a rename or deletion Proton refused is tried by every sync, and asks for none.
        assertFalse(notes.leavesGroupChange(listOf(group(1, "A"), group(2, "Refused", "Old"), group(3, "C", deleted = true))))
        assertTrue("renamed since", notes.leavesGroupChange(listOf(group(1, "B", "A"))))
        assertTrue("deleted since", notes.leavesGroupChange(listOf(group(4, "D", deleted = true))))
        // Proton's own new name, written by this run, and a group made on the phone, which goes up with its first contact.
        assertFalse(notes.leavesGroupChange(listOf(group(1, "New", "New"), group(9, "Mine", null, source = null))))
        assertFalse(notes.leavesGroupChange(null))
        val source = File("src/main/java/me/proton/sync/contacts/ContactsSyncAdapter.kt").readText().replace(Regex("\\s+"), " ")
        assertTrue(source.contains("runNotes?.groupsRead = contactLabels.phoneGroups"))
        // Neither signed off as the run's own, or its request is taken for an echo, nor left to the next scheduled sync.
        assertTrue(source.contains("if (notes?.leavesGroupChange(ContactGroupRows.read(provider, account)) == true) return null"))
    }

    @Test
    fun `an edit made while Android's own upload sync ran gets a sync of its own (B-125)`() {
        val source = File("src/main/java/me/proton/sync/contacts/ContactsSyncAdapter.kt").readText().replace("\r\n", "\n")
        fun body(signature: String): String {
            assertTrue(signature, source.contains(signature))
            return source.substringAfter(signature).substringBefore("\n    }\n").lines().filterNot { it.trim().startsWith("//") }
                .joinToString(" ").replace(Regex("\\s+"), " ")
        }
        // Android drops the request of an edit made meanwhile as the running sync's double, so on Manual only it waited for the
        // user's next one. Asked once the run is saved, and only after a clean one: a failed one is tried again anyway.
        val run = body("private fun doPerformSync(")
        val asks = run.indexOf("if (err == null && !syncResult.hasError()) askForSyncOfEditDuringRun(account, parentAccountName, provider, extras, notes)")
        assertTrue(run, asks > run.indexOf("SyncUtils.savePostSyncResult(") && run.contains("val notes = runNotes runNotes = null"))
        val ask = body("private fun askForSyncOfEditDuringRun(")
        assertTrue(ask, ask.contains("if (notes == null || !SyncScheduling.isAndroidsUploadSync(extras)) return"))
        assertTrue(ask, ask.contains("val leaves = notes.leavesEdit(dirtyRows(account, provider) ?: return, PhoneCopyStore(provider, account)::changedSince) || notes.leavesGroupChange(ContactGroupRows.read(provider, account)) if (!leaves) return"))
        // The address book's account, with the interval and the pause of the account it belongs to.
        assertTrue(ask, ask.contains("SyncScheduling.requestSyncForEditDuringRun(context, account, SyncConstants.AUTHORITY_CONTACTS, parentAccountName)"))
    }
}
