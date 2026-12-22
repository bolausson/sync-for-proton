package me.proton.sync.calendar

import me.proton.sync.api.models.CalendarSettingsData
import me.proton.sync.api.models.EventNotification

/**
 * A sync's read of one calendar's settings (GET calendar/v1/{id}/settings), which hold the default reminders every event
 * without reminders of its own inherits: [settings], or null when the read failed, with Proton's status ([httpCode]) or
 * the request's exception ([cause]) for the reason.
 */
internal class CalendarSettingsRead(
    val settings: CalendarSettingsData?,
    val httpCode: Int? = null,
    val cause: Throwable? = null
) {
    val known: Boolean get() = settings != null

    /** Whether the read failed in a way that passes: no answer, too many requests, a fault of Proton's. */
    val failedForNow: Boolean get() = !known && (cause != null || httpCode == 429 || (httpCode ?: 0) >= 500)
}

/**
 * What a sync does when it could not read a calendar's default reminders (B-012, 2.2.10): unknown is not empty.
 *
 * Until 2.2.10 a failed read counted as "this calendar has no default reminders". On upload an event that inherited the
 * defaults then went up with its reminders pinned (the phone's rows equal the defaults, and with no defaults to compare
 * they were sent as the event's own list), so later changes of the calendar's defaults stopped reaching it: a quiet
 * change to the user's Proton data. An event whose reminders the user had removed went up as "inherit the defaults"
 * instead, and the defaults came back. On download an inheriting event that Proton changed lost its reminder rows until
 * a later sync backfilled them, which is when alarms are missed.
 *
 * Now the upload holds the calendar's new and changed events until the settings are read ([holdsUpload]): neither
 * choice can be made without them, and Proton's own Android calendar does not use a calendar whose settings it could
 * not read either (CalendarsRepositoryImpl.fetchCalendars). The rows stay dirty, the run fails with the reason
 * ([uploadHeldReason]), and the next sync, which reads the settings again, sends them. Deletions are sent as before:
 * they carry no reminders. The download leaves an event that inherits the defaults as it is on the phone, new or
 * changed ([leavesEvent]): its mapping is not touched, so the next download applies it whole, the defaults included, on
 * every fetch path (the windowed listing sees its stored modify time behind Proton's, or no mapping at all). Writing
 * such an event with its old reminder rows and recording it as applied would keep those rows for good: an event whose
 * own reminders Proton had switched to the defaults would show its old ones, a new one none on the windowed path, and a
 * later edit on the phone would pin them on Proton. The run fails once per calendar with the reason
 * ([downloadHeldReason]) and the calendar's cursor is not saved ([retriesDownload]). An event the phone has an unsent
 * edit of goes through the collision guard as always; its reminder rows are the user's then (PendingPersonalPart),
 * whatever the defaults are. Pure, so it is tested without a device.
 */
internal object DefaultReminders {

    /** Whether the upload holds a calendar's new and changed events: its default reminders could not be read. */
    fun holdsUpload(read: CalendarSettingsRead?): Boolean = read?.known != true

    /**
     * The reason a run gives when it held a calendar's events ([holdsUpload]). It names neither the calendar nor an event;
     * Proton's status picks the text the user sees (SyncNotificationHelper.friendlyMessageRes), and a request that threw
     * adds its network cause where it is recorded (NetworkCause.describe).
     */
    fun uploadHeldReason(httpCode: Int?): String =
        "The default reminders of one calendar could not be read, so its new and changed events were not uploaded yet" +
            (httpCode?.let { ": HTTP $it" } ?: "")

    /**
     * Whether the download leaves a new or changed event as it is: it has no reminders of its own on Proton
     * ([eventNotifications] null: it inherits the calendar's defaults) and the defaults could not be read. An event with
     * its own list, an empty one included, is written as Proton has it.
     */
    fun leavesEvent(eventNotifications: List<EventNotification>?, settingsKnown: Boolean): Boolean =
        eventNotifications == null && !settingsKnown

    /** The reason a run gives when its download left a calendar's events ([leavesEvent]), as [uploadHeldReason] does. */
    fun downloadHeldReason(httpCode: Int?): String =
        "The default reminders of one calendar could not be read, so its new and changed events were not downloaded yet" +
            (httpCode?.let { ": HTTP $it" } ?: "")

    /** Whether a calendar's download keeps its cursor unsaved: its defaults were unknown, so the next sync looks again. */
    fun retriesDownload(settingsKnown: Boolean): Boolean = !settingsKnown
}
