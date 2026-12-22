package me.proton.sync.db.entities

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import me.proton.sync.SecretFields

@Entity(
    tableName = "calendar_event_sync",
    primaryKeys = ["account_name", "proton_event_id"],
    indices = [
        Index(value = ["account_name"]),
        Index(value = ["account_name", "proton_calendar_id"])
    ]
)
data class CalendarEventSyncEntity(
    @ColumnInfo(name = "account_name") val accountName: String,
    @ColumnInfo(name = "proton_calendar_id") val protonCalendarId: String,
    @ColumnInfo(name = "proton_event_id") val protonEventId: String,
    @ColumnInfo(name = "android_event_id") val androidEventId: Long? = null,
    @ColumnInfo(name = "last_modified") val lastModified: Long = 0,
    /**
     * "retime" (EventRetimePlanner.RETIME_TAG) while the stored times may have been computed with other zone
     * rules than the current ones: the next download re-applies this event from Proton although Proton did
     * not change it, once the local row is clean. Set by the re-time pass, and since 2.2.10 (round 11) by an
     * upload that found a newer copy on Proton than this one (CalendarSyncAdapter.meetsNewerCopy), so that
     * the next download brings that one also from outside a Custom range; cleared by every download write (a
     * fresh entity); the upload paths copy() the mapping and keep it.
     *
     * Or "start-over:<seconds>" (calendar.StartOverEvents, 2.2.10) on a mapping the first sync after a start-over wrote,
     * until its event was read from Proton again: until when the phone is known to have had Proton's copy. Read only while
     * [lastModified] is the repair's mark.
     */
    @ColumnInfo(name = "sync_tag") val syncTag: String? = null,
    @ColumnInfo(name = "sequence", defaultValue = "0") val sequence: Int = 0,
    // Cache of server fields needed by uploadModifiedEvent so we don't have to
    // re-fetch /calendar/events/{id} on every upload. Populated whenever we
    // pull or write the event; null means "unknown, do the GET to fill them".
    // When `cached_is_organizer = 1` and the other cached_* fields are present,
    // the upload path skips the GET entirely.
    @ColumnInfo(name = "cached_shared_key_packet") val cachedSharedKeyPacket: String? = null,
    @ColumnInfo(name = "cached_dtstart_line") val cachedDtStartLine: String? = null,
    @ColumnInfo(name = "cached_dtend_line") val cachedDtEndLine: String? = null,
    @ColumnInfo(name = "cached_rrule") val cachedRrule: String? = null,
    @ColumnInfo(name = "cached_uid") val cachedUid: String? = null,
    @ColumnInfo(name = "cached_is_organizer") val cachedIsOrganizer: Int? = null,
    // Override marker: the RECURRENCE-ID of a single-occurrence override; null for
    // recurring masters and standalone events. Lets the master-selection DB fallback in
    // syncCalendarEvents exclude a RANGE=THISANDFUTURE override (which carries BOTH an
    // RRULE and a RECURRENCE-ID) so it is never mistaken for the recurring master.
    @ColumnInfo(name = "cached_recurrence_id") val cachedRecurrenceId: String? = null,
    /**
     * Fingerprint of the event's SHARED fields (title, description, location, start, end, all-day,
     * recurrence) as they stood at the last successful sync, i.e. the last moment both sides
     * agreed. See `ConflictDetector`.
     *
     * Exists to answer one question the dirty flag cannot: when an event is locally modified AND
     * newer on the server, did the user change a SHARED field (a real collision, worth asking
     * about) or only their personal part such as a reminder or colour (no collision, both changes
     * can be kept)? Android marks the parent row dirty for both cases.
     *
     * Null means "no baseline recorded yet", which the conflict check treats as a possible
     * collision rather than assuming it is safe.
     */
    @ColumnInfo(name = "shared_fingerprint") val sharedFingerprint: String? = null,
    /**
     * The row's time columns (DTSTART, DTEND, DURATION, EVENT_TIMEZONE) as the provider held them right after
     * the last sync wrote or uploaded the event, taken in the same read as [sharedFingerprint]
     * (calendar.SyncedTimes). The cached DTSTART/DTEND lines are Proton's text for exactly these values, so
     * while the columns still equal this record the user has not touched the times, and the upload sends
     * Proton's own text back (calendar.UploadTimes) instead of reformatting the stored instants with rules that
     * may not be the ones they were computed with. Null on rows synced before it existed: the upload then falls
     * back to comparing the instants.
     */
    @ColumnInfo(name = "cached_times") val cachedTimes: String? = null,
    /**
     * Proton's ORGANIZER line as its stored signed part last had it (the download's copy, or the line the last
     * upload wrote): empty when Proton's event has no ORGANIZER, null on rows synced before this existed ("not
     * known"). The upload keeps Proton's line when the organiser is unchanged, and writes an ORGANIZER for an
     * event without guests only when Proton's copy has one (CalendarSyncAdapter.resolveOrganizer).
     */
    @ColumnInfo(name = "cached_organizer_line") val cachedOrganizerLine: String? = null,
    /**
     * Proton's SharedEventID for the event (the X-PM-SHARED-EVENT-ID its invitations carry), so the cancellation
     * sent after a deletion on the phone can name it as Proton's own clients do. Null when not known.
     */
    @ColumnInfo(name = "cached_shared_event_id") val cachedSharedEventId: String? = null,
    /**
     * Proton's ModifyTime for the event as the mapping last saw it (download, upload answer, or an unchanged event
     * passing the gate). Only the windowed fetch's MetaDataOnly listing reads it, as that listing carries ModifyTime
     * alone; [lastModified] stays the LastEditTime stamp everything else compares. Null when not seen yet.
     */
    @ColumnInfo(name = "cached_modify_time") val cachedModifyTime: Long? = null,
    /**
     * The properties of Proton's stored signed part (SharedEventContent type 2) that the upload does not write itself, such
     * as a video meeting's X-PM-CONFERENCE-ID, as whole unfolded lines each with its CRLF ("" for none), so an update sends
     * them back instead of dropping them (calendar.EventCarryOver, B-011, 2.2.10). Written with [cachedEncryptedExtras] by
     * every download and upload; null on rows synced before 2.2.10 ("not known"), which makes the next update read the
     * event from Proton once instead of using the cache.
     */
    @ColumnInfo(name = "cached_signed_extras") val cachedSignedExtras: String? = null,
    /** The same for Proton's encrypted part (type 3): CREATED, a meeting's X-PM-CONFERENCE-URL, and the rest web keeps. */
    @ColumnInfo(name = "cached_encrypted_extras") val cachedEncryptedExtras: String? = null,
    /**
     * The fingerprint of the event's guests (calendar.GuestBaseline: the attendee rows' addresses other than this account's
     * own) as the phone held them right after the last sync wrote or sent the event, for an event this account organises:
     * the collision guard's baseline for a guest added or removed on the phone, which the shared fingerprint leaves out
     * (2.2.10). Null on rows synced before 2.2.10 and for events this account does not organise ("not known"): an own event's
     * guests then count as changed on the phone unless they are the ones Proton's copy lists (GuestBaseline.areProtons).
     */
    @ColumnInfo(name = "guest_fingerprint") val guestFingerprint: String? = null,
    /**
     * Set when the last upload of this member's reminders sent an empty list ("no reminders", not "the calendar's
     * defaults") and Proton has reported no list of its own for the event since (calendar.ClearedReminders, B-035, 2.2.10):
     * the download then writes no reminders where Proton's `Notifications: null` would otherwise put the calendar's
     * defaults back. Dropped once Proton reports a list of its own, an empty one included, or an upload sends anything else.
     */
    @ColumnInfo(name = "reminders_cleared", defaultValue = "0") val remindersCleared: Boolean = false,
    /**
     * This member's own part of the event as the phone and Proton last agreed on it (calendar.PersonalBaseline, 2.2.10): the
     * event's reminder rows and colour right after a sync wrote or sent them, and whether Proton's reminders were the
     * calendar's defaults then. An invitation's upload sends the personal part only for a change made on the phone since,
     * an organiser's reminders that are still the inherited defaults go up as the defaults, and the download brings a change
     * Proton made to it down while the phone's part is still this one. Null on rows synced before 2.2.10 and outside
     * Proton's Type 0 calendars ("not known"): an invitation's answer then goes alone, as before 2.2.10, and the download
     * leaves the phone's part as it is. "?" (PersonalBaseline.UNSAVED) after an organiser's upload whose personal part
     * Proton did not take: the phone's part counts as a change of its own until it goes up.
     */
    @ColumnInfo(name = "personal_baseline") val personalBaseline: String? = null,
    /**
     * The updates of this event that went to Proton and whose answer has not come back, as digests of what they carried
     * (calendar.SentUpdate, 2.2.10, round 11), written before each update's request. Proton's copy with one of them is that
     * update, not a change of somebody else's: the next sync sends the event once more instead of asking which version to
     * keep. Null once Proton acknowledged an update, and after every download write.
     */
    @ColumnInfo(name = "update_sent") val updateSent: String? = null
) {
    /**
     * Never Proton's ORGANIZER line or the carried-over properties (2.2.10, B-117), only whether they are there: the line
     * holds the organiser's name and address, the properties a meeting's link and whatever else Proton's parts keep. Nor
     * the guests' fingerprint: a hash of their addresses alone, so hashing a candidate address finds a guest of an event
     * with one. The shared fingerprint covers the times and every shared column, and stays.
     */
    override fun toString(): String =
        "CalendarEventSyncEntity(accountName=$accountName, protonCalendarId=$protonCalendarId, " +
            "protonEventId=$protonEventId, androidEventId=$androidEventId, lastModified=$lastModified, syncTag=$syncTag, " +
            "sequence=$sequence, cachedSharedKeyPacket=$cachedSharedKeyPacket, cachedDtStartLine=$cachedDtStartLine, " +
            "cachedDtEndLine=$cachedDtEndLine, cachedRrule=$cachedRrule, cachedUid=$cachedUid, " +
            "cachedIsOrganizer=$cachedIsOrganizer, cachedRecurrenceId=$cachedRecurrenceId, " +
            "sharedFingerprint=$sharedFingerprint, cachedTimes=$cachedTimes, " +
            "cachedOrganizerLine=${SecretFields.shown(cachedOrganizerLine)}, cachedSharedEventId=$cachedSharedEventId, " +
            "cachedModifyTime=$cachedModifyTime, cachedSignedExtras=${SecretFields.shown(cachedSignedExtras)}, " +
            "cachedEncryptedExtras=${SecretFields.shown(cachedEncryptedExtras)}, " +
            "guestFingerprint=${SecretFields.shown(guestFingerprint)}, remindersCleared=$remindersCleared, " +
            "personalBaseline=$personalBaseline, updateSent=${SecretFields.shown(updateSent)})"
}
