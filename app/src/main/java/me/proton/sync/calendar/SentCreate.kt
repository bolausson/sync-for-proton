package me.proton.sync.calendar

import android.accounts.Account
import android.content.ContentProviderClient
import android.content.ContentUris
import android.content.ContentValues
import android.provider.CalendarContract
import me.proton.sync.SyncLog
import me.proton.sync.SyncUtils
import me.proton.sync.api.models.CalendarEventDetail
import me.proton.sync.db.entities.CalendarEventSyncEntity
import org.json.JSONArray
import org.json.JSONObject

/**
 * The create of a new event that went to Proton and whose answer has not come back (2.2.10, round 12).
 *
 * The connection can be cut after Proton took a create and before its answer reached the phone. Through round 11 nothing on the
 * phone knew of it. OkHttp sent the request again by itself in the same call, or the failed sync's next one sent the event as
 * new, under another UID (an event made on the phone had none until its create was acknowledged), and Proton's copy of the first
 * came down as an event of its own: two on Proton and two on the phone, the guests invited to one of them, or the event refused
 * three times while its twin stood beside it.
 *
 * So a create goes out once ([me.proton.sync.api.SendOnce]), and before its request the event's row keeps the UID it goes under,
 * in its UID column, and what is needed to know the event again ([Record], in [COLUMN], a column calendar apps cannot write and
 * the provider drops with the row). The next sync asks Proton for the events of that UID before it downloads or uploads anything
 * (CalendarSyncAdapter.linkSentCreates; the question Proton web asks of a series, getAllEventsByUID):
 *  - Proton has the event ([find]): the row is linked to it, by a mapping that says what was sent ([mappingOf]). From there it is
 *    an update whose answer was lost (SentUpdate): the download leaves Proton's copy to the upload, and the upload sends the
 *    row once more, a later edit included, as an update of that event. Its guests' invitations count as ones that did not get
 *    out ([invitations]), which that update sends: once, as no email goes out before Proton acknowledged the create.
 *  - Proton has an event of that UID that is not as this phone sent it: changed there since, or another one, as every
 *    occurrence of a series and each copy of an imported file have one UID. The row is linked to it too, and the user is asked
 *    which version to keep ([mappingOf]).
 *  - Proton does not have it: it is sent again, under the same UID.
 *  - It could not be asked: the row waits, and Proton's copy does not come down beside it (CalendarRunNotes.awaitCreate).
 *
 * Proton refuses a second create of a UID in a calendar ("Overwrite 0", which Proton web's own creates carry too) with
 * [ALREADY_EXISTS]. Should one get that far, the event it already has is looked up and linked in the same way, when it is this
 * row's own by its contents; another event of that UID (an invitation, an .ics imported twice) stays a refusal.
 *
 * The record goes with the answer: that the event is there, or that it was refused ([keptAfter]); and once Proton does not have
 * the event and nothing of it waits to go up any more. Pure but for the last part.
 */
internal object SentCreate {

    /**
     * Whether a copy of an event that Proton refused for its UID gets one of its own (CalendarSyncAdapter.givesCopyItsOwnUid): an event of its own
     * by its [row] (ORIGINAL_ID, ORIGINAL_SYNC_ID and _SYNC_ID, all empty), once or repeating, with no changed occurrences ([changedDates],
     * null: not known; its deleted dates go up in its own EXDATE). Through 2.3.1 a one-off event alone: the new half of a series split on the phone, whose row a calendar app cloned with its
     * UID, and a copied series never reached Proton (B-052).
     */
    fun takesUidOfItsOwn(row: List<String?>, changedDates: Int?): Boolean = row.all { it.isNullOrBlank() } && changedDates == 0

    /** The sync-adapter column of an event's row that holds its [Record] while the answer to its create is missing. */
    const val COLUMN: String = CalendarContract.Events.SYNC_DATA8

    /** Proton's Code for a create whose UID its calendar has already (WebClients API_CUSTOM_ERROR_CODES.ALREADY_EXISTS). */
    const val ALREADY_EXISTS = 2500

    /** Events asked for at a time: Proton web's own page for this question. */
    const val PAGE_SIZE = 100

    /**
     * What is kept of a create: the Proton calendar it went to ([calendarId]), its [uid] and, for a new occurrence, its
     * RECURRENCE-ID line ([recurrenceId], "" for any other event), the digests of what it and earlier ones of the row carried
     * ([digests], SentUpdate.adding), the shared fields and the guests as they were sent ([fingerprint], [guestFingerprint]:
     * the collision guard's baselines), everybody on its guest list ([guests], the organiser among them), whom of them it was
     * to mail ([invited]), and whether those are asked for their answer again ([asksAgain]: the guests of a series, one of whose
     * occurrences was moved). A plain class: a data class would print the addresses.
     */
    class Record(
        val calendarId: String,
        val uid: String,
        val recurrenceId: String,
        val digests: String,
        val fingerprint: String,
        val guestFingerprint: String?,
        val guests: Set<String>,
        val invited: Set<String>,
        val asksAgain: Boolean
    ) {
        /** The text kept in [COLUMN]. */
        fun text(): String = JSONObject()
            .put("calendar", calendarId).put("uid", uid).put("occurrence", recurrenceId).put("sent", digests)
            .put("shared", fingerprint).putOpt("guests", guestFingerprint)
            .put("list", JSONArray(guests.sorted())).put("invite", JSONArray(invited.sorted())).put("again", asksAgain)
            .toString()
    }

    /** [Record.text] back; null for none, or for a text that is no record. */
    fun parse(text: String?): Record? = try {
        text?.takeIf { it.isNotBlank() }?.let { JSONObject(it) }?.let { o ->
            Record(
                calendarId = o.getString("calendar"), uid = o.getString("uid"), recurrenceId = o.optString("occurrence"),
                digests = o.getString("sent"), fingerprint = o.getString("shared"),
                guestFingerprint = o.optString("guests").takeIf { it.isNotEmpty() },
                guests = addresses(o.optJSONArray("list")), invited = addresses(o.optJSONArray("invite")),
                asksAgain = o.optBoolean("again")
            )
        }
    } catch (e: org.json.JSONException) {
        null
    }

    private fun addresses(list: JSONArray?): Set<String> =
        if (list == null) emptySet() else (0 until list.length()).mapTo(LinkedHashSet()) { list.getString(it) }

    /**
     * Whether an event of Proton's with [uid] and the RECURRENCE-ID line [recurrenceId] (null or "" for none) is the one of
     * [record]: the same UID, and for a new occurrence the same one of its series, for any other event none.
     */
    fun isOf(record: Record, uid: String, recurrenceId: String?): Boolean =
        uid == record.uid && if (record.recurrenceId.isBlank() || recurrenceId.isNullOrBlank()) {
            record.recurrenceId.isBlank() && recurrenceId.isNullOrBlank()
        } else ICalUtils.sameOccurrence(record.recurrenceId, recurrenceId)

    /**
     * The event among [events], Proton's of the record's UID, that [record]'s create made: one with what it carried first,
     * else one of that UID and occurrence that is not as it was sent ([mappingOf]). Never one another row of the phone has
     * ([onPhone]): a series split in two by a calendar app leaves two rows of one UID; nor, not as it was sent, one that the
     * create of another row without an answer made ([others], their records), or one this account does not organise, as it
     * does every event it creates: an invitation to the same meeting. [recurrenceIdOf] reads an event's RECURRENCE-ID line.
     * Null for none.
     */
    fun find(
        record: Record,
        events: List<CalendarEventDetail>,
        recurrenceIdOf: (CalendarEventDetail) -> String?,
        others: List<Record> = emptyList(),
        onPhone: (CalendarEventDetail) -> Boolean
    ): CalendarEventDetail? {
        val candidates = events.filter { isOf(record, it.uid, recurrenceIdOf(it)) && !onPhone(it) }
        return candidates.firstOrNull { SentUpdate.isCopyOf(record.digests, it) }
            ?: candidates.firstOrNull { it.isOrganizer == 1 && others.none { other -> SentUpdate.isCopyOf(other.digests, it) } }
    }

    /**
     * The mapping that links row [rowId] of [accountName] to [event], the one [find] gave for its create ([record]). For the
     * create's own copy what both sides last had is what was sent, so an edit made on the phone since is told from Proton's,
     * and [SentUpdate] knows that copy for this phone's own. Its time is none of Proton's: the event counts as changed there,
     * and its next update reads it first.
     *
     * An event that is not as it was sent is linked without a version both sides had, so the collision check asks which one to
     * keep, also about a row not touched since (EventConflictGuard.classify; review finding R12-REV-2). With one, such a row
     * read as unchanged on the phone, and Proton's version was written over it, with no question: over an occurrence moved on
     * the phone, one changed in Proton web; over an imported event, an older one of its UID.
     */
    fun mappingOf(accountName: String, rowId: Long, record: Record, event: CalendarEventDetail): CalendarEventSyncEntity {
        val own = SentUpdate.isCopyOf(record.digests, event)
        return CalendarEventSyncEntity(
            accountName = accountName,
            protonCalendarId = record.calendarId,
            protonEventId = event.id,
            androidEventId = rowId,
            lastModified = uploadStamp(answered = null, recorded = null),
            cachedUid = record.uid,
            cachedIsOrganizer = event.isOrganizer,
            cachedRecurrenceId = record.recurrenceId.trim().takeIf { it.isNotEmpty() },
            sharedFingerprint = record.fingerprint.takeIf { own },
            guestFingerprint = record.guestFingerprint.takeIf { own },
            updateSent = record.digests
        )
    }

    /**
     * What the app keeps of an event's invitations from the moment Proton has it until its emails are out, under the keys they
     * are kept by: the guest list as last sent ([list]), and as after a create none of whose emails got out ([failed]), which the
     * next update sends again (planInviteRecipients), an invitation to a new event's guests, an update to those of a series,
     * who have it ([sent]) and are asked again where the occurrence moved ([again]).
     */
    class Invitations(val list: Set<String>, val sent: Set<String>, val failed: Set<String>, val again: Set<String>)

    /** [Invitations] of [record]: no more than its guest list where the create was to mail nobody. */
    fun invitations(record: Record) = Invitations(
        list = record.guests,
        sent = if (record.recurrenceId.isBlank()) emptySet() else record.invited,
        failed = record.invited,
        again = if (record.asksAgain) record.invited else emptySet()
    )

    /**
     * Whether the record stays after an answer that did not acknowledge the create, by its status [httpCode]: a server error can
     * come after Proton took it. Any other says that it did not: a refusal, over HTTP or an operation's inside a 200, or one
     * turned away unread (the session, too many requests).
     */
    fun keptAfter(httpCode: Int): Boolean = httpCode >= 500

    // ---- The phone's rows ------------------------------------------------------------------------------------------------

    /** A row with a record: its calendar's row, and the [record], null when it does not read as one. */
    class Row(val id: Long, val calendarRow: Long, val record: Record?)

    /** The rows of [account]'s calendars with a record, the oldest first; none when they cannot be read (logged). */
    fun unanswered(provider: ContentProviderClient, account: Account, tag: String): List<Row> = try {
        val calendars = FullResyncCalendar.calendarIds(provider, account)
        if (calendars.isEmpty()) emptyList() else provider.query(
            CalendarContract.Events.CONTENT_URI, arrayOf(CalendarContract.Events._ID, CalendarContract.Events.CALENDAR_ID, COLUMN),
            "$COLUMN IS NOT NULL AND ${CalendarContract.Events.CALENDAR_ID} IN (${calendars.joinToString(",") { "?" }})",
            calendars.map { it.toString() }.toTypedArray(), "${CalendarContract.Events._ID} ASC"
        )?.use { c -> buildList { while (c.moveToNext()) add(Row(c.getLong(0), c.getLong(1), parse(c.getString(2)))) } }.orEmpty()
    } catch (e: Exception) {
        SyncLog.w(tag, "The new events sent to Proton without an answer could not be read (${e.javaClass.simpleName})")
        emptyList()
    }

    /**
     * The digests row [rowId] keeps of earlier creates without an answer that went to calendar [calendarId] under [uid], for the
     * next one's record to keep too: Proton can have taken one of them after it was asked. Null for none.
     */
    fun sentBefore(provider: ContentProviderClient, rowId: Long, calendarId: String, uid: String): String? = try {
        provider.query(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, rowId), arrayOf(COLUMN), null, null, null)
            ?.use { c -> if (c.moveToFirst()) parse(c.getString(0)) else null }
            ?.takeIf { it.calendarId == calendarId && it.uid == uid }?.digests
    } catch (e: Exception) {
        null
    }

    /**
     * [record] kept with row [rowId], and its UID, as the sync adapter: the row's DIRTY flag stays. A row that cannot be written
     * is sent all the same (logged): only the protection against a second event is missing then, as through round 11.
     */
    fun keep(provider: ContentProviderClient, account: Account, rowId: Long, record: Record, tag: String) = write(provider, account, rowId, tag) {
        put(CalendarContract.Events.UID_2445, record.uid)
        put(COLUMN, record.text())
    }

    /** The record of row [rowId] taken off, its UID left. */
    fun forget(provider: ContentProviderClient, account: Account, rowId: Long, tag: String) = write(provider, account, rowId, tag) { putNull(COLUMN) }

    private fun write(provider: ContentProviderClient, account: Account, rowId: Long, tag: String, values: ContentValues.() -> Unit) {
        try {
            provider.update(
                ContentUris.withAppendedId(SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account), rowId),
                ContentValues().apply(values), null, null
            )
        } catch (e: Exception) {
            SyncLog.w(tag, "Could not write what is known of the create of event $rowId into its row (${e.javaClass.simpleName})")
        }
    }
}
