package me.proton.sync.calendar

import android.provider.CalendarContract.Events
import me.proton.sync.ProtonSyncApp

/**
 * The dates Proton's calendar has: 1970-01-01 to 2037-12-31 (WebClients packages/shared/lib/calendar/constants.ts,
 * MINIMUM_DATE and MAXIMUM_DATE; its editor offers no other, and its importer refuses an event that starts on one,
 * getIsDateOutOfBounds). An event that starts outside them is never sent (CalendarSyncAdapter.giveUpForItsDate). Pure.
 */
internal object ProtonDates {

    /** 1970-01-01T00:00Z. */
    private const val FIRST = 0L

    private const val NAMED = 10

    /** 2038-01-01T00:00Z. */
    private const val END = 2145916800000L

    /**
     * Whether an event that starts at [startMillis] can go to Proton. One that starts on 2037-12-31 can, as Proton for Android
     * sends it and the API takes it, although Proton web counts what comes after 2037-12-31T00:00Z as out of range (its
     * invitation view then calls such an event unsupported): refusing it would leave the event on the phone alone. Repeats are
     * clamped to web's bound (ICalUtils.clampRrule).
     */
    fun hasStart(startMillis: Long): Boolean = startMillis in FIRST until END

    /** The [titles] of such events for one line of the notice: the first ten by name, then how many more; "" where none has one. */
    fun namesOf(titles: List<String>): String {
        val named = titles.map { it.trim() }.filter { it.isNotEmpty() }.sorted()
        return named.take(NAMED).joinToString(", ") + if (named.size > NAMED) " (+${titles.size - NAMED})" else ""
    }

    /**
     * The live events of the account named [accountName] that wait for no upload and have no such start: given up for their date,
     * new ones and ones Proton keeps with their old date (CalendarSyncAdapter.nameEventsGivenUpBefore). Not an occurrence, which
     * its series stands for, and of a subscribed calendar, which the phone cannot edit, none that came from there.
     */
    fun givenUpSelection(accountName: String): Pair<String, Array<String>> {
        return "${Events.ACCOUNT_TYPE} = ? AND ${Events.ACCOUNT_NAME} = ? AND ${Events.DELETED} = 0 AND ${Events.DIRTY} = 0 AND " +
            "(${Events._SYNC_ID} IS NULL OR ${Events._SYNC_ID} = '' OR ${Events.CALENDAR_ACCESS_LEVEL} >= ${Events.CAL_ACCESS_EDITOR}) AND " +
            "${Events.ORIGINAL_ID} IS NULL AND (${Events.ORIGINAL_SYNC_ID} IS NULL OR ${Events.ORIGINAL_SYNC_ID} = '') AND " +
            "(${Events.DTSTART} < ? OR ${Events.DTSTART} >= ?)" to
            arrayOf(ProtonSyncApp.ACCOUNT_TYPE, accountName, FIRST.toString(), END.toString())
    }
}
