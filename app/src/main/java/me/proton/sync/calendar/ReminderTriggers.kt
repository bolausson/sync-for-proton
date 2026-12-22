package me.proton.sync.calendar

import android.provider.CalendarContract
import me.proton.sync.api.models.EventNotification

/**
 * A reminder's time between Proton and the phone. Proton holds an ISO-8601 duration: a negative one is before the start
 * ("-PT15M"), a positive one after it, used on all-day events ("PT12H" is noon on the day, since the event starts at midnight).
 * Android's `Reminders.MINUTES` counts minutes before the event, so the sign turns round, as Google Calendar has it. Pure.
 */
internal object ReminderTriggers {

    /**
     * [trigger] as minutes before the event, null for one that does not read, which drops that one reminder and not the event.
     * Weeks too, which java.time does not know: Proton web writes "1 week before" as -P1W, and until 2.2.11 such a reminder
     * never reached the phone, and the event's next edit there sent the phone's list without it (B-126).
     */
    fun minutesBefore(trigger: String): Int? = try {
        val seconds = IcalDurations.seconds(trigger) ?: java.time.Duration.parse(trigger.trim()).seconds
        val minutes = Math.toIntExact(-(seconds / 60))
        // MINUTES_DEFAULT (-1) means "use the calendar's default reminder", so it is never written: PT1M becomes "at the start".
        if (minutes == CalendarContract.Reminders.MINUTES_DEFAULT) 0 else minutes
    } catch (e: Exception) {
        null
    }

    /**
     * [minutes] before the event as Proton's duration, in the form its clients read (getValarmTrigger, triggerToModel):
     *  - on an [allDay] event a day and a time of day, from one day on: -P6DT15H is "1 week before at 09:00", -P1W6DT10H10M two
     *    weeks. Of the same time in minutes alone web made another day, and its next save stored that (through 2.2.10);
     *  - on any other event one unit, the largest that fits: weeks, days, and hours past the 9999 minutes its clients take.
     */
    fun of(minutes: Int, allDay: Boolean): String {
        val amount = kotlin.math.abs(minutes)
        val sign = if (minutes > 0) "-" else ""
        if (amount == 0) return "PT0S"
        val days = amount / DAY
        val rest = amount % DAY
        if (allDay && days > 0) {
            val time = if (rest == 0) "" else "T" + (if (rest / 60 > 0) "${rest / 60}H" else "") + (if (rest % 60 > 0) "${rest % 60}M" else "")
            val date = when {
                days % 7 == 0 -> "${days / 7}W"
                days > 7 && days % 7 == 6 && time.isNotEmpty() -> "${days / 7}W6D"
                else -> "${days}D"
            }
            return "${sign}P$date$time"
        }
        return sign + when {
            amount % WEEK == 0 -> "P${amount / WEEK}W"
            rest == 0 -> "P${days}D"
            amount > MOST_MINUTES && amount % 60 == 0 -> "PT${amount / 60}H"
            else -> "PT${amount}M"
        }
    }

    /**
     * Whether two lists of reminders are the same, in whatever order: by their time, as Proton writes a calendar's default of a
     * day as -P1D and the phone's row of it goes back in minutes. One that does not read is told by its text.
     */
    fun same(a: List<EventNotification>?, b: List<EventNotification>?): Boolean {
        fun key(list: List<EventNotification>?) =
            list.orEmpty().map { it.type to (minutesBefore(it.trigger) ?: it.trigger.trim().uppercase()) }.toSet()
        return key(a) == key(b)
    }

    /** Whether [trigger] is one no version before 2.2.11 read: it counts weeks. */
    fun inWeeks(trigger: String): Boolean = 'W' in trigger.uppercase() && minutesBefore(trigger) != null

    /** [list] as a version before 2.2.11 read it: without the reminders in weeks. */
    fun withoutWeeks(list: List<EventNotification>?): List<EventNotification>? = list?.filterNot { inWeeks(it.trigger) }

    /** The most minutes Proton's clients take in a reminder (NOTIFICATION_UNITS_MAX). */
    private const val MOST_MINUTES = 9999
    private const val DAY = 1440
    private const val WEEK = 7 * DAY
}
