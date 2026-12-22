package me.proton.sync.calendar

import android.accounts.Account
import android.content.ContentProviderClient
import android.content.ContentValues
import android.database.Cursor
import android.provider.CalendarContract.Events
import me.proton.sync.SyncUtils

/**
 * What the calendar provider expands an event row's occurrences from (its Instances rows, the table every calendar app
 * reads to show an event), and the whole set an update of any of those columns carries (2.2.10, found with REG-T03d on a
 * Samsung Galaxy Note 10+, Android 12, with that build's CalendarProvider).
 *
 * The provider expands a row again at an update only when the update carries DTSTART, and then from the update's own
 * values, not from the row: CalendarProvider2.handleUpdateEvents hands the values it writes to
 * CalendarInstancesHelper.updateInstancesLocked, which returns at once without a DTSTART ("Missing DTSTART. No need to
 * update instance."), expands the row as a one-off event (from that DTSTART to that DTEND, no length without one; timed
 * unless that ALL_DAY says otherwise) unless the update carries RRULE, RDATE, ORIGINAL_ID or ORIGINAL_SYNC_ID, and with one
 * of those expands the series and its changed occurrences again from the rows as stored. On the phone:
 *  - SeriesLengths' conversion, which wrote DTEND and DURATION alone, fixed the rows (series with DURATION and no DTEND,
 *    one-off events with DTEND and no DURATION; Proton web showed every length right) and left their instances as they
 *    were: a two-day all-day series still showed one-day occurrences, a series saved ending an hour before its start
 *    occurrences ending an hour before they start, and two one-off events, which the provider had expanded at their
 *    insert with no DTEND, occurrences of no length;
 *  - an update of a weekly series with DTSTART alone (its own value) collapsed its six occurrences into ONE of no length;
 *  - an update of it with the whole set as stored (DTSTART, DURATION P2D, RRULE, ALL_DAY, EVENT_TIMEZONE) gave all six
 *    again, each two days long.
 *
 * So every update of this app that changes a column of the set carries the whole set ([written]): [SERIES_COLUMNS] for
 * every row and [LINK_COLUMNS] too for a single edit, each column it does not change as read, NULL as NULL; and one that
 * reads the row for its own change writes only while the row still holds each of them as read, and is still as deleted or
 * live as read ([checkedColumns], [recheck], [update]; SeriesLengths' conversion), so a calendar app's edit made meanwhile
 * is never overwritten with a value from before it. The download's update, which writes Proton's copy over a live row
 * whatever the phone holds, carries the columns the copy leaves out as the row holds them, read just before it
 * (CalendarMapper.carryExpansion). A deleted row (a calendar app's deletion waiting to go up) carries nothing more: it has
 * no instances and must get none, and an update with DTSTART and no rule or link has the provider insert one, whatever
 * DELETED says (only the expansion of a series skips a deleted row). So the download writes none of the set into a row the
 * same read finds deleted, Proton's own values included (CalendarMapper.withoutExpansion, round 9): the rest of Proton's
 * copy goes in, for the cancellation its deletion mails. An insert carries every value the row has. An update
 * of columns outside the set (a title, a colour, DIRTY, the sync ids, the stamps, the guest mark) rebuilds nothing and
 * needs nothing, and one that sets STATUS to cancelled has the provider take that row's own instances out itself
 * (handleUpdateEvents). Every write path of the app that sets a column of the set is pinned in EventExpansionTest.
 *
 * Pure but for [read], [put], [contentValues] and [update]; the pure parts are tested on the JVM.
 */
internal object EventExpansion {

    /** Rows per read, as the app's other bulk passes chunk their ids. */
    private const val CHUNK = 400

    /** What every row is expanded from: a series' rule and length, a one-off event's start and end. */
    val SERIES_COLUMNS: List<String> = listOf(
        Events.DTSTART, Events.DTEND, Events.DURATION, Events.RRULE, Events.RDATE, Events.EXRULE, Events.EXDATE,
        Events.ALL_DAY, Events.EVENT_TIMEZONE, Events.EVENT_END_TIMEZONE,
    )

    /** A single edit's link to its series: the occurrence it replaces, which the series' expansion leaves out for it. */
    val LINK_COLUMNS: List<String> = listOf(
        Events.ORIGINAL_ID, Events.ORIGINAL_SYNC_ID, Events.ORIGINAL_INSTANCE_TIME, Events.ORIGINAL_ALL_DAY,
    )

    /** The whole set, in this order: what [read] selects. */
    val COLUMNS: List<String> = SERIES_COLUMNS + LINK_COLUMNS

    /** The columns of the set the provider holds as integers; the others hold text. */
    private val INTEGER_COLUMNS: Set<String> = setOf(
        Events.DTSTART, Events.DTEND, Events.ALL_DAY, Events.ORIGINAL_ID, Events.ORIGINAL_INSTANCE_TIME, Events.ORIGINAL_ALL_DAY,
    )

    /** The links that make a row a single edit (ORIGINAL_ALL_DAY alone does not: some apps write 0 on any row). */
    private val SINGLE_EDIT_LINKS: List<String> = listOf(Events.ORIGINAL_ID, Events.ORIGINAL_SYNC_ID, Events.ORIGINAL_INSTANCE_TIME)

    /** Whether a write of [columns] changes anything the provider expands the row from: one column of the set. Pure. */
    fun touches(columns: Collection<String>): Boolean = columns.any { it in COLUMNS }

    /**
     * Whether the row read as [row] (the set's values by column, as a cursor's getString gives them, null for NULL), with
     * [changes] written over it, is a single edit: a link to its series (ORIGINAL_ID, ORIGINAL_SYNC_ID or
     * ORIGINAL_INSTANCE_TIME) not empty. Pure.
     */
    fun isSingleEdit(row: Map<String, String?>, changes: Map<String, Any?> = emptyMap()): Boolean =
        SINGLE_EDIT_LINKS.any { c -> !(if (c in changes) changes[c]?.toString() else row[c]).isNullOrEmpty() }

    /** The columns of the set a write of such a row carries: [SERIES_COLUMNS], and [LINK_COLUMNS] for a single edit. Pure. */
    fun columnsFor(row: Map<String, String?>, changes: Map<String, Any?> = emptyMap()): List<String> =
        if (isSingleEdit(row, changes)) COLUMNS else SERIES_COLUMNS

    /** Whether the row as read ([row], with DELETED as [read] gives it) is a deleted one: DELETED not 0. Pure. */
    fun isDeleted(row: Map<String, String?>): Boolean = (row[Events.DELETED]?.trim()?.toLongOrNull() ?: 0L) != 0L

    /**
     * The columns a write that carries the set into the row read as [row] re-checks ([recheck]): those of the set it carries
     * ([columnsFor]), and DELETED when the read has it, so a row a calendar app deleted meanwhile does not take the set
     * (whose DTSTART would give it an instance again, [written]). Pure.
     */
    fun checkedColumns(row: Map<String, String?>, changes: Map<String, Any?> = emptyMap()): List<String> =
        columnsFor(row, changes) + listOfNotNull(Events.DELETED.takeIf { it in row })

    /**
     * A value of the set as read ([text], getString's, null for NULL) as it is written back: an integer column as the number
     * it reads as (its text when it reads as none, which keeps what is stored), any other as its text, NULL as NULL; ALL_DAY,
     * which the provider never holds as NULL (its default is 0), as 0. Pure.
     */
    fun typed(column: String, text: String?): Any? = when {
        text == null -> if (column == Events.ALL_DAY) 0L else null
        column in INTEGER_COLUMNS -> text.trim().toLongOrNull() ?: text
        else -> text
    }

    /**
     * What an update of [changes] (column to the value written, null for NULL) writes into the row read as [row]: [changes]
     * themselves, and when they touch the set ([touches]) of a row that is not deleted ([isDeleted]), every column of it the
     * row's kind carries ([columnsFor]) that [changes] leave, as read ([typed]). Null when one of those was read as a BLOB
     * (ResyncFingerprint.BLOB_VALUE): it cannot be written back as it is, so the row is not written. Pure.
     */
    fun written(row: Map<String, String?>, changes: Map<String, Any?>): Map<String, Any?>? {
        if (!touches(changes.keys) || isDeleted(row)) return changes
        val out = LinkedHashMap<String, Any?>()
        for (column in columnsFor(row, changes)) {
            if (column in changes) continue
            val text = row[column]
            if (text == ResyncFingerprint.BLOB_VALUE) return null
            out[column] = typed(column, text)
        }
        out.putAll(changes)
        return out
    }

    /**
     * The re-check of an update that carries the set into the row read as [row]: each of [columns] as read, `<column> IS
     * NULL` or `<column> = ?`, joined with AND, and the arguments in order (ALL_DAY read as NULL is checked as 0, as
     * [typed] writes it). An update with it in its selection writes nothing once a calendar app changed one of them since
     * the read. The provider runs an update's selection on its Events table, which has every column of the set, and binds
     * the text as read: an integer column compares it as a number. Pure.
     */
    fun recheck(row: Map<String, String?>, columns: Collection<String>): Pair<String, List<String>> {
        val parts = ArrayList<String>(columns.size)
        val args = ArrayList<String>(columns.size)
        for (column in columns) {
            val value = row[column] ?: if (column == Events.ALL_DAY) "0" else null
            if (value == null) {
                parts.add("$column IS NULL")
            } else {
                parts.add("$column = ?")
                args.add(value)
            }
        }
        return parts.joinToString(" AND ") to args
    }

    /**
     * The set of a row from two reads: [shared] (EventConflictGuard.SHARED_COLUMNS values as read: DTSTART to
     * EVENT_TIMEZONE but EXRULE and EVENT_END_TIMEZONE) and [read] (the set as [read] gives it, with DELETED) for the rest. A
     * change between the two reads makes the row differ from one of them, which the write's [recheck] then finds. Pure.
     */
    fun rowOf(shared: List<String?>, read: Map<String, String?>): Map<String, String?> {
        val row = LinkedHashMap<String, String?>()
        for (column in COLUMNS) {
            val i = EventConflictGuard.SHARED_COLUMNS.indexOf(column)
            row[column] = if (i >= 0) shared.getOrNull(i) else read[column]
        }
        if (Events.DELETED in read) row[Events.DELETED] = read[Events.DELETED]
        return row
    }

    /**
     * The row's start and end moved by [shiftMillis], as the debug fixtures move a row (window_fixture, retime_fixture): its
     * DTSTART, and its DTEND when it has one. Null when the start does not read as a number. Pure.
     */
    fun shifted(row: Map<String, String?>, shiftMillis: Long): Map<String, Any?>? {
        val start = row[Events.DTSTART]?.trim()?.toLongOrNull() ?: return null
        val end = row[Events.DTEND]?.trim()?.toLongOrNull()
        return if (end == null) mapOf(Events.DTSTART to start + shiftMillis)
        else mapOf(Events.DTSTART to start + shiftMillis, Events.DTEND to end + shiftMillis)
    }

    /** What [read] selects of each row: the set, then DELETED ([isDeleted], [checkedColumns]). */
    private val READ_COLUMNS: List<String> = COLUMNS + Events.DELETED

    /**
     * The set of rows [ids], by row, with DELETED: each column as a cursor's getString gives it, null for NULL, and
     * ResyncFingerprint.BLOB_VALUE for a BLOB. A row that is gone is missing. Throws when the provider gives no cursor or
     * fails.
     */
    fun read(q: ResyncFingerprint.Query, ids: Collection<Long>): Map<Long, Map<String, String?>> {
        val out = HashMap<Long, Map<String, String?>>()
        val projection = (listOf(Events._ID) + READ_COLUMNS).toTypedArray()
        for (chunk in ids.distinct().chunked(CHUNK)) {
            val cursor = q.run(
                Events.CONTENT_URI, projection,
                "${Events._ID} IN (${chunk.joinToString(",") { "?" }})", chunk.map { it.toString() }.toTypedArray()
            ) ?: throw IllegalStateException("no cursor for the event rows")
            cursor.use { c ->
                val id = c.getColumnIndexOrThrow(Events._ID)
                val at = READ_COLUMNS.map { c.getColumnIndexOrThrow(it) }
                while (c.moveToNext()) {
                    val row = LinkedHashMap<String, String?>()
                    for (i in READ_COLUMNS.indices) {
                        row[READ_COLUMNS[i]] = when (c.getType(at[i])) {
                            Cursor.FIELD_TYPE_NULL -> null
                            Cursor.FIELD_TYPE_BLOB -> ResyncFingerprint.BLOB_VALUE
                            else -> c.getString(at[i])
                        }
                    }
                    out[c.getLong(id)] = row
                }
            }
        }
        return out
    }

    /** [value] put into [values] under [column] by its type, null as NULL. */
    fun put(values: ContentValues, column: String, value: Any?) {
        when (value) {
            null -> values.putNull(column)
            is Long -> values.put(column, value)
            is Int -> values.put(column, value)
            is String -> values.put(column, value)
            is Boolean -> values.put(column, value)
            is Double -> values.put(column, value)
            is ByteArray -> values.put(column, value)
            else -> values.put(column, value.toString())
        }
    }

    /** [values] as ContentValues. */
    fun contentValues(values: Map<String, Any?>): ContentValues = ContentValues().also { cv ->
        for ((column, value) in values) put(cv, column, value)
    }

    /**
     * Row [rowId] updated as the sync adapter of [account] with what [change] makes of it as read (null: nothing to write):
     * carrying the whole set when that touches it ([written]), through the Events directory with the row's _ID and every
     * column of the set it carries, and DELETED, re-checked as read ([checkedColumns], [recheck]; an Events/<id> URI refuses
     * a selection). Returns the rows written: 0 when [change] wrote nothing, the row is gone, holds a BLOB in the set, or
     * changed meanwhile. Throws when the provider fails.
     */
    fun update(
        provider: ContentProviderClient,
        account: Account,
        rowId: Long,
        change: (Map<String, String?>) -> Map<String, Any?>?,
    ): Int {
        val row = read(ResyncFingerprint.queryOf(provider), listOf(rowId))[rowId] ?: return 0
        if (row.values.any { it == ResyncFingerprint.BLOB_VALUE }) return 0
        val changes = change(row) ?: return 0
        val values = written(row, changes) ?: return 0
        val (check, args) = if (touches(changes.keys)) recheck(row, checkedColumns(row, changes)) else "" to emptyList()
        return provider.update(
            SyncUtils.asCallerSyncAdapter(Events.CONTENT_URI, account),
            contentValues(values),
            "${Events._ID} = ?" + (if (check.isEmpty()) "" else " AND $check"),
            (listOf(rowId.toString()) + args).toTypedArray()
        )
    }
}
