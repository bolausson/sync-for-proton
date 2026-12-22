package me.proton.sync.calendar

/**
 * What the removal of a calendar deleted on Proton does with its events still on the phone
 * (CalendarSyncAdapter.removeCalendarsGoneFromServer), pure so every case is tested without a phone (2.2.10, related to
 * B-020). [ask]: events no answer covers, held for the question (a removed calendar is always asked about, however few
 * events it had); [waiting]: when nothing is to be asked, the events "Delete from phone" confirmed that the phone has not
 * removed yet: the calendar stays, and the confirmed pass (applyConfirmedRemoteDeletions) tries them again at every sync
 * without asking. Both empty: nothing of it is left to remove, and the calendar goes (or stays for the events kept on
 * the phone, or for its rows of its own).
 *
 * Until 2.2.10 the answer was a flag that the confirmed pass cleared before this step, so a confirmed event the phone
 * could not remove was asked about again here in the same sync, after a second removal through Events/<id>, which
 * ignores the account.
 */
internal data class RemovedCalendarStep(val ask: Set<String>, val waiting: Set<String>)

/** [nonKept]: the calendar's mapped events with a row on the phone, not kept with "Keep on phone"; [confirmed]: RemoteDeletionGuard.confirmedIds. */
internal fun removedCalendarStep(nonKept: Set<String>, confirmed: Set<String>): RemovedCalendarStep {
    val ask = nonKept.filterTo(LinkedHashSet()) { it !in confirmed }
    return RemovedCalendarStep(ask, if (ask.isEmpty()) nonKept else emptySet())
}
