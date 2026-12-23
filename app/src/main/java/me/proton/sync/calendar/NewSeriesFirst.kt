package me.proton.sync.calendar

/**
 * A new repeating event and a changed occurrence of it, both made on the phone before the first sync, go up one after the
 * other, the series first (2.2.12).
 *
 * The upload sends its rows three at a time, in no order. An occurrence goes up under its series' UID, and a series made on
 * the phone has none until its own upload gives it one: read before that, the occurrence got a UID of its own. Proton then had
 * two events, the series with the old time and the moved occurrence beside it, and a guest two invitations.
 *
 * So the upload sends such occurrences once every other row is through ([later]), when the series is on Proton and its UID
 * known, and one whose series did not get there waits for the next sync with it ([waits]). Pure, so it is tested without a
 * device.
 */
internal object NewSeriesFirst {

    /**
     * Of the run's [rows] the occurrences of a series among them, by row: they go up last. Of one that is on Proton already too: where the
     * answer to its upload was lost, its guests get the invitation in this run, and one of a changed date before it was an update of an event they
     * had never heard of.
     */
    fun later(rows: List<DirtyRow>): Set<Long> {
        val series = rows.filter { it.deleted != 1 && it.originalId == null }.mapTo(HashSet()) { it.androidEventId }
        return rows.filter { it.deleted != 1 && it.originalId in series }.mapTo(HashSet()) { it.androidEventId }
    }

    /** [rows] as the upload sends them, one list after the other: those of [later] last. */
    fun inOrder(rows: List<DirtyRow>, later: Set<Long>): List<List<DirtyRow>> =
        rows.partition { it.androidEventId !in later }.toList().filter { it.isNotEmpty() }

    /**
     * Whether an occurrence of [later] waits for the next sync: it is new ([mapped] false: no Proton event of its own), and its
     * series is still to go up ([seriesMapped] false, its row still changed, [seriesPending]). Not where the series was given
     * up: the occurrence then goes as it always did. Not a [cancelled] one, which asks for its series' upload itself.
     */
    fun waits(cancelled: Boolean, mapped: Boolean, seriesMapped: Boolean, seriesPending: Boolean): Boolean =
        !cancelled && !mapped && !seriesMapped && seriesPending
}
