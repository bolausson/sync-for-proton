package me.proton.sync.calendar

import android.provider.CalendarContract

/**
 * What a download leaves of a row whose edit on this phone is this member's own and has not gone up yet (2.2.10, B-113).
 *
 * When Proton changed an event's shared fields while the phone's row of it has an unsent edit that left those fields as
 * they were (EventConflictGuard.Resolution.PERSONAL_ONLY), the download applies Proton's version and keeps the row dirty,
 * so the edit still goes up. The edit lives in the parts this member owns: the reminder rows, the event's colour, and
 * this account's own answer on an invitation (its attendee row). Until 2.2.10 the download kept only the dirty flag: it
 * replaced the reminder rows with Proton's, wrote Proton's colour, and rewrote every attendee row from Proton's list,
 * the user's own answer included, so the upload then sent Proton's own values back and the edit was lost on both sides
 * without a word. The one-time repair of 2.2.9 (BlankEventRepair) sends every row it reset with such an edit through this
 * path, and since 2.2.10 a reset row outside a custom range too (RepairHold).
 *
 * So with a pending personal edit the download leaves the reminder rows as they are ([keepsReminderRows]), writes no
 * colour ([writesColor]), and replaces the attendee rows of everyone but this account ([ownEmails], [othersSelection]):
 * the guests and their answers are Proton's, which an organiser's update sends back (the guests' answers are read from
 * Proton then), and this account's own rows stay as the phone has them, so its answer goes up as given, but for one the
 * organiser has overtaken by moving the event ([keepsAnswer]). The upload then
 * sends the phone's personal part as it would have without Proton's change. A change of this member's reminders on
 * Proton moves only the event's ModifyTime, not the LastEditTime the download's gate compares (measured 2026-12-07/08,
 * CalendarEventDetail.modifyTime), so the download never applied one on its own, and a pending personal edit went up
 * over it before 2.2.10 too. Since the second 2.2.10 round the adapter then gives such a row Proton's reminders or colour,
 * whichever of the two the phone did not change since the last sync (PersonalBaseline.refresh,
 * CalendarSyncAdapter.refreshPendingPersonalPart), so only the phone's own change goes up over Proton's. Pure, so it is
 * tested without a device.
 */
internal object PendingPersonalPart {

    /** Whether the download leaves an existing row's reminder rows as they are: its pending edit may be a reminder. */
    fun keepsReminderRows(preserveDirty: Boolean): Boolean = preserveDirty

    /** Whether the download writes Proton's colour into the row: not over a pending edit, which may be the colour. */
    fun writesColor(preserveDirty: Boolean): Boolean = !preserveDirty

    /**
     * This account's own addresses as attendee rows name them, lowercased: its Proton addresses, its member's address on
     * the calendar, and the account's name, which calendar apps write on the row Android makes for the calendar's owner.
     * The same set the upload reads this account's answer from (CalendarSyncAdapter.resolveOwnRsvp, ownAddresses).
     */
    fun ownEmails(userAddressEmails: Set<String>, calendarMemberEmail: String?, accountName: String): Set<String> =
        (userAddressEmails + listOfNotNull(calendarMemberEmail, accountName))
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()

    /**
     * What Proton's copy changed of an event since the last sync: nothing its guests answer for, only that its series goes on
     * [LONGER] or has [FEWER] of its old days (2.2.13), or its [TIMES].
     */
    enum class Change { NONE, LONGER, FEWER, TIMES }

    /**
     * What Proton's copy changed of an event since the last sync, by the DTSTART, DTEND and RRULE lines then and now; not known
     * is not changed. Any other rule than the old one with a later end gives other [Change.TIMES], a single meeting made a series
     * too: taken for a longer series, a "Yes" given on the phone for the one meeting went out for all of them (CAL-D-1). The same
     * for a series that had one meeting left (2.2.13, B-126).
     */
    fun changeOf(startThen: String?, endThen: String?, ruleThen: String?, startNow: String?, endNow: String?, ruleNow: String?): Change = when {
        startThen == null || startNow == null -> Change.NONE
        !isBreakingChange(startThen, endThen, ruleThen, startNow, endNow, ruleNow) -> Change.NONE
        isBreakingChange(startThen, endThen, null, startNow, endNow, null) -> Change.TIMES
        // The old rule ends sooner than the new one and is the same otherwise.
        isSameOrShortenedRecurrence(ruleNow, ruleThen, startNow) -> if (isSingleOccurrence(ruleThen, startThen)) Change.TIMES else Change.LONGER
        occurrencesAmong(ruleThen, ruleNow, startNow) -> Change.FEWER
        else -> Change.TIMES
    }

    /**
     * Whether a download leaves this account's own answer as the phone has it, over a pending personal edit. Not one given for
     * other times than the event's now ([change]): kept, a "Yes" to the old time went to the organiser for the new one, and the
     * phone never asked again (review finding K3-1). [answerAlone]: the pending edit is the answer and nothing else, neither a
     * reminder nor the colour (PersonalBaseline). Without that the answer in the row can be older than Proton's, which the guest
     * may have given for the new time elsewhere, in Proton Mail say, and went over it (CAL-C-1). An answer just given on the
     * phone goes up as before, but for one to a time that is over where Proton has none ([protonsAnswer], as the phone writes
     * it): the organiser asked again.
     *
     * Since 2.2.13 (B-126) by the answer both sides last had, where the record has it ([recorded], PersonalBaseline.recordedAnswer;
     * [given]: whether the phone's is another one, answerGiven). Only such a one was given on the phone. One that is not gives way
     * whatever else was changed: a colour taken off, or a reminder changed and set back, looked like an answer. One that is goes up
     * whatever was changed beside it, for a series that goes on longer or has lost some of its days; for other times only while Proton
     * still has the answer of then, as another one there was given since, to the new time. Pure.
     */
    fun keepsAnswer(protonsAnswer: Int?, change: Change, answerAlone: Boolean, given: Boolean? = null, recorded: Set<Int>? = null): Boolean = when (change) {
        Change.NONE -> true
        Change.LONGER, Change.FEWER -> given ?: answerAlone
        Change.TIMES -> (given ?: answerAlone) && protonsAnswer != CalendarContract.Attendees.ATTENDEE_STATUS_INVITED &&
            (recorded == null || protonsAnswer == null || protonsAnswer in recorded)
    }

    /** Whether an attendee row's [email] is one of this account's own ([own], from [ownEmails]), in any spelling of it ([isOwnAddress]). */
    fun isOwn(email: String?, own: Set<String>): Boolean = isOwnAddress(email, own)

    /**
     * The selection that deletes the attendee rows of one event ([eventIdColumn] = the event) but this account's own:
     * rows without an address go, and a row stays when its address, lowercased by SQLite (ASCII only) or exactly as
     * written ([writtenForms]: the forms Proton's list spells them in), is one of [own]. Empty [own] deletes every row,
     * as a download always did.
     */
    fun othersSelection(
        eventIdColumn: String,
        emailColumn: String,
        eventId: Long,
        own: Set<String>,
        writtenForms: Set<String> = emptySet()
    ): Pair<String, Array<String>> {
        if (own.isEmpty()) return "$eventIdColumn = ?" to arrayOf(eventId.toString())
        val lower = own.toList()
        val exact = (own + writtenForms).toList()
        val selection = "$eventIdColumn = ? AND ($emailColumn IS NULL OR " +
            "(LOWER($emailColumn) NOT IN (${lower.joinToString(",") { "?" }}) AND " +
            "$emailColumn NOT IN (${exact.joinToString(",") { "?" }})))"
        return selection to (listOf(eventId.toString()) + lower + exact).toTypedArray()
    }
}
