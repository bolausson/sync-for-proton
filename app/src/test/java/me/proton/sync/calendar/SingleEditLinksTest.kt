package me.proton.sync.calendar

import android.provider.CalendarContract.Events
import com.google.gson.Gson
import me.proton.sync.api.models.CalendarEventDetail
import me.proton.sync.calendar.SingleEditLinks.Occurrence
import me.proton.sync.calendar.SingleEditLinks.Row
import me.proton.sync.db.daos.SeriesMapping
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.sql.DriverManager

/**
 * A changed occurrence and its series (B-038, G11 and G13): one that came to the phone before its series stayed a row of its own
 * for good, next to the series' own occurrence of that date, because an event Proton does not change is never written again.
 */
class SingleEditLinksTest {

    private companion object {
        const val CAL = "calendar"
        const val LINE = "RECURRENCE-ID;TZID=Europe/Berlin:20261221T100000"
        const val AT = 1_797_843_600_000L        // 2026-12-21 10:00 in Berlin
        const val FIRST = AT - 14 * 86_400_000L  // two weeks before
    }

    private fun series(id: Long = 1, calendar: Long = 5, rrule: String? = "FREQ=WEEKLY", rdate: String? = null, deleted: Boolean = false, dirty: Boolean = false, allDay: Boolean = false) =
        Row(id, calendar, FIRST, "Europe/Berlin", allDay, rrule, rdate, null, null, dirty, deleted)

    private fun edit(id: Long = 2, calendar: Long = 5, originalId: Long? = null, originalSyncId: String? = null, dirty: Boolean = false, deleted: Boolean = false, rrule: String? = null) =
        Row(id, calendar, AT + 3_600_000L, "Europe/Berlin", false, rrule, null, originalId, originalSyncId, dirty, deleted)

    private fun mapped(id: String, row: Long, recurrence: String? = null, uid: String = "uid-1", calendar: String = CAL) = SeriesMapping(id, calendar, row, uid, recurrence)

    private val both = listOf(mapped("edit", 2, LINE), mapped("series", 1))

    private fun plan(mapped: List<SeriesMapping>, vararg rows: Row, gone: Set<String> = emptySet()) = SingleEditLinks.plan(mapped, rows.associateBy { it.id }, gone)

    @Test
    fun `an unlinked changed occurrence whose series is on the phone is linked to it, and then left alone`() {
        val link = plan(both, edit(), series()).single()
        assertEquals(SingleEditLinks.Link(2, 1, "series", Occurrence(AT, false)), link)
        assertEquals(
            mapOf(Events.ORIGINAL_ID to 1L, Events.ORIGINAL_SYNC_ID to "series", Events.ORIGINAL_INSTANCE_TIME to AT, Events.ORIGINAL_ALL_DAY to 0),
            link.columns()
        )
        assertEquals("linked, nothing is written again", emptyList<Any>(), plan(both, edit(originalId = 1, originalSyncId = "series"), series()))
    }

    @Test
    fun `on the rows themselves the series' own occurrence is hidden after one pass and a second writes nothing`() = EventRowsOnSqlite().use { db ->
        db.insert(1, Events.CALENDAR_ID to 5, Events._SYNC_ID to "series", Events.DTSTART to FIRST, Events.RRULE to "FREQ=WEEKLY")
        db.insert(2, Events.CALENDAR_ID to 5, Events._SYNC_ID to "edit", Events.DTSTART to AT + 3_600_000L)
        fun rows() = listOf(1L, 2L).associateWith { id ->
            Row(id, 5, db.value(id, Events.DTSTART)!!.toLong(), "Europe/Berlin", false, db.value(id, Events.RRULE), null,
                db.value(id, Events.ORIGINAL_ID)?.toLong(), db.value(id, Events.ORIGINAL_SYNC_ID), db.value(id, Events.DIRTY) == "1", false)
        }
        // The provider leaves out the occurrence a row replaces by the series' Proton id and the exact instant.
        fun replaced() = db.ids("${Events.ORIGINAL_SYNC_ID} = ? AND ${Events.ORIGINAL_INSTANCE_TIME} = ?" to arrayOf("series", AT.toString()))
        assertEquals("shown twice before", emptyList<Long>(), replaced())
        for (link in SingleEditLinks.plan(both, rows())) db.write(link.rowId, link.columns())
        assertEquals(listOf(2L), replaced())
        assertEquals("0", db.value(2, Events.DIRTY))
        assertEquals(emptyList<Any>(), SingleEditLinks.plan(both, rows()))
    }

    @Test
    fun `half a link, or one to a series that is not its own, is put right`() {
        // The provider fills ORIGINAL_ID in only where it finds the series as the row is written, or as the series is inserted.
        assertEquals(1L, plan(both, edit(originalSyncId = "series"), series()).single().seriesRow)
        // Up to 1.6.12 an edit was linked to the first other event of the calendar, and its mapping records no RECURRENCE-ID
        // (SyncDatabase.MIGRATION_6_7): the row still says which occurrence it replaces.
        assertEquals("series", plan(both, edit(originalId = 9, originalSyncId = "another"), series()).single().seriesId)
        val old = listOf(mapped("edit", 2), mapped("series", 1))
        val wrong = edit(originalId = 9, originalSyncId = "another").copy(replaces = Occurrence(AT, false))
        assertEquals(SingleEditLinks.Link(2, 1, "series", Occurrence(AT, false)), plan(old, wrong, series()).single())
        assertEquals("linked right", emptyList<Any>(), plan(old, wrong.copy(originalId = 1, originalSyncId = "series"), series()))
        assertEquals("never linked: nothing on the phone tells it", emptyList<Any>(), plan(old, edit(), series()))
        // Of two series of one UID the linked one stays.
        val two = both + mapped("twin", 3)
        assertEquals(emptyList<Any>(), plan(two, edit(originalId = 3, originalSyncId = "twin"), series(), series(3)))
        assertEquals("twin", plan(two, edit(originalSyncId = "twin"), series(), series(3)).single().seriesId)
    }

    @Test
    fun `left alone - no series here, an unsent change or deletion, an edit that repeats itself`() {
        fun none(why: String, mapped: List<SeriesMapping>, vararg rows: Row) = assertEquals(why, emptyList<Any>(), plan(mapped, *rows))
        none("no series mapped", listOf(both[0]), edit(), series())
        none("its row is gone", both, edit())
        none("the series is deleted here", both, edit(), series(deleted = true))
        none("the other event does not repeat", both, edit(), series(rrule = null))
        none("in another calendar row", both, edit(calendar = 6), series())
        none("another Proton calendar", listOf(both[0], mapped("series", 1, calendar = "other")), edit(), series())
        none("another UID", listOf(both[0], mapped("series", 1, uid = "uid-2")), edit(), series())
        none("an unsent change", both, edit(dirty = true), series())
        none("an unsent deletion", both, edit(deleted = true), series())
        // RANGE=THISANDFUTURE with its own rule: Android's provider takes the link off every row that repeats, so writing it
        // again at every sync would do nothing for ever.
        none("an edit with a rule", listOf(mapped("edit", 2, "RECURRENCE-ID;RANGE=THISANDFUTURE;TZID=Europe/Berlin:20261221T100000"), both[1]), edit(rrule = "FREQ=DAILY"), series())
        // The series with an unsent change of its own is still the series.
        assertEquals(1, plan(both, edit(), series(dirty = true)).size)
    }

    @Test
    fun `an edit of a series only this phone has is not given to the old half that shares its UID`() {
        // A calendar app copied the UID to the new half of a split series, and Proton refused that half: row 3, without a mapping.
        val newHalf = series(id = 3)
        assertEquals(emptyList<Any>(), plan(both, edit(originalId = 3), series(), newHalf))
        assertEquals("one that names no series of its own is linked as ever", 1L, plan(both, edit(), series(), newHalf).single().seriesRow)
        assertEquals("nor does a row that is gone keep it", 1L, plan(both, edit(originalId = 3), series()).single().seriesRow)
        assertEquals("half a link to the mapped series is made whole", 1L, plan(both, edit(originalId = 1), series(), newHalf).single().seriesRow)
    }

    @Test
    fun `an edit with a range but no rule of its own, and one of a series of extra dates, are linked`() {
        assertEquals(AT, plan(listOf(mapped("edit", 2, "RECURRENCE-ID;RANGE=THISANDFUTURE;TZID=Europe/Berlin:20261221T100000"), both[1]), edit(), series()).single().occurrence.millis)
        assertEquals("series", plan(both, edit(), series(rrule = null, rdate = "20261221T090000Z")).single().seriesId)
    }

    @Test
    fun `the occurrence as each version recorded it`() {
        assertEquals(Occurrence(AT, false), SingleEditLinks.occurrenceOf("RECURRENCE-ID:20261221T090000Z", series()))
        assertEquals("a line an upload recorded", Occurrence(AT, false), SingleEditLinks.occurrenceOf("$LINE\r\n", series()))
        val day = Occurrence(1_797_811_200_000L, true)
        assertEquals(day, SingleEditLinks.occurrenceOf("RECURRENCE-ID;VALUE=DATE:20261221", series(allDay = true)))
        // Before 1.11.5 the bare value alone: a date and a UTC time say it, a local time is the series' own zone's, where the
        // series has an occurrence then.
        assertEquals(day, SingleEditLinks.occurrenceOf("20261221", series(allDay = true)))
        assertEquals(Occurrence(AT, false), SingleEditLinks.occurrenceOf("20261221T090000Z", series()))
        assertEquals(Occurrence(AT, false), SingleEditLinks.occurrenceOf("20261221T100000", series()))
        assertNull("no occurrence then", SingleEditLinks.occurrenceOf("20261222T100000", series()))
        assertNull(SingleEditLinks.occurrenceOf("20261221T100000", series().copy(timezone = null)))
        for (nothing in listOf("RECURRENCE-ID;TZID=Made/Up_Zone:20261221T100000", "", null)) assertNull(nothing, SingleEditLinks.occurrenceOf(nothing, series()))
    }

    // ---- Two copies of a series: a calendar deleted and imported again, a feed read in anew ----

    @Test
    fun `an edit belongs to the series Proton lists, not to an old copy that waits for the answer or was kept`() {
        val copies = listOf(mapped("old", 1), mapped("new", 3), mapped("edit", 2, LINE))
        val gone = setOf("old")
        assertEquals("new", plan(copies, edit(), series(), series(3), gone = gone).single().seriesId)
        // Written to the old copy already: moved, once.
        assertEquals(3L, plan(copies, edit(originalId = 1, originalSyncId = "old"), series(), series(3), gone = gone).single().seriesRow)
        assertEquals(emptyList<Any>(), plan(copies, edit(originalId = 3, originalSyncId = "new"), series(), series(3), gone = gone))
        // The old copy's own edit, gone from Proton as well, stays with it; with no other copy here an edit takes the one there is.
        val oldEdit = copies + mapped("old edit", 4, LINE)
        assertEquals(
            emptyList<Any>(),
            plan(oldEdit, edit(originalId = 3, originalSyncId = "new"), edit(4, originalId = 1, originalSyncId = "old"), series(), series(3), gone = gone + "old edit")
        )
        assertEquals("old", plan(copies - copies[1], edit(), series(), gone = gone).single().seriesId)
    }

    @Test
    fun `an edit of a series the user has just deleted keeps its link until the deletion went up, or it stayed on Proton`() {
        val copies = listOf(mapped("old", 1), mapped("new", 3), mapped("edit", 2, LINE))
        val linked = edit(originalId = 3, originalSyncId = "new")
        for (gone in listOf(emptySet(), setOf("old"))) {
            // markEditsDeleted finds the edits that go with the series by their link to it.
            assertEquals("deleted, not sent", emptyList<Any>(), plan(copies, linked, series(), series(3, deleted = true), gone = gone))
            assertEquals("its row gone, its mapping waiting for the deletion pass", emptyList<Any>(), plan(copies, linked, series(), gone = gone))
            assertEquals("a series without a UID on record, by its row", emptyList<Any>(), plan(copies - copies[1], linked, series(), series(3, deleted = true), gone = gone))
            // The deletion went up, row and mapping are gone: an edit still here belongs to the copy there is.
            assertEquals("old", plan(copies - copies[1], linked, series(), gone = gone).single().seriesId)
        }
        val source = File("src/main/java/me/proton/sync/calendar/SingleEditLinks.kt").readText()
        assertTrue(source.contains("plan(mapped, readLinked(ResyncFingerprint.queryOf(provider), mapped), gone)"))
    }

    @Test
    fun `the series an edit is written to - listed before not listed, then of this fetch, then the newest`() {
        val old = mapped("old", 1)
        val new = mapped("new", 3)
        val none = emptySet<String>()
        fun first(vararg series: SeriesMapping, gone: Set<String> = none, listed: Set<String>? = null, fetched: Set<String> = none) =
            SingleEditLinks.inOrder(series.toList(), gone, listed, fetched).first().protonEventId
        for (series in listOf(arrayOf(old, new), arrayOf(new, old))) {
            assertEquals("asked about or kept", "new", first(*series, gone = setOf("old")))
            assertEquals("not known to be gone yet, in the run that finds out", "old", first(*series, listed = setOf("old")))
            assertEquals("a listing that failed: the one it read", "old", first(*series, fetched = setOf("old")))
            assertEquals("nothing known: the newest", "new", first(*series))
            assertEquals("gone counts before fetched", "old", first(*series, gone = setOf("new"), fetched = setOf("new")))
        }
        assertEquals("old", first(old, gone = setOf("old")))
    }

    // ---- The download's order ----

    private fun event(id: String, vararg parts: Pair<Int, String>, content: Boolean = true): CalendarEventDetail = Gson().fromJson(
        Gson().toJson(
            mapOf("ID" to id, "UID" to "uid-1") + if (content) mapOf(
                "SharedEvents" to parts.map { mapOf("Type" to it.first, "Data" to it.second) }, "CalendarEvents" to emptyList<Any>()
            ) else emptyMap()
        ), CalendarEventDetail::class.java
    )

    @Test
    fun `a fetch writes the series before their changed occurrences, whatever part says which is which`() {
        val signed = event("signed", 2 to "BEGIN:VEVENT\r\nUID:uid-1\r\n$LINE\r\nEND:VEVENT")
        val subscribed = event("subscribed", 0 to "BEGIN:VEVENT\nRECURRENCE-ID;VALUE=DATE:20261221\nEND:VEVENT")
        val readable = event("readable", 3 to "BEGIN:VCALENDAR\r\nRECURRENCE-ID:20261221T090000Z\r\n")
        val encrypted = event("encrypted", 3 to "wV4DRECURRENCE-ID")
        val weekly = event("weekly", 2 to "BEGIN:VEVENT\r\nRRULE:FREQ=WEEKLY\r\nEND:VEVENT")
        val empty = event("empty", content = false)
        assertEquals(
            listOf("encrypted", "weekly", "empty", "signed", "subscribed", "readable"),
            SingleEditLinks.seriesFirst(listOf(signed, subscribed, readable, encrypted, weekly, empty)).map { it.id }
        )
    }

    // ---- The records it reads, and where the sync runs it ----

    @Test
    fun `the records read are every event of a UID a calendar has twice, and one calendar's possible series`() {
        val dao = File("src/main/java/me/proton/sync/db/daos/SyncDaos.kt").readText()
        fun sql(function: String) = Regex("\"([^\"]*)\"").findAll(dao.substringBefore("suspend fun $function(").substringAfterLast("@Query("))
            .joinToString("") { it.groupValues[1] }.replace(":accountName", "'a'").replace(":calendarId", "'c'")
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            fun ids(function: String) = db.createStatement().use { st ->
                st.executeQuery(sql(function)).use { r -> buildList { while (r.next()) add(r.getString("proton_event_id") + if (r.getInt("has_rule") == 1) "*" else "") } }
            }
            db.createStatement().use { st ->
                st.execute("CREATE TABLE calendar_event_sync (account_name TEXT, proton_event_id TEXT, proton_calendar_id TEXT, android_event_id INTEGER, cached_uid TEXT, cached_recurrence_id TEXT, cached_rrule TEXT)")
                st.execute(
                    "INSERT INTO calendar_event_sync VALUES ('a','series','c',1,'u',NULL,'R'),('a','edit','c',2,'u','$LINE',NULL),('a','old edit','c',7,'u',NULL,NULL)," +
                        "('a','single','c',3,'v',NULL,NULL),('a','not here','c',NULL,'u',NULL,'R'),('a','no uid','c',4,'','$LINE',NULL),('a','none','c',5,'',NULL,NULL)," +
                        "('a','no record',  'c',8,NULL,NULL,'R'),('a','elsewhere','d',9,'v',NULL,'R'),('b','series','c',6,'u',NULL,'R')"
                )
            }
            assertEquals(listOf("series*", "edit", "old edit"), ids("seriesMappings"))
            assertEquals(listOf("series*", "old edit", "single"), ids("seriesOfCalendar"))
        }
    }

    private val adapter by lazy { File("src/main/java/me/proton/sync/calendar/CalendarSyncAdapter.kt").readText().replace("\r\n", "\n") }

    @Test
    fun `every sync checks it after the downloads and before the upload, changed on Proton or not, and the older rules are gone`() {
        val sync = adapter.substringAfter("private suspend fun performCalendarSync(").substringBefore("\n    }\n")
        val order = listOf("}.awaitAll()", "RangeTrimRunner.trim(", "        linkSingleEdits(account, provider)\n", "reconcileDeletedEvents(account", "uploadDirtyEvents(account").map { sync.indexOf(it) }
        assertEquals(sync, order.sorted(), order)
        assertTrue(adapter.contains("for (event in SingleEditLinks.seriesFirst(filteredEvents)) {"))
        for (old in listOf("buildMasterIdByUid", "masterIdByUid", "override_link_heal", "storedMasterOf")) assertFalse(old, adapter.contains(old))
        // An edit is written to a series Proton lists, by one read of the calendar's mappings a run, and the check knows which are gone.
        val series = adapter.substringAfter("private suspend fun seriesOnPhone(").substringBefore("\n    }\n")
        assertTrue(series, series.contains("ctx.seriesByUid ?: SingleEditLinks.inOrder("))
        assertTrue(series, series.contains("calendarEventSyncDao.seriesOfCalendar(account.name, calInfo.id), eventsGoneFromProton(account), ctx.knownIds, fetched."))
        assertEquals(series, 1, series.split("calendarEventSyncDao.").size - 1)
        assertTrue(adapter.contains("SingleEditLinks.run(provider, account, mapped, eventsGoneFromProton(account))"))
        // Links are written with the columns the provider expands the row from, as the sync adapter: no upload, no download.
        val rule = File("src/main/java/me/proton/sync/calendar/SingleEditLinks.kt").readText()
        assertTrue(rule.contains("EventExpansion.update(provider, account, link.rowId) { link.columns() } > 0"))
        assertFalse(rule.contains("apiClient") || rule.contains("requestSync"))
    }
}
