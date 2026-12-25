package me.proton.sync.calendar

import android.provider.CalendarContract.Events
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * What the calendar provider expands an event row's occurrences from, and the whole set every update of this app that
 * changes a column of it carries (EventExpansion, 2.2.10; found with REG-T03d on a Samsung Galaxy Note 10+, Android 12).
 * The provider expands a row again at an update only when the update carries DTSTART, and then from the update's own
 * values: the SeriesLengths conversion that wrote DTEND and DURATION alone fixed the rows and left the instances every
 * calendar app shows with the lengths from before; an update of a weekly series with DTSTART alone made it ONE occurrence of
 * no length; an update with the whole set as stored gave all six occurrences their two days. Made-up values only.
 */
class EventExpansionTest {

    /**
     * The provider's rule as AOSP's CalendarInstancesHelper.updateInstancesLocked applies it to an update's own values (the
     * ones CalendarProvider2.handleUpdateEvents writes, not the row's), and as the Note 10+ showed it: what the provider
     * expands after an update with [update]. Null: nothing, the instances stay as they were.
     */
    private fun expansionAfter(update: Map<String, Any?>): String? {
        val start = update[Events.DTSTART]?.toString()?.toLongOrNull() ?: return null
        val recurrence = listOf(Events.RRULE, Events.RDATE, Events.ORIGINAL_ID, Events.ORIGINAL_SYNC_ID)
            .any { !update[it]?.toString().isNullOrEmpty() }
        if (recurrence) return "the series again, from its rows as stored"
        val end = update[Events.DTEND]?.toString()?.toLongOrNull() ?: start
        val allDay = (update[Events.ALL_DAY]?.toString()?.toLongOrNull() ?: 0L) != 0L
        return "one occurrence of ${(end - start) / 1000} s, " + if (allDay) "all-day" else "timed"
    }

    private val start = 1_797_325_200_000L // 2026-12-15T09:00:00Z

    /** A weekly two-day all-day series as a calendar app saved it and as SeriesLengths reads it. */
    private val allDaySeries: Map<String, String?> = mapOf(
        Events.DTSTART to "1797292800000", Events.DTEND to "1797465600000", Events.DURATION to null,
        Events.RRULE to "FREQ=WEEKLY;COUNT=6", Events.RDATE to null, Events.EXRULE to null, Events.EXDATE to null,
        Events.ALL_DAY to "1", Events.EVENT_TIMEZONE to "UTC", Events.EVENT_END_TIMEZONE to null,
        Events.ORIGINAL_ID to null, Events.ORIGINAL_SYNC_ID to null, Events.ORIGINAL_INSTANCE_TIME to null, Events.ORIGINAL_ALL_DAY to null,
    )

    /** A one-off event a calendar app saved with DURATION and no DTEND. */
    private val oneOff: Map<String, String?> = allDaySeries + mapOf(
        Events.DTSTART to start.toString(), Events.DTEND to null, Events.DURATION to "PT1H30M", Events.RRULE to null,
        Events.ALL_DAY to "0", Events.EVENT_TIMEZONE to "Europe/Berlin",
    )

    /** A single edit of a series, linked to it. */
    private val singleEdit: Map<String, String?> = oneOff + mapOf(
        Events.ORIGINAL_ID to "12", Events.ORIGINAL_SYNC_ID to "made-up-series-id",
        Events.ORIGINAL_INSTANCE_TIME to start.toString(), Events.ORIGINAL_ALL_DAY to "0",
    )

    @Test
    fun `the provider expands again only from an update's own values, as the phone showed`() {
        // The first build of the conversion: DTEND and DURATION alone. Nothing expanded again: the old lengths stayed.
        assertNull(expansionAfter(mapOf(Events.DTEND to null, Events.DURATION to "P2D")))
        // DTSTART alone, its own value: the series became one occurrence of no length.
        assertEquals("one occurrence of 0 s, timed", expansionAfter(mapOf(Events.DTSTART to 1_797_292_800_000L)))
        // The whole set as stored: the series again, from its rows.
        val written = SeriesLengths.lengthWrite(allDaySeries, SeriesLengthsTestRows.after(allDaySeries, null, "P2D"))!!
        assertEquals("the series again, from its rows as stored", expansionAfter(written))
        // A one-off event's conversion: its own end and its kind, so its occurrence has its length (it had none).
        val oneOffWritten = EventExpansion.written(oneOff, mapOf(Events.DTEND to start + 5_400_000, Events.DURATION to null))!!
        assertEquals("one occurrence of 5400 s, timed", expansionAfter(oneOffWritten))
        // A single edit's: its link, so the provider expands its series again with it.
        val editWritten = EventExpansion.written(singleEdit, mapOf(Events.DTEND to start + 5_400_000, Events.DURATION to null))!!
        assertEquals("the series again, from its rows as stored", expansionAfter(editWritten))
    }

    @Test
    fun `an update that touches the set carries all of it as read, the changes over it`() {
        val written = EventExpansion.written(allDaySeries, mapOf(Events.DTEND to null, Events.DURATION to "P2D"))!!
        assertEquals(
            mapOf(
                Events.DTSTART to 1_797_292_800_000L, Events.DTEND to null, Events.DURATION to "P2D",
                Events.RRULE to "FREQ=WEEKLY;COUNT=6", Events.RDATE to null, Events.EXRULE to null, Events.EXDATE to null,
                Events.ALL_DAY to 1L, Events.EVENT_TIMEZONE to "UTC", Events.EVENT_END_TIMEZONE to null,
            ),
            written
        )
        // No link columns for a row that is no single edit; all of them for one.
        assertFalse(written.keys.any { it in EventExpansion.LINK_COLUMNS })
        val edit = EventExpansion.written(singleEdit, mapOf(Events.DTEND to start + 5_400_000, Events.DURATION to null))!!
        assertEquals(EventExpansion.COLUMNS.toSet(), edit.keys)
        assertEquals(12L, edit[Events.ORIGINAL_ID])
        assertEquals("made-up-series-id", edit[Events.ORIGINAL_SYNC_ID])
        assertEquals(start, edit[Events.ORIGINAL_INSTANCE_TIME])
        assertEquals(0L, edit[Events.ORIGINAL_ALL_DAY])
        // A change outside the set carries nothing more (it rebuilds nothing and needs nothing).
        val title = mapOf<String, Any?>(Events.TITLE to "Made-up title", Events.DIRTY to 0)
        assertEquals(title, EventExpansion.written(allDaySeries, title))
        assertFalse(EventExpansion.touches(title.keys))
        assertTrue(EventExpansion.touches(listOf(Events.EXDATE)))
        // A value read as a BLOB cannot be written back as it is: nothing is written.
        assertNull(EventExpansion.written(allDaySeries + (Events.EXRULE to ResyncFingerprint.BLOB_VALUE), mapOf(Events.EXDATE to "20261222")))
        // Unless the change itself writes that column.
        assertEquals("FREQ=DAILY", EventExpansion.written(allDaySeries + (Events.EXRULE to ResyncFingerprint.BLOB_VALUE), mapOf(Events.EXRULE to "FREQ=DAILY"))!![Events.EXRULE])
    }

    @Test
    fun `a deleted row takes nothing more - it has no instances, and DTSTART would give a one-off event one again`() {
        // A calendar app's deletion waiting to go up: the provider took its instances out at the deletion.
        val deleted = oneOff + (Events.DELETED to "1")
        assertTrue(EventExpansion.isDeleted(deleted))
        assertFalse(EventExpansion.isDeleted(oneOff + (Events.DELETED to "0")))
        assertFalse(EventExpansion.isDeleted(oneOff))
        val change = mapOf<String, Any?>(Events.DTEND to start + 5_400_000, Events.DURATION to null)
        assertEquals(change, EventExpansion.written(deleted, change))
        // With the set, the provider's one-off rule (which reads no DELETED) would insert an instance for it.
        assertEquals("one occurrence of 5400 s, timed", expansionAfter(EventExpansion.written(oneOff + (Events.DELETED to "0"), change)!!))
        assertNull(expansionAfter(EventExpansion.written(deleted, change)!!))
        // The write re-checks DELETED as read, so a row deleted meanwhile does not take the set.
        assertEquals(EventExpansion.SERIES_COLUMNS + Events.DELETED, EventExpansion.checkedColumns(oneOff + (Events.DELETED to "0")))
        assertEquals(EventExpansion.SERIES_COLUMNS, EventExpansion.checkedColumns(oneOff))
        assertEquals(EventExpansion.COLUMNS + Events.DELETED, EventExpansion.checkedColumns(singleEdit + (Events.DELETED to "0")))
        assertTrue(EventExpansion.recheck(deleted, EventExpansion.checkedColumns(deleted)).first.endsWith(" AND deleted = ?"))
    }

    @Test
    fun `the download writes Proton's copy into a deleted row without the set, so the provider shows nothing of it`() {
        // Round 9 (review findings R9CAL-REV-1 and REV-4): Proton changed an event deleted on the phone before its deletion
        // went up. Its whole copy gave a one-off event an occurrence again, its DTSTART alone too.
        val copy = mapOf<String, Any?>(Events.TITLE to "Moved", Events.DTSTART to start, Events.DTEND to start + 5_400_000, Events.ALL_DAY to 0)
        assertEquals("one occurrence of 5400 s, timed", expansionAfter(copy))
        assertNull(expansionAfter(copy - EventExpansion.COLUMNS.toSet()))
        // The mapper leaves out every column of the set, a single edit's links too, whatever the copy holds, and never completes it.
        val mapper = source("calendar/CalendarMapper.kt")
        val without = body(mapper, "private fun withoutExpansion(")
        assertTrue(without, without.contains("for (column in EventExpansion.COLUMNS) values.remove(column)"))
        assertFalse(without, Regex("\\bput(Null)?\\(").containsMatchIn(without))
        val ops = body(mapper, "internal fun mapToAndroidOps(")
        assertTrue(ops, ops.contains(
            "if (rowDeleted) withoutExpansion(values) else if (rowExpansion != null) carryExpansion(values, rowExpansion)"
        ))
        // Nothing puts a column of the set back between there and the write.
        val left = ops.substringAfter("if (rowDeleted) withoutExpansion(values)").substringBefore("ContentProviderOperation.newUpdate(")
        assertFalse(left, Regex("values\\.put(Null)?\\(").containsMatchIn(left))
    }

    @Test
    fun `values go back as read - a number as a number, text as text, NULL as NULL, ALL_DAY never NULL`() {
        assertEquals(1_797_292_800_000L, EventExpansion.typed(Events.DTSTART, "1797292800000"))
        assertEquals(1_797_292_800_000L, EventExpansion.typed(Events.DTSTART, " 1797292800000 "))
        // An integer column holding no number keeps its text, as stored.
        assertEquals("soon", EventExpansion.typed(Events.ORIGINAL_INSTANCE_TIME, "soon"))
        assertEquals(" FREQ=DAILY", EventExpansion.typed(Events.RRULE, " FREQ=DAILY"))
        assertEquals("", EventExpansion.typed(Events.EXDATE, ""))
        assertNull(EventExpansion.typed(Events.EXDATE, null))
        assertEquals(0L, EventExpansion.typed(Events.ALL_DAY, null))
        assertNull(EventExpansion.typed(Events.ORIGINAL_ALL_DAY, null))
    }

    @Test
    fun `a single edit is told by its link, never by ORIGINAL_ALL_DAY alone`() {
        assertFalse(EventExpansion.isSingleEdit(allDaySeries))
        assertFalse(EventExpansion.isSingleEdit(allDaySeries + (Events.ORIGINAL_ALL_DAY to "0")))
        assertTrue(EventExpansion.isSingleEdit(allDaySeries + (Events.ORIGINAL_ID to "4")))
        assertTrue(EventExpansion.isSingleEdit(allDaySeries + (Events.ORIGINAL_SYNC_ID to "made-up")))
        assertTrue(EventExpansion.isSingleEdit(allDaySeries + (Events.ORIGINAL_INSTANCE_TIME to "1")))
        assertFalse(EventExpansion.isSingleEdit(allDaySeries + (Events.ORIGINAL_SYNC_ID to "")))
        // A change that links it makes it one.
        assertTrue(EventExpansion.isSingleEdit(allDaySeries, mapOf(Events.ORIGINAL_SYNC_ID to "made-up")))
        assertEquals(EventExpansion.SERIES_COLUMNS, EventExpansion.columnsFor(allDaySeries))
        assertEquals(EventExpansion.COLUMNS, EventExpansion.columnsFor(singleEdit))
    }

    @Test
    fun `the re-check names each column as read, IS NULL for NULL, ALL_DAY's NULL as 0`() {
        val (selection, args) = EventExpansion.recheck(allDaySeries, EventExpansion.columnsFor(allDaySeries))
        assertEquals(
            "dtstart = ? AND dtend = ? AND duration IS NULL AND rrule = ? AND rdate IS NULL AND exrule IS NULL AND exdate IS NULL AND " +
                "allDay = ? AND eventTimezone = ? AND eventEndTimezone IS NULL",
            selection
        )
        assertEquals(listOf("1797292800000", "1797465600000", "FREQ=WEEKLY;COUNT=6", "1", "UTC"), args)
        val (noFlag, noFlagArgs) = EventExpansion.recheck(allDaySeries + (Events.ALL_DAY to null), listOf(Events.ALL_DAY))
        assertEquals("allDay = ?", noFlag)
        assertEquals(listOf("0"), noFlagArgs)
        // An empty text is a value, not NULL.
        assertEquals("exdate = ?" to listOf(""), EventExpansion.recheck(allDaySeries + (Events.EXDATE to ""), listOf(Events.EXDATE)))
    }

    @Test
    fun `a row's set from two reads takes the shared columns from the first`() {
        val shared = EventConflictGuard.SHARED_COLUMNS.map { c -> if (c in allDaySeries) allDaySeries[c] else null }
        val row = EventExpansion.rowOf(shared, mapOf(Events.EXRULE to "FREQ=MONTHLY", Events.DTSTART to "1", Events.ORIGINAL_ALL_DAY to "0"))
        assertEquals(EventExpansion.COLUMNS, row.keys.toList())
        assertEquals("1797292800000", row[Events.DTSTART])
        assertEquals("FREQ=MONTHLY", row[Events.EXRULE])
        assertEquals("0", row[Events.ORIGINAL_ALL_DAY])
        assertNull(row[Events.EVENT_END_TIMEZONE])
        // DELETED as the set's own read gives it, for the write's guard.
        assertEquals("1", EventExpansion.rowOf(shared, mapOf(Events.DELETED to "1"))[Events.DELETED])
        assertEquals(EventExpansion.COLUMNS + Events.DELETED, EventExpansion.rowOf(shared, mapOf(Events.DELETED to "0")).keys.toList())
    }

    @Test
    fun `the fixtures move the start, and the end when there is one`() {
        assertEquals(mapOf(Events.DTSTART to start + 60_000, Events.DTEND to start + 3_660_000), EventExpansion.shifted(oneOff + (Events.DTEND to (start + 3_600_000).toString()), 60_000))
        assertEquals(mapOf<String, Any?>(Events.DTSTART to start - 86_400_000), EventExpansion.shifted(oneOff, -86_400_000))
        assertNull(EventExpansion.shifted(oneOff + (Events.DTSTART to null), 1))
    }

    // ---- Every write path of the app that sets a column of the set (the pinned list) ----

    private val main = File("src/main/java")

    private val names = "DTSTART|DTEND|DURATION|RRULE|RDATE|EXRULE|EXDATE|ALL_DAY|EVENT_TIMEZONE|EVENT_END_TIMEZONE|" +
        "ORIGINAL_ID|ORIGINAL_SYNC_ID|ORIGINAL_INSTANCE_TIME|ORIGINAL_ALL_DAY"

    /** A put, a withValue, a map entry or an assignment of a column of the set: what a write of it looks like here. */
    private val write = Regex(
        "(?:\\bput|\\bputNull|\\bwithValue)\\(\\s*(?:CalendarContract\\.)?Events\\.(?:$names)\\b|" +
            "(?:CalendarContract\\.)?Events\\.(?:$names)\\]\\s*=[^=]|(?:CalendarContract\\.)?Events\\.(?:$names)\\s+to\\b"
    )

    private val function = Regex("\\bfun\\s+(?:<[^>]*>\\s*)?(?:[\\w.]+\\.)?(\\w+)\\s*\\(")

    /** Every "File.kt#function" of the main sources holding such a write (comments left out). */
    private fun writers(): Set<String> {
        val out = HashSet<String>()
        main.walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }.forEach { file ->
            val lines = file.readText().replace("\r\n", "\n").split('\n')
            for ((i, line) in lines.withIndex()) {
                val t = line.trim()
                if (t.startsWith("*") || t.startsWith("//") || t.startsWith("/*")) continue
                if (!write.containsMatchIn(line)) continue
                val name = (i downTo 0).firstNotNullOfOrNull { j ->
                    lines[j].takeUnless { it.trim().startsWith("*") }?.let { function.find(it)?.groupValues?.get(1) }
                }
                out.add("${file.name}#$name")
            }
        }
        return out
    }

    /** Writes that carry the whole set (EventExpansion.written, through EventExpansion.update or the download's completion). */
    private val carriesTheSet = mapOf(
        "SeriesLengths.kt#lengthWrite" to "the conversion and the restore of a length: EventExpansion.written",
        "CalendarSyncAdapter.kt#withDates" to "the organiser's cancelled dates and a guest's own exclusions written into the column " +
            "(writeParentExdates, writeGuestColumn): EventExpansion.update",
        "CalendarSyncAdapter.kt#dropDatesOfOldForm" to "the dates of a series' old form taken out of the column: EventExpansion.update",
        "CalendarSyncAdapter.kt#expansionToCarry" to "the row's set as read for the download's update, less stale exclusions",
        "CalendarDownloadDebug.kt#staleFixture" to "stale_fixture's update: EventExpansion.update (its placeholder: an insert)",
        "EventExpansion.kt#shifted" to "what window_fixture and retime_fixture write through EventExpansion.update",
        "SingleEditLinks.kt#columns" to "a changed occurrence's link to its series: EventExpansion.update",
        "SingleEditLinkDebug.kt#run" to "single_edit_link takes that link off: EventExpansion.update",
        "CalendarMapper.kt#mapToAndroidOps" to "a guest's kept dates in EXDATE: an update completed by carryExpansion, an insert; " +
            "taken out again for a deleted row (withoutExpansion)",
        "CalendarMapper.kt#buildEventValues" to "the download's values: an insert carries all, an update completed by carryExpansion; " +
            "taken out again for a deleted row (withoutExpansion)",
        "CalendarMapper.kt#putTimeColumns" to "the download's time columns (buildEventValues)",
        "CalendarMapper.kt#ical4jTimeColumns" to "the download's time columns, ical4j's (buildEventValues)",
    )

    /** Inserts: an insert carries every value the row has, and the provider expands it from them. */
    private val inserts = mapOf(
        "CalendarMapper.kt#buildExdateExceptionOps" to "the download's cancelled placeholders (newInsert)",
        "CalendarSyncAdapter.kt#excludeOccurrence" to "a guest's own cancelled row of an occurrence (provider.insert)",
    )

    /** Writes that need no set, and why. */
    private val noneNeeded = mapOf(
        "ChurnFixture.kt#renameAll" to "ORIGINAL_SYNC_ID renamed in step with the series' _SYNC_ID: the links the expansion follows are unchanged",
        "RemoteRemovalDebug.kt#rename" to "ORIGINAL_SYNC_ID renamed in step with the series' _SYNC_ID: the links the expansion follows are unchanged",
        "GuestStatuses.kt#guestsSeeNoDifference" to "no write: which columns a guest sees nothing of",
        "ClearedFields.kt#propertyNames" to "no write: the columns' iCal names",
    )

    @Test
    fun `every write of a column of the set is pinned - it carries the set, is an insert, or needs none`() {
        assertEquals(carriesTheSet.keys + inserts.keys + noneNeeded.keys, writers())
    }

    private fun source(path: String) = File(main, "me/proton/sync/$path").readText().replace("\r\n", "\n")

    private fun squash(text: String) = text.replace(Regex("\\s+"), " ")

    private fun body(text: String, signature: String): String {
        assertTrue("$signature not found", text.contains(signature))
        return squash(text.substringAfter(signature).substringBefore("\n    }\n"))
    }

    @Test
    fun `each path that carries the set does so through EventExpansion`() {
        val lengths = source("calendar/SeriesLengths.kt")
        assertTrue(body(lengths, "fun lengthWrite(").contains("EventExpansion.written("))
        val write = body(lengths, "private fun write(")
        assertTrue(write, write.contains("val sets = EventExpansion.read(q, plans.map { it.state.id })"))
        assertTrue(write, write.contains("val row = sets[s.id]?.let { EventExpansion.rowOf(s.shared, it) } ?: continue"))
        assertTrue(write, write.contains("val carried = lengthWrite(row, p.after) ?: continue"))
        assertTrue(write, write.contains("val values = EventExpansion.contentValues(carried).apply {"))
        assertTrue(write, write.contains("val (selection, args) = recheck(s.id, row, s.stamp, withStamp = stamp != null)"))
        assertFalse(write, write.contains("put(Events.DTEND") || write.contains("putNull(Events.DURATION"))
        assertTrue(body(lengths, "fun recheck(").contains("val (set, setArgs) = EventExpansion.recheck(row, EventExpansion.checkedColumns(row))"))
        val adapter = source("calendar/CalendarSyncAdapter.kt")
        assertTrue(body(adapter, "private fun writeParentExdates(").contains("EventExpansion.update(provider, account, parentId) { row ->"))
        assertTrue(body(adapter, "private fun writeGuestColumn(").contains("EventExpansion.update(provider, account, seriesId) { row ->"))
        val mapper = source("calendar/CalendarMapper.kt")
        assertTrue(body(mapper, "private fun carryExpansion(").contains("val full = EventExpansion.written(row, changes) ?: return"))
        assertTrue(body(mapper, "private fun carryExpansion(").contains("if (!values.containsKey(column)) EventExpansion.put(values, column, value)"))
        val downloadDebug = source("calendar/CalendarDownloadDebug.kt")
        val shiftedWrite = "val written = EventExpansion.update(provider, account, eventId) { set -> " +
            "if (EventExpansion.isDeleted(set)) null else EventExpansion.shifted(set, shift) }"
        assertTrue(body(downloadDebug, "suspend fun windowFixture(").contains(shiftedWrite))
        val stale = body(downloadDebug, "suspend fun staleFixture(")
        assertTrue(stale, stale.contains(
            "if (EventExpansion.update(provider, account, eventId) { set -> if (EventExpansion.isDeleted(set)) null else values } == 0) {"
        ))
        assertFalse(stale, stale.contains("provider.update("))
        val retime = body(source("calendar/TimeZoneDebugCommands.kt"), "suspend fun retimeFixture(")
        assertTrue(retime, retime.contains(shiftedWrite))
        assertFalse(retime, retime.contains("provider.update(uri, values, null, null)"))
        // The update re-checks the set as read through the Events directory (an Events/<id> URI refuses a selection).
        val update = body(source("calendar/EventExpansion.kt"), "fun update(")
        assertTrue(update, update.contains("if (touches(changes.keys)) recheck(row, checkedColumns(row, changes)) else \"\" to emptyList()"))
        assertTrue(update, update.contains("if (row.values.any { it == ResyncFingerprint.BLOB_VALUE }) return 0"))
        assertTrue(update, update.contains("SyncUtils.asCallerSyncAdapter(Events.CONTENT_URI, account)"))
        assertTrue(update, update.contains("\"\${Events._ID} = ?\" + (if (check.isEmpty()) \"\" else \" AND \$check\")"))
    }

    @Test
    fun `the fixtures refuse a deleted row and change nothing else when their write wrote nothing (review finding R7-CALDL-REV-4)`() {
        val downloadDebug = source("calendar/CalendarDownloadDebug.kt")
        val retimeSource = source("calendar/TimeZoneDebugCommands.kt")
        // window_fixture and retime_fixture: a deletion waiting to go up is refused before anything is written (the shift
        // alone, which such a row's write takes, had the provider give the deleted event an occurrence again), and the
        // change itself is none for a row read deleted; a write of nothing leaves the baseline, the stamp and the mode's
        // edit alone.
        for ((fixture, text) in listOf("window_fixture" to body(downloadDebug, "suspend fun windowFixture("),
            "retime_fixture" to body(retimeSource, "suspend fun retimeFixture("))) {
            val refused = text.indexOf("deletedOnPhone(resolver, eventId)) { SyncLog.w(TAG, \"$fixture ignored: row \$eventId is deleted on this phone")
            val converted = text.indexOf("SeriesLengths.passRows(resolver, account, listOf(eventId))")
            val write = text.indexOf("val written = EventExpansion.update(provider, account, eventId)")
            val notWritten = text.indexOf("if (written == 0) { SyncLog.w(TAG, \"$fixture: row \$eventId not written")
            val baseline = text.indexOf("dao.setBaseline(")
            assertTrue(text, refused >= 0 && converted > refused && write > converted && notWritten > write && baseline > notWritten)
            assertTrue(text, text.substring(notWritten).substringBefore("}").contains("return"))
        }
        assertTrue(body(downloadDebug, "suspend fun windowFixture(").let { it.indexOf("if (written == 0)") < it.indexOf("lastModified = stamp") })
        val retime = body(retimeSource, "suspend fun retimeFixture(")
        assertTrue(retime, retime.indexOf("if (written == 0)") < retime.indexOf("when (mode) {"))
        // stale_fixture: a deleted row is refused with the dirty ones; a write of nothing adds no placeholder, baseline,
        // mark or cursor clear.
        val stale = body(downloadDebug, "suspend fun staleFixture(")
        assertTrue(stale, stale.contains("if (row.dirty || row.deleted) {"))
        val staleCheck = "if (EventExpansion.update(provider, account, eventId) { set -> if (EventExpansion.isDeleted(set)) null else values } == 0) {"
        val notWritten = stale.indexOf(staleCheck)
        assertTrue(stale, notWritten >= 0 && stale.substring(notWritten + staleCheck.length).substringBefore("}").contains("return"))
        for (after in listOf("provider.insert(eventsUri", "dao.setBaseline(", "dao.setSyncTag(", "lastModelEventId = null")) {
            assertTrue("$after: $stale", stale.indexOf(after) > notWritten)
        }
        assertTrue(downloadDebug.contains("CalendarContract.Events.DIRTY, CalendarContract.Events.DELETED\n    )"))
        assertTrue(downloadDebug.contains("val deleted get() = values[10].let { it != null && it != \"0\" }"))
        // The read the two refuse by: DELETED of the row, not deleted when it cannot be read (the write's re-check still is).
        val deleted = body(downloadDebug, "internal fun deletedOnPhone(")
        assertTrue(deleted, deleted.contains("arrayOf(CalendarContract.Events.DELETED)"))
        assertTrue(deleted, deleted.contains("c.moveToFirst() && !c.isNull(0) && c.getInt(0) != 0"))
        // EventExpansion.update re-checks DELETED as read, so a row deleted between the read and the write takes nothing.
        assertEquals(EventExpansion.COLUMNS + Events.DELETED, EventExpansion.checkedColumns(singleEdit + (Events.DELETED to "0")))
        assertTrue(EventExpansion.isDeleted(oneOff + (Events.DELETED to "1")))
        assertFalse(EventExpansion.isDeleted(oneOff + (Events.DELETED to "0")))
    }

    @Test
    fun `the inserts and the links renamed in step write what the comment says`() {
        val adapter = source("calendar/CalendarSyncAdapter.kt")
        assertTrue(body(adapter, "private fun excludeOccurrence(").contains("provider.insert("))
        val mapper = source("calendar/CalendarMapper.kt")
        assertTrue(body(mapper, "internal fun buildExdateExceptionOps(").contains("ContentProviderOperation.newInsert(eventsUri)"))
        // The two fixtures rename the series' _SYNC_ID and its exceptions' ORIGINAL_SYNC_ID to the same made-up id.
        for ((path, fn) in listOf("calendar/ChurnFixture.kt" to "fun renameAll(", "settings/RemoteRemovalDebug.kt" to "private suspend fun rename(")) {
            val text = body(source(path), fn)
            assertTrue(text, text.contains("put(CalendarContract.Events._SYNC_ID, madeUp)"))
            assertTrue(text, text.contains("put(CalendarContract.Events.ORIGINAL_SYNC_ID, madeUp)"))
        }
    }
}

/** The row after a length's write, as SeriesLengths.converted leaves the shared values, for [EventExpansionTest]. */
internal object SeriesLengthsTestRows {
    fun after(row: Map<String, String?>, dtEnd: String?, duration: String?): List<String?> =
        EventConflictGuard.SHARED_COLUMNS.map { c ->
            when (c) {
                Events.DTEND -> dtEnd
                Events.DURATION -> duration
                else -> row[c]
            }
        }
}
