package me.proton.sync.calendar

import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.google.gson.reflect.TypeToken
import me.proton.sync.SecretFields
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The email that tells the organiser of an invitation this account's answer (METHOD:REPLY, RFC 5546 3.2.3; 2.2.13, B-137).
 *
 * An answer given on the phone went to Proton alone (PUT .../attendees/{id}), and Proton mails nobody: an organiser outside Proton went on seeing
 * "no reply" (tested with Google Calendar, 2026-12-24: the phone's "Yes" never arrived, one given in Proton web did within seconds, as web sends
 * this email itself). An organiser with a Proton account gets the answer from Proton, so no email goes to them.
 *
 * Whole as it will be sent, since a deleted invitation leaves nothing to build it from. Kept before the answer goes to Proton ([taken] false) and
 * sent once Proton has it, at the end of the run that uploads (CalendarSyncAdapter.sendReplies), again with a later sync where that fails. One per
 * event or occurrence: the newest answer replaces an older one that still waits.
 */
internal data class PendingReply(
    @SerializedName("uid") val uid: String,
    @SerializedName("recurrenceIdLine") val recurrenceIdLine: String?,
    @SerializedName("eventId") val eventId: String,
    @SerializedName("calendarId") val calendarId: String,
    /** The answer, as Proton's Attendees[].Status, and the time it went up with, in seconds, by which Proton's copy of it is known again. */
    @SerializedName("status") val status: Int,
    @SerializedName("answeredAt") val answeredAt: Long,
    /** The organiser, and the own address the invitation went to. */
    @SerializedName("to") val to: String,
    @SerializedName("toName") val toName: String?,
    @SerializedName("from") val from: String,
    @SerializedName("title") val title: String,
    @SerializedName("subject") val subject: String,
    @SerializedName("body") val body: String,
    @SerializedName("ics") val ics: String,
    /** Proton has the answer. */
    @SerializedName("taken") val taken: Boolean = false,
    /** The invitation was deleted on the phone, which declines it: there is no event left to compare the answer with. */
    @SerializedName("deleted") val deleted: Boolean = false,
    /** The message of a try whose answer did not arrive: Proton is asked what became of it before another one goes. */
    @SerializedName("draftId") val draftId: String? = null,
    @SerializedName("createdAt") val createdAt: Long = 0,
    @SerializedName("attempts") val attempts: Int = 0,
    @SerializedName("nextAttemptAt") val nextAttemptAt: Long = 0
) {
    val key: String get() = PendingCancellations.keyOf(uid, recurrenceIdLine)

    /** Ids, times and counts, never an address, the title or the text (B-117). */
    override fun toString(): String =
        "PendingReply(uid=$uid, recurrenceIdLine=$recurrenceIdLine, eventId=$eventId, status=$status, answeredAt=$answeredAt, to=${SecretFields.shown(to)}, " +
            "from=${SecretFields.shown(from)}, title=${SecretFields.shown(title)}, taken=$taken, deleted=$deleted, attempts=$attempts, nextAttemptAt=$nextAttemptAt)"
}

internal object InviteReply {

    /** Proton's Attendees[].Status as iCalendar's PARTSTAT; null for "no answer yet", which is none. */
    fun partstat(status: Int): String? = when (status) {
        PROTON_STATUS_ACCEPTED -> "ACCEPTED"
        PROTON_STATUS_TENTATIVE -> "TENTATIVE"
        PROTON_STATUS_DECLINED -> "DECLINED"
        else -> null
    }

    /**
     * Whether the answer that goes to Proton was given on this phone, so that its organiser may be mailed: [given], whether it is another one than
     * both sides last had (PersonalBaseline.answerGiven); where that is not known, only when neither the reminders nor the colour explain why the
     * invitation goes up ([answerAlone]). An old answer left on the phone by an earlier version mails nobody.
     */
    fun wasGivenHere(given: Boolean?, answerAlone: Boolean): Boolean = given ?: answerAlone

    /** The event's lines a reply repeats, from the [cards] Proton stores in clear ([lines] of them): as the organiser wrote them. */
    private val REPEATED = listOf("UID", "RECURRENCE-ID", "DTSTART", "DTEND", "RRULE", "EXDATE", "SEQUENCE", "ORGANIZER")

    private fun lines(cards: List<String?>): List<String> = cards.filterNotNull().flatMap { card ->
        val all = card.replace(Regex("\r?\n[ \t]"), "").split(Regex("\r?\n"))
        val from = all.indexOfFirst { it.equals("BEGIN:VEVENT", ignoreCase = true) }
        val to = all.indexOfFirst { it.equals("END:VEVENT", ignoreCase = true) }
        if (from < 0 || to < from) emptyList() else all.subList(from + 1, to)
    }

    private fun nameOf(line: String): String = line.substringBefore(':').substringBefore(';').trim().uppercase()

    /** What the organiser's own line says of them: address and name; null where the event has none. */
    class Organizer(val address: String, val name: String?)

    fun organizerOf(cards: List<String?>): Organizer? {
        val line = lines(cards).firstOrNull { nameOf(it) == "ORGANIZER" } ?: return null
        val address = OrganizerLines.addressOf(line)?.trim()?.takeIf { it.contains('@') } ?: return null
        return Organizer(address, OrganizerLines.cnOf(line)?.takeIf { it.isNotBlank() && !it.contains('@') })
    }

    /**
     * The calendar file of a reply, as Proton web writes it (getIcsMessageWithPreferences; its own of 2026-12-24 beside it): the event's identity, times,
     * rule and SEQUENCE as the organiser wrote them, and one ATTENDEE line with the answer. Null where the [cards] do not say which event it is.
     * [attendee] is the address the invitation went to, [answeredAt] the answer's time in seconds, by which the organiser's calendar tells which of
     * two answers is the newer (RFC 5546 2.1.5).
     */
    fun buildIcs(cards: List<String?>, title: String, location: String?, attendee: String, status: Int, answeredAt: Long): String? {
        val partstat = partstat(status) ?: return null
        val own = lines(cards).filter { nameOf(it) in REPEATED }.distinct()
        fun of(name: String) = own.filter { nameOf(it) == name }
        val uid = of("UID").firstOrNull() ?: return null
        val start = of("DTSTART").firstOrNull() ?: return null
        val organizer = of("ORGANIZER").firstOrNull() ?: return null
        val occurrence = of("RECURRENCE-ID").firstOrNull()
        // One date of a series is named by its RECURRENCE-ID alone.
        val event = listOf(uid) + listOfNotNull(occurrence, start) + of("DTEND").take(1) +
            (if (occurrence != null) emptyList() else of("RRULE").take(1) + of("EXDATE")) + of("SEQUENCE").take(1).ifEmpty { listOf("SEQUENCE:0") } + organizer
        val fromMillis = (parseIcalTime(start)?.epochSecond ?: return null) * 1000
        val zones = event.mapNotNullTo(LinkedHashSet()) { line ->
            line.substringBefore(':').split(';').firstOrNull { it.startsWith("TZID=", ignoreCase = true) }?.substringAfter('=')?.trim('"')
        }
        val stamp = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(answeredAt * 1000))
        val all = listOf("BEGIN:VCALENDAR", "PRODID:${ICalUtils.PRODID}", "VERSION:2.0", "METHOD:REPLY", "CALSCALE:GREGORIAN") +
            zones.flatMap { VTimezoneBuilder.build(it, fromMillis)?.split("\r\n")?.filter(String::isNotEmpty).orEmpty() } +
            "BEGIN:VEVENT" + event + listOfNotNull(
                location?.takeIf { it.isNotBlank() }?.let { "LOCATION:${ICalUtils.escapeText(it)}" }, "SUMMARY:${ICalUtils.escapeText(title)}",
                "DTSTAMP:$stamp", "ATTENDEE;PARTSTAT=$partstat:mailto:$attendee"
            ) + listOf("END:VEVENT", "END:VCALENDAR")
        return all.joinToString("") { ICalUtils.foldLine(it) + "\r\n" }
    }

    /** The email's text, in the words of Proton web's; English, as the app's other emails. */
    fun body(attendee: String, status: Int, title: String): String {
        val verb = when (status) { PROTON_STATUS_ACCEPTED -> "accepted"; PROTON_STATUS_TENTATIVE -> "tentatively accepted"; else -> "declined" }
        return "$attendee $verb your invitation" + (if (title.isBlank()) "" else " to ${title.trim()}")
    }

    /**
     * Whether a deleted invitation is over at [nowMillis], so that its organiser hears nothing of it: by its row ([shared], EventConflictGuard
     * .SHARED_COLUMNS), for a series ([rrule]) once its last occurrence is, which its UNTIL says; one without an end goes on. True where the row
     * does not say: no email goes on a guess.
     */
    fun isOver(shared: List<String?>?, rrule: String?, nowMillis: Long): Boolean {
        if (rrule.isNullOrBlank()) return CancelledEditRepair.quiet(shared, nowMillis, java.time.ZoneId.systemDefault())
        val until = Regex("UNTIL=([0-9]{8})", RegexOption.IGNORE_CASE).find(rrule)?.groupValues?.get(1)
        if (until != null) return (parseIcalTime("UNTIL;VALUE=DATE:$until")?.epochSecond ?: return true) * 1000 + 2 * me.proton.sync.SyncConstants.ONE_DAY_MS < nowMillis
        val count = Regex("COUNT=([0-9]+)", RegexOption.IGNORE_CASE).find(rrule)?.groupValues?.get(1)?.toIntOrNull() ?: return false
        val start = shared?.getOrNull(EventConflictGuard.COLUMN_DTSTART)?.trim()?.toLongOrNull() ?: return true
        return lastOccurrenceMillis(rrule, start, count)?.let { it + me.proton.sync.SyncConstants.ONE_DAY_MS < nowMillis } ?: false
    }

    /** The start of the last of [count] occurrences of [rrule] from [startMillis]; null where the rule does not read. */
    private fun lastOccurrenceMillis(rrule: String, startMillis: Long, count: Int): Long? = try {
        val seed = net.fortuna.ical4j.model.DateTime(startMillis).apply { isUtc = true }
        val end = net.fortuna.ical4j.model.DateTime(startMillis + 40L * 366 * me.proton.sync.SyncConstants.ONE_DAY_MS).apply { isUtc = true }
        net.fortuna.ical4j.model.Recur(rrule.trim().removePrefix("RRULE:")).getDates(seed, seed, end, net.fortuna.ical4j.model.parameter.Value.DATE_TIME, count.coerceAtMost(5000)).maxOfOrNull { it.time }
    } catch (_: Exception) {
        null
    }

    /** The own address the reply goes out from: the one among [own] (this account's, as Proton spells them) that [invited] is, in any spelling. */
    fun senderOf(invited: String, own: Set<String>): String? =
        own.firstOrNull { it.equals(invited.trim(), ignoreCase = true) } ?: own.firstOrNull { isOwnAddress(invited, setOf(it.lowercase())) }

    private val gson = Gson()
    private val listType = object : TypeToken<List<PendingReply>>() {}.type

    /**
     * [queue] with [entry] in place of any older answer to the same event or occurrence. Beside another own address's decline of the same deleted
     * invitation, though: both were invited, and the organiser hears of each.
     */
    fun with(queue: List<PendingReply>, entry: PendingReply): List<PendingReply> =
        (queue.filter { it.key != entry.key || (it.deleted && entry.deleted && it.taken && it.from != entry.from) } + entry).takeLast(PendingCancellations.MAX_ENTRIES)

    /** [queue] without the answers that never got to Proton in all the time one is kept: nothing asks about them any more, as their event is gone, say. */
    fun current(queue: List<PendingReply>, now: Long): List<PendingReply> = queue.filter { it.taken || now - it.createdAt < PendingCancellations.MAX_AGE_MS }

    /** The entries whose turn has come: answers Proton has, soonest first. */
    fun due(queue: List<PendingReply>, now: Long): List<PendingReply> =
        queue.filter { it.taken && it.nextAttemptAt <= now }.sortedBy { it.nextAttemptAt }.take(PendingCancellations.MAX_PER_RUN)

    /** [entry] after a try that did not get through; null once it had its last chance. */
    fun afterFailure(entry: PendingReply, now: Long): PendingReply? {
        val next = entry.copy(attempts = entry.attempts + 1, nextAttemptAt = now + PendingCancellations.backoffMillis(entry.attempts + 1))
        return next.takeIf { it.attempts < PendingCancellations.MAX_ATTEMPTS && now - it.createdAt < PendingCancellations.MAX_AGE_MS }
    }

    /**
     * What becomes of an answer whose own request got no answer ([entry], not [PendingReply.taken]) once Proton's copy is read again: [entry] as taken
     * where Proton has that very answer ([stored] at [storedAt]), else null, as it never got there or a newer one is there.
     */
    fun afterLostAnswer(entry: PendingReply, stored: Int?, storedAt: Long?): PendingReply? =
        entry.copy(taken = true).takeIf { stored == entry.status && storedAt == entry.answeredAt }

    fun encode(queue: List<PendingReply>): String = gson.toJson(queue, listType)

    /** The stored queue; never throws. A damaged entry is dropped, as PendingCancellations.decode does. */
    @Suppress("SENSELESS_COMPARISON")
    fun decode(json: String?): List<PendingReply> = try {
        if (json.isNullOrBlank()) emptyList() else (gson.fromJson<List<PendingReply?>>(json, listType) ?: emptyList()).filterNotNull().filter {
            it.uid != null && it.eventId != null && it.calendarId != null && it.to != null && it.from != null && it.title != null &&
                it.subject != null && it.body != null && it.ics != null
        }
    } catch (_: Exception) {
        emptyList()
    }
}

/** The replies of an account that wait, in the app's preferences; every change under one lock and on disk at once (as PendingCancellationStore). */
internal object PendingReplyStore {
    private val lock = Any()

    fun key(accountName: String) = "calendar_pending_replies_$accountName"

    fun read(prefs: SharedPreferences, accountName: String): List<PendingReply> = synchronized(lock) { InviteReply.decode(prefs.getString(key(accountName), null)) }

    fun update(prefs: SharedPreferences, accountName: String, change: (List<PendingReply>) -> List<PendingReply>) = synchronized(lock) {
        val before = InviteReply.decode(prefs.getString(key(accountName), null))
        val after = change(before)
        if (after != before) prefs.edit().apply { if (after.isEmpty()) remove(key(accountName)) else putString(key(accountName), InviteReply.encode(after)) }.commit()
        Unit
    }
}
