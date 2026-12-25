package me.proton.sync.calendar

import android.provider.CalendarContract
import me.proton.sync.SyncPreferences
import me.proton.sync.backup.BackupSettings
import me.proton.sync.contacts.FakePrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The series whose own exclusions the bulk-deletion restore ("Keep on Proton") kept while it downloads them again (2.2.10,
 * review findings CAL-DL-2 and R7-CALDL-REV-1, AwaitedSeries). Through the review of the fix of CAL-DL-2 the duplicate
 * sweep left a guest's own exclusion only while its series' download had counted a failure, and a GET that failed for a
 * passing reason (HTTP 429, 5xx, a timeout), an event that does not decrypt, defaults that could not be read or a listing
 * that failed count none: in the same run the sweep took the row as the placeholder of a series gone, and the occurrence
 * the guest deleted came back with the series for good. Made-up accounts and ids only.
 */
class AwaitedSeriesTest {

    private val account = "awaited-series-a@example.test"

    private companion object {
        const val CAL = "Y2FsZW5kYXItYQ=="
        const val OTHER_CAL = "Y2FsZW5kYXItYg=="
        const val SERIES = "c2VyaWVzLWE="
        const val OTHER_SERIES = "c2VyaWVzLWI="
        const val EVENT = "ZXZlbnQtYQ=="
        const val ADAPTER = "src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt"
    }

    private val cancelled = CalendarContract.Events.STATUS_CANCELED

    /** The guest's own exclusion of [SERIES], its series' row deleted by the restore, and another event downloaded again. */
    private val rows = listOf(
        OrphanPlaceholders.Row(1, EVENT, null, null, 1, false),
        OrphanPlaceholders.Row(2, null, SERIES, 77, cancelled, false, originalInstance = 1_797_325_200_000L, marked = true),
    )

    /**
     * What the sweep hands OrphanPlaceholders.pick (CalendarSyncAdapter.seriesAwaited): the calendar's mapped events
     * ([mapped]; after the restore only the other event's), the record and the counts.
     */
    private fun waiting(prefs: FakePrefs, mapped: Set<String> = setOf(EVENT)): Set<String> =
        mapped + AwaitedSeries.of(prefs, account, CAL) + EventDownloadFailures.strikesOf(prefs, account, CAL).keys

    @Test
    fun `the record reads what it wrote, by calendar, and drops what it cannot read`() {
        val entries = setOf(CAL to SERIES, OTHER_CAL to SERIES, CAL to OTHER_SERIES)
        val text = AwaitedSeries.format(entries)
        assertEquals("$CAL|$SERIES,$CAL|$OTHER_SERIES,$OTHER_CAL|$SERIES", text)
        assertEquals(entries, AwaitedSeries.parse(text))
        assertEquals(setOf(CAL to SERIES), AwaitedSeries.parse("$CAL|$SERIES,garbage,|x,x|,a|b|c,$CAL|with space,"))
        assertEquals(emptySet<Pair<String, String>>(), AwaitedSeries.parse(null))
        // Per account, never exported, gone with its account.
        val key = SyncPreferences.restoreAwaitedSeriesKey(account)
        assertEquals("restore_awaited_series_$account", key)
        assertFalse(BackupSettings.isExportable(key))
        assertEquals(listOf(account), SyncPreferences.accountNamesOfKey(key))
    }

    @Test
    fun `the restore's record is written to disk at once, and only what settled leaves it`() {
        val prefs = FakePrefs()
        assertTrue(AwaitedSeries.add(prefs, account, CAL, listOf(SERIES, OTHER_SERIES, "not storable")))
        assertEquals(1, prefs.commits)
        assertTrue(AwaitedSeries.add(prefs, account, OTHER_CAL, listOf(SERIES)))
        assertEquals(setOf(SERIES, OTHER_SERIES), AwaitedSeries.of(prefs, account, CAL))
        assertEquals(setOf(SERIES), AwaitedSeries.of(prefs, account, OTHER_CAL))
        // Nothing new: nothing written.
        assertTrue(AwaitedSeries.add(prefs, account, CAL, listOf(SERIES)))
        assertEquals(2, prefs.commits)
        // A record the disk refused: the restore leaves the calendar's rows as they are.
        val refusing = FakePrefs().apply { commitResult = false }
        assertFalse(AwaitedSeries.add(refusing, account, CAL, listOf(SERIES)))
        // Only the series named, of that calendar.
        AwaitedSeries.drop(prefs, account, CAL, setOf(SERIES))
        assertEquals(setOf(OTHER_SERIES), AwaitedSeries.of(prefs, account, CAL))
        assertEquals(setOf(SERIES), AwaitedSeries.of(prefs, account, OTHER_CAL))
        // A calendar no longer synced loses its own; the key goes once empty.
        AwaitedSeries.retainCalendars(prefs, account, setOf(CAL))
        assertEquals(emptySet<String>(), AwaitedSeries.of(prefs, account, OTHER_CAL))
        AwaitedSeries.drop(prefs, account, CAL, setOf(OTHER_SERIES))
        assertNull(prefs.getString(SyncPreferences.restoreAwaitedSeriesKey(account), null))
    }

    @Test
    fun `a guest's own exclusion waits through a passing failure of its series' GET, an event that does not decrypt and a window`() {
        val prefs = FakePrefs()
        // Keep on Proton: the series' row goes, the guest's own exclusion stays and its series is recorded first.
        assertTrue(AwaitedSeries.add(prefs, account, CAL, listOf(SERIES)))

        // The restore's sync: the series' GET answers HTTP 429. A passing failure counts nothing (EventDownloadFailures
        // .classify), and the run's fetch had failures, so its listing drops nothing either.
        val throttled = EventDownloadFailures.FailedGet(SERIES, 429, null, null)
        assertEquals(EventDownloadFailures.GetFailure.TRANSIENT, EventDownloadFailures.classify(throttled, 0))
        EventDownloadStrikes(prefs, account, CAL).apply {
            succeeded(EVENT)
            save(null)
        }
        assertEquals(emptyMap<String, Int>(), EventDownloadFailures.strikesOf(prefs, account, CAL))
        // The sweep of that run leaves the row; through R7-CALDL-REV-1 it had the counts alone and took it.
        assertEquals(emptySet<Long>(), OrphanPlaceholders.pick(rows, waiting(prefs)))
        assertEquals(setOf(2L), OrphanPlaceholders.pick(rows, EventDownloadFailures.strikesOf(prefs, account, CAL).keys))

        // The next: a whole listing has the series, which does not decrypt (or waits for defaults that could not be read):
        // nothing counted, nothing written, still awaited.
        EventDownloadStrikes(prefs, account, CAL, wholeListing = true).save(setOf(SERIES, EVENT))
        assertEquals(setOf(SERIES), AwaitedSeries.of(prefs, account, CAL))

        // A windowed calendar's first run after the restore lists its window only (no mappings, no all-time list), which
        // lacks a series outside it: not gone from Proton.
        EventDownloadStrikes(prefs, account, CAL, wholeListing = false).save(setOf(EVENT))
        assertEquals(setOf(SERIES), AwaitedSeries.of(prefs, account, CAL))
        assertEquals(emptySet<Long>(), OrphanPlaceholders.pick(rows, waiting(prefs)))

        // Its download comes: written, no longer awaited, whatever the listing (its new row holds its id, and the row
        // links to it again).
        EventDownloadStrikes(prefs, account, CAL).apply {
            assertEquals(setOf(SERIES), awaitedSnapshot())
            succeeded(SERIES)
            assertEquals(emptySet<String>(), awaitedSnapshot())
            save(null)
        }
        assertEquals(emptySet<String>(), AwaitedSeries.of(prefs, account, CAL))
        val back = rows + OrphanPlaceholders.Row(3, SERIES, null, null, 1, false)
        assertEquals(emptySet<Long>(), OrphanPlaceholders.pick(back, waiting(prefs)))
    }

    @Test
    fun `a series Proton deleted meanwhile is no longer awaited once a whole listing lacks it, and its exclusions go`() {
        val prefs = FakePrefs()
        AwaitedSeries.add(prefs, account, CAL, listOf(SERIES, OTHER_SERIES))
        AwaitedSeries.add(prefs, account, OTHER_CAL, listOf(SERIES))
        EventDownloadStrikes(prefs, account, CAL, wholeListing = true).save(setOf(OTHER_SERIES, EVENT))
        assertEquals(setOf(OTHER_SERIES), AwaitedSeries.of(prefs, account, CAL))
        assertEquals(setOf(SERIES), AwaitedSeries.of(prefs, account, OTHER_CAL))
        // Its marked row is then the placeholder of a series gone, which the sweep takes as before.
        assertEquals(setOf(2L), OrphanPlaceholders.pick(rows, waiting(prefs)))
        // A listing that was not complete (null) drops nothing.
        EventDownloadStrikes(prefs, account, CAL, wholeListing = true).save(null)
        assertEquals(setOf(OTHER_SERIES), AwaitedSeries.of(prefs, account, CAL))
    }

    @Test
    fun `before the restore, a series whose row a provider lost waits while the calendar still maps it`() {
        val prefs = FakePrefs()
        // Its row lost (as event-vanish removes it), its mapping and the guest's own exclusion still there, the
        // bulk-deletion question waiting: the exclusion stays for Keep on Proton.
        assertEquals(emptySet<Long>(), OrphanPlaceholders.pick(rows, waiting(prefs, mapped = setOf(SERIES, EVENT))))
        // Delete on Proton took the series' mapping: the series is gone, and its exclusion with it.
        assertEquals(setOf(2L), OrphanPlaceholders.pick(rows, waiting(prefs, mapped = setOf(EVENT))))
    }

    private val adapter: String by lazy { File(ADAPTER).readText().replace("\r\n", "\n") }

    private fun squash(text: String) = text.replace(Regex("\\s+"), " ")

    private fun body(signature: String): String {
        assertTrue("$signature not found", adapter.contains(signature))
        return squash(adapter.substringAfter(signature).substringBefore("\n    }\n"))
    }

    @Test
    fun `the restore records the series before a row goes, and each run hands its listing's kind to the counts`() {
        val delete = body("private fun deleteProtonRowsOfCalendar(")
        val read = delete.indexOf("PhoneOnlyRows.Restore.GUEST_EXCLUSION -> { keptOwn++ row.originalSyncId?.takeIf { it.isNotBlank() }?.let { awaited.add(it) } }")
        val recorded = delete.indexOf(
            "if (awaited.isNotEmpty() && !AwaitedSeries.add(PreferenceManager.getDefaultSharedPreferences(context), account.name, " +
                "protonCalId, awaited) ) { throw IllegalStateException("
        )
        val deleted = delete.indexOf("CalendarLeavesPhone.deleteRows(provider, account, fromProton)")
        assertTrue(delete, read >= 0 && recorded > read && deleted > recorded)
        assertTrue(body("private suspend fun applyBulkDeletionRestore(").contains(
            "deleteProtonRowsOfCalendar(provider, account, androidCalId, protonCalId, mappings, kept)"
        ))
        // The flat path's listing and the windowed path's all-time list are whole; the window alone is not.
        assertTrue(body("private suspend fun syncCalendarEvents(").contains("val downloadStrikes = downloadStrikesOf(prefs, account, calInfo, fetch)"))
        assertTrue(body("private fun downloadStrikesOf(").contains(
            "EventDownloadStrikes(prefs, account.name, calInfo.id, wholeListing = fetch.windowIds == null || fetch.allTimeIds != null)"
        ))
        val dense = body("private suspend fun fetchEventsDense(")
        assertTrue(dense, dense.contains("if (syncMode != SyncPreferences.SYNC_MODE_ALL && (existingEventMappings.isNotEmpty() || calInfo.id in EventConflictGuard.comingBack(context, account.name).values)) { val ids = fetchAllEventIds("))
        assertTrue(dense, dense.contains("windowIds = windowIds, allTimeIds = authoritativeServerIds,"))
        assertFalse(body("private suspend fun fetchEventsFlat(").contains("windowIds ="))
        // A calendar no longer synced loses its series with its counts.
        val notice = body("private fun noticeUndownloadedEvents(")
        assertTrue(notice, notice.indexOf("AwaitedSeries.retainCalendars(prefs, accountName, synced.toSet())") >
            notice.indexOf("EventDownloadFailures.retainCalendars(prefs, accountName, synced.toSet())"))
    }
}
