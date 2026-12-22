package me.proton.sync.calendar

/**
 * An event the one-time repair reset (BlankEventRepair, 2.2.9) is downloaded again before its edit may go up (B-113,
 * 2.2.10).
 *
 * The repair finds the events a missing key left blank under 2.2.8, or every synced event on an account with a
 * post-quantum key, where 2.2.8 also left them stale, and resets their stored modify time to [RESET_STAMP] so the next
 * download re-applies them from Proton. A row with an unsent edit is taken too: the download runs before the upload, and
 * the collision guard (EventConflictGuard) then gives a reminder or colour edit Proton's own title, description and
 * location back with the edit kept (PendingPersonalPart), and holds any other edit for the user's choice. That only works
 * when the download does re-apply the row. When it misses it (a per-event request that failed, a listing that failed, an
 * event outside a custom range, which the windowed listing never names), 2.2.9's upload still sent the row as it was,
 * blank or stale, over Proton's title, description and location.
 *
 * So an update of a mapping whose stamp is still [RESET_STAMP] waits ([waitsForDownload]): its row stays dirty and goes
 * once a download has re-applied it, which stamps Proton's change time (always above 0, CalendarSyncAdapter
 * .buildFetchedMapping). Two uploads never wait: a "Keep mine" answer to the collision prompt, the user's choice of the
 * phone's version, and an answer to an invitation, which sends this account's answer and its own reminders and colour,
 * nothing of the event. A new occurrence of a series still at the mark waits too ([occurrenceWaits]): it is made from the
 * series' row. The download fetches by id the reset rows with an unsent edit that its own fetch did not bring
 * ([pendingIds]), the series of an edited occurrence included, on every calendar, one Proton has not changed (its
 * unchanged-skip) too, so a row outside a custom range, or one whose request failed, is re-applied in the same run instead
 * of waiting for good; a row that cannot be applied at all (an event no key of the account opens) is fetched again at each
 * sync and waits, without a failed run of its own once every key of the account is loaded (DecryptionFailures).
 *
 * The mark only says "reset", not "changed on Proton": a dirty reset row whose Proton copy is still the one the phone had
 * ([unchangedOnProton]: the same shared fields as the row's baseline, the same guests, or since 2.2.10 Proton's guests still
 * the recorded ones) is not re-applied, its mapping is stamped and its edit goes up, instead of a "changed on both sides"
 * prompt about a change nobody made. And when a series still at the mark is re-applied, the new occurrences made from its
 * blank or stale row on the phone take the restored title, description and location where they still hold the series' old
 * ones ([copiedFields]). A deletion is never held: it sends nothing of the row. Pure, so it is tested without a device.
 */
internal object RepairHold {

    /** The stored modify time the repair leaves on a mapping it reset; a download always stamps one above it. */
    const val RESET_STAMP = 0L

    /**
     * Whether an update of a mapping with stored modify time [lastModified] waits for its download. [keepMine]: the user
     * chose "Keep mine". [answerOnly]: the event is an invitation (the mapping's IsOrganizer is 0), whose upload sends this
     * account's answer and, since 2.2.10, its own reminders and colour, nothing of the event itself.
     */
    fun waitsForDownload(lastModified: Long, keepMine: Boolean, answerOnly: Boolean = false): Boolean =
        lastModified == RESET_STAMP && !keepMine && !answerOnly

    /** Whether the create of a new occurrence waits: its series' mapping ([seriesLastModified], null for none) is still reset. */
    fun occurrenceWaits(seriesLastModified: Long?): Boolean = seriesLastModified == RESET_STAMP

    /** One mapping of a calendar as [pendingIds] reads it. */
    class Mapping(val protonEventId: String, val androidEventId: Long?, val lastModified: Long)

    /**
     * The Proton ids of [mappings] the download fetches by id: reset by the repair, with a local row that has an unsent edit
     * ([dirtyRowIds]), and not among the events this run's own fetch brought ([fetchedIds]). [skips] leaves out the ones
     * the collision guard owns (a prompt waiting, or "Keep mine"), which the download would leave alone anyway.
     */
    fun pendingIds(
        mappings: Collection<Mapping>,
        fetchedIds: Set<String>,
        dirtyRowIds: Set<Long>,
        skips: (String) -> Boolean = { false }
    ): List<String> = mappings
        .filter { m ->
            m.lastModified == RESET_STAMP && m.androidEventId != null && m.androidEventId in dirtyRowIds &&
                m.protonEventId !in fetchedIds && !skips(m.protonEventId)
        }
        .map { it.protonEventId }
        .distinct()

    /** Whether a by-id fetch that got HTTP [httpCode] (Proton's [errorBody]) found the event gone: the deletion pass decides then. */
    fun eventGone(httpCode: Int, errorBody: String?): Boolean =
        httpCode == 404 || (errorBody != null && hasErrorCode(errorBody, 2501))

    /** The reason a run gives when it could not fetch an event the repair reset that has an unsent edit. */
    fun fetchFailedReason(httpCode: Int?): String =
        "An event edited on this phone could not be downloaded again before its upload, so the edit was not sent yet" +
            (httpCode?.let { ": HTTP $it" } ?: "")

    /**
     * Whether Proton's copy of a reset event is still the one the phone's row was last synced with, so its edit goes up
     * without a re-apply: [asWritten], the row's shared columns as a download of Proton's copy would leave them
     * (CalendarMapper.sharedValuesAsWritten), fingerprint to the row's [baseline] (EventConflictGuard), and Proton's
     * guests are the phone's ([protonGuests], [phoneGuests], from [guests]), as the fingerprint leaves the guests out and an
     * organiser's update sends the phone's list. Since 2.2.10 Proton's guests may also be the ones the last sync recorded
     * ([guestsUnchanged], GuestBaseline.unchangedOnProton) while the phone's differ: a guest added or removed on the phone is
     * then that row's own edit, which goes up as it is, instead of a "changed on both sides" prompt about a change nobody
     * made on Proton. Without a baseline nothing is known, and the collision guard decides.
     */
    fun unchangedOnProton(
        baseline: String?,
        asWritten: List<String?>,
        protonGuests: Set<String>,
        phoneGuests: Set<String>,
        guestsUnchanged: Boolean = false
    ): Boolean = baseline != null && EventConflictGuard.fingerprintOf(asWritten) == baseline &&
        (protonGuests == phoneGuests || guestsUnchanged)

    /** The guests among [emails] for [unchangedOnProton]: real addresses, lowercased, without this account's own ([own]). */
    fun guests(emails: Collection<String?>, own: Set<String>): Set<String> = emails
        .mapNotNull { it?.trim()?.lowercase() }
        .filter { it.contains('@') && it !in own }
        .toSet()

    /**
     * The fields of a new occurrence row (title, description, location, in [occurrence]) that a re-apply of its reset
     * series gives the series' restored value, by index: the ones that still hold what the series' row held before
     * ([seriesBefore]), which the calendar app copied when the occurrence was made, where the series now holds another
     * ([seriesAfter]). A field the user changed for that one occurrence is left alone. Blank and absent are the same.
     */
    fun copiedFields(occurrence: List<String?>, seriesBefore: List<String?>, seriesAfter: List<String?>): Map<Int, String?> {
        val out = LinkedHashMap<Int, String?>()
        for (i in occurrence.indices) {
            val before = seriesBefore.getOrNull(i).normalized()
            val after = seriesAfter.getOrNull(i)
            if (occurrence[i].normalized() == before && after.normalized() != before) out[i] = after
        }
        return out
    }

    private fun String?.normalized(): String = this?.trim().orEmpty()
}
