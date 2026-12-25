package me.proton.sync.backup

import me.proton.sync.SyncLog
import me.proton.sync.calendar.ICalUtils
import me.proton.sync.calendar.ICalGuard
import me.proton.sync.calendar.ICalZone
import me.proton.sync.calendar.first
import me.proton.sync.calendar.param
import me.proton.sync.calendar.plainText
import net.fortuna.ical4j.model.Calendar
import net.fortuna.ical4j.model.Property
import net.fortuna.ical4j.model.PropertyList
import net.fortuna.ical4j.model.component.VEvent
import net.fortuna.ical4j.model.component.VTimeZone
import net.fortuna.ical4j.model.property.ProdId
import net.fortuna.ical4j.model.property.XProperty
import net.fortuna.ical4j.model.property.immutable.ImmutableVersion

/**
 * Turns decrypted events back into a `.ics` file that other calendars will actually accept.
 *
 * The backup used to build a fresh [Calendar] and copy across only the VEVENTs, dropping every
 * VTIMEZONE that came with them. That leaves lines like `DTSTART;TZID=Europe/Amsterdam:20260821T200000`
 * with nothing in the file defining `Europe/Amsterdam`, which RFC 5545 forbids and which a good
 * many importers refuse outright. The backup looked complete and healthy right up to the moment
 * somebody needed it.
 *
 * There is a quieter half to the same bug. When a source event carries no VTIMEZONE of its own,
 * ical4j resolves the id through its bundled registry, and the registry maps zones onto whichever
 * definition shares their rules: an event in `Europe/Amsterdam` is written back out as
 * `Europe/Brussels`. The event stays at the right moment in time, so nothing looks wrong, but the
 * user's zone has been silently renamed in their own backup. Carrying the source definition across
 * fixes both at once, because the definition that arrived is the one that goes back out.
 *
 * Kept apart from [CalendarBackupBuilder] so the rule can be tested against real ical4j rather
 * than described.
 */
object IcsSerializer {

    private const val TAG = "IcsSerializer"

    private const val VEVENT = "VEVENT"
    private const val VTIMEZONE = "VTIMEZONE"

    /**
     * Parses an event's iCal without letting ical4j rename the user's timezone.
     *
     * The rename happens during parsing, not output: ical4j resolves each TZID through its registry, the registry
     * consults `tz.alias` (`Europe/Amsterdam = Europe/Brussels`), and the TZID of the date property becomes the
     * name it found there, so nothing downstream can put the user's own id back. Here a TZID keeps its name
     * wherever this phone's own data or ical4j's has a zone of exactly that name; every other one is resolved as
     * the sync does (the zone name at the end of a longer id, say).
     *
     * Only the backup parses this way. The sync path is deliberately untouched: it converts to the phone's own
     * zone handling and has its own long-settled behaviour.
     */
    fun parseFaithfully(ical: String): Calendar = ICalGuard.parse(ical) { tzid ->
        val phones = try { java.time.ZoneId.of(tzid).rules } catch (_: java.time.DateTimeException) { null }
        if (phones != null) ICalZone(tzid, phones)
        else ICalZone.named(tzid)?.let { if (IcsSerializer::class.java.classLoader?.getResource("zoneinfo/$tzid.ics") != null) ICalZone(tzid, it.rules) else it }
    }

    /**
     * Puts the event's reminders back into the VEVENT as VALARMs.
     *
     * Proton keeps reminders in the CLEARTEXT `Notifications` API field and deliberately does not
     * render them into the encrypted iCal - CalendarMapper says as much: "Proton does not put
     * VALARMs in the encrypted parts, so this is the only place reminders come from". The sync path
     * reads that field and writes real reminders to the phone. The backup read only the decrypted
     * iCal, so every backup this app has ever written contained no reminders at all, and restoring
     * from one silently lost every alert the user had set.
     *
     * Found by diffing Proton's own export of a restored calendar against the original: the source
     * event carried a DISPLAY alarm and an EMAIL alarm, and the restored copy carried neither.
     * Proton's exporter renders them, so this brings the backup in line with what Proton itself
     * considers a faithful export.
     *
     * A VALARM already present in the iCal is left alone - an event imported from another tool can
     * legitimately carry one, and the same fallback ordering is what CalendarMapper uses.
     *
     * Only EXPLICIT per-event reminders are written. A null Notifications means "inherit this
     * calendar's defaults", not "no reminders" (CalendarSyncAdapter substitutes
     * defaultNotificationsFor for exactly that case), and materialising the defaults into the file
     * would silently convert an inherited setting into a pinned per-event one. Restoring an
     * inherited event lets it inherit again, which is what it did before. Proton's own exporter
     * chooses the other way and writes the defaults out; the difference only shows if a backup is
     * restored into a calendar whose defaults differ from the original's.
     */
    fun addReminders(event: VEvent, notifications: List<me.proton.sync.api.models.EventNotification>?) {
        if (notifications.isNullOrEmpty()) return
        if (event.alarms.isNotEmpty()) return
        for (notification in notifications) {
            val trigger = notification.trigger.trim()
            if (trigger.isEmpty()) continue
            // Type 0 = EMAIL, 1 = DEVICE, mirroring CalendarMapper.
            val action = if (notification.type == 0) "EMAIL" else "DISPLAY"
            val summary = event.plainText("SUMMARY").orEmpty().ifBlank { "Reminder" }
            val text = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//x//x//EN\r\n" +
                "BEGIN:VEVENT\r\nUID:x\r\nDTSTAMP:20200101T000000Z\r\n" +
                "BEGIN:VALARM\r\nACTION:" + action + "\r\nTRIGGER:" + trigger + "\r\n" +
                me.proton.sync.calendar.ICalUtils.textProperty("DESCRIPTION", summary) + "END:VALARM\r\n" +
                "END:VEVENT\r\nEND:VCALENDAR\r\n"
            try {
                val alarm = ICalGuard.parse(text).getComponents<VEvent>(VEVENT).firstOrNull()?.alarms?.firstOrNull() ?: continue
                event.add<VEvent>(alarm)
            } catch (e: Exception) {
                // A trigger Proton accepted that ical4j will not parse is not worth losing the
                // whole event over; the reminder is dropped and the event still backed up.
                SyncLog.w(TAG, "Could not render reminder '$trigger' as a VALARM: ${e.javaClass.simpleName}")
            }
        }
    }

    /** The VTIMEZONE components of a parsed calendar, keyed by their TZID. */
    fun zonesOf(parsed: Calendar): Map<String, VTimeZone> {
        val out = LinkedHashMap<String, VTimeZone>()
        for (tz in parsed.getComponents<VTimeZone>(VTIMEZONE)) {
            val id = tz.first("TZID")?.value ?: continue
            if (!out.containsKey(id)) out[id] = tz
        }
        return out
    }

    /** Every TZID the events actually reference, in the order first seen. */
    fun referencedZoneIds(vevents: List<VEvent>): Set<String> {
        val ids = LinkedHashSet<String>()
        for (event in vevents) {
            for (property in event.propertyList.all) property.param("TZID")?.let { ids.add(it) }
        }
        return ids
    }

    /**
     * Serialises one calendar whose events are all at hand, as [CalendarText] does for one whose events come one by one.
     *
     * @param zones definitions gathered from the source events. Each zone the events reference travels
     *   with them; one missing here is left undefined rather than invented ([CalendarText.head]), and a zone
     *   nothing references is dropped rather than carried as dead weight.
     */
    fun serialize(
        prodId: String,
        name: String,
        vevents: List<VEvent>,
        zones: Map<String, VTimeZone>,
    ): String {
        val calendar = CalendarText()
        calendar.offer(zones)
        val events = vevents.map(calendar::event)
        return events.joinToString("", calendar.head(prodId, name), CalendarText.TAIL)
    }

    /**
     * A calendar's file, event by event (2.3.2, B-047): the text of each event ([event]), and what stands before them all
     * ([head]), which is known once the last one is in. The objects ical4j reads an event into are many times its text, and
     * all those of a calendar at once were what filled an app's memory first.
     */
    internal class CalendarText {
        private val zones = LinkedHashMap<String, VTimeZone>()
        private val referenced = LinkedHashSet<String>()

        /** The definitions an event came with ([zonesOf]); the first one of a name counts. */
        fun offer(more: Map<String, VTimeZone>) = more.forEach { (id, zone) -> zones.putIfAbsent(id, zone) }

        /** [event] as it stands in the file. */
        fun event(event: VEvent): String {
            dropRepeatedSingletons(event)
            sendsNothing(event)
            return folded(event.toString()).also { referenced += referencedZoneIds(listOf(event)) }
        }

        // A VTIMEZONE the SOURCE supplied travels with its events. One is never INVENTED.
        //
        // Three attempts were made at inventing one and all three shipped wrong rules. ical4j's
        // bundled zoneinfo is frozen at 2023, so it still gives Paraguay the DST it abolished in
        // 2024. The platform's database looked like the answer until the test device was checked:
        // a Note 10 on Android 12 carries tzdata2021a, four years stale, and gets those same zones
        // wrong. There is no source of truth on a phone - whatever we emit is a snapshot of what
        // THIS device happens to know, and a device can be years behind.
        //
        // Emitting nothing is not a cop-out, it is the correct answer. The importer then resolves
        // the TZID against its own database, which is far likelier to be current, and that was
        // measurably right for every case tested. The cost is a file that names a zone it does not
        // define, which RFC 5545 disallows - a real cost, but a theoretical one here, since
        // Proton's own import accepts such a file (verified twice against a live account) while
        // the hour-long shift from shipping stale rules was measured, not supposed. A file
        // rejected loudly beats a file accepted and silently misread.
        //
        // The zone NAME is still ours to preserve, and parseFaithfully does that: it stops ical4j
        // renaming the user's Europe/Amsterdam to Europe/Brussels on the way in. The name is ours;
        // the rules are not.
        /** What stands before the events: the calendar's own lines and the zones the events reference, as far as they came with them. */
        fun head(prodId: String, name: String): String {
            val properties = listOfNotNull(ProdId(prodId), ImmutableVersion.VERSION_2_0, if (name.isNotBlank()) XProperty("X-WR-CALNAME", name) else null)
            return folded("BEGIN:VCALENDAR\r\n" + properties.joinToString("") + referenced.mapNotNull { zones[it] }.joinToString(""))
        }

        companion object {
            const val TAIL = "END:VCALENDAR\r\n"

            /**
             * Folded by octets and between characters (ICalUtils.foldLine, 2.2.13): ical4j folds by UTF-16 units, so an emoji on a fold was cut in
             * half, and each half went into the file as "?". So never through its CalendarOutputter, which writes the same text and folds it.
             */
            private fun folded(text: String): String = text.replace("\r\n ", "").split("\r\n").joinToString("\r\n") { ICalUtils.foldLine(it) }
        }
    }

    /**
     * SCHEDULE-AGENT=NONE on [event]'s organiser and guests (2.2.11, B-127), as the recovery screen's copy has it (PhoneCopyEvents): a
     * calendar server that sends invitations itself (RFC 6638) would else invite every guest again when the file is imported there.
     */
    private fun sendsNothing(event: VEvent) {
        for (property in event.propertyList.all) {
            if (property.name !in setOf("ORGANIZER", "ATTENDEE")) continue
            property.replace<Property>(net.fortuna.ical4j.model.parameter.XParameter(SCHEDULE_AGENT, "NONE"))
        }
    }

    private const val SCHEDULE_AGENT = "SCHEDULE-AGENT"

    /**
     * Properties RFC 5545 section 3.6.1 says MUST NOT occur more than once in a VEVENT.
     *
     * Deliberately excludes the ones that legitimately repeat - ATTENDEE, EXDATE, RDATE, CATEGORIES,
     * COMMENT, ATTACH, RELATED-TO, RESOURCES and any X- property - because stripping those would
     * destroy real data. RRULE is in: the spec says SHOULD NOT rather than MUST NOT, but a second
     * RRULE is unreadable to most clients and Proton never emits one.
     */
    private val AT_MOST_ONCE = setOf(
        "UID", "DTSTAMP", "DTSTART", "DTEND", "DURATION", "SUMMARY", "DESCRIPTION", "LOCATION",
        "SEQUENCE", "STATUS", "CREATED", "LAST-MODIFIED", "ORGANIZER", "CLASS", "TRANSP",
        "PRIORITY", "URL", "GEO", "RECURRENCE-ID", "RRULE",
    )

    /**
     * Removes the repeats Proton's storage layout leaves behind.
     *
     * An event's iCal does not arrive in one piece: Proton splits it across content parts, and each
     * part is its own little VCALENDAR carrying the identifying properties again. Merging the parts
     * therefore produced a VEVENT holding UID four times and DTSTAMP three times, which RFC 5545
     * forbids outright, and every event in every backup this app has ever written was malformed
     * that way.
     *
     * It was invisible because the sync path never notices: it reads single values out to the
     * Android provider and the repeats fall away. Only the backup serialises the merged component
     * back out again, and only a comparison of one backup against another, across a restore,
     * surfaced it - Proton's own importer had quietly dropped ORGANIZER, CREATED and STATUS from
     * the events it was given, which is what a lenient parser does with a component it cannot
     * reconcile. A stricter one is entitled to reject the file altogether.
     *
     * The first occurrence wins. A later one carrying a DIFFERENT value is a genuine disagreement
     * between parts rather than a duplicate, so it is logged rather than dropped silently.
     */
    private fun dropRepeatedSingletons(event: VEvent) {
        val seen = HashMap<String, String>()
        val identical = HashSet<String>()
        val dropAt = HashSet<Int>()
        val properties = event.propertyList.all
        properties.forEachIndexed { index, property ->
            val name = property.name?.uppercase() ?: return@forEachIndexed
            // An EXACT repeat is dropped whatever the property is, including ones that may
            // legitimately occur more than once. The content-part merge produced two identical
            // EXDATE lines on a recurring event - the same excluded occurrence listed twice, which
            // means nothing more than listing it once, and which Proton's own export does not do.
            // Only byte-identical repeats go; two EXDATEs for DIFFERENT dates are real data.
            val fingerprint = property.toString().trim()
            if (!identical.add(fingerprint)) {
                dropAt.add(index)
                return@forEachIndexed
            }
            if (name !in AT_MOST_ONCE) return@forEachIndexed
            val kept = seen[name]
            if (kept == null) {
                seen[name] = property.value.orEmpty()
            } else {
                if (kept != property.value.orEmpty()) {
                    SyncLog.w(
                        TAG,
                        "Event ${seen["UID"] ?: "?"}: $name appears more than once with different " +
                            "values; keeping the first"
                    )
                }
                dropAt.add(index)
            }
        }
        // By POSITION, never by value. ical4j's Property.equals compares name, value and
        // parameters, so removing the duplicates by value takes the one being kept along
        // with them: the first attempt at this left events with no UID at all, which is far worse
        // than the repetition it was written to fix.
        event.propertyList = PropertyList(properties.filterIndexed { index, _ -> index !in dropAt })
    }

}
