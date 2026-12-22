package me.proton.sync.calendar

import me.proton.sync.api.models.EventNotification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A reminder's time from Proton to the phone and back (B-126: "1 week before" never came, and the next edit deleted it). */
class ReminderTriggersTest {

    private fun alert(trigger: String) = EventNotification(type = 1, trigger = trigger)

    @Test
    fun `every form Proton web writes reads as its minutes, weeks too`() {
        for ((trigger, minutes) in mapOf(
            "-PT15M" to 15, "-PT1H" to 60, "-P1D" to 1440, "-P2D" to 2880, "PT0S" to 0, "PT12H" to -720, "PT13H50M" to -830,
            // Web's forms with weeks (getValarmTrigger.spec.ts).
            "-P1W" to 10080, "-P2W" to 20160, "-P1W6DT10H10M" to 10080 + 6 * 1440 + 610, "P1WT13H50M" to -(10080 + 830),
        )) assertEquals(trigger, minutes, ReminderTriggers.minutesBefore(trigger))
        // As before: other spellings Duration reads, one that does not read, and never Android's mark for "the default".
        assertEquals(-720, ReminderTriggers.minutesBefore("-PT-720M"))
        assertEquals(15, ReminderTriggers.minutesBefore(" -pt15m "))
        assertEquals(1, ReminderTriggers.minutesBefore("-PT90S"))
        assertEquals(0, ReminderTriggers.minutesBefore("PT1M"))
        for (none in listOf("", "garbage", "P", "-P", "-P99999999999W")) assertNull(none, ReminderTriggers.minutesBefore(none))
    }

    @Test
    fun `reminders go up in the words Proton web reads, and every one comes back as it was`() {
        // An all-day event's day and time of day apart: of -PT9540M web made "1 day before at 09:00" of "1 week before at 09:00",
        // and its next save stored that.
        for ((minutes, trigger) in mapOf(
            9540 to "-P6DT15H", 10080 to "-P1W", 20160 to "-P2W", 8 * 1440 to "-P8D", 1440 to "-P1D", 2880 - 540 to "-P1DT15H",
            10080 + 6 * 1440 + 610 to "-P1W6DT10H10M", -(10080 + 830) to "P1WT13H50M", -(1440 + 830) to "P1DT13H50M", -720 to "PT720M", 610 to "-PT610M", 0 to "PT0S",
        )) assertEquals("$minutes", trigger, ReminderTriggers.of(minutes, allDay = true))
        // A timed event's in one unit, as neither of Proton's clients reads two there.
        for ((minutes, trigger) in mapOf(
            15 to "-PT15M", 60 to "-PT60M", 1440 to "-P1D", 9540 to "-PT9540M", 10080 to "-P1W", 11520 to "-P8D", 10140 to "-PT169H", 10141 to "-PT10141M", -15 to "PT15M", 0 to "PT0S",
        )) assertEquals("$minutes", trigger, ReminderTriggers.of(minutes, allDay = false))
        for (allDay in listOf(true, false)) for (minutes in -50000..50000) if (minutes != -1) {
            assertEquals(minutes, ReminderTriggers.minutesBefore(ReminderTriggers.of(minutes, allDay)))
        }
    }

    @Test
    fun `the calendar's defaults are told by their time, not by how it is written`() {
        // The phone's row of a default is written back in minutes. Told apart by its text, the default was pinned on the event.
        assertTrue(ReminderTriggers.same(listOf(alert("-PT1440M"), alert("-PT10080M")), listOf(alert("-P1W"), alert("-P1D"))))
        assertTrue(ReminderTriggers.same(null, emptyList()))
        assertFalse(ReminderTriggers.same(listOf(alert("-P1D")), listOf(EventNotification(type = 0, trigger = "-P1D"))))
        assertFalse(ReminderTriggers.same(listOf(alert("-P1D")), listOf(alert("-P2D"))))
        // One that does not read is only the same as itself.
        assertFalse(ReminderTriggers.same(listOf(alert("garbage")), emptyList()))
        assertTrue(ReminderTriggers.same(listOf(alert("garbage")), listOf(alert("GARBAGE"))))
    }
}
