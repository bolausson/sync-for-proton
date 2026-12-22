package me.proton.sync.calendar

import android.provider.CalendarContract
import me.proton.sync.SyncPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * The one-time repair of single edits of Proton's that a calendar app cancelled under 2.2.9 or earlier (CancelledEditRepair,
 * 2.2.10, review finding F1 of the merge of B-119). Those versions sent only the date, as an EXDATE of the series, and cleared
 * the row; 2.2.10 deletes such an edit as Proton web does, but only from a dirty row, so an edit cancelled before the update
 * stayed on Proton until it changed there. The repair hands the rows cancelled on this phone since their last sync to the
 * upload once. The series' update for their dates mails nobody; the guests of an occurrence still to come get its
 * cancellation, those of a past one nothing (the owner's decision of 2026-12-19, "Email future ones"). Made-up values only.
 */
class CancelledEditRepairTest {

    private val adapter: String by lazy { File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace("\r\n", "\n") }

    private fun code(text: String): String =
        text.lines()
            .filterNot { it.trim().let { t -> t.startsWith("*") || t.startsWith("/*") || t.startsWith("//") } }
            .joinToString("\n") { it.substringBefore(" // ") }

    private fun squash(text: String): String = text.replace(Regex("\\s+"), " ")

    private fun body(signature: String): String {
        assertTrue("$signature not found", adapter.contains(signature))
        return squash(code(adapter.substringAfter(signature).substringBefore("\n    }\n")))
    }

    private val statusIndex = EventConflictGuard.SHARED_COLUMNS.indexOf(CalendarContract.Events.STATUS)

    /** A single edit's shared values (EventConflictGuard.SHARED_COLUMNS), made-up, with its STATUS [status]. */
    private fun edit(status: String?, title: String = "Made-up moved meeting"): List<String?> =
        listOf(title, null, null, "1796551200000", "1796554800000", null, "0", null, null, null, "Europe/Berlin", status, "0")

    @Test
    fun `a row cancelled on this phone since its last sync differs from its baseline by its STATUS alone`() {
        assertEquals(11, statusIndex)
        val cancelled = edit(CalendarContract.Events.STATUS_CANCELED.toString())
        // As the download wrote it: confirmed, tentative, or with no STATUS at all.
        for (before in listOf(CalendarContract.Events.STATUS_CONFIRMED.toString(), CalendarContract.Events.STATUS_TENTATIVE.toString(), null, "")) {
            assertTrue("$before", CancelledEditRepair.cancelledOnPhone(cancelled, EventConflictGuard.fingerprintOf(edit(before))))
        }
        // Proton's own cancelled single edit: as last synced, left alone.
        assertFalse(CancelledEditRepair.cancelledOnPhone(cancelled, EventConflictGuard.fingerprintOf(cancelled)))
        // Something else changed too (the download's newer copy, an edit): not told by STATUS alone, left alone.
        assertFalse(CancelledEditRepair.cancelledOnPhone(cancelled, EventConflictGuard.fingerprintOf(edit("1", "Made-up other title"))))
        // No baseline (a record last written before 1.6.25): not told.
        assertFalse(CancelledEditRepair.cancelledOnPhone(cancelled, null))
        // A row that is not cancelled, or a short read: never taken.
        assertFalse(CancelledEditRepair.cancelledOnPhone(edit("1"), EventConflictGuard.fingerprintOf(edit("0"))))
        assertFalse(CancelledEditRepair.cancelledOnPhone(listOf("Made-up"), EventConflictGuard.fingerprintOf(edit("1"))))
    }

    @Test
    fun `only live, clean, cancelled exception rows of Proton's are looked at, and marked only while still so`() {
        val (selection, args) = CancelledEditRepair.selection(listOf(7L, 9L))
        assertEquals(
            "${CalendarContract.Events._ID} IN (?,?) AND ${CalendarContract.Events.ORIGINAL_ID} IS NOT NULL AND " +
                "${CalendarContract.Events.STATUS} = ? AND ${CalendarContract.Events.DELETED} = 0 AND ${CalendarContract.Events.DIRTY} = 0 AND " +
                "NOT (${CancelledExdates.NO_PROTON_EVENT_SQL})",
            selection
        )
        assertEquals(listOf("7", "9", CalendarContract.Events.STATUS_CANCELED.toString()), args.toList())
        assertEquals(
            "${CalendarContract.Events._ID} = ? AND ${CalendarContract.Events.DELETED} = 0 AND ${CalendarContract.Events.DIRTY} = 0 AND " +
                "${CalendarContract.Events.STATUS} = ${CalendarContract.Events.STATUS_CANCELED}",
            CancelledEditRepair.MARK_SELECTION
        )
        val repair = squash(code(File("src/main/java/me/proton/sync/calendar/CancelledEditRepair.kt").readText()))
        // On the table's uri, as the sync adapter: the provider ignores a selection given with a row's uri.
        assertTrue(repair, repair.contains(
            "provider.update( SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account), " +
                "ContentValues().apply { put(CalendarContract.Events.DIRTY, 1) }, MARK_SELECTION, arrayOf(id.toString()) ) > 0"
        ))
        assertTrue(repair, repair.contains(".filter { cancelledOnPhone(it.shared, baselines[it.id]) }"))
    }

    @Test
    fun `the record of the rows handed over reads back what it wrote and drops what it cannot read`() {
        assertEquals(setOf(3L, 41L), CancelledEditRepair.parseIds(setOf("3", " 41 ", "made-up", "")))
        assertEquals(emptySet<Long>(), CancelledEditRepair.parseIds(null))
        assertEquals(setOf("3", "41"), CancelledEditRepair.formatIds(setOf(3L, 41L)))
        assertEquals(
            "Repair of single edits cancelled on this phone before 2.2.10: 2 found, 1 handed to the upload, which deletes them on " +
                "Proton as its web does, mailing the guests of an occurrence still to come its cancellation where cancellations " +
                "are sent, and nobody else",
            CancelledEditRepair.summary(2, 1)
        )
    }

    // ---- Past or still to come (the owner's decision of 2026-12-19, "Email future ones") ----

    private val utc: ZoneId = ZoneOffset.UTC
    private val berlin: ZoneId = ZoneId.of("Europe/Berlin")
    private val newYork: ZoneId = ZoneId.of("America/New_York")
    private val tokyo: ZoneId = ZoneId.of("Asia/Tokyo")
    private val kiritimati: ZoneId = ZoneId.of("Pacific/Kiritimati")
    private val pagoPago: ZoneId = ZoneId.of("Pacific/Pago_Pago")

    private fun at(text: String, zone: ZoneId): Long = LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli()

    private fun utcMidnight(date: String): Long = LocalDate.parse(date).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

    @Test
    fun `a timed occurrence has passed once its end is before now, in every zone alike`() {
        val start = at("2026-12-20T10:00", berlin)
        val end = at("2026-12-20T11:30", berlin)
        for (zone in listOf(utc, berlin, newYork, tokyo, kiritimati, pagoPago)) {
            // Before it, during it (it has started, not ended), at its very end: still to come, its guests told.
            assertEquals("$zone", false, CancelledEditRepair.occurrencePassed(start, end, null, false, at("2026-12-19T09:00", berlin), zone))
            assertEquals("$zone", false, CancelledEditRepair.occurrencePassed(start, end, null, false, at("2026-12-20T11:00", berlin), zone))
            assertEquals("$zone", false, CancelledEditRepair.occurrencePassed(start, end, null, false, end, zone))
            // Once it ended: passed, quiet.
            assertEquals("$zone", true, CancelledEditRepair.occurrencePassed(start, end, null, false, end + 1, zone))
        }
        // No DTEND: DTSTART plus DURATION (a calendar app's one-off shape), else DTSTART alone.
        assertEquals(false, CancelledEditRepair.occurrencePassed(start, null, "PT1H30M", false, end - 1, utc))
        assertEquals(true, CancelledEditRepair.occurrencePassed(start, null, "PT1H30M", false, end + 1, utc))
        assertEquals(false, CancelledEditRepair.occurrencePassed(start, null, "P5400S", false, end, utc))
        assertEquals(true, CancelledEditRepair.occurrencePassed(start, null, null, false, start + 1, utc))
        assertEquals(true, CancelledEditRepair.occurrencePassed(start, null, "not a length", false, start + 1, utc))
        // An end before the start is the start.
        assertEquals(true, CancelledEditRepair.occurrencePassed(start, start - 3_600_000, null, false, start + 1, utc))
        assertEquals(false, CancelledEditRepair.occurrencePassed(start, start - 3_600_000, null, false, start, utc))
        // No start: not told (the caller keeps it quiet).
        assertNull(CancelledEditRepair.occurrencePassed(null, end, null, false, end + 1, utc))
    }

    @Test
    fun `an all-day occurrence is read on UTC's dates, as the provider reads it, and has passed once its last day is before today here`() {
        // 2026-12-20, one day: the provider holds its UTC midnights, whatever the phone's zone.
        val day = utcMidnight("2026-12-20")
        val next = utcMidnight("2026-12-21")
        // Today in the phone's zone decides, not UTC's: late on the 20th in New York it is the 21st in UTC, and the occurrence
        // is still today's there; early on the 21st in Tokyo it is still the 20th in UTC, and the occurrence is yesterday's.
        assertEquals(false, CancelledEditRepair.occurrencePassed(day, next, null, true, at("2026-12-20T23:30", newYork), newYork))
        assertEquals(true, CancelledEditRepair.occurrencePassed(day, next, null, true, at("2026-12-21T00:30", tokyo), tokyo))
        assertEquals(false, CancelledEditRepair.occurrencePassed(day, next, null, true, at("2026-12-20T23:59", tokyo), tokyo))
        assertEquals(true, CancelledEditRepair.occurrencePassed(day, next, null, true, at("2026-12-21T00:00", newYork), newYork))
        // The zones furthest apart: UTC+14 is on the 21st while UTC-11 is still on the 20th, at one instant.
        val instant = at("2026-12-20T12:00", utc)
        assertEquals(true, CancelledEditRepair.occurrencePassed(day, next, null, true, instant, kiritimati))
        assertEquals(false, CancelledEditRepair.occurrencePassed(day, next, null, true, instant, pagoPago))
        // Before its day it is still to come in any zone.
        for (zone in listOf(utc, newYork, tokyo, kiritimati, pagoPago)) {
            assertEquals("$zone", false, CancelledEditRepair.occurrencePassed(day, next, null, true, at("2026-12-19T12:00", zone), zone))
        }
        // Several days (the 20th to the 22nd, its end the 23rd's UTC midnight): it goes on until its last day is over.
        val longEnd = utcMidnight("2026-12-23")
        assertEquals(false, CancelledEditRepair.occurrencePassed(day, longEnd, null, true, at("2026-12-22T20:00", berlin), berlin))
        assertEquals(true, CancelledEditRepair.occurrencePassed(day, longEnd, null, true, at("2026-12-23T00:01", berlin), berlin))
        // No DTEND: DURATION (P1D, P3D), else the start's day; an end at its start is the start's day too.
        assertEquals(false, CancelledEditRepair.occurrencePassed(day, null, "P1D", true, at("2026-12-20T22:00", berlin), berlin))
        assertEquals(true, CancelledEditRepair.occurrencePassed(day, null, "P1D", true, at("2026-12-21T00:01", berlin), berlin))
        assertEquals(false, CancelledEditRepair.occurrencePassed(day, null, "P3D", true, at("2026-12-22T22:00", berlin), berlin))
        assertEquals(false, CancelledEditRepair.occurrencePassed(day, null, null, true, at("2026-12-20T22:00", berlin), berlin))
        assertEquals(true, CancelledEditRepair.occurrencePassed(day, day, null, true, at("2026-12-21T00:01", berlin), berlin))
    }

    @Test
    fun `a repaired row goes quietly when its occurrence has passed or its time cannot be read`() {
        val now = at("2026-12-19T12:00", berlin)
        fun shared(dtStart: String?, dtEnd: String?, allDay: String?, duration: String? = null): List<String?> =
            listOf("Made-up moved meeting", null, null, dtStart, dtEnd, duration, allDay, null, null, null, "Europe/Berlin", "2", "0")
        // Still to come: its guests get its cancellation.
        assertFalse(CancelledEditRepair.quiet(shared("${now + 3_600_000}", "${now + 7_200_000}", "0"), now, berlin))
        assertFalse(CancelledEditRepair.quiet(shared("${utcMidnight("2026-12-19")}", "${utcMidnight("2026-12-20")}", "1"), now, berlin))
        assertFalse(CancelledEditRepair.quiet(shared("${now + 3_600_000}", null, null, "PT1H"), now, berlin))
        // Passed: nobody.
        assertTrue(CancelledEditRepair.quiet(shared("${now - 7_200_000}", "${now - 3_600_000}", "0"), now, berlin))
        assertTrue(CancelledEditRepair.quiet(shared("${utcMidnight("2026-12-18")}", "${utcMidnight("2026-12-19")}", "1"), now, berlin))
        // Not told: no start, an unreadable one, a row that could not be read, a short read. Quiet, as every such row was.
        assertTrue(CancelledEditRepair.quiet(shared(null, "${now + 7_200_000}", "0"), now, berlin))
        assertTrue(CancelledEditRepair.quiet(shared("soon", "${now + 7_200_000}", "0"), now, berlin))
        assertTrue(CancelledEditRepair.quiet(null, now, berlin))
        assertTrue(CancelledEditRepair.quiet(listOf("Made-up"), now, berlin))
        // The columns it reads are the shared ones', as the plan read them.
        assertEquals(
            listOf(CalendarContract.Events.DTSTART, CalendarContract.Events.DTEND, CalendarContract.Events.DURATION, CalendarContract.Events.ALL_DAY),
            listOf(
                EventConflictGuard.COLUMN_DTSTART, EventConflictGuard.COLUMN_DTEND, EventConflictGuard.COLUMN_DURATION,
                EventConflictGuard.COLUMN_ALL_DAY
            ).map { EventConflictGuard.SHARED_COLUMNS[it] }
        )
    }

    @Test
    fun `the repair runs once per account before the upload reads its rows, and mails only the guests of occurrences still to come`() {
        // Before the upload reads its rows, inside the upload's finally that posts the rejected-events notice.
        val events = body("private suspend fun uploadDirtyEvents(")
        assertTrue(events, events.indexOf("runCancelledEditRepair(account, provider)") in 0 until events.indexOf("uploadDirtyRows(account, provider, syncResult, calendars)"))
        val run = body("private fun runCancelledEditRepair(")
        val done = run.indexOf("if (prefs.getBoolean(key, false)) return")
        val records = run.indexOf("if (!m.cachedRecurrenceId.isNullOrBlank()) baselines[id] = baseline")
        val found = run.indexOf("val found = CancelledEditRepair.candidates(ResyncFingerprint.queryOf(provider), baselines)")
        // The record on disk before the first mark (review finding CAL-DL-1): a mark that throws, or the process ending
        // between the marks and the record, left dirty rows no record named, which went up with emails and which no later
        // repair (clean rows only) found again. A record that cannot be written marks nothing this run.
        val quiet = run.indexOf(
            "if (found.isNotEmpty() && !prefs.edit().putStringSet(quietKey, CancelledEditRepair.formatIds(recorded + found)).commit()) {"
        )
        val noRecord = run.indexOf("its record could not be written); the next sync tries again\") return }")
        val marked = run.indexOf("val marked = found.filterTo(LinkedHashSet()) { CancelledEditRepair.mark(provider, account, it) }")
        // A row that changed since the read is not marked: it leaves the record again.
        val trimmed = run.indexOf(
            "if (marked.size < found.size) prefs.edit().putStringSet(quietKey, CancelledEditRepair.formatIds(recorded + marked)).apply()"
        )
        val flag = run.indexOf("prefs.edit().putBoolean(key, true).apply()")
        assertTrue(run, done >= 0 && records > done && found > records && quiet > found && noRecord > quiet && marked > noRecord &&
            trimmed > marked && flag > trimmed)
        assertFalse(run, run.contains("formatIds(quiet)).apply()"))
        // A failure leaves it for the next sync, the run unharmed.
        assertTrue(run, run.contains("} catch (e: Exception) { SyncLog.w(TAG,"))
        assertFalse(adapter.contains("suspend fun runCancelledEditRepair("))
        // The rows it handed over that still wait, read at each upload.
        val step = body("private suspend fun sendCancelledSingleEdits(")
        assertTrue(step, step.contains("val repaired = repairedRowsWaiting(account, provider)"))
        val waiting = body("private fun repairedRowsWaiting(")
        assertTrue(waiting, waiting.contains("val waiting = CancelledEditRepair.stillWaiting(provider, recorded) ?: return recorded"))
        assertTrue(waiting, waiting.contains("if (waiting.isEmpty()) prefs.edit().remove(key).apply()"))
        // Each one's deletion judged by its occurrence's time at the clock's time now, from the shared values the plan read
        // (a tombstone's read for it): quiet only when it has passed.
        val deletion = body("private fun singleEditDeletion(")
        assertTrue(deletion, deletion.contains("if (row.androidEventId !in repaired) return SingleEditDeletion(row, mapping, context, tombstone, seriesGone = seriesGone)"))
        assertTrue(deletion, deletion.contains("val values = shared ?: EventConflictGuard.readSharedValues(provider, row.androidEventId)"))
        assertTrue(deletion, deletion.contains(
            "val quiet = CancelledEditRepair.quiet(values, System.currentTimeMillis(), java.time.ZoneId.systemDefault())"
        ))
        assertTrue(deletion, deletion.contains("return SingleEditDeletion(row, mapping, context, tombstone, repaired = true, quiet = quiet, seriesGone = seriesGone)"))
        val plan = body("private fun planCancelledSingleEdits(")
        assertTrue(plan, plan.contains("plan.edits.add(singleEditDeletion(provider, row, known, uploadContext, tombstone = true, repaired, shared = null))"))
        val live = body("private fun planCancelledEdit(")
        assertTrue(live, live.contains("plan.edits.add(singleEditDeletion(provider, row, known, uploadContext, tombstone = false, repaired, shared, alone))"))
        assertFalse(adapter, adapter.contains("SingleEditDeletion(row, known, uploadContext"))
        // The series' update tells nobody of a repaired row's date, past or still to come (one email per occurrence: its
        // cancellation, and none with the cancellations switch off); its own cancellation goes only for one still to come.
        val told = body("private fun exdatesToldApartOf(")
        assertTrue(told, told.contains("ready[i].repaired || deletionCancellationGoes("))
        val settle = adapter.substringAfter("private suspend fun settleEditBySeries(").substringBefore("\n    /**")
        assertTrue(settle, squash(settle).contains("deleteCancelledSingleEdit(account, provider, edit, ownQuiet || own || edit.quiet, syncResult)"))
        // And only through the deletion's own rule (switch on, this account's own event on a calendar it owns).
        val settleDelete = body("private suspend fun settleDeleteResponse(")
        assertTrue(settleDelete, settleDelete.contains(
            // The record of a deletion without an answer goes first (SentUpdate, round 11).
            "if (!suppressAttendeeEmails) { calendarEventSyncDao.setUpdateSent(account.name, mapping.protonEventId, SentUpdate.TOLD) " +
                "sendDeletionCancellations(account, provider, androidEventId, mapping, calInfo, keepRow) }"
        ))
        assertTrue(body("private fun sendDeletionCancellations(").contains("if (!deletionCancellationGoes(account, mapping, calInfo)) return"))
        // Its keys go with their account.
        assertEquals("cancelled_edit_repair_me@example.test", SyncPreferences.cancelledEditRepairKey("me@example.test"))
        assertEquals("cancelled_edit_quiet_me@example.test", SyncPreferences.cancelledEditQuietKey("me@example.test"))
        assertTrue(SyncPreferences.ACCOUNT_SCOPED_PREFIXES.containsAll(listOf("cancelled_edit_repair_", "cancelled_edit_quiet_")))
        assertEquals(listOf("me@example.test"), SyncPreferences.accountNamesOfKey(SyncPreferences.cancelledEditQuietKey("me@example.test")))
    }
}
