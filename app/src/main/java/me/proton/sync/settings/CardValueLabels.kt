package me.proton.sync.settings

import android.content.Context
import androidx.annotation.PluralsRes
import me.proton.sync.Plurals
import me.proton.sync.R
import me.proton.sync.SyncConstants
import me.proton.sync.SyncPreferences
import me.proton.sync.SyncWorker

/**
 * What the account card's Sync interval, Fallback full sync and Past and Future events rows show for a stored value
 * (2.2.10, B-122): the picker's own entry where the value is one, else the value in words of its unit, in the app's
 * language ([text]). Until 2.2.10 a value the picker does not offer (one restored from a backup, or set by a debug verb)
 * was shown in English whatever the language ("45 minutes"; "1 hour" or "6 months" for text that is no number), and
 * cut to whole hours or days ("1 hours" for 90 minutes).
 *
 * Each row reads the stored text as the code that acts on it reads it, so the row says what happens:
 *  - Sync interval: as SyncUtils.applyPeriodicSync, text that is no number is the default (1 hour); a period of 0 or
 *    below is Manual only, as the whole app reads it (SyncPreferences.isManualOnlyInterval; until 2.2.10 the row said
 *    "0 minutes" for 0); and Android raises a period shorter than 15 minutes to 15 minutes (ContentService.clampPeriod,
 *    JobScheduler's shortest period).
 *  - Fallback full sync: as SyncWorker.scheduleFromSettings, switched off or under a minute is Off (until 2.2.10 a
 *    stored -1 with the switch on read "Manual only", and under a minute "0 minutes"), text that is no number is the
 *    default (12 hours), and WorkManager runs nothing more often than every 15 minutes.
 *  - Past and Future events: as the calendar sync (SyncPreferences.calendarRangeDays), text that is no number is the
 *    row's default (6 months, 1 year: until 2.2.10 both read "6 months"), a count below 1 is 1 (until 2.2.10 0 read
 *    "All", what it meant before 1.4.12 put All in a setting of its own), and any other count is that many days, five
 *    digits at most (SyncPreferences.MAX_RANGE_DAYS, all the "Custom (days)" dialog takes: [customDays]).
 * An interval is shown in whole minutes (the pickers store no other, and SyncWorker.intervalMinutesFor counts them so),
 * in the largest unit that holds them whole: 90 minutes, 36 hours, 2 days.
 *
 * A row's picker opens on the choice the row shows ([checkedIndex]), so the two never disagree: until 2.2.10 the picker
 * looked the stored text up among its values, and checked nothing for a stored 3630 the row showed as "1 hour".
 */
internal object CardValueLabels {

    /** A row's value: one of the picker's entries ([Entry]), or a text [text] words in the app's language. */
    sealed class Shown {
        /** The picker's entry at [index] of the entries the row was given. */
        data class Entry(val index: Int) : Shown()

        /** No periodic sync: "Manual only". */
        data object ManualOnly : Shown()

        /** No Fallback full sync: "Off". */
        data object Off : Shown()

        data class Minutes(val count: Long) : Shown()
        data class Hours(val count: Long) : Shown()
        data class Days(val count: Long) : Shown()
    }

    /** The shortest period Android and WorkManager run anything at, in minutes (JobInfo.getMinPeriodMillis). */
    private const val SHORTEST_MINUTES = 15L

    private const val MINUTES_PER_DAY = 24L * 60L

    /** The Sync interval row: the [stored] seconds (event_loop_interval_<account>) against the picker's [values]. */
    fun syncInterval(stored: String?, values: List<String>): Shown {
        val seconds = stored?.toLongOrNull() ?: SyncConstants.DEFAULT_INITIAL_PERIODIC_SYNC_SECONDS
        if (SyncPreferences.isManualOnlyInterval(seconds)) {
            return values.indexOf("-1").let { if (it >= 0) Shown.Entry(it) else Shown.ManualOnly }
        }
        return period(maxOf(seconds / 60, SHORTEST_MINUTES), values)
    }

    /**
     * A Fallback full sync row: its switch ([enabled]) and the [stored] seconds (fallback_<type>_interval_<account>)
     * against the [values] of its picker ([fallbackChoices]).
     */
    fun fallbackInterval(enabled: Boolean, stored: String?, values: List<String>): Shown {
        if (!enabled) return Shown.Off
        val seconds = stored?.toLongOrNull() ?: SyncPreferences.DEFAULT_FALLBACK_INTERVAL_SECONDS.toLong()
        val minutes = SyncWorker.intervalMinutesFor(seconds)
        if (!SyncWorker.schedulesWork(minutes)) return Shown.Off
        return period(maxOf(minutes, SHORTEST_MINUTES), values)
    }

    /**
     * The Past or Future events row: the [stored] day count against the picker's [values], read as the sync reads it
     * (SyncPreferences.calendarRangeDays: [default] when it is no number, 1 below 1, 99999 at most).
     */
    fun rangeDays(stored: String?, default: Long, values: List<String>): Shown {
        val days = SyncPreferences.calendarRangeDays(stored, default)
        val index = values.indexOf("$days")
        return if (index >= 0) Shown.Entry(index) else Shown.Days(days)
    }

    /**
     * The day count the "Custom (days)" dialog takes from what was [typed]: a whole number of 1 to
     * SyncPreferences.MAX_RANGE_DAYS, which its five digits hold, else none, and its OK stays off.
     */
    fun customDays(typed: CharSequence?): Long? =
        typed?.toString()?.trim()?.toLongOrNull()?.takeIf { it in 1..SyncPreferences.MAX_RANGE_DAYS }

    /**
     * The Fallback full sync picker's entries and values: [off] (stored as -1), then the interval picker's periods. Not
     * its Manual only: a Fallback full sync has an interval of its own, and until 2.2.10 Manual only sat at the end of
     * this list as a second Off under another name.
     */
    fun fallbackChoices(off: String, entries: Array<String>, values: Array<String>): Pair<Array<String>, Array<String>> {
        val periods = values.indices.filter { values[it] != "-1" }
        return Pair(arrayOf(off) + periods.map { entries[it] }, arrayOf("-1") + periods.map { values[it] })
    }

    /**
     * The choice a row's picker opens on, its [values] those [shown] was read against: the entry the row shows; for Off
     * or Manual only the picker's -1 (the Fallback full sync picker's Off); for a count the picker does not offer its
     * Custom (the range pickers), else none (-1).
     */
    fun checkedIndex(shown: Shown, values: List<String>): Int = when (shown) {
        is Shown.Entry -> shown.index
        Shown.Off, Shown.ManualOnly -> values.indexOf("-1")
        else -> values.indexOf("custom")
    }

    /** [minutes] as the picker's entry for them, else in the largest unit that holds them whole. */
    private fun period(minutes: Long, values: List<String>): Shown {
        val index = values.indexOf("${minutes * 60}")
        return when {
            index >= 0 -> Shown.Entry(index)
            minutes % MINUTES_PER_DAY == 0L -> Shown.Days(minutes / MINUTES_PER_DAY)
            minutes % 60 == 0L -> Shown.Hours(minutes / 60)
            else -> Shown.Minutes(minutes)
        }
    }

    /** [shown] in [context]'s language: the row's own [entries] for an [Shown.Entry], a count in its plural's forms. */
    fun text(context: Context, shown: Shown, entries: Array<String>): String = when (shown) {
        is Shown.Entry -> entries[shown.index]
        Shown.ManualOnly -> context.getString(R.string.label_manual_only)
        Shown.Off -> context.getString(R.string.label_off)
        is Shown.Minutes -> count(context, R.plurals.label_minutes_format, shown.count)
        is Shown.Hours -> count(context, R.plurals.label_hours_format, shown.count)
        is Shown.Days -> count(context, R.plurals.label_days_format, shown.count)
    }

    /** The form is picked from an Int, the number shown as it is: %d formats the Long. */
    private fun count(context: Context, @PluralsRes id: Int, n: Long): String =
        Plurals.text(context, id, n.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt(), n)
}
