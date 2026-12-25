package me.proton.sync.calendar

import android.provider.CalendarContract.Events
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * 2.3.2 (B-051, the owner's decision): a series changed between timed and all-day drops the dates deleted in its old form, as Proton web does,
 * and the phone shows what Proton has, after the upload and after the next download. Played on the phone's rows on a real SQLite with the
 * app's own rules and selections ([sync] does what CalendarSyncAdapter.dropDatesOfOldForm, collectCancelledExdates, buildIcalParts and
 * writeParentExdates do, in their order), the download through DownloadTimes.
 */
class SwitchedSeriesTest {

    private val series = 1L
    private val first: LocalDate = LocalDate.parse("2026-12-01")
    private val christmasEve: LocalDate = LocalDate.parse("2026-12-24")

    private class Row(val id: Long, val instance: Long, val counts: Boolean)

    /** A daily series in [zone], its phone rows, and what Proton has of it. */
    private inner class Life(val zone: String, var time: LocalTime?) : AutoCloseable {
        val db = EventRowsOnSqlite()
        var dtStartLine: String? = null
        var exdateLine = ""
        private var next = 100L
        /** The rows that are events of their own on Proton: edited occurrences. */
        val mapped = HashSet<Long>()
        /** The new dates of the last update, which its guests are told were called off. */
        var calledOff = emptyList<String>()

        private val allDay get() = time == null
        private fun startOn(day: LocalDate, at: LocalTime? = time): Long =
            if (at == null) day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() else day.atTime(at).atZone(ZoneId.of(zone)).toInstant().toEpochMilli()

        init { db.insert(series, Events.CALENDAR_ID to 1, Events.DTSTART to startOn(first), Events.ALL_DAY to flag(allDay), Events.EVENT_TIMEZONE to rowZone(), Events.DIRTY to 1) }

        private fun flag(on: Boolean) = if (on) 1 else 0
        private fun rowZone() = if (allDay) "UTC" else zone

        /** A calendar app deletes the occurrence on [day]; [madeAllDay]: that occurrence was changed to all-day before. */
        fun delete(day: LocalDate, madeAllDay: Boolean = false) = db.insert(
            next++, Events.CALENDAR_ID to 1, Events.ORIGINAL_ID to series, Events.STATUS to Events.STATUS_CANCELED, Events.DIRTY to 1, Events.ORIGINAL_INSTANCE_TIME to startOn(day),
            Events.ORIGINAL_ALL_DAY to flag(allDay), Events.ALL_DAY to flag(allDay || madeAllDay), Events.EVENT_TIMEZONE to if (madeAllDay) "UTC" else rowZone()
        )

        fun change(to: LocalTime?) {
            time = to
            db.write(series, mapOf(Events.DTSTART to startOn(first), Events.ALL_DAY to flag(allDay), Events.EVENT_TIMEZONE to rowZone(), Events.DIRTY to 1))
        }

        private fun cancelled(switched: Boolean) = db.ids(CancelledExdates.selection(series)).map { id ->
            fun number(column: String) = db.value(id, column)?.toLong() ?: 0L
            val instance = number(Events.ORIGINAL_INSTANCE_TIME)
            Row(id, instance, SeriesExdates.counts(instance, number(Events.ORIGINAL_ALL_DAY) == 1L, allDay, switched))
        }

        fun sync() {
            val switched = SeriesExdates.switched(dtStartLine, allDay)
            val dates = SeriesExdates(rowZone(), allDay)
            if (switched) {
                db.update(mapOf(GuestExclusions.MARK_COLUMN to null), CancelledExdates.oldForm(series, allDay, marked = true))
                db.write(series, mapOf(Events.EXDATE to SeriesExdates.ofForm(db.value(series, Events.EXDATE), allDay)))
                val old = cancelled(true).filter { !it.counts && it.id !in mapped }
                db.update(mapOf(GuestExclusions.MARK_COLUMN to CancelledExdates.OLD_FORM), CancelledExdates.oldForm(series, allDay, marked = false))
                for (row in old) db.delete("${Events._ID} = ?" to arrayOf(row.id.toString()))
            }
            val column = db.value(series, Events.EXDATE)
            val exdates = cancelled(switched).filter { it.counts }.map { dates.value(it.instance) }
            val held = if (switched) SeriesExdates.ofForm(column, allDay) else column
            exdateLine = dates.line(GuestExclusions.values(held) + exdates)
            calledOff = dates.missing(held, exdates)
            dtStartLine = if (allDay) "DTSTART;VALUE=DATE:${ICalUtils.formatDate(startOn(first))}\r\n" else "DTSTART;TZID=$zone:${ICalUtils.formatLocalTimestamp(startOn(first), zone)}\r\n"
            if (dates.missing(column, exdates).isNotEmpty()) db.write(series, mapOf(Events.EXDATE to dates.with(column, exdates)))
            db.update(mapOf(Events.DIRTY to 0), "1 = 1" to emptyArray())
        }

        /** Proton's copy comes down: its column, and a new placeholder for each date, over the clean ones of before. */
        fun download() {
            val text = listOf("BEGIN:VEVENT", "UID:u", dtStartLine!!.trim(), "RRULE:FREQ=DAILY", exdateLine.trim(), "END:VEVENT").filter { it.isNotEmpty() }.joinToString("\r\n")
            val times = DownloadTimes.compute(RawEventTimes.scan(text)!!, ZoneRulesLookup.PHONE, ZoneId.of(zone))
            db.write(series, mapOf(Events.EXDATE to times.exdateColumn))
            db.delete("${Events.ORIGINAL_ID} = ? AND ${Events.DIRTY} = 0" to arrayOf(series.toString()))
            for (instant in times.exdateInstants) db.insert(
                next++, Events.CALENDAR_ID to 1, Events.ORIGINAL_ID to series, Events.STATUS to Events.STATUS_CANCELED, Events.ORIGINAL_INSTANCE_TIME to instant,
                Events.ORIGINAL_ALL_DAY to flag(times.allDay), Events.ALL_DAY to flag(times.allDay), Events.EVENT_TIMEZONE to times.exdateRowTimezone
            )
        }

        private val days = generateSequence(first) { it.plusDays(1) }.take(60)

        /** The days the phone does not show: a cancelled row at that very start, or a value of the column as Android's provider reads it, as UTC. */
        fun hiddenOnPhone(): Set<LocalDate> {
            val rows = db.ids(CancelledExdates.selection(series)).map { db.value(it, Events.ORIGINAL_INSTANCE_TIME)!!.toLong() }
            val column = GuestExclusions.values(db.value(series, Events.EXDATE)).map { v ->
                if (v.length == 8) LocalDate.parse(v, java.time.format.DateTimeFormatter.BASIC_ISO_DATE).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
                else LocalDateTime.parse(v.removeSuffix("Z"), IcalTimeValues.LOCAL_FORMAT).toInstant(ZoneOffset.UTC).toEpochMilli()
            }
            return days.filterTo(HashSet()) { startOn(it) in rows || startOn(it) in column }
        }

        /** The days Proton does not show: web compares the written date and time with the occurrence's (createExdateMap). */
        fun goneOnProton(): Set<LocalDate> {
            val values = exdateLine.trim().substringAfter(':', "").split(',').toSet()
            return days.filterTo(HashSet()) { day -> (if (allDay) ICalUtils.formatDate(startOn(day)) else day.atTime(time).format(IcalTimeValues.LOCAL_FORMAT)) in values }
        }

        fun agreeOn(name: String, vararg gone: LocalDate) {
            assertTrue("$name: one form, $exdateLine", exdateLine.isEmpty() || exdateLine.startsWith(if (allDay) "EXDATE;VALUE=DATE:" else "EXDATE;TZID=$zone:"))
            assertFalse("$name: $exdateLine", allDay && 'T' in exdateLine.substringAfter(':', ""))
            assertEquals("$name: Proton", gone.toSet(), goneOnProton())
            assertEquals("$name: the phone", gone.toSet(), hiddenOnPhone())
        }

        override fun close() = db.close()
    }

    private val zones = listOf("America/Los_Angeles", "America/New_York", "Europe/Berlin", "Asia/Kolkata", "Asia/Tokyo", "Australia/Sydney", "Pacific/Kiritimati")

    @Test
    fun `the days deleted before a change between timed and all-day are back, on Proton and the phone, and nobody hears of a date called off`() {
        val later = christmasEve.plusDays(4)
        for (zone in zones) for (hour in 0..23) for (synced in listOf(true, false)) for (allDayFirst in listOf(true, false)) {
            val name = "$zone $hour synced=$synced allDayFirst=$allDayFirst"
            val at = LocalTime.of(hour, 0)
            Life(zone, if (allDayFirst) null else at).use { life ->
                fun step(what: String, vararg gone: LocalDate, told: Int = 0) {
                    life.sync()
                    life.agreeOn("$name, $what", *gone)
                    assertEquals("$name, $what", told, life.calledOff.size)
                    life.sync()
                    life.agreeOn("$name, $what, once more", *gone)
                    life.download()
                    life.agreeOn("$name, $what, downloaded", *gone)
                }
                step("new")
                life.delete(christmasEve)
                if (synced) step("deleted", christmasEve, told = 1)
                life.change(if (allDayFirst) at else null)
                if (synced) step("changed")
                // Deleted after the change, in the new form: excluded as ever, a day that was deleted before included.
                life.delete(later)
                life.delete(christmasEve)
                step("deleted after it", christmasEve, later, told = 2)
                // A second change works as the first, and to another time of day than it had.
                life.change(if (allDayFirst) null else LocalTime.of((hour + 2) % 24, 0))
                step("changed again")
            }
        }
    }

    @Test
    fun `an occurrence made all-day and then deleted is one of its timed series, also where it starts at midnight in UTC`() {
        for (zone in zones) for (hour in 0..23) Life(zone, LocalTime.of(hour, 0)).use { life ->
            life.sync()
            life.delete(christmasEve, madeAllDay = true)
            life.sync()
            assertEquals("$zone $hour", setOf(christmasEve), life.goneOnProton())
            assertEquals("$zone $hour", setOf(christmasEve), life.hiddenOnPhone())
            life.download()
            life.agreeOn("$zone $hour", christmasEve)
            // And once the series is made all-day, no other day goes for it.
            life.delete(christmasEve.plusDays(2), madeAllDay = true)
            life.change(null)
            life.sync()
            life.agreeOn("$zone $hour, all-day")
        }
    }

    @Test
    fun `nothing is dropped from a series that was not switched, nor from one nothing says it of`() {
        for (synced in listOf(true, false)) Life("Europe/Berlin", null).use { life ->
            if (synced) life.sync()
            // A calendar app that writes neither all-day flag, and one that keeps the column with the day's midnight.
            life.db.insert(50, Events.CALENDAR_ID to 1, Events.ORIGINAL_ID to series, Events.STATUS to Events.STATUS_CANCELED, Events.DIRTY to 1,
                Events.ORIGINAL_INSTANCE_TIME to christmasEve.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(), Events.ORIGINAL_ALL_DAY to 0, Events.ALL_DAY to 0, Events.EVENT_TIMEZONE to "Europe/Berlin")
            life.db.write(series, mapOf(Events.EXDATE to "20261228T000000Z"))
            life.sync()
            assertEquals("synced=$synced", "EXDATE;VALUE=DATE:20261224,20261228\r\n", life.exdateLine)
        }
    }

    /** Its row outlives the event, and an all-day series takes a row at a UTC midnight for its day: 19:00 in New York is one. */
    @Test
    fun `an occurrence edited before the change and deleted with it, or after it, takes no other day away`() {
        for (zone in zones) for (hour in 0..23) for (after in listOf(true, false)) Life(zone, LocalTime.of(hour, 0)).use { life ->
            life.sync()
            val start = christmasEve.atTime(hour, 0).atZone(ZoneId.of(zone)).toInstant().toEpochMilli()
            life.db.insert(70, Events.CALENDAR_ID to 1, Events.ORIGINAL_ID to series, Events.ORIGINAL_INSTANCE_TIME to start, Events.ORIGINAL_ALL_DAY to 0, Events.STATUS to Events.STATUS_CONFIRMED, Events._SYNC_ID to "edit")
            life.mapped += 70
            fun delete() = life.db.write(70, mapOf(Events.STATUS to Events.STATUS_CANCELED, Events._SYNC_ID to null, Events.DIRTY to 1))
            if (!after) delete()
            life.change(null)
            life.sync()
            if (after) delete()
            life.mapped.clear() // Deleted on Proton: its row stays.
            life.sync()
            assertEquals("$zone $hour after=$after", "", life.exdateLine)
            // Made timed again, it is of the series' form once more.
            life.change(LocalTime.of(hour, 0))
            life.sync()
            assertEquals("$zone $hour after=$after", setOf(christmasEve), life.goneOnProton())
        }
    }

    @Test
    fun `a change of the time of day alone is none of these`() {
        Life("Europe/Berlin", LocalTime.of(18, 0)).use { life ->
            life.sync()
            life.delete(christmasEve)
            life.sync()
            life.change(LocalTime.of(20, 0))
            life.sync()
            assertEquals("EXDATE;TZID=Europe/Berlin:20261224T180000\r\n", life.exdateLine)
        }
    }

    @Test
    fun `Proton's date in UTC goes with the old form too`() {
        // 19:00 in New York is midnight in UTC, which an all-day series' own dates are.
        assertEquals(null, SeriesExdates.ofForm("20261225T000000Z", true))
        assertEquals("20261226", SeriesExdates.ofForm("20261225T000000Z,20261224T190000,20261226", true))
        assertEquals("20261224T190000", SeriesExdates.ofForm("20261224T190000,20261226", false))
        val same = "20261225T000000Z, 20261224T190000"
        assertTrue(same === SeriesExdates.ofForm(same, false))
        assertEquals("", SeriesExdates("UTC", true).line(GuestExclusions.values(SeriesExdates.ofForm("20261225T000000Z", true))))
    }

    @Test
    fun `the form Proton knows is that of the DTSTART last synced`() {
        for (line in listOf("DTSTART;TZID=Europe/Berlin:20261201T100000", "DTSTART:20261201T100000Z\r\n")) assertTrue(line, SeriesExdates.switched(line, true) && !SeriesExdates.switched(line, false))
        assertTrue(SeriesExdates.switched("DTSTART;VALUE=DATE:20261201\r\n", false) && !SeriesExdates.switched("DTSTART;VALUE=DATE:20261201\r\n", true))
        assertFalse("nothing recorded says no switch", SeriesExdates.switched(null, true) || SeriesExdates.switched(null, false))
        val midnight = Instant.parse("2026-12-24T00:00:00Z").toEpochMilli()
        assertTrue(SeriesExdates.counts(midnight, originalAllDay = false, seriesAllDay = true, switched = false))
        assertFalse(SeriesExdates.counts(midnight, originalAllDay = false, seriesAllDay = true, switched = true))
        assertFalse(SeriesExdates.counts(midnight + 1, originalAllDay = false, seriesAllDay = true, switched = false))
    }

    @Test
    fun `the adapter drops them before it reads the set and the row, for a series this account organises`() {
        val adapter = java.io.File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace(Regex("\\s+"), " ")
        assertTrue(adapter.contains("if (before == null && !guest) dropDatesOfOldForm(provider, account, parentId, suppressAttendeeEmails) // Collect ALL cancelled exceptions for this parent to build complete EXDATE val exdates = collectCancelledExdates(provider, account, parentId)"))
        assertTrue(adapter.contains("dropDatesOfOldForm(provider, account, row.androidEventId, quiet) uploadModifiedEvent("))
        val drop = adapter.substringAfter("private fun dropDatesOfOldForm(").substringBefore("/**")
        assertTrue(drop, drop.contains("mapping?.cachedIsOrganizer != 1) return"))
        assertTrue("a single edit's row goes its own way", drop.contains("val rows = old - trackedRows(account, old)"))
    }
}
