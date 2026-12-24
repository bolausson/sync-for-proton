package me.proton.sync.contacts

import me.proton.sync.api.models.ContactMeta
import me.proton.sync.db.entities.ContactSyncEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** B-125: what only this phone has of a contact, and new contacts and groups on their way to Proton. */
class KeptOnPhoneTest {

    private val adapter = File("src/main/java/me/proton/sync/contacts/ContactsSyncAdapter.kt").readText().replace("\r\n", "\n")

    private fun body(signature: String): String {
        assertTrue(signature, adapter.contains(signature))
        return adapter.substringAfter(signature).substringBefore("\n    }\n").lines().filterNot { it.trim().startsWith("//") }
            .joinToString(" ").replace(Regex("\\s+"), " ")
    }

    @Test
    fun `a contact Proton did not change gets its groups alone written`() {
        fun meta(id: String, time: Long) = ContactMeta(id = id, name = "Sample", uid = "u$id", size = 1, createTime = 1, modifyTime = time, labelIds = listOf("a"))
        val notes = ContactsRunNotes(listOf(meta("c1", 5)), ahead = mapOf("c4" to false)).apply { nameLayout = setOf("c3") }
        fun row(id: String, time: Long, raw: Long? = 1, labels: String? = "") = ContactSyncEntity("bob", id, raw, time, serverLabels = labels)
        assertTrue(notes.copyUnchanged(meta("c1", 5), row("c1", 5)))
        assertTrue("its group renamed or gone", notes.copyUnchanged(meta("c1", 5), row("c1", 5, labels = ContactGroupLinks.STALE_GROUPS)))
        assertFalse("changed on Proton", notes.copyUnchanged(meta("c1", 6), row("c1", 5)))
        assertFalse("not on the phone", notes.copyUnchanged(meta("c1", 5), row("c1", 5, raw = null)))
        // Since 2.2.13 its name alone goes with them, for one the name mode or the name repair owes it (NameLayoutTest).
        assertTrue(notes.owesName(meta("c1", 5), row("c1", 5, labels = ContactNameRepair.STALE_NAME)))
        assertTrue(notes.owesName(meta("c3", 5), row("c3", 5)))
        assertFalse(notes.owesName(meta("c1", 5), row("c1", 5, labels = ContactGroupLinks.STALE_GROUPS)))
        // Recorded later than Proton has it, by a second as an upload of 2.2.9 did or by more: only once its card settled the record.
        for ((id, time) in listOf("c1" to 6L, "c4" to 500L)) {
            assertTrue(id, notes.recordedLater(meta(id, 5), row(id, time)))
            assertFalse(id, notes.copyUnchanged(meta(id, 5), row(id, time)))
            assertTrue(id, notes.copyUnchanged(meta(id, 5), row(id, 5)))
            assertFalse("it lacks something", notes.copyUnchanged(meta(id, 5), row(id, ContactRecordTimes.behind(5))))
        }
        assertFalse(notes.recordedLater(meta("c1", 5), row("c1", 5)))
        assertFalse(notes.recordedLater(meta("c1", 5), row("c1", 4)))
        assertFalse("not on the phone", notes.recordedLater(meta("c1", 5), row("c1", 6, raw = null)))

        val apply = body("private suspend fun applyFetchedContact(")
        // Not one whose rows are left alone anyway: read for its name, or with an edit that waits, now too.
        assertTrue(apply, apply.contains("runNotes?.recordedLater(contactMeta, existing) == true && contactMeta.id !in backfillOnly && " +
            "contactMeta.id !in rejudgeNoWrite && existing.androidRawContactId?.let { rawContactDirty(provider, account, it) } == 0)"))
        assertTrue(apply, apply.contains("if (mapping != null && runNotes?.copyUnchanged(contactMeta, mapping) == true) { writeGroupsOnly("))
        assertTrue(apply, apply.indexOf("writeGroupsOnly(") in apply.indexOf("if (held != null) return held") until apply.indexOf(" writeFetchedContact("))
        val write = body("private suspend fun writeGroupsOnly(")
        assertFalse(write, write.contains("ContactsMapper."))
        // An edit made meanwhile stays; only Proton's groups are left; the record follows the rows.
        assertTrue(write, write.contains("rawContactId -> Unit NEW_ROW -> return null else -> return leaveToItsEdit("))
        assertTrue(write, write.contains("changeMemberships(provider, account, rawContactId, new, gone, onlyClean = true)) { " +
            "return if (downloadTargetFor(provider, account, rawContactId) == rawContactId) ContactStep.RETRY else leaveToItsEdit(provider, account, existing, memberships) } settle = { phone.settleGroups(rawContactId, before, new, gone) }"))
        assertTrue(write, write.indexOf("val before = phone.rows(rawContactId)") in 0 until write.indexOf("ContactGroupRows.changeMemberships("))
        assertTrue(write, write.contains("settle?.let { noteDownload(rawContactId, it()) }"))
        assertTrue(write, write.contains("named.copy(syncTag = tag, serverLabels = recorded)"))
        // The name first, recorded once it is on the phone, and its mark of the repair stays until the groups are written too.
        assertTrue(write, write.indexOf("writeNameOnly(") in 0 until write.indexOf("ContactGroupLinks.membershipWrite("))
        val name = body("private suspend fun writeNameOnly(")
        assertTrue(name, name.contains("if (downloadTargetFor(provider, account, rawContactId) == rawContactId) throw e return null"))
        val steps = listOf("writeName(rawContactId, vCard, nameMode, existing) ?: return existing", "existing.copy(serverFn = vCard.formattedName?.value).withNamesOf(vCard)", "contactSyncDao.upsert(named)", "noteDownload(rawContactId, settle())").map { name.indexOf(it) }
        assertTrue("$steps", steps.none { it < 0 } && steps == steps.sorted())
        assertTrue(write, write.contains("memberOf.filter { it !in wanted && it in labels.groupRowIds.values }"))
        assertTrue(write, write.indexOf("contactSyncDao.upsert(") > write.indexOf("ContactGroupRows.changeMemberships("))
        assertTrue(body("private suspend fun performContactsSync(").contains("runNotes?.nameLayout = plan.nameLayoutScope"))
    }

    @Test
    fun `an edit saved while the sync writes a contact's groups keeps its mark (B-125)`() {
        fun row(id: Long, mimeType: String, text: String, version: Long = 1) = DataRow(id, mimeType, mapOf("data1" to text), version)
        val note = android.provider.ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE
        val group = android.provider.ContactsContract.CommonDataKinds.GroupMembership.CONTENT_ITEM_TYPE
        val photo = android.provider.ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE
        val before = listOf(row(1, note, "as synced"), row(2, group, "5"), row(3, group, "80"), row(4, photo, ""))
        val given = listOf(before[0], before[1], before[3], row(6, group, "7"))

        /** A phone that writes the groups; [edits]: what the user has saved by each look at it, and by each clearing. */
        class Phone(var rows: List<DataRow>, val edits: Map<String, List<DataRow>> = emptyMap(), val versions: Boolean = true, val restless: Boolean = false) {
            var version = 1L
            var marked = true
            var looks = 0
            private fun at(moment: String) = edits[moment]?.let { rows = it; version++; marked = true }
            fun settle(): PhoneCopy.Look? = PhoneCopy.clearUnlessEdited(
                look = { looks++; at("look $looks"); if (restless) version++; PhoneCopy.Look(version.takeIf { versions }, rows).also { at("after look $looks"); if (restless) version++ } },
                isLeft = { now -> PhoneCopy.isGroupChange(before, now, add = listOf(7), remove = listOf(80)) },
                clear = { only -> (only == null || only == version).also { if (it) marked = false } }
            )
        }
        // Nobody edited it: the mark some phones set for the rows the sync added goes.
        Phone(given).let { phone ->
            assertEquals(given, phone.settle()!!.rows)
            assertFalse(phone.marked)
            assertEquals(1, phone.looks)
        }
        // Saved right after the groups were written, before anything of the contact is read again; or between that and the clearing.
        val edited = listOf(row(1, note, "typed by the user")) + given.drop(1)
        for (moment in listOf("look 1", "after look 1")) {
            val phone = Phone(given, mapOf(moment to edited))
            assertNull(moment, phone.settle())
            assertTrue(moment, phone.marked)
        }
        // Any edit: a group left again, another joined, a photo set, a row added.
        for (now in listOf(given.dropLast(1), given + row(9, group, "8"), given.map { if (it.mimeType == photo) row(4, photo, "", version = 2) else it }, given + row(9, note, "more"))) {
            assertNull(Phone(now).settle())
        }
        // A version that only moves on, or none, never keeps the mark for good: every sync would send the contact.
        for (phone in listOf(Phone(given, restless = true), Phone(given, versions = false))) {
            assertEquals(given, phone.settle()!!.rows)
            assertFalse(phone.marked)
        }
        val utils = File("src/main/java/me/proton/sync/SyncUtils.kt").readText().replace(Regex("\\s+"), " ")
        assertTrue(utils.contains("version?.let { \"\${ContactsContract.RawContacts.VERSION} = \$it\" }"))
    }

    @Test
    fun `a download keeps the contact in the groups only this phone has`() {
        assertEquals(listOf(1L, 7L), ContactGroupLinks.withPhoneOnly(listOf(1), setOf(7, 8)) { setOf(1, 2, 7) })
        assertEquals(listOf(1L), ContactGroupLinks.withPhoneOnly(listOf(1), setOf(7)) { emptySet() })
        assertEquals(listOf(1L), ContactGroupLinks.withPhoneOnly(listOf(1), emptySet()) { error("not asked") })
        assertNull(ContactGroupLinks.withPhoneOnly(null, setOf(7)) { setOf(7) })
        assertNull("not read: left as they are", ContactGroupLinks.withPhoneOnly(listOf(1), setOf(7)) { null })
        assertTrue(body("private suspend fun applyFetchedContact(").contains("contactLabels.phoneGroups.orEmpty().filter { it.onlyOnPhone }.map { it.rowId }.toSet()"))
    }

    @Test
    fun `a contact whose group Proton could not be asked to make waits, and one Proton refuses goes up without it`() {
        val create = body("private suspend fun createMissingLabels(")
        // Not where the plan has no groups, nor for a name Proton refuses for good: its members went up at every sync.
        assertTrue(create, create.contains("if (ContactUploadRefusals.isTransient(resp.code(), ProtonApiError.parse(body)?.first)) throw groupNotMade(resp.code())"))
        assertTrue(create, create.contains("} catch (e: ServerCardUnavailable) { throw e } catch (e: java.io.IOException) {"))
        assertTrue(create, create.contains("SyncLog.w(TAG, \"Error creating a contact group: \${e.javaClass.simpleName}\") throw e } catch (e: Exception) {"))
        assertTrue(adapter.contains("private fun groupNotMade(httpCode: Int) = ServerCardUnavailable("))
        // Never as a server error about the contact: a new one was named as an edit Proton has an earlier version of (full review of 2.2.12).
        assertTrue(adapter.contains("httpCode = httpCode.takeIf { it == 401 }"))
        assertFalse(adapter.contains("contactGroupsUnmadeKey"))
    }

    @Test
    fun `a group change goes only into a row nobody edited, and a photo is told by its picture`() {
        val rows = File("src/main/java/me/proton/sync/contacts/ContactGroupRows.kt").readText().replace(Regex("\\s+"), " ")
        assertTrue(rows.contains("if (onlyClean) ops += ContactsMapper.stillClean(rawContactId, account) for (groupRowId in remove)"))
        val likeness = File("src/main/java/me/proton/sync/contacts/PhotoLikeness.kt").readText().replace(Regex("\\s+"), " ")
        assertTrue(likeness.contains("val (a, b) = cellsOf(mine) to cellsOf(proton) a != null && b != null && isCopy(a, b)"))
        // A connection lost at the group's request is told as one, and the contact waits (ContactUploadRefusals.isPassingThrow).
        assertTrue(ContactUploadRefusals.isPassingThrow(java.net.UnknownHostException("no address")))
    }

    @Test
    fun `before the upload late group changes are merged, and contacts 2-2-9 could not write are tried once more`() {
        val sync = body("private suspend fun performContactsSync(")
        val prepared = sync.indexOf("val waiting = prepareForUpload(account, parentAccountName, provider, allContacts, contactLabels, uploadGroups.listed)")
        assertTrue(sync, prepared in 0 until sync.indexOf("uploadDirtyContacts(account, parentAccountName, provider, syncResult, activeConflictIds + waiting, uploadGroups, filterSession)"))
        val prepare = body("private suspend fun prepareForUpload(")
        // By what Proton's refusals carry, not by the text, which follows the phone's language.
        assertTrue(prepare, prepare.contains("id in refused && \"HTTP \" !in reason && \"Proton code\" !in reason"))
        assertTrue(prepare, prepare.contains("if (!prefs.getBoolean(retriedKey, false)) {"))
        assertTrue(prepare, prepare.contains("contactsWithGroupDrift(account, parentAccountName, provider, headers.filter { it.id in mappings }, mappings, edited, labels, waiting, listedNow)"))
        val take = body("private fun takeWebsGroups(")
        assertTrue(take, take.contains("?: return false"))
        assertTrue(take, take.contains("changeMemberships(provider, account, rawContactId, add = change.add, remove = change.remove)"))
    }

    @Test
    fun `a new contact deleted while it was queued is not created, and an empty one asks for no further sync`() {
        val flush = body("private suspend fun flushBatchCreate(")
        assertTrue(flush, flush.indexOf("PhoneCopyStore(provider, account).isDeleted(rawContactId)") in 0 until flush.indexOf("apiClient.createContacts("))
        assertTrue(body("private fun nothingToSend(").contains("if (deleted || card == null || phone.rows == null) runNotes?.foundEdited(rawContactId)"))
    }
}
