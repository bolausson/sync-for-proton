package me.proton.sync.calendar

import net.fortuna.ical4j.data.DefaultParameterFactorySupplier
import net.fortuna.ical4j.model.Component
import net.fortuna.ical4j.model.Parameter
import net.fortuna.ical4j.model.ParameterBuilder
import net.fortuna.ical4j.model.ParameterList
import net.fortuna.ical4j.model.Property
import net.fortuna.ical4j.model.PropertyCodec
import net.fortuna.ical4j.model.PropertyFactory
import net.fortuna.ical4j.model.TemporalAmountAdapter
import net.fortuna.ical4j.model.TimeZoneRegistry
import net.fortuna.ical4j.model.TimeZoneRegistryFactory
import net.fortuna.ical4j.model.ZoneRulesBuilder
import net.fortuna.ical4j.model.parameter.TzId
import net.fortuna.ical4j.model.parameter.Value
import net.fortuna.ical4j.validate.ValidationResult
import java.text.ParseException
import java.text.SimpleDateFormat
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAmount
import java.time.zone.ZoneRules
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap

/*
 * Dates and times as ical4j 3.x read them, for the app since it uses ical4j 4 (B-141).
 *
 * ical4j 4 reads them with java.time, strictly where 3.x was lenient, late (a value it cannot read throws when it is asked for, not at the parse),
 * with its own zone rules on a JVM and the platform's on Android, and it gives a timed event without an end a whole day. The app's own times come from
 * the text (DownloadTimes); what is read here is only for an event whose text that cannot read, and for the backup, which writes the dates back.
 * Both have to stay as they were, so [ICalGuard] hands ical4j a date property that is read already ([ICalDateProperty]), and none of ical4j 4's own
 * date classes sees a value of an event.
 */

/**
 * One date or time: its instant (a date's UTC midnight), its [text] as ical4j writes it (yyyyMMdd, yyyyMMdd'T'HHmmss, with a Z in UTC), and the zone its
 * TZID gave it, null for a date, a UTC and a floating time.
 */
internal class ICalTime(val millis: Long, val text: String, val zone: ICalZone?) {
    val isDate get() = text.length == 8
    val isUtc get() = text.endsWith("Z")

    /**
     * The day written in it, as an all-day event stores one: that day's UTC midnight. A time given where a date belongs (an all-day series' EXDATE,
     * RDATE or DTEND) names the day of its own zone, as DownloadTimes reads it since 2.2.10 (B-016).
     */
    val day: Long get() = if (isDate) millis else DownloadTimes.utcMidnight(LocalDate.parse(text.take(8), DateTimeFormatter.BASIC_ISO_DATE))
}

/** A time zone of a TZID, by the name it goes on under. */
internal class ICalZone(val id: String, val rules: ZoneRules) {

    companion object {
        private val WINDOWS = Regex("[ (]|^UTC[+-]")

        /** Zones tzdb has merged into others since ical4j 3.2.14, which kept their names. */
        private val OWN_NAME = setOf("CET", "EET", "EST", "HST", "MET", "MST", "WET", "America/Yellowknife", "Asia/Choibalsan")
        private val registry by lazy { TimeZoneRegistryFactory.getInstance().createRegistry() }
        private val zones = ConcurrentHashMap<String, ICalZone>()

        /**
         * [tzid] as ical4j knows it: by its name, an alias (Europe/Amsterdam is Europe/Brussels), or the end of a longer id (/mozilla.org/20050126_1/Europe/Berlin),
         * with the phone's rules, or for a zone the phone does not know with those ical4j brings. Null for a name it has no zone for: such a time is read
         * as a floating one. IllegalArgumentException for a blank one.
         */
        fun named(tzid: String): ICalZone? {
            // Windows' names, which ical4j 3.x did not know: such a time is read in the phone's zone (B-141).
            if (tzid in TimeZoneRegistry.ZONE_ALIASES && WINDOWS.containsMatchIn(tzid)) return null
            val zone = registry.getTimeZone(tzid) ?: return null
            val id = if (tzid in OWN_NAME) tzid else zone.id
            return zones.getOrPut(id) {
                // Never by ical4j's TimeZone: many a zone's past is wrong there, and one time in the year 9999 takes its daylight saving for as long as
                // the process lives (Observance's cache).
                ICalZone(id, try { ZoneId.of(id).rules } catch (_: DateTimeException) { brought(zone) })
            }
        }

        /** The rules of a zone as ical4j brings it. Internal for ICalDatesTest. */
        internal fun brought(zone: net.fortuna.ical4j.model.TimeZone): ZoneRules = ZoneRulesBuilder().vTimeZone(zone.vTimeZone).build()
    }
}

/** A property whose value is [text], whatever ical4j makes of its name. */
internal open class ICalTextProperty(name: String, parameters: ParameterList, private val text: String) : Property(name, parameters) {
    override fun getValue(): String = text
    override fun setValue(value: String): Unit = throw UnsupportedOperationException(name)
    override fun validate() = ValidationResult()
    override fun newFactory(): PropertyFactory<*> = throw UnsupportedOperationException(name)
}

/** A date property with its [times] read; its text is its value as ical4j 3.x wrote it back. */
internal class ICalDateProperty(name: String, parameters: ParameterList, val times: List<ICalTime>, text: String) : ICalTextProperty(name, parameters, text)

/** The times of the first [name] of this component, null without one. An empty value has none. */
internal fun Component.times(name: String): List<ICalTime>? = (first(name) as ICalDateProperty?)?.times

/** The first property [name] of this component, null without one. */
internal fun Component.first(name: String): Property? = getProperty<Property>(name).orElse(null)

/** Every property [name] of this component, in order. */
internal fun Component.all(name: String): List<Property> = getProperties<Property>(name)

/** The text of the first property [name] of this component, a SUMMARY say, null without one. ical4j 4 leaves the escapes in one that has another VALUE than TEXT. */
internal fun Component.plainText(name: String): String? =
    first(name)?.let { if (it.param("VALUE") in listOf(null, "TEXT")) it.value else PropertyCodec.INSTANCE.decode(it.value) }

/** The value of this property's first parameter [name], null without one. */
internal fun Property.param(name: String): String? = getParameter<Parameter>(name).orElse(null)?.value

/** Reads the properties of one text that ical4j 4 is not to read ([reads]) for [ICalGuard]; [zoneOf] says which zone a TZID is. Not for two threads at once, as SimpleDateFormat is not. */
internal class ICalDates(private val zoneOf: (String) -> ICalZone?) {

    private val day = format("yyyyMMdd")
    private val local = format("yyyyMMdd'T'HHmmss")
    private val utc = format("yyyyMMdd'T'HHmmss'Z'").apply { isLenient = false }

    private fun format(pattern: String) = SimpleDateFormat(pattern, Locale.ROOT).apply { timeZone = UTC }

    /** The property [name] with [parameters] (name and value) and [value]; null for a TRIGGER that is a length of time, which ical4j reads. ParseException for a value it could not read. */
    fun property(name: String, parameters: List<Pair<String, String>>, value: String): Property? {
        var list = ParameterList(parameters.map { (key, text) -> ParameterBuilder(FACTORIES.get()).name(key).value(text).build() })
        if (name !in DATES) return ICalTextProperty(name, list, value)
        val type = list.getParameter<Value>(Parameter.VALUE).orElse(null)
        val tzid = list.getParameter<TzId>(Parameter.TZID).orElse(null)?.value
        if (name in STAMPS) {
            // Always a time, and never in a zone.
            if (type == Value.DATE) list = list.replace(Value.DATE_TIME)
            list = list.removeAll(Parameter.TZID)
            val time = when {
                value.isNotEmpty() -> try { time(value, null) } catch (e: ParseException) { if (name == Property.TRIGGER) return null else throw e }
                else -> utcTime(System.currentTimeMillis())
            }
            return ICalDateProperty(name, list, listOf(time), time.text)
        }
        if (name == Property.RDATE && type == Value.PERIOD) return periods(name, list, value, tzid)
        val zone = if (type == Value.DATE) null else tzid?.let(zoneOf)
        if (type == Value.DATE) list = list.removeAll(Parameter.TZID)
        if (zone != null) list = list.replace(TzId(zone.id))
        val texts = if (name in LISTS) value.split(',').filter { it.isNotEmpty() } else if (value.isEmpty() && type != Value.DATE) emptyList() else listOf(value)
        var times = texts.map { if (type == Value.DATE) date(it) else time(it, zone) }
        // A list is in its zone, or else in UTC when one of its values is.
        val inUtc = times.any { it.isUtc }
        if (name in LISTS) times = times.map { if (it.isDate) it else if (zone != null) inZone(it.millis, zone) else if (inUtc) utcTime(it.millis) else floating(it.millis) }
        return ICalDateProperty(name, list, times, times.joinToString(",") { it.text })
    }

    /** RDATE;VALUE=PERIOD: the start of each, in order; written in UTC, whatever they were given in. */
    private fun periods(name: String, list: ParameterList, value: String, tzid: String?): Property {
        val zone = tzid?.let(zoneOf)
        val periods = value.split(',').filter { it.isNotEmpty() }.map { text ->
            val slash = text.indexOf('/')
            if (slash < 0) throw ParseException("no period", 0)
            val start = utcTime(time(text.substring(0, slash), zone).millis)
            val end = text.substring(slash + 1)
            start to try { utcTime(time(end, zone).millis).text } catch (_: ParseException) { TemporalAmountAdapter.parse(end).toString() }
        }.distinctBy { (start, end) -> start.text + end }.sortedBy { (start, _) -> start.millis }
        return ICalDateProperty(name, if (zone == null) list else list.replace(TzId(zone.id)), periods.map { it.first }, periods.joinToString(",") { (start, end) -> "${start.text}/$end" })
    }

    /** [rule] with its UNTIL as [write] has it: a date, or a time in UTC (RFC 5545), one without a Z read in the phone's zone. */
    fun rule(rule: String, write: (ICalTime) -> String = { it.text }): String = UNTIL.replace(BYDAY.replace(rule) { it.value.replace(" ", "") }) { until ->
        val text = until.groupValues[2]
        until.groupValues[1] + write(if ('T' in text) utcTime(time(text, null).millis) else date(text))
    }

    /** A date: the eight digits a value begins with. */
    private fun date(text: String): ICalTime {
        val read = day.parse(digits(text) ?: throw ParseException("no date", 0))!!
        return ICalTime(read.time, day.format(read), null)
    }

    private fun digits(text: String): String? = text.take(8).takeIf { it.length == 8 && it.all { c -> c in '0'..'9' } }

    /**
     * A time: in UTC with a Z, else in [zone], else in the phone's. Read leniently (25:00 is 1:00 of the next day), and one that is no time at all is
     * taken for its date's midnight.
     */
    private fun time(text: String, zone: ICalZone?): ICalTime {
        val isUtc = text.endsWith("Z")
        // The wall clock's time as if it were UTC.
        val wall = (try { (if (isUtc) utc else local).parse(text).also { if (isUtc) return utcTime(it!!.time) } } catch (_: ParseException) { day.parse(digits(text) ?: text) })!!.time
        if (zone != null) {
            val at = LocalTimes.toInstant(LocalDateTime.ofEpochSecond(Math.floorDiv(wall, 1000L), 0, ZoneOffset.UTC), zone.rules, providerExpands = true)
            return inZone(at.toEpochMilli(), zone)
        }
        val phone = SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.ROOT)
        return floating(phone.parse(local.format(Date(wall)))!!.time)
    }

    private fun inZone(millis: Long, zone: ICalZone) =
        ICalTime(millis, local.format(Date(millis + zone.rules.getOffset(Instant.ofEpochMilli(millis)).totalSeconds * 1000L)), zone)

    private fun utcTime(millis: Long) = ICalTime(millis, utc.format(Date(millis)), null)

    private fun floating(millis: Long) = ICalTime(millis, SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.ROOT).format(Date(millis)), null)

    companion object {
        private val UTC = TimeZone.getTimeZone("UTC")
        private val FACTORIES = DefaultParameterFactorySupplier()

        /** A rule's days, in which ical4j 4 refuses a blank ("MO ", "1 MO"), and the event with it. */
        private val BYDAY = Regex("(?<=BYDAY=)[^;]*")
        private val UNTIL = Regex("((?:^|;)UNTIL=)([^;=]+)")

        /** Those that are a moment, whoever asks. */
        private val STAMPS = setOf(Property.DTSTAMP, Property.CREATED, Property.LAST_MODIFIED, Property.COMPLETED, Property.TRIGGER, Property.ACKNOWLEDGED)
        private val LISTS = setOf(Property.RDATE, Property.EXDATE)

        private val DATES = STAMPS + LISTS + setOf(Property.DTSTART, Property.DTEND, Property.DUE, Property.RECURRENCE_ID)

        /** Those ical4j 4 refuses without a VALUE, the whole event with them, or writes back otherwise. */
        private val PLAIN = setOf("LINK", "STRUCTURED-DATA", "REFID", "FREEBUSY", "PARTICIPANT-TYPE")

        /** Whether the property [name] is read here. ical4j 4 takes GROUP.SUMMARY for the SUMMARY; iCalendar has no groups. */
        fun reads(name: String) = name in DATES || name in PLAIN || '.' in name

        /** The time [length] after [start], of the same kind (with its text); null: no time for a timed, a day for an all-day event. */
        fun after(start: ICalTime, length: TemporalAmount?): ICalTime {
            val end = Instant.ofEpochMilli(start.millis).plus(length ?: java.time.Duration.ofDays(if (start.isDate) 1 else 0)).toEpochMilli()
            return ICalTime(if (start.isDate) Math.floorDiv(end, 86_400_000L) * 86_400_000L else end, start.text, start.zone)
        }
    }
}
