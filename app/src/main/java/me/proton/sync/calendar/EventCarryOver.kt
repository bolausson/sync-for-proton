package me.proton.sync.calendar

import me.proton.sync.SecretFields
import me.proton.sync.db.entities.CalendarEventSyncEntity

/**
 * The properties of an event's shared parts on Proton that the upload does not write itself, carried over when an edit
 * from the phone goes up (B-011, 2.2.10).
 *
 * An update rebuilds the signed part (SharedEventContent type 2) and the encrypted part (type 3) from the phone's fields
 * alone, and Proton replaces the stored parts with what it gets. Until 2.2.10 every phone edit therefore removed what the
 * phone has no field for. The one that shows: a video meeting added on Proton web or Proton's Android calendar keeps its
 * meeting in X-PM-CONFERENCE-ID (signed part, with X-PM-PROVIDER and X-PM-CREATOR) and X-PM-CONFERENCE-URL (encrypted
 * part, with X-PM-PASSWORD and X-PM-HOST), and Proton's meeting row disappeared after the edit, leaving only the text
 * Proton writes into the description. Proton's own clients keep them: web edits the event from a model that holds every
 * property it does not edit (propertiesToModel's `rest`, modelToGeneralProperties), and its getVeventParts puts every
 * property outside its fixed lists into the encrypted part; Proton's Android calendar copies X-PM-CONFERENCE-ID,
 * X-PM-CONFERENCE-URL, CREATED and LAST-MODIFIED over (ICalUtilsImpl.splitICalendarIntoParts). So does this app now:
 * each part keeps, in that same part, the properties it had on Proton that the upload does not write anywhere ([lines]).
 * CREATED, which only a create wrote, survives an edit too.
 *
 * Never carried: what the upload writes in some part ([WRITTEN]; DURATION too, as the upload always writes DTEND),
 * COMMENT, which belongs to the calendar's encrypted part (CalendarEventContent type 3) that the upload does not send,
 * COLOR, an API field, and the components inside the event (a VALARM belongs to the personal part). Only RFC 5545 and
 * RFC 7986 event properties ([STANDARD]) and X- properties are carried, so a stray line of an old description written
 * with raw line breaks ("NOTE: ...") is never taken for a property.
 *
 * Kept per event in the mapping ([of], CalendarEventSyncEntity.cachedSignedExtras and cachedEncryptedExtras): a download
 * stores what Proton's parts hold, an upload what it sent, and null is "not known", which makes the update read the event
 * from Proton once instead of using the cache. A new occurrence of a series takes the series' lines ([forOccurrence]), as
 * Proton web's single edit does. Pure, so it is tested without a device; never logged but by name ([names]): the values
 * hold the meeting's link and password.
 */
internal object EventCarryOver {

    /** What one event carries over: whole property lines, unfolded, each with its CRLF, or "" for none. */
    data class Lines(val signed: String, val encrypted: String) {
        val isEmpty: Boolean get() = signed.isEmpty() && encrypted.isEmpty()

        /** Only whether each part carries something (2.2.10, B-117): the lines hold the meeting's link and password. */
        override fun toString(): String =
            "Lines(signed=${SecretFields.shown(signed)}, encrypted=${SecretFields.shown(encrypted)})"
    }

    val NONE = Lines("", "")

    /** Every property the upload writes in some part: its own value goes up, so Proton's is never carried. */
    private val WRITTEN = setOf(
        "UID", "DTSTAMP", "DTSTART", "DTEND", "DURATION", "RECURRENCE-ID", "RRULE", "EXDATE", "ORGANIZER", "SEQUENCE",
        "SUMMARY", "DESCRIPTION", "LOCATION", "STATUS", "TRANSP", "ATTENDEE",
    )

    /** Never carried: COMMENT is the calendar part's, COLOR an API field, the rest describe the calendar, not the event. */
    private val NEVER = setOf("COMMENT", "COLOR", "VERSION", "PRODID", "CALSCALE", "METHOD")

    /** The event properties of RFC 5545 and RFC 7986 that are carried when Proton holds them. */
    private val STANDARD = setOf(
        "CREATED", "LAST-MODIFIED", "CLASS", "GEO", "PRIORITY", "URL", "ATTACH", "CATEGORIES", "CONTACT", "RELATED-TO",
        "RESOURCES", "REQUEST-STATUS", "RDATE", "EXRULE", "CONFERENCE", "IMAGE",
    )

    /** What the upload writes into a new occurrence of a series itself, so the series' value is not taken. */
    private val OWN_ON_CREATE = setOf("CREATED", "LAST-MODIFIED")

    private val NAME = Regex("^[A-Za-z0-9-]+$")

    /**
     * The lines one stored part ([partText], as Proton holds it, decrypted) carries over: its properties the upload does not
     * write, at the event's own level, unfolded, in Proton's order, each once.
     */
    fun lines(partText: String): String {
        val out = LinkedHashSet<String>()
        var nested = 0
        for (line in unfold(partText)) {
            if (line.isBlank()) continue
            val name = nameOf(line) ?: continue
            if (name.equals("BEGIN", ignoreCase = true)) {
                val component = line.substringAfter(':').trim().uppercase()
                if (component != "VCALENDAR" && component != "VEVENT") nested++
                continue
            }
            if (name.equals("END", ignoreCase = true)) {
                val component = line.substringAfter(':').trim().uppercase()
                if (component != "VCALENDAR" && component != "VEVENT" && nested > 0) nested--
                continue
            }
            if (nested > 0 || !carries(name)) continue
            out.add(line)
        }
        return out.joinToString("") { "$it\r\n" }
    }

    /** Whether a property called [name] is carried over. */
    fun carries(name: String): Boolean {
        val upper = name.uppercase()
        if (upper in WRITTEN || upper in NEVER || upper.startsWith("X-WR-")) return false
        return upper in STANDARD || upper.startsWith("X-")
    }

    /**
     * What an event's stored shared parts carry over: [parts] are (Type, text) as Proton holds them, the encrypted ones
     * decrypted. Types 0 and 2 (clear and signed text) go back into the signed part, 1 and 3 into the encrypted one.
     */
    fun ofParts(parts: List<Pair<Int, String>>): Lines = Lines(
        signed = parts.filter { (it.first and 1) == 0 }.joinToString("") { lines(it.second) }.let(::distinctLines),
        encrypted = parts.filter { (it.first and 1) == 1 }.joinToString("") { lines(it.second) }.let(::distinctLines),
    )

    /**
     * What a download records for an event whose shared parts came back as [parts] ([ofParts]). None came: not known (null),
     * which makes the next update read the event from Proton first, except in a read-only calendar ([readOnlyCalendar]: a
     * subscribed or holiday one, which nothing on the phone is ever uploaded to), where an event rebuilt from its clear
     * parts carries nothing over and records [NONE]. Since 2.2.10 (review finding CTS-2): the re-time pass takes a mapping
     * without lines for one a version before 2.2.10 wrote (EventRetimePlanner.staleSeries), and such a rebuilt copy, which
     * proves nothing it could heal (ClearedFields.rebuilt), would be downloaded again at every run.
     */
    fun ofDownload(parts: List<Pair<Int, String>>, readOnlyCalendar: Boolean): Lines? = when {
        parts.isNotEmpty() -> ofParts(parts)
        readOnlyCalendar -> NONE
        else -> null
    }

    /** The lines a mapping keeps ([CalendarEventSyncEntity.cachedSignedExtras] and cachedEncryptedExtras), or null when not known. */
    fun of(mapping: CalendarEventSyncEntity): Lines? {
        val signed = mapping.cachedSignedExtras ?: return null
        val encrypted = mapping.cachedEncryptedExtras ?: return null
        return Lines(signed, encrypted)
    }

    /**
     * What a new occurrence of a series takes from the series' [parent] lines: all of them but CREATED and LAST-MODIFIED,
     * which belong to the series (the create writes its own CREATED). Proton web's single edit is built from the series'
     * model in the same way, and Proton's Android calendar copies the series' meeting into it.
     */
    fun forOccurrence(parent: Lines): Lines = Lines(
        signed = withoutOwn(parent.signed),
        encrypted = withoutOwn(parent.encrypted),
    )

    /** What Proton's parts carry over after a create sent [inherited] (none for a new event) and CREATED [createdStamp]. */
    fun afterCreate(createdStamp: String, inherited: Lines?): Lines = Lines(
        signed = inherited?.signed.orEmpty(),
        encrypted = "CREATED:$createdStamp\r\n" + inherited?.encrypted.orEmpty(),
    )

    /**
     * What an invitation (METHOD:REQUEST) of the event carries besides the fields the sender writes itself, folded: the
     * same lines but CREATED and LAST-MODIFIED, which the sender writes on its own. Proton web's REQUEST carries every
     * property of the event but its alarms, X-PM-PROTON-REPLY and the color (invite.ts, createInviteVevent), and Proton
     * Mail shows the meeting's join card from X-PM-CONFERENCE-ID and X-PM-CONFERENCE-URL in the invitation
     * (ExtraEventDetails, useVideoConferencingWidget). A cancellation carries none of them, as web's.
     */
    fun forInvitation(lines: Lines?): String =
        if (lines == null) "" else render(withoutOwn(lines.signed) + withoutOwn(lines.encrypted))

    /** [lines] as they go into a part: each folded (RFC 5545 3.1) with its CRLF. */
    fun render(lines: String?): String =
        lines.orEmpty().split("\r\n").filter { it.isNotEmpty() }.joinToString("") { ICalUtils.foldLine(it) + "\r\n" }

    /** The property names of [lines], for log lines: never a value. */
    fun names(lines: Lines): List<String> =
        (lines.signed.split("\r\n") + lines.encrypted.split("\r\n")).filter { it.isNotEmpty() }.mapNotNull { nameOf(it) }

    private fun withoutOwn(lines: String): String =
        lines.split("\r\n").filter { it.isNotEmpty() && nameOf(it)?.uppercase() !in OWN_ON_CREATE }.joinToString("") { "$it\r\n" }

    private fun distinctLines(lines: String): String =
        lines.split("\r\n").filter { it.isNotEmpty() }.distinct().joinToString("") { "$it\r\n" }

    /** The property name of a content line, or null for a line that is no property (a stray piece of text). */
    private fun nameOf(line: String): String? {
        val end = line.indexOfFirst { it == ':' || it == ';' }
        if (end <= 0) return null
        val name = line.substring(0, end)
        return name.takeIf { NAME.matches(it) }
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
