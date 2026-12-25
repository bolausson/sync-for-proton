package me.proton.sync.calendar

import android.accounts.Account
import android.content.ContentProviderClient
import android.database.Cursor
import android.provider.CalendarContract.Events
import me.proton.sync.api.models.CalendarEventDetail
import me.proton.sync.api.models.EventPart
import me.proton.sync.db.daos.SeriesMapping

/**
 * The one rule for changed occurrences (single edits, events with a RECURRENCE-ID) since 2.3.2 (B-038, G11 and G13): every one
 * on the phone whose series is on the phone is linked to it, so the provider leaves the series' own occurrence out. Checked at
 * every calendar sync over what the phone holds ([plan], [run]), whether Proton changed anything or not, without a request.
 *
 * Proton names no series; the two share the UID. The download writes the series of a fetch first ([seriesFirst]) and so links an
 * edit as it writes it, as long as its series is on the phone by then. Where it was not, the edit is a row of its own, and right
 * so: nothing else shows that date. But once the series came (a wider Custom range, a series that failed to decrypt at first, one
 * written by an old version that did not know it for a series) nothing looked at the edit again, because an event Proton did not
 * change is not written again, and the date showed twice for good. Until 2.3.2 three separate rules covered parts of that: a
 * scan of each fetch for its series, a search of the mappings at the write alone, and a one-time download of every
 * subscribed calendar (1.6.21) that wrote nothing an unchanged event would have needed.
 *
 * Only the link is written ([Link.columns] with the columns the provider expands the row from, EventExpansion.update), as the sync
 * adapter, so nothing is uploaded, no mapping changes and nothing is downloaded for it. Left alone: a row with an unsent change or
 * deletion (its upload goes first; the next sync links it), and an edit that repeats itself (RANGE=THISANDFUTURE with a rule of
 * its own, from an imported file or a feed): Android's provider takes the link off every row that repeats
 * (CalendarProvider2.scrubEventData), so it cannot be linked, and an update of it sends the recorded RECURRENCE-ID
 * (ICalUtils.cachedRecurrenceIdLine).
 */
internal object SingleEditLinks {

    /** An event row, as far as the rule reads it. */
    data class Row(
        val id: Long,
        val calendarId: Long,
        val dtStart: Long?,
        val timezone: String?,
        val allDay: Boolean,
        val rrule: String?,
        val rdate: String?,
        val originalId: Long?,
        val originalSyncId: String?,
        val dirty: Boolean,
        val deleted: Boolean,
        /** The occurrence the row says it replaces, null for none. */
        val replaces: Occurrence? = null,
    ) {
        val repeats: Boolean get() = !rrule.isNullOrBlank() || !rdate.isNullOrBlank()
    }

    /** The occurrence a RECURRENCE-ID names: its instant as the provider expands it, a date's as its UTC midnight. */
    data class Occurrence(val millis: Long, val allDay: Boolean)

    /** Single edit row [rowId] linked to the series in row [seriesRow], Proton's event [seriesId], in place of [occurrence]. */
    data class Link(val rowId: Long, val seriesRow: Long, val seriesId: String, val occurrence: Occurrence) {
        fun columns(): Map<String, Any?> = mapOf(
            Events.ORIGINAL_ID to seriesRow, Events.ORIGINAL_SYNC_ID to seriesId,
            Events.ORIGINAL_INSTANCE_TIME to occurrence.millis, Events.ORIGINAL_ALL_DAY to (if (occurrence.allDay) 1 else 0),
        )
    }

    /** [events] with the changed occurrences after everything else, each group in its order: a series is on the phone before them. */
    fun seriesFirst(events: List<CalendarEventDetail>): List<CalendarEventDetail> = events.partition { !isSingleEdit(it) }.let { (series, edits) -> series + edits }

    /**
     * [series], several events of one UID, the one its changed occurrences belong to first: one Proton lists before one it no longer
     * does, then one of this run's fetch, then the row written last. A calendar deleted and imported again, or a feed read in anew,
     * has every UID twice while the old copies wait for the user's answer, and for good once they are kept. [gone]: the events
     * known to be gone from Proton; [listed]: all it lists, null when this run does not know; [fetched]: those it read. Pure.
     */
    fun inOrder(series: List<SeriesMapping>, gone: Set<String>, listed: Set<String>?, fetched: Set<String>): List<SeriesMapping> =
        series.sortedWith(
            compareBy<SeriesMapping> { it.protonEventId in gone || listed != null && it.protonEventId !in listed }
                .thenBy { it.protonEventId !in fetched }.thenByDescending { it.androidEventId }
        )

    /**
     * Whether Proton's [event] is a changed occurrence, by its readable parts: a subscribed calendar's iCal is in a part of type 0,
     * the account's own in one of type 2, and some come readable in another. One listed without its content is none (Gson does not
     * check the model). Should an encrypted part alone say it, [plan] links the row.
     */
    @Suppress("USELESS_CAST")
    fun isSingleEdit(event: CalendarEventDetail): Boolean {
        val parts = listOf<List<EventPart>?>(event.sharedEvents, event.calendarEvents, event.personalEvents)
        return parts.any { part ->
            part.orEmpty().any { p ->
                val text = (p.data as String?).orEmpty()
                (p.type == 0 || p.type == 2 || text.trimStart().startsWith("BEGIN:")) && text.lineSequence().any { it.startsWith("RECURRENCE-ID") }
            }
        }
    }

    /**
     * The links missing among [mapped], the account's mapped events of every UID a calendar has more than once, given their [rows].
     * Same UID, same Proton calendar and same calendar row; the series live and repeating. Of several, an edit Proton lists belongs
     * to one Proton lists, and one that is [gone] from Proton to one gone as well, while there is one; linked to such a one it
     * stays, linked to another it is moved ([inOrder]). An edit is told by its recorded RECURRENCE-ID, or, recorded up to 1.6.12
     * without one, by the occurrence its row replaces, as when that version linked it to an event of another series. Not told, and
     * left alone: an edit of those versions with neither, which its next change on Proton puts right, and one whose occurrence
     * cannot be read ([occurrenceOf]). And one whose series was deleted here waits until that deletion went up
     * ([linkedToDeleted]), and one of a series only this phone has stays with it ([ofSeriesOnlyHere]). Pure.
     */
    fun plan(mapped: List<SeriesMapping>, rows: Map<Long, Row>, gone: Set<String> = emptySet()): List<Link> {
        val out = ArrayList<Link>()
        val mappedRows = mapped.mapTo(HashSet()) { it.androidEventId }
        for (group in mapped.groupBy { it.protonCalendarId to it.uid }.values) {
            val (edits, others) = group.partition { !it.recurrenceId.isNullOrBlank() || rows[it.androidEventId]?.let { r -> r.replaces != null && !r.repeats } == true }
            if (edits.isEmpty()) continue
            val series = inOrder(others.filter { rows[it.androidEventId]?.let { r -> r.repeats && !r.deleted } == true }, gone, listed = null, fetched = emptySet())
            for (edit in edits) {
                val row = rows[edit.androidEventId] ?: continue
                if (row.dirty || row.deleted || row.repeats || linkedToDeleted(row, group, rows) || ofSeriesOnlyHere(row, rows, mappedRows)) continue
                val here = series.filter { rows.getValue(it.androidEventId).calendarId == row.calendarId }
                val alike = here.filter { (it.protonEventId in gone) == (edit.protonEventId in gone) }.ifEmpty { here }
                if (alike.any { row.originalSyncId == it.protonEventId && row.originalId == it.androidEventId }) continue
                val to = alike.firstOrNull { it.protonEventId == row.originalSyncId } ?: alike.firstOrNull() ?: continue
                val occurrence = if (edit.recurrenceId.isNullOrBlank()) row.replaces else occurrenceOf(edit.recurrenceId, rows.getValue(to.androidEventId))
                out.add(Link(row.id, to.androidEventId, to.protonEventId, occurrence ?: continue))
            }
        }
        return out
    }

    /**
     * Whether the series edit [row] is linked to was deleted on this phone and Proton does not know yet: its row is still there,
     * marked as deleted, or gone while its mapping is still among [group]. The upload finds the edits that go with it by that link
     * (CalendarSyncAdapter.markEditsDeleted); moved to another copy, one stayed on Proton, and its guests were told nothing.
     */
    private fun linkedToDeleted(row: Row, group: List<SeriesMapping>, rows: Map<Long, Row>): Boolean {
        if (row.originalId?.let { rows[it]?.deleted } == true) return true
        val series = group.firstOrNull { it.protonEventId == row.originalSyncId } ?: return false
        return rows[series.androidEventId]?.deleted != false
    }

    /**
     * Whether edit [row] belongs to a series only this phone has: the new half of a split one that Proton refused, whose UID a
     * calendar app copied from the old half. The old half has the UID and a mapping, but not the occurrence.
     */
    private fun ofSeriesOnlyHere(row: Row, rows: Map<Long, Row>, mappedRows: Set<Long>): Boolean =
        row.originalSyncId.isNullOrBlank() && row.originalId?.let { rows[it] }?.let { it.repeats && !it.deleted && it.id !in mappedRows } == true

    /**
     * The occurrence of [series] the recorded RECURRENCE-ID [recorded] names. The whole line, as every version since 1.11.5
     * records it, by itself; the bare local time an older one recorded of a timed edit in the series' own zone, and only where
     * the series has an occurrence then (SeriesInstants). Null when it cannot be told.
     */
    fun occurrenceOf(recorded: String?, series: Row): Occurrence? {
        ICalUtils.cachedRecurrenceIdLine(recorded).takeIf { it.isNotEmpty() }?.let { return ICalUtils.occurrenceMillis(it.trim()) }
        val zone = series.timezone?.takeIf { it.isNotBlank() && !series.allDay } ?: return null
        val named = ICalUtils.occurrenceMillis("RECURRENCE-ID;TZID=$zone:${recorded?.trim()}") ?: return null
        val occurs = SeriesInstants.occurs(named.millis, series.dtStart ?: return null, zone, false, series.rrule, series.rdate)
        return named.takeIf { occurs == true }
    }

    /** Links what [plan] finds among [mapped]. Returns how many rows were linked, and how many were found. Throws when the rows cannot be read. */
    fun run(provider: ContentProviderClient, account: Account, mapped: List<SeriesMapping>, gone: Set<String>): Pair<Int, Int> {
        val links = plan(mapped, readLinked(ResyncFingerprint.queryOf(provider), mapped), gone)
        return links.count { link -> EventExpansion.update(provider, account, link.rowId) { link.columns() } > 0 } to links.size
    }

    private val COLUMNS = arrayOf(
        Events._ID, Events.CALENDAR_ID, Events.DTSTART, Events.EVENT_TIMEZONE, Events.ALL_DAY, Events.RRULE, Events.RDATE,
        Events.ORIGINAL_ID, Events.ORIGINAL_SYNC_ID, Events.DIRTY, Events.DELETED,
        Events.ORIGINAL_INSTANCE_TIME, Events.ORIGINAL_ALL_DAY,
    )

    /** The rows of [mapped], and those of the series they are linked to, which may have no mapping of their own there. */
    fun readLinked(q: ResyncFingerprint.Query, mapped: List<SeriesMapping>): Map<Long, Row> {
        val rows = read(q, mapped.map { it.androidEventId })
        return rows + read(q, rows.values.mapNotNull { it.originalId }.filter { it !in rows })
    }

    private fun read(q: ResyncFingerprint.Query, ids: List<Long>): Map<Long, Row> {
        val out = HashMap<Long, Row>()
        for (chunk in ids.distinct().chunked(400)) {
            q.run(
                Events.CONTENT_URI, COLUMNS, "${Events._ID} IN (${chunk.joinToString(",") { "?" }})", chunk.map { it.toString() }.toTypedArray()
            )?.use { c ->
                fun text(i: Int) = if (c.getType(i) == Cursor.FIELD_TYPE_STRING) c.getString(i) else null
                fun number(i: Int) = if (c.isNull(i)) null else c.getLong(i)
                while (c.moveToNext()) out[c.getLong(0)] = Row(
                    id = c.getLong(0), calendarId = c.getLong(1), dtStart = number(2), timezone = text(3), allDay = number(4) == 1L,
                    rrule = text(5), rdate = text(6), originalId = number(7), originalSyncId = text(8),
                    dirty = (number(9) ?: 0L) != 0L, deleted = (number(10) ?: 0L) != 0L,
                    replaces = number(11)?.let { Occurrence(it, allDay = number(12) == 1L) }
                )
            } ?: throw IllegalStateException("no cursor for the event rows")
        }
        return out
    }
}
