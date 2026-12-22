package me.proton.sync.calendar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Whether a guest's kept deletion still names an occurrence of its series (SeriesInstants, 2.2.10): when the organiser moves
 * the series or changes its rule, Proton drops the series' own exclusions and the deleted occurrence moves with the others,
 * so the marked row that named it by its start names none any more. Made-up series, zones and times only.
 */
class SeriesInstantsTest {

    private fun at(zone: String, y: Int, m: Int, d: Int, h: Int, min: Int = 0): Long =
        LocalDateTime.of(y, m, d, h, min).atZone(ZoneId.of(zone)).toInstant().toEpochMilli()

    private fun berlin(y: Int, m: Int, d: Int, h: Int, min: Int = 0) = at("Europe/Berlin", y, m, d, h, min)

    private fun day(y: Int, m: Int, d: Int): Long = LocalDate.of(y, m, d).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()

    private fun occurs(instant: Long, start: Long, rule: String?, zone: String? = "Europe/Berlin", allDay: Boolean = false, rdate: String? = null) =
        SeriesInstants.occurs(instant, start, zone, allDay, rule, rdate)

    // 2026-12-01 is a Tuesday.
    private val start = berlin(2026, 12, 1, 10)

    @Test
    fun `an occurrence of the series as written stays one, across a change of the zone's offset too`() {
        assertEquals(true, occurs(berlin(2026, 12, 15, 10), start, "FREQ=WEEKLY"))
        assertEquals(true, occurs(berlin(2027, 4, 6, 10), start, "FREQ=WEEKLY;BYDAY=TU"))
        // Its start, whatever the rule says (RFC 5545).
        assertEquals(true, occurs(start, start, "FREQ=WEEKLY;BYDAY=WE"))
        // A daily series from long ago: only a few days around the instant are stepped.
        assertEquals(true, occurs(berlin(2026, 12, 15, 10), berlin(1995, 1, 1, 10), "FREQ=DAILY"))
    }

    @Test
    fun `the organiser moved the series, its time, its day or its zone, or changed its rule`() {
        assertEquals(false, occurs(berlin(2026, 12, 15, 10), berlin(2026, 12, 1, 11), "FREQ=WEEKLY"))
        assertEquals(false, occurs(berlin(2026, 12, 15, 10), berlin(2026, 12, 2, 10), "FREQ=WEEKLY"))
        val london = at("Europe/London", 2026, 12, 1, 10)
        assertEquals(false, occurs(berlin(2026, 12, 15, 10), london, "FREQ=WEEKLY", zone = "Europe/London"))
        // Or changed the rule: every other week keeps the 15th, the 22nd is gone.
        assertEquals(true, occurs(berlin(2026, 12, 15, 10), start, "FREQ=WEEKLY;INTERVAL=2"))
        assertEquals(false, occurs(berlin(2026, 12, 22, 10), start, "FREQ=WEEKLY;INTERVAL=2"))
    }

    @Test
    fun `a start moved by whole periods keeps every later occurrence`() {
        // An organiser's client that deletes the first occurrence by moving DTSTART to the second.
        val moved = berlin(2026, 12, 8, 10)
        assertEquals(true, occurs(berlin(2026, 12, 15, 10), moved, "FREQ=WEEKLY"))
        assertEquals(true, occurs(berlin(2027, 1, 5, 10), moved, "FREQ=WEEKLY"))
        // The first one is gone from the series.
        assertEquals(false, occurs(start, moved, "FREQ=WEEKLY"))
    }

    @Test
    fun `an all-day series steps on UTC dates`() {
        assertEquals(true, occurs(day(2026, 12, 15), day(2026, 12, 1), "FREQ=WEEKLY", zone = "UTC", allDay = true))
        assertEquals(false, occurs(day(2026, 12, 16), day(2026, 12, 1), "FREQ=WEEKLY", zone = "UTC", allDay = true))
        // An all-day UNTIL takes every occurrence of its day.
        assertEquals(true, occurs(day(2026, 12, 15), day(2026, 12, 1), "FREQ=WEEKLY;UNTIL=20261215", zone = "UTC", allDay = true))
        assertEquals(false, occurs(day(2026, 12, 22), day(2026, 12, 1), "FREQ=WEEKLY;UNTIL=20261215", zone = "UTC", allDay = true))
    }

    @Test
    fun `COUNT and a UTC UNTIL end the series where they say`() {
        assertEquals(true, occurs(berlin(2026, 12, 15, 10), start, "FREQ=WEEKLY;COUNT=3"))
        assertEquals(false, occurs(berlin(2026, 12, 22, 10), start, "FREQ=WEEKLY;COUNT=3"))
        // East of UTC the last occurrence's wall time is after the UNTIL's UTC time: it is still one.
        assertEquals(true, occurs(berlin(2026, 12, 15, 10), start, "FREQ=WEEKLY;UNTIL=20261215T090000Z"))
        assertEquals(false, occurs(berlin(2026, 12, 22, 10), start, "FREQ=WEEKLY;UNTIL=20261215T090000Z"))
    }

    @Test
    fun `a fall-back overlap takes the later instant, as the provider does`() {
        // Berlin falls back on 2026-10-25 at 03:00: 02:30 is 00:30Z and again 01:30Z; the provider gives the later one.
        val daily = berlin(2026, 10, 20, 2, 30)
        val later = LocalDateTime.of(2026, 10, 25, 1, 30).toInstant(ZoneOffset.UTC).toEpochMilli()
        val earlier = LocalDateTime.of(2026, 10, 25, 0, 30).toInstant(ZoneOffset.UTC).toEpochMilli()
        assertEquals(true, occurs(later, daily, "FREQ=DAILY"))
        assertEquals(false, occurs(earlier, daily, "FREQ=DAILY"))
    }

    @Test
    fun `extra dates are occurrences, and a series without a rule has only those`() {
        val extra = LocalDateTime.of(2026, 12, 3, 9, 0).toInstant(ZoneOffset.UTC).toEpochMilli()
        assertEquals(true, occurs(extra, start, "FREQ=WEEKLY", rdate = "20261203T090000Z"))
        assertEquals(true, occurs(extra, start, null, rdate = "20261201T090000Z,20261203T090000Z"))
        assertEquals(false, occurs(berlin(2026, 12, 15, 10), start, null, rdate = "20261203T090000Z"))
        assertEquals(true, occurs(day(2026, 12, 3), day(2026, 12, 1), null, zone = "UTC", allDay = true, rdate = "20261201,20261203"))
    }

    @Test
    fun `what cannot be told is null, and the caller keeps the row`() {
        assertNull("zone", occurs(berlin(2026, 12, 15, 10), start, "FREQ=WEEKLY", zone = "Made/Up_Zone"))
        assertNull("rule", occurs(berlin(2026, 12, 15, 10), start, "FREQ=NOTHING;BYMADEUP=1"))
        assertNull("until", occurs(berlin(2026, 12, 15, 10), start, "FREQ=WEEKLY;UNTIL=20261215T100000"))
        assertNull("rdate", occurs(berlin(2026, 12, 15, 10), start, "FREQ=WEEKLY", rdate = "Europe/Berlin;20261203T100000"))
    }

    @Test
    fun `the download drops a guest's kept row that names no occurrence any more, after the series is written`() {
        val adapter = File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace("\r\n", "\n")
        fun body(signature: String) = adapter.substringAfter(signature).substringBefore("\n    }\n").replace(Regex("\\s+"), " ")
        val kept = body("private fun keptGuestExclusions(")
        assertTrue(kept, kept.contains("val stale = staleGuestExclusions(kept, vEvent, times)"))
        assertTrue(kept, kept.contains("val live = if (stale.isEmpty()) kept else kept.filter { it.id !in stale }"))
        // Its date leaves the column, and no placeholder is skipped for it.
        assertTrue(kept, kept.contains(
            "return KeptExclusions(live.map { guestExdateValue(it.instance, it.allDay, zone) }, live.mapTo(HashSet()) { it.instance }, " +
                "kept.filter { it.id in stale })"
        ))
        val stale = body("private fun staleGuestExclusions(")
        assertTrue(stale, stale.contains("val start = times?.dtStart ?: return emptySet()"))
        assertTrue(stale, stale.contains(
            "SeriesInstants.occurs(it.instance, start, times.eventTimezone, times.allDay, rrule, times.rdateColumn) == false"
        ))
        val drop = body("private fun dropStaleGuestExclusions(")
        assertTrue(drop, drop.contains(
            "\"\${CalendarContract.Events._ID} = ? AND \${GuestExclusions.MARK_COLUMN} = ? AND \${CalendarContract.Events.STATUS} = ?\", " +
                "arrayOf(id.toString(), GuestExclusions.MARK, CalendarContract.Events.STATUS_CANCELED.toString())"
        ))
        val write = body("private fun writeFetchedEventRows(")
        val written = write.indexOf("val results = applyToRow(provider, ops, effectiveExistingId)")
        // Once their dates are known to have left the column (review finding CAL-DL-3): a new row's never held them, an update
        // carried the column without them; a row that could not be read keeps them for the next download, and so does a row
        // deleted on the phone, whose column the write leaves (round 9).
        val dropped = write.indexOf(
            "if (kept.stale.isNotEmpty() && !deletedRow && (effectiveExistingId == null || rowExpansion != null)) { " +
                "dropStaleGuestExclusions(provider, account, event.id, kept.stale.map { it.id }) }"
        )
        assertTrue(write, written >= 0 && dropped > written)
        // The update carries the column without their values where Proton's copy writes none (a copy missing a part).
        val read = write.indexOf("val rowExpansion = effectiveExistingId?.let { expansionToCarry(provider, it, event.id, kept) }")
        val mapped = write.indexOf("rowExpansion = rowExpansion )")
        assertTrue(write, write.indexOf("val kept = keptGuestExclusions(") in 0 until read && mapped > read && written > mapped)
        val carry = body("private fun expansionToCarry(")
        assertTrue(carry, carry.contains("EventExpansion.read(ResyncFingerprint.queryOf(provider), listOf(rowId))[rowId]"))
        assertTrue(carry, carry.contains("if (kept.stale.isEmpty()) return row"))
        assertTrue(carry, carry.contains(
            "val column = GuestExclusions.columnWithout( exdate, kept.stale, " +
                "ICalUtils.normalizeTimezone(row[CalendarContract.Events.EVENT_TIMEZONE] ?: \"UTC\"), " +
                "(row[CalendarContract.Events.ALL_DAY]?.trim()?.toLongOrNull() ?: 0L) != 0L )"
        ))
        assertTrue(carry, carry.contains("return if (column == exdate) row else row + (CalendarContract.Events.EXDATE to column)"))
        val mapper = File("src/main/java/me/proton/sync/calendar/CalendarMapper.kt").readText().replace("\r\n", "\n")
        val update = mapper.substringAfter("if (existingEventId != null) {").substringBefore("} else {").replace(Regex("\\s+"), " ")
        assertTrue(update, update.indexOf("if (rowExpansion != null) carryExpansion(values, rowExpansion)") > update.indexOf("val emptied = emptyGone(values, goneOnProton)"))
        for (name in listOf("staleGuestExclusions(", "dropStaleGuestExclusions(")) assertFalse(name, adapter.contains("suspend fun $name"))
    }
}
