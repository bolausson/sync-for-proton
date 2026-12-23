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
        val notes = ContactsRunNotes(listOf(meta("c1", 5)), ahead = mapOf("c4" to true)).apply { nameLayout = setOf("c3") }
        fun row(id: String, time: Long, raw: Long? = 1, labels: String? = "") = ContactSyncEntity("bob", id, raw, time, serverLabels = labels)
        assertTrue(notes.onlyGroupsChanged(meta("c1", 5), row("c1", 5)))
        assertTrue("its group renamed or gone", notes.onlyGroupsChanged(meta("c1", 5), row("c1", 5, labels = ContactGroupLinks.STALE_GROUPS)))
        assertFalse("changed on Proton", notes.onlyGroupsChanged(meta("c1", 6), row("c1", 5)))
        assertFalse("not on the phone", notes.onlyGroupsChanged(meta("c1", 5), row("c1", 5, raw = null)))
        assertFalse("owed a name", notes.onlyGroupsChanged(meta("c1", 5), row("c1", 5, labels = ContactNameRepair.STALE_NAME)))
        assertFalse("the name mode's", notes.onlyGroupsChanged(meta("c3", 5), row("c3", 5)))
        assertFalse("recorded ahead", notes.onlyGroupsChanged(meta("c4", 5), row("c4", 5)))

        val apply = body("private suspend fun applyFetchedContact(")
        assertTrue(apply, apply.indexOf("writeGroupsOnly(") in apply.indexOf("if (held != null) return held") until apply.indexOf(" writeFetchedContact("))
        val write = body("private suspend fun writeGroupsOnly(")
        assertFalse(write, write.contains("ContactsMapper."))
        // An edit made meanwhile stays; only Proton's groups are left; the record follows the rows.
        assertTrue(write, write.contains("rawContactId -> Unit NEW_ROW -> return null else -> return leaveToItsEdit("))
        assertTrue(write, write.contains("changeMemberships(provider, account, rawContactId, new, gone, onlyClean = true)) return ContactStep.RETRY writtenCopy = "))
        assertTrue(write, write.contains("if (writtenCopy != null) settleDownload("))
        assertTrue(write, write.contains("existing.copy(syncTag = tag, serverLabels = recorded)"))
        assertTrue(write, write.contains("memberOf.filter { it !in wanted && it in labels.groupRowIds.values }"))
        assertTrue(write, write.indexOf("contactSyncDao.upsert(") > write.indexOf("ContactGroupRows.changeMemberships("))
        assertTrue(body("private suspend fun performContactsSync(").contains("runNotes?.nameLayout = plan.nameLayoutScope"))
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
