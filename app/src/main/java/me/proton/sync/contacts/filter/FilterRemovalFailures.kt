package me.proton.sync.contacts.filter

import android.content.SharedPreferences
import me.proton.sync.SyncPreferences
import me.proton.sync.contacts.ContactRemovalFailures
import me.proton.sync.contacts.ContactUploadRefusals

/**
 * A contact filter removal that "Delete from phone" confirmed and that this phone could not carry out (2.2.10, related to
 * B-020): the removal threw, or matched nothing although the row is there with no edit not sent yet
 * ([FilterRowOutcome.UNMATCHED]). Until 2.2.10 the answer was spent after its run whatever happened, so the same question
 * came back at the next sync, and nothing said why.
 *
 * Now the confirmation stays (RemoteDeletionGuard.confirmedIds) and the removal is tried again at the next sync without
 * asking. Each failure counts a strike for the raw contact and fails its run with [REASON], as B-018's failures do
 * (ContactRemovalFailures), and the third gives the confirmation up ([settle]): this flow has no lasting notice, so the
 * question coming back is how the user learns that the contact is still on the phone; Keep on phone ends it, and Delete
 * from phone gives it [GIVE_UP_AT] tries more, as its strikes go with the give-up. A contact's strikes also go when it is
 * removed or no longer to be removed: only the failures of the pass that settles them stay. A removal held back because
 * the row has an edit not sent yet is no failure: B-107 spends its answer, as before. Pure apart from the preferences.
 */
internal object FilterRemovalFailures {

    /** The failure that gives a confirmation up: the third, B-018's limit (ContactRemovalFailures). */
    const val GIVE_UP_AT = ContactRemovalFailures.MAX_REPORTED_FAILURES

    /** The reason a failed run records. Nothing of the contact is in it; it shows as the unexpected-error text. */
    const val REASON = "Could not remove a contact from this phone that a contact rule excludes"

    /**
     * What one pass's failures leave: [stillConfirmed], the Proton ids that stay confirmed and are tried again;
     * [givenUp], those whose confirmation ends, to be asked about again; [strikes], the counts to keep, by raw contact id.
     */
    data class Outcome(val stillConfirmed: Set<String>, val givenUp: Set<String>, val strikes: Map<Long, Int>)

    /**
     * Pure: [failed], the confirmed removals that failed in one pass (Proton id to raw contact id), each one more strike
     * over [before]; below [GIVE_UP_AT] it stays confirmed, at it the confirmation is given up and its count goes. Only
     * the counts of this pass's failures are kept: a contact removed, or no longer to be removed, loses its count.
     */
    fun outcome(before: Map<Long, Int>, failed: Map<String, Long>): Outcome {
        val counts = failed.values.toSet().associateWith { (before[it] ?: 0) + 1 }
        val still = failed.filterTo(LinkedHashMap()) { (_, raw) -> counts.getValue(raw) < GIVE_UP_AT }.keys
        return Outcome(still, failed.keys - still, counts.filterValues { it < GIVE_UP_AT })
    }

    /** [outcome] for [accountName]'s stored counts, which are written back; nothing is written when they stay as they are. */
    @Synchronized
    fun settle(prefs: SharedPreferences, accountName: String, failed: Map<String, Long>): Outcome {
        val key = SyncPreferences.contactFilterRemoveStrikesKey(accountName)
        val before = ContactUploadRefusals.parseStrikes(prefs.getString(key, null))
        val result = outcome(before, failed)
        if (result.strikes != before) {
            if (result.strikes.isEmpty()) prefs.edit().remove(key).apply()
            else prefs.edit().putString(key, ContactUploadRefusals.formatStrikes(result.strikes)).apply()
        }
        return result
    }

    /** How many failures each raw contact has, for the debug verb that shows them (filter-removal show). */
    fun counts(prefs: SharedPreferences, accountName: String): Map<Long, Int> =
        ContactUploadRefusals.parseStrikes(prefs.getString(SyncPreferences.contactFilterRemoveStrikesKey(accountName), null))

    /**
     * Every count of [accountName]: for the paths that wipe its contacts (RemoteDeletionGuard.forgetHolds) and filtering
     * switched off, which end every confirmation of this flow.
     */
    @Synchronized
    fun forgetAll(prefs: SharedPreferences, accountName: String) {
        prefs.edit().remove(SyncPreferences.contactFilterRemoveStrikesKey(accountName)).apply()
    }
}
