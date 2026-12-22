package me.proton.sync.calendar

import android.provider.CalendarContract

/**
 * What the download may empty on the phone because Proton's copy of the event proves the property gone (2.2.10): a title,
 * description or location cleared on Proton (B-036), and the rule, extra dates and exclusions of a series Proton dropped
 * (the stale EXDATE placeholders round 1 of 2.2.10 found, CD-5).
 *
 * Until 2.2.10 the download wrote these columns only when Proton's copy had the property, because a property missing
 * from the merged copy could just as well mean a part that did not decrypt: the three attempts of July 2026 to clear on
 * absence each lost data in review for that reason (tag archive/wip-v1625-field-clearing). So text cleared on Proton
 * stayed on the phone, a series Proton turned into a single event kept repeating there, and the EXDATEs Proton dropped (an
 * occurrence restored, or all of them: Proton web saves a whole series without them, getSaveEventActions.ts) kept hiding
 * occurrences on every phone that reads the EXDATE column. Whatever stayed went back to Proton with the next edit made on
 * the phone, since the upload sends these columns (readEventRow).
 *
 * Where each property comes from (WebClients constants.ts and veventHelper.getVeventParts, Proton's Android calendar
 * ICalUtilsImpl.splitICalendarIntoParts): SUMMARY, DESCRIPTION and LOCATION, and every property outside Proton's fixed
 * lists (RDATE and EXRULE among them), are in the shared part's encrypted card (Type 3, or 1 unsigned); RRULE and EXDATE
 * in its signed card (Type 2), EXDATE also in the calendar's signed card; a subscribed calendar carries all of it in clear
 * cards (Type 0, calendar manifest section 1f). Proton's clients write both shared cards for every event they save, the
 * encrypted one even when it holds nothing but UID and DTSTAMP (web's toResult, unlike the optional calendar cards). So a
 * property is absent from Proton's copy ([Proof.absent]) only when every part of the event came back as text (an encrypted one
 * decrypted; a Type this app does not know never counts as read), when the shared parts include a card that holds the
 * text fields (Type 0, 1 or 3) and one that holds the times and the rule (Type 0 or 2), and when no part names the
 * property at the event's own level, in any spelling ([propertyNames]). The parts' own text is read, not what ical4j made
 * of the merged copy: a line the merge stitched onto another or ical4j lost proves nothing, and the column keeps its value.
 * Proton web reads an event the same way: every card or none (readCalendarEvent's Promise.all), the cards merged, and a
 * property no card holds is not there.
 *
 * Nothing is proved ([NONE]) by an event rebuilt from its clear parts and the API's times (an external calendar's that did
 * not decrypt or parse, CalendarSyncAdapter.buildExternalEventICal), by the "[Encrypted Event]" copy of one whose parts all
 * failed, by a calendar without keys whose encrypted parts cannot be read (CalendarDecryptor syncs it from its clear parts,
 * CalendarKeysFailure), or by a copy that lacks one of the two shared cards. The two made-up titles of those copies
 * ([Proof.titleMadeUp]) no longer replace the phone's on an update either: they say only that the part holding the
 * title was not read. Proton's per-event colour is an API field and no part of the copy, so it is not judged here, and it
 * is never cleared. Pure, so it is tested without a device.
 *
 * Absent from Proton's copy is not yet gone from Proton for RDATE and EXRULE ([PHONE_ONLY], 2.2.10 review finding CTS-1):
 * no upload ever sends the phone's (CalendarSyncAdapter.buildIcalParts writes neither, EventCarryOver sends back only
 * Proton's own lines), and Proton's clients store neither (web's import and invitations drop both, getSupportedEvent;
 * calendar manifest 16a). In a calendar the phone writes to, such a value on the phone may exist nowhere else, a series
 * a calendar app made of extra dates for one, so it is emptied only where Proton's copy is its source: a subscribed or
 * holiday calendar, which nothing on the phone ever goes up to, or an event whose last copy from Proton held it
 * ([forRow]). A row that so keeps repeating by its own extra dates keeps its exclusions and its length too
 * ([Proof.phoneSeries]): Proton's single event says nothing about them.
 */
internal object ClearedFields {

    /**
     * The properties the phone may hold alone in a calendar it writes to: no upload sends them, and Proton's clients never
     * store them (CTS-1). Declared first: [NONE] and every [Proof] read it.
     */
    private val PHONE_ONLY: Set<String> = setOf("RDATE", "EXRULE")

    /** The list of the event's payload a part came in. */
    enum class PartList { SHARED, CALENDAR, PERSONAL, ATTENDEES }

    /** One part of an event as CalendarDecryptor met it: its [list], its Type, and whether it gave text. */
    data class Part(val list: PartList, val type: Int, val read: Boolean)

    /**
     * What CalendarDecryptor.decryptEvent found in one event's parts, part by part ([add]), for its [proof]. It keeps
     * property names only, never a value, and is never logged.
     */
    class Readout {
        private val parts = ArrayList<Part>()
        private val names = HashSet<String>()

        /** A part of [list] with [type], and its text, null when it gave none (an encrypted part that did not decrypt). */
        fun add(list: PartList, type: Int, text: String?) {
            parts.add(Part(list, type, text != null))
            if (text != null) names.addAll(propertyNames(text))
        }

        /** The proof; with no part read, CalendarDecryptor made the copy up, title "[Encrypted Event]" and all. */
        fun proof(): Proof = Proof(whole(parts), names.toSet(), titleMadeUp = parts.none { it.read })
    }

    /**
     * What one copy of an event proves: [whole] when it is all of Proton's copy ([whole] of its parts), and the property
     * names its parts hold at the event's level ([propertyNames], upper case). [titleMadeUp]: the copy's title is one this
     * app made up for want of the event's own ("[Encrypted Event]", [EXTERNAL_TITLE]), which an update of the row never
     * writes (CalendarMapper.emptyGone; a new row still gets it).
     *
     * [phoneOnly]: the properties that stay however whole the copy is, because the phone may hold them alone (CTS-1); all
     * of [PHONE_ONLY] unless [forRow] knows the calendar and the event, so a proof nobody placed keeps them. [rowRdate]:
     * whether the row holds an RDATE, asked only when that decides the write ([dependsOnRowRdate]); null when not asked or
     * not readable, which counts as holding one.
     */
    class Proof(
        val whole: Boolean,
        val names: Set<String>,
        val titleMadeUp: Boolean = false,
        val phoneOnly: Set<String> = PHONE_ONLY,
        val rowRdate: Boolean? = null
    ) {
        /** Whether Proton's copy holds no [property]: the copy is whole and none of its parts names it. */
        fun absent(property: String): Boolean = whole && property.uppercase() !in names

        /** Whether the phone's [property] goes: Proton's copy holds none, and it is not one the phone may hold alone. */
        fun gone(property: String): Boolean = absent(property) && property.uppercase() !in phoneOnly

        /**
         * Whether what the write empties depends on the row's own RDATE: Proton's copy is a single event (no rule, no extra
         * dates), and an RDATE on the phone would be the phone's alone, so it stays and the row would go on repeating.
         */
        val dependsOnRowRdate: Boolean get() = gone("RRULE") && absent("RDATE") && "RDATE" in phoneOnly

        /**
         * Whether the row goes on repeating by extra dates only the phone holds while Proton's copy is a single event
         * (CTS-1): its exclusions and its length are that series' own, never taken for cleared. An RDATE not read counts.
         */
        val phoneSeries: Boolean get() = dependsOnRowRdate && rowRdate != false

        /**
         * Whether the row stops repeating with this write: Proton's copy proves the rule gone and holds no extra dates, and
         * the row keeps none of its own ([phoneSeries]).
         */
        val stopsRepeating: Boolean get() = gone("RRULE") && absent("RDATE") && !phoneSeries
    }

    /** A copy that proves nothing gone: rebuilt, a placeholder, or not read part by part. */
    val NONE = Proof(false, emptySet())

    /** The title CalendarSyncAdapter.buildExternalEventICal gives an event none of whose clear parts holds one. */
    const val EXTERNAL_TITLE = "(External event)"

    /**
     * What an external calendar's event rebuilt from its clear parts and the API's times (buildExternalEventICal) proves:
     * nothing gone, and its [title] made up when it is [EXTERNAL_TITLE]. An event really titled so keeps the phone's title
     * on an update, which is the same text.
     */
    fun rebuilt(title: String?): Proof = Proof(false, emptySet(), titleMadeUp = title == EXTERNAL_TITLE)

    /**
     * Whether [parts] are all of Proton's copy: every one came back as text, and the shared ones include a card that
     * holds the text fields (Type 0, 1 or 3) and one that holds the times and the rule (Type 0 or 2). No parts at all
     * prove nothing.
     */
    fun whole(parts: List<Part>): Boolean {
        if (parts.isEmpty() || parts.any { !it.read }) return false
        val shared = parts.filter { it.list == PartList.SHARED }.map { it.type }
        val text = shared.any { it == 0 || it == 1 || it == 3 }
        val structure = shared.any { it == 0 || it == 2 }
        return text && structure
    }

    /**
     * The property names [text] holds at the event's own level, upper case: unfolded (RFC 5545 3.1), and never one inside
     * a component of the event (a VALARM's DESCRIPTION and SUMMARY, a VTIMEZONE's RRULE). A line that is no property is
     * skipped, and one that only looks like one (a stray line of an old description written with raw line breaks,
     * "Location: ...") counts: more names only ever keep a column.
     */
    fun propertyNames(text: String): Set<String> {
        val out = HashSet<String>()
        var nested = 0
        for (line in unfold(text)) {
            val name = nameOf(line) ?: continue
            if (name == "BEGIN" || name == "END") {
                val component = line.substringAfter(':', "").trim().uppercase()
                if (component == "VCALENDAR" || component == "VEVENT") continue
                if (name == "BEGIN") nested++ else if (nested > 0) nested--
                continue
            }
            if (nested == 0) out.add(name)
        }
        return out
    }

    /** Each column the download may empty, with the property it is written from. */
    private val COLUMNS: List<Pair<String, String>> = listOf(
        CalendarContract.Events.TITLE to "SUMMARY",
        CalendarContract.Events.DESCRIPTION to "DESCRIPTION",
        CalendarContract.Events.EVENT_LOCATION to "LOCATION",
        CalendarContract.Events.RRULE to "RRULE",
        CalendarContract.Events.RDATE to "RDATE",
        CalendarContract.Events.EXDATE to "EXDATE",
        CalendarContract.Events.EXRULE to "EXRULE",
    )

    /**
     * The columns a write of an existing row empties: of the title, description, location, rule, extra dates and
     * exclusions, each one the write leaves out ([written]: the columns it sets) whose property [proof] proves gone. A
     * row that so stops repeating and is written with its end also loses its DURATION: Android holds an event to one of
     * DTEND and DURATION (CalendarProvider2.validateEventData), and its own clean-up of a sync adapter's write
     * (scrubEventData) is a provider's choice. Nothing without a whole copy.
     *
     * A row that goes on repeating by an RDATE only the phone holds ([Proof.phoneSeries], CTS-1) keeps its EXDATE and its
     * DURATION: nulling the length of a row that still repeats would leave it neither (AOSP's clean-up then drops the
     * DTEND the write sets), and its exclusions are its own.
     */
    fun toClear(written: Set<String>, proof: Proof): List<String> {
        if (!proof.whole) return emptyList()
        val out = COLUMNS.filter { (column, property) ->
            column !in written && proof.gone(property) && !(property == "EXDATE" && proof.phoneSeries)
        }.map { it.first }
        val repeats = CalendarContract.Events.RRULE in written || CalendarContract.Events.RDATE in written || !proof.stopsRepeating
        val endWritten = CalendarContract.Events.DTEND in written && CalendarContract.Events.DURATION !in written
        return if (!repeats && endWritten) out + CalendarContract.Events.DURATION else out
    }

    /**
     * Whether the cancelled EXDATE rows a series' row had on the phone are known to be stale (CalendarMapper.placeholderWork):
     * Proton's copy proves its EXDATEs gone, or proves it no series any more. Never for a row that goes on repeating by an
     * RDATE only the phone holds ([Proof.phoneSeries], CTS-1): its cancelled occurrences are that series' own.
     */
    fun exclusionsGone(proof: Proof): Boolean = !proof.phoneSeries && (proof.gone("EXDATE") || proof.stopsRepeating)

    /**
     * The properties a whole copy still does not prove gone for one event (CTS-1): RDATE and EXRULE ([PHONE_ONLY]), unless
     * the calendar is a read-only feed ([readOnlyFeed]: a subscribed or holiday calendar, which nothing on the phone ever goes
     * up to, so the feed is their only source) or Proton's last copy of the event held the property ([lastCopy], the
     * mapping's carry-over lines, which keep RDATE and EXRULE: then the phone's came from Proton, and Proton dropped it). A
     * last copy not known (null: a new row, or a mapping a version before 2.2.10 wrote) keeps both.
     */
    fun phoneOnly(readOnlyFeed: Boolean, lastCopy: EventCarryOver.Lines?): Set<String> {
        if (readOnlyFeed) return emptySet()
        val held = lastCopy?.let { lines -> EventCarryOver.names(lines).mapTo(HashSet()) { it.uppercase() } }.orEmpty()
        return PHONE_ONLY.filterTo(HashSet()) { it !in held }
    }

    /**
     * [proof] as it stands for one row (CTS-1): with what the phone may hold alone kept ([phoneOnly] of [readOnlyFeed] and
     * [lastCopy]), and, only when that decides what the write empties ([Proof.dependsOnRowRdate]), whether the row holds an
     * RDATE ([rowRdate], asked then and only then; null when it cannot be read). The download and the repair's question
     * whether Proton changed an event (CalendarMapper.sharedValuesAsWritten) both take their proof from here.
     */
    fun forRow(proof: Proof, readOnlyFeed: Boolean, lastCopy: EventCarryOver.Lines?, rowRdate: () -> Boolean?): Proof {
        if (!proof.whole) return proof
        val kept = Proof(proof.whole, proof.names, proof.titleMadeUp, phoneOnly(readOnlyFeed, lastCopy))
        return if (kept.dependsOnRowRdate) Proof(kept.whole, kept.names, kept.titleMadeUp, kept.phoneOnly, rowRdate()) else kept
    }

    /** The upper-case name of a content line, trimmed as CalendarDecryptor.mergeParts trims it, or null for no property. */
    private fun nameOf(line: String): String? {
        val end = line.indexOfFirst { it == ':' || it == ';' }
        if (end <= 0) return null
        val name = line.substring(0, end).trim()
        return name.takeIf { it.isNotEmpty() && it.all { c -> c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '-' } }
            ?.uppercase()
    }

    /** RFC 5545 3.1: a line that starts with a space or a tab continues the one before it. */
    private fun unfold(text: String): List<String> {
        val out = ArrayList<String>()
        for (raw in text.split("\r\n", "\n", "\r")) {
            if ((raw.startsWith(" ") || raw.startsWith("\t")) && out.isNotEmpty()) {
                out[out.size - 1] = out[out.size - 1] + raw.substring(1)
            } else {
                out.add(raw)
            }
        }
        return out
    }
}
