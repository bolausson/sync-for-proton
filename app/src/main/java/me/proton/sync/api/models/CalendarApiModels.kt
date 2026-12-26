/**
 * Proton Calendar API data models.
 *
 * ## Event Content Arrays (Proton's 4-part event model, as measured against its API)
 * - **SharedEventContent**: type-2 (signed: DTSTART, DTEND, RRULE, ORGANIZER, SEQUENCE)
 *                          + type-3 (encrypted: SUMMARY, DESCRIPTION, LOCATION)
 * - **CalendarEventContent**: type-2 (signed: STATUS, TRANSP, EXDATE)
 * - **AttendeesEventContent**: type-3 (encrypted: ATTENDEE with x-pm-token)
 * - **PersonalEvents**: Notifications API field (not iCal VALARM)
 *
 * ## Encryption Model
 * - Creates: generate fresh SharedKeyPacket (PKESK), split type-3 into DataPacket (SEIPD)
 * - Updates: recover session key from existing SharedKeyPacket, do NOT send new KeyPacket
 * - AttendeesEventContent reuses the shared session key (same PKESK)
 */
package me.proton.sync.api.models

import com.google.gson.TypeAdapter
import com.google.gson.annotations.JsonAdapter
import com.google.gson.annotations.SerializedName
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter
import me.proton.sync.SecretFields

data class CalendarListResponse(
    @SerializedName("Code") val code: Int,
    @SerializedName("Calendars") val calendars: List<CalendarInfo>
)

data class CalendarInfo(
    @SerializedName("ID") val id: String,
    @SerializedName("Name") val name: String?,
    @SerializedName("Description") val description: String?,
    @SerializedName("Color") val color: String?,
    @SerializedName("Display") val display: Int,
    @SerializedName("Type") val type: Int,
    @SerializedName("Flags") val flags: Int,
    @SerializedName("Members") val members: List<CalendarMember>?
) {
    /** Never the calendar's name or description, which the user chose (2.2.10, B-117); each member hides its own. */
    override fun toString(): String =
        "CalendarInfo(id=$id, name=${SecretFields.shown(name)}, description=${SecretFields.shown(description)}, " +
            "color=$color, display=$display, type=$type, flags=$flags, members=$members)"
}

data class CalendarMember(
    @SerializedName("ID") val id: String,
    @SerializedName("Email") val email: String,
    @SerializedName("Permissions") val permissions: Int,
    @SerializedName("AddressID") val addressId: String,
    @SerializedName("CalendarID") val calendarId: String,
    @SerializedName("Color") val color: String?,
    @SerializedName("Display") val display: Int?,
    /**
     * This member's calendar flags (WebClients CALENDAR_FLAGS: ACTIVE 1, UPDATE_PASSPHRASE 2, RESET_NEEDED 4,
     * INCOMPLETE_SETUP 8, LOST_ACCESS 16, SELF_DISABLED 32, SUPER_OWNER_DISABLED 64). Proton keeps them on the
     * member, and web's getVisualCalendar copies them from the first own member; [CalendarInfo.flags] is a
     * calendar-level field the list does not carry. Nullable on purpose: Gson leaves a missing non-null Int at 0,
     * which reads as "inactive", and web counts a missing value as active (getIsCalendarProbablyActive).
     */
    @SerializedName("Flags") val flags: Int? = null,
    /** This member's sort position for the calendar (lowest first, WebClients sortCalendars). Null when absent. */
    @SerializedName("Priority") val priority: Int? = null,
    /**
     * The member's own name for the calendar, which Proton web shows (getVisualCalendar copies it from the first own
     * member). Read only as a late fallback of DefaultCalendarChoices.nameOf, which skips a blank one. Null when absent.
     */
    @SerializedName("Name") val name: String? = null
) {
    /** Never the member's address or its name for the calendar, only whether they are there (2.2.10, B-117). */
    override fun toString(): String =
        "CalendarMember(id=$id, email=${SecretFields.shown(email)}, permissions=$permissions, addressId=$addressId, " +
            "calendarId=$calendarId, color=$color, display=$display, flags=$flags, priority=$priority, " +
            "name=${SecretFields.shown(name)})"
}

data class CalendarEventListResponse(
    @SerializedName("Code") val code: Int,
    @SerializedName("Events") val events: List<CalendarEventDetail>,
    /** 1 when another page follows (2.2.10: a page can be short and still have more, calendar.EventListPaging). */
    @SerializedName("More") val more: Int? = null
)

/** One page of a calendar's changes (ProtonApiClient.getCalendarModelEvents). Its other lists (keys, members, alarms, ...) are not read. */
data class CalendarModelEventsResponse(
    @SerializedName("CalendarModelEventID") val next: String?,
    /** Not 0: load everything anew. */
    @SerializedName("Refresh") val refresh: Int = 0,
    /** 1: another page follows, from [next] on. */
    @SerializedName("More") val more: Int = 0,
    @SerializedName("CalendarEvents") val events: List<CalendarModelEvent>?,
    /** The calendar's settings, its default reminders among them, when they changed; no event that uses them is named for it. */
    @SerializedName("CalendarSettings") val settings: List<Any>? = null
)

/** One changed event: [action] 0 deleted, 1 made, 2 changed. */
data class CalendarModelEvent(
    @SerializedName("ID") val id: String?,
    @SerializedName("Action") val action: Int = 0
)

data class CalendarEventDetailResponse(
    @SerializedName("Code") val code: Int,
    @SerializedName("Event") val event: CalendarEventDetail?
)

data class CalendarEventDetail(
    @SerializedName("ID") val id: String,
    @SerializedName("CalendarID") val calendarId: String,
    @SerializedName("CalendarKeyPacket") val calendarKeyPacket: String?,
    @SerializedName("CreateTime") val createTime: Long,
    /**
     * When the event's shared part last changed on Proton, read through [changeTime]. Only in full event payloads: a
     * MetaDataOnly listing carries [modifyTime] alone (B-099).
     */
    @SerializedName("LastEditTime") val lastEditTime: Long,
    @SerializedName("StartTime") val startTime: Long,
    @SerializedName("EndTime") val endTime: Long,
    @SerializedName("FullDay") val fullDay: Int,
    @SerializedName("UID") val uid: String,
    @SerializedName("IsOrganizer") val isOrganizer: Int,
    @SerializedName("IsProtonProtonInvite") val isProtonProtonInvite: Int?,
    @SerializedName("AddressKeyPacket") val addressKeyPacket: String?,
    @SerializedName("AddressID") val addressId: String?,
    @SerializedName("SharedKeyPacket") val sharedKeyPacket: String?,
    @SerializedName("SharedEvents") val sharedEvents: List<EventPart>,
    @SerializedName("CalendarEvents") val calendarEvents: List<EventPart>,
    @SerializedName("PersonalEvents") val personalEvents: List<EventPart>?,
    @SerializedName("AttendeesEvents") val attendeesEvents: List<EventPart>?,
    /**
     * DEPRECATED by Proton in favour of [attendeesInfo]. Their own Android client annotates this
     * field `// deprecated in favor of attendeesInfo` (CalendarsApiImpl.EventResponse, v2.29.0).
     * Still populated today, but read [effectiveAttendees] instead of this so we keep working when
     * it stops being sent.
     */
    @SerializedName("Attendees") val attendees: List<EventAttendee>?,
    /** The current location of the cleartext attendee list. May be truncated, see [AttendeesInfo]. */
    @SerializedName("AttendeesInfo") val attendeesInfo: AttendeesInfo? = null,
    /**
     * The event's last change of any kind on Proton, as Proton's web client (since 2020) and its Android calendar read
     * it. Measured 2026-12-07/08: a MetaDataOnly listing carries only this (no LastEditTime), and a full payload carries
     * both, this one equal or later: a guest's answer or a member's own reminders move it, LastEditTime not. So it is
     * not the stamp of the unchanged gate (a guest's answer would make every local edit a collision); the windowed
     * listing compares it with its own stamp (CalendarEventSyncEntity.cachedModifyTime, listingSaysChanged).
     */
    @SerializedName("ModifyTime") val modifyTime: Long = 0,
    // Per-event colour, one of Proton's 20 accent hexes ("#RRGGBB") or null for "no
    // per-event colour" (the normal case — the event then inherits the calendar colour).
    // This is an API field: it is NOT carried inside the encrypted iCal, so it can only be
    // read from here. Matches WebClients CalendarEventSharedData.Color.
    @SerializedName("Color") val color: String? = null,
    /**
     * This member's reminders, CLEARTEXT and API-only.
     *
     * These are NOT rendered into VALARMs. Proton's own client labels this field
     * `// notifications that used to be in the PersonalEventContent`, i.e. they were moved OUT of
     * the encrypted part at some point, which is why `PersonalEvents` comes back empty even for
     * events that clearly have reminders (measured: 40 such events, `personalParts=0` on all).
     * Shape is identical to our upload-side [EventNotification]: Type + Trigger.
     */
    @SerializedName("Notifications") val notifications: List<EventNotification>? = null,
    /**
     * The ID the organiser's and every guest's copy of this event share. Invitations carry it
     * (X-PM-SHARED-EVENT-ID), so Proton Mail can link a guest's answer to this event.
     */
    @SerializedName("SharedEventID") val sharedEventId: String? = null,
    /**
     * Whether a changed occurrence is one only its organiser has: JSON true or false in both of Proton's clients
     * (IsPersonalSingleEdit). Any, not Boolean, so that another form of it never keeps an event from being read; asked through
     * calendar.DeletedSeries.organizersOwn (2.2.10, round 12).
     */
    @SerializedName("IsPersonalSingleEdit") val isPersonalSingleEdit: Any? = null
) {
    /** The packet with the key the event is read with, as Proton's web takes it (deserialize.ts, readSessionKeys); an edit goes up under the same one (2.2.12). */
    val readKeyPacket: String?
        get() = addressKeyPacket ?: sharedKeyPacket

    /**
     * The cleartext attendee list, preferring the current field and falling back to the deprecated
     * one. Cleartext means it survives a failed decrypt of the AttendeesEvents part, which is what
     * makes it usable as the "does this event really have guests" oracle in CalendarMapper.
     */
    val effectiveAttendees: List<EventAttendee>?
        get() = attendeesInfo?.attendees ?: attendees

    /**
     * The stamp of the unchanged gate and of the mapping (CalendarEventSyncEntity.lastModified): LastEditTime, else
     * ModifyTime should Proton stop sending the older name in full payloads. 0 means neither came, which every reader
     * takes as changed. The windowed fetch's MetaDataOnly listing has no LastEditTime and goes by listingSaysChanged.
     */
    val changeTime: Long
        get() = if (lastEditTime > 0) lastEditTime else modifyTime
}

/**
 * Proton's current wrapper for the cleartext attendee list.
 *
 * [moreAttendees] is 1 when the server truncated the list (WebClients
 * `ATTENDEE_MORE_ATTENDEES`: NO = 0, YES = 1), so a non-empty list is proof that guests EXIST but
 * an absent name is NOT proof that person is not invited. Fine for the existence check; treat the
 * per-attendee RSVP map as best-effort on large events.
 */
data class AttendeesInfo(
    @SerializedName("Attendees") val attendees: List<EventAttendee>? = null,
    @SerializedName("MoreAttendees") val moreAttendees: Int? = null
)

data class EventPart(
    @SerializedName("Type") val type: Int,
    @SerializedName("Data") val data: String,
    @SerializedName("Signature") val signature: String?,
    @SerializedName("MemberID") val memberId: String?,
    @SerializedName("Author") val author: String?
) {
    /**
     * The part's type and member, the rest only as there or not (2.2.10, B-117): a signed part is the event's iCal in
     * plain text, its organiser's address included, and [author] is the address of whoever wrote the part.
     */
    override fun toString(): String =
        "EventPart(type=$type, data=${SecretFields.shown(data)}, signature=${SecretFields.shown(signature)}, " +
            "memberId=$memberId, author=${SecretFields.shown(author)})"
}

data class EventAttendee(
    @SerializedName("ID") val id: String,
    @SerializedName("Token") val token: String,
    @SerializedName("Status") val status: Int,
    @SerializedName("Permissions") val permissions: Int?,
    /** The note the guest gave with their answer, if any. */
    @SerializedName("Comment") val comment: AttendeeComment? = null,
    /**
     * When the answer was given, in seconds, as whoever stored it says (WebClients Attendee.UpdateTime); null or 0 without
     * one. A copy already open elsewhere takes another answer only with a later time (calendar.answerTime, 2.2.10).
     */
    @SerializedName("UpdateTime") val updateTime: Long? = null
)

/** A guest's note with their answer (WebClients AttendeeComment): [type] 0 is cleartext, 1 encrypted and signed. */
data class AttendeeComment(
    @SerializedName("Message") val message: String,
    @SerializedName("Type") val type: Int
) {
    /** Never the guest's note, only whether there is one (2.2.10, B-117). */
    override fun toString(): String = "AttendeeComment(message=${SecretFields.shown(message)}, type=$type)"
}

/**
 * Response of `GET calendar/v1/{calendarId}/events/{eventId}/attendees?Page=N`: the guests past the
 * first page, which comes with the event when its [AttendeesInfo.moreAttendees] is 1.
 */
data class CalendarEventAttendeesResponse(
    @SerializedName("Code") val code: Int? = null,
    @SerializedName("Attendees") val attendees: List<EventAttendee>? = null,
    @SerializedName("MoreAttendees") val moreAttendees: Int? = null
)

data class CalendarKeyResponse(
    @SerializedName("Code") val code: Int,
    @SerializedName("Keys") val keys: List<CalendarKey>
)

data class CalendarKey(
    @SerializedName("ID") val id: String,
    @SerializedName("CalendarID") val calendarId: String,
    @SerializedName("PrivateKey") val privateKey: String,
    @SerializedName("PassphraseID") val passphraseId: String,
    @SerializedName("Flags") val flags: Int
) {
    /** Never the armored key, only whether there is one (2.2.10, review finding SH-3; as UserKey hides its own). */
    override fun toString(): String =
        "CalendarKey(id=$id, calendarId=$calendarId, privateKey=${SecretFields.shown(privateKey)}, " +
            "passphraseId=$passphraseId, flags=$flags)"
}

/** Each key as one of [calendarId], the calendar they were asked for, whatever calendar the answer names in it: its refusal counts for that one (2.2.12, B-028). */
internal fun List<CalendarKey>.askedFor(calendarId: String): List<CalendarKey> = map { key ->
    // One that came without a part of it (Gson leaves that null) stays as it is: nothing opens it.
    @Suppress("SENSELESS_COMPARISON")
    val whole = key.id != null && key.privateKey != null && key.passphraseId != null
    if (!whole || key.calendarId == calendarId) key else key.copy(calendarId = calendarId)
}

data class CalendarPassphraseResponse(
    @SerializedName("Code") val code: Int,
    @SerializedName("Passphrases") val passphrases: List<CalendarPassphrase>?,
    @SerializedName("Passphrase") val passphrase: CalendarPassphrase?
) {
    fun getAllPassphrases(): List<CalendarPassphrase> {
        // API may return "Passphrase" (singular) or "Passphrases" (plural)
        val result = mutableListOf<CalendarPassphrase>()
        passphrases?.let { result.addAll(it) }
        passphrase?.let { result.add(it) }
        return result
    }
}

data class CalendarPassphrase(
    @SerializedName("ID") val id: String,
    @SerializedName("Flags") val flags: Int,
    @SerializedName("MemberPassphrases") val memberPassphrases: List<MemberPassphrase>
)

data class MemberPassphrase(
    @SerializedName("MemberID") val memberId: String,
    @SerializedName("Passphrase") val passphrase: String,
    @SerializedName("Signature") val signature: String
)

data class CalendarEventSyncRequest(
    @SerializedName("MemberID") val memberId: String,
    @SerializedName("Events") val events: List<CalendarEventSyncOperation>
)

data class CalendarEventSyncOperation(
    @SerializedName("ID") val id: String? = null,
    // A delete operation has ONLY an ID field, a DeletionReason, and NO "Event" field.
    // A create/update includes an "Event" field with the encrypted event data.
    @SerializedName("Event") val event: CalendarEventSyncData? = null,
    // For creates: wrap in Overwrite flag (0=error on UID conflict, 1=overwrite)
    @SerializedName("Overwrite") val overwrite: Int? = null,
    // For deletes: 0=NORMAL, 1=CHANGE_CALENDAR
    @SerializedName("DeletionReason") val deletionReason: Int? = null
)

/**
 * The "Event" payload for create/update sync operations.
 * Contains the encrypted event parts split into KeyPacket + SharedEvents.
 */
data class CalendarEventSyncData(
    @SerializedName("SharedKeyPacket") val sharedKeyPacket: String? = null,
    @SerializedName("SharedEventContent") val sharedEventContent: List<EventPart>? = null,
    @SerializedName("CalendarKeyPacket") val calendarKeyPacket: String? = null,
    @SerializedName("CalendarEventContent") val calendarEventContent: List<EventPart>? = null,
    @SerializedName("AttendeesEventContent") val attendeesEventContent: List<EventPart>? = null,
    @SerializedName("Attendees") val attendees: List<SyncAttendee>? = null,
    @SerializedName("Permissions") val permissions: Int = 1,
    @SerializedName("IsOrganizer") val isOrganizer: Int = 1,
    @SerializedName("IsPersonalSingleEdit") val isPersonalSingleEdit: Boolean = false,
    @SerializedName("Notifications") val notifications: List<EventNotification>? = null,
    @SerializedName("Color") val color: String? = null,
    @SerializedName("AddedProtonAttendees") val addedProtonAttendees: List<ProtonAttendeeKeyPacket>? = null,
    @SerializedName("RemovedAttendeeAddresses") val removedAttendeeAddresses: List<String>? = null
) {
    /** The removed guests only as a count, never their addresses (2.2.10, B-117); the parts and guests hide their own. */
    override fun toString(): String =
        "CalendarEventSyncData(sharedKeyPacket=$sharedKeyPacket, sharedEventContent=$sharedEventContent, " +
            "calendarKeyPacket=$calendarKeyPacket, calendarEventContent=$calendarEventContent, " +
            "attendeesEventContent=$attendeesEventContent, attendees=$attendees, permissions=$permissions, " +
            "isOrganizer=$isOrganizer, isPersonalSingleEdit=$isPersonalSingleEdit, notifications=$notifications, " +
            "color=$color, addedProtonAttendees=$addedProtonAttendees, " +
            "removedAttendeeAddresses=${removedAttendeeAddresses?.size})"
}

data class ProtonAttendeeKeyPacket(
    @SerializedName("Email") val email: String,
    @SerializedName("AddressKeyPacket") val addressKeyPacket: String
) {
    /** Never the guest's address (2.2.10, B-117). */
    override fun toString(): String =
        "ProtonAttendeeKeyPacket(email=${SecretFields.shown(email)}, addressKeyPacket=$addressKeyPacket)"
}

data class SyncAttendee(
    @SerializedName("Token") val token: String,
    @SerializedName("Status") val status: Int,  // 0=NEEDS_ACTION, 1=TENTATIVE, 2=DECLINED, 3=ACCEPTED
    /** An object, not text. Left out (null), as Proton's Android client always does. */
    @SerializedName("Comment") val comment: AttendeeComment? = null
)

/**
 * Response of `GET settings/calendar`, the account's calendar settings
 * (`{"Code":1000,"CalendarUserSettings":{"DefaultCalendarID":"<id>"|null,...}}`; WebClients
 * getCalendarUserSettings, Proton's Android calendar SettingsApiImpl). Only the default calendar is used, to mark
 * the phone's primary calendar (PrimaryCalendarChooser). Also the answer of `PUT settings/calendar`, from which
 * DefaultCalendarService.save reads Code and the echoed DefaultCalendarID.
 */
data class CalendarUserSettingsResponse(
    @SerializedName("Code") val code: Int? = null,
    @SerializedName("CalendarUserSettings") val settings: CalendarUserSettings? = null
)

/**
 * Body of `PUT settings/calendar` as both Proton clients send it to set the default calendar: DefaultCalendarID
 * alone (Proton takes a partial body). The one field is non-null, so Gson writes exactly `{"DefaultCalendarID":"<id>"}`.
 */
data class UpdateCalendarUserSettingsRequest(
    @SerializedName("DefaultCalendarID") val defaultCalendarId: String
)

/**
 * The part of the calendar settings this app reads. [defaultCalendarId] is null when it is not set, which Proton
 * still sends for old accounts (Proton's Android calendar, CalendarUserSettingsEntity), and when the field is
 * absent; both clients then fall back to the first own calendar.
 */
data class CalendarUserSettings(
    @SerializedName("DefaultCalendarID") val defaultCalendarId: String? = null
)

/** Response of `GET calendar/v1/{calendarId}/settings`. */
data class CalendarSettingsResponse(
    @SerializedName("Code") val code: Int,
    @SerializedName("CalendarSettings") val calendarSettings: CalendarSettingsData?
)

/**
 * A calendar's per-member defaults.
 *
 * [defaultPartDayNotifications] and [defaultFullDayNotifications] are the reminders an event gets
 * when it has NO per-event `Notifications` of its own, which is the overwhelmingly common case:
 * on a real account, only a few percent of events carried their own. Proton's editor shows these
 * defaults on such events, so a client that ignores them shows no reminders where Proton shows two.
 *
 * Full-day and part-day have separate lists because their triggers mean different things: a
 * part-day default is typically "-PT15M" (before the start), a full-day one "PT12H" (noon on the
 * day, since the event starts at midnight).
 */
data class CalendarSettingsData(
    @SerializedName("DefaultEventDuration") val defaultEventDuration: Int? = null,
    @SerializedName("DefaultPartDayNotifications") val defaultPartDayNotifications: List<EventNotification>? = null,
    @SerializedName("DefaultFullDayNotifications") val defaultFullDayNotifications: List<EventNotification>? = null
)

/**
 * Body for `PUT calendar/v1/{calendarId}/events/{eventId}/personal`.
 *
 * Both fields are this member's own data. A null [notifications] means "no reminders of its own", i.e. fall back to the
 * calendar's defaults, and it always goes, null included ([Json], 2.2.10, the second round's review, F2): Proton's web
 * sends `Notifications: null` for the defaults (getUpdatePersonalEventPayload) and Proton's Android calendar always writes
 * the field (UpdateEventPersonalPartApiRequest has no default for it), while Gson's default leaves a null field out, and how
 * Proton reads a body without the field was never measured. A null [color] is left out, as before, so a row without a
 * colour never clears the one Proton holds.
 */
@JsonAdapter(UpdateEventPersonalPartRequest.Json::class)
data class UpdateEventPersonalPartRequest(
    @SerializedName("Notifications") val notifications: List<EventNotification>? = null,
    @SerializedName("Color") val color: String? = null
) {
    /**
     * Writes the body as Proton's clients send it: `Notifications` always (an explicit null for the calendar's defaults,
     * which the writer's own setting would drop), `Color` only when set. Request body only; never read.
     */
    class Json : TypeAdapter<UpdateEventPersonalPartRequest>() {
        override fun write(out: JsonWriter, value: UpdateEventPersonalPartRequest?) {
            if (value == null) {
                out.nullValue()
                return
            }
            out.beginObject()
            out.name("Notifications")
            val notifications = value.notifications
            if (notifications == null) {
                val serializeNulls = out.serializeNulls
                out.serializeNulls = true
                out.nullValue()
                out.serializeNulls = serializeNulls
            } else {
                out.beginArray()
                for (n in notifications) {
                    out.beginObject().name("Type").value(n.type.toLong()).name("Trigger").value(n.trigger).endObject()
                }
                out.endArray()
            }
            value.color?.let { out.name("Color").value(it) }
            out.endObject()
        }

        override fun read(reader: JsonReader): UpdateEventPersonalPartRequest =
            throw UnsupportedOperationException("UpdateEventPersonalPartRequest is a request body only")
    }
}

data class EventNotification(
    @SerializedName("Type") val type: Int,  // 0=EMAIL, 1=DEVICE
    @SerializedName("Trigger") val trigger: String  // e.g. "-PT15M"
)

/** The body of `PUT .../events/{id}/upgrade` ([me.proton.sync.api.ProtonApiClient.upgradeEvent]): a base64 key packet. */
data class UpgradeEventRequest(@SerializedName("SharedKeyPacket") val sharedKeyPacket: String)
