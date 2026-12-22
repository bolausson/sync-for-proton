package me.proton.sync.calendar

/**
 * The collision guard's baseline for an organiser's guest list (2.2.10, found in the review of B-113's personal-only
 * download).
 *
 * The guard (EventConflictGuard) asks the user only when the phone's row changed a SHARED field since the last sync, which
 * it tells from the row's shared fingerprint. Android also marks a row dirty when one of its attendee rows changes, and
 * the fingerprint leaves the attendees out, because the user's own answer and the provider's own rows live there. So a
 * guest the organiser added or removed on the phone counted as a personal edit (PERSONAL_ONLY): when Proton had changed
 * the event meanwhile, the download wrote Proton's guest list over the phone's, the upload then sent Proton's list back,
 * and the guest edit was lost on both sides without a word.
 *
 * The guests now have a baseline of their own (CalendarEventSyncEntity.guestFingerprint): [of] the phone's attendee rows
 * other than this account's own, taken right after a sync wrote or sent the event. A guest list that differs from it
 * ([editedOnPhone]) makes the change a shared one: the event is held and the user asked, as for an edited title
 * ([resolve]). Only for an event this account organises in a calendar it can write ([recorded]), the only kind whose guest
 * list an upload sends. An event last synced before 2.2.10 has no baseline until a sync fetches or sends it, which outside a
 * Custom range can take months: its guests count as unedited only where they are exactly the ones Proton's copy lists
 * ([areProtons]), else the user is asked. Through review finding R11FIX-REV-1 the shared fields alone decided for it, so a
 * guest added on the phone still passed for a reminder: the upload sent the reminder and settled the row, and the next
 * download took the guest off the phone too. A column of its own, not part of the shared fingerprint: changing that one
 * would have turned every stored baseline into a false collision.
 *
 * A reset row of the one-time repair (RepairHold) whose only change on Proton is the mark counts as unchanged when Proton's
 * guests are still the baseline's ([unchangedOnProton]), so a guest added on the phone goes up instead of raising a prompt
 * about a change nobody made on Proton. Pure, so it is tested without a device.
 */
internal object GuestBaseline {

    /**
     * Whether an event's guests get a baseline at all: one this account organises ([organises]), the only kind whose guest
     * list an upload sends, in a calendar of Proton's Type 0 ([calendarType]); a subscribed or holiday calendar is
     * read-only, so nothing of it is ever sent, and its many events are spared the read.
     */
    fun recorded(organises: Boolean, calendarType: Int): Boolean = organises && calendarType == 0

    /**
     * The fingerprint of the guests among [emails]: the real addresses, lowercased, without this account's own ([own],
     * RepairHold.guests), each once and in any order, so a calendar app writing the same guests back in another order or
     * case leaves it as it was. Guests' answers and names are not part of it: they are not what an organiser edits.
     */
    fun of(emails: Collection<String?>, own: Set<String>): String =
        EventConflictGuard.fingerprintOf(RepairHold.guests(emails, own).sorted())

    /**
     * Whether the phone's guests ([current], null when the rows could not be read) differ from the [baseline] recorded at
     * the last sync, for an event this account organises ([organises]). Without a baseline (rows synced before 2.2.10)
     * this knows of no change: [areProtons] decides then. An unreadable list counts as changed, as the shared fingerprint's
     * does.
     */
    fun editedOnPhone(baseline: String?, current: String?, organises: Boolean): Boolean =
        organises && baseline != null && current != baseline

    /**
     * Whether the phone's guests of an event ([phone], RepairHold.guests) are exactly the ones Proton's copy of it lists, for an
     * event without a baseline (2.2.10, review finding R11FIX-REV-1): nothing the phone holds is lost with Proton's list then,
     * whoever changed what. Proton names its guests by token alone ([protonTokens]: every page of them, null when one could not
     * be read, which tells nothing), so each of the phone's is looked up by the tokens Proton may hold for the address under
     * [uids], as an update matches them ([buildLocalGuests]; GuestStatusPlan.matchesServer), and no other may be left over. This
     * account's own addresses ([own]) count on neither side: the phone's rows of them are left out of [phone], and Proton lists
     * one where a version before 2.2.7 sent it. A token no guess gives makes the lists differ, and the user is asked.
     */
    fun areProtons(phone: Set<String>, protonTokens: Collection<String>?, own: Set<String>, uids: List<String>): Boolean {
        if (protonTokens == null) return false
        val listed = protonTokens.mapTo(HashSet()) { it.lowercase() }
        for (address in own) listed.removeAll(attendeeTokenCandidates(address, uids).toSet())
        val guests = phone.toList()
        val found = buildLocalGuests(guests, List(guests.size) { 0 }, emptySet(), uids).map { g -> g.tokens.firstOrNull { it in listed } }
        return found.size == listed.size && found.toSet() == listed
    }

    /**
     * Whether an event row's guests ([current], from [of]) are known to be the ones its last sync left ([baseline]): Proton's
     * list, whom the cancellation of a deleted event goes to (deletedEventGuests). Not known without a baseline.
     */
    fun asSynced(baseline: String?, current: String): Boolean = baseline != null && current == baseline

    /** The guard's answer once the guests are in it: a guest edit on the phone makes a personal-only change a collision. */
    fun resolve(shared: EventConflictGuard.Resolution, guestsEdited: Boolean): EventConflictGuard.Resolution =
        if (shared == EventConflictGuard.Resolution.PERSONAL_ONLY && guestsEdited) EventConflictGuard.Resolution.CONFLICT else shared

    /** Whether Proton's guests ([protonGuests], from [of]) are still the ones the last sync recorded ([baseline]). */
    fun unchangedOnProton(baseline: String?, protonGuests: String): Boolean = baseline != null && baseline == protonGuests
}
