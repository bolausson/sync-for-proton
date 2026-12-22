package me.proton.sync.recovery

import android.accounts.Account
import android.accounts.AccountManager
import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import dagger.hilt.android.EntryPointAccessors
import me.proton.sync.FullResyncRecord
import me.proton.sync.ProtonSyncApp
import me.proton.sync.RemoteDeletionGuard
import me.proton.sync.SyncLog
import me.proton.sync.SyncNotificationHelper
import me.proton.sync.SyncPreferences
import me.proton.sync.SyncUtils
import me.proton.sync.account.PendingSessionEnds
import me.proton.sync.backup.BackupDependenciesEntryPoint
import me.proton.sync.calendar.BulkDeletionGuard
import me.proton.sync.calendar.DeletionPassRefusals
import me.proton.sync.calendar.StartOverEvents
import me.proton.sync.contacts.ContactConflictPrompts
import me.proton.sync.crypto.SecureStorage
import me.proton.sync.db.DatabaseEncryption

/**
 * "Sign in again" on the recovery screen (2.2.10): the one way out of a lost key ([DataRecovery.Reason.LOST]), on the user's
 * word only. The sync database nothing opens any more goes, with its passphrase, and every account's session, which the
 * same key had sealed. The accounts, all settings and every contact and event on the phone stay. The app then starts
 * normally with an empty database, each account asks to sign in, and its first sync downloads everything.
 *
 * What the first sync finds is the state after Android's "Clear storage" for the app, with the settings kept: rows on the
 * phone that no mapping knows. Three rules hold for it, whatever is on the phone:
 *  - Nothing is deleted on Proton because of this. The deletions held or confirmed for Proton named the old database's
 *    events, so they go ([clear]); no row that is missing on the phone has a mapping to be missed by.
 *  - Nothing that is only on the phone is lost. calendar.StartOverEvents links the events to Proton's again before any of
 *    them is downloaded or sent, and contacts.StartOverContacts keeps every contact whose copy did not come down. Both work
 *    from a mark written here.
 *  - Nothing leaves the phone before the user signed in again: no account has a session, and each account's sync waits as
 *    after a session Proton ended (B-023), with the same notification.
 *
 * The order makes a start-over that ends half way harmless: first everything about the accounts, on disk, then the database
 * file, then its passphrase (DatabaseEncryption.startOver). Until the file is gone the next start is in the recovery state
 * again, and the same button does the rest; after that the next start is a normal one.
 */
internal object StartOver {

    private const val TAG = "DataRecovery"

    /**
     * Starts over. Null when the app's next start is a normal one: it is done, or the data opens again after all and nothing
     * was given up. Else why it could not be done now, for the screen; the user can try again. Blocking, for a second or
     * two: not on the main thread. One at a time: a second press (on a screen opened again meanwhile) finds it done.
     */
    @Synchronized
    fun run(context: Context): DataRecovery.Reason? {
        when (val found = DataRecovery.look(context)) {
            null -> return opensAgain()
            DataRecovery.Reason.LOST -> Unit
            else -> return found
        }
        return try {
            // Asked before anything goes, not only by the database's own checks: what follows cannot be undone. An Android that
            // does not know the app's accounts yet lists none: their marks and sessions would stay as they are.
            check(DatabaseEncryption.accountsHere(context) != null) { "Android does not know the app's accounts" }
            if (DatabaseEncryption.keystoreSeals(context)) {
                // It works now, and may open what it did not a moment ago: before Android 12 a Keystore that does not answer
                // looks like one without the key.
                val now = DataRecovery.look(context)
                if (now != DataRecovery.Reason.LOST) return now ?: opensAgain()
            } else {
                dropKeyThatFails(context)
            }
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            val accounts = AccountManager.get(context).getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE)
            val names = accounts.map { it.name }
            SyncLog.w(TAG, "The user starts over: ${accounts.size} account(s) and all settings stay, their sessions and the sync database go")
            for (account in accounts) clear(context, prefs, account, names)
            DatabaseEncryption.startOverForUser(context)
            // Read once more: null, and the screen starts the app again.
            DataRecovery.look(context).also {
                if (it == null) DataRecovery.startedOver()
                SyncLog.i(TAG, "Started over: " + (it ?: "the app's next start has an empty sync database"))
            }
        } catch (e: Exception) {
            SyncLog.e(TAG, "Could not start over now", e)
            DataRecovery.Reason.NOT_ANSWERING.also { DataRecovery.enter(it) }
        }
    }

    /** Whether the first syncs of [accountName] after a start-over are still to come: its contacts and events are on the phone all the same. */
    fun isFresh(prefs: SharedPreferences, accountName: String): Boolean =
        prefs.contains(SyncPreferences.startOverEventsKey(accountName)) || prefs.getBoolean(SyncPreferences.startOverContactsKey(accountName), false)

    /**
     * The app starts with a new sync database while accounts of it are on the phone: its storage was cleared in Android's settings,
     * which leaves the accounts and their contacts and events (2.2.11, B-127). The first syncs of each then follow the rules of a
     * start-over, by the same marks: without them Proton's copy went over changes not sent yet, and contacts only this phone has
     * were removed as leftovers. Not for an account that has the marks already ([clear]), nor one with nothing on the phone, a new
     * one; where that cannot be read, as clearing the storage takes the permissions too, it counts as having some. Never throws.
     */
    fun markNewDatabase(context: Context) {
        try {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            // While Android does not know the app's account types it lists none of them: done at a start that does.
            val known = DatabaseEncryption.accountsHere(context) != null
            prefs.edit().apply { if (known) remove(MARKS_OWED) else putBoolean(MARKS_OWED, true) }.commit()
            for (account in AccountManager.get(context).getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE)) {
                if (isFresh(prefs, account.name) || !hasRows(context, account)) continue
                prefs.edit()
                    .putString(SyncPreferences.startOverEventsKey(account.name), StartOverEvents.newMark(prefs, account.name, System.currentTimeMillis()))
                    .putBoolean(SyncPreferences.startOverContactsKey(account.name), true)
                    // The setting that says the user chose this name went with the others. Without it the start-up migration renames
                    // an account not named by an address (ProtonSyncApp.migrateParentAccountNames), whose calendars it may not write
                    // without the permissions, and the start after that removed the account with every contact and event of it.
                    .putBoolean(SyncPreferences.displayNameUserChosenKey(account.name), true)
                    .commit()
                openRecords(prefs, account.name)
                SyncLog.w(TAG, "The app has a new sync database, but contacts or events of an account are on the phone: its first syncs link them")
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Whether an account's contacts and events are on the phone could not be told (${e.javaClass.simpleName})")
        }
    }

    /** [markNewDatabase] where an earlier start owed it, asked at every start. */
    fun markIfOwed(context: Context) {
        if (PreferenceManager.getDefaultSharedPreferences(context).getBoolean(MARKS_OWED, false)) markNewDatabase(context)
    }

    private const val MARKS_OWED = "start_over_marks_owed"

    /** Whether contacts or synced events of [account] are on the phone; true too where that cannot be read. */
    private fun hasRows(context: Context, account: Account): Boolean = try {
        fun any(uri: android.net.Uri, selection: String, vararg args: String) =
            context.contentResolver.query(uri, arrayOf("_id"), selection, args, null)?.use { it.count > 0 } != false
        any(
            android.provider.CalendarContract.Events.CONTENT_URI, "account_name = ? AND account_type = ? AND _sync_id IS NOT NULL",
            account.name, ProtonSyncApp.ACCOUNT_TYPE
        ) || any(
            android.provider.ContactsContract.RawContacts.CONTENT_URI, "account_name = ? AND account_type = ?",
            SyncUtils.addressBookAccountName(AccountManager.get(context), account), ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK
        )
    } catch (e: Exception) {
        true
    }

    private fun opensAgain(): DataRecovery.Reason? {
        SyncLog.i(TAG, "The app's data opens again: nothing is given up")
        return null
    }

    /**
     * The Keystore seals nothing. Once it has failed through a restart of the phone the start-over goes on all the same, as a
     * fresh install on such a phone would (DatabaseEncryption.startOver): the key it has and has not used goes first, for a
     * new one, where it still lets go of it. Until then this throws, and the next restart is counted from here.
     */
    private fun dropKeyThatFails(context: Context) {
        if (!DatabaseEncryption.failsForGood(context)) {
            DatabaseEncryption.noteFailure(context)
            throw IllegalStateException("the Keystore seals nothing")
        }
        SyncLog.w(TAG, "The Keystore has failed through a restart of the phone: the app's key goes, for a new one if it makes any")
        try {
            SecureStorage.dropKey()
        } catch (e: Exception) {
            SyncLog.w(TAG, "The Keystore does not remove the key either (${e.javaClass.simpleName})")
        }
    }

    /**
     * Everything kept of [account] that the start-over makes void, and its session. The marks for its first syncs come
     * first, from the settings as they are, and are on disk before anything they are made from goes.
     */
    private fun clear(context: Context, prefs: SharedPreferences, account: Account, names: List<String>) {
        val name = account.name
        check(
            prefs.edit()
                .putString(SyncPreferences.startOverEventsKey(name), StartOverEvents.newMark(prefs, name, System.currentTimeMillis()))
                .putBoolean(SyncPreferences.startOverContactsKey(name), true)
                .remove(SyncPreferences.startOverAnsweredKey(name))
                .commit()
        ) { "the marks for the first syncs could not be stored" }
        openRecords(prefs, name)

        // The contacts' questions, answers, failures and notices, as a Remote to Local re-sync drops them: they name rows
        // the first sync replaces. What the user chose to keep stays.
        RemoteDeletionGuard.forgetHolds(context, RemoteDeletionGuard.TYPE_CONTACTS, name)
        RemoteDeletionGuard.forgetHolds(context, RemoteDeletionGuard.TYPE_CONTACTS_FILTER, name)
        ContactConflictPrompts.cancelForAccount(context, name)
        // Of the calendar's only what could delete on Proton: the rest names events by their Proton ids, which the rows
        // keep, so an open question, an answer or a "Keep on phone" still means what it meant.
        BulkDeletionGuard.forget(context, name)
        SyncNotificationHelper.cancelBulkDeletionPrompt(context, name)
        DeletionPassRefusals.retain(prefs, name) { false }
        prefs.edit().apply { droppedKeys(prefs.all.keys, name, names).forEach { remove(it) } }.commit()

        val session = EntryPointAccessors.fromApplication(context.applicationContext, BackupDependenciesEntryPoint::class.java)
            .sessionManager().dropSession(account)
        // One that can still be read (the passphrase alone was lost) is ended on Proton by the next start.
        PendingSessionEnds.remember(context, session)
        SyncUtils.pauseSyncAfterAuthFailure(context, name)
        ProtonSyncApp.notifyReLoginRequired(context, name, silent = true)
        SyncLog.i(TAG, "An account is ready to start over: it keeps its settings and asks to sign in again")
    }

    /**
     * The records of a Remote to Local re-sync of both types (FullResyncRecord, B-092), which the first syncs are: entries
     * the phone's provider marks after the download wrote them are settled, not uploaded. An open Local to Remote record of
     * the calendar stays instead: it keeps the emails off the events it prepared, which are still on the phone as changed.
     */
    internal fun openRecords(prefs: SharedPreferences, name: String) {
        for (type in listOf(FullResyncRecord.TYPE_CONTACTS, FullResyncRecord.TYPE_CALENDAR)) {
            val now = System.currentTimeMillis()
            val open = FullResyncRecord.peek(prefs, name, type)
            if (type == FullResyncRecord.TYPE_CALENDAR && open != null && open.localToRemote && FullResyncRecord.live(open, now)) continue
            val record = FullResyncRecord.open(prefs, name, type, SyncPreferences.FORCED_RESYNC_REMOTE_TO_LOCAL, now).record
            FullResyncRecord.markReady(prefs, name, type, record.id, now)
        }
    }

    /**
     * The settings keys of [name] among [keys] that point at rows of the old database, or say how far a sync of it had
     * come: the times of the last syncs (the first sync is one), the calendars' ranges and counts, the answers to contact
     * collisions, an unfinished removal of older events, and the contacts a change of the name mode still owed. [names]:
     * this app's accounts. StartOverTest says of every per-account key whether it goes or stays. Pure.
     */
    internal fun droppedKeys(keys: Set<String>, name: String, names: Collection<String>): Set<String> =
        SyncPreferences.idKeysOf(keys, name, names) + listOf(
            SyncPreferences.lastSyncKey(name, "contacts"), SyncPreferences.lastSyncFailedKey(name, "contacts"),
            SyncPreferences.lastSyncKey(name, "calendar"), SyncPreferences.lastSyncFailedKey(name, "calendar"),
            SyncPreferences.contactNameReapplyOwedKey(name), SyncPreferences.calendarTrimJournalKey(name),
        ).filter { it in keys }
}
