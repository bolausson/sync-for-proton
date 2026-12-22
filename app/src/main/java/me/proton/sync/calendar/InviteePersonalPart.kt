package me.proton.sync.calendar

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
