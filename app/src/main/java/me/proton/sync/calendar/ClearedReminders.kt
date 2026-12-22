package me.proton.sync.calendar

import me.proton.sync.api.models.EventNotification

/**
 * Removing every reminder from an event sticks (B-035, 2.2.10).
 *
 * Proton keeps a member's reminders per event in the cleartext `Notifications` field, in three states its clients tell
 * apart: null is "no reminders of its own, the calendar's defaults apply", an empty list is "no reminders", a list is
 * exactly those. Proton's web reads them so (packages/calendar/deserialize.ts readCalendarAlarms: hasDefaultNotifications
 * is !Notifications) and writes them so (getUpdatePersonalEventPayload: null for the defaults, the event's alarms
 * otherwise, an empty list when it drops them; formatData: notificationsPart || null), and Proton's Android calendar the
 * same (Event.notifications: null takes the calendar's defaults). The app sends the same: an empty list when the phone's
 * event has no reminder rows and the calendar has defaults, null when its rows are the defaults
 * (CalendarSyncAdapter.buildIcalParts).
 *
 * On 2026-07-26 Proton's events feed reported such an event as `Notifications: null` afterwards, which reads as "the
 * defaults": the download put them back on the phone (the reminder backfill of an unchanged event, or a re-apply) and
 * the next upload sent them to Proton too. That was measured while the app still pushed the personal part BEFORE its event
 * update, and an update without Notifications sets them back to null (measured 2026-09-16, fixed in 1.10.58), so the
 * null may have been that reset; either way the download cannot tell such a null from an event that inherits the
 * defaults.
 *
 * So the event's mapping keeps a mark (CalendarEventSyncEntity.remindersCleared): set when an upload of this member's
 * reminders that Proton took sent the empty list, or when the row was settled without Proton taking it while the phone
 * holds none ([afterUpload]). While it is set, Proton's null means "no reminders" to
 * the download ([effective]). It goes when Proton reports a list of its own for the event ([keptAfterDownload]): reminders
 * set on another client, or the empty list itself, which then says the same as the mark and makes a later null mean the
 * defaults again, as Proton's clients read it. An upload that sends anything else drops it too. Known limit: while
 * Proton keeps answering null, a member who chooses the calendar's defaults again on another client is not told apart
 * from the cleared state, and the phone keeps no reminders until the event has a list of its own. Pure, so it is tested
 * without a device.
 */
internal object ClearedReminders {

    /**
     * The reminders the download writes for an event: Proton's own list ([protonList]), else none while the mark is set
     * ([cleared]), else the calendar's [defaults] (null when the calendar has none or they are not known).
     */
    fun effective(
        protonList: List<EventNotification>?,
        cleared: Boolean,
        defaults: List<EventNotification>?
    ): List<EventNotification>? = protonList ?: if (cleared) emptyList() else defaults

    /** Whether the mark stays after a download saw [protonList] for the event: only while Proton reports no list of its own. */
    fun keptAfterDownload(cleared: Boolean, protonList: List<EventNotification>?): Boolean = cleared && protonList == null

    /**
     * The mark after an upload of this member's reminders: [sent] is what went up (null for the calendar's defaults, the
     * empty list for none), [saved] whether Proton took it. One Proton did not take changes nothing ([before] stays) while
     * the row stays dirty for another try; once the row is settled without it ([settled]), the mark follows what the phone
     * holds ([sent]), as the user was told they apply on this phone for now (the second round's review, F3): Proton's null
     * is then the reset of the update before it, or its old state, not this member's choice, and taking it for the
     * calendar's defaults put them back on the row.
     */
    fun afterUpload(before: Boolean, sent: List<EventNotification>?, saved: Boolean, settled: Boolean): Boolean =
        if (!saved && !settled) before else sent != null && sent.isEmpty()

    /** A reminder list in a log line: "defaults" for null (none of its own), else how many ("0" for none at all). */
    fun logForm(list: List<*>?): String = list?.size?.toString() ?: "defaults"
}
