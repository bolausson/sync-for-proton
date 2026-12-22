package me.proton.sync.calendar

import android.provider.CalendarContract
import me.proton.sync.FullResyncRecord
import me.proton.sync.FullResyncRules
import me.proton.sync.SyncPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * The other side of B-016 (SeriesLengths, 2.2.10): an event a calendar app saved in a shape the provider's clean-up of a sync
 * adapter's write (CalendarProvider2.scrubEventData) leaves without a length is given it as Android keeps it for its kind
 * before a write of this app's sync adapter reaches it: a repeating event saved with DTEND and no DURATION gets DURATION
 * (the clean-up drops a series' DTEND), a one-off event or a single edit saved with DURATION and no DTEND gets DTEND (the
 * clean-up drops the DURATION of any other row without a DTEND). What it writes keeps the row's length and the end the
 * upload sends, in every zone and across a clock change, keeps a timed zero length, gives an all-day series at least the
 * day it showed and makes an end before the start none; and it makes no unchanged row look changed to the collision check,
 * the upload's time record or a full re-sync's stamp. Made-up values only.
 */
class SeriesLengthsTest {

    private fun ms(iso: String) = Instant.parse(iso).toEpochMilli()

    /** [local] in [zone], as the calendar app turned the wall time the user typed into DTSTART or DTEND. */
    private fun at(local: String, zone: String) = LocalDateTime.parse(local).atZone(ZoneId.of(zone)).toInstant().toEpochMilli()

    private val columns = EventConflictGuard.SHARED_COLUMNS.toList()

    /** A calendar app's weekly series in [zone] from [start] to [end], with DTEND and no DURATION; [changes] by column. */
    private fun row(
        start: Long,
        end: Long?,
        allDay: Boolean = false,
        zone: String = "Europe/Berlin",
        changes: Map<String, String?> = emptyMap(),
    ): List<String?> = columns.map { c ->
        if (c in changes) changes[c] else when (c) {
            CalendarContract.Events.TITLE -> "Sync fixture series"
            CalendarContract.Events.DTSTART -> start.toString()
            CalendarContract.Events.DTEND -> end?.toString()
            CalendarContract.Events.ALL_DAY -> if (allDay) "1" else "0"
            CalendarContract.Events.RRULE -> "FREQ=WEEKLY;COUNT=10"
            CalendarContract.Events.EVENT_TIMEZONE -> if (allDay) "UTC" else zone
            CalendarContract.Events.STATUS -> "1"
            CalendarContract.Events.AVAILABILITY -> "0"
            else -> null
        }
    }

    /** The end the upload computes for a series row (UploadTimes.endMillis, as buildIcalParts calls it). */
    private fun uploadEnd(shared: List<String?>): Long = UploadTimes.endMillis(
        shared[EventConflictGuard.COLUMN_DTSTART]!!.toLong(),
        shared[EventConflictGuard.COLUMN_DTEND]?.toLong() ?: 0L, // the cursor's getLong of NULL, as readEventRow reads it
        shared[EventConflictGuard.COLUMN_DURATION],
        series = true
    )

    /** A calendar app's one-off event in [zone] at [start] for [duration], with DURATION and no DTEND (or [end]); [changes] by column. */
    private fun single(
        start: Long,
        duration: String?,
        allDay: Boolean = false,
        zone: String = "Europe/Berlin",
        end: Long? = null,
        changes: Map<String, String?> = emptyMap(),
    ): List<String?> = row(
        start, end, allDay, zone,
        mapOf(CalendarContract.Events.RRULE to null, CalendarContract.Events.DURATION to duration) + changes
    )

    /** The end the upload computes for a row that is no series (UploadTimes.endMillis, as buildIcalParts calls it). */
    private fun singleUploadEnd(shared: List<String?>): Long = UploadTimes.endMillis(
        shared[EventConflictGuard.COLUMN_DTSTART]!!.toLong(),
        shared[EventConflictGuard.COLUMN_DTEND]?.toLong() ?: 0L, // the cursor's getLong of NULL, as readEventRow reads it
        shared[EventConflictGuard.COLUMN_DURATION],
        series = false
    )

    private fun dtEnd(shared: List<String?>) = shared[EventConflictGuard.COLUMN_DTEND]

    private fun duration(shared: List<String?>) = shared[EventConflictGuard.COLUMN_DURATION]

    /**
     * The length AOSP gives each occurrence of a timed series stored with DTEND and no DURATION (CalendarInstancesHelper:
     * "(int) ((dtendMillis - dtstartMillis) / 1000)" seconds), the length it showed before the conversion.
     */
    private fun aospFallbackSeconds(start: Long, end: Long): Long = (end - start) / 1000

    @Test
    fun `a timed series keeps its length in seconds, the download's form, and the upload's end is DTEND itself`() {
        val start = at("2026-12-01T09:00", "Europe/Berlin")
        val end = at("2026-12-01T10:30", "Europe/Berlin")
        val before = row(start, end)
        assertTrue(SeriesLengths.lengthAtRisk(before))
        val after = SeriesLengths.converted(before)!!
        assertEquals("P5400S", after[EventConflictGuard.COLUMN_DURATION])
        assertNull(after[EventConflictGuard.COLUMN_DTEND])
        // Nothing else of the row changes.
        for (i in columns.indices) {
            if (i != EventConflictGuard.COLUMN_DTEND && i != EventConflictGuard.COLUMN_DURATION) assertEquals(columns[i], before[i], after[i])
        }
        assertFalse("converted, it is at risk no more", SeriesLengths.lengthAtRisk(after))
        assertEquals(end, uploadEnd(before))
        assertEquals(end, uploadEnd(after))
        // The occurrences as the provider showed them: the same length.
        assertEquals(aospFallbackSeconds(start, end), IcalDurations.seconds(after[EventConflictGuard.COLUMN_DURATION]))
    }

    @Test
    fun `an all-day series keeps its length in days, the form the provider stores it in, and the upload's end`() {
        val start = ms("2026-12-01T00:00:00Z")
        for (days in listOf(1L, 2L, 7L)) {
            val end = start + days * 86_400_000L
            val before = row(start, end, allDay = true)
            val after = SeriesLengths.converted(before)!!
            assertEquals("P${days}D", after[EventConflictGuard.COLUMN_DURATION])
            assertEquals(end, uploadEnd(before))
            assertEquals(end, uploadEnd(after))
            assertEquals(ICalUtils.formatDate(end), ICalUtils.formatDate(uploadEnd(after)))
        }
        // The day count of the download's seconds, which the provider rounds up into days (fixAllDayTime): the same value.
        assertEquals("P2D", SeriesLengths.durationOf(start, start + 2 * 86_400_000L, allDay = true))
        assertEquals(2 * 86_400L, IcalDurations.seconds("P2D"))
    }

    @Test
    fun `the zone and a clock change in between change nothing - the length is the instants' and the upload's text is DTEND's`() {
        val cases = listOf(
            // Spring forward in Berlin: 01:00 to 04:00 wall time is two hours.
            Triple("Europe/Berlin", "2026-03-29T01:00", "2026-03-29T04:00"),
            // Fall back in Berlin: 01:30 to 03:30 wall time is three hours (02:00 to 03:00 comes twice).
            Triple("Europe/Berlin", "2026-10-25T01:30", "2026-10-25T03:30"),
            Triple("America/Vancouver", "2026-11-01T00:30", "2026-11-01T02:00"),
            Triple("Asia/Kolkata", "2026-12-01T09:15", "2026-12-01T10:00"),
            Triple("Pacific/Chatham", "2026-04-05T02:30", "2026-04-05T04:15"),
            Triple("UTC", "2026-12-01T23:00", "2026-12-02T01:00"),
        )
        for ((zone, from, to) in cases) {
            val start = at(from, zone)
            val end = at(to, zone)
            val after = SeriesLengths.converted(row(start, end, zone = zone))!!
            assertEquals(zone, "P${(end - start) / 1000}S", after[EventConflictGuard.COLUMN_DURATION])
            assertEquals(zone, end, uploadEnd(after))
            // The upload writes the end in the row's zone: the same text as from DTEND.
            assertEquals(zone, ICalUtils.formatLocalTimestamp(end, zone), ICalUtils.formatLocalTimestamp(uploadEnd(after), zone))
            assertEquals(zone, aospFallbackSeconds(start, end), IcalDurations.seconds(after[EventConflictGuard.COLUMN_DURATION]))
        }
        // The spring-forward case is two hours of real time, which every occurrence keeps.
        assertEquals("P7200S", SeriesLengths.durationOf(at("2026-03-29T01:00", "Europe/Berlin"), at("2026-03-29T04:00", "Europe/Berlin"), false))
    }

    @Test
    fun `whole seconds between the two, so the second the upload writes is DTEND's whatever the milliseconds`() {
        val start = ms("2026-12-01T09:00:10.700Z")
        val end = ms("2026-12-01T09:00:12.200Z")
        val after = SeriesLengths.converted(row(start, end))!!
        assertEquals("P2S", after[EventConflictGuard.COLUMN_DURATION])
        assertEquals(ICalUtils.formatTimestamp(end), ICalUtils.formatTimestamp(uploadEnd(after)))
    }

    @Test
    fun `a timed zero length is kept - none, not the parser's hour - and an end before the start is none too`() {
        val start = at("2026-12-01T09:00", "Europe/Berlin")
        // Zero: P0S, the upload's end the start, as from DTEND.
        val zero = SeriesLengths.converted(row(start, start))!!
        assertEquals("P0S", zero[EventConflictGuard.COLUMN_DURATION])
        assertEquals(start, uploadEnd(row(start, start)))
        assertEquals(start, uploadEnd(zero))
        // Before the start: no length, never a signed one Android reads differently from this app; the upload, from either
        // shape, sends none (a series' end before its start counts as none, as a negative DURATION does).
        val backwards = row(start, start - 3_600_000)
        assertEquals("P0S", SeriesLengths.converted(backwards)!![EventConflictGuard.COLUMN_DURATION])
        assertEquals(start, uploadEnd(backwards))
        assertEquals(start, uploadEnd(SeriesLengths.converted(backwards)!!))
        // A series left with neither DTEND nor DURATION (the provider's clean-up took its DTEND): no length, where it went up
        // ending at the epoch (its empty DTEND column reads 0).
        assertEquals(start, UploadTimes.endMillis(start, 0L, null, series = true))
        // A one-off event keeps its DTEND whenever that is not before its start.
        assertEquals(start + 60_000, UploadTimes.endMillis(start, start + 60_000, null, series = false))
    }

    @Test
    fun `an all-day series ending on or before its start keeps the one day it showed, not P0D (review DTEND-2)`() {
        val day = ms("2026-12-01T00:00:00Z")
        for (end in listOf(day, day - 2 * 86_400_000L)) {
            val before = row(day, end, allDay = true)
            val after = SeriesLengths.converted(before)!!
            // The expansion gave an all-day series without DURATION one day ("+P1D"), Proton web shows it a day long and the
            // download never writes less (DownloadTimes.seriesSeconds); P0D made every occurrence end where it starts.
            assertEquals("P1D", after[EventConflictGuard.COLUMN_DURATION])
            assertEquals(86_400L, DownloadTimes.seriesSeconds(true, day, end, null))
            // The upload sends the same for both shapes: an all-day end of a day or less goes up as no DTEND (buildIcalParts).
            assertTrue(uploadEnd(before) - day <= 86_400_000L)
            assertTrue(uploadEnd(after) - day <= 86_400_000L)
            assertEquals(ICalUtils.formatDate(day), ICalUtils.formatDate(uploadEnd(before)))
        }
        // So does the restore of one whose record ends on its start, and a longer one keeps its days.
        val lost = row(day, null, allDay = true)
        assertEquals("P1D", SeriesLengths.restored(lost, SyncedTimes.encode(row(day, day, allDay = true)))!!.second[EventConflictGuard.COLUMN_DURATION])
        assertEquals("P1D", SeriesLengths.durationOf(day, day + 86_400_000L, allDay = true))
        assertEquals("P3D", SeriesLengths.durationOf(day, day + 3 * 86_400_000L, allDay = true))
    }

    @Test
    fun `at risk is a series with a DTEND and no DURATION, as the provider tells them apart`() {
        val start = ms("2026-12-01T08:00:00Z")
        val end = start + 3_600_000
        assertTrue(SeriesLengths.lengthAtRisk("FREQ=DAILY", null, end.toString(), null))
        assertTrue("RDATEs alone", SeriesLengths.lengthAtRisk(null, "20261208T080000Z", end.toString(), ""))
        assertTrue("a value counts when it is not empty, spaces too (TextUtils.isEmpty)", SeriesLengths.lengthAtRisk(" ", null, end.toString(), null))
        assertFalse("no series", SeriesLengths.lengthAtRisk(null, null, end.toString(), null))
        assertFalse("no series", SeriesLengths.lengthAtRisk("", "", end.toString(), null))
        assertFalse("a DURATION already", SeriesLengths.lengthAtRisk("FREQ=DAILY", null, end.toString(), "P3600S"))
        assertFalse("no DTEND: nothing left to keep", SeriesLengths.lengthAtRisk("FREQ=DAILY", null, null, null))
        assertFalse("a DTEND that is no number, which the provider reads as none", SeriesLengths.lengthAtRisk("FREQ=DAILY", null, "soon", null))
        // The mirror: a one-off event or a single edit with DURATION and no DTEND, whose DURATION the clean-up drops.
        assertTrue("a one-off event with DURATION and no DTEND", SeriesLengths.lengthAtRisk(null, null, null, "PT1H"))
        assertTrue("RRULE and RDATE empty: no series", SeriesLengths.lengthAtRisk("", "", null, "P3600S"))
        assertFalse("a DTEND: the clean-up drops the DURATION and the DTEND keeps the length", SeriesLengths.lengthAtRisk(null, null, end.toString(), "PT1H"))
        assertFalse("neither: nothing left to keep", SeriesLengths.lengthAtRisk(null, null, null, null))
        assertFalse("an empty DURATION is none", SeriesLengths.lengthAtRisk(null, null, null, ""))
        // The row: unreadable start, or a value stored as a BLOB, leaves it as it is.
        assertNull(SeriesLengths.converted(row(start, end, changes = mapOf(CalendarContract.Events.DTSTART to null))))
        assertNull(SeriesLengths.converted(row(start, end, changes = mapOf(CalendarContract.Events.DTSTART to ResyncFingerprint.BLOB_VALUE))))
        assertNull(SeriesLengths.converted(row(start, end, changes = mapOf(CalendarContract.Events.RRULE to null))))
        assertNull(SeriesLengths.converted(row(start, null)))
    }

    @Test
    fun `the SQL picks what the provider strips, leaves a series' changed occurrence alone and takes a single edit`() {
        val series = SeriesLengths.SERIES_SHAPE_SQL
        for (part in listOf(
            "(rrule IS NOT NULL AND rrule != '') OR (rdate IS NOT NULL AND rdate != '')",
            "dtend IS NOT NULL",
            "(duration IS NULL OR duration = '')",
            "originalInstanceTime IS NULL",
            "(original_sync_id IS NULL OR original_sync_id = '')",
        )) assertTrue(part, series.contains(part))
        // A one-off event or a single edit (whose clean-up branch drops a DURATION without a DTEND as well): no link checked.
        val single = SeriesLengths.SINGLE_SHAPE_SQL
        for (part in listOf(
            "(rrule IS NULL OR rrule = '') AND (rdate IS NULL OR rdate = '')",
            "duration IS NOT NULL AND duration != ''",
            "dtend IS NULL",
        )) assertTrue(part, single.contains(part))
        assertFalse(single.contains("original"))
        // The read takes both, each in parentheses so the calendar's own condition holds for both.
        assertEquals("(($series) OR ($single))", SeriesLengths.SHAPE_SQL)
        // The lost rows: a series with neither, and another row with neither that is no cancelled occurrence (the download
        // writes those of a series with DURATION, which the clean-up takes at once; their length shows nowhere).
        assertTrue(SeriesLengths.SERIES_LOST_SQL.contains("dtend IS NULL"))
        assertTrue(SeriesLengths.SERIES_LOST_SQL.contains("(duration IS NULL OR duration = '')"))
        assertTrue(SeriesLengths.SINGLE_LOST_SQL.contains("(rrule IS NULL OR rrule = '') AND (rdate IS NULL OR rdate = '')"))
        assertTrue(SeriesLengths.SINGLE_LOST_SQL.contains("(duration IS NULL OR duration = '') AND dtend IS NULL"))
        assertTrue(SeriesLengths.SINGLE_LOST_SQL.contains("(eventStatus IS NULL OR eventStatus != ${CalendarContract.Events.STATUS_CANCELED})"))
        assertEquals("((${SeriesLengths.SERIES_LOST_SQL}) OR (${SeriesLengths.SINGLE_LOST_SQL}))", SeriesLengths.LOST_SQL)
    }

    /** The row's expansion set as the write reads it (EventExpansion.rowOf): [shared] and the columns it lacks ([extra]). */
    private fun set(shared: List<String?>, extra: Map<String, String?> = emptyMap()) = EventExpansion.rowOf(shared, extra)

    @Test
    fun `the update re-checks every column of the set it carries as read, and its stamp when it writes one`() {
        val start = ms("2026-12-01T08:00:00Z")
        val shared = row(start, start + 3_600_000)
        val (selection, args) = SeriesLengths.recheck(42L, set(shared), null, withStamp = false)
        assertEquals(
            "_id = ? AND dtstart = ? AND dtend = ? AND duration IS NULL AND rrule = ? AND rdate IS NULL AND exrule IS NULL AND " +
                "exdate IS NULL AND allDay = ? AND eventTimezone = ? AND eventEndTimezone IS NULL AND ${SeriesLengths.SERIES_SHAPE_SQL}",
            selection
        )
        assertEquals(listOf("42", start.toString(), (start + 3_600_000).toString(), "FREQ=WEEKLY;COUNT=10", "0", "Europe/Berlin"), args.toList())
        val stamp = FullResyncRecord.stamp("0123456789abcdef", "fedcba9876543210")
        val (withStamp, stampArgs) = SeriesLengths.recheck(42L, set(shared), stamp, withStamp = true)
        assertTrue(withStamp.endsWith("${SeriesLengths.SERIES_SHAPE_SQL} AND sync_data10 = ?"))
        assertEquals(listOf("42", start.toString(), (start + 3_600_000).toString(), "FREQ=WEEKLY;COUNT=10", "0", "Europe/Berlin", stamp), stampArgs.toList())
        // An ALL_DAY read as NULL is checked as 0, the column's default.
        val noFlag = SeriesLengths.recheck(7L, set(row(start, start + 1000, changes = mapOf(CalendarContract.Events.ALL_DAY to null))), null, false)
        assertTrue(noFlag.first.contains("allDay = ?"))
        assertEquals("0", noFlag.second[4])
        // The columns the shared read lacks, from the set's own read: an EXRULE, the end's zone.
        val (more, moreArgs) = SeriesLengths.recheck(
            42L, set(shared, mapOf(CalendarContract.Events.EXRULE to "FREQ=MONTHLY", CalendarContract.Events.EVENT_END_TIMEZONE to "UTC")), null, false
        )
        assertTrue(more.contains("exrule = ? AND exdate IS NULL AND allDay = ? AND eventTimezone = ? AND eventEndTimezone = ?"))
        assertEquals(listOf("FREQ=MONTHLY", "0", "Europe/Berlin", "UTC"), moreArgs.toList().drop(4))
    }

    @Test
    fun `a deleted row waiting to go up takes its length alone, and the update re-checks that it is still deleted`() {
        // A Local to Remote full re-sync stamps tombstones too, so they are converted; their length shows nowhere, and the set's
        // DTSTART would make the provider give a deleted one-off event an instance again (EventExpansion).
        val start = ms("2026-12-01T08:00:00Z")
        val oneOff = single(start, "PT1H")
        val tombstone = set(oneOff, mapOf(CalendarContract.Events.DELETED to "1"))
        assertEquals(
            mapOf(CalendarContract.Events.DTEND to start + 3_600_000, CalendarContract.Events.DURATION to null),
            SeriesLengths.lengthWrite(tombstone, SeriesLengths.converted(oneOff)!!)
        )
        val (selection, args) = SeriesLengths.recheck(5L, tombstone, null, withStamp = false)
        assertTrue(selection, selection.endsWith("eventEndTimezone IS NULL AND deleted = ? AND ${SeriesLengths.SINGLE_SHAPE_SQL}"))
        assertEquals("1", args.last())
        // A live row: the whole set, and the update re-checks that it is still live.
        val live = set(oneOff, mapOf(CalendarContract.Events.DELETED to "0"))
        assertEquals(start, SeriesLengths.lengthWrite(live, SeriesLengths.converted(oneOff)!!)!![CalendarContract.Events.DTSTART])
        assertEquals("0", SeriesLengths.recheck(5L, live, null, withStamp = false).second.last())
    }

    @Test
    fun `a single edit's update re-checks its link to its series too`() {
        val start = ms("2026-12-01T08:00:00Z")
        val edit = set(
            single(start, "PT1H"),
            mapOf(
                CalendarContract.Events.ORIGINAL_ID to "12", CalendarContract.Events.ORIGINAL_SYNC_ID to "made-up-series-id",
                CalendarContract.Events.ORIGINAL_INSTANCE_TIME to start.toString(), CalendarContract.Events.ORIGINAL_ALL_DAY to "0",
            )
        )
        val (selection, args) = SeriesLengths.recheck(13L, edit, null, withStamp = false)
        assertTrue(selection, selection.contains(
            "eventEndTimezone IS NULL AND original_id = ? AND original_sync_id = ? AND originalInstanceTime = ? AND originalAllDay = ? AND " +
                SeriesLengths.SINGLE_SHAPE_SQL
        ))
        assertEquals(listOf("12", "made-up-series-id", start.toString(), "0"), args.toList().takeLast(4))
    }

    @Test
    fun `the write carries the row's whole expansion set as read, only its end and length changed (EventExpansion)`() {
        // The provider expands a row again only from an update that carries DTSTART, and then from the update's own values:
        // DTEND and DURATION alone left the instances every calendar app shows with the lengths from before (Note 10+).
        val start = at("2026-12-01T09:00", "Europe/Berlin")
        val before = row(start, start + 5_400_000, changes = mapOf(CalendarContract.Events.EXDATE to "20261208T090000"))
        val written = SeriesLengths.lengthWrite(set(before, mapOf(CalendarContract.Events.EXRULE to "FREQ=YEARLY")), SeriesLengths.converted(before)!!)!!
        assertEquals(
            mapOf(
                CalendarContract.Events.DTSTART to start, CalendarContract.Events.DTEND to null, CalendarContract.Events.DURATION to "P5400S",
                CalendarContract.Events.RRULE to "FREQ=WEEKLY;COUNT=10", CalendarContract.Events.RDATE to null,
                CalendarContract.Events.EXRULE to "FREQ=YEARLY", CalendarContract.Events.EXDATE to "20261208T090000",
                CalendarContract.Events.ALL_DAY to 0L, CalendarContract.Events.EVENT_TIMEZONE to "Europe/Berlin",
                CalendarContract.Events.EVENT_END_TIMEZONE to null,
            ),
            written
        )
        // A one-off event: its new DTEND with DTSTART and ALL_DAY, the values the provider expands a one-off event from.
        val oneOff = single(start, "PT1H30M")
        val oneOffWritten = SeriesLengths.lengthWrite(set(oneOff), SeriesLengths.converted(oneOff)!!)!!
        assertEquals(start + 5_400_000, oneOffWritten[CalendarContract.Events.DTEND])
        assertNull(oneOffWritten[CalendarContract.Events.DURATION])
        assertEquals(start, oneOffWritten[CalendarContract.Events.DTSTART])
        assertEquals(0L, oneOffWritten[CalendarContract.Events.ALL_DAY])
        assertTrue(oneOffWritten.containsKey(CalendarContract.Events.RRULE) && oneOffWritten[CalendarContract.Events.RRULE] == null)
        // A single edit: its link too, so the provider expands its series again with it.
        val edit = set(oneOff, mapOf(CalendarContract.Events.ORIGINAL_SYNC_ID to "made-up-series-id", CalendarContract.Events.ORIGINAL_INSTANCE_TIME to start.toString()))
        val editWritten = SeriesLengths.lengthWrite(edit, SeriesLengths.converted(oneOff)!!)!!
        assertEquals("made-up-series-id", editWritten[CalendarContract.Events.ORIGINAL_SYNC_ID])
        assertEquals(start, editWritten[CalendarContract.Events.ORIGINAL_INSTANCE_TIME])
        assertTrue(editWritten.containsKey(CalendarContract.Events.ORIGINAL_ID))
        // A restore of a lost series' length carries the set the same way.
        val (_, restored) = SeriesLengths.restored(row(start, null), SyncedTimes.encode(row(start, start + 5_400_000)))!!
        assertEquals("P5400S", SeriesLengths.lengthWrite(set(row(start, null)), restored)!![CalendarContract.Events.DURATION])
        // A value of the set read as a BLOB: the row is left as it is.
        assertNull(SeriesLengths.lengthWrite(set(before, mapOf(CalendarContract.Events.EXRULE to ResyncFingerprint.BLOB_VALUE)), SeriesLengths.converted(before)!!))
    }

    @Test
    fun `no unchanged row looks changed - the collision check's baseline and the time record move with the row`() {
        val start = at("2026-12-01T09:00", "Europe/Berlin")
        val before = row(start, start + 3_600_000)
        val after = SeriesLengths.converted(before)!!
        // The collision check's fingerprint covers DTEND and DURATION: the conversion changes it.
        assertNotEquals(EventConflictGuard.fingerprintOf(before), EventConflictGuard.fingerprintOf(after))
        // A baseline taken from the row as it stood follows it, and so does the upload's time record.
        val (fp, times) = SeriesLengths.rebaselined(EventConflictGuard.fingerprintOf(before), SyncedTimes.encode(before), before, after)!!
        assertEquals(EventConflictGuard.fingerprintOf(after), fp)
        assertEquals(SyncedTimes.encode(after), times)
        val edits = SyncedTimes.edits(after, fp, times)
        assertTrue(edits.startUntouched && edits.endUntouched)
        assertEquals(EventConflictGuard.Resolution.PERSONAL_ONLY, EventConflictGuard.classify(fp, EventConflictGuard.fingerprintOf(after)))
        // One that differed (a title changed on the phone and not sent yet) stays, so the change still shows; the time record,
        // which named the row's times as they stood, follows them on its own.
        val other = EventConflictGuard.fingerprintOf(row(start, start + 3_600_000, changes = mapOf(CalendarContract.Events.TITLE to "Old title")))
        assertEquals(other to SyncedTimes.encode(after), SeriesLengths.rebaselined(other, SyncedTimes.encode(before), before, after))
        assertEquals(EventConflictGuard.Resolution.CONFLICT, EventConflictGuard.classify(other, EventConflictGuard.fingerprintOf(after)))
        // A time record of other times (the end moved on the phone) stays too: with both as they were, nothing to write.
        val movedTimes = SyncedTimes.encode(row(start, start + 7_200_000))
        assertNull(SeriesLengths.rebaselined(other, movedTimes, before, after))
        // Neither named it: nothing to write.
        assertNull(SeriesLengths.rebaselined(other, "1|x|y|z|w", before, after))
        assertNull(SeriesLengths.rebaselined(null, null, before, after))
    }

    @Test
    fun `a calendar app's rewrite in DTEND of a series the download wrote reads as unchanged again once converted`() {
        // The download writes a timed series as "P3600S" (DownloadTimes.seriesSeconds) and an all-day one as seconds the
        // provider stores as "P1D": the baselines are taken from those rows.
        val start = at("2026-12-01T09:00", "Europe/Berlin")
        val downloaded = row(start, null, changes = mapOf(CalendarContract.Events.DURATION to "P3600S"))
        val rewritten = row(start, start + 3_600_000)
        assertNotEquals("before: a change of shape alone looked like an edit", EventConflictGuard.fingerprintOf(downloaded), EventConflictGuard.fingerprintOf(rewritten))
        assertEquals(EventConflictGuard.fingerprintOf(downloaded), EventConflictGuard.fingerprintOf(SeriesLengths.converted(rewritten)!!))
        val edits = SyncedTimes.edits(SeriesLengths.converted(rewritten)!!, null, SyncedTimes.encode(downloaded))
        assertTrue("the end the user did not touch goes back as Proton's own text", edits.endUntouched)
        val day = ms("2026-12-01T00:00:00Z")
        val downloadedDay = row(day, null, allDay = true, changes = mapOf(CalendarContract.Events.DURATION to "P1D"))
        val rewrittenDay = row(day, day + 86_400_000L, allDay = true)
        assertEquals(EventConflictGuard.fingerprintOf(downloadedDay), EventConflictGuard.fingerprintOf(SeriesLengths.converted(rewrittenDay)!!))
    }

    @Test
    fun `a row still as a full re-sync stamped it stays so, with no emails, and another stamp is left as it is`() {
        val record = FullResyncRecord.Record(SyncPreferences.FORCED_RESYNC_LOCAL_TO_REMOTE, "0123456789abcdef", 1L, 2L, 3L + FullResyncRecord.LIFETIME_MS)
        val guests = listOf(ResyncFingerprint.Guest("guest@example.test", CalendarContract.Attendees.TYPE_REQUIRED, CalendarContract.Attendees.RELATIONSHIP_ATTENDEE))
        val start = ms("2026-12-01T08:00:00Z")
        val before = row(start, start + 3_600_000)
        val after = SeriesLengths.converted(before)!!
        val stamp = FullResyncRecord.stamp(record.id, ResyncFingerprint.of(before, false, guests))
        assertTrue(FullResyncRules.uploadsAsResync(record, stamp, ResyncFingerprint.of(before, false, guests)))
        // Converted without the new stamp, it would no longer be as stamped, and would go up as an edit, with its emails.
        assertFalse(FullResyncRules.uploadsAsResync(record, stamp, ResyncFingerprint.of(after, false, guests)))
        val restamped = SeriesLengths.restamp(stamp, before, after, false, guests)!!
        assertTrue(FullResyncRules.uploadsAsResync(record, restamped, ResyncFingerprint.of(after, false, guests)))
        assertEquals(record.id, FullResyncRecord.stampOf(restamped)!!.first)
        // A tombstone keeps its standing too.
        val deletedStamp = FullResyncRecord.stamp(record.id, ResyncFingerprint.of(before, true, guests))
        val deletedRestamp = SeriesLengths.restamp(deletedStamp, before, after, true, guests)!!
        assertTrue(FullResyncRules.uploadsAsResync(record, deletedRestamp, ResyncFingerprint.of(after, true, guests)))
        // A stamp that no longer named the row (a change made since, or other guests): left as it is.
        assertNull(SeriesLengths.restamp(stamp, before, after, false, emptyList()))
        assertNull(SeriesLengths.restamp(stamp, row(start, start + 60_000), SeriesLengths.converted(row(start, start + 60_000))!!, false, guests))
        // No stamp, or one this version did not write.
        assertNull(SeriesLengths.restamp(null, before, after, false, guests))
        assertNull(SeriesLengths.restamp("not a stamp", before, after, false, guests))
    }

    @Test
    fun `a length an earlier version's write took comes back from the record its upload left, and nothing else does`() {
        val start = at("2026-12-01T09:00", "Europe/Berlin")
        val end = start + 5_400_000
        // What an upload before 2.2.10 recorded (before its writes back) and what the provider's clean-up left of the row.
        val uploaded = row(start, end)
        val record = SyncedTimes.encode(uploaded)
        val baseline = EventConflictGuard.fingerprintOf(uploaded)
        val lost = row(start, null)
        val (asSynced, after) = SeriesLengths.restored(lost, record)!!
        assertEquals(uploaded, asSynced)
        assertEquals("P5400S", after[EventConflictGuard.COLUMN_DURATION])
        assertNull(after[EventConflictGuard.COLUMN_DTEND])
        assertEquals("the same row as a conversion of the uploaded one", SeriesLengths.converted(uploaded), after)
        // Before: the upload sent no length (the epoch until 2.2.10); now the end the upload had sent.
        assertEquals(start, uploadEnd(lost))
        assertEquals(end, uploadEnd(after))
        // The baselines taken with the record follow, so the row reads as unchanged since that upload.
        val (fp, times) = SeriesLengths.rebaselined(baseline, record, asSynced, after)!!
        assertEquals(EventConflictGuard.fingerprintOf(after), fp)
        assertTrue(SyncedTimes.edits(after, fp, times).endUntouched)
        // All-day: days.
        val day = ms("2026-12-01T00:00:00Z")
        val allDay = row(day, day + 3 * 86_400_000L, allDay = true)
        assertEquals("P3D", SeriesLengths.restored(row(day, null, allDay = true), SyncedTimes.encode(allDay))!!.second[EventConflictGuard.COLUMN_DURATION])
        // Nothing to give back: no record, one of another version, one without DTEND (a download that left none: the re-time
        // pass downloads such a row again), one with DURATION, a start or zone moved since, a row with a length or no series.
        assertNull(SeriesLengths.restored(lost, null))
        assertNull(SeriesLengths.restored(lost, "2|$start|$end||Europe/Berlin"))
        assertNull(SeriesLengths.restored(lost, SyncedTimes.encode(row(start, null))))
        assertNull(SeriesLengths.restored(lost, SyncedTimes.encode(row(start, null, changes = mapOf(CalendarContract.Events.DURATION to "P5400S")))))
        assertNull(SeriesLengths.restored(row(start + 3_600_000, null), record))
        assertNull(SeriesLengths.restored(row(start, null, zone = "Europe/Paris"), record))
        assertNull(SeriesLengths.restored(uploaded, record))
        assertNull(SeriesLengths.restored(row(start, null, changes = mapOf(CalendarContract.Events.DURATION to "P1S")), record))
        assertNull(SeriesLengths.restored(row(start, null, changes = mapOf(CalendarContract.Events.RRULE to null)), record))
        // A title changed on the phone since: the length still comes back, the changed title still shows.
        val retitled = row(start, null, changes = mapOf(CalendarContract.Events.TITLE to "Changed on the phone"))
        val (retitledSynced, retitledAfter) = SeriesLengths.restored(retitled, record)!!
        val kept = SeriesLengths.rebaselined(baseline, record, retitledSynced, retitledAfter)!!
        assertEquals(baseline, kept.first)
        assertEquals(EventConflictGuard.Resolution.CONFLICT, EventConflictGuard.classify(kept.first, EventConflictGuard.fingerprintOf(retitledAfter)))
        assertTrue(SyncedTimes.edits(retitledAfter, kept.first, kept.second).endUntouched)
    }

    @Test
    fun `a restore re-checks that the row still has no end`() {
        val start = ms("2026-12-01T08:00:00Z")
        val (selection, args) = SeriesLengths.recheck(9L, set(row(start, null)), null, withStamp = false)
        assertEquals(
            "_id = ? AND dtstart = ? AND dtend IS NULL AND duration IS NULL AND rrule = ? AND rdate IS NULL AND exrule IS NULL AND " +
                "exdate IS NULL AND allDay = ? AND eventTimezone = ? AND eventEndTimezone IS NULL AND ${SeriesLengths.SERIES_LOST_SQL}",
            selection
        )
        assertEquals(listOf("9", start.toString(), "FREQ=WEEKLY;COUNT=10", "0", "Europe/Berlin"), args.toList())
        assertTrue(SeriesLengths.SERIES_LOST_SQL.contains("dtend IS NULL"))
        assertFalse(SeriesLengths.SERIES_LOST_SQL.contains("dtend IS NOT NULL"))
        // Another row's restore: still neither, still no series.
        val (single, singleArgs) = SeriesLengths.recheck(9L, set(single(start, null)), null, withStamp = false)
        assertEquals(
            "_id = ? AND dtstart = ? AND dtend IS NULL AND duration IS NULL AND rrule IS NULL AND rdate IS NULL AND exrule IS NULL AND " +
                "exdate IS NULL AND allDay = ? AND eventTimezone = ? AND eventEndTimezone IS NULL AND ${SeriesLengths.SINGLE_LOST_SQL}",
            single
        )
        assertEquals(listOf("9", start.toString(), "0", "Europe/Berlin"), singleArgs.toList())
    }

    @Test
    fun `a one-off event's update re-checks its DURATION as read and that it is still no series with no DTEND`() {
        val start = ms("2026-12-01T08:00:00Z")
        val (selection, args) = SeriesLengths.recheck(11L, set(single(start, "PT1H30M")), null, withStamp = false)
        assertEquals(
            "_id = ? AND dtstart = ? AND dtend IS NULL AND duration = ? AND rrule IS NULL AND rdate IS NULL AND exrule IS NULL AND " +
                "exdate IS NULL AND allDay = ? AND eventTimezone = ? AND eventEndTimezone IS NULL AND ${SeriesLengths.SINGLE_SHAPE_SQL}",
            selection
        )
        assertEquals(listOf("11", start.toString(), "PT1H30M", "0", "Europe/Berlin"), args.toList())
        val stamp = FullResyncRecord.stamp("0123456789abcdef", "fedcba9876543210")
        val (withStamp, stampArgs) = SeriesLengths.recheck(11L, set(single(start, "PT1H30M")), stamp, withStamp = true)
        assertTrue(withStamp.endsWith("${SeriesLengths.SINGLE_SHAPE_SQL} AND sync_data10 = ?"))
        assertEquals(listOf("11", start.toString(), "PT1H30M", "0", "Europe/Berlin", stamp), stampArgs.toList())
    }

    @Test
    fun `a one-off event saved with DURATION and no DTEND keeps its length as DTEND, the end Android showed and the upload sends`() {
        val start = at("2026-12-01T09:00", "Europe/Berlin")
        for ((value, seconds) in listOf("PT1H30M" to 5_400L, "P5400S" to 5_400L, "PT45M" to 2_700L, "P1DT2H" to 93_600L, "P1W" to 604_800L)) {
            val before = single(start, value)
            assertTrue(value, SeriesLengths.lengthAtRisk(before))
            val after = SeriesLengths.converted(before)!!
            // calendarcommon2 Duration.addTo: DTSTART plus the seconds, a day 86400 of them, the end Android showed.
            assertEquals(value, (start + seconds * 1000).toString(), dtEnd(after))
            assertNull(value, duration(after))
            for (i in columns.indices) {
                if (i != EventConflictGuard.COLUMN_DTEND && i != EventConflictGuard.COLUMN_DURATION) assertEquals(columns[i], before[i], after[i])
            }
            assertFalse("converted, it is at risk no more", SeriesLengths.lengthAtRisk(after))
            // The end the upload sends, from either shape: DTSTART plus the DURATION, then DTEND itself.
            assertEquals(value, start + seconds * 1000, singleUploadEnd(before))
            assertEquals(value, start + seconds * 1000, singleUploadEnd(after))
        }
    }

    @Test
    fun `a one-off event's end is the instant Android computed, whatever the zone and a clock change in between`() {
        val cases = listOf(
            Triple("Europe/Berlin", "2026-03-28T12:00", "P1D"),
            Triple("Europe/Berlin", "2026-10-25T01:30", "PT2H"),
            Triple("America/Vancouver", "2026-11-01T00:30", "PT90M"),
            Triple("Asia/Kolkata", "2026-12-01T09:15", "PT45M"),
            Triple("Pacific/Chatham", "2026-04-05T02:30", "PT1H45M"),
            Triple("UTC", "2026-12-01T23:00", "PT2H"),
        )
        for ((zone, from, value) in cases) {
            val start = at(from, zone)
            val before = single(start, value, zone = zone)
            val after = SeriesLengths.converted(before)!!
            assertEquals(zone, start + IcalDurations.seconds(value)!! * 1000, dtEnd(after)!!.toLong())
            // The upload writes the end in the row's zone: the same text from either shape.
            assertEquals(zone, ICalUtils.formatLocalTimestamp(singleUploadEnd(before), zone), ICalUtils.formatLocalTimestamp(singleUploadEnd(after), zone))
        }
        // A day of DURATION across Berlin's spring forward is 24 hours: 13:00 the next day on the wall, as Android showed it.
        assertEquals(at("2026-03-29T13:00", "Europe/Berlin"), SeriesLengths.endOf(at("2026-03-28T12:00", "Europe/Berlin"), "P1D", allDay = false))
    }

    @Test
    fun `an all-day one-off event's end is a UTC midnight, as the provider keeps it, with the date the upload sends`() {
        val day = ms("2026-12-01T00:00:00Z")
        assertEquals(day + 86_400_000L, dtEnd(SeriesLengths.converted(single(day, "P1D", allDay = true))!!)!!.toLong())
        assertEquals(day + 2 * 86_400_000L, dtEnd(SeriesLengths.converted(single(day, "P2D", allDay = true))!!)!!.toLong())
        assertEquals(day + 7 * 86_400_000L, dtEnd(SeriesLengths.converted(single(day, "P1W", allDay = true))!!)!!.toLong())
        // A part of a day: fixAllDayTime would set the end back to its midnight anyway; the upload sends the end's date.
        for (value in listOf("PT1H", "P1DT2H", "P2DT23H59M")) {
            val before = single(day, value, allDay = true)
            val after = SeriesLengths.converted(before)!!
            assertEquals(value, 0L, Math.floorMod(dtEnd(after)!!.toLong(), 86_400_000L))
            assertEquals(value, ICalUtils.formatDate(singleUploadEnd(before)), ICalUtils.formatDate(singleUploadEnd(after)))
        }
        // A zero length stays as it showed.
        assertEquals(day.toString(), dtEnd(SeriesLengths.converted(single(day, "P0D", allDay = true))!!))
    }

    @Test
    fun `a one-off event's zero length is kept, a negative one is none, and a value nobody reads is left alone`() {
        val start = at("2026-12-01T09:00", "Europe/Berlin")
        for (zero in listOf("PT0S", "P0D", "P0S")) {
            val after = SeriesLengths.converted(single(start, zero))!!
            assertEquals(zero, start.toString(), dtEnd(after))
            assertEquals(zero, start, singleUploadEnd(single(start, zero)))
            assertEquals(zero, start, singleUploadEnd(after))
        }
        // An end before the start: no length; the upload sends none from either shape.
        val negative = single(start, "-PT1H")
        assertEquals(start.toString(), dtEnd(SeriesLengths.converted(negative)!!))
        assertEquals(start, singleUploadEnd(negative))
        // A DURATION IcalDurations does not read: the row is left as it is.
        assertNull(SeriesLengths.converted(single(start, "an hour")))
        assertNull(SeriesLengths.endOf(start, "an hour", allDay = false))
        assertNull(SeriesLengths.converted(single(start, "PT1H", changes = mapOf(CalendarContract.Events.DTSTART to null))))
    }

    @Test
    fun `a one-off event's baselines and its re-sync stamp follow its conversion, and a shape-only rewrite reads as unchanged`() {
        val start = at("2026-12-01T09:00", "Europe/Berlin")
        val before = single(start, "PT1H")
        val after = SeriesLengths.converted(before)!!
        assertNotEquals(EventConflictGuard.fingerprintOf(before), EventConflictGuard.fingerprintOf(after))
        val (fp, times) = SeriesLengths.rebaselined(EventConflictGuard.fingerprintOf(before), SyncedTimes.encode(before), before, after)!!
        assertEquals(EventConflictGuard.fingerprintOf(after), fp)
        assertEquals(SyncedTimes.encode(after), times)
        assertTrue(SyncedTimes.edits(after, fp, times).endUntouched)
        // Stamped by a Local to Remote re-sync as it stood: still as stamped after the conversion, so no emails.
        val record = FullResyncRecord.Record(SyncPreferences.FORCED_RESYNC_LOCAL_TO_REMOTE, "0123456789abcdef", 1L, 2L, 3L + FullResyncRecord.LIFETIME_MS)
        val stamp = FullResyncRecord.stamp(record.id, ResyncFingerprint.of(before, false, emptyList()))
        assertFalse(FullResyncRules.uploadsAsResync(record, stamp, ResyncFingerprint.of(after, false, emptyList())))
        assertTrue(FullResyncRules.uploadsAsResync(record, SeriesLengths.restamp(stamp, before, after, false, emptyList()), ResyncFingerprint.of(after, false, emptyList())))
        // The download writes a one-off event with DTEND: a calendar app's rewrite of it with DURATION, the same length,
        // reads as unchanged again once converted, for the collision check and the time record alike.
        val downloaded = single(start, null, end = start + 3_600_000)
        assertNotEquals(EventConflictGuard.fingerprintOf(downloaded), EventConflictGuard.fingerprintOf(before))
        assertEquals(EventConflictGuard.fingerprintOf(downloaded), EventConflictGuard.fingerprintOf(after))
        assertTrue(SyncedTimes.edits(after, null, SyncedTimes.encode(downloaded)).endUntouched)
    }

    @Test
    fun `a one-off event's length an earlier write took comes back as DTEND, its baselines left as they were`() {
        val start = at("2026-12-01T09:00", "Europe/Berlin")
        // What an upload recorded (before its writes back) and what the provider's clean-up left of the row.
        val uploaded = single(start, "PT1H30M")
        val record = SyncedTimes.encode(uploaded)
        val lost = single(start, null)
        val (asSynced, after) = SeriesLengths.restored(lost, record)!!
        assertEquals("PT1H30M", duration(asSynced))
        assertEquals((start + 5_400_000).toString(), dtEnd(after))
        assertNull(duration(after))
        assertEquals("the same row as a conversion of the uploaded one", SeriesLengths.converted(uploaded), after)
        // Before: no length (the epoch until 2.2.10); now its own end.
        assertEquals(start, singleUploadEnd(lost))
        assertEquals(start + 5_400_000, singleUploadEnd(after))
        // Its baselines stay (Converted.baselinesFollow): with the record as that upload left it, the end does not read as
        // untouched, so the next upload sends the phone's end and not Proton's text of the end that went up then.
        val edits = SyncedTimes.edits(after, EventConflictGuard.fingerprintOf(uploaded), record)
        assertTrue(edits.startUntouched)
        assertFalse(edits.endUntouched)
        // Nothing to give back: a download's record (DTEND), one with neither, a start or zone moved since, a row with a length.
        assertNull(SeriesLengths.restored(lost, SyncedTimes.encode(single(start, null, end = start + 5_400_000))))
        assertNull(SeriesLengths.restored(lost, SyncedTimes.encode(single(start, null))))
        assertNull(SeriesLengths.restored(single(start + 60_000, null), record))
        assertNull(SeriesLengths.restored(single(start, null, zone = "Europe/Paris"), record))
        assertNull(SeriesLengths.restored(uploaded, record))
        assertNull(SeriesLengths.restored(single(start, null, end = start + 60_000), record))
        // A series' record does not restore a one-off event, nor a one-off event's a series.
        assertNull(SeriesLengths.restored(lost, SyncedTimes.encode(row(start, start + 5_400_000))))
        assertNull(SeriesLengths.restored(row(start, null), record))
        // All-day: whole days.
        val day = ms("2026-12-01T00:00:00Z")
        val allDay = SeriesLengths.restored(single(day, null, allDay = true), SyncedTimes.encode(single(day, "P2D", allDay = true)))!!
        assertEquals((day + 2 * 86_400_000L).toString(), dtEnd(allDay.second))
    }

    @Test
    fun `a pass's log line gives counts, row ids and a failure's class only`() {
        val start = ms("2026-12-01T08:00:00Z")
        val series = row(start, start + 3_600_000)
        val oneOff = single(start, "PT1H")
        val pass = SeriesLengths.Pass(
            written = listOf(
                SeriesLengths.Converted(3L, series, SeriesLengths.converted(series)!!),
                SeriesLengths.Converted(4L, oneOff, SeriesLengths.converted(oneOff)!!),
                SeriesLengths.Converted(5L, series, SeriesLengths.converted(series)!!, restoredLength = true),
                SeriesLengths.Converted(6L, oneOff, SeriesLengths.converted(oneOff)!!, restoredLength = true, baselinesFollow = false),
            ),
            failed = listOf(7L, 8L),
            rebaselined = 2,
            failure = IllegalStateException("made-up message"),
        )
        assertTrue(pass.eventful)
        assertTrue(pass.written[0].series)
        assertFalse(pass.written[1].series)
        assertEquals(
            "1 repeating event(s) saved with an end time and no length keep it in DURATION (no DTEND): rows 3; 1 one-off " +
                "event(s) or single edit(s) saved with a length and no end time keep it as DTEND (no DURATION): rows 4; 2 given " +
                "back the length an earlier write took, as their last upload recorded it: rows 5,6; 2 not written, left for the " +
                "next pass: rows 7,8; 2 mapping baseline(s) kept in step; failed: IllegalStateException",
            pass.summary()
        )
        // Never a value of a row, nor a failure's message.
        assertFalse(pass.summary().contains("Sync fixture"))
        assertFalse(pass.summary().contains("made-up message"))
        assertFalse(SeriesLengths.Pass(emptyList(), emptyList(), 0, null).eventful)
        assertTrue(SeriesLengths.Pass(emptyList(), emptyList(), 0, IllegalStateException()).eventful)
        assertTrue(SeriesLengths.Pass(emptyList(), listOf(1L), 0, null).eventful)
    }

    @Test
    fun `the converted row's log form names its id only`() {
        val start = ms("2026-12-01T08:00:00Z")
        val before = row(start, start + 3_600_000)
        val c = SeriesLengths.Converted(5L, before, SeriesLengths.converted(before)!!)
        assertEquals("Converted(id=5, restoredLength=false)", c.toString())
    }
}
