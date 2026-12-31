package me.proton.sync.calendar.golden

import me.proton.sync.api.models.EventNotification
import me.proton.sync.backup.IcsSerializer
import me.proton.sync.calendar.CalendarMapper
import me.proton.sync.calendar.DownloadTimes
import me.proton.sync.calendar.ICalGuard
import me.proton.sync.calendar.InviteReply
import me.proton.sync.calendar.RangeTrimPlanner
import me.proton.sync.calendar.RawEventTimes
import me.proton.sync.calendar.SeriesInstants
import me.proton.sync.calendar.isSingleOccurrence
import me.proton.sync.calendar.occurrencesAmong
import me.proton.sync.calendar.occurrencesSameOrShortened
import me.proton.sync.calendar.wallClockOccurrences
import net.fortuna.ical4j.data.ParserException
import net.fortuna.ical4j.model.component.VEvent
import java.security.MessageDigest
import kotlin.math.abs

/**
 * What the app makes of [IcalGoldenCorpus] with the ical4j it is built with, in the time zone and language the JVM has (B-141): case, key, value, all
 * text. [IcalGoldenTest] runs it in a class loader of its own per zone and language, as ical4j keeps formats of the first language it sees.
 */
class IcalGolden(private val everything: Boolean) : java.util.function.Supplier<Map<String, Map<String, String>>> {

    override fun get(): Map<String, Map<String, String>> {
        for (name in listOf("ical4j.parsing.relaxed", "ical4j.unfolding.relaxed", "ical4j.compatibility.outlook")) System.setProperty(name, "true")
        me.proton.sync.calendar.IcalTimeZoneUpdates.disable()
        val out = LinkedHashMap<String, Map<String, String>>()
        for (text in IcalGoldenCorpus.texts) out["text " + text.name] = Lines().apply { event(text.ics); if (text.backup) backup(text.ics) }.all
        IcalGoldenCorpus.rules.forEachIndexed { n, rule ->
            // The app steps every rule on times written as UTC: elsewhere a quarter of them is enough, and each one with an UNTIL.
            if (everything || n % 4 == 0 || "UNTIL" in rule) out["rule $rule"] = Lines().apply {
                rule(rule)
                IcalGoldenCorpus.STARTS.forEachIndexed { i, start -> expansions(i, rule, start) }
            }.all
        }
        for ((old, new) in IcalGoldenCorpus.changes) {
            out["change $old -> $new"] = Lines().apply {
                IcalGoldenCorpus.STARTS.forEachIndexed { i, start ->
                    put("$i") { "${occurrencesSameOrShortened(old, new, start)} ${occurrencesAmong(old, new, start)}" }
                }
            }.all
        }
        return out
    }

    /** The lines of one case. What throws is "!": every caller takes an exception the same way, whatever its class. An Error is told apart. */
    private class Lines {
        val all = LinkedHashMap<String, String>()

        fun put(key: String, value: () -> Any?) {
            val read = try { value() } catch (_: Exception) { "!" } catch (e: Error) { "!! ${e.javaClass.simpleName}" }
            if (read != null) all[key] = shown(NOW.replace(read.toString()) { stamp -> if (abs(millis(stamp.value) - System.currentTimeMillis()) < NOW_WITHIN_MS) "<now>" else stamp.value })
        }

        /** The event as the download reads it (CalendarSyncAdapter.decryptAndParseVEvent, CalendarMapper), with ical4j's own times. */
        fun event(ics: String) {
            val parsed = try { ICalGuard.parse(ics) } catch (_: ParserException) { all["parse"] = "refused"; return } catch (e: Throwable) { all["parse"] = "!! ${e.javaClass.simpleName}"; return }
            val events = parsed.getComponents<VEvent>("VEVENT")
            if (events.size != 1) all["events"] = events.size.toString()
            val event = events.firstOrNull() ?: return
            put("text") { CalendarMapper.textColumns(event) }
            put("organizer") { CalendarMapper.organizerEmail(event) }
            put("color") { CalendarMapper.icalColor(event) }
            put("rrule") { CalendarMapper.rruleText(event) }
            put("sequence") { CalendarMapper.sequenceOf(event).takeIf { it != 0 } }
            put("agrees") { RawEventTimes.scan(ics)?.let { DownloadTimes.agreesWithIcal4j(it, event) } }
            put("times") { CalendarMapper.ical4jTimeColumns(event) }
            put("zone") { CalendarMapper.ical4jStartZone(event) }
            put("original") { recurrenceId(event) }
            put("cancelled rows") {
                CalendarMapper.exdateRows(event, null)?.let { "${it.allDay} ${it.timezone} ${it.duration} ${it.instants}" }
            }
            put("guests") {
                CalendarMapper.mapAttendees(event, STATUSES, setOf("bob@example.test"), "ada@example.test").takeIf { it.isNotEmpty() }
                    ?.joinToString(" | ") { "${it.email} ${it.name} ${it.androidStatus} ${it.relationship} ${it.type} ${it.isSelf}" }
            }
            put("guest addresses") { CalendarMapper.attendeeEmails(event).takeIf { it.isNotEmpty() } }
            put("reminders") { CalendarMapper.alarmReminders(event).takeIf { it.isNotEmpty() } }
        }

        private fun recurrenceId(event: VEvent): Any? = CalendarMapper.ical4jOriginal(event)

        /** The event in a backup file (CalendarBackupBuilder.buildAll), with two reminders of Proton's. */
        fun backup(ics: String) = put("backup") {
            val parsed = IcsSerializer.parseFaithfully(ics)
            val events = parsed.getComponents<VEvent>("VEVENT").toList()
            for (event in events) IcsSerializer.addReminders(event, REMINDERS)
            IcsSerializer.referencedZoneIds(events).joinToString(",", "[", "] ") +
                IcsSerializer.serialize("-//t//t//EN", "Kalender \uD83C\uDF84", events, IcsSerializer.zonesOf(parsed)).let { file ->
                    val lines = file.split("\r\n")
                    if (lines.size > 150) "${lines.size} lines ${hash(file)}" else file.substringAfter("X-WR-CALNAME:")
                }
        }

        fun rule(rule: String) {
            put("read") { ICalGuard.recur(rule).let { "yes" } }
            put("column") {
                val ics = "BEGIN:VCALENDAR\r\nBEGIN:VEVENT\r\nDTSTART:20260105T090000\r\nRRULE:$rule\r\nEXRULE:$rule\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
                val event = ICalGuard.parse(ics).getComponents<VEvent>("VEVENT").single()
                "${CalendarMapper.rruleText(event)} | ${CalendarMapper.ical4jTimeColumns(event)["exrule"]}"
            }
        }

        /** Everything of the app that expands a rule, for the series that starts at [start]. */
        fun expansions(i: Int, rule: String, start: String) {
            val value = start.substringAfterLast(':')
            val allDay = value.length == 8
            val zone = start.substringAfter("TZID=", "UTC").substringBefore(':')
            val seed = DownloadTimes.compute(
                RawEventTimes.scan("BEGIN:VEVENT\r\n$start\r\nEND:VEVENT\r\n")!!, { z, _, _ -> z.rules }, java.time.ZoneOffset.UTC
            ).dtStart!!
            put("$i all") {
                wallClockOccurrences(rule, start)?.let { all ->
                    val lines = all.map { java.time.Instant.ofEpochMilli(it).toString().removeSuffix(":00Z") }
                    "${lines.size} ${hash(lines.joinToString(","))} ${lines.take(4)} ${lines.lastOrNull()}"
                }
            }
            put("$i single") { isSingleOccurrence(rule, start) }
            put("$i end") {
                val row = RangeTrimPlanner.Row(1, null, null, null, null, seed, null, "P3600S", rule, null, if (allDay) "UTC" else zone, null, false, false, false, "", allDay)
                when (val end = RangeTrimPlanner.seriesEnd(row)) { is RangeTrimPlanner.SeriesEnd.At -> end.millis; else -> end.javaClass.simpleName }
            }
            put("$i last") { InviteReply.lastOccurrenceMillis(rule, seed, 7) }
            put("$i occurs") {
                PROBES.joinToString("") { hours -> when (SeriesInstants.occurs(seed + hours * 3_600_000L, seed, if (allDay) "UTC" else zone, allDay, rule, null)) { true -> "T"; false -> "f"; null -> "?" } }
            }
        }

        private fun millis(stamp: String) = try { DownloadTimes.compute(
            RawEventTimes.scan("BEGIN:VEVENT\r\nDTSTART:$stamp\r\nEND:VEVENT\r\n")!!, { z, _, _ -> z.rules }, java.time.ZoneOffset.UTC).dtStart!! } catch (_: Exception) { 0L }

        private fun hash(text: String) = MessageDigest.getInstance("SHA-1").digest(text.toByteArray()).take(6).joinToString("") { java.lang.String.format(java.util.Locale.ROOT, "%02x", it) }

        private fun shown(text: String): String {
            val cut = if (text.length <= 6000) text else "${text.length} chars ${hash(text)} ${text.take(60)}"
            return buildString {
                for (c in cut) when {
                    c == '\n' -> append("\\n")
                    c == '\r' -> append("\\r")
                    c < ' ' || c in '\u007f'..'\u009f' || c == '\u00ad' || c in '\u200b'..'\u200f' || c in '\u2028'..'\u202f' || c == '\ufeff' || c.isSurrogate() ->
                        append("\\u").append(c.code.toString(16).padStart(4, '0'))
                    else -> append(c)
                }
            }
        }
    }

    private companion object {
        /** A UTC time: ical4j 3.2.14 took the present moment for some empty values. */
        val NOW = Regex("\\d{8}T\\d{6}Z")
        /** A time this near the clock is the clock's. A day took a corpus series ending on 2026-12-31 for it, on that day only. */
        const val NOW_WITHIN_MS = 600_000L
        val REMINDERS = listOf(EventNotification(1, "-PT15M"), EventNotification(0, "-P1D"), EventNotification(1, " PT0S "), EventNotification(1, "soon"), EventNotification(0, "-P1W"))
        val STATUSES = mapOf("abcdef0123456789abcdef0123456789abcdef01" to 3, "abc" to 2)

        /** Hours behind the start at which an occurrence is asked for: days, weeks, months, years, and an hour beside some. */
        val PROBES = listOf(
            1, 24, 48, 168, 169, 336, 24 * 28, 24 * 31, 24 * 83 + 1, 24 * 84, 24 * 365, 24 * 366, 24 * 1461, -24
        )
    }
}
