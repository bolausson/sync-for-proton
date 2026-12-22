package me.proton.sync.calendar

import android.accounts.Account
import android.content.ContentUris
import android.content.Context
import android.provider.CalendarContract
import me.proton.sync.SyncLog
import java.time.Instant

/**
 * The event_instances debug command (2.2.10, EventExpansion), reached only from SyncSettingsActivity.handleDebugCommand,
 * which refuses everything in a release build. Read-only and without the network: one event row of the account as the
 * calendar provider holds its occurrences (its Instances rows, which every calendar app shows) in the next days, each
 * one's begin, end and length, beside the row's own columns the expansion takes (start, end, length, all-day flag, whether
 * it repeats or is a single edit, its status, dirty and deleted flags, its last date), so a phone check tells whether the
 * provider expanded the row again after a write (REG-T03d). The provider expands any part of the window it has not
 * expanded yet from the rows as stored whose LAST_DATE reaches into that part (CalendarInstancesHelper.getEntries); the
 * instances it holds already it lists as they are, which is what such a check wants to see. So a series a calendar app
 * saved with DTEND, whose LAST_DATE is its first occurrence's end (CalendarProvider2.calculateLastDate), may list fewer
 * occurrences than it has until SeriesLengths' conversion gives it its real LAST_DATE: a part this query expands is
 * expanded without it (review finding R7-CALDL-REV-3). Logs ids and times only under "DebugCommand", never a title or the
 * rule's text. Call it off the main thread.
 */
internal object EventInstancesDebug {
    private const val TAG = "DebugCommand"

    /** The days looked at when none is given. */
    const val DEFAULT_DAYS = 45

    /** The most days one command looks at: ten years. */
    private const val MAX_DAYS = 3660

    /** The most instance lines one command logs; the summary counts them all. */
    private const val MAX_LINES = 200

    private const val DAY_MS = 86_400_000L

    /** The days to look at: [requested] when it is 1 to [MAX_DAYS], else [DEFAULT_DAYS]. Pure. */
    fun days(requested: Int): Int = if (requested in 1..MAX_DAYS) requested else DEFAULT_DAYS

    /** One instance's log line: its place in [count], begin and end as UTC instants, and its length in seconds. Pure. */
    fun line(index: Int, count: Int, begin: Long, end: Long): String =
        "instance ${index + 1}/$count: ${Instant.ofEpochMilli(begin)} to ${Instant.ofEpochMilli(end)}, ${Math.floorDiv(end - begin, 1000L)} s"

    /** The lengths of [instances] (begin to end, in seconds) and how many have each, in the order they first come. Pure. */
    fun lengths(instances: List<Pair<Long, Long>>): String {
        if (instances.isEmpty()) return "none"
        val counts = LinkedHashMap<Long, Int>()
        for ((begin, end) in instances) {
            val seconds = Math.floorDiv(end - begin, 1000L)
            counts[seconds] = (counts[seconds] ?: 0) + 1
        }
        return counts.entries.joinToString(", ") { "${it.key} s x${it.value}" }
    }

    /** The row's own columns the expansion takes, as the header shows them: times and flags only. Pure. */
    fun header(
        eventId: Long,
        dtStart: Long?,
        dtEnd: Long?,
        duration: String?,
        allDay: Boolean,
        repeats: Boolean,
        singleEdit: Boolean,
        status: Int?,
        dirty: Boolean,
        deleted: Boolean,
        lastDate: Long?,
    ): String =
        "row $eventId: dtstart ${dtStart?.let { "$it (${Instant.ofEpochMilli(it)})" } ?: "none"}, dtend " +
            "${dtEnd?.let { "$it (${Instant.ofEpochMilli(it)})" } ?: "none"}, duration ${duration?.takeIf { it.isNotEmpty() } ?: "none"}, " +
            "allDay ${if (allDay) 1 else 0}, ${if (repeats) "repeats" else if (singleEdit) "single edit" else "one-off"}, " +
            "status ${status ?: "none"}, dirty ${if (dirty) 1 else 0}, deleted ${if (deleted) 1 else 0}, lastDate " +
            (lastDate?.let { "$it (${Instant.ofEpochMilli(it)})" } ?: "none")

    fun show(context: Context, account: Account, eventId: Long, requestedDays: Int) {
        val days = days(requestedDays)
        val resolver = context.contentResolver
        val owned = resolver.query(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId),
            arrayOf(
                CalendarContract.Events.ACCOUNT_NAME, CalendarContract.Events.ACCOUNT_TYPE, CalendarContract.Events.DTSTART,
                CalendarContract.Events.DTEND, CalendarContract.Events.DURATION, CalendarContract.Events.ALL_DAY,
                CalendarContract.Events.RRULE, CalendarContract.Events.RDATE, CalendarContract.Events.ORIGINAL_ID,
                CalendarContract.Events.ORIGINAL_SYNC_ID, CalendarContract.Events.STATUS, CalendarContract.Events.DIRTY,
                CalendarContract.Events.DELETED, CalendarContract.Events.LAST_DATE
            ),
            null, null, null
        )?.use { c ->
            if (!c.moveToFirst() || c.getString(0) != account.name || c.getString(1) != account.type) return@use null
            fun long(i: Int) = if (c.isNull(i)) null else c.getLong(i)
            header(
                eventId, long(2), long(3), c.getString(4), long(5) == 1L,
                !c.getString(6).isNullOrEmpty() || !c.getString(7).isNullOrEmpty(),
                !c.isNull(8) || !c.getString(9).isNullOrEmpty(),
                long(10)?.toInt(), long(11) == 1L, long(12) == 1L, long(13)
            )
        }
        if (owned == null) {
            SyncLog.w(TAG, "event_instances ignored: row $eventId is not one of this account's events")
            return
        }
        val from = System.currentTimeMillis()
        val to = from + days * DAY_MS
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
            ContentUris.appendId(it, from)
            ContentUris.appendId(it, to)
        }.build()
        val instances = ArrayList<Pair<Long, Long>>()
        resolver.query(
            uri,
            arrayOf(CalendarContract.Instances.BEGIN, CalendarContract.Instances.END),
            "${CalendarContract.Instances.EVENT_ID} = ?",
            arrayOf(eventId.toString()),
            "${CalendarContract.Instances.BEGIN} ASC"
        )?.use { c -> while (c.moveToNext()) instances.add(c.getLong(0) to c.getLong(1)) }
        SyncLog.i(TAG, "event_instances: $owned; ${instances.size} instance(s) from ${Instant.ofEpochMilli(from)} for $days day(s), " +
            "lengths ${lengths(instances)}")
        for ((i, instance) in instances.withIndex()) {
            if (i >= MAX_LINES) {
                SyncLog.i(TAG, "event_instances: row $eventId: ${instances.size - MAX_LINES} more instance(s) not listed")
                break
            }
            SyncLog.i(TAG, "event_instances: row $eventId: " + line(i, instances.size, instance.first, instance.second))
        }
    }
}
