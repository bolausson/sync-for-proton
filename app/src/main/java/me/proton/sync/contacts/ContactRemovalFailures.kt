package me.proton.sync.contacts

import android.content.SharedPreferences
import me.proton.sync.SyncPreferences

/**
 * A contact this phone could not remove although it is no longer on Proton (B-018, 2.2.10): one deleted on Proton
 * (ContactsSyncAdapter.applyServerDeletions), or an orphan, a row of the address book that nothing on Proton stands for
 * any more (sweepOrphanedLocalContacts). Through 2.2.9 the failure was a log line: the removal was tried again at every
 * sync, every sync reported success, and nothing told the user why a contact deleted on Proton stayed on the phone.
 *
 * Now each failure counts a strike for its raw contact, and only the first [MAX_REPORTED_FAILURES] fail their run with
 * [reason], as a deletion Proton refuses does (ContactDeletionFailures, 2.2.0): a row the phone never lets go cannot fail
 * every sync. It is still tried again at every sync. From the third failure on, a lasting notice names the contact
 * ([failedForGood], [ContactDeletionFailures.notice]), because Android's own retries of the failed runs use the three up
 * within minutes and the next run clears the failure notification (the owner's reason for that notice in 2.2.0). The
 * strikes of a contact go once it is removed or is no longer to be removed ([retain]), and what the notice named is kept
 * ([noticedIds]) so it is posted once, brought up to date while shown and withdrawn once nothing is left.
 */
internal object ContactRemovalFailures {

    /** How many syncs one removal that fails fails, at most. */
    const val MAX_REPORTED_FAILURES = ContactUploadRefusals.MAX_ATTEMPTS

    /**
     * The reason a run records (SyncUtils.recordSwallowedFailure adds the exception's network cause, which a provider
     * failure has none of). Nothing of the contact is in it.
     */
    const val REASON = "Could not remove a contact from this phone that is no longer on Proton"

    /** Whether a removal that failed for the [failures]th time, this one included ([recordFailure]), fails its run. */
    fun failsRun(failures: Int): Boolean = failures in 1..MAX_REPORTED_FAILURES

    /**
     * The raw contacts whose removal fails as a provider error would (ContactsSyncAdapter.removeRawContact), for B-018's
     * device check: set only by the debug fixture contact-fixture removal-fault (ContactGroupFixture), which
     * SyncSettingsActivity.handleDebugCommand never runs in a release build; null otherwise, and again when the app's
     * process ends.
     */
    @Volatile
    var debugFailing: Set<Long>? = null

    /** Throws for a raw contact [debugFailing] names. */
    fun failIfDebugFault(rawContactId: Long) {
        if (debugFailing?.contains(rawContactId) == true) {
            throw IllegalStateException("contact-fixture removal-fault: removing raw contact $rawContactId fails")
        }
    }

    // ---- Stored per parent account (the key suffix keeps account renames working) ----------

    /** Count one more failed removal of [rawContactId], and return how many it has met. */
    fun recordFailure(prefs: SharedPreferences, accountName: String, rawContactId: Long): Int {
        val key = SyncPreferences.contactRemoveStrikesKey(accountName)
        val strikes = ContactUploadRefusals.parseStrikes(prefs.getString(key, null)).toMutableMap()
        val failures = (strikes[rawContactId] ?: 0) + 1
        strikes[rawContactId] = failures
        prefs.edit().putString(key, ContactUploadRefusals.formatStrikes(strikes)).apply()
        return failures
    }

    /** Keep only the failures of the removals [keep] accepts; writes nothing when none goes. */
    fun retain(prefs: SharedPreferences, accountName: String, keep: (Long) -> Boolean) {
        val key = SyncPreferences.contactRemoveStrikesKey(accountName)
        val strikes = ContactUploadRefusals.parseStrikes(prefs.getString(key, null) ?: return)
        val kept = strikes.filterKeys(keep)
        if (kept.size == strikes.size) return
        val edit = prefs.edit()
        if (kept.isEmpty()) edit.remove(key) else edit.putString(key, ContactUploadRefusals.formatStrikes(kept))
        edit.apply()
    }

    // ---- The lasting notice (ContactsSyncAdapter.noticeFailedRemovals) ---------------------------------------------

    /** The raw contact ids whose removal failed [MAX_REPORTED_FAILURES] times or more: the lasting notice names them. */
    fun failedForGood(prefs: SharedPreferences, accountName: String): Set<Long> =
        ContactUploadRefusals.parseStrikes(prefs.getString(SyncPreferences.contactRemoveStrikesKey(accountName), null))
            .filterValues { it >= MAX_REPORTED_FAILURES }.keys

    /** The raw contact ids the lasting notice named when a sync last settled it ([rememberNoticed]). */
    fun noticedIds(prefs: SharedPreferences, accountName: String): Set<Long> =
        prefs.getString(SyncPreferences.contactRemoveNoticedKey(accountName), null).orEmpty()
            .split(',').mapNotNull { it.trim().toLongOrNull() }.toSet()

    /** Keep [now] as what the notice names, whatever a sync decided about it; writes nothing when that is unchanged. */
    fun rememberNoticed(prefs: SharedPreferences, accountName: String, now: Set<Long>) {
        if (noticedIds(prefs, accountName) == now) return
        val key = SyncPreferences.contactRemoveNoticedKey(accountName)
        if (now.isEmpty()) prefs.edit().remove(key).apply()
        else prefs.edit().putString(key, now.sorted().joinToString(",")).apply()
    }

    /**
     * Forget what the notice named, so the next sync posts it again: for an account rename, which takes the notice down
     * (its id is built from the account name) while the counts move to the new name (ProtonSyncApp).
     */
    fun forgetNoticed(prefs: SharedPreferences, accountName: String) {
        prefs.edit().remove(SyncPreferences.contactRemoveNoticedKey(accountName)).apply()
    }

    /**
     * The counts and the notice's list of [accountName], for the paths that wipe its contacts from the phone
     * (RemoteDeletionGuard.forgetHolds, 2.2.10): the rows they were about are gone, and with contacts sync switched off
     * no later sync would settle them, so the lasting notice stayed up for good.
     */
    fun forgetAll(prefs: SharedPreferences, accountName: String) {
        prefs.edit()
            .remove(SyncPreferences.contactRemoveStrikesKey(accountName))
            .remove(SyncPreferences.contactRemoveNoticedKey(accountName))
            .apply()
    }
}
