package me.proton.sync.contacts

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A contact this app changed on Proton is recorded with Proton's modify time, never with the phone's clock (2.2.10, found on
 * the Note 10+, about six minutes behind Proton): with the phone's, a second edit before the next sync was asked about as a
 * change on both sides and every uploaded contact came down again for nothing, and on a phone ahead of Proton an edit made
 * there was never downloaded. Made-up ids and times only.
 */
class ContactRecordTimesTest {

    /** An answer as the untyped converter hands it over: every number a Double. */
    private fun answer(json: String): Map<String, Any> = Gson().fromJson(json, object : TypeToken<Map<String, Any>>() {}.type)

    // ---- Proton's answer ----------------------------------------------------------------------------------------------

    @Test
    fun `the time is read from the contact in Proton's answer to an update`() {
        // The shape of PUT contacts/v4/{id} (WebClients UpdateContactApiResponse: Code, Contact with its ContactMetadata).
        val body = answer(
            """{"Code":1000,"Contact":{"ID":"c-1","Name":"Fixture","UID":"u-1","Size":812,"CreateTime":1789990000,"ModifyTime":1789996039,"LabelIDs":[]}}"""
        )
        assertTrue("a Double, as the converter gives it", (body["Contact"] as Map<*, *>)["ModifyTime"] is Double)
        assertEquals(1789996039L, ContactRecordTimes.modifyTimeOf(body))
        assertEquals(1789996039L, ContactRecordTimes.modifyTimeOf(mapOf("Contact" to mapOf("ModifyTime" to 1789996039L))))
        assertEquals(1789996039L, ContactRecordTimes.modifyTimeOf(mapOf("Contact" to mapOf("ModifyTime" to 1789996039))))
    }

    @Test
    fun `an answer without the time gives none, whatever its shape`() {
        assertNull(ContactRecordTimes.modifyTimeOf(null))
        assertNull(ContactRecordTimes.modifyTimeOf(emptyMap<String, Any>()))
        assertNull(ContactRecordTimes.modifyTimeOf(answer("""{"Code":1000}""")))
        assertNull(ContactRecordTimes.modifyTimeOf(answer("""{"Contact":null}""")))
        assertNull(ContactRecordTimes.modifyTimeOf(answer("""{"Contact":"c-1"}""")))
        assertNull(ContactRecordTimes.modifyTimeOf(answer("""{"Contact":{"ID":"c-1"}}""")))
        assertNull(ContactRecordTimes.modifyTimeOf(answer("""{"Contact":{"ModifyTime":"1789996039"}}""")))
        assertNull("no time at all", ContactRecordTimes.modifyTimeOf(answer("""{"Contact":{"ModifyTime":0}}""")))
    }

    @Test
    fun `an update records the answer's time, whatever was recorded before`() {
        val body = answer("""{"Contact":{"ModifyTime":2000}}""")
        assertEquals(2_000L, ContactRecordTimes.afterUpdate(body, listed = 1_500L, recorded = 1_500L))
        assertEquals("a contact this run did not list", 2_000L, ContactRecordTimes.afterUpdate(body, listed = null, recorded = 1_500L))
        // A record 2.2.9 left ahead of Proton comes back to Proton's time.
        assertEquals(2_000L, ContactRecordTimes.afterUpdate(body, listed = 1_500L, recorded = 9_000L))
    }

    @Test
    fun `without the answer's time the best of Proton's times known is kept, never a clock ahead of it`() {
        val none = answer("""{"Code":1000}""")
        assertEquals("the time this run listed", 1_500L, ContactRecordTimes.afterUpdate(none, listed = 1_500L, recorded = 1_200L))
        assertEquals("not a record ahead of it", 1_500L, ContactRecordTimes.afterUpdate(none, listed = 1_500L, recorded = 9_000L))
        assertEquals("the record, for a contact not listed", 1_200L, ContactRecordTimes.afterUpdate(null, listed = null, recorded = 1_200L))
    }

    @Test
    fun `a create records its own answer's time`() {
        // One contact's Response of POST contacts/v4 (WebClients AddContactsApiResponse).
        val body = answer(
            """{"Code":1001,"Responses":[{"Index":0,"Response":{"Code":1000,"Contact":{"ID":"c-1","CreateTime":1789996039,"ModifyTime":1789996040}}}]}"""
        )
        val response = ((body["Responses"] as List<*>).single() as Map<*, *>)["Response"] as Map<*, *>
        assertEquals(1789996040L, ContactRecordTimes.afterCreate(response))
        // Its create time is the same moment; with neither, the next sync takes Proton's copy.
        assertEquals(1789996039L, ContactRecordTimes.afterCreate(mapOf("Contact" to mapOf("ID" to "c-1", "CreateTime" to 1789996039.0))))
        assertEquals(0L, ContactRecordTimes.afterCreate(mapOf("Contact" to mapOf("ID" to "c-1"))))
        assertEquals(0L, ContactRecordTimes.afterCreate(null))
    }

    // ---- A change the app made on Proton without an edit on the phone ---------------------------------------------------

    @Test
    fun `the app's own change is recorded only where the phone held the copy it was built on`() {
        assertEquals(2_000L, ContactRecordTimes.afterOwnChange(recorded = 1_500L, before = 1_500L, after = 2_000L))
        // An upload's record from 2.2.9, the phone's clock as the reply came back: also when that was after Proton's new time,
        // which the record then kept, ahead of Proton.
        assertEquals(2_000L, ContactRecordTimes.afterOwnChange(recorded = 1_503L, before = 1_500L, after = 2_000L))
        assertEquals(1_520L, ContactRecordTimes.afterOwnChange(recorded = 1_540L, before = 1_500L, after = 1_520L))
        // Behind Proton: the next sync brings the phone up to date.
        assertNull(ContactRecordTimes.afterOwnChange(recorded = 1_499L, before = 1_500L, after = 2_000L))
        assertNull("reset for a download", ContactRecordTimes.afterOwnChange(recorded = 0L, before = 1_500L, after = 2_000L))
        // Far ahead of it: such a record says nothing of what the phone holds.
        assertNull(ContactRecordTimes.afterOwnChange(recorded = 1_700L, before = 1_500L, after = 2_000L))
        assertNull(ContactRecordTimes.afterOwnChange(recorded = 1_500L, before = 1_500L, after = null))
    }

    @Test
    fun `a record more than a minute ahead of Proton is one a phone clock made`() {
        assertTrue(ContactRecordTimes.aheadOfProton(recorded = 1_061L, listed = 1_000L))
        assertFalse("the answer's way back", ContactRecordTimes.aheadOfProton(recorded = 1_060L, listed = 1_000L))
        assertFalse(ContactRecordTimes.aheadOfProton(recorded = 1_000L, listed = 1_000L))
        assertFalse("behind Proton: an ordinary change", ContactRecordTimes.aheadOfProton(recorded = 900L, listed = 1_000L))
        assertFalse("a contact Proton gives no time for", ContactRecordTimes.aheadOfProton(recorded = 1_061L, listed = 0L))
    }

    // ---- The two clocks, sync after sync ------------------------------------------------------------------------------

    private enum class Outcome { UPLOADED, ASKED, DOWNLOADED, UNCHANGED, HELD }

    /**
     * One contact on Proton and on a phone whose clock is [skew] seconds off Proton's, synced as the adapter does it: the
     * header pass first (ContactsSyncAdapter.routeHeader), then the upload. [byPhoneClock]: uploads recorded as 2.2.9 did.
     * [phoneOnly]: what the phone holds besides [phoneText] that 2.2.9 never sent.
     */
    private class OneContact(val skew: Long, val byPhoneClock: Boolean = false) {
        var phoneOnly = ""
        var tooLarge = false
        var protonClock = 10_000L
        var modifyTime = 10_000L
        var record = 10_000L
        var protonText = "first"
        var phoneText = "first"
        var dirty = false

        fun editOnPhone(text: String) { phoneText = text; dirty = true; protonClock += 60 }

        fun editOnProton(text: String) { protonClock += 60; protonText = text; modifyTime = protonClock }

        /**
         * [whileUploading]: what happens after this run listed the contact, before its own edit goes up. [lowers]: a run that
         * finds a later version than the listed one then records at most the listed time (recordAtMostListed).
         */
        fun sync(lowers: Boolean = true, whileUploading: () -> Unit = {}): Outcome {
            protonClock += 60
            val listed = modifyTime
            if (!dirty && !byPhoneClock && ContactRecordTimes.aheadOfProton(record, modifyTime)) {
                // Fetched, and its card settles the record (lookAgain).
                record = if (phoneText == protonText) modifyTime else ContactRecordTimes.behind(modifyTime)
                if (record == modifyTime) return Outcome.UNCHANGED
            }
            val unchanged = record >= modifyTime
            if (!unchanged && dirty) return Outcome.ASKED
            if (!unchanged) {
                if (tooLarge) return Outcome.HELD
                phoneText = protonText
                phoneOnly = ""
                record = modifyTime
                return Outcome.DOWNLOADED
            }
            if (!dirty) return Outcome.UNCHANGED
            whileUploading()
            if (modifyTime > listed) {
                if (lowers) record = minOf(record, listed)
                return Outcome.HELD
            }
            protonText = phoneText
            modifyTime = protonClock
            dirty = false
            record = if (byPhoneClock) protonClock + skew + 1
                else ContactRecordTimes.afterUpdate(mapOf("Contact" to mapOf("ModifyTime" to modifyTime.toDouble())), modifyTime, record)
            return Outcome.UPLOADED
        }
    }

    @Test
    fun `a second edit on a phone behind Proton goes up, and an uploaded contact is not downloaded again`() {
        for (skew in listOf(-360L, 0L, 360L)) {
            val contact = OneContact(skew)
            contact.editOnPhone("second")
            assertEquals("skew $skew", Outcome.UPLOADED, contact.sync())
            assertEquals("skew $skew", Outcome.UNCHANGED, contact.sync())
            contact.editOnPhone("third")
            assertEquals("skew $skew", Outcome.UPLOADED, contact.sync())
            contact.editOnPhone("fourth")
            assertEquals("skew $skew", Outcome.UPLOADED, contact.sync())
            assertEquals("skew $skew", "fourth", contact.protonText)
        }
        // What the phone's clock did, six minutes behind: the question about a change on both sides, or a needless download.
        val old = OneContact(-360L, byPhoneClock = true)
        old.editOnPhone("second")
        assertEquals(Outcome.UPLOADED, old.sync())
        old.editOnPhone("third")
        assertEquals(Outcome.ASKED, old.sync())
        val clean = OneContact(-360L, byPhoneClock = true)
        clean.editOnPhone("second")
        clean.sync()
        assertEquals(Outcome.DOWNLOADED, clean.sync())
    }

    @Test
    fun `an edit on Proton right after an upload comes down on a phone ahead of Proton, and one hidden by 2-2-9 does after the update`() {
        val contact = OneContact(360L)
        contact.editOnPhone("second")
        contact.sync()
        contact.editOnProton("third")
        assertEquals(Outcome.DOWNLOADED, contact.sync())
        assertEquals("third", contact.phoneText)

        // As 2.2.9 recorded it: never seen, however often it syncs.
        val old = OneContact(360L, byPhoneClock = true)
        old.editOnPhone("second")
        old.sync()
        old.editOnProton("third")
        assertEquals(Outcome.UNCHANGED, old.sync())
        assertEquals("second", old.phoneText)
        // The same contact under 2.2.10: its record is ahead of Proton, so it is looked at again, once.
        val updated = OneContact(360L).apply { record = old.record; modifyTime = old.modifyTime; protonText = old.protonText; phoneText = old.phoneText; protonClock = old.protonClock }
        assertEquals(Outcome.DOWNLOADED, updated.sync())
        assertEquals("third", updated.phoneText)
        assertEquals(Outcome.UNCHANGED, updated.sync())
    }

    @Test
    fun `a contact 2-2-9 left ahead of Proton keeps its rows where nothing changed there, and is held where it no longer fits`() {
        fun leftBy229() = OneContact(360L).apply {
            val old = OneContact(360L, byPhoneClock = true)
            old.editOnPhone("second")
            old.sync()
            record = old.record; modifyTime = old.modifyTime; protonText = old.protonText; phoneText = old.phoneText; protonClock = old.protonClock
            phoneOnly = "a post office box"
        }
        // Until the review of round 10 the look was a download, which deleted what 2.2.9 had never sent.
        val contact = leftBy229()
        assertEquals(Outcome.UNCHANGED, contact.sync())
        assertEquals("second" to "a post office box", contact.phoneText to contact.phoneOnly)
        assertEquals("Proton's time, so it is looked at once", contact.modifyTime, contact.record)
        contact.editOnPhone("third")
        assertEquals(Outcome.UPLOADED, contact.sync())

        // Enlarged in web within the clock's lead, past what this phone can store (R10-REV-9): held, as any such change.
        val large = leftBy229().apply { editOnProton("very large"); tooLarge = true }
        repeat(2) { assertEquals(Outcome.HELD, large.sync()) }
        large.editOnPhone("third")
        assertEquals("the phone's next edit does not replace it unasked", Outcome.ASKED, large.sync())
        assertEquals("very large", large.protonText)
    }

    @Test
    fun `a change on Proton while the run worked is asked about for a contact 2-2-9 left ahead of Proton too (R10B-REV-4)`() {
        fun leftBy229() = OneContact(360L).apply { record = modifyTime + 360 }
        val contact = leftBy229()
        contact.editOnPhone("second")
        assertEquals(Outcome.HELD, contact.sync { contact.editOnProton("third") })
        assertEquals("the sync said that the next one asks", Outcome.ASKED, contact.sync())
        assertEquals("third" to "second", contact.protonText to contact.phoneText)
        // Its record stayed six minutes ahead, past the new version's time, and an edit waiting is not looked at again.
        val old = leftBy229()
        old.editOnPhone("second")
        assertEquals(Outcome.HELD, old.sync(lowers = false) { old.editOnProton("third") })
        assertEquals(Outcome.UPLOADED, old.sync(lowers = false))
        assertEquals("replaced unasked", "second", old.protonText)
        // A record in step is older than the new version anyway.
        val plain = OneContact(0L)
        plain.editOnPhone("second")
        assertEquals(Outcome.HELD, plain.sync { plain.editOnProton("third") })
        assertEquals(Outcome.ASKED, plain.sync())
    }

    @Test
    fun `an edit and a deletion held for a newer version leave the record at the listed time at most`() {
        val lower = body("private suspend fun recordAtMostListed(")
        assertTrue(lower, lower.contains(
            "val listed = runNotes?.modifyTimeOf(protonContactId) ?: return contactSyncDao.lowerLastModified(parentAccountName, protonContactId, listed)"
        ))
        val deletion = body("private suspend fun changedBeforeDeletion(")
        assertTrue(deletion, deletion.contains("recordAtMostListed(parentAccountName, protonContactId) runNotes?.foundEdited(rawContactId) return true"))
        // Only for a newer version: another copy that could not be read says nothing of the record.
        val edit = body("private suspend fun preserveServerOnlyProperties(")
        assertTrue(edit, edit.contains("catch (e: ServerCardUnavailable) { if (e.newer) recordAtMostListed(accountName, protonContactId) throw e }"))
        // Never raised: a record behind Proton stays so. The statement itself, run by SQLite.
        val sql = Regex("@Query\\(\"([^\"]*)\"\\)\\s+suspend fun lowerLastModified\\(").find(source("db/daos/SyncDaos.kt"))!!.groupValues[1]
        java.sql.DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.createStatement().use { it.execute("CREATE TABLE contact_sync (account_name TEXT, proton_contact_id TEXT, last_modified INTEGER)") }
            for ((id, time) in listOf("ahead" to 1360, "listed" to 1000, "behind" to 900, "other" to 5000)) {
                db.createStatement().use { it.execute("INSERT INTO contact_sync VALUES ('work', '$id', $time)") }
            }
            for (id in listOf("ahead", "listed", "behind")) {
                db.createStatement().use { it.execute(sql.replace(":accountName", "'work'").replace(":protonId", "'$id'").replace(":time", "1000")) }
            }
            db.createStatement().use { st ->
                val times = st.executeQuery("SELECT last_modified FROM contact_sync ORDER BY rowid").let { rs -> buildList { while (rs.next()) add(rs.getInt(1)) } }
                assertEquals(listOf(1000, 1000, 900, 5000), times)
            }
        }
    }

    // ---- Where it is wired --------------------------------------------------------------------------------------------

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")

    private val adapter: String by lazy { source("contacts/ContactsSyncAdapter.kt") }

    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    private fun body(signature: String, text: String = adapter): String {
        assertTrue("$signature not found", text.contains(signature))
        return squash(code(text.substringAfter(signature).substringBefore("\n    }\n")))
    }

    @Test
    fun `an update and a create record Proton's answer, and no record takes the phone's clock`() {
        val modified = body("private suspend fun uploadModifiedContact(")
        assertTrue(modified, modified.contains("contactSyncDao.upsert(recordAfterUpload(mapping, rawContactId, vCard, response.body(), tally.phone))"))
        val recorded = squash(code(adapter.substringAfter("private fun recordAfterUpload(").substringBefore("\n    )\n")))
        assertTrue(recorded, recorded.contains("lastModified = timeAfterUpdate(mapping, answer),"))
        val update = body("private fun timeAfterUpdate(")
        assertTrue(update, update.contains(
            "return ContactRecordTimes.afterUpdate(answer, runNotes?.modifyTimeOf(mapping.protonContactId), mapping.lastModified)"
        ))
        val create = body("private suspend fun flushBatchCreate(")
        assertTrue(create, create.contains("contactSyncDao.upsert(recordAfterCreate(parentAccountName, protonContactId, rawContactId, innerResp, withGroups))"))
        val created = squash(code(adapter.substringAfter("private fun recordAfterCreate(").substringBefore("\n    )\n")))
        assertTrue(created, created.contains("androidRawContactId = rawContactId, lastModified = timeAfterCreate(protonContactId, response),"))
        assertTrue(adapter.contains("private fun timeAfterCreate(protonContactId: String, response: Map<*, *>?): Long = ContactRecordTimes.afterCreate(response).also {"))
        // Plain functions: off the upload's suspend functions, for the ART limits.
        for (name in listOf("timeAfterUpdate", "timeAfterCreate", "recordAfterUpload", "recordAfterCreate")) assertFalse(name, adapter.contains("suspend fun $name("))
        // The files that write a contact's record hold no phone clock in seconds, the unit of a record.
        val contacts = File("src/main/java/me/proton/sync/contacts").walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }
            .filter { code(it.readText()).contains("currentTimeMillis() / 1000") }.map { it.name }.toList()
        assertEquals(emptyList<String>(), contacts)
    }

    @Test
    fun `the header pass leaves this run's list to the upload, and looks again at a clean contact recorded ahead of Proton`() {
        // It goes with the run that read it, so no run reads another's.
        val run = body("private fun doPerformSync(")
        assertTrue(run, run.indexOf("runNotes = null") > run.indexOf("val err = SyncUtils.runUninterruptible {"))
        assertTrue(run, run.indexOf("runNotes = null") < run.indexOf("SyncUtils.savePostSyncResult("))
        val plan = body("private suspend fun planHeaders(")
        assertTrue(plan, plan.indexOf("runNotes = ContactsRunNotes(allContacts, ") > plan.indexOf("routeHeader("))
        val route = body("internal fun routeHeader(")
        assertTrue(route, route.contains(
            "val recordAhead = existing?.androidRawContactId != null && existing.androidRawContactId !in dirtyRawContactIds && " +
                "ContactRecordTimes.aheadOfProton(existing.lastModified, contactMeta.modifyTime)"
        ))
        assertTrue(route, route.contains(
            "val rewritten = (nameModeReapply && existing?.serverHasN != 1) || groupsDrifted " +
                "if (recordAhead) tally.aheadOfProton[contactMeta.id] = !filterStale && !rewritten " +
                "if (groupsDrifted) tally.regrouped++ val nameModeStale = rewritten || recordAhead"
        ))
        // One too large to write again whose rows the phone holds as Proton has them keeps them and takes Proton's time.
        val tooLarge = body("private suspend fun handleTooLargeContact(")
        assertTrue(tooLarge, tooLarge.contains(
            "if (onPhone && existing != null && existing.lastModified >= contactMeta.modifyTime) { contactSyncDao.upsert( " +
                "existing.copy( lastModified = contactMeta.modifyTime,"
        ))
    }

    @Test
    fun `the re-sign and the name repair record their own change by the same rule`() {
        val resign = body("private suspend fun recordModifyTime(", source("contacts/ContactCardResignPass.kt"))
        assertTrue(resign, resign.contains(
            "ContactRecordTimes.afterOwnChange(mapping.lastModified, before, ContactRecordTimes.modifyTimeOf(answer)) ?: return"
        ))
        val repair = body("suspend fun repair(", source("contacts/ContactNameRepair.kt"))
        assertTrue(repair, repair.contains(
            "recordAfterRepair( row, vCard.formattedName?.value, detail?.modifyTime ?: 0L, ContactRecordTimes.modifyTimeOf(response.body()) )"
        ))
    }
}
