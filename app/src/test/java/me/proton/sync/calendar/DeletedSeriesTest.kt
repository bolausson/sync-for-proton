package me.proton.sync.calendar

import com.google.gson.Gson
import me.proton.sync.FullResyncRecord
import me.proton.sync.FullResyncRules
import me.proton.sync.SyncPreferences
import me.proton.sync.api.models.CalendarEventDetail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A series deleted whole on the phone takes its edited occurrences with it, on Proton and on the phone, as Proton web's "Delete
 * all events" does (DeletedSeries, 2.2.10, round 12). Android's calendar provider leaves them as they are, so through round 11 a
 * moved occurrence of a meeting that was called off stayed everywhere, and its guests heard nothing of it. Made-up ids only.
 */
class DeletedSeriesTest {

    private companion object {
        const val ADAPTER = "src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt"
        const val SERIES = "proton-series"
        const val CALENDAR = "proton-calendar"
        const val UID = "made-up@example.test"
    }

    private val adapter: String by lazy { File(ADAPTER).readText().replace("\r\n", "\n") }

    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    private fun body(signature: String): String {
        assertTrue("$signature not found", adapter.contains(signature))
        return squash(code(adapter.substringAfter(signature).substringBefore("\n    }\n")))
    }

    private fun row(id: Long, deleted: Int = 0, syncId: String? = null, series: Long? = null, seriesId: String? = null) =
        DirtyRow(androidEventId = id, androidCalId = 7, deleted = deleted, syncId = syncId, originalId = series, originalSyncId = seriesId)

    // ---- A phone, Proton and one sync's upload, as the adapter puts the rules together ------------------------------------

    private data class Row(
        val id: Long, val syncId: String?, val series: Long? = null, val cancelled: Boolean = false, val deleted: Boolean = false, val dirty: Boolean = false
    )

    /**
     * Android's calendar provider with one account's rows, the app's mappings of them, and Proton's events. [organizer] is
     * Proton's IsOrganizer of them all. [upload] sends what is pending and returns what the guests were mailed, in order.
     */
    private class World(val organizer: Int, rows: List<Row>) {
        val phone = LinkedHashMap<Long, Row>().apply { rows.forEach { put(it.id, it) } }
        val mapped = HashMap<Long, String>().apply { rows.forEach { r -> r.syncId?.let { put(r.id, it) } } }
        val proton = rows.mapNotNullTo(LinkedHashSet()) { it.syncId }
        val sent = HashMap<String, String?>()
        val mails = ArrayList<String>()

        /** Which events' requests lose their answer, which ones never arrive, and which ones Proton refuses. */
        var loses: Set<String> = emptySet()
        var unreachable: Set<String> = emptySet()
        var refuses: Set<String> = emptySet()

        /** The edited occurrences only the organiser has (Proton's IsPersonalSingleEdit). */
        var organizersOwn: Set<String> = emptySet()

        /** Proton's list of the series' UID, null when it cannot be read ([outside] in a Custom range: not on the phone). */
        var listed: () -> List<CalendarEventDetail>? = { emptyList() }

        /** Events of Proton's that are not on the phone. */
        fun outside(vararg ids: String) { proton += ids }

        /** CalendarSyncAdapter.bringMissingEdits: what is missing comes down as clean rows of the series. */
        private fun bringMissing(id: Long, event: String) {
            for (edit in DeletedSeries.missingEdits(event, CALENDAR, listed(), { it.addressId }) { it.id in mapped.values }) {
                val rowId = 100L + phone.size
                phone[rowId] = Row(rowId, edit.id, series = id)
                mapped[rowId] = edit.id
            }
        }

        /** AOSP's deleteEventInternal for a calendar app: a synced row marked, its never-synced exceptions dropped, the others left. */
        fun appDeletes(id: Long) {
            val row = phone.getValue(id)
            if (row.syncId == null) { phone.remove(id); return }
            phone[id] = row.copy(deleted = true, dirty = true)
            phone.values.removeAll { it.series == id && it.syncId == null }
        }

        private fun edits(series: Long): List<Row> = phone.values.filter { it.series == series && !it.deleted }
            .filter { DeletedSeries.goes(organizer, it.cancelled) && it.id in mapped }

        fun upload(): List<String> {
            mails.clear()
            val pending = phone.values.filter { it.dirty || it.deleted }
                .map { DirtyRow(it.id, 7, if (it.deleted) 1 else 0, syncId = it.syncId, originalId = it.series) }
            val left = DeletedSeries.changedEdits(pending).flatMap { (series, changed) ->
                val going = edits(series.androidEventId).map { it.id }
                changed.map { it.androidEventId }.filter { it in going }
            }
            for (row in pending) {
                if (row.androidEventId in left) continue
                if (row.deleted == 1) delete(row.androidEventId) else {
                    mails += "update ${mapped[row.androidEventId]}"
                    phone[row.androidEventId] = phone.getValue(row.androidEventId).copy(dirty = false)
                }
            }
            return mails.toList()
        }

        private fun delete(id: Long) {
            val event = mapped[id] ?: run { phone.remove(id); return }
            val series = phone.getValue(id).series
            if (series == null) bringMissing(id, event)
            // Its date is excluded in a series that lives, as where the calendar app that deletes an edit's row leaves it so.
            val occurrence = CancelledSingleEdits.occurrenceOf(seriesLive = phone[series]?.deleted == false, inColumn = true) { null }
            val quiet = series != null && DeletedSeries.tellsNobody(occurrence) { event in organizersOwn }
            val before = sent[event]
            if (!quiet) sent[event] = SentUpdate.DELETION
            if (event in unreachable) return
            if (event in refuses) { sent[event] = null; return }
            val verdict = if (proton.remove(event)) DeleteOpVerdict.DELETED else DeleteOpVerdict.ALREADY_GONE
            if (event in loses) return
            var going = emptyList<Long>()
            if (SentUpdate.deletedHere(verdict, before, repeated = false)) {
                going = edits(id).map { it.id }
                going.forEach { appDeletes(it) }
                if (organizer == 1 && !quiet) mails += "cancel $event"
            }
            mapped.remove(id)
            phone.remove(id)
            going.forEach { delete(it) }
        }
    }

    private fun weekly(organizer: Int = 1, vararg more: Row) = World(
        organizer,
        listOf(Row(1, SERIES), Row(2, "moved", series = 1), Row(3, "renamed", series = 1), Row(9, "another event")) + more
    )

    @Test
    fun `a series of one's own goes with every edited occurrence, each cancelled once`() {
        val world = weekly()
        world.appDeletes(1)
        // What the provider leaves: the series marked, the synced edits as they are.
        assertEquals(listOf(2L, 3L), world.phone.values.filter { it.series == 1L && !it.deleted }.map { it.id })
        assertEquals(listOf("cancel $SERIES", "cancel moved", "cancel renamed"), world.upload())
        assertEquals(setOf("another event"), world.proton)
        assertEquals(setOf(9L), world.phone.keys)
        assertEquals(setOf(9L), world.mapped.keys)
        // Nothing is left to send or to mail.
        assertEquals(emptyList<String>(), world.upload())
    }

    @Test
    fun `an edit changed on the phone and not sent yet goes with its series, not as a change before it`() {
        val world = weekly(1, Row(4, null, series = 1, dirty = true))
        world.phone[2] = world.phone.getValue(2).copy(dirty = true)
        world.appDeletes(1)
        assertFalse("never synced, the provider dropped it", 4L in world.phone)
        assertEquals("no guest hears of the change first", listOf("cancel $SERIES", "cancel moved", "cancel renamed"), world.upload())
        assertEquals(setOf("another event"), world.proton)
    }

    @Test
    fun `a deletion that Proton refuses takes no edit with it`() {
        val world = weekly()
        world.phone[2] = world.phone.getValue(2).copy(dirty = true)
        world.refuses = setOf(SERIES)
        world.appDeletes(1)
        assertEquals(emptyList<String>(), world.upload())
        assertEquals(setOf(SERIES, "moved", "renamed", "another event"), world.proton)
        assertTrue("its change waits with it", world.phone.getValue(2).let { it.dirty && !it.deleted })
        assertFalse(world.phone.getValue(3).deleted)
    }

    @Test
    fun `where the answer is lost the next sync takes the edits and tells each guest once`() {
        val world = weekly()
        world.appDeletes(1)
        world.loses = setOf(SERIES, "renamed")
        assertEquals(emptyList<String>(), world.upload())
        assertEquals("the edits wait for the series' own answer", setOf("moved", "renamed", "another event"), world.proton)
        world.loses = setOf("renamed")
        // The series was gone by this phone's own deletion; one edit's answer is lost in turn.
        assertEquals(listOf("cancel $SERIES", "cancel moved"), world.upload())
        assertTrue("deleted on the phone by then, it is one more event deleted there", world.phone.getValue(3).deleted)
        world.loses = emptySet()
        assertEquals(listOf("cancel renamed"), world.upload())
        assertEquals(setOf("another event"), world.proton)
    }

    @Test
    fun `an edit only its organiser had goes quietly with its series, whichever try gets through`() {
        val world = weekly()
        world.organizersOwn = setOf("moved", "renamed")
        world.appDeletes(1)
        world.unreachable = setOf("renamed")
        assertEquals("the series' cancellation takes the occurrences its guests have", listOf("cancel $SERIES"), world.upload())
        assertEquals(setOf("renamed", "another event"), world.proton)
        world.unreachable = emptySet()
        // One more deleted row by then: decided only as the series went, its guests heard of an occurrence they never had (R12-REV-3).
        assertEquals(emptyList<String>(), world.upload())
        assertEquals(setOf("another event"), world.proton)
        // By itself, its series alive, it calls off the occurrence its guests do have.
        val alone = weekly()
        alone.organizersOwn = setOf("renamed")
        alone.appDeletes(3)
        assertEquals(listOf("cancel renamed"), alone.upload())
    }

    @Test
    fun `a series somebody else deleted on Proton takes no edit with it`() {
        val world = weekly()
        world.proton.remove(SERIES)
        world.appDeletes(1)
        assertEquals("whoever deleted it told the guests", emptyList<String>(), world.upload())
        assertEquals(setOf("moved", "renamed", "another event"), world.proton)
        assertEquals(setOf(2L, 3L, 9L), world.phone.keys)
    }

    @Test
    fun `of an invitation only the occurrences that are cancelled go, and nobody is mailed`() {
        val world = weekly(0, Row(5, "called off", series = 1, cancelled = true))
        world.appDeletes(1)
        assertEquals(emptyList<String>(), world.upload())
        assertEquals("the others stay, as on Proton web", setOf("moved", "renamed", "another event"), world.proton)
        assertEquals(setOf(2L, 3L, 9L), world.phone.keys)
    }

    // ---- The rules -------------------------------------------------------------------------------------------------------

    @Test
    fun `who organises the series decides which edits go`() {
        for (cancelled in listOf(true, false)) assertTrue(DeletedSeries.goes(1, cancelled))
        assertTrue(DeletedSeries.goes(0, cancelled = true))
        assertFalse(DeletedSeries.goes(0, cancelled = false))
        for (cancelled in listOf(true, false)) assertFalse("not known, nothing goes", DeletedSeries.goes(null, cancelled))
    }

    @Test
    fun `an edit is known by either link, and only a deleted series has any`() {
        val series = row(1, deleted = 1, syncId = SERIES)
        val byRow = row(2, syncId = "a", series = 1)
        val byId = row(3, syncId = "b", seriesId = SERIES)
        val byBoth = row(4, syncId = "c", series = 1, seriesId = SERIES)
        val other = row(5, syncId = "d", series = 6, seriesId = "another series")
        assertEquals(mapOf(series to listOf(byRow, byBoth, byId)), DeletedSeries.changedEdits(listOf(byRow, series, byId, other, byBoth)))
        // "This and all following" shortens the series' rule: its row changed, it is not deleted.
        assertEquals(emptyMap<DirtyRow, List<DirtyRow>>(), DeletedSeries.changedEdits(listOf(row(1, syncId = SERIES), byRow, byId)))
        // An edit deleted by itself goes its own way, beside its series or without it, and is no series.
        assertEquals(emptyMap<DirtyRow, List<DirtyRow>>(), DeletedSeries.changedEdits(listOf(series, row(2, deleted = 1, syncId = "a", series = 1))))
        assertEquals(emptyMap<DirtyRow, List<DirtyRow>>(), DeletedSeries.changedEdits(listOf(row(2, deleted = 1, syncId = "a", series = 1), row(8, series = 2))))
        // A series that never got its Proton id names no edit by it, whatever a row without one says.
        assertEquals(emptyMap<DirtyRow, List<DirtyRow>>(), DeletedSeries.changedEdits(listOf(row(1, deleted = 1), row(3, seriesId = "x"), row(5))))
    }

    @Test
    fun `an edit only its organiser has is told by Proton's flag, in whatever form it comes`() {
        fun flagIn(json: String): Any? = Gson().fromJson("{\"ID\":\"made-up\"$json}", CalendarEventDetail::class.java).isPersonalSingleEdit
        assertTrue(DeletedSeries.organizersOwn(flagIn(",\"IsPersonalSingleEdit\":true")))
        assertFalse(DeletedSeries.organizersOwn(flagIn(",\"IsPersonalSingleEdit\":false")))
        // Another form of it, or none, is a guest's too: told once too often rather than never. And the event is still read.
        for (form in listOf(",\"IsPersonalSingleEdit\":0", ",\"IsPersonalSingleEdit\":null", "")) assertFalse(form, DeletedSeries.organizersOwn(flagIn(form)))
        assertNull(flagIn(""))
        // It decides only where the series is gone too, and Proton is asked for it only there.
        for (flag in listOf(true, false, null)) assertEquals(flag == true, DeletedSeries.tellsNobody(CancelledSingleEdits.Occurrence.UNKNOWN) { flag })
        for (occurrence in listOf(CancelledSingleEdits.Occurrence.EXCLUDED, CancelledSingleEdits.Occurrence.BACK)) {
            assertFalse(DeletedSeries.tellsNobody(occurrence) { throw AssertionError("not asked for") })
        }
    }

    @Test
    fun `an edit a full re-sync deletes with its series is still the re-sync's at the next try, once it is stamped again`() {
        val now = 1_800_000_000_000L
        val record = FullResyncRecord.Record(
            SyncPreferences.FORCED_RESYNC_LOCAL_TO_REMOTE, "aaaaaaaaaaaaaaaa", now, now, now + FullResyncRecord.LIFETIME_MS
        )
        fun print(deleted: Boolean) =
            ResyncFingerprint.of(listOf("Made-up title", null), deleted, listOf(ResyncFingerprint.Guest("anna@example.org", 1, 1)))
        val prepared = FullResyncRecord.stamp(record.id, print(deleted = false))
        assertTrue(FullResyncRules.uploadsAsResync(record, prepared, print(deleted = false)))
        // Deleted by this app, the row reads as one the user deleted since: its guests were mailed about an occurrence of a series
        // nobody had told them was off (review finding R12-REV-3).
        assertFalse(FullResyncRules.uploadsAsResync(record, prepared, print(deleted = true)))
        assertTrue(FullResyncRules.uploadsAsResync(record, FullResyncRecord.stamp(record.id, print(deleted = true)), print(deleted = true)))
        // Right before and after that delete, and only for a series that goes as the re-sync's: one the user deleted since the press
        // mails its guests, and so does each of its edits, whichever try gets through.
        val mark = body("private fun markEditsDeleted(")
        val asked = mark.indexOf("val resyncRestamp = if (quiet) resyncRecordToRestamp(provider, account, edit.androidEventId) else null")
        val deleted = mark.indexOf("provider.delete(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, edit.androidEventId), null, null)")
        val again = mark.indexOf("if (resyncRestamp != null) restampOwnWrite(provider, account, edit.androidEventId, resyncRestamp, \"deleted with its series\")")
        assertTrue(mark, asked >= 0 && deleted > asked && again > deleted)
    }

    // ---- Where it is wired ---------------------------------------------------------------------------------------------

    @Test
    fun `the edits go only once Proton took this phone's own deletion of the series, before anything of it is settled`() {
        val settle = body("private suspend fun settleDeleteResponse(")
        val ours = settle.indexOf("if (SentUpdate.deletedHere(verdict, mapping.updateSent, repeated)) {")
        val marked = settle.indexOf("if (!keepRow) markEditsDeleted(account, provider, androidEventId, mapping, suppressAttendeeEmails)")
        val told = settle.indexOf("if (!suppressAttendeeEmails) { calendarEventSyncDao.setUpdateSent(account.name, mapping.protonEventId, SentUpdate.TOLD)")
        val gone = settle.indexOf("calendarEventSyncDao.deleteByProtonId(account.name, mapping.protonEventId)")
        assertTrue(settle, ours >= 0 && marked > ours && told > marked && gone > told)
        assertTrue("not for one somebody else deleted", marked < settle.indexOf("was already gone from Proton"))
        // Nowhere else: not for the rows the provider lost (the deletion pass, whose large deletions wait for an answer), not
        // for events deleted on Proton, not for a deletion that is refused.
        assertEquals(1, Regex(Regex.escape("markEditsDeleted(account, ")).findAll(squash(code(adapter))).count())
        for (other in listOf(
            "private suspend fun reconcileDeletedEvents(", "private suspend fun deleteVanishedEvents(",
            "private suspend fun applyConfirmedRemoteDeletions(", "private suspend fun restoreRefusedDelete("
        )) assertFalse(other, body(other).contains("editsGoingWith(") || body(other).contains("DeletedSeries"))
    }

    // ---- Outside the phone's date range (2.2.12) ---------------------------------------------------------------------------

    /** An event as Proton lists it; its RECURRENCE-ID ([occurrence]) in AddressID, which these tests read it from. */
    private fun listed(id: String, occurrence: String? = null, uid: String = UID, organizer: Int = 1, calendar: String = CALENDAR): CalendarEventDetail =
        Gson().let { it.fromJson(it.toJson(mapOf("ID" to id, "CalendarID" to calendar, "UID" to uid, "IsOrganizer" to organizer, "AddressID" to occurrence)), CalendarEventDetail::class.java) }

    @Test
    fun `an edited occurrence outside the phone's date range goes with its series, and its guests are told`() {
        val world = weekly()
        world.outside("next year")
        world.listed = { listOf(listed(SERIES), listed("moved", "20261201"), listed("renamed", "20261208"), listed("next year", "20271207")) }
        // The series' deletion does not get there: nothing else goes, and the next sync does it all.
        world.unreachable = setOf(SERIES)
        world.appDeletes(1)
        assertEquals(emptyList<String>(), world.upload())
        assertEquals(setOf(SERIES, "moved", "renamed", "next year", "another event"), world.proton)
        world.unreachable = emptySet()
        assertEquals(listOf("cancel $SERIES", "cancel moved", "cancel renamed", "cancel next year"), world.upload())
        assertEquals(setOf("another event"), world.proton)
        assertEquals(setOf(9L), world.phone.keys)
        // Its own deletion fails: it is tried again.
        val later = weekly()
        later.outside("next year")
        later.listed = world.listed
        later.unreachable = setOf("next year")
        later.appDeletes(1)
        later.upload()
        assertTrue("next year" in later.proton)
        later.unreachable = emptySet()
        assertEquals(listOf("cancel next year"), later.upload())
        assertEquals(setOf("another event"), later.proton)
    }

    @Test
    fun `an occurrence outside the date range stays where the list cannot be read`() {
        val world = weekly()
        world.outside("next year")
        world.listed = { null }
        world.appDeletes(1)
        assertEquals(listOf("cancel $SERIES", "cancel moved", "cancel renamed"), world.upload())
        assertEquals(setOf("next year", "another event"), world.proton)
    }

    @Test
    fun `only this series' own occurrences are taken from Proton's list, and only where it is certain`() {
        fun missing(vararg events: CalendarEventDetail, known: Set<String> = emptySet()) =
            DeletedSeries.missingEdits(SERIES, CALENDAR, events.toList(), { it.addressId }) { it.id in known }.map { it.id }
        val series = listed(SERIES)
        val edit = listed("edit", "20271207")
        assertEquals(listOf("edit"), missing(series, edit))
        assertEquals(emptyList<String>(), missing(series, edit, known = setOf("edit")))
        // Another event of the UID without a RECURRENCE-ID: another series', or one whose text does not say.
        assertEquals(emptyList<String>(), missing(series, edit, listed("another series")))
        // The series is not in the list, or somebody else organises it or the edit.
        assertEquals(emptyList<String>(), missing(edit))
        assertEquals(emptyList<String>(), missing(listed("another series"), edit))
        assertEquals(emptyList<String>(), missing(listed(SERIES, organizer = 0), edit))
        assertEquals(emptyList<String>(), missing(series, listed("edit", "20271207", organizer = 0)))
        // Another calendar, another UID.
        assertEquals(emptyList<String>(), missing(series, listed("edit", "20271207", calendar = "another"), listed("other", "20271207", uid = "other@example.test")))
    }

    @Test
    fun `the missing occurrences come down before the series' deletion goes`() {
        val send = body("private suspend fun uploadDeletedRow(")
        val brought = send.indexOf("bringMissingEdits(account, provider, row, mapping, uploadContext, suppressAttendeeEmails, syncResult)")
        assertTrue(send, brought in 0 until send.indexOf("apiClient.syncCalendarEvents("))
        val bring = body("private suspend fun bringMissingEdits(")
        assertTrue(bring, bring.contains("if (quiet || series.cachedIsOrganizer != 1 || isSingleEdit(row, series)) return"))
        assertTrue(bring, bring.contains("SyncPreferences.DEFAULT_SYNC_MODE) != SyncPreferences.SYNC_MODE_CUSTOM) return") && bring.contains("if (uploadContext.settingsRead.known && prefs.getString("))
        // Also where only the calendar's settings could not be read: a date with the default reminders was left behind (full review).
        assertTrue(bring, bring.contains("settingsRead = uploadContext.settingsRead.takeIf { it.known } ?: CalendarSettingsRead(CalendarSettingsData()),"))
        // Should it stay after all, Proton refusing the deletion, a later download gives it its default reminder.
        assertTrue(bring, bring.contains("if (!uploadContext.settingsRead.known) for (edit in edits) calendarEventSyncDao.setModifyTime(account.name, edit.id, -maxOf(edit.modifyTime, 1L))"))
        // Nothing of an incomplete list.
        val list = body("private fun eventsOfSeries(")
        assertTrue(list, list.contains("if (!response.isSuccessful || received == null) {") && list.contains("return DeletedSeries.Listed(null, response.code(),"))
        // Its error body is read once (2.3.2): a second read is empty, and the Code a deletion waits by was lost.
        assertEquals(list, 1, Regex("errorBody\\(\\)|protonErrorSuffix\\(").findAll(list).count())
    }

    @Test
    fun `each edit's row is deleted as a calendar app deletes one, and sent at once`() {
        val mark = body("private fun markEditsDeleted(")
        val listed = mark.indexOf("val edits = editsGoingWith(account, provider, seriesRow, series)")
        val named = mark.indexOf("?.let { writeSyncIdBack(provider, account, edit.androidEventId, it.protonEventId) }")
        // Never the sync adapter's delete, which drops the row with its guests: nobody could be told, and a deletion that
        // fails would be forgotten.
        val deleted = mark.indexOf("provider.delete(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, edit.androidEventId), null, null)")
        val kept = mark.indexOf("editsDeletedWith[seriesRow] = edits")
        assertTrue(mark, listed >= 0 && named > listed && deleted > named && kept > deleted)
        assertFalse(mark, mark.contains("asCallerSyncAdapter"))
        val send = body("private suspend fun uploadDeletedRow(")
        val settled = send.indexOf("settleDeleteResponse(")
        val each = send.indexOf(
            "for (edit in editsDeletedWith.remove(row.androidEventId).orEmpty()) { " +
                "uploadDeletedRow(account, provider, edit, calendarContexts, parentExdateLocks, suppressAttendeeEmails, syncResult, tombstoneCount) }"
        )
        assertTrue(send, settled >= 0 && each > settled)
        // Whether it tells anybody is asked where every try comes by, before anything of the deletion is recorded or sent.
        val quiet = send.indexOf("val quiet = suppressAttendeeEmails || isOrganizersOwnEdit(account, provider, row, mapping)")
        assertTrue(send, quiet >= 0 && quiet < send.indexOf("noteDeletionSent(account, mapping, quiet)"))
        assertEquals("for a deleted row, and for a cancelled one whose series is gone", 2, Regex(Regex.escape("isOrganizersOwnEdit(account, provider, ")).findAll(squash(code(adapter))).count())
        // Its own row and its series' alone, so an invitation's is not looked for in a series that is gone.
        val read = squash(code(File("src/main/java/me/proton/sync/calendar/DeletedSeries.kt").readText())).substringAfter("fun liveEdits(")
        assertTrue(read, read.contains("deleted = 1, syncId = c.getString(2), originalId = seriesRow )"))
        assertTrue(read, read.contains(
            "\"\${CalendarContract.Events.DELETED} = 0 AND (\${CalendarContract.Events.ORIGINAL_ID} = ? OR \" + " +
                "\"\${CalendarContract.Events.ORIGINAL_SYNC_ID} = ?)\", arrayOf(seriesRow.toString(), seriesProtonId)"
        ))
        val going = body("private fun editsGoingWith(")
        assertTrue("only events of their own on Proton, in the series' calendar", going.contains(
            "if (m.protonCalendarId == series.protonCalendarId) m.androidEventId?.let { onProton.add(it) }"
        ))
        val own = squash(code(adapter.substringAfter("private fun isOrganizersOwnEdit(").substringBefore("\n    /**")))
        assertTrue(own, own.contains(
            "isSingleEdit(row, mapping) && mapping.cachedIsOrganizer != 0 && " +
                "deletionMayMail(account, provider, mapping, row.androidEventId, suppressAttendeeEmails = false) && " +
                "DeletedSeries.tellsNobody(deletedEditOccurrence(provider, row.androidEventId)) { "
        ))
    }

    @Test
    fun `the upload leaves the changed edits of a deleted series to it, before any of them goes up`() {
        val send = body("private suspend fun sendCancelledSingleEdits(")
        val left = send.indexOf("val rows = leaveEditsToSeries(account, provider, dirtyRows)")
        assertTrue(send, left >= 0 && left < send.indexOf("planCancelledSingleEdits("))
        val leave = body("private fun leaveEditsToSeries(")
        assertTrue(leave, leave.contains("for ((series, changed) in DeletedSeries.changedEdits(dirtyRows)) {"))
        assertTrue(leave, leave.contains("editsGoingWith(account, provider, series.androidEventId, mapping, mapping.cachedIsOrganizer ?: 1)"))
        // Rows that cannot be read: its changed edits wait, none goes up as a change before the series' deletion.
        assertTrue(leave, leave.contains("changed.mapTo(left) { it.androidEventId }"))
        assertTrue(leave, leave.contains("return dirtyRows.filter { it.androidEventId !in left }"))
        // A record that does not say who organises a series with edits is read from Proton before its deletion goes.
        assertTrue(body("private fun deletedRowMapping(").contains(
            "(mapping.cachedIsOrganizer == null && editsGoingWith(account, provider, row.androidEventId, mapping, organizer = 1).isNotEmpty())"
        ))
    }

    @Test
    fun `a changed date that is over tells nobody when its series goes`() {
        // 51 emails for each guest of an old weekly series with 50 changed dates, 44 of them past (review of 2.2.12).
        val adapter = java.io.File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace(Regex("\\s+"), " ")
        assertTrue(adapter.contains("isOrganizersOwnEdit(account, provider, row, mapping) || isPastEditOfGoneSeries(provider, row, mapping)"))
        val rule = adapter.substringAfter("private fun isPastEditOfGoneSeries(").substringBefore("/**")
        // Only one whose series is gone: one deleted by itself is told by its own rule.
        assertTrue(rule, rule.contains("isSingleEdit(row, mapping) && deletedEditOccurrence(provider, row.androidEventId) == CancelledSingleEdits.Occurrence.UNKNOWN && DeletedEventTimes.over( mapping.cachedDtStartLine, mapping.cachedDtEndLine, mapping.cachedTimes,"))
        val zone = java.time.ZoneId.of("Europe/Berlin"); val now = 1_800_000_000_000L; val hour = 3_600_000L
        fun row(start: Long) = List<String?>(EventConflictGuard.SHARED_COLUMNS.size) { null }.toMutableList().also {
            it[EventConflictGuard.COLUMN_DTSTART] = start.toString(); it[EventConflictGuard.COLUMN_DTEND] = (start + hour).toString()
        }
        fun line(start: Long) = "DTSTART;TZID=Europe/Berlin:" + java.time.Instant.ofEpochMilli(start).atZone(zone).format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss"))
        fun lineEnd(start: Long) = line(start + hour).replace("DTSTART", "DTEND")
        fun over(guests: Long?, phone: Long?) = DeletedEventTimes.over(guests?.let(::line), guests?.let(::lineEnd), null, phone?.let(::row), now, zone)
        for (phone in listOf(now - 48 * hour, now + 48 * hour, null)) {
            // By the guests' times, wherever the phone has it: moved to this morning just before, it is still to come for them.
            assertTrue("$phone", over(now - 48 * hour, phone))
            assertFalse("$phone", over(now + 48 * hour, phone))
            assertFalse("still running, $phone", over(now - hour / 2, phone))
        }
        // Without them by the row's own, and without any it is over: no email on a guess.
        assertTrue(over(null, now - 48 * hour)); assertFalse(over(null, now + 48 * hour)); assertTrue(over(null, null))
        // All day: today still goes.
        fun day(at: Long) = "DTSTART;VALUE=DATE:" + java.time.Instant.ofEpochMilli(at).atZone(zone).format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE).take(8)
        assertFalse(DeletedEventTimes.over(day(now), null, null, row(now - 48 * hour), now, zone))
        assertTrue(DeletedEventTimes.over(day(now - 48 * hour), null, null, row(now + 48 * hour), now, zone))
    }

    @Test
    fun `the series waits where the list of its changed dates failed for a passing reason, but not for ever`() {
        val prefs = me.proton.sync.contacts.FakePrefs()
        fun listed(http: Int, code: Int? = null) = DeletedSeries.Listed(null, http, code)
        assertFalse(DeletedSeries.Listed(emptyList()).waits(prefs, "a"))
        // Proton refuses the list: the deletion goes, as through 2.2.11.
        assertFalse(listed(422, 2501).waits(prefs, "a"))
        // The connection, the session or its server: twice it waits, then it goes, whichever of them it was; and the count starts again.
        assertEquals(listOf(true, true, false, true), listOf(503, 429, 401, 503).map { listed(it).waits(prefs, "b") })
        // One read in between starts it again too.
        DeletedSeries.Listed(emptyList()).waits(prefs, "b")
        assertEquals(listOf(true, true, false), List(3) { DeletedSeries.waitsOnceMore(prefs, "b") })
        assertTrue(prefs.all.isEmpty())
        val adapter = java.io.File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace(Regex("\\s+"), " ")
        assertTrue(adapter.contains("if (!bringMissingEdits(account, provider, row, mapping, uploadContext, suppressAttendeeEmails, syncResult)) return"))
    }

    /** As Proton web's getResetPartstatActions: the organiser still saw a "Yes" to a changed date of a series its guest had deleted (2.2.13, B-126). */
    @Test
    fun `with an invited series deleted the answers to its changed occurrences go back to not answered`() {
        for (answered in listOf(3, 1)) assertTrue(DeletedSeries.resetsAnswer(cancelled = false, status = answered))
        for (left in listOf(0, 2, null)) assertFalse("$left", DeletedSeries.resetsAnswer(cancelled = false, status = left))
        assertFalse(DeletedSeries.resetsAnswer(cancelled = true, status = 3))
        // Only for a deletion of the user's own that Proton took, and only of an invitation.
        val adapter = squash(code(File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText()))
        assertTrue(adapter.contains("if (!keepRow && !suppressAttendeeEmails) resetAnswersLeft(account, provider, androidEventId, mapping)"))
        val reset = adapter.substringAfter("private fun resetAnswersLeft(").substringBefore("private fun isOrganizersOwnEdit(")
        assertTrue(reset, reset.contains("if (series.cachedIsOrganizer != 0) return"))
        assertTrue(reset, reset.contains("if (event.isOrganizer != 0 || !DeletedSeries.resetsAnswer(edit.cancelled, mine.status)) continue"))
    }

    /** A meeting deleted instead of answering the question about its two versions (2.2.13, B-126): its guests hold Proton's newer one. */
    @Test
    fun `the cancellation of a deleted meeting is written from Proton's newer copy, which never brings it back`() {
        assertTrue(DeletedEventTimes.isNewer(changeTime = 200, lastModified = 100))
        assertFalse(DeletedEventTimes.isNewer(changeTime = 100, lastModified = 100))
        assertFalse(DeletedEventTimes.isNewer(changeTime = 0, lastModified = -1))
        val adapter = squash(code(File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText()))
        val send = adapter.substringAfter("private suspend fun uploadDeletedRow(").substringBefore("private suspend fun bringNewerCopy(")
        assertTrue(send, send.indexOf("val mapping = bringNewerCopy(") in 0 until send.indexOf("apiClient.syncCalendarEvents("))
        val bring = adapter.substringAfter("private suspend fun bringNewerCopy(").substringBefore("private suspend fun bringMissingEdits(")
        assertTrue(bring, bring.contains("if (mapping.cachedIsOrganizer != 1 || !deletionMayMail(account, provider, mapping, row.androidEventId, quiet)) return mapping"))
        assertTrue(bring, bring.contains("locallyDirtyIds = readDirtyEventIds(provider, row.androidCalId)?.takeIf { LocalEdits.deletedOnPhone(it, row.androidEventId) } ?: return mapping,"))
    }
}
