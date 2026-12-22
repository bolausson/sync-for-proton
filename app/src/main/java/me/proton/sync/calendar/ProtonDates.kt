package me.proton.sync.calendar

/**
 * The dates Proton's calendar has: 1970-01-01 to 2037-12-31 (WebClients packages/shared/lib/calendar/constants.ts,
 * MINIMUM_DATE and MAXIMUM_DATE; its editor offers no other, and its importer refuses an event that starts on one,
 * getIsDateOutOfBounds). An event that starts outside them is never sent (CalendarSyncAdapter.giveUpForItsDate). Pure.
 */
internal object ProtonDates {

    /** 1970-01-01T00:00Z. */
    private const val FIRST = 0L

    /** 2038-01-01T00:00Z. */
    private const val END = 2145916800000L

    /**
     * Whether an event that starts at [startMillis] can go to Proton. One that starts on 2037-12-31 can, as Proton for Android
     * sends it and the API takes it, although Proton web counts what comes after 2037-12-31T00:00Z as out of range (its
     * invitation view then calls such an event unsupported): refusing it would leave the event on the phone alone. Repeats are
     * clamped to web's bound (ICalUtils.clampRrule).
     */
    fun hasStart(startMillis: Long): Boolean = startMillis in FIRST..END
}
