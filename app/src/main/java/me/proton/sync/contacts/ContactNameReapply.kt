package me.proton.sync.contacts

import android.content.SharedPreferences
import me.proton.sync.SyncPreferences

/**
 * The contacts a change of the name mode (ContactNameMode) has not reached yet (B-113, 2.2.10).
 *
 * Changing the mode sets an account-wide flag (ContactNameMode.needsReapply), and the next sync fetches and rewrites
 * every contact on the phone that Proton has no structured name for. Through 2.2.9 the flag was cleared once that pass
 * had run, whatever became of each contact: one whose card did not decrypt because a key was missing that run (a
 * post-quantum account's key, say), one whose card was not fetched, one with an edit not sent yet, or the rest of the
 * pass after the sync was stopped, kept the old layout until it next changed on Proton, because a later sync saw it
 * unchanged. Now the pass records which contacts it wrote ([next]), and those it did not reach are kept here by their
 * Proton id: each later sync fetches them again ([owed]) until their card is written with the mode, is out of scope
 * (Proton gave it a structured name, a rule took it off the phone, it is gone), or cannot be decrypted with every key
 * of the account loaded. Proton ids, which mean nothing to a backup restored on another phone, so not in a backup.
 */
internal object ContactNameReapply {

    /** The Proton ids still waiting for the name mode. */
    fun owed(prefs: SharedPreferences, accountName: String): Set<String> =
        prefs.getStringSet(SyncPreferences.contactNameReapplyOwedKey(accountName), null)?.toSet().orEmpty()

    /** Whether contact [protonId] still waits for the name mode ([owed]): its rows are as the mode before wrote them. */
    fun isOwed(prefs: SharedPreferences, accountName: String, protonId: String): Boolean =
        prefs.getStringSet(SyncPreferences.contactNameReapplyOwedKey(accountName), null)?.contains(protonId) == true

    /**
     * What is still owed after a pass: of [scope], the contacts the pass had to re-apply the mode to (the flag's, or
     * those still owed, on the phone and without a structured name on Proton), those it did not settle ([settled]:
     * written with the mode, or nothing to write for good).
     */
    fun next(scope: Set<String>, settled: Set<String>): Set<String> = scope - settled

    /** Keep [owed] for the next sync; writes nothing when that is unchanged, and removes the key when nothing is owed. */
    fun store(prefs: SharedPreferences, accountName: String, owed: Set<String>) {
        if (owed(prefs, accountName) == owed) return
        val key = SyncPreferences.contactNameReapplyOwedKey(accountName)
        if (owed.isEmpty()) prefs.edit().remove(key).apply() else prefs.edit().putStringSet(key, HashSet(owed)).apply()
    }
}
