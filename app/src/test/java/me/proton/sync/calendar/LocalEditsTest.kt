package me.proton.sync.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The download's read of a calendar's rows with unsent changes ([LocalEdits]; 2.2.10, round 9): the edited rows as a set,
 * as every reader of it took them before, and the rows deleted on this phone apart. Up to round 9 the read left the deleted
 * rows out, so the download wrote Proton's newer copy over a tombstone as over any row, and a one-off event's write, which
 * carries DTSTART, gave the deleted event an occurrence again until its deletion went up. Proton's copy still goes into the
 * tombstone and its mapping, without the event's times: the deletion's cancellation is mailed from them (review findings
 * R9CAL-REV-1 and REV-4). Then how the adapter is wired to it, read from its source.
 */
class LocalEditsTest {

    private val adapter by lazy { File(ADAPTER).readText().replace("\r\n", "\n") }

    /** [text] without KDoc, block comment lines and line comments. */
    private fun code(text: String): String =
        text.lines().filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String) = text.replace(Regex("\\s+"), " ")

    private fun body(signature: String): String {
        assertTrue("$signature not found", adapter.contains(signature))
        return squash(code(adapter.substringAfter(signature).substringBefore("\n    }\n")))
    }

    // ---- The read ----

    @Test
    fun `the read keeps the edited rows as the set and the deleted ones apart`() {
        val edits = LocalEdits.of(listOf(1L to false, 2L to true, 3L to false, 4L to true))
        assertEquals(setOf(1L, 3L), edits.toSet())
        assertEquals(setOf(2L, 4L), edits.deleted)
        assertEquals(2, edits.size)
        assertTrue(1L in edits)
        assertFalse("a deleted row is no edited one: the collision guard and the backfill read it as before", 2L in edits)
        assertTrue(edits.containsAll(listOf(1L, 3L)))
        assertFalse(edits.isEmpty())
        // A calendar with deletions alone has no edited row.
        assertTrue(LocalEdits.of(listOf(5L to true)).isEmpty())
        // What the readers do with the set: a copy of it, a union.
        assertEquals(setOf(1L, 3L, 9L), edits + 9L)
    }

    @Test
    fun `a deleted row is told by the read alone, never by a set of another kind`() {
        val edits = LocalEdits.of(listOf(1L to false, 2L to true))
        assertTrue(LocalEdits.deletedOnPhone(edits, 2L))
        assertFalse("an edited row", LocalEdits.deletedOnPhone(edits, 1L))
        assertFalse("a row the read did not take", LocalEdits.deletedOnPhone(edits, 7L))
        // A read that failed stands in as an empty set, which knows of no deleted row, as it knows of no edited one.
        assertFalse(LocalEdits.deletedOnPhone(emptySet(), 2L))
        assertFalse(LocalEdits.deletedOnPhone(setOf(2L), 2L))
    }

    @Test
    fun `as a set it equals any set of its edited rows, and it prints counts only`() {
        val edits = LocalEdits.of(listOf(1L to false, 2L to true, 3L to false))
        assertEquals(setOf(1L, 3L), edits)
        assertEquals(edits, setOf(1L, 3L))
        assertEquals(setOf(1L, 3L).hashCode(), edits.hashCode())
        assertEquals("LocalEdits(dirty=2, deleted=1)", edits.toString())
    }

    // ---- Where it is wired ----

    @Test
    fun `the read takes the deleted rows in the same query and keeps them apart`() {
        val read = body("private fun readDirtyEventIds(")
        // Declared as a set, so the suspend functions that read it compile as before; a LocalEdits all the same.
        assertTrue(read, read.startsWith("provider: ContentProviderClient, androidCalendarId: Long): Set<Long>? {"))
        assertTrue(read, read.contains("arrayOf(CalendarContract.Events._ID, CalendarContract.Events.DELETED),"))
        assertTrue(read, read.contains(
            "\"\${CalendarContract.Events.CALENDAR_ID} = ? AND (\${CalendarContract.Events.DIRTY} = 1 OR \${CalendarContract.Events.DELETED} = 1)\","
        ))
        assertTrue(read, read.contains("cursor.use { c -> while (c.moveToNext()) rows.add(c.getLong(0) to (c.getLong(1) != 0L)) }"))
        assertTrue(read, read.contains("LocalEdits.of(rows)"))
        // The read itself reaches the download's decisions, never a copy that would lose the deleted rows.
        val sync = body("private suspend fun syncCalendarEvents(")
        assertTrue(sync, sync.contains("val dirtyRead: Set<Long>? = readDirtyEventIds(provider, androidCalId)"))
        assertTrue(sync, sync.contains("val locallyDirtyIds: Set<Long> = dirtyRead ?: emptySet()"))
        assertTrue(sync, sync.contains("locallyDirtyIds = locallyDirtyIds,"))
        val repair = body("private suspend fun repairPendingOnSkip(")
        assertTrue(repair, repair.contains("val dirty = readDirtyEventIds(provider, androidCalId)?.takeIf { it.isNotEmpty() } ?: return"))
        assertTrue(repair, repair.contains("locallyDirtyIds = dirty,"))
        val apply = body("private suspend fun applyFetchedEvents(")
        assertTrue(apply, apply.contains("val locallyDirtyIds = ctx.locallyDirtyIds"))
        // To finishUnchangedEvent, classifyLocalCollision and writeFetchedEventRows, as read.
        assertEquals(apply, 3, Regex(Regex.escape("locallyDirtyIds = locallyDirtyIds")).findAll(apply).count())
        assertFalse(apply, apply.contains("locallyDirtyIds.to"))
    }

    @Test
    fun `a tombstone takes Proton's newer copy as its own case, never left for reminders not known and never skipped`() {
        val collision = body("private fun classifyLocalCollision(")
        // The edited rows' guard as before; a tombstone is never one of them.
        assertTrue(collision, collision.contains("val localRowId = existing?.androidEventId if (localRowId != null && localRowId in locallyDirtyIds) {"))
        val deleted = collision.indexOf(
            "if (localRowId != null && LocalEdits.deletedOnPhone(locallyDirtyIds, localRowId)) return LocalCollision.APPLY_TO_DELETED"
        )
        assertTrue(collision, deleted > collision.indexOf("EventConflictGuard.Resolution.CONFLICT -> {"))
        assertTrue(collision, collision.trimEnd().endsWith("return LocalCollision.APPLY_SERVER"))
        assertTrue(collision, deleted < collision.lastIndexOf("return LocalCollision.APPLY_SERVER"))
        // Through the usual apply: its row (writeFetchedEventRows) and its mapping (buildFetchedMapping: SEQUENCE, organiser,
        // guests, times). Only a held or just raised collision is skipped, and only a live event waits for default reminders
        // that could not be read, which a tombstone takes none of.
        val apply = body("private suspend fun applyFetchedEvents(")
        val skip = apply.indexOf("if (collision == LocalCollision.SKIP_EVENT) {")
        val waits = apply.indexOf("if (collision == LocalCollision.APPLY_SERVER && leavesForUnknownDefaults(account, event, ctx, syncResult)) continue")
        assertTrue(apply, skip >= 0 && waits > skip && apply.indexOf("val androidEventId = writeFetchedEventRows(") > waits)
        assertFalse(apply, apply.contains("APPLY_TO_DELETED"))
        // An unchanged event brings nothing its deletion needs: no reminders or colour into the tombstone.
        val unchanged = body("private fun finishUnchangedEvent(")
        val tombstone = unchanged.indexOf("if (localId != null && LocalEdits.deletedOnPhone(locallyDirtyIds, localId)) return backfilledReminders")
        assertTrue(unchanged, tombstone > unchanged.indexOf("val localId = existing.androidEventId"))
        assertTrue(unchanged, tombstone < unchanged.indexOf("backfillMissingReminders(provider, account, localId, toBackfill)"))
        assertTrue(unchanged, tombstone < unchanged.indexOf("settleUnchangedPersonalPart("))
    }

    @Test
    fun `the write into a deleted row carries nothing the provider would show it by`() {
        val write = body("private fun writeFetchedEventRows(")
        // Deleted as the read right before the write gives it, so also for a row deleted since the calendar's read and for an
        // unmapped one the reclaim found (review finding R9CAL-REV-4); by the calendar's read where that one failed.
        val read = write.indexOf("val rowExpansion = effectiveExistingId?.let { expansionToCarry(provider, it, event.id, kept) }")
        val deleted = write.indexOf(
            "val deletedRow = effectiveExistingId != null && (rowExpansion?.let { EventExpansion.isDeleted(it) } == true || " +
                "LocalEdits.deletedOnPhone(locallyDirtyIds, effectiveExistingId))"
        )
        val mapped = write.indexOf("rowDeleted = deletedRow,")
        assertTrue(write, read >= 0 && deleted > read && mapped > deleted && write.indexOf("val results = applyToRow(provider, ops, effectiveExistingId)") > mapped)
        // The guests are recorded from the rows just written, a tombstone's too: it is no edited row.
        assertTrue(write, write.contains("if (androidEventId !in locallyDirtyIds) { recordGuestBaseline(provider, account, calInfo, event, androidEventId, onlyIfAbsent = false) }"))
        // The mapper: none of the columns the provider expands a row from, and DIRTY as the deletion left it, in the update
        // alone; a live row's update carries the whole set (EventExpansionTest).
        val mapper = File("src/main/java/me/proton/sync/calendar/CalendarMapper.kt").readText().replace("\r\n", "\n")
        val ops = squash(code(mapper.substringAfter("internal fun mapToAndroidOps(").substringBefore("\n    }\n")))
        val update = ops.substringAfter("if (existingEventId != null) {")
        val without = update.indexOf("if (rowDeleted) withoutExpansion(values) else if (rowExpansion != null) carryExpansion(values, rowExpansion)")
        assertTrue(update, without > update.indexOf("values.put(CalendarContract.Events.EXDATE, GuestExclusions.merged("))
        assertTrue(update, without < update.indexOf("ContentProviderOperation.newUpdate("))
        val strip = squash(code(mapper.substringAfter("private fun withoutExpansion(").substringBefore("\n    }\n")))
        assertTrue(strip, strip.contains("for (column in EventExpansion.COLUMNS) values.remove(column) values.remove(CalendarContract.Events.DIRTY)"))
        // The attendee rows are written whatever the row's state: the cancellation goes to them.
        assertFalse(update, Regex("attendeeDataTrustworthy && !rowDeleted|rowDeleted[^\n]{0,40}addAttendeeOps").containsMatchIn(update))
        assertEquals("the two reads of a tombstone in the download, and before its deletion (bringNewerCopy, 2.2.13)", 4, Regex(Regex.escape("LocalEdits.deletedOnPhone(")).findAll(squash(code(adapter))).count())
    }

    @Test
    fun `the reclaim takes a deleted row only where no live one carries the event's id`() {
        val reclaim = body("private fun findLocalEventBySyncId(")
        assertTrue(reclaim, reclaim.contains("arrayOf( CalendarContract.Events._ID, CalendarContract.Events.DELETED, CalendarContract.Events.ORIGINAL_SYNC_ID, CalendarContract.Events.STATUS )"))
        assertTrue(reclaim, reclaim.contains("while (live == null && c.moveToNext()) {"))
        assertTrue(reclaim, reclaim.contains("if (isException && !single || single && c.getInt(3) == CalendarContract.Events.STATUS_CANCELED) continue"))
        assertTrue(reclaim, reclaim.contains("if (c.isNull(1) || c.getInt(1) == 0) live = id else if (deleted == null) deleted = id } live ?: deleted }"))
        // Adopted, it is mapped like any row, which is what lets its deletion reach Proton.
        val apply = body("private suspend fun applyFetchedEvents(")
        assertTrue(apply, apply.contains("val effectiveExistingId = existing?.androidEventId ?: reclaimedId"))
        assertTrue(apply, apply.contains("effectiveExistingId = effectiveExistingId,"))
        assertTrue(apply, apply.contains("calendarEventSyncDao.upsert( buildFetchedMapping("))
    }

    @Test
    fun `the deletion's cancellation goes to Proton's guests, at Proton's times`() {
        val mail = body("private fun mailDeletionCancellations(")
        assertTrue(mail, mail.contains(
            "val guests = deletedEventGuests( recorded = prefs.getStringSet(SyncPreferences.eventAttendeesKey(mapping.protonEventId), null), " +
                "onRow = onRow, asSynced = GuestBaseline.asSynced(mapping.guestFingerprint, GuestBaseline.of(onRow, guestOwnAddresses(account.name))), " +
                "sent = prefs.getStringSet(\"invite_sent_\${mapping.protonEventId}\", null).orEmpty() + " +
                "rows.filter { it.status in ANSWERED }.map { it.email }, " +
                "failed = if (mapping.protonEventId in prefs.getStringSet(UNCLEAR_FAILURES, null).orEmpty()) emptySet() " +
                "else prefs.getStringSet(\"invite_failed_\${mapping.protonEventId}\", null).orEmpty() ) + joinedAfterEdit(provider, account, androidEventId, mapping)"
        ))
        assertTrue(mail, mail.contains(
            "val times = DeletedEventTimes.of( mapping.cachedDtStartLine, mapping.cachedDtEndLine, mapping.cachedRrule, " +
                "row = DeletedEventTimes(tomb.dtStartMillis, parts.effectiveDtEndMillis, tomb.allDay == 1, tomb.timezone, parts.rruleStr), " +
                "record = mapping.cachedTimes )"
        ))
        assertTrue(mail, mail.contains(
            "dtStart = times.startMillis, effectiveDtEnd = times.endMillis, allDay = times.allDay, timezone = times.timezone, rruleLine = times.rruleLine,"
        ))
        assertTrue("one above Proton's, which the download recorded", mail.contains("storedSequence = mapping.sequence,"))
        // The mapping the deletion goes on with is read at the upload, after the run's download.
        assertTrue(body("private suspend fun uploadDeletedRow(").contains("val stored = calendarEventSyncDao.getByAndroidId(account.name, row.androidEventId)"))
    }

    @Test
    fun `the mapping of a deleted row records Proton's times, which the row does not take`() {
        // Told by the write itself, which reads the row right before it (review finding R9FIX-REV-1): the row's own columns,
        // from before Proton's change, gave the cancellation the length the event had then.
        val write = body("private fun writeFetchedEventRows(")
        val told = write.indexOf("downloaded.intoDeletedRow = deletedRow")
        assertTrue(write, told > write.indexOf("val results = applyToRow(provider, ops, effectiveExistingId)"))
        val apply = body("private suspend fun applyFetchedEvents(")
        assertTrue(apply, apply.indexOf("val androidEventId = writeFetchedEventRows(") in 0 until apply.indexOf("buildFetchedMapping("))
        assertEquals("the write and the mapping read the same event", 2, Regex("downloaded = downloaded,").findAll(apply).count())
        assertTrue(body("private fun buildFetchedMapping(").contains(
            "cachedTimes = if (downloaded.intoDeletedRow) CalendarMapper.timesAsWritten(vEvent, downloaded.times) else baseline.second,"
        ))
        // The columns a live row would have got: those of the text, or ical4j's where that could not be read.
        val mapper = File("src/main/java/me/proton/sync/calendar/CalendarMapper.kt").readText().replace("\r\n", "\n")
        val times = squash(code(mapper.substringAfter("internal fun timesAsWritten(").substringBefore("\n    }\n")))
        assertTrue(times, times.contains("if (times != null) return SyncedTimes.of(times)"))
        assertTrue(times, times.contains(
            "val values = android.content.ContentValues().also { putIcal4jTimeColumns(it, vEvent) } " +
                "return SyncedTimes.encode(EventConflictGuard.SHARED_COLUMNS.map { values.getAsString(it) })"
        ))
    }

    @Test
    fun `the deletion still goes up, and one Proton refuses for good still brings the event back`() {
        // The upload reads deleted rows whatever their DIRTY.
        val query = body("private fun queryDirtyEvents(")
        assertTrue(query, query.contains(
            "val selection = \"(\${CalendarContract.Events.DIRTY} = 1 OR \${CalendarContract.Events.DELETED} = 1) AND \" +"
        ))
        // A refusal for good: the mapping and the tombstone go, and the calendar is downloaded again, so the next download
        // has no mapping and no row for the event and writes it anew.
        val restore = body("private suspend fun restoreRefusedDelete(")
        val mapping = restore.indexOf("calendarEventSyncDao.deleteByProtonId(account.name, mapping.protonEventId)")
        val row = restore.indexOf("removeTombstone(provider, account, androidEventId)")
        val cursor = restore.indexOf("resetCalendarCursor(account, mapping.protonCalendarId)")
        assertTrue(restore, mapping >= 0 && row > mapping && cursor > row)
        val apply = body("private suspend fun applyFetchedEvents(")
        assertTrue(apply, apply.contains("val reclaimedId = if (existing == null) findLocalEventBySyncId( provider, androidCalId, event.id, single = !extractEventCacheFields(event).recurrenceId.isNullOrBlank() ) else null"))
    }

    private companion object {
        const val ADAPTER = "src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt"
    }
}
