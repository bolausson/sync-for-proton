package me.proton.sync.calendar

import me.proton.sync.api.models.CalendarEventDetail
import me.proton.sync.api.models.CalendarMember
import me.proton.sync.api.models.EventNotification

/**
 * What an invitation's upload sends of this member's own part (2.2.10, found in the first round's work on the calendar
 * uploads). Until 2.2.10 an event the user was invited to sent the answer alone (CalendarSyncAdapter.uploadAttendeeRsvp)
 * and returned before the personal part, so a reminder or colour set on the phone never reached Proton.
 *
 * The first 2.2.10 round sent the personal part with every answer, built from the phone's reminder rows and colour. The
 * phone's copy is not kept current: a change of them on Proton web or Proton's apps moves only the event's ModifyTime, so
 * the download did not apply it, and an answer given on the phone replaced the newer reminders and colour on Proton with the
 * phone's old ones (the second round's review, F1). Proton's own clients send the personal part with an answer only when
 * they mean to change it (web getChangePartstatActions, getAutoUpdatePersonalPartOperation; Proton's Android calendar,
 * UpdateParticipationStatusUseCase: "if null, we don't update personal part"), and from their own copy, which is Proton's.
 *
 * So the personal part goes only for a change made on the phone since the last sync ([plan], PersonalBaseline): what the
 * phone changed (its reminders, its colour) as the phone has it, and what it did not as Proton holds it now (the GET the
 * answer reads its attendee from). Nothing goes while that is not known (rows synced before 2.2.10, no copy from Proton):
 * the answer then goes alone, as before 2.2.10. A colour gone from the row is no change (PersonalBaseline.colorEdited), so
 * Proton's is never cleared for it, and a colour the download took from the invitation's own iCal COLOR never goes up as
 * this member's. A personal part Proton did not take is reported once the row is settled ([reportsUnsaved]), as an
 * organiser's update reports it, and goes again with the row's next upload, as the phone's change still differs from the
 * record. Pure, so it is tested without a device.
 */
internal object InviteePersonalPart {

    /**
     * What goes: [notifications] and [color], and which of the two are the phone's own change ([remindersFromPhone],
     * [colorFromPhone]); the other is Proton's, sent back as it is.
     */
    class Push(
        val notifications: List<EventNotification>?,
        val color: String?,
        val remindersFromPhone: Boolean,
        val colorFromPhone: Boolean
    )

    /**
     * The personal part an invitation's upload sends, or null for none (the answer goes alone): only when the phone's part
     * ([phone]) changed since the [baseline] and Proton's copy is known ([protonKnown]); then the phone's reminders
     * ([phoneNotifications], as the upload computes them) if it changed them, else Proton's ([protonNotifications]), and the
     * phone's colour ([phoneColor]) if it changed it, else Proton's ([protonColor]), as the upload sends every colour: the
     * nearest of Proton's 20 (PersonalBaseline.colorOf), which is the one Proton holds, as Proton takes no other.
     *
     * None where no key packet of the event is known ([takenOver] false, [keyPacketOf]): Proton takes this member's part only
     * where the event's key is wrapped to the calendar's (HTTP 422, Code 2000, "Missing SharedKeyPacket").
     */
    fun plan(
        baseline: String?,
        phone: PersonalBaseline.State,
        phoneNotifications: List<EventNotification>?,
        phoneColor: String?,
        protonKnown: Boolean,
        protonNotifications: List<EventNotification>?,
        protonColor: String?,
        takenOver: Boolean = true
    ): Push? {
        if (!protonKnown || !takenOver) return null
        val reminders = PersonalBaseline.remindersEdited(baseline, phone)
        val color = PersonalBaseline.colorEdited(baseline, phone)
        if (!reminders && !color) return null
        return Push(
            notifications = if (reminders) phoneNotifications else protonNotifications,
            color = if (color) phoneColor else PersonalBaseline.colorOf(protonColor),
            remindersFromPhone = reminders,
            colorFromPhone = color
        )
    }

    /**
     * What an organiser's update sends after it (2.2.12): always something, as an update without it sets this member's
     * reminders back to the calendar's defaults. [phoneNotifications] and [phoneColor] for what the phone changed since the
     * last sync ([baseline]), and Proton's own as the update has just read them ([event]) for what it did not. Through 2.2.11
     * the phone's always went: a reminder set in Proton web for an event outside a Custom range, which no download brings
     * down, was gone once its title was changed on the phone.
     *
     * All of it the phone's, as before:
     *  - where Proton's copy was not read ([event] null): the phone's record of it is current then (UpdateCache.usable);
     *  - without a usable [baseline], as nothing tells what the phone changed;
     *  - where the user chose the phone's version as a whole ([phoneWins]: "Keep mine", a Local to Remote full re-sync).
     * And a part Proton does not have while an earlier update of this phone's is [unanswered] (SentUpdate): that update may
     * have reset it, and the app may have ended before this member's part went after it. Nor reminders Proton has none of, where the
     * record is not of the calendar's defaults: versions 1.6.25 to 1.10.57 lost them there, and only the phone still has them. [cleared]: the mark of reminders this
     * member removed, for which Proton answers null (ClearedReminders).
     */
    fun ofUpdate(
        baseline: String?,
        phone: PersonalBaseline.State,
        phoneNotifications: List<EventNotification>?,
        phoneColor: String?,
        event: CalendarEventDetail?,
        cleared: Boolean,
        unanswered: Boolean,
        phoneWins: Boolean
    ): Push {
        if (event == null || phoneWins || baseline == null || baseline == PersonalBaseline.UNSAVED) {
            return Push(phoneNotifications, phoneColor, remindersFromPhone = true, colorFromPhone = true)
        }
        val reminders = PersonalBaseline.remindersEdited(baseline, phone) || (event.notifications == null && !cleared && (unanswered || (phone.reminders.isNotEmpty() && !PersonalBaseline.inherits(baseline))))
        val color = PersonalBaseline.colorEdited(baseline, phone) || (unanswered && event.color == null)
        return Push(
            notifications = if (reminders) phoneNotifications else ClearedReminders.effective(event.notifications, cleared, defaults = null),
            color = if (color) phoneColor else PersonalBaseline.colorOf(event.color),
            remindersFromPhone = reminders,
            colorFromPhone = color
        )
    }

    /**
     * The ModifyTime an organiser's update leaves on its mapping (CalendarEventSyncEntity.cachedModifyTime): the [answered]
     * one, else the [recorded]. Where a part of [push] was Proton's, the recorded one stays, or one no event has: the phone
     * may not have that part yet, and the next download that sees the event brings it down only where its ModifyTime moved
     * since (CalendarSyncAdapter.settleUnchangedPersonalPart).
     */
    fun modifyTimeAfter(push: Push, answered: Long?, recorded: Long?): Long? =
        if (push.remindersFromPhone && push.colorFromPhone) answered ?: recorded else recorded ?: 1L

    /** Where an invitation's event key is wrapped to: the [CALENDAR]'s, only an [ADDRESS] of this account, or [NONE] known. */
    enum class KeyPacket { CALENDAR, ADDRESS, NONE }

    /**
     * Which key packet an invitation has. One from another Proton account comes with an AddressKeyPacket ([address]) alone, until
     * a client of Proton's puts a SharedKeyPacket ([shared]) for the calendar there, which it does before it saves this member's
     * reminders (PUT events/{id}/upgrade, web's reencryptSharedEvent). The app does the same since 2.2.11 (B-126,
     * CalendarSyncAdapter.takeOver); 2.2.10 left such a reminder on the phone until the invitation was answered in a Proton app.
     */
    fun keyPacketOf(shared: String?, address: String?): KeyPacket = when {
        !shared.isNullOrBlank() -> KeyPacket.CALENDAR
        !address.isNullOrBlank() -> KeyPacket.ADDRESS
        else -> KeyPacket.NONE
    }

    /** Of [events], those Proton lists under a series' UID, the changed dates of [series] that are still closed to its calendar's other members ([keyPacketOf]): by their UID too, as opening one cannot be undone. */
    fun closedDates(series: CalendarEventDetail, events: List<CalendarEventDetail>): List<CalendarEventDetail> =
        events.filter { it.id != series.id && it.uid == series.uid && it.isOrganizer == 0 && keyPacketOf(it.sharedKeyPacket, it.addressKeyPacket) == KeyPacket.ADDRESS }

    /**
     * Whether invitation [event] is somebody else's, which this account cannot read yet (2.2.12): in a shared calendar an invitation from a Proton
     * account is encrypted to the address of the member it was sent to alone, until that member answers it ([keyPacketOf]). [members]: this account's own
     * entries of the calendar, as Proton lists them. Nothing is missing here then, in no client of Proton's either. False in a calendar this account owns, where an
     * invitation to any of its addresses lies, and where Proton did not say whose it is.
     */
    fun isAnotherMembers(event: CalendarEventDetail, members: List<CalendarMember>): Boolean {
        val own = members.map { it.addressId as String? }
        return event.isOrganizer == 0 && keyPacketOf(event.sharedKeyPacket, event.addressKeyPacket) == KeyPacket.ADDRESS &&
            members.isNotEmpty() && members.none { (it.permissions and OWNER_PERMISSION_BITS) != 0 } && own.none { it.isNullOrBlank() } &&
            !event.addressId.isNullOrBlank() && event.addressId !in own
    }

    /**
     * Sends this member's part ([push]: whether Proton took it) of an invitation with the key packet [packet], taken over into its
     * calendar first where that is for this account's address alone ([takeOver]). Whatever becomes of the take-over, as Proton's
     * Android calendar does (UpgradeEventUseCase): its answer can be lost, or web did it meanwhile and Proton refuses a second one,
     * and then Proton takes the part. Where it was not done Proton refuses it, which is dealt with as any other refusal.
     */
    fun send(packet: KeyPacket, takeOver: () -> Boolean, push: () -> Boolean): Boolean {
        if (packet == KeyPacket.ADDRESS) takeOver()
        return push()
    }

    /**
     * Whether a personal part Proton did not take ([saved] false) is reported: once the row is settled ([settled]: the
     * answer is not tried again). It only ever carries a change made on the phone ([plan]), never just Proton's own colour
     * sent back, so there is something to tell.
     */
    fun reportsUnsaved(saved: Boolean, settled: Boolean): Boolean = !saved && settled
}
