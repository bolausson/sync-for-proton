package me.proton.sync

import android.accounts.Account
import android.accounts.AccountManager
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import me.proton.sync.recovery.DataRecovery

/**
 * Handles the **Delete from phone** / **Keep on phone** actions of the server→local deletion
 * confirmation notification (see [RemoteDeletionGuard]). Records the decision in prefs and, for
 * Delete, triggers a sync that carries it out:
 *  - DELETE → the held ids are confirmed; the next sync removes them from the phone, and since 2.2.10 one it cannot
 *             remove stays confirmed and is tried again at every sync, never asked about again.
 *  - KEEP   → move the held ids into the kept set; they stay on the phone, no re-prompt.
 *
 * Shared by contacts and calendar via the [EXTRA_TYPE] extra.
 */
class RemoteDeletionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (DataRecovery.stops(context, "An answer about a deletion on Proton")) return
        val accountName = intent.getStringExtra(EXTRA_ACCOUNT_NAME) ?: return
        val type = intent.getStringExtra(EXTRA_TYPE) ?: return
        val nId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0)
        when (intent.action) {
            ACTION_DELETE -> answerDelete(context, accountName, type)
            ACTION_KEEP -> answerKeep(context, accountName, type)
            else -> return
        }
        context.getSystemService(NotificationManager::class.java)?.cancel(nId)
    }

    companion object {
        private const val TAG = "RemoteDeletion"
        const val EXTRA_ACCOUNT_NAME = "account_name"
        const val EXTRA_TYPE = "deletion_type"
        const val EXTRA_NOTIFICATION_ID = "notification_id"
        const val ACTION_DELETE = "me.proton.sync.action.REMOTE_DELETE_CONFIRM"
        const val ACTION_KEEP = "me.proton.sync.action.REMOTE_DELETE_KEEP"

        /**
         * "Delete from phone", wherever it is given: the notification's button, the Contact filters screen (B-107), the
         * debug verb filter-removal. Confirms the held ids (RemoteDeletionGuard.approve: exactly those, until each is
         * removed, 2.2.10), takes the prompt down and asks for the sync that carries it out (unless [askForSync] is
         * false: the debug verb's nosync). Only a question that is waiting is answered. False when nothing was waiting.
         */
        fun answerDelete(
            context: Context, accountName: String, type: String, askForSync: Boolean = true,
            /** The held ids the question showed (the account card's dialog); null: whatever is held (the notification). */
            expected: Set<String>? = null,
        ): Boolean {
            if (RemoteDeletionGuard.pendingIds(context, type, accountName).isEmpty()) {
                SyncLog.i(TAG, "Remote-deletion: DELETE for $type / $accountName ignored, nothing is waiting")
                SyncNotificationHelper.cancelRemoteDeletionPrompt(context, accountName, type)
                return false
            }
            if (expected != null) {
                if (!RemoteDeletionGuard.answerIfUnchanged(context, type, accountName, expected, delete = true)) {
                    SyncLog.i(TAG, "Remote-deletion: DELETE for $type / $accountName not taken, the question changed meanwhile")
                    return false
                }
            } else {
                RemoteDeletionGuard.approve(context, type, accountName)
            }
            SyncLog.i(TAG, "Remote-deletion: user chose DELETE for $type / $accountName")
            SyncNotificationHelper.cancelRemoteDeletionPrompt(context, accountName, type)
            if (askForSync) requestSync(context, accountName, type)
            return true
        }

        /** "Keep on phone", wherever it is given: the held ids move to the kept set; nothing to apply. False when nothing was waiting. */
        fun answerKeep(context: Context, accountName: String, type: String, expected: Set<String>? = null): Boolean {
            if (RemoteDeletionGuard.pendingIds(context, type, accountName).isEmpty()) {
                SyncLog.i(TAG, "Remote-deletion: KEEP for $type / $accountName ignored, nothing is waiting")
                SyncNotificationHelper.cancelRemoteDeletionPrompt(context, accountName, type)
                return false
            }
            if (expected != null) {
                if (!RemoteDeletionGuard.answerIfUnchanged(context, type, accountName, expected, delete = false)) {
                    SyncLog.i(TAG, "Remote-deletion: KEEP for $type / $accountName not taken, the question changed meanwhile")
                    return false
                }
            } else {
                RemoteDeletionGuard.keep(context, type, accountName)
            }
            SyncLog.i(TAG, "Remote-deletion: user chose KEEP for $type / $accountName")
            SyncNotificationHelper.cancelRemoteDeletionPrompt(context, accountName, type)
            return true
        }

        internal fun requestSync(context: Context, accountName: String, type: String) {
            // The answer is stored before this request, so if the sync fails (it is not retried while Android's
            // automatic sync is off), the next one applies it. answering: the account the request goes to, because Android
            // drops a request equal to that account's running sync.
            if (type == RemoteDeletionGuard.TYPE_CALENDAR) {
                val account = Account(accountName, ProtonSyncApp.ACCOUNT_TYPE)
                // While a full re-sync of the account's calendar is being prepared, asked for once its own request is posted.
                if (FullResyncHold.holdAnswerIfPreparing(accountName)) {
                    SyncLog.i(TAG, "Remote-deletion: the calendar sync for $accountName is asked for once its full re-sync's own request is posted")
                    return
                }
                val bundle = SyncScheduling.userSyncExtras(context, accountName, answering = account)
                ContentResolver.requestSync(account, SyncConstants.AUTHORITY_CALENDAR, bundle)
            } else {
                // Contacts sync runs on the linked address-book account.
                val am = AccountManager.get(context)
                val ab = am.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK).firstOrNull {
                    am.getUserData(it, SyncConstants.EXTRA_PARENT_ACCOUNT_NAME) == accountName || it.name == accountName
                } ?: return
                val bundle = SyncScheduling.userSyncExtras(context, accountName, answering = ab)
                ContentResolver.requestSync(ab, SyncConstants.AUTHORITY_CONTACTS, bundle)
            }
        }
    }
}
