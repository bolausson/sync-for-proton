package me.proton.sync.calendar

import android.content.SharedPreferences

/**
 * Who was on a series when one of its occurrences was changed on the phone (2.2.11, B-126). The calendar app copies the series' guests
 * into the changed occurrence as it makes it, so a guest taken off that one date is one of these it does not have. Whoever joined the
 * series afterwards, on the phone or by the download that runs before the upload, is missing there too, and nobody took them off: compared
 * with the series as it was by the upload they got a cancellation of a date they were invited to.
 *
 * Noted for every changed occurrence that is not on Proton yet, as a sync starts and before anything comes down
 * (CalendarSyncAdapter.noteSeriesGuests), and kept while it waits.
 */
internal object SeriesGuests {
    /**
     * Those of the [series]' guests (each with its Attendees row's id, which Android counts up as rows are added) who were on it when an
     * occurrence with the guest rows [occurrence] was made: the ones whose row is older. Where none is, a download or an app has written
     * the series' rows anew since, or the occurrence has no guests: the ones of the series' [record] then (event_attendees_, null for a
     * series that is not on Proton), without one everybody for an occurrence without guests, else nobody. Pure.
     */
    fun whenMade(series: Map<String, Long>, occurrence: Collection<Long>, record: Set<String>?): Set<String> {
        val made = occurrence.minOrNull()
        val older = if (made == null) emptySet() else series.filterValues { it < made }.keys
        return when {
            older.isNotEmpty() -> older.toSet()
            record != null -> series.keys intersect record
            made == null -> series.keys.toSet()
            else -> emptySet()
        }
    }

    /** The notes of an account: one line for each occurrence row, its id and the addresses. */
    fun key(accountName: String) = "calendar_series_guests_$accountName"

    fun read(prefs: SharedPreferences, accountName: String): Map<Long, Set<String>> =
        prefs.getStringSet(key(accountName), null).orEmpty().mapNotNull { line ->
            val parts = line.split(' ')
            parts[0].toLongOrNull()?.let { it to parts.drop(1).filter { email -> email.isNotEmpty() }.toSet() }
        }.toMap()

    fun write(prefs: SharedPreferences, accountName: String, notes: Map<Long, Set<String>>) {
        val lines = notes.map { (row, guests) -> (listOf(row.toString()) + guests).joinToString(" ") }.toSet()
        if (lines != prefs.getStringSet(key(accountName), null).orEmpty()) prefs.edit().putStringSet(key(accountName), lines.ifEmpty { null }).commit()
    }
}
