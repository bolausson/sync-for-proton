package me.proton.sync.calendar

import me.proton.sync.SecretFields
import me.proton.sync.api.models.EventAttendee

import android.provider.CalendarContract
import java.security.MessageDigest
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/*
 * Pure rules for a guest's answer (PARTSTAT / Proton's Attendees[].Status) when the organiser's phone
 * changes an event, and for who is emailed about the change.
 *
 * The reference is Proton's own clients. Web keeps every attendee's current answer in the REQUEST it
 * emails and in the Attendees[].Status it stores, and resets both to "needs action" only when it
 * actually emails a change whose SEQUENCE rose (WebClients mailIntegration/invite.ts
 * getInviteVeventWithUpdatedParstats, getSaveSingleEventActions.ts). Proton Calendar for Android does
 * the same, but only for the attendees it notifies (HandleSaveUseCase.resetParticipationStatus).
 *
 * Nothing in here logs: SyncLog reaches android.util.Log, which a JVM unit test cannot call.
 */

/** Proton's cleartext Attendees[].Status (WebClients calendar/constants.ts ATTENDEE_STATUS_API). */
internal const val PROTON_STATUS_NEEDS_ACTION = 0
internal const val PROTON_STATUS_TENTATIVE = 1
internal const val PROTON_STATUS_DECLINED = 2
internal const val PROTON_STATUS_ACCEPTED = 3

internal fun androidToProtonStatus(androidStatus: Int): Int = when (androidStatus) {
    CalendarContract.Attendees.ATTENDEE_STATUS_ACCEPTED -> PROTON_STATUS_ACCEPTED
    CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED -> PROTON_STATUS_DECLINED
    CalendarContract.Attendees.ATTENDEE_STATUS_TENTATIVE -> PROTON_STATUS_TENTATIVE
    else -> PROTON_STATUS_NEEDS_ACTION
}

internal fun protonToAndroidStatus(protonStatus: Int): Int = when (protonStatus) {
    PROTON_STATUS_ACCEPTED -> CalendarContract.Attendees.ATTENDEE_STATUS_ACCEPTED
    PROTON_STATUS_DECLINED -> CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED
    PROTON_STATUS_TENTATIVE -> CalendarContract.Attendees.ATTENDEE_STATUS_TENTATIVE
    else -> CalendarContract.Attendees.ATTENDEE_STATUS_INVITED
}

internal fun protonStatusToPartstat(protonStatus: Int): String = when (protonStatus) {
    PROTON_STATUS_ACCEPTED -> "ACCEPTED"
    PROTON_STATUS_DECLINED -> "DECLINED"
    PROTON_STATUS_TENTATIVE -> "TENTATIVE"
    else -> "NEEDS-ACTION"
}

/** Lower-case and trimmed, the form every set and map in here is keyed by. */
internal fun normalizeGuestEmail(email: String): String = email.trim().lowercase()

private val PROTON_DOMAINS = setOf("protonmail.com", "protonmail.ch", "pm.me", "proton.me")
private val GMAIL_DOMAINS = setOf("gmail.com", "googlemail.com", "google.com")
private val PLUS_DOMAINS = setOf("hotmail.com", "hotmail.co.uk", "hotmail.fr", "outlook.com", "yandex.ru", "mail.ru")
private val PROTON_LOCAL_PART_NOISE = Regex("[._-]")

/**
 * The address Proton web hashes into an attendee's token, as far as a client can guess it
 * (WebClients helpers/email.ts canonicalizeEmailByGuess). Proton addresses drop the plus alias and
 * '.', '_', '-'; Gmail drops the plus alias and dots; a few providers drop only the plus alias. Custom
 * domains are left alone, exactly as the web client leaves them.
 */
internal fun canonicalizeEmailByGuess(email: String): String {
    val trimmed = email.trim()
    val at = trimmed.lastIndexOf('@')
    if (at < 0) return trimmed.lowercase()
    val domain = trimmed.substring(at + 1).lowercase()
    val local = trimmed.substring(0, at).substringBefore('+')
    return when (domain) {
        in PROTON_DOMAINS -> local.replace(PROTON_LOCAL_PART_NOISE, "").lowercase() + "@" + domain
        in GMAIL_DOMAINS -> local.replace(".", "").lowercase() + "@" + domain
        in PLUS_DOMAINS -> local.lowercase() + "@" + domain
        else -> trimmed.lowercase()
    }
}

/**
 * Whether [email] is one of the user's [own] addresses, in whichever spelling Proton takes for it (2.2.13, B-126): dots, hyphens, underscores
 * and a plus alias before the @ make no other Proton address, and an organiser may write any of them. By the address as written alone the
 * phone's row of such an invitation passed for another guest's.
 */
internal fun isOwnAddress(email: String?, own: Set<String>): Boolean {
    val written = email?.trim()?.lowercase()?.ifEmpty { null } ?: return false
    if (written in own) return true
    val canonical = canonicalizeEmailByGuess(written)
    return own.any { canonicalizeEmailByGuess(it) == canonical }
}

/** This account's answer as the phone has it ([ownAnswer]): the ATTENDEE_STATUS, and the address of the row it is on. */
internal class OwnAnswer(val status: Int, val email: String?)

/**
 * This account's answer in [rows], an event's attendee rows (address, ATTENDEE_STATUS), of its [own] addresses, [member] its calendar member's.
 *
 * An invitation has several rows of ours as a rule: the one from Proton's list, and the one Android or the calendar app makes for the
 * calendar's owner, which is the one a tap on "No" changes. Of one address the most decisive row counts, as Android's stale "invited" went
 * over the user's answer. Of several addresses, the row with another answer than both sides last had ([recorded],
 * PersonalBaseline.recordedAnswer; null: not known): that is the one just given (2.2.13, B-137). By decisiveness alone the invitation's old
 * "Yes" to a second or otherwise spelled address won over it, and the change was lost. Then the calendar's own ([member]), as nothing changes the
 * other row, which went up again over the "No" that had been taken; then an address as the account writes it before another spelling of it, then
 * the most decisive one. Pure.
 */
internal fun ownAnswer(rows: List<Pair<String, Int>>, own: Set<String>, member: String?, recorded: Set<Int>?): OwnAnswer {
    val order = listOf(
        CalendarContract.Attendees.ATTENDEE_STATUS_ACCEPTED, CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED,
        CalendarContract.Attendees.ATTENDEE_STATUS_TENTATIVE, CalendarContract.Attendees.ATTENDEE_STATUS_INVITED
    )
    fun rank(status: Int) = order.indexOf(status).let { if (it < 0) order.size else it }
    fun decided(status: Int) = rank(status) < 3
    val mine = LinkedHashMap<String, Int>()
    for ((address, status) in rows) {
        val email = address.lowercase().trim()
        if (!isOwnAddress(email, own)) continue
        val before = mine[email]
        if (before == null || rank(status) < rank(before)) mine[email] = status
    }
    if (mine.isEmpty()) return OwnAnswer(CalendarContract.Attendees.ATTENDEE_STATUS_NONE, null)
    val given = if (recorded == null) emptyMap() else mine.filterValues { decided(it) && it !in recorded }
    val among = listOf(
        given.filterKeys { it in own }, given, mine.filter { (email, status) -> email == member && decided(status) },
        mine.filter { (email, status) -> email in own && decided(status) }, mine
    ).first { it.isNotEmpty() }
    val best = among.entries.minWith(compareBy({ minOf(rank(it.value), 3) }, { if (it.key == member) 0 else 1 }))
    return OwnAnswer(best.value, best.key)
}

/** Proton's `x-pm-token`: SHA-1 of the event UID followed by the (lower-cased, trimmed) address. */
internal fun attendeeToken(uid: String, email: String): String =
    MessageDigest.getInstance("SHA-1")
        .digest("$uid${normalizeGuestEmail(email)}".toByteArray())
        .joinToString("") { "%02x".format(it) }

/**
 * Every token Proton may hold for this guest, most likely first: the address exactly as this app
 * tokenises it (under the local and the server UID, which can differ), then its canonical form, which
 * is what Proton web hashes. The exact form must come first: `name+tag@gmail.com` canonicalises to
 * `name@gmail.com`, which may be a different guest on the same event.
 */
internal fun attendeeTokenCandidates(email: String, uids: List<String>): List<String> {
    val exact = normalizeGuestEmail(email)
    val canonical = canonicalizeEmailByGuess(email)
    val distinctUids = uids.filter { it.isNotBlank() }.distinct()
    val out = LinkedHashSet<String>()
    for (uid in distinctUids) out.add(attendeeToken(uid, exact))
    if (canonical != exact) for (uid in distinctUids) out.add(attendeeToken(uid, canonical))
    return out.toList()
}

/**
 * The guests Proton's copy lists that nobody here knows of (2.2.13, B-126): of [onProton], the addresses its own guest part names, those whose
 * token it lists ([listedTokens], lower case) and who are in none of [known], the phone's guests, the ones recorded at the last sync and
 * the user's own addresses. They were added in Proton web since. [uids]: the event's, for the tokens.
 */
internal fun guestsAddedOnProton(onProton: Collection<String>, listedTokens: Set<String>, known: Set<String>, uids: List<String>): Set<String> {
    val knownTokens = known.flatMapTo(HashSet()) { attendeeTokenCandidates(it, uids) }
    return onProton.map { normalizeGuestEmail(it) }.filterTo(LinkedHashSet()) { email ->
        val tokens = attendeeTokenCandidates(email, uids)
        email.contains('@') && email !in known && tokens.any { it in listedTokens } && tokens.none { it in knownTokens }
    }
}

/** One local Attendees row as the planner sees it. [own] = the user or the organiser. */
internal data class LocalGuest(
    val email: String,
    val androidStatus: Int,
    val own: Boolean,
    val tokens: List<String>
) {
    /** Never the guest's address (2.2.10, B-117); the tokens are Proton's own ids for the guest. */
    override fun toString(): String =
        "LocalGuest(email=${SecretFields.shown(email)}, androidStatus=$androidStatus, own=$own, tokens=$tokens)"
}

/**
 * The planner's view of an event's attendee rows (index-aligned with [emails]).
 *
 * A guest's canonical token is dropped when it is ANOTHER guest's exact token: `name+tag@gmail.com`
 * canonicalises to `name@gmail.com`, and when both are guests the canonical token is that other
 * guest, not this one. Without this a newly added plus-address guest looked like a guest Proton
 * already listed (seen 2026-09-19), and borrowed the other guest's answer.
 */
internal fun buildLocalGuests(
    emails: List<String>,
    androidStatuses: List<Int>,
    own: Set<String>,
    uids: List<String>
): List<LocalGuest> {
    val exact = emails.map { e -> uids.filter { it.isNotBlank() }.distinct().map { attendeeToken(it, e) }.toSet() }
    return emails.mapIndexed { i, e ->
        val email = normalizeGuestEmail(e)
        val others = exact.filterIndexed { j, _ -> j != i && normalizeGuestEmail(emails[j]) != email }.flatten().toSet()
        LocalGuest(email, androidStatuses[i], email in own, attendeeTokenCandidates(e, uids).filter { it in exact[i] || it !in others })
    }
}

/**
 * Who is emailed about this change, as normalised addresses. Own addresses never appear.
 *
 * [alreadyReached] are guests who have the event although this app never emailed them: Proton's own
 * client invited them (an event created there, or a guest added there). They are recorded as reached,
 * so a failed update to them is retried as an update, never as a fresh invitation.
 */
internal data class InviteRecipients(
    val invitees: Set<String>,
    val updatees: Set<String>,
    val removed: Set<String>,
    val alreadyReached: Set<String> = emptySet()
) {
    val isEmpty: Boolean get() = invitees.isEmpty() && updatees.isEmpty() && removed.isEmpty()

    /** How many of each, never who (2.2.10, B-117): each set holds guests' addresses. */
    override fun toString(): String =
        "InviteRecipients(invitees=${invitees.size}, updatees=${updatees.size}, removed=${removed.size}, " +
            "alreadyReached=${alreadyReached.size})"

    companion object {
        val NONE = InviteRecipients(emptySet(), emptySet(), emptySet())
    }
}

/**
 * Split the guests of an edited event into who gets an invitation, who gets an update and who gets a
 * cancellation.
 *
 * [previous] is the guest list recorded the last time this app emailed about the event, or null
 * when it never did (the event was created in Proton, whose own client invited the guests). Null
 * therefore means "everybody Proton already lists is an existing guest": they are sent an UPDATE, not
 * an invitation, and certainly not nothing. Skipping them, as this app used to on the first phone edit
 * of such an event, left the guests with the old time.
 *
 * [previousFromProton]: [previous] is Proton's own guest list, recorded by the download
 * ([downloadedGuestRecord]) because this app never emailed about the event. Those guests have the
 * event from Proton's client, so they count as reached, and a guest the phone swapped in is new: a
 * swapped-out guest gets a cancellation, the new one an invitation. Without the record the swap sent
 * nothing (both lists looked new to the planner), and the new guest was never invited.
 *
 * [onServer] are the current guests Proton listed BEFORE this upload, or null when Proton could not be
 * read. A guest Proton lists that this app never recorded was invited by Proton's own client (added in
 * Proton web): an existing guest, not a new one to invite again. A guest Proton does not list yet was
 * added on the phone just now: new, even on an event created in Proton.
 *
 * Existing guests are only emailed when something they can see changed: a shared field
 * ([sharedChanged], the same fingerprint the collision check uses) or the guest list itself. A
 * reminder or colour of the organiser's own is nobody else's business. A failed earlier email is
 * retried: to an invitee if they never received anything, to an updatee otherwise.
 *
 * A removed guest gets a cancellation, unless no email ever reached them ([prevFailed] without [prevSent]): nothing of the
 * event is in their calendar. So it is after a create whose answer was lost (SentCreate.invitations), which mailed nobody: a
 * guest taken off before the next sync was told that a meeting they had never heard of was off (2.2.10, review finding
 * R12-REV-1). The guests who do have it had them on their list, so for them the list changed.
 *
 * [owedUpdates] and [owedCancellations] are the guests an earlier update was to tell, whose answer did not
 * arrive (2.2.10, round 11): no email goes out before Proton acknowledged an update, so they have heard
 * nothing, while Proton may have it. Then nothing of it is left to be seen as a change: a guest it removed is
 * no longer listed, which reads as removed in Proton web, and one it added is, which with [sendInvites] off
 * reads as added there. They are told with this update.
 */
internal fun planInviteRecipients(
    previous: Set<String>?,
    current: Set<String>,
    own: Set<String>,
    prevSent: Set<String>,
    prevFailed: Set<String>,
    sendInvites: Boolean,
    sendUpdates: Boolean,
    sendCancellations: Boolean,
    sharedChanged: Boolean,
    onServer: Set<String>? = null,
    pending: Set<String> = emptySet(),
    recordedOnServer: Set<String>? = null,
    previousFromProton: Boolean = false,
    owedUpdates: Set<String> = emptySet(),
    owedCancellations: Set<String> = emptySet(),
    // Guests whose answer Proton holds: they have the event, whatever became of the email (2.2.11, review of B-126).
    answered: Set<String> = emptySet(),
    /** The update calls off occurrences of the series: told also where only cancellation emails are on (2.2.13, B-137). */
    datesCancelled: Boolean = false,
    /**
     * With that alone, whom the email may go to besides those one reached or who answered: the guests Proton's own client invited
     * ([knownFromProton]). It is a REQUEST, and one who was never invited, as invitations are off, got the whole series with it.
     */
    knowing: Set<String> = emptySet(),
    /** Such dates still wait for an email that names them: only then are cancellation emails alone a reason to repeat a failed or owed one. */
    datesOwed: Boolean = false,
    /** Guests noted as never mailed: on record as reached they only are because Proton lists them ([alreadyReached]) or an update to them failed. */
    uninvited: Set<String> = emptySet()
): InviteRecipients {
    val cur = current - own
    val listed = onServer?.let { it - own }
    val recorded = previous?.let { it - own }
    // Guests who have the event from Proton's own client rather than from this app. [pending] guests
    // were added on the phone and uploaded by an earlier run that never got as far as emailing them.
    val reachedByProton = (when {
        recorded == null -> listed?.intersect(cur) ?: cur
        listed == null -> emptySet()
        else -> (listed intersect cur) - recorded
    } + (if (previousFromProton) (recorded ?: emptySet()) intersect cur else emptySet()) + ((prevFailed - prevSent) intersect answered intersect cur)) - pending
    val prev = (recorded ?: emptySet()) + reachedByProton
    val newGuests = cur - prev
    val existing = cur intersect prev
    // A recorded guest Proton no longer lists was removed in Proton, whose client already told them, unless it was this
    // app's own update that removed them, whose answer did not arrive ([owedCancellations]).
    val removed = ((recorded ?: emptySet()) - cur)
        .filter { recordedOnServer == null || it in recordedOnServer || it in owedCancellations }.toSet()
    val unreached = prevFailed - prevSent
    val neverReached = (unreached - reachedByProton) intersect cur
    val invitees = if (sendInvites) newGuests + neverReached else emptySet()
    val visibleChange = sharedChanged || newGuests.isNotEmpty() || removed.isNotEmpty()
    // A failed email is retried under whichever switch sent it, so under either.
    // But never an invitation as an update, once invitations are off, nor again to one who has answered.
    val retry = if (sendUpdates || sendInvites || sendCancellations && datesOwed) (prevFailed intersect existing) - neverReached - (unreached intersect answered) else emptySet()
    val owed = if (sendUpdates || sendCancellations && datesOwed) owedUpdates intersect existing else emptySet()
    val told = when {
        sendUpdates && visibleChange -> existing
        sendCancellations && datesCancelled -> existing intersect (prevSent - uninvited + answered + (knowing - neverReached))
        else -> emptySet()
    }
    val updatees = (told + retry + owed) - invitees
    return InviteRecipients(
        invitees = invitees,
        updatees = updatees,
        removed = if (sendCancellations) removed - unreached else emptySet(),
        alreadyReached = reachedByProton
    )
}

/**
 * The UID Proton web gives an event it makes (generateProtonCalendarUID: 21 random bytes in URL-safe Base64), with the ending of a series split
 * by "this and future events", and its older form.
 */
private val WEB_UID = Regex("([A-Za-z0-9_-]{28}|[^@]+_R[0-9]{8}(T[0-9]{6})?)@proton\\.me|proton-calendar-[0-9a-f-]{36}(_R[0-9]{8}(T[0-9]{6})?)?")

/** Whether [uid] has the form this app gives an event without one: a UUID at proton.me. */
internal fun madeByThisApp(uid: String): Boolean = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}@proton\\.me").matches(uid)

/**
 * The [guests] of an event with [uid] whom Proton's own client invited: all of one made in Proton web but those added on this phone while
 * invitation emails were off ([uninvited]). Nobody of one made elsewhere: before 2.2.13 nothing recorded that its guests were never mailed. Pure.
 */
internal fun knownFromProton(uid: String, guests: Set<String>, uninvited: Set<String>): Set<String> =
    if (WEB_UID.matches(uid)) guests - uninvited else emptySet()

/**
 * The guest list the download records for an event this account organises but never emailed about
 * (created or last changed in Proton): the guests as the phone now has them from Proton, or null to
 * leave the record as it is.
 *
 * The record is what a later phone edit is compared with, as Proton's own clients compare with their
 * stored copy of the event. Once this app owns it ([appOwnsRecord]: it emailed about the event and
 * keeps the list itself) it follows Proton's list all the same, which the guests read must be ([keep]: the user's own addresses
 * and whoever a sent update is still to tell); it is left alone while an invitation is [pending]. Without guests on Proton
 * ([hasGuests] false) only an existing record is cleared, so events without guests store nothing;
 * [readGuests] is then not called. Addresses are normalised; rows without '@' are dropped, as the
 * upload drops them.
 */
internal fun downloadedGuestRecord(
    hasGuests: Boolean,
    readGuests: () -> List<String>,
    current: Set<String>?,
    appOwnsRecord: Boolean,
    pending: Set<String>,
    keep: Set<String>
): Set<String>? {
    if (pending.isNotEmpty()) return null
    if (appOwnsRecord) {
        // A guest added in Proton web since (2.2.11, B-126): not on the record, one taken off on the phone later got no
        // cancellation. And one taken off there leaves it, or put back on the phone they would not be new to it, and get no
        // invitation: never one of [keep].
        if (current == null) return null
        val there = (if (hasGuests) readGuests() else emptyList()).map { normalizeGuestEmail(it) }.filter { '@' in it }.toSet()
        val known = there + (current intersect keep)
        return known.takeIf { it != current }
    }
    if (!hasGuests) return if (!current.isNullOrEmpty()) emptySet() else null
    val guests = readGuests().map { normalizeGuestEmail(it) }.filter { '@' in it }.toSet()
    return if (guests.isEmpty() || guests == current) null else guests
}

/**
 * Who hears that an event deleted on this phone is cancelled (CalendarSyncAdapter.mailDeletionCancellations; 2.2.10, with
 * review finding R9CAL-REV-1): the guests of its deleted row ([onRow], which Android keeps until the sync adapter removes the
 * row) while they are still the ones the event's last sync left there ([asSynced], GuestBaseline). That is Proton's own list,
 * everybody who has the meeting in their calendar, nobody included. The recorded guests ([recorded]) are not always: once this
 * app emailed about an event it keeps that record itself and no download changes it ([downloadedGuestRecord]), so a guest
 * added on Proton web since then was never told that the meeting is off, and one taken off there, who was told there, was
 * mailed again.
 *
 * Else the recorded ones, as before: with guests changed on the phone and not sent (one added there was never invited, one
 * removed there still has the meeting), rows the phone lost, and for an event last synced before the baseline was kept. The
 * row's without a record. Normalised; rows without '@' are dropped, as the upload drops them.
 */
internal fun deletedEventGuests(
    recorded: Set<String>?, onRow: Collection<String>, asSynced: Boolean, sent: Set<String> = emptySet(), failed: Set<String> = emptySet()
): Set<String> {
    // No email of the event ever reached them (2.2.11, B-126): a cancellation would be the first they hear of it, as for a guest
    // taken off (planInviteRecipients).
    val unreached = failed.map { normalizeGuestEmail(it) }.toSet() - sent.map { normalizeGuestEmail(it) }.toSet()
    val guests = if (recorded == null || asSynced) onRow.map { normalizeGuestEmail(it) }.filter { '@' in it } else recorded.map { normalizeGuestEmail(it) }
    return guests.toSet() - unreached
}

/**
 * Whether an event's guests can see that it changed: [values], its shared columns as the update sends them, against [baseline],
 * their fingerprint when last synced. Not where only "show as busy or free" did, which is the organiser's own business: Proton web
 * mails nobody about it, and through 2.2.10 every guest got an update about nothing (2.2.11, B-126). True without a baseline. Pure.
 */
internal fun guestsSeeAChange(values: List<String?>, baseline: String?): Boolean {
    if (baseline == null) return true
    val at = EventConflictGuard.SHARED_COLUMNS.indexOf(android.provider.CalendarContract.Events.AVAILABILITY)
    return listOf(values.getOrNull(at), null, "0", "1", "2").none { busy ->
        EventConflictGuard.fingerprintOf(values.mapIndexed { i, value -> if (i == at) busy else value }) == baseline
    }
}

/**
 * What the upload stores as each guest's answer and what the invitation says about it.
 *
 * [statuses] is index-aligned with the guests the plan was made from, which in turn are
 * index-aligned with the upload's Attendees array (buildAttendeeIcs appends one entry per row).
 */
internal class GuestStatusPlan(
    val guests: List<LocalGuest>,
    val statuses: List<Int>,
    val recipients: InviteRecipients,
    /** A real change of time or recurrence is being emailed: the emailed guests are asked again. */
    val reset: Boolean,
    /** Proton's statuses were read, every local row matched one, and none is missing locally. */
    val matchesServer: Boolean,
    /** Index-aligned: this row's answer is the one Proton holds (false: the phone's copy, or a reset). */
    val fromServer: List<Boolean> = List(guests.size) { false },
    /** Emailed guests who are asked again: this change moved the event, or an earlier one did and its email failed. */
    val askedAgain: Set<String> = emptySet(),
    /** Guests this update adds to Proton ([guestsNewToProton]): a Proton address among them is given the event's key. */
    val addedToProton: Set<String> = emptySet(),
    /** Recorded guests Proton lists that the phone removed: sent as RemovedAttendeeAddresses, as Proton web does. */
    val removedFromProton: Set<String> = emptySet(),
    /** The event's SharedEventID, for the invitations' X-PM-SHARED-EVENT-ID; null when Proton was not read. */
    val sharedEventId: String? = null,
    /**
     * An occurrence only the organiser changed for themselves (IsPersonalSingleEdit; 2.2.11, review of B-126): its guests were never
     * told of it, so Proton web mails nobody when it goes with its series. Sent as another one it brought each a cancellation of it.
     */
    val personalEdit: Boolean = false,
    /** More changed than the dates the update calls off, so that its email says so too (2.2.13, B-137). */
    val alsoChanged: Boolean = false
) {
    val removedAttendeeAddresses: List<String>? get() = removedFromProton.takeIf { it.isNotEmpty() }?.sorted()

    private val statusByEmail: Map<String, Int> = HashMap<String, Int>().also { m ->
        guests.forEachIndexed { i, g -> if (!g.own) m.putIfAbsent(g.email, statuses[i]) }
    }
    private val serverKnown: Set<String> = guests.indices.filter { fromServer[it] }.map { guests[it].email }.toSet()

    fun statusFor(email: String): Int? = statusByEmail[normalizeGuestEmail(email)]

    /**
     * The PARTSTAT for this guest's ATTENDEE line. Receivers apply it (Google Calendar resets a guest
     * whose line says, or implies, NEEDS-ACTION), so it must be the answer the guest actually gave.
     *
     * A new or re-asked guest is told "needs action". Anyone else carries the answer Proton holds for
     * them, never the phone's copy, which is stale by design. An outside guest's answer reaches Proton
     * only through their reply email, so until that is processed they are asked again, which is also
     * what Proton web does.
     */
    fun invitePartstat(email: String): String {
        val e = normalizeGuestEmail(email)
        if (e in recipients.invitees || e in askedAgain || e !in serverKnown) return "NEEDS-ACTION"
        return protonStatusToPartstat(statusByEmail[e] ?: PROTON_STATUS_NEEDS_ACTION)
    }
}

/**
 * Decide every row's answer. Own rows keep the phone's answer: the user makes it here. A guest who is
 * invited now, or asked again because the time really changed, starts from "needs action". Anyone
 * else keeps what Proton has, and only when Proton could not be read (or does not list them) the
 * phone's copy, which is stale by design because an answer never marks an event as changed.
 *
 * [reaskPending] are guests an earlier change should have asked again, whose email failed: they are
 * asked again when they are emailed now, even if this change moves nothing.
 */
internal fun planGuestStatuses(
    guests: List<LocalGuest>,
    serverStatusByToken: Map<String, Int>?,
    serverTokenCount: Int,
    recipients: InviteRecipients,
    breaking: Boolean,
    reaskPending: Set<String> = emptySet(),
    addedToProton: Set<String> = emptySet(),
    removedFromProton: Set<String> = emptySet(),
    sharedEventId: String? = null,
    // The tokens of the user's own addresses (see guestsNewToProton): one Proton lists is no guest the phone lacks.
    userTokens: Set<String> = emptySet(),
    personalEdit: Boolean = false,
    alsoChanged: Boolean = false
): GuestStatusPlan {
    val reset = breaking && recipients.updatees.isNotEmpty()
    val serverStatus = guests.map { g -> serverStatusByToken?.let { m -> g.tokens.firstNotNullOfOrNull { m[it.lowercase()] } } }
    val serverByEmail = HashMap<String, Int>().also { m ->
        guests.forEachIndexed { i, g -> serverStatus[i]?.let { m.putIfAbsent(g.email, it) } }
    }
    // A pending re-ask stands only while Proton still has no answer: the failed run stored "needs
    // action", so any answer Proton holds now was given to the changed event.
    val askedAgain = recipients.updatees.filter { e ->
        reset || (e in reaskPending && (serverByEmail[e] ?: PROTON_STATUS_NEEDS_ACTION) == PROTON_STATUS_NEEDS_ACTION)
    }.toSet()
    val bestLocal = HashMap<String, Int>()
    for (g in guests) {
        val prior = bestLocal[g.email]
        if (prior == null || decisiveness(g.androidStatus) < decisiveness(prior)) bestLocal[g.email] = g.androidStatus
    }
    val fromServer = ArrayList<Boolean>(guests.size)
    val statuses = guests.mapIndexed { i, g ->
        val server = serverStatus[i]
        val useServer = !g.own && g.email !in recipients.invitees && g.email !in askedAgain && server != null
        fromServer.add(useServer)
        when {
            g.own -> androidToProtonStatus(bestLocal[g.email] ?: g.androidStatus)
            g.email in recipients.invitees -> PROTON_STATUS_NEEDS_ACTION
            g.email in askedAgain -> PROTON_STATUS_NEEDS_ACTION
            server != null -> server
            else -> androidToProtonStatus(bestLocal[g.email] ?: g.androidStatus)
        }
    }
    // Own rows do not count: the provider fabricates one for the calendar's owner address on events
    // downloaded with no answer of ours, and the upload leaves them out of an event the user organises
    // (resolveOrganizer), so Proton lists one only where an older version sent it, or on someone else's
    // event. Every guest must be listed, and Proton must list nobody else.
    val nonOwn = guests.indices.filter { !guests[it].own }
    val ownTokens = (guests.filter { it.own }.flatMap { it.tokens } + userTokens).map { it.lowercase() }.toSet()
    val ownListed = serverStatusByToken?.keys?.count { it.lowercase() in ownTokens } ?: 0
    val matchesServer = serverStatusByToken != null &&
        nonOwn.all { serverStatus[it] != null } &&
        serverTokenCount == nonOwn.size + ownListed
    return GuestStatusPlan(
        guests, statuses, recipients, reset, matchesServer, fromServer, askedAgain,
        addedToProton, removedFromProton, sharedEventId, personalEdit, alsoChanged
    )
}

/**
 * An event DURATION in milliseconds ("P1W", "P1DT2H", "PT0S", "-PT15M"), or null when it is not one.
 * The "T" is optional, as in Android's own parser, because Android stores "P3600S". Otherwise strict on
 * purpose: a wrong guess here makes an occurrence look moved, and asks its guests again.
 */
internal fun parseIcalDurationMillis(duration: String?): Long? {
    val m = Regex("""^([+-])?P(?:(\d+)W)?(?:(\d+)D)?T?(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?$""")
        .matchEntire(duration?.trim()?.uppercase() ?: return null) ?: return null
    val g = m.groupValues
    if (g.drop(2).all { it.isEmpty() }) return null
    fun n(i: Int) = g[i].toLongOrNull() ?: 0L
    val ms = ((n(2) * 7 + n(3)) * 86_400 + n(4) * 3_600 + n(5) * 60 + n(6)) * 1_000
    return if (g[1] == "-") -ms else ms
}

/** The normalised addresses of [guests] (not own) that Proton lists, by any of their token candidates. */
internal fun guestsListedByProton(guests: List<LocalGuest>, serverTokens: Set<String>): Set<String> =
    guests.filter { g -> !g.own && g.tokens.any { it.lowercase() in serverTokens } }.map { it.email }.toSet()

/**
 * The guests an update adds to Proton: not own, and listed by none of their tokens. Empty whenever
 * Proton's list is unknown ([serverTokens] null), incomplete, or not understood (it names guests, and
 * none of ours by token): telling Proton to add someone it already has is untested, and could get the
 * whole update refused.
 *
 * [recordedMatched] says a guest this update REMOVES was matched to one of Proton's tokens. That proves
 * the tokens are understood, which matters for a swap: the phone replaced the only guest, so none of the
 * current ones matches, and without this the new guest would get no key of the event.
 */
internal fun guestsNewToProton(
    guests: List<LocalGuest>,
    serverTokens: Set<String>?,
    complete: Boolean,
    recordedMatched: Boolean = false,
    // The tokens of the user's own addresses, also when their rows are not among [guests]: the upload leaves the user's
    // own rows out of an event they organise (2.2.7), while Proton may still list one an older version sent.
    userTokens: Set<String> = emptySet()
): Set<String> {
    if (serverTokens == null || !complete) return emptySet()
    val listed = guestsListedByProton(guests, serverTokens)
    val ownTokens = (guests.filter { it.own }.flatMap { it.tokens } + userTokens).map { it.lowercase() }.toSet()
    if (listed.isEmpty() && !recordedMatched && (serverTokens - ownTokens).isNotEmpty()) return emptySet()
    return guests.filter { !it.own }.map { it.email }.toSet() - listed
}

/**
 * Every guest of an event: [first] came with the event, and while there are [more] the rest is read
 * page by page from page 1 ([fetchPage] gives a page's guests and whether more follow, or null when
 * it cannot be read), as Proton's clients do. Returns the guests, each token once, and whether the
 * list is complete: false when a page could not be read or [maxPages] ran out.
 */
internal fun collectAttendeePages(
    first: List<EventAttendee>,
    more: Boolean,
    fetchPage: (Int) -> Pair<List<EventAttendee>, Boolean>?,
    maxPages: Int = 20
): Pair<List<EventAttendee>, Boolean> {
    val out = ArrayList<EventAttendee>()
    val seen = HashSet<String>()
    for (a in first) if (seen.add(a.token.lowercase())) out.add(a)
    var hasMore = more
    var page = 1
    while (hasMore) {
        if (page > maxPages) return out to false
        val (list, next) = fetchPage(page) ?: return out to false
        for (a in list) if (seen.add(a.token.lowercase())) out.add(a)
        hasMore = next
        page++
    }
    return out to true
}

/**
 * The guests' answers the download hands the mapper, by lower-cased token (2.2.10, B-015): Proton's ([server], from every
 * page of its list that could be read) as they are when the list is [complete]. When a page could not be read, each guest
 * of the phone's rows ([local]: address and Android status) that no read token names keeps the phone's answer, under
 * every token Proton may hold for it ([buildLocalGuests], under [uids]), so the mapper finds it whichever token the
 * encrypted card carries. Without that such a guest fell back to the PARTSTAT the card was created with, which Proton
 * never updates, and an answer the phone already had was lost until the event changed on Proton again.
 */
internal fun downloadStatusesByToken(
    server: Map<String, Int>,
    complete: Boolean,
    local: List<Pair<String, Int>>,
    uids: List<String>
): Map<String, Int> {
    if (complete || local.isEmpty()) return server
    val out = HashMap(server)
    val guests = buildLocalGuests(local.map { it.first }, local.map { it.second }, emptySet(), uids)
    for (g in guests) {
        if (g.tokens.any { it.lowercase() in server }) continue
        val status = androidToProtonStatus(g.androidStatus)
        for (t in g.tokens) out.putIfAbsent(t.lowercase(), status)
    }
    return out
}

/**
 * The optional guest-status check's changes (CalendarSyncAdapter.checkAttendeeStatusChanges, 2.2.10, B-015): for the
 * phone's attendee rows of an event ([emails] and [androidStatuses], index-aligned), the index and the new Android status
 * of each row whose answer on Proton ([statusByToken], lower-cased token to Proton status, every page read) differs.
 * Matched by every token Proton may hold for the row ([buildLocalGuests] under [uids]: the exact address and Proton web's
 * canonical form, never another row's exact token), as the upload matches guests. Until 2.2.10 only the exact address
 * under Proton's UID was tried, so a guest Proton web had tokenised by the canonical form (a Gmail address with dots or
 * a +tag) never got their answer, and only the first page of Proton's list was read. A row no token matches is left.
 */
internal fun polledStatusChanges(
    emails: List<String>,
    androidStatuses: List<Int>,
    statusByToken: Map<String, Int>,
    uids: List<String>
): List<Pair<Int, Int>> {
    val guests = buildLocalGuests(emails, androidStatuses, emptySet(), uids)
    val out = ArrayList<Pair<Int, Int>>()
    for ((i, g) in guests.withIndex()) {
        val protonStatus = g.tokens.firstNotNullOfOrNull { statusByToken[it.lowercase()] } ?: continue
        val expected = protonToAndroidStatus(protonStatus)
        if (androidStatuses[i] != expected) out.add(i to expected)
    }
    return out
}

/**
 * The guest-status check's changes to the user's other rows of an invitation ([own]: the account's addresses): index and new status. Proton lists
 * the address that was invited; the row Android or a calendar app keeps for the calendar's own address beside it follows once that one's answer
 * [changes], else an answer given in Proton web went back to the older one there with the next edit on the phone (2.2.13, B-137). Pure.
 */
internal fun ownRowsBeside(
    changes: List<Pair<Int, Int>>, emails: List<String>, androidStatuses: List<Int>, statusByToken: Map<String, Int>, uids: List<String>, own: Set<String>
): List<Pair<Int, Int>> {
    val answer = changes.firstOrNull { (index, _) -> isOwnAddress(emails[index], own) }?.second ?: return emptyList()
    val changed = changes.map { it.first }.toSet()
    // As the check itself matches them: the dotted address's canonical form may be the invited one, whose row it is not.
    val guests = buildLocalGuests(emails, androidStatuses, emptySet(), uids)
    return emails.indices.filter { i ->
        i !in changed && isOwnAddress(emails[i], own) && androidStatuses[i] != answer && guests[i].tokens.none { it.lowercase() in statusByToken }
    }.map { it to answer }
}

/**
 * Which of [emails] Proton lists, by the same token candidates as the local guests, never by a token
 * that belongs to one of the current guests ([taken]).
 */
internal fun emailsListedByProton(
    emails: Set<String>,
    uids: List<String>,
    serverTokens: Set<String>,
    taken: Set<String> = emptySet()
): Set<String> =
    emails.filter { e ->
        attendeeTokenCandidates(e, uids).any { it !in taken && it.lowercase() in serverTokens }
    }.toSet()

/** ACCEPTED first, NONE last: which of several rows for one address is the real answer. */
private fun decisiveness(androidStatus: Int): Int = when (androidStatus) {
    CalendarContract.Attendees.ATTENDEE_STATUS_ACCEPTED -> 0
    CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED -> 1
    CalendarContract.Attendees.ATTENDEE_STATUS_TENTATIVE -> 2
    CalendarContract.Attendees.ATTENDEE_STATUS_INVITED -> 3
    else -> 4
}

/**
 * Whether guests must be asked again: the event's start, end, all-day flag or recurrence REALLY
 * changed, not merely its spelling.
 *
 * This deliberately does not reuse the SEQUENCE rule, which compares the property lines as text: a
 * calendar app or ical4j reorders RRULE parts (UNTIL before BYDAY), a TZID can be respelled, and a
 * redundant DTEND is dropped, all of which bump SEQUENCE without moving a single occurrence. Proton
 * web asks again exactly when its SEQUENCE rises (invite.ts getInviteVeventWithUpdatedParstats): on a
 * changed start or end instant, a flipped all-day flag, or a rule that is neither equal after its
 * normalisation nor a subset by its first ten occurrences (sequence.ts withVeventSequence, rruleEqual.ts,
 * rruleSubset.ts). Here the recurrence must recur the same or end sooner ([isSameOrShortenedRecurrence]),
 * which is stricter on purpose. Anything this cannot parse counts as a change, which is what happened
 * before.
 */
internal fun isBreakingChange(
    serverDtStart: String?,
    serverDtEnd: String?,
    serverRrule: String?,
    currentDtStart: String?,
    currentDtEnd: String?,
    currentRrule: String?
): Boolean {
    val oldStart = parseIcalTime(serverDtStart)
    val newStart = parseIcalTime(currentDtStart)
    if (oldStart == null || newStart == null) {
        if (serverDtStart?.trim() != currentDtStart?.trim() || serverDtEnd?.trim() != currentDtEnd?.trim()) return true
    } else {
        if (oldStart != newStart) return true
        if (effectiveEnd(oldStart, serverDtEnd) != effectiveEnd(newStart, currentDtEnd)) return true
    }
    return !isSameOrShortenedRecurrence(serverRrule, currentRrule, currentDtStart)
}

/**
 * Whether an update that puts the phone's version of an event over a newer one of Proton's, the answer "Keep mine" (review
 * finding R13-CAL-4), shows its guests something else than Proton's version told them: other times or another rule, a series
 * that ends sooner again too, which [isBreakingChange] lets pass, as nobody has to answer again for it; or a day that is
 * excluded in Proton's copy ([protonCards], its cleartext parts) and not in the update ([exdateLines]): whoever was mailed that
 * day's cancellation hears that it is on. Until its review only the first was told, so a day deleted in Proton web came back
 * on Proton with no email to anyone.
 */
internal fun undoesProtonsChange(
    serverDtStart: String?,
    serverDtEnd: String?,
    serverRrule: String?,
    currentDtStart: String?,
    currentDtEnd: String?,
    currentRrule: String?,
    protonCards: List<String?>,
    exdateLines: String
): Boolean = isBreakingChange(serverDtStart, serverDtEnd, serverRrule, currentDtStart, currentDtEnd, currentRrule) ||
    isBreakingChange(currentDtStart, currentDtEnd, currentRrule, serverDtStart, serverDtEnd, serverRrule) ||
    (excludedDays(protonCards) - excludedDays(listOf(exdateLines))).isNotEmpty()

/** The occurrences the EXDATE lines of [cards] exclude, each by its instant (GuestExclusions.instantsOf), a date by its UTC midnight. */
private fun excludedDays(cards: List<String?>): Set<Long> = cards.filterNotNull().flatMap { it.replace(Regex("\r?\n[ \t]"), "").lines() }
    .filter { it.startsWith("EXDATE") && ':' in it }.flatMapTo(HashSet()) { line ->
        val zone = line.substringBefore(':').split(';').firstOrNull { it.startsWith("TZID=", ignoreCase = true) }?.substringAfter('=')?.trim('"')
        GuestExclusions.instantsOf(line.substringAfter(':').trim(), zone ?: "UTC")
    }

/** A parsed DTSTART/DTEND: whether it is a date, and its instant (dates as their UTC midnight). */
internal data class IcalTime(val allDay: Boolean, val epochSecond: Long)

private val ICAL_DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd")
private val ICAL_DATE_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")

/** Parse "DTSTART;TZID=Europe/Berlin:20260924T100000", "DTEND;VALUE=DATE:20260925" or "...:20260924T080000Z". */
internal fun parseIcalTime(line: String?): IcalTime? {
    if (line.isNullOrBlank()) return null
    val colon = line.lastIndexOf(':')
    if (colon < 0) return null
    val params = line.substring(0, colon).split(';').drop(1)
    val value = line.substring(colon + 1).trim()
    val tzid = params.firstOrNull { it.startsWith("TZID=", ignoreCase = true) }?.substringAfter('=')?.trim('"')
    val isDate = params.any { it.equals("VALUE=DATE", ignoreCase = true) } || value.length == 8
    return try {
        when {
            isDate -> IcalTime(true, LocalDate.parse(value, ICAL_DATE).atStartOfDay(ZoneOffset.UTC).toEpochSecond())
            value.endsWith("Z") -> IcalTime(false, LocalDateTime.parse(value.dropLast(1), ICAL_DATE_TIME).toEpochSecond(ZoneOffset.UTC))
            tzid != null -> IcalTime(false, LocalDateTime.parse(value, ICAL_DATE_TIME).atZone(ZoneId.of(tzid)).toEpochSecond())
            else -> null   // floating time: no instant to compare
        }
    } catch (_: Exception) {
        null
    }
}

/** The end an absent DTEND stands for: the start for a timed event, one day later for a date. */
private fun effectiveEnd(start: IcalTime, endLine: String?): IcalTime? {
    if (endLine.isNullOrBlank()) {
        return if (start.allDay) IcalTime(true, start.epochSecond + 86_400) else start
    }
    return parseIcalTime(endLine)
}

/**
 * True when [current] recurs exactly like [old], or is the same series ending sooner: deleting "this
 * and all following" occurrences moves nobody's remaining meetings (B-103).
 *
 * First the rules as text: parts compared as a set, so their order does not matter; INTERVAL=1 is the
 * default, and WKST changes nothing unless a weekly rule skips weeks and names its days or a rule
 * counts week numbers (as Proton web's rruleWkst.ts), so both are ignored otherwise; and the same rule
 * with a smaller COUNT, an earlier UNTIL or an end where there was none is shorter. When that finds a
 * difference, both rules are expanded from [dtStart] (the event's DTSTART line, the same on both sides
 * here) to the end of 2037, Proton's last date, and the change is the same or shorter when the new
 * occurrences are the old ones from the start on, none missing in between and none added: a phone app's
 * FREQ=WEEKLY;UNTIL=...;WKST=SU;BYDAY=TH for Proton web's FREQ=WEEKLY, BYDAY=2TH for BYDAY=TH;BYSETPOS=2,
 * a COUNT replaced by an earlier UNTIL, or an UNTIL respelled on the same day keep the guests' answers.
 *
 * Stricter than Proton web on purpose, as Proton for Android is: web also keeps the answers when the new
 * rule's first ten occurrences are all old ones (weekly made every other week, a weekday dropped) and on
 * extensions that check does not see; here those ask again. Without [dtStart], or when a rule cannot be
 * expanded, the text comparison's answer stands.
 */
internal fun isSameOrShortenedRecurrence(old: String?, current: String?, dtStart: String? = null): Boolean {
    val a = recurParts(old)
    val b = recurParts(current)
    if (a == b) return true
    if (a.isEmpty() || b.isEmpty()) return false
    if (isShortenedByParts(a, b, try { parseWallClockStart(dtStart) } catch (_: Exception) { null })) return true
    return occurrencesSameOrShortened(old!!, current!!, dtStart) ?: false
}

/** The text comparison's verdict for two different, non-empty rules: the same rule with an earlier end. */
private fun isShortenedByParts(a: Map<String, String>, b: Map<String, String>, start: WallClockStart?): Boolean {
    val aCore = a - "COUNT" - "UNTIL"
    val bCore = b - "COUNT" - "UNTIL"
    if (aCore != bCore) return false
    val oldCount = a["COUNT"]?.toIntOrNull()
    val newCount = b["COUNT"]?.toIntOrNull()
    val oldUntil = a["UNTIL"]
    val newUntil = b["UNTIL"]
    return when {
        oldCount == null && oldUntil == null -> newCount != null || newUntil != null
        oldCount != null && newCount != null && oldUntil == null && newUntil == null -> newCount <= oldCount
        oldUntil != null && newUntil != null && oldCount == null && newCount == null -> untilKey(newUntil, start) <= untilKey(oldUntil, start)
        else -> false
    }
}

private fun recurParts(rrule: String?): Map<String, String> {
    if (rrule.isNullOrBlank()) return emptyMap()
    val out = HashMap<String, String>()
    for (part in rrule.trim().removePrefix("RRULE:").split(';')) {
        val eq = part.indexOf('=')
        if (eq <= 0) continue
        val key = part.substring(0, eq).trim().uppercase()
        val value = part.substring(eq + 1).trim().uppercase()
        out[key] = if (key.startsWith("BY")) value.split(',').sorted().joinToString(",") else value
    }
    if (out["INTERVAL"] == "1") out.remove("INTERVAL")
    val interval = out["INTERVAL"]?.toIntOrNull() ?: 1
    val wkstMatters = (out["FREQ"] == "WEEKLY" && interval > 1 && out.containsKey("BYDAY")) || out.containsKey("BYWEEKNO")
    if (out["WKST"] == "MO" || !wkstMatters) out.remove("WKST")
    return out
}

/**
 * UNTIL as a sortable string, on the clock of the series' [start] where that is known: the day for an all-day one, and the end of its day for a
 * lone date. So the form an UNTIL is written in tells nothing (2.2.13: ICalUtils.untilOfItsKind respells old ones), also for a series too long to expand.
 */
private fun untilKey(until: String, start: WallClockStart?): String {
    val asWritten = if (until.length == 8) "${until}T235959Z" else until
    val match = Regex("([0-9]{8})(T[0-9]{6}Z?)?").matchEntire(until)
    if (start == null || match == null) return asWritten
    return try { wallClockUntil(match, start).let { if (start.allDay) it.take(8) else it } } catch (_: Exception) { asWritten }
}

/** Proton's last date: occurrences after it exist for no Proton client. */
private const val RECUR_HORIZON_MILLIS = 2_145_916_800_000L   // 2038-01-01T00:00:00Z
/** Enough for a daily series through Proton's whole range from the late 2020s; more is compared as far as this. */
private const val RECUR_MAX_OCCURRENCES = 5_000

/**
 * The occurrence comparison of [isSameOrShortenedRecurrence]: true when [current]'s occurrences are [old]'s from
 * the start on, without a gap and without one [old] lacks, false when not, null when [dtStart] or a rule cannot be
 * read or expanded.
 *
 * Both rules are expanded on the event's wall clock: DTSTART's local time is taken as if it were UTC, and an UNTIL
 * in UTC is first turned into that zone's local time, so the rules' days are the zone's days and daylight saving
 * shifts nothing (both rules have the same DTSTART, so their wall-clock occurrences fall on the same instants).
 */
internal fun occurrencesSameOrShortened(old: String, current: String, dtStart: String?): Boolean? = try {
    val start = parseWallClockStart(dtStart)
    if (start == null) null else {
        val previous = expandWallClock(old, start)
        val next = expandWallClock(current, start)
        when {
            previous == null || next == null -> null
            // Cut off at the limit: what follows is unknown, so only a complete shorter list can be judged.
            next.size >= RECUR_MAX_OCCURRENCES -> null
            else -> next.size <= previous.size && previous.subList(0, next.size) == next
        }
    }
} catch (_: Exception) {
    null
}

/**
 * Whether every occurrence of [current] is one of [old] too, with some of the old ones gone: a weekday taken off, every other week for
 * every week (2.2.13, B-126). Whoever answered for the old ones answered for these. False for the same ones, and where a rule cannot be expanded.
 */
internal fun occurrencesAmong(old: String?, current: String?, dtStart: String?): Boolean = try {
    val start = parseWallClockStart(dtStart)
    if (start == null || old.isNullOrBlank() || current.isNullOrBlank()) false else {
        val previous = expandWallClock(old, start).orEmpty()
        // An old list cut off at the limit is known only up to its last one.
        val next = expandWallClock(current, start).orEmpty().let { all -> if (previous.size < RECUR_MAX_OCCURRENCES) all else all.filter { it <= previous.last() } }
        next.isNotEmpty() && next != previous && previous.toHashSet().containsAll(next)
    }
} catch (_: Exception) {
    false
}

/** Whether series [rule] from [dtStart] on has one occurrence only; by its COUNT where it cannot be expanded. */
internal fun isSingleOccurrence(rule: String?, dtStart: String?): Boolean {
    val expanded = try { parseWallClockStart(dtStart)?.let { start -> rule?.let { expandWallClock(it, start) } } } catch (_: Exception) { null }
    return if (expanded != null) expanded.size <= 1 else recurParts(rule)["COUNT"] == "1"
}

/** The occurrences [rule] has from [dtStart] on, on its wall clock ([occurrencesSameOrShortened]), for the tests; null when either cannot be read. */
internal fun wallClockOccurrences(rule: String, dtStart: String): List<Long>? =
    try { parseWallClockStart(dtStart)?.let { expandWallClock(rule, it) } } catch (_: Exception) { null }

/** DTSTART on the wall clock: its local time as UTC millis, whether it is a date, and its zone (null: UTC or none). */
private class WallClockStart(val millis: Long, val allDay: Boolean, val zone: ZoneId?)

private fun parseWallClockStart(line: String?): WallClockStart? {
    if (line.isNullOrBlank()) return null
    val colon = line.lastIndexOf(':')
    if (colon < 0) return null
    val params = line.substring(0, colon).split(';').drop(1)
    val value = line.substring(colon + 1).trim()
    val tzid = params.firstOrNull { it.startsWith("TZID=", ignoreCase = true) }?.substringAfter('=')?.trim('"')
    val isDate = params.any { it.equals("VALUE=DATE", ignoreCase = true) } || value.length == 8
    return if (isDate) {
        WallClockStart(LocalDate.parse(value, ICAL_DATE).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(), true, null)
    } else {
        val local = LocalDateTime.parse(value.removeSuffix("Z"), ICAL_DATE_TIME)
        val zone = if (value.endsWith("Z") || tzid == null) null else ZoneId.of(tzid)
        WallClockStart(local.toInstant(ZoneOffset.UTC).toEpochMilli(), false, zone)
    }
}

/** [rule]'s occurrences from [start] to Proton's last date, on the wall clock, sorted; null when ical4j cannot read it. */
private fun expandWallClock(rule: String, start: WallClockStart): List<Long>? {
    val text = rule.trim().removePrefix("RRULE:")
    val untilMatch = Regex("UNTIL=([0-9]{8})(T[0-9]{6}Z?)?", RegexOption.IGNORE_CASE).find(text)
    val wallRule = if (untilMatch == null) text else text.replace(untilMatch.value, "UNTIL=" + wallClockUntil(untilMatch, start))
    val recur = ICalGuard.recur(wallRule)
    val end = RECUR_HORIZON_MILLIS + 86_400_000L
    return recur.starts(start.millis, start.millis, end, RECUR_MAX_OCCURRENCES).filter { it < end }.take(RECUR_MAX_OCCURRENCES)
}

/** An UNTIL value on the same wall clock as the expansion, always as a UTC date-time, as the seed is one. */
private fun wallClockUntil(match: MatchResult, start: WallClockStart): String {
    val date = match.groupValues[1]
    val time = match.groupValues[2]
    val local: LocalDateTime = when {
        // A date ends with its day; for an all-day series its occurrences start at midnight, inside it.
        time.isEmpty() -> LocalDate.parse(date, ICAL_DATE).atTime(23, 59, 59)
        time.endsWith("Z", ignoreCase = true) -> {
            val utc = LocalDateTime.parse(date + time.dropLast(1), ICAL_DATE_TIME)
            if (start.zone == null) utc else utc.atOffset(ZoneOffset.UTC).atZoneSameInstant(start.zone).toLocalDateTime()
        }
        else -> LocalDateTime.parse(date + time, ICAL_DATE_TIME)
    }
    return local.format(ICAL_DATE_TIME) + "Z"
}

/**
 * Proton refused the upload because the account may not change the guest list: guests can only be
 * managed on calendars the user owns. Retrying the same payload can never succeed, so it is final at
 * once. Matched on the message, not on Code 2011 alone, which also covers other validation failures
 * that an app update may fix. The app sends no locale header, so Proton's message is English.
 */
internal fun isAttendeeListRefusal(code: Int?, error: String?): Boolean =
    code == 2011 && error != null && error.contains("attendee list", ignoreCase = true)

/**
 * Whether a single-occurrence edit moved its occurrence. Guests keep their answer to the series for an
 * occurrence that only changed its title or place, and are asked again when it moved. Unknown counts
 * as moved, which is what always happened before.
 */
internal fun isOccurrenceMoved(
    dtStartMillis: Long,
    dtEndMillis: Long,
    originalInstanceTime: Long?,
    originalDurationMillis: Long?
): Boolean {
    if (originalInstanceTime == null || originalDurationMillis == null) return true
    return dtStartMillis != originalInstanceTime || (dtEndMillis - dtStartMillis) != originalDurationMillis
}

/**
 * Whether the guests see no difference between one occurrence changed on the phone ([occurrence], EventConflictGuard
 * .SHARED_COLUMNS of its row) and its [series]' own: the same title, description, place, all-day flag, zone and status, not
 * [moved], and the same guests ([guests], [seriesGuests], without the user's own addresses). Then only the organiser's reminder,
 * colour or busy flag changed there, and nobody is mailed, as Proton web mails nobody for it; through 2.2.10 every guest got an
 * update about nothing (B-126). False where the series or its guests are not known, or it leaves the occurrence's date ([instance]) out.
 */
internal fun guestsSeeNoDifference(
    occurrence: List<String?>, series: List<String?>?, moved: Boolean, guests: Set<String>, seriesGuests: Set<String>, instance: Long? = null
): Boolean {
    if (moved || series == null || seriesGuests.isEmpty() || guests != seriesGuests) return false
    // Called off before and given back now: the series still leaves its date out, and so do the guests' calendars.
    val zone = series.getOrNull(EventConflictGuard.COLUMN_EVENT_TIMEZONE) ?: "UTC"
    val allDay = series.getOrNull(EventConflictGuard.COLUMN_ALL_DAY) == "1"
    if (instance != null && instance in GuestExclusions.instantsOf(series.getOrNull(EventConflictGuard.COLUMN_EXDATE), zone, allDay)) return false
    val confirmed = CalendarContract.Events.STATUS_CONFIRMED.toString()
    return SEEN_BY_GUESTS.all { (column, none) ->
        val i = EventConflictGuard.SHARED_COLUMNS.indexOf(column)
        occurrence.getOrNull(i).orEmpty().trim().ifEmpty { none ?: confirmed } == series.getOrNull(i).orEmpty().trim().ifEmpty { none ?: confirmed }
    }
}

/** The columns of an occurrence its guests see beside its times, each with what an empty one stands for (null: confirmed). */
private val SEEN_BY_GUESTS = listOf(
    CalendarContract.Events.TITLE to "", CalendarContract.Events.DESCRIPTION to "", CalendarContract.Events.EVENT_LOCATION to "",
    CalendarContract.Events.ALL_DAY to "0", CalendarContract.Events.EVENT_TIMEZONE to "", CalendarContract.Events.STATUS to null,
)

/** The guests of a [series] who are none of its occurrence's ([occurrence]), normalised, without [own] addresses. */
internal fun guestsTakenOff(series: Collection<String>, occurrence: Collection<String>, own: Set<String>): Set<String> {
    fun plain(emails: Collection<String>) = emails.map { normalizeGuestEmail(it) }.filter { '@' in it }.toSet()
    return plain(series) - plain(occurrence) - own
}

/** The most times an event's emails are tried before the user is told (CalendarSyncAdapter.invitesWait). */
private const val INVITE_TRIES = 3

/**
 * The count of an event whose emails were just sent, of which one [failed] or none, after [counted] failures before: null when
 * none did, 0 at the last try (given up), else the failures so far, and the event waits to send them again. Pure.
 */
internal fun nextInviteStrike(counted: Int, failed: Boolean): Int? =
    if (!failed) null else (counted + 1).takeIf { it < INVITE_TRIES } ?: 0
