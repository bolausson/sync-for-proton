package me.proton.sync.calendar

import android.content.SharedPreferences
import me.proton.sync.SyncPreferences

/**
 * The series whose own exclusions the bulk-deletion restore ("Keep on Proton") kept while it downloads them again (2.2.10,
 * review findings CAL-DL-2 and R7-CALDL-REV-1), per account under restore_awaited_series_<account>, one
 * "calendarId|seriesId" entry each (SyncPreferences.restoreAwaitedSeriesKey).
 *
 * The restore deletes the calendar's rows that came from Proton, a series' row among them, and keeps this account's own
 * exclusions of an occurrence of a series it was invited to (GuestExclusions.MARK), which Proton keeps nowhere: the
 * download writes the series again, and its new row takes them back (CalendarSyncAdapter.keptGuestExclusions). Until it
 * does, they are cancelled rows of a series no row of the calendar holds, which is what the duplicate sweep takes for the
 * placeholders of a series gone (OrphanPlaceholders): deleted there, the occurrences the guest deleted came back with the
 * series, for good. Through the review of the fix of CAL-DL-2 the sweep left them only while the series' download had
 * counted a failure (EventDownloadFailures), and much keeps a series off the phone without one: a GET that failed for a
 * passing reason (HTTP 401, 408, 429, 5xx, a human verification, a timeout or no network), an event that does not
 * decrypt, defaults that could not be read, a listing or calendar keys that failed. So the restore records each such
 * series before it deletes a row ([add], written to disk at once), and the sweep leaves the marked rows of a series
 * recorded here. An entry goes once the download wrote its series, or found it unchanged
 * (EventDownloadStrikes.succeeded), once a whole listing of its calendar no longer has it (Proton deleted it: its marked
 * rows are then the placeholders of a series gone, which the sweep takes), and once its calendar is no longer synced
 * ([retainCalendars]). A windowed run of a calendar without mappings (the first after the restore) lists only the window,
 * which drops nothing (EventDownloadStrikes.save): a series outside it waits for a run with the calendar's all-time list.
 * Pure apart from the preferences, so it is tested without a device.
 */
internal object AwaitedSeries {

    /** Whether [id] can be stored: as EventDownloadFailures.countable (Proton's ids are base64 and hold none of those). */
    private fun storable(id: String): Boolean = EventDownloadFailures.countable(id)

    /** "cal|abc,cal|def" to {(cal, abc), (cal, def)}, in that order; anything unreadable is dropped. Pure. */
    fun parse(raw: String?): Set<Pair<String, String>> =
        raw.orEmpty().split(',').mapNotNullTo(LinkedHashSet()) { entry ->
            val bar = entry.indexOf('|')
            if (bar <= 0 || bar != entry.lastIndexOf('|')) return@mapNotNullTo null
            val calendarId = entry.substring(0, bar).trim()
            val seriesId = entry.substring(bar + 1).trim()
            if (storable(calendarId) && storable(seriesId)) calendarId to seriesId else null
        }

    /** [entries] as they are stored, sorted by calendar, then series. Pure. */
    fun format(entries: Collection<Pair<String, String>>): String =
        entries.sortedWith(compareBy({ it.first }, { it.second })).joinToString(",") { "${it.first}|${it.second}" }

    /** The series of calendar [calendarId] of [accountName] that wait for their download. */
    @Synchronized
    fun of(prefs: SharedPreferences, accountName: String, calendarId: String): Set<String> =
        parse(prefs.getString(SyncPreferences.restoreAwaitedSeriesKey(accountName), null))
            .filter { it.first == calendarId }.mapTo(LinkedHashSet()) { it.second }

    /**
     * Record [seriesIds] as series of calendar [calendarId] that wait for their download, written to disk before this
     * returns (commit): the restore deletes their rows right after. True when written, or when nothing was to add (an id
     * that cannot be stored is left out); false when the write failed.
     */
    @Synchronized
    fun add(prefs: SharedPreferences, accountName: String, calendarId: String, seriesIds: Collection<String>): Boolean {
        if (!storable(calendarId)) return true
        val key = SyncPreferences.restoreAwaitedSeriesKey(accountName)
        val all = parse(prefs.getString(key, null))
        val next = LinkedHashSet(all).apply { seriesIds.filter { storable(it) }.forEach { add(calendarId to it) } }
        if (next == all) return true
        return prefs.edit().putString(key, format(next)).commit()
    }

    /**
     * Drop [seriesIds] of calendar [calendarId]: their download wrote them, or a whole listing no longer has them
     * (EventDownloadStrikes.save). Only those: a series recorded meanwhile stays. Writes nothing when none was recorded;
     * removes the key once it is empty.
     */
    @Synchronized
    fun drop(prefs: SharedPreferences, accountName: String, calendarId: String, seriesIds: Collection<String>) {
        if (seriesIds.isEmpty()) return
        val key = SyncPreferences.restoreAwaitedSeriesKey(accountName)
        val all = parse(prefs.getString(key, null) ?: return)
        val gone = seriesIds.toHashSet()
        val kept = all.filterNotTo(LinkedHashSet()) { it.first == calendarId && it.second in gone }
        if (kept.size == all.size) return
        if (kept.isEmpty()) prefs.edit().remove(key).apply() else prefs.edit().putString(key, format(kept)).apply()
    }

    /**
     * Keep only the series of the calendars in [calendarIds], the ones the account syncs: a calendar removed on Proton, or
     * a subscribed one while "Include external calendars" is off, never downloads them. Writes nothing when none goes.
     */
    @Synchronized
    fun retainCalendars(prefs: SharedPreferences, accountName: String, calendarIds: Set<String>) {
        val key = SyncPreferences.restoreAwaitedSeriesKey(accountName)
        val all = parse(prefs.getString(key, null) ?: return)
        val kept = all.filterTo(LinkedHashSet()) { it.first in calendarIds }
        if (kept.size == all.size) return
        if (kept.isEmpty()) prefs.edit().remove(key).apply() else prefs.edit().putString(key, format(kept)).apply()
    }
}
