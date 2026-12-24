package me.proton.sync.calendar

import me.proton.sync.SecretFields

/**
 * One event as an upload read it from the phone, everything of it the upload sends (2.2.10, round 11): the row's shared
 * columns ([shared], in EventConflictGuard.SHARED_COLUMNS' order, as a cursor's getString gives them), its attendee rows
 * ([guests]) and this member's own part, its reminder rows and colour ([personal]).
 *
 * An upload takes a while over an event: Proton's copy and the guests' keys are read, the update is sent and answered, the
 * emails go out. Through round 10 it built what it sent from the row as it was first, and once Proton had answered it read
 * the row again and recorded that as what both sides have (the mapping's baselines), and as the state its DIRTY flag was
 * cleared against. An edit saved in between was in both: its flag went, it never reached Proton, and Proton's next change
 * of the event replaced it, with no sign to the user. So everything comes from this one read now: what goes up, what the
 * mapping records ([fingerprint], [times], [guestFingerprint]), whether the guests are mailed about a change, and what the
 * phone's event is compared with before its DIRTY flag goes ([changedSince], CalendarSyncAdapter.clearSentEdit).
 *
 * What the upload itself writes into the row in between is no edit: the UID, the _SYNC_ID and the guests' answers it takes
 * from Proton are not compared, a length it mends is mended before this read (CalendarSyncAdapter.readEventRow), and the
 * column the provider's clean-up of a sync adapter's write empties counts for nothing once it is empty ([changedSince]).
 *
 * Pure, so it is tested without a device.
 */
internal class EventAsRead(
    val shared: List<String?>,
    /** Null where the upload that settles the event did not read them: they are not compared then. */
    val guests: List<Guest>? = null,
    /** Null where not read, as [guests]. */
    val personal: PersonalBaseline.State? = null,
) {

    /** One attendee row, as the upload reads it. */
    data class Guest(val email: String, val name: String?, val type: Int, val relationship: Int, val status: Int) {
        /** Never the guest's address or name, only whether they are there (2.2.10, B-117). */
        override fun toString(): String =
            "Guest(email=${SecretFields.shown(email)}, name=${SecretFields.shown(name)}, type=$type, " +
                "relationship=$relationship, status=$status)"
    }

    /** What an upload sends of the event, and so what a change made meanwhile may be of ([changedSince]). */
    enum class Sends {
        /** The event: a create or an organiser's update, with this member's own part beside it. */
        EVENT,
        /** An invitation's answer, with this member's own part beside it: nothing else of the event ever goes up. */
        ANSWER
    }

    /** What changed, as the log names it: never a value. */
    enum class Part(val label: String) {
        DETAILS("its details"), GUESTS("its guests"), ANSWER("the answer"), PERSONAL("its reminders or colour")
    }

    /** What the mapping records of the shared columns, the collision guard's baseline (EventConflictGuard). */
    val fingerprint: String get() = EventConflictGuard.fingerprintOf(shared)

    /** What the mapping records of the time columns (SyncedTimes). */
    val times: String get() = SyncedTimes.encode(shared)

    /** What the mapping records of the guests but this account's [own] addresses (GuestBaseline); null when not read. */
    fun guestFingerprint(own: Set<String>): String? = guests?.let { rows -> GuestBaseline.of(rows.map { it.email }, own) }

    /**
     * This read with [exdates], the dates of cancelled occurrences the update of a series carried besides, in its EXDATE
     * column, as the upload writes them into the row once Proton took them (CancelledExdates.merged): what both sides have
     * then. Not the row as it is by that time, which may hold an edit made since.
     */
    fun withExdates(exdates: Collection<String>): EventAsRead {
        val column = CancelledExdates.merged(shared.getOrNull(EventConflictGuard.COLUMN_EXDATE), exdates).joinToString(",")
        return EventAsRead(shared.mapIndexed { i, v -> if (i == EventConflictGuard.COLUMN_EXDATE) column else v }, guests, personal)
    }

    /**
     * What of the event the phone changed since this read: [now] is its event as it is ([EventAsRead] again), [sends] what
     * went up, [own] this account's own addresses (lower case). Empty when nothing did. A part that was not read, then or
     * now, counts as unchanged: a row left dirty for a read that never works would go up at every sync for ever, its guests
     * mailed each time.
     *  - The shared columns as the collision guard compares them (null and empty read the same, each trimmed), less the one
     *    the provider's clean-up of a sync adapter's write empties: DTEND of a series, DURATION of any other row, once it is
     *    empty now (CalendarProvider2.scrubEventData; SeriesLengths gives a row its length before, where it can).
     *  - The attendee rows in any order: a guest's address, name, kind and role, never their answer, which is Proton's and
     *    which the upload writes into the row itself; this account's own rows with their answer.
     *  - This member's reminders and colour (PersonalBaseline.State).
     * An answer sends its own rows' answer and this member's part alone, so nothing else keeps an invitation pending.
     */
    fun changedSince(now: EventAsRead, sends: Sends, own: Set<String>): Set<Part> {
        val changed = LinkedHashSet<Part>()
        if (sends == Sends.EVENT && sharedChanged(now.shared)) changed += Part.DETAILS
        // A guest's date deleted since: its row is cancelled, and none of what an answer sends says so.
        if (sends == Sends.ANSWER && isCancelled(now.shared) && !isCancelled(shared)) changed += Part.DETAILS
        if (guests != null && now.guests != null) {
            if (sends == Sends.EVENT && guestRows(guests, own) != guestRows(now.guests, own)) changed += Part.GUESTS
            if (sends == Sends.ANSWER && answers(guests, own) != answers(now.guests, own)) changed += Part.ANSWER
        }
        if (personal != null && now.personal != null && personal != now.personal) changed += Part.PERSONAL
        return changed
    }

    /**
     * The row's DIRTY flag cleared ([clear]) unless the phone changed the event since this read, looked at before ([now]
     * reads it again, null when it cannot) and once more after: a save between the look and the clearing lost its flag to
     * it, and gets it back ([markDirty]); one after the clearing has set it itself, which that call then repeats. Returns
     * what changed ([changedSince]); empty: the flag is gone. An event that cannot be read counts as unchanged, as before
     * round 11: left dirty it would go up at every sync, its guests mailed each time.
     */
    fun settle(sends: Sends, own: Set<String>, now: () -> EventAsRead?, clear: () -> Unit, markDirty: () -> Unit): Set<Part> {
        val before = now()?.let { changedSince(it, sends, own) }.orEmpty()
        if (before.isNotEmpty()) return before
        clear()
        val since = now()?.let { changedSince(it, sends, own) }.orEmpty()
        if (since.isNotEmpty()) markDirty()
        return since
    }

    private fun isCancelled(values: List<String?>): Boolean =
        text(values, EventConflictGuard.SHARED_COLUMNS.indexOf(android.provider.CalendarContract.Events.STATUS)) == "${android.provider.CalendarContract.Events.STATUS_CANCELED}"

    private fun sharedChanged(now: List<String?>): Boolean {
        val series = text(shared, EventConflictGuard.COLUMN_RRULE).isNotEmpty() || text(shared, EventConflictGuard.COLUMN_RDATE).isNotEmpty()
        val cleanedUp = if (series) EventConflictGuard.COLUMN_DTEND else EventConflictGuard.COLUMN_DURATION
        return shared.indices.any { i ->
            text(shared, i) != text(now, i) && !(i == cleanedUp && text(now, i).isEmpty())
        }
    }

    private fun text(values: List<String?>, i: Int): String = values.getOrNull(i)?.trim().orEmpty()

    private fun guestRows(rows: List<Guest>, own: Set<String>): List<List<String>> = rows.map { g ->
        val email = normalizeGuestEmail(g.email)
        listOf(email, g.name?.trim().orEmpty(), "${g.type}", "${g.relationship}", if (email in own) "${g.status}" else "")
    }.sortedBy { it.joinToString("\n") }

    private fun answers(rows: List<Guest>, own: Set<String>): Set<Pair<String, Int>> =
        rows.mapNotNullTo(HashSet()) { g -> normalizeGuestEmail(g.email).takeIf { it in own }?.let { it to g.status } }
}
