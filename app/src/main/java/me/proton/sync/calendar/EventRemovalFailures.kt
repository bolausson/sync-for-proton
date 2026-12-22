package me.proton.sync.calendar

import android.content.SharedPreferences
import me.proton.sync.SyncPreferences
import me.proton.sync.contacts.ContactDeletionFailures
import me.proton.sync.contacts.ContactRemovalFailures

/**
 * An event Proton no longer has that this phone could not remove (2.2.10, B-018 for the calendar): one gone from Proton
 * that the deletion pass removes at once (CalendarSyncAdapter.deleteVanishedEvents), or one the user confirmed with
 * "Delete from phone" (applyConfirmedRemoteDeletions). Until 2.2.10 the failure was a log line: the event stayed on the
 * phone, its mapping too, every sync reported success, and nothing told the user why an event deleted on Proton was still
 * there.
 *
 * Now it gets the treatment B-018 gave contacts (ContactRemovalFailures): each failure counts a strike for the event's
 * Proton id, and only the first [MAX_REPORTED_FAILURES] fail their run with [REASON] ([failsRun]), so an event the phone
 * never lets go does not fail every sync. While a failure still fails its run, the removal is tried again at the next
 * sync: the calendar's download cursor is not saved (CalendarSyncAdapter.persistModelEventId) for one the deletion pass
 * met, and a confirmed one is tried at every sync anyway, by the confirmed pass alone (planServerDeletions leaves it to
 * that pass), so each sync counts it once. From the third failure on, a lasting notice names the event
 * ([givenUp], [notice]), because Android's own retries of the failed runs use the three up within minutes and the next
 * run clears the failure notification (the owner's reason for these notices since 2.2.0). That is the give-up: the runs
 * stop failing, the cursor is saved again (the deletion pass tries the event again whenever it next runs for its
 * calendar), and a confirmed removal stays confirmed, so it is still tried at every sync and never asked about again
 * (RemoteDeletionGuard).
 *
 * The strikes are kept per Proton event id under event_remove_strikes_<account> ("protonEventId:n,...", the codec of
 * DeletionPassRefusals): the row's Android id is not needed to find it again, and a Proton id is never given to another
 * event. They go once the event is no longer to be removed: at the end of every calendar sync for one whose mapping no
 * longer names a row (removed at last, by whichever pass) or that the user kept with "Keep on phone"
 * (CalendarSyncAdapter.settleEventRemovalFailures, [retainStillToRemove]); at its calendar's pass also for one Proton
 * lists again (CalendarSyncAdapter.forgetSettledRemovalFailures, [retain]); and with the paths that wipe the account's
 * calendar data (RemoteDeletionGuard.forgetHolds, [forgetAll]). The parallel calendars count into one list, so it is read
 * and written under this object's lock. What the notice named is kept under event_remove_noticed_<account> ([noticedIds]),
 * so it is posted once, brought up to date while shown and withdrawn once nothing is left. Pure apart from the
 * preferences.
 */
internal object EventRemovalFailures {

    /** How many syncs one removal that fails fails, at most: as many as a contact's (B-018). */
    const val MAX_REPORTED_FAILURES = ContactRemovalFailures.MAX_REPORTED_FAILURES

    /**
     * The reason a run records (SyncUtils.recordSwallowedFailure adds the exception's network cause, which a provider
     * failure has none of). Nothing of the event is in it; it shows as the unexpected-error text, as the contacts' does.
     */
    const val REASON = "Could not remove an event from this phone that is no longer on Proton"

    /** Whether a removal that failed for the [failures]th time, this one included ([recordFailure]), fails its run. */
    fun failsRun(failures: Int): Boolean = failures in 1..MAX_REPORTED_FAILURES

    /**
     * The Android event ids whose removal fails as a provider error would (CalendarSyncAdapter.deleteEventRow), for this
     * change's device check: set only by the debug verb `tools/debug/sync-debug.sh remote-removal <account> fault`
     * (settings.RemoteRemovalDebug), which SyncSettingsActivity.handleDebugCommand never runs in a release build; null
     * otherwise, and again when the app's process ends.
     */
    @Volatile
    var debugFailing: Set<Long>? = null

    /** Throws for a row [debugFailing] names. */
    fun failIfDebugFault(androidEventId: Long) {
        if (debugFailing?.contains(androidEventId) == true) {
            throw IllegalStateException("remote-removal fault: removing event row $androidEventId fails")
        }
    }

    // ---- Stored per account (the key suffix keeps account renames working) ---------------------------------------

    /**
     * Count one more failed removal of [protonEventId], and return how many it has met. One that cannot be stored
     * (DeletionPassRefusals.countable) is not stored and always meets its first, so it fails every run it comes in, as
     * every such failure was meant to be reported.
     */
    @Synchronized
    fun recordFailure(prefs: SharedPreferences, accountName: String, protonEventId: String): Int {
        if (!DeletionPassRefusals.countable(protonEventId)) return 1
        val key = SyncPreferences.eventRemoveStrikesKey(accountName)
        val strikes = DeletionPassRefusals.parseStrikes(prefs.getString(key, null)).toMutableMap()
        val failures = (strikes[protonEventId] ?: 0) + 1
        strikes[protonEventId] = failures
        prefs.edit().putString(key, DeletionPassRefusals.formatStrikes(strikes)).apply()
        return failures
    }

    /**
     * The end of a calendar sync (CalendarSyncAdapter.noticeFailedEventRemovals): only the failures of the events still to
     * be removed stay, those whose mapping still names a row ([mappedToRow]) and that the user did not keep with "Keep on
     * phone" ([kept], RemoteDeletionGuard.keptIds). Kept ones go here too (2.2.10, B-018 for the calendar), not only at
     * their calendar's pass: once the question is answered nothing waits, so an unchanged calendar takes its skip and that
     * pass does not run, and the lasting notice would go on naming an event the user chose to keep until something changed
     * in that calendar on Proton. Writes nothing when none goes.
     */
    fun retainStillToRemove(prefs: SharedPreferences, accountName: String, mappedToRow: Set<String>, kept: Set<String>) =
        retain(prefs, accountName) { it in mappedToRow && it !in kept }

    /** Keep only the failures of the removals [keep] accepts; writes nothing when none goes. */
    @Synchronized
    fun retain(prefs: SharedPreferences, accountName: String, keep: (String) -> Boolean) {
        val key = SyncPreferences.eventRemoveStrikesKey(accountName)
        val strikes = DeletionPassRefusals.parseStrikes(prefs.getString(key, null) ?: return)
        val kept = strikes.filterKeys(keep)
        if (kept.size == strikes.size) return
        val edit = prefs.edit()
        if (kept.isEmpty()) edit.remove(key) else edit.putString(key, DeletionPassRefusals.formatStrikes(kept))
        edit.apply()
    }

    /** Every event with failures counted, by Proton id, to how many. */
    @Synchronized
    fun counts(prefs: SharedPreferences, accountName: String): Map<String, Int> =
        DeletionPassRefusals.parseStrikes(prefs.getString(SyncPreferences.eventRemoveStrikesKey(accountName), null))

    /**
     * Those of [confirmed] (the removals "Delete from phone" confirmed, RemoteDeletionGuard.confirmedIds) not given up
     * yet: never tried, or failed fewer than [MAX_REPORTED_FAILURES] times. While one is, no calendar of the account takes
     * its unchanged-skip, as while a question waits (RemoteDeletionGuard.unsettledCount), so every calendar Proton lists
     * checks its events against Proton's list before the confirmed ones are removed. Once each has been given up, the
     * skip comes back; the removal is still tried at every sync.
     */
    fun notGivenUp(prefs: SharedPreferences, accountName: String, confirmed: Set<String>): Set<String> {
        if (confirmed.isEmpty()) return emptySet()
        val strikes = counts(prefs, accountName)
        return confirmed.filterTo(java.util.TreeSet()) { (strikes[it] ?: 0) < MAX_REPORTED_FAILURES }
    }

    // ---- The lasting notice (CalendarSyncAdapter.settleEventRemovalFailures) -------------------------------------

    /**
     * The Proton ids of the events whose removal failed [MAX_REPORTED_FAILURES] times or more: their failures fail no sync
     * any more, so the lasting notice names them, until each is removed or no longer to be removed.
     */
    fun givenUp(prefs: SharedPreferences, accountName: String): Set<String> =
        counts(prefs, accountName).filterValues { it >= MAX_REPORTED_FAILURES }.keys.toCollection(java.util.TreeSet())

    /**
     * What becomes of the lasting notice after a calendar sync: the contacts' rule itself (ContactDeletionFailures.noticeOf),
     * with [noticed] the events it named when a sync last settled it ([noticedIds]) and [now] those given up at the end of
     * this one ([givenUp]). Posted when one joined; brought up to date when one left while it is still up ([shown], asked
     * only then); withdrawn once none is left; otherwise left as it is.
     */
    fun notice(noticed: Set<String>, now: Set<String>, shown: () -> Boolean): ContactDeletionFailures.Notice =
        ContactDeletionFailures.noticeOf(noticed, now, shown)

    /** The Proton event ids the lasting notice named when a sync last settled it ([rememberNoticed]). */
    fun noticedIds(prefs: SharedPreferences, accountName: String): Set<String> =
        prefs.getString(SyncPreferences.eventRemoveNoticedKey(accountName), null).orEmpty()
            .split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    /** Keep [now] as what the notice names, whatever a sync decided about it; writes nothing when that is unchanged. */
    fun rememberNoticed(prefs: SharedPreferences, accountName: String, now: Set<String>) {
        if (noticedIds(prefs, accountName) == now) return
        val key = SyncPreferences.eventRemoveNoticedKey(accountName)
        if (now.isEmpty()) prefs.edit().remove(key).apply()
        else prefs.edit().putString(key, now.sorted().joinToString(",")).apply()
    }

    /**
     * Forget what the notice named, so the next calendar sync posts it again: for an account rename, which takes the notice
     * down (its id is built from the account name) while the counts move to the new name (ProtonSyncApp).
     */
    fun forgetNoticed(prefs: SharedPreferences, accountName: String) {
        prefs.edit().remove(SyncPreferences.eventRemoveNoticedKey(accountName)).apply()
    }

    /** The counts and the notice's list of [accountName], for the paths that wipe its calendar data (RemoteDeletionGuard.forgetHolds). */
    @Synchronized
    fun forgetAll(prefs: SharedPreferences, accountName: String) {
        prefs.edit()
            .remove(SyncPreferences.eventRemoveStrikesKey(accountName))
            .remove(SyncPreferences.eventRemoveNoticedKey(accountName))
            .apply()
    }
}
