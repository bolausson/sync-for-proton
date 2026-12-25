package me.proton.sync.calendar

import android.content.SharedPreferences

/**
 * Settles the emails of an account whose sending is not known (UnsureEmails, 2.2.11, B-126), at the start of each upload
 * (CalendarSyncAdapter.settleUnsureEmails). Apart from the preferences everything is handed in, so it is tested without a device.
 */
internal class UnsureEmailSettle(
    private val prefs: SharedPreferences,
    private val accountName: String,
    private val now: () -> Long,
    /** The phone's row of Proton's event; null when that is gone from the phone or was never on it. */
    private val rowOf: (String) -> Long?,
    /** What Proton says of a draft; null without a connection. */
    private val ask: (String) -> UnsureEmails.Answer?,
    private val deleteDraft: (String) -> Unit,
    /** Marks a row as edited, so this run's upload mails the guests its records say an email failed to. */
    private val markEdited: (Long) -> Unit,
    /** Names the event of this email, which had its last try, in the notice of emails that could not be sent. */
    private val giveUp: (UnsureEmail) -> Unit,
    private val log: (String) -> Unit
) {

    /**
     * The guests of each email count as reached until more is known. Then, where this run may mail ([mayMail]: not a full re-sync's),
     * Proton is asked about each, the latest first, as a later one says all an earlier one to the same guests did. Returns the ones
     * the user is asked about.
     */
    fun run(mayMail: Boolean): List<UnsureEmail> {
        UnsureEmailStore.update(prefs, accountName) { all -> all.map { it.copy(looked = true) } }
        val waiting = UnsureEmailStore.read(prefs, accountName)
        // Also where the app ended before the send's own code had it so, and in a re-sync's run: that one mails for the user's edits.
        for (email in waiting.filter { !it.counted }) count(email)
        if (mayMail) for (id in waiting.sortedByDescending { it.sentAt }.map { it.draftId }) {
            // By now a later one may have ended it, or the user's answer changed it.
            val email = UnsureEmailStore.read(prefs, accountName).firstOrNull { it.draftId == id } ?: continue
            settle(email, ask(id) ?: break)
        }
        return UnsureEmailStore.read(prefs, accountName).filter { it.asked && !it.again }
    }

    private fun count(email: UnsureEmail) {
        // Also off the queue it would go from again.
        if (email.kind == UnsureEmail.CANCELLATION) unqueue(email, email.recipients) else UnsureEmailStore.countAsReached(prefs, email)
        change(email.draftId) { it.copy(counted = true) }
    }

    private fun settle(noted: UnsureEmail, answer: UnsureEmails.Answer) {
        val step = if (noted.again && answer != UnsureEmails.Answer.SENT) UnsureEmails.Step.SEND_AGAIN else UnsureEmails.next(noted, answer, now())
        if (step == UnsureEmails.Step.WAIT) return
        val email = withoutCovered(noted, answer)?.also { if (noted.again) alone(it) }
        val event = email?.eventId
        val row = event?.let(rowOf)
        // One of an event that is gone has nothing left to send or to ask: its guests were told of the end.
        val over = email == null || email.kind != UnsureEmail.CANCELLATION && row == null
        when {
            email == null || step == UnsureEmails.Step.REACHED || over && step == UnsureEmails.Step.ASK_USER -> {
                UnsureEmailStore.take(prefs, accountName, noted.draftId) ?: return
                if (answer == UnsureEmails.Answer.SENT) UnsureEmailStore.wasSent(prefs, accountName, noted)
                if (event != null && email.kind != UnsureEmail.CANCELLATION) {
                    // The dates a next email is to name wait for the last of the event's: another one may go again.
                    val others = UnsureEmailStore.read(prefs, accountName).any { it.eventId == event && it.kind != UnsureEmail.CANCELLATION }
                    prefs.edit().remove(tries(event)).apply { if (!others) remove("invite_dates_owed_$event") }.commit()
                }
                log("The ${noted.kind} to guests whose answer was lost: " + if (answer == UnsureEmails.Answer.SENT) "Proton sent it" else "it no longer matters")
                if (answer == UnsureEmails.Answer.NOT_SENT) deleteDraft(noted.draftId)
            }
            step == UnsureEmails.Step.ASK_USER -> change(email.draftId) { it.copy(asked = true) }
            else -> {
                // Guests who certainly never had the invitation hear nothing of the end either, nor of having been taken off.
                if (email.kind == UnsureEmail.INVITATION && !email.again) unqueue(email, email.recipients)
                val goes = !over && sendAgain(email, row)
                // The note goes once what it stood for is written, and the draft last, over the network: the app may end in between.
                UnsureEmailStore.take(prefs, accountName, email.draftId)
                log("The ${email.kind} to guests whose answer was lost did not go out; " + if (goes) "it goes again" else "nothing is left to send")
                if (answer == UnsureEmails.Answer.NOT_SENT) deleteDraft(email.draftId)
            }
        }
    }

    /** Has [email] sent by the queue's next turn, or by this run's upload of its event's [row]; false when it had its last try. */
    private fun sendAgain(email: UnsureEmail, row: Long?): Boolean {
        if (email.kind == UnsureEmail.CANCELLATION) {
            val entry = UnsureEmails.cancellationAgain(email, now(), byUser = email.again)
            if (entry == null) {
                giveUp(email)
                return false
            }
            PendingCancellationStore.update(prefs, accountName) { PendingCancellations.enqueue(it, entry) }
            return true
        }
        val event = email.eventId ?: return false
        // The emails of one run are one try, which the run may have counted for another of them. The user's word starts anew, at one:
        // a full re-sync's silent upload then names the event (CalendarSyncAdapter.invitesWait).
        val before = if (email.again) 0 else maxOf(prefs.getInt(tries(event), 0), email.tries, 1) - 1
        val strike = nextInviteStrike(before, failed = true) ?: 1
        UnsureEmailStore.write(prefs, event, UnsureEmails.notSent(UnsureEmailStore.records(prefs, event), email), settled = strike == 0)
        if (strike == 0) {
            giveUp(email)
            return false
        }
        prefs.edit().putInt(tries(event), strike).commit()
        markEdited(row ?: return false)
        return true
    }

    /**
     * [email] with the guests a later one to them does not cover, whose own answer decides then; null when none is left. One known
     * not to have gone makes that later one an invitation for them.
     */
    private fun withoutCovered(email: UnsureEmail, answer: UnsureEmails.Answer): UnsureEmail? {
        if (email.kind == UnsureEmail.CANCELLATION) return email
        val later = UnsureEmailStore.read(prefs, accountName).filter { it.kind != UnsureEmail.CANCELLATION && it.key == email.key && it.sentAt > email.sentAt }
        if (email.kind == UnsureEmail.INVITATION && answer == UnsureEmails.Answer.NOT_SENT) {
            for (one in later) if (email.recipients.containsAll(one.recipients)) change(one.draftId) { it.copy(kind = UnsureEmail.INVITATION) }
        }
        val left = email.recipients - later.flatMap { it.recipients }.toSet()
        return if (left.isEmpty()) null else email.copy(recipients = left)
    }

    /** [email], which the user has sent again: nothing is left to ask about an earlier one to its guests, who hear of the event as it is now. */
    private fun alone(email: UnsureEmail) {
        if (email.kind != UnsureEmail.CANCELLATION) UnsureEmailStore.update(prefs, accountName) { all ->
            all.mapNotNull { e ->
                if (e.key != email.key || e.kind == UnsureEmail.CANCELLATION || e.sentAt >= email.sentAt) e
                else e.copy(recipients = e.recipients - email.recipients).takeIf { it.recipients.isNotEmpty() }
            }
        }
    }

    /** No cancellation of [email]'s event waits for [guests] any more, in the queue or, for an invitation, unsettled. */
    private fun unqueue(email: UnsureEmail, guests: Set<String>) {
        // But not whom another email of the event may have reached.
        val never = if (email.kind == UnsureEmail.CANCELLATION) guests else guests - UnsureEmailStore.read(prefs, accountName)
            .filter { it.key == email.key && it.draftId != email.draftId && it.kind != UnsureEmail.CANCELLATION }.flatMap { it.recipients }.toSet()
        PendingCancellationStore.update(prefs, accountName) { PendingCancellations.purgeReinvited(it, email.uid, email.recurrenceIdLine, never) }
        if (email.kind != UnsureEmail.CANCELLATION) UnsureEmailStore.update(prefs, accountName) { all ->
            all.mapNotNull { e ->
                if (e.key != email.key || e.kind != UnsureEmail.CANCELLATION) e else e.copy(recipients = e.recipients - never).takeIf { it.recipients.isNotEmpty() }
            }
        }
    }

    private fun change(draftId: String, to: (UnsureEmail) -> UnsureEmail) =
        UnsureEmailStore.update(prefs, accountName) { all -> all.map { if (it.draftId == draftId) to(it) else it } }

    private fun tries(eventId: String) = "invite_retry_count_$eventId"
}
