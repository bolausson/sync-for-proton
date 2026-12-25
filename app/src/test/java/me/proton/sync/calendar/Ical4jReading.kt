package me.proton.sync.calendar

import net.fortuna.ical4j.model.Component
import net.fortuna.ical4j.model.component.VEvent
import net.fortuna.ical4j.model.parameter.TzId
import net.fortuna.ical4j.model.property.DateListProperty
import net.fortuna.ical4j.model.property.DateProperty
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.Temporal

/*
 * For the tests that read a file the app wrote as another program would: with ical4j's own CalendarBuilder and its own dates, not the app's (ICalDates).
 */

/** The zones this JVM knows, without the ids ical4j registers with java.time for the zones of the texts it reads (on Android it cannot). */
internal fun knownZoneIds(): List<String> = ZoneId.getAvailableZoneIds().filterNot { it.startsWith("ical4j") }.sorted()

/** The value of the first property [name], which must be there. */
internal fun Component.text(name: String): String = first(name)!!.value

/** The instant of the first date property [name] as ical4j has it; a date and a floating time in this JVM's zone. */
internal fun Component.millis(name: String): Long = millisOf((first(name) as DateProperty<*>).date)

/** Every instant of the date lists [name]. */
internal fun Component.listedMillis(name: String): List<Long> = all(name).flatMap { list -> (list as DateListProperty<*>).dates.map(::millisOf) }

/** The TZID of the first property [name], null without one. */
internal fun Component.tzid(name: String): String? = first(name)!!.getParameter<TzId>("TZID").orElse(null)?.value

/** The end as ical4j works it out. */
internal fun VEvent.endMillis(): Long = millisOf(getEndDate<Temporal>(true).get().date)

private fun millisOf(time: Temporal): Long = when (time) {
    is LocalDate -> time.atStartOfDay(ZoneId.systemDefault()).toInstant()
    is LocalDateTime -> time.atZone(ZoneId.systemDefault()).toInstant()
    is ZonedDateTime -> time.toInstant()
    is OffsetDateTime -> time.toInstant()
    else -> java.time.Instant.from(time)
}.toEpochMilli()
