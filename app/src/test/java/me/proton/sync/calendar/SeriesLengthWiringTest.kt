package me.proton.sync.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Where the conversion of an event a calendar app saved in a shape the provider's clean-up of a sync adapter's write leaves
 * without a length is wired (SeriesLengths, 2.2.10, the other side of B-016: a series with DTEND and no DURATION, a one-off
 * event or a single edit with DURATION and no DTEND), which a JVM test cannot run: before every write of the app's sync
 * adapter that can reach such a row. Each calendar sync converts the account's rows as it starts and again before its
 * upload, the upload converts the row it is about to read, a Local to Remote full re-sync converts before its stamps and
 * again before its mark, and the writes outside a sync convert their row first. The last test lists every file that builds
 * a sync-adapter URI for event rows, each with how its writes are covered, so a new one is looked at.
 */
class SeriesLengthWiringTest {

    private fun source(path: String) = File("src/main/java/me/proton/sync/$path").readText().replace("\r\n", "\n")

    /** [text] without KDoc, block comment lines and line comments; the code lines keep their indentation. */
    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    /** The text of the function that starts with [signature], up to its closing brace at four spaces. */
    private fun body(src: String, signature: String): String {
        assertTrue("$signature not found", src.contains(signature))
        return squash(code(src.substringAfter(signature).substringBefore("\n    }\n")))
    }

    private fun inOrder(text: String, vararg parts: String) {
        var at = -1
        for (p in parts) {
            val i = text.indexOf(p, at + 1)
            assertTrue("'$p' not found after position $at in: $text", i > at)
            at = i
        }
    }

    private val calendar = source("calendar/CalendarSyncAdapter.kt")

    @Test
    fun `each calendar sync converts the account's rows as it starts, before any of its writes, and outside performCalendarSync`() {
        val run = body(calendar, "private fun doPerformSync(")
        inOrder(
            run,
            "SyncUtils.runUninterruptible {",
            "convertSeriesLengths(account, provider, null, \"as the sync starts\")",
            "performCalendarSync(account, provider, syncResult, triggerType)",
        )
        assertFalse("performCalendarSync keeps its size", body(calendar, "private suspend fun performCalendarSync(").contains("convertSeriesLengths"))
    }

    @Test
    fun `and again before the upload reads its rows, and for the row an upload is about to read`() {
        inOrder(
            body(calendar, "private suspend fun uploadDirtyEvents("),
            "convertSeriesLengths(account, provider, null, \"before the upload\")",
            "uploadDirtyRows(account, provider, syncResult, calendars)",
        )
        val read = body(calendar, "private fun readEventRow(")
        inOrder(
            read,
            "CalendarContract.Events.ACCOUNT_NAME, CalendarContract.Events.ACCOUNT_TYPE",
            "var dtEndMillis = cursor.getLong(4)",
            "var durationStr = cursor.getString(10)",
            "val lengthAtRisk = SeriesLengths.lengthAtRisk(rawRrule, rdate, if (cursor.isNull(4)) null else cursor.getString(4), durationStr)",
            "cursor.close()",
            "if (lengthAtRisk && owner != null) { convertSeriesLengths(owner, provider, listOf(androidEventId), \"before its upload\")",
            // The row read says what the row holds now (review finding DTEND-5): both columns follow the conversion.
            "durationStr = it.after[EventConflictGuard.COLUMN_DURATION]",
            "dtEndMillis = it.after[EventConflictGuard.COLUMN_DTEND]?.toLongOrNull() ?: 0L",
            "return LocalEventRow(",
            "dtEndMillis = dtEndMillis,",
            "durationStr = durationStr,",
        )
        // Only this app's account names the sync adapter's write.
        assertTrue(read, read.contains("cursor.getString(21) == ProtonSyncApp.ACCOUNT_TYPE"))
        // The upload's suspend functions do not grow for it: they call readEventRow as before.
        assertTrue(calendar.contains("val row = readEventRow(provider, androidEventId) ?: return UploadOutcome.DONE"))
    }

    @Test
    fun `the conversion in a sync restores lengths already lost, keeps the mappings' baselines in step and never stops the run`() {
        val convert = body(calendar, "private fun convertSeriesLengths(")
        inOrder(
            convert,
            "SeriesLengths.passCalendars(provider, account, calendarEventSyncDao, FullResyncCalendar.calendarIds(provider, account))",
            "} else SeriesLengths.passRows(provider, account, calendarEventSyncDao, ids)",
            "} catch (e: Exception) {",
            "return emptyList()",
            "if (pass.eventful) {",
            "pass.summary()",
            "return pass.written",
        )
        val lengths = source("calendar/SeriesLengths.kt")
        // The account's pass: the lost rows read first, the rows at risk converted, the lost ones restored, and whatever
        // failed on the way (a read, a row's write), the baselines of every row written follow it (review finding DTEND-4).
        val pass = body(lengths, "suspend fun passCalendars(")
        inOrder(
            pass,
            "val lost = ResyncFingerprint.readStates(q, inCalendars(calIds, LOST_SQL), args)",
            "write(provider, account, q, ResyncFingerprint.readStates(q, inCalendars(calIds, SHAPE_SQL), args).mapNotNull(::conversion), done)",
            "val records = records(dao, account.name, lost.map { it.id })",
            "write(provider, account, q, lost.mapNotNull { restoration(it, records[it.id]) }, done)",
            "} catch (e: Exception) { done.fail(e) }",
            "return done.finish(dao, account.name)",
        )
        inOrder(
            squash(code(lengths.substringAfter("private class Written {").substringBefore("\n    }\n"))),
            "suspend fun finish(dao: CalendarEventSyncDao, accountName: String): Pass {",
            "val (changed, rebaselineFailure) = SeriesLengths.rebaseline(dao, accountName, rows)",
            "rebaselineFailure?.let { fail(it) }",
        )
        inOrder(
            body(lengths, "suspend fun rebaseline("),
            "val byRow = converted.filter { it.baselinesFollow }.associateBy { it.id }",
            "dao.getByAndroidIds(accountName, chunk)",
            "} catch (e: Exception) { failure = failure ?: e continue }",
            "rebaselined(m.sharedFingerprint, m.cachedTimes, c.before, c.after) ?: continue",
            "dao.setBaseline(accountName, m.protonEventId, fingerprint, times)",
            "} catch (e: Exception) { failure = failure ?: e }",
        )
        // A one-off event's restore leaves its baselines: the epoch its upload sent before 2.2.10 must not read as Proton's end.
        assertTrue(body(lengths, "private fun restoration(").contains("baselinesFollow = isSeries(s.shared)"))
        assertTrue(body(lengths, "private fun conversion(").contains("baselinesFollow = true"))
        // The rows passes convert without restoring.
        assertTrue(lengths.contains("convertRows(provider, account, ids).finish(dao, account.name)"))
        assertTrue(lengths.contains("= convertRows(provider, account, ids).pass(0)"))
    }

    @Test
    fun `the conversion writes the length and nulls the other column in one sync-adapter update of the row as read`() {
        val lengths = source("calendar/SeriesLengths.kt")
        val write = body(lengths, "private fun write(")
        inOrder(
            write,
            // The rows' whole expansion set, read before any write: the update carries it (EventExpansion, 2.2.10), as the
            // provider expands a row again only from an update that carries DTSTART, and then from the update's own values.
            "val sets = EventExpansion.read(q, plans.map { it.state.id })",
            "val uri = SyncUtils.asCallerSyncAdapter(Events.CONTENT_URI, account)",
            "val row = sets[s.id]?.let { EventExpansion.rowOf(s.shared, it) } ?: continue",
            "val carried = lengthWrite(row, p.after) ?: continue",
            "val stamp = restamp(s.stamp, s.shared, p.after, s.deleted, guests[s.id].orEmpty())",
            "val values = EventExpansion.contentValues(carried).apply {",
            "if (stamp != null) put(ResyncFingerprint.STAMP_COLUMN, stamp)",
            "val (selection, args) = recheck(s.id, row, s.stamp, withStamp = stamp != null)",
            "try {",
            "provider.update(uri, values, selection, args)",
            // A row whose write throws is left for the next pass; the others are still written (review finding DTEND-4).
            "} catch (e: Exception) { done.failed.add(s.id) done.fail(e) }",
        )
        // The new length in DTEND or DURATION and the other column NULL, the rest of the set as read.
        val carry = body(lengths, "fun lengthWrite(")
        assertTrue(carry, carry.contains(
            "EventExpansion.written( row, mapOf( Events.DTEND to after[EventConflictGuard.COLUMN_DTEND]?.toLongOrNull(), " +
                "Events.DURATION to after[EventConflictGuard.COLUMN_DURATION], ) )"
        ))
        // The directory: an Events/<id> URI refuses a selection.
        assertFalse(write.contains("withAppendedId"))
        // The rows passes read the rows at risk of either shape only.
        val rows = body(lengths, "private fun convertRows(provider: ContentProviderClient,")
        assertTrue(rows, rows.contains("\${Events._ID} IN (\${chunk.joinToString(\",\") { \"?\" }}) AND \$SHAPE_SQL"))
        assertTrue(rows, rows.contains("states.mapNotNull(::conversion)"))
        assertTrue(lengths.contains("val SHAPE_SQL: String = \"((\$SERIES_SHAPE_SQL) OR (\$SINGLE_SHAPE_SQL))\""))
        assertTrue(lengths.contains("val LOST_SQL: String = \"((\$SERIES_LOST_SQL) OR (\$SINGLE_LOST_SQL))\""))
    }

    @Test
    fun `a Local to Remote full re-sync converts before its stamps and again before its mark, and the first failure stops it`() {
        val activity = source("settings/SyncSettingsActivity.kt")
        val prep = body(activity, "private fun performFullResyncLocalToRemote(")
        inOrder(
            prep,
            "FullResyncPreparation.open(applicationContext, prepared, account, abAccount, section)",
            "convertSeriesForResync(account, calIds, \"before the stamps\").failure?.let { throw it }",
            "stampResyncEvents(account, calIds, prepared.recordOf(FullResyncRecord.TYPE_CALENDAR))",
            "convertSeriesForResync(account, calIds, \"before the mark\")",
            "put(android.provider.CalendarContract.Events.DIRTY, 1)",
        )
        val convert = body(activity, "private suspend fun convertSeriesForResync(")
        inOrder(
            convert,
            "SeriesLengths.passCalendars(it, account, syncDatabase.calendarEventSyncDao(), calIds)",
            "if (pass.eventful) {",
            "pass.summary()",
            "return pass",
        )
        assertFalse("the pass reports its failure, the caller decides", convert.contains("catch"))
    }

    @Test
    fun `the writes outside a sync convert their row first`() {
        // "Keep Proton's" on a collision prompt: DIRTY = 0 as the sync adapter.
        val keepRemote = body(source("calendar/EventConflictReceiver.kt"), "private fun clearDirty(")
        inOrder(
            keepRemote,
            "SeriesLengths.passRows(context.contentResolver, Account(accountName, ProtonSyncApp.ACCOUNT_TYPE), listOf(androidEventId))",
            "EventConflictGuard.droppedEdit(syncId, status, protonEventId, mapped)",
            "context.contentResolver.update(uri, values, null, null)",
        )
        // The debug fixtures that write such a row's times or ids as the sync adapter.
        // Their write carries the row's whole expansion set (EventExpansion, 2.2.10); a deleted row is refused first
        // (review finding R7-CALDL-REV-4).
        val shifted = "EventExpansion.update(provider, account, eventId) { set -> " +
            "if (EventExpansion.isDeleted(set)) null else EventExpansion.shifted(set, shift) }"
        inOrder(
            body(source("calendar/CalendarDownloadDebug.kt"), "suspend fun windowFixture("),
            "if (deletedOnPhone(resolver, eventId)) {",
            "SeriesLengths.passRows(resolver, account, listOf(eventId))",
            "val row = resolver.query(",
            shifted,
        )
        inOrder(
            body(source("calendar/TimeZoneDebugCommands.kt"), "suspend fun retimeFixture("),
            "if (CalendarDownloadDebug.deletedOnPhone(resolver, eventId)) {",
            "SeriesLengths.passRows(resolver, account, listOf(eventId))",
            "val row = resolver.query(",
            shifted,
        )
        // The remote-removal fixture re-links the event's single edits too: they are converted with it.
        val removal = source("settings/RemoteRemovalDebug.kt")
        inOrder(
            body(removal, "private suspend fun rename("),
            "keepLengths(provider, account, row, androidCalId, mapping.protonEventId)",
            "put(CalendarContract.Events._SYNC_ID, madeUp)",
            "put(CalendarContract.Events.ORIGINAL_SYNC_ID, madeUp)",
        )
        inOrder(
            body(removal, "private fun keepLengths("),
            "\"\${CalendarContract.Events.CALENDAR_ID} = ? AND \${CalendarContract.Events.ORIGINAL_SYNC_ID} = ?\"",
            "SeriesLengths.passRows(provider, account, listOf(row) + edits)",
        )
        // The hold prompt reads a series' length exactly: "P0S" is no length, not an hour.
        assertTrue(source("calendar/NewEventHolds.kt").contains("UploadTimes.endMillis(start, start, duration, series = true)"))
    }

    @Test
    fun `every file that builds a sync-adapter URI for event rows is accounted for`() {
        val covered = mapOf(
            "SyncUtils.kt" to "clearCalendarEventDirtyFlag: the upload's and the download's DIRTY = 0, inside a sync",
            "backup/ImportManager.kt" to "deletes rows before a restore",
            "calendar/CalendarDownloadDebug.kt" to "window_fixture converts first; stale_fixture refuses a row with an unsent edit or deletion, " +
                "which a row at risk always has (a calendar app's write sets DIRTY)",
            "calendar/CalendarLeavesPhone.kt" to "deletes the rows of a calendar that leaves the phone, or of the whole account",
            "calendar/CalendarMapper.kt" to "the download writes Proton's copy (a series with DURATION, B-016, another row with " +
                "DTEND) and cancelled occurrences, whose length shows nowhere",
            "calendar/CalendarSyncAdapter.kt" to "inside a sync: converted as it starts, before the upload, and in readEventRow",
            "calendar/EventExpansion.kt" to "the update of a column of the expansion set (writeGuestColumn and writeParentExdates " +
                "inside a sync, after its conversions; window_fixture and retime_fixture, which convert first; stale_fixture, " +
                "which refuses a row with an unsent edit): it carries the row's set as read, the length as converted",
            "calendar/CalendarRunNotes.kt" to "writes nothing: the assert query at the head of the download's batch",
            "calendar/CancelledEditRepair.kt" to "marks single edits already cancelled DIRTY inside the upload, after the pass " +
                "before it; a cancelled row's length shows nowhere, and its deletion on Proton sends no times",
            "calendar/ChurnFixture.kt" to "read-only calendars only, which no calendar app writes to",
            "calendar/EventCacheDebug.kt" to "legacy_fixture cancelled cancels the row, whose length then shows nowhere; its " +
                "other modes change only the mapping",
            "calendar/EventConflictReceiver.kt" to "Keep Proton's converts first",
            "calendar/FullResyncCalendar.kt" to "the Remote to Local settle's DIRTY = 0, inside a sync before the upload; a Local to " +
                "Remote preparation's (unmark: an edit dropped with Keep Proton's meanwhile) after its conversions, on rows still " +
                "as stamped, which are converted ones",
            "calendar/GuestExclusions.kt" to "marks cancelled occurrences inside the upload, after the pass before it, which " +
                "converts one saved with DURATION too",
            "calendar/KeptDates.kt" to "marks a changed date of an invited series inside its upload, after the pass before it, which " +
                "converts every row about to go up; and deletes such rows",
            "calendar/NewEventHolds.kt" to "reads, and takes stamps off rows still as stamped, which are converted ones",
            "calendar/RangeTrimPass.kt" to "deletes old rows",
            "calendar/ResyncFingerprint.kt" to "stamps: after the conversion of the preparation or of the sync; the unstamps " +
                "of Move and Publish (NewEventHolds, NewEventHoldActions), of Keep mine (EventConflictReceiver) and of the " +
                "preparation itself (FullResyncCalendar.release) take only rows still as stamped, which are converted ones",
            "calendar/SentCreate.kt" to "a new event's UID and what is kept of its create, in the upload after readEventRow's conversion of " +
                "the row; taken off there, or at the next sync's start after its conversion",
            "calendar/SeriesLengths.kt" to "the conversion itself",
            "settings/BulkDeletionDebug.kt" to "deletes rows",
            "settings/RemoteRemovalDebug.kt" to "converts the row and its single edits first",
            "settings/SyncSettingsActivity.kt" to "Local to Remote converts before its stamps and before its mark; Remote to Local deletes",
        )
        val root = File("src/main/java/me/proton/sync")
        val uri = Regex("asCallerSyncAdapter\\((ContentUris\\.withAppendedId\\()?(android\\.provider\\.)?(CalendarContract\\.)?Events\\.CONTENT_URI")
        val found = root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { f -> f.readText().let { uri.containsMatchIn(it) || (it.contains("CALLER_IS_SYNCADAPTER") && it.contains("Events.CONTENT_URI")) } }
            .map { it.relativeTo(root).path.replace('\\', '/') }
            .toSortedSet()
        assertEquals(
            "a file that writes event rows as the sync adapter must leave a series saved with DTEND and no DURATION, and a " +
                "one-off event or a single edit saved with DURATION and no DTEND, its length (SeriesLengths): convert the row " +
                "before its write, or say here why it need not",
            covered.keys.toSortedSet(), found
        )
    }
}
