package me.proton.sync.calendar

import me.proton.sync.api.models.CalendarEventDetail
import me.proton.sync.api.models.EventPart
import java.security.MessageDigest

/**
 * The updates of an event that went to Proton and whose answer has not come back (2.2.10, round 11).
 *
 * The connection can be cut after Proton took an update and before its answer reached the phone. The event then keeps its
 * DIRTY mark and its old record (CalendarEventSyncEntity.lastModified, sharedFingerprint), so the next sync found it changed
 * on both sides and asked the user which version to keep, although both held the same edit. "Keep Proton's" there dropped
 * whatever the user had changed since, and its guests were never mailed.
 *
 * So an update's digest is kept with the event's mapping before the request goes (CalendarEventSyncEntity.updateSent): that
 * of the two shared parts it carries ([digestOf]), the signed text and the encrypted bytes, neither of which Proton can
 * change (it holds no key of the user's). The bytes begin with random ones, so no other upload, and no edit made on Proton
 * since, ever has the same: a copy of Proton's with that digest is that update ([isCopyOf]). A download that finds it leaves
 * the event to the upload of the same run, without a question (CalendarSyncAdapter.isOwnLostUpdate), and the upload sends
 * the event once more, a later edit included. It reads Proton's copy first, so it counts from the SEQUENCE and the times
 * Proton has by now, and its answer settles the event as any update's does: the record, this member's reminders and colour
 * (an update resets Proton's), and the emails, which only ever go out once an update was acknowledged
 * (GuestStatuses.planInviteRecipients: who was owed one stays owed until then).
 *
 * Several, as one lost answer often follows another: any of them may be the one Proton has. Removed by the answer of an
 * update Proton took and by every download that writes the event, with the mapping itself, so with the event, its calendar
 * and the account; the app's database is in no backup. Pure, so it is tested without a device.
 *
 * The deletion of an event this account organises is kept there the same way ([DELETION]), an edited occurrence's cancelled
 * on this phone included (deleteCancelledSingleEdit): with its answer lost the next sync's download found the event gone from
 * Proton, took it for deleted elsewhere, whose client tells the guests, and removed the deleted row, so nobody told them.
 * Such an event is left to the upload, which sends the deletion once more, finds it gone ([deletedHere]), and mails the
 * cancellations (CalendarSyncAdapter.vanishedEvents, settleDeleteResponse). It says that the deletion may be done there, no
 * more: an answer that the event was kept takes it off again ([afterKept]), and so does a listing that still has the event.
 * Left there, the guests got a second cancellation when the event was deleted on another device later, whose client had told
 * them (review finding R11-REV-2). And a "not found" over HTTP ends it like the operation's own once the run's list of the
 * calendar lacks the event too (deletionResult, [needsList]; review finding R11FIX-REV-2).
 */
internal object SentUpdate {

    /** Instead of digests: the event's deletion went to Proton, and its answer has not come back ([isDeletion]). */
    const val DELETION = "deletion"

    /**
     * The event's deletion was done here and its guests are being told: kept until the mapping goes, right after. Where the app ends
     * in between, the next sync's deletion finds the event gone once more, and nobody is told again (2.2.11, reviews of B-126).
     */
    const val TOLD = "deletion told"

    /** How many of an event's latest updates without an answer are kept. */
    private const val KEPT = 4

    private const val SEPARATOR = ","

    /**
     * The digest of an event's shared parts (SharedEventContent of a request, SharedEvents of Proton's copy), null without
     * one: each part's type and data, in the order of their types. Line breaks and blanks do not count, nor do the
     * signatures, which say nothing the data does not.
     */
    fun digestOf(parts: List<EventPart>?): String? {
        if (parts.isNullOrEmpty()) return null
        val digest = MessageDigest.getInstance("SHA-256")
        for (part in parts.sortedBy { it.type }) {
            // Gson leaves a part without Data null, whatever its type says.
            val data: String? = part.data
            digest.update("${part.type}:".toByteArray())
            digest.update(data.orEmpty().filterNot { it.isWhitespace() }.toByteArray())
            digest.update(0)
        }
        return digest.digest().take(16).joinToString("") { "%02x".format(it) }
    }

    /** [sent], the digests kept for an event (null for none), with [digest] added: its latest [KEPT], the oldest first. */
    fun adding(sent: String?, digest: String): String =
        (digestsOf(sent) - digest + digest).takeLast(KEPT).joinToString(SEPARATOR)

    /** Whether Proton's copy of an event ([event]) is one of the updates [sent] keeps for it. */
    fun isCopyOf(sent: String?, event: CalendarEventDetail): Boolean =
        sent != null && digestOf(event.sharedEvents)?.let { it in digestsOf(sent) } == true

    /**
     * Whether what an update of this phone's still owed the event's guests (invite_owed_, CalendarSyncAdapter.rememberOwedEmails)
     * goes as Proton's copy [event] comes down: that copy is not the unanswered update [sent] but a later one, whose author told
     * them; or the phone knows nothing of the event any more ([mapped] false), as after a full re-sync from Proton, which
     * dropped the change with the mapping. Kept then, the next edit, of a reminder alone, mailed every guest an update about
     * nothing (review finding K3-2). With no unanswered update named, Proton acknowledged the last one: its emails may be due.
     */
    fun endsOwed(mapped: Boolean, sent: String?, event: CalendarEventDetail): Boolean = !mapped || sent != null && !isCopyOf(sent, event)

    /** Whether [sent] says that this phone sent the event's deletion and got no answer. */
    fun isDeletion(sent: String?): Boolean = sent == DELETION

    /**
     * Whether an event whose deletion Proton answered with [verdict] went by this phone's own deletion, so that its guests hear
     * of it from here: Proton deleted it now, or it was gone already and this phone had sent the deletion before without an
     * answer, at an earlier sync ([sent], as its mapping had it before this request) or in the same call ([repeated]:
     * api.UnansweredAttempt, as OkHttp repeats a request whose connection broke; review finding R11-REV-1). Gone otherwise,
     * somebody else deleted it, whose client told them.
     */
    fun deletedHere(verdict: DeleteOpVerdict, sent: String?, repeated: Boolean): Boolean = when (verdict) {
        DeleteOpVerdict.DELETED -> true
        DeleteOpVerdict.ALREADY_GONE -> sent != TOLD && (isDeletion(sent) || repeated)
        DeleteOpVerdict.REFUSED, DeleteOpVerdict.REJECTED -> false
    }

    /**
     * What an event's mapping keeps once Proton answered its deletion and did not delete it (review finding R11-REV-2), with
     * [before] what it kept before this request, the answer's status [httpCode] and [protonCode], and [repeated] as for
     * [deletedHere]:
     *  - a server error: [DELETION], as Proton may have deleted the event before it failed;
     *  - a verdict on the deletion itself, an operation's inside a 200 or a refusal over HTTP (EventDeletionFailures
     *    .isRefusal): nothing, as Proton has the event;
     *  - turned away unread (the session, too many requests, a human verification), or not found over HTTP
     *    (EventDownloadFailures.isGone) without this run's list to say that the event is gone (deletionResult): what was there
     *    before, as that says nothing of an earlier deletion, whose answer may still be missing ([needsList]).
     */
    fun afterKept(before: String?, httpCode: Int, protonCode: Int?, repeated: Boolean): String? = when {
        httpCode >= 500 -> if (before == TOLD) TOLD else DELETION
        EventDeletionFailures.isRefusal(httpCode, protonCode) && !EventDownloadFailures.isGone(httpCode, protonCode) -> null
        repeated && before != TOLD -> DELETION
        else -> before
    }

    /**
     * Whether the next sync is to list the calendar of an event Proton did not find to delete over HTTP ([httpCode], [protonCode]:
     * EventDownloadFailures.isGone), as only its list tells whether the event is gone (deletionResult): while what is kept of the
     * deletion ([kept], from [afterKept]) says that an earlier one may have been done, and this run has no list of it ([listed]
     * null, CalendarRunNotes.onProton). Once that list has the event, nothing is kept any more (vanishedEvents), and this asks for
     * no other (review finding R11FIX-REV-2).
     */
    fun needsList(kept: String?, httpCode: Int, protonCode: Int?, listed: Boolean?): Boolean =
        listed == null && isDeletion(kept) && EventDownloadFailures.isGone(httpCode, protonCode)

    /** How many updates [sent] keeps, for the debug build's event-cache verb. */
    fun countOf(sent: String?): Int = digestsOf(sent).size

    private fun digestsOf(sent: String?): List<String> = sent?.split(SEPARATOR)?.filter { it.isNotEmpty() }.orEmpty()
}
