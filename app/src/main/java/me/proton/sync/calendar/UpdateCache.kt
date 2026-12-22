package me.proton.sync.calendar

/**
 * When an update of an event may build on what the event's mapping caches of Proton's copy, instead of reading the event
 * from Proton first (CalendarSyncAdapter.resolveUpdateBaseline), and which SEQUENCE it counts from. Pure, so it is tested
 * without a device.
 *
 * The cache (the shared key packet, the DTSTART, DTEND and RRULE lines, the ORGANIZER line, and since 2.2.10 what Proton's
 * parts hold that the upload does not write, EventCarryOver) is what the last download or upload of the event left. It is
 * Proton's copy only while no download skipped a change of it. One does by design: after a collision the event is held,
 * and after a "Keep mine" answer the download leaves it alone until its upload has gone, so the mapping still describes
 * Proton's copy from before the change that raised the prompt. An update from that cache sent the lines Proton's parts
 * held then: a video meeting added on Proton web, the change that raised the prompt, was removed for good although the
 * user only chose their own title (B-011, 2.2.10). So a "Keep mine" update reads the event from Proton ([usable]), which
 * also gives the SEQUENCE decision Proton's current DTSTART, DTEND and RRULE.
 *
 * And so does an update of a single edit whose mapping records a RECURRENCE-ID nobody can turn back into a line (2.2.10,
 * review finding R9CAL-REV-2): the bare local time every version before 1.11.5 recorded of a timed edit in a zone, of an
 * edit whose row gives none either because the download could not link it to its series. Sent without one, the edit became an
 * event of the series' UID. Such a mapping lacks the carry-over lines too as a rule, and reads the event for those.
 *
 * And so does an update of an event this run's download did not find to be the one the phone has ([usable]'s current,
 * CalendarRunNotes.isCurrent; round 11): its newer version did not come down (a failed request, no key, a failed write), the
 * user's edit came before it was written, its calendar could not be listed, or no listing covers it (outside a Custom range
 * of a large calendar). From the cache such an update replaced whatever Proton had without a question. Where the read then
 * shows a newer copy ([newerOnProton]), the update does not go: what becomes of the edit is decided there and then ([meets],
 * CalendarSyncAdapter.meetsNewerCopy).
 *
 * And it counts from Proton's SEQUENCE when that read gave one above the mapping's ([sequenceBase]): Proton web builds an
 * edit's SEQUENCE from the copy it edits (withVeventSequence), and the mapping's is the one before Proton's change, so a
 * moved event's update went out with Proton's own number, as an update guests had seen already.
 */
internal object UpdateCache {

    /**
     * Whether an update may skip the GET: the event is this account's ([cachedIsOrganizer] 1), every cached value the update
     * needs is known, a single edit's RECURRENCE-ID line among them ([recurrenceIdKnown]: the update has one, or the mapping
     * records none), the user did not answer a collision with "Keep mine" ([keepMine]), after which the mapping still
     * describes Proton's copy from before that collision, and this run found the event to be the one the phone has
     * ([current]).
     */
    fun usable(
        cachedIsOrganizer: Int?,
        sharedKeyPacketKnown: Boolean,
        organizerLineKnown: Boolean,
        carryOverKnown: Boolean,
        keepMine: Boolean,
        recurrenceIdKnown: Boolean,
        current: Boolean
    ): Boolean = cachedIsOrganizer == 1 && sharedKeyPacketKnown && organizerLineKnown && carryOverKnown && recurrenceIdKnown &&
        !keepMine && current

    /**
     * Whether Proton's copy of an event, last changed at [changeTime], is newer than the version the phone's was last synced
     * with ([recorded], CalendarEventSyncEntity.lastModified): what the download's own gate asks before it applies one. A copy
     * without a time counts as not newer: nothing says that it is.
     */
    fun newerOnProton(changeTime: Long, recorded: Long): Boolean = changeTime > recorded

    /** What becomes of a change made on the phone whose update meets a newer copy of its event on Proton ([meets]). */
    enum class NewerCopy {
        /** The user is asked which version to keep, as the download asks about an event changed on both sides (EventConflictGuard). */
        ASK,

        /** This member's reminders and colour go up without the event, which they replace nothing of; the edit is settled. */
        OWN_PART,

        /** The next sync's download brings the copy down, and the change goes up on top of it: the run asks for that sync itself. */
        WAIT,

        /** It cannot go up, as this phone cannot take that copy: a failure of this upload, which the user is told of. */
        STUCK
    }

    /**
     * What becomes of a change of an event that Proton has a newer version of than the one it was made to ([newerOnProton]):
     * sent as it is, it would replace that version without a question. [ownPartOnly]: the event's shared fields and guests are
     * as last synced on the phone, as a reminder or a colour leaves them (EventConflictGuard.Resolution.PERSONAL_ONLY; guests no
     * sync has recorded count as such only where they are Proton's: GuestBaseline.areProtons);
     * [occurrences]: the update carries occurrences deleted on the phone; [givenUp]: the phone cannot take that version, so no
     * download brings it down (CalendarRunNotes.givenUp).
     *
     * Decided in the run that finds it since review finding R11-REV-3. Until then every such edit waited for the next sync's
     * download to ask. For an event the phone cannot take (a provider that refuses it, a part no key opens) that never came:
     * its reminder never reached Proton, nobody was asked, and as the wait dropped the calendar's cursor every sync downloaded
     * the whole calendar. Occurrences deleted on the phone replace nothing once Proton's version is down, so they are never asked
     * about: they wait for it where the next download brings it. Where none does, they are a change that cannot be saved. A
     * question has no answer to act on there: the series' own row holds no edit that "Keep mine" could send or "Keep Proton's"
     * could drop.
     */
    fun meets(ownPartOnly: Boolean, occurrences: Boolean, givenUp: Boolean): NewerCopy = when {
        !ownPartOnly -> NewerCopy.ASK
        !occurrences -> NewerCopy.OWN_PART
        givenUp -> NewerCopy.STUCK
        else -> NewerCopy.WAIT
    }

    /**
     * The reason a run records for [NewerCopy.STUCK] (EventUploadRefusals: the first three fail their run with it, then the
     * lasting notice names the event). No word of it picks a text of its own (SyncNotificationHelper.friendlyMessageRes), and
     * nothing of the event is in it.
     */
    const val STUCK_REASON = "An occurrence deleted on this phone could not be sent to Proton: the event has a newer version there that this phone could not take"

    /** The SEQUENCE an update counts from: the mapping's [stored] one, or Proton's ([server], when read) where that is higher. */
    fun sequenceBase(stored: Int, server: Int?): Int = if (server != null && server > stored) server else stored

    /** The SEQUENCE of a signed part's text ([type2Text], unfolded), or null when it has none or no readable one. */
    fun signedSequence(type2Text: String): Int? = type2Text.lines()
        .firstOrNull { it.startsWith("SEQUENCE:", ignoreCase = true) }
        ?.substringAfter(':')?.trim()?.toIntOrNull()
        ?.takeIf { it >= 0 }
}
