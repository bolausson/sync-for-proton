package me.proton.sync.contacts.filter

/**
 * What one sync should do about the contacts a filter rule excludes but the phone still holds. Pure.
 *
 * Three sets go in and three come out, and the whole point is that they are NOT the same set:
 *  - `pending` is what the guard is currently holding, from earlier runs.
 *  - `stillExcluded` is every contact the rules still exclude, INCLUDING the ones the user rescued.
 *    It is the right answer to "may this hold be released?", so it is what prunes `pending`.
 *  - `toAsk` is only the contacts it is legitimate to ask about: excluded, on the phone, and NOT rescued.
 *    It is the only set that may be held, counted in the prompt, or deleted.
 *
 * Using `stillExcluded` where `toAsk` belongs is what made a rescue impossible: the rescued ids went
 * straight back into the pending set on the next sync, so "Keep on phone" cleared a prompt that
 * immediately came back, and a later "Delete from phone" then deleted contacts the user had rescued,
 * because they were sitting in the confirmed set.
 */
internal data class FilterRemovalPlan(
    /** Holds to release: the rules no longer exclude these. */
    val prune: Set<String>,
    /** Ids to hold and count in the prompt. Empty when there is nothing to ask. */
    val ask: Set<String>,
    /** Ids to remove from the phone now, because the user confirmed exactly these with "Delete from phone". */
    val delete: Set<String>,
    /** True when no question is left: the guard's held set for this account is cleared and the prompt cancelled. */
    val clear: Boolean
)

/**
 * [pending] pruned by [stillExcluded], then the confirmed removals, and the ask for the rest.
 *
 * [confirmed] are the ids "Delete from phone" confirmed and the phone has not removed yet
 * (RemoteDeletionGuard.confirmedIds, 2.2.10): only those are removed, so a rule edited after the prompt cannot widen an
 * answer the user never gave, and only from [toAsk], so a rescued contact is never removed even if a stale set still
 * names it. The rest of [toAsk] is asked about in the same sync. Until 2.2.10 the answer was a flag over [pending]: while
 * it stood, nothing else was asked, and it was spent after the run whatever the removal did, so one that failed was asked
 * about again (FilterRemovalFailures).
 */
internal fun planFilterRemovals(
    pending: Set<String>,
    stillExcluded: Set<String>,
    toAsk: Set<String>,
    confirmed: Set<String>
): FilterRemovalPlan {
    val prune = pending - stillExcluded
    val delete = toAsk.filterTo(LinkedHashSet()) { it in confirmed }
    val ask = toAsk.filterTo(LinkedHashSet()) { it !in confirmed }
    return FilterRemovalPlan(prune, ask, delete, clear = ask.isEmpty())
}

/** What one approved filter removal did to the contact's phone row (B-107, B-049). */
internal enum class FilterRowOutcome {
    /** Deleted, as approved. */
    REMOVED,

    /** Not there any more: off the phone, as approved. */
    GONE,

    /** Holds a phone edit Proton has not had yet, or is a phone deletion not sent yet: left for the upload. */
    EDITED,

    /** There, with no pending edit, and still the delete matched nothing: left, and logged (B-049's open question). */
    UNMATCHED,
}

/**
 * [deletedRows] is what the delete guarded by DIRTY = 0 removed; [dirtyAfter], read only when it removed nothing, is
 * the row's DIRTY flag then (null: no such row).
 */
internal fun filterRowOutcome(deletedRows: Int, dirtyAfter: Int?): FilterRowOutcome = when {
    deletedRows > 0 -> FilterRowOutcome.REMOVED
    dirtyAfter == null -> FilterRowOutcome.GONE
    dirtyAfter != 0 -> FilterRowOutcome.EDITED
    else -> FilterRowOutcome.UNMATCHED
}
