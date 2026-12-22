package me.proton.sync.calendar

import android.accounts.Account
import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import me.proton.sync.FullResyncHold
import me.proton.sync.ProtonSyncApp
import me.proton.sync.SyncConstants
import me.proton.sync.SyncLog
import me.proton.sync.SyncNotificationHelper
import me.proton.sync.SyncScheduling
import me.proton.sync.recovery.DataRecovery

/**
 * The answer to "Was this email sent?" (SyncNotificationHelper.showUnsureEmailPrompt, 2.2.11, B-126): "Send again", or the
 * notification dismissed, which says that it was. Off the main thread.
 */
class UnsureEmailReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (DataRecovery.stops(context, "An answer about an email to guests")) return
        val accountName = intent.getStringExtra(EXTRA_ACCOUNT_NAME) ?: return
        val draftId = intent.getStringExtra(EXTRA_DRAFT_ID) ?: return
        val again = when (intent.action) {
            ACTION_SEND_AGAIN -> true
            ACTION_WAS_SENT -> false
            else -> return
        }
        val app = context.applicationContext
        val pending: PendingResult? = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                answer(app, Account(accountName, ProtonSyncApp.ACCOUNT_TYPE), draftId, again)
            } catch (e: Exception) {
                SyncLog.w(TAG, "The answer about an email to guests could not be applied: ${e.javaClass.simpleName}")
            } finally {
                pending?.finish()
            }
        }
    }

    companion object {
        private const val TAG = "UserAction"
        const val EXTRA_ACCOUNT_NAME = "account_name"
        const val EXTRA_DRAFT_ID = "draft_id"
        const val ACTION_SEND_AGAIN = "me.proton.sync.action.UNSURE_EMAIL_SEND_AGAIN"
        const val ACTION_WAS_SENT = "me.proton.sync.action.UNSURE_EMAIL_WAS_SENT"

        /**
         * Carries out the user's answer about draft [draftId], then takes the notification down. "Send again" is noted for the
         * upload of the sync it asks for (UnsureEmailSettle), which has the event's row and nothing else at work on it: during a full
         * re-sync, or an upload of the event, the tap itself could reach nothing.
         */
        fun answer(app: Context, account: Account, draftId: String, again: Boolean) {
            val prefs = PreferenceManager.getDefaultSharedPreferences(app)
            val sync = answered(prefs, account.name, draftId, again)
            val open = UnsureEmailStore.read(prefs, account.name).filter { it.asked && !it.again }.map { it.draftId }.toSet()
            SyncNotificationHelper.retainUnsureEmailPrompts(app, account.name, open)
            SyncLog.i(TAG, "The user says that an email to guests was " + if (again) "not sent: it goes with the next calendar sync" else "sent")
            if (sync) requestSync(app, account)
        }

        /** The answer in the preferences; whether a sync is to carry it out. A second tap finds nothing left to do. */
        internal fun answered(prefs: SharedPreferences, accountName: String, draftId: String, again: Boolean): Boolean {
            if (again) {
                UnsureEmailStore.update(prefs, accountName) { all -> all.map { if (it.draftId == draftId) it.copy(again = true) else it } }
                return UnsureEmailStore.read(prefs, accountName).any { it.draftId == draftId }
            }
            val email = UnsureEmailStore.read(prefs, accountName).firstOrNull { it.draftId == draftId && !it.again } ?: return false
            UnsureEmailStore.take(prefs, accountName, draftId)
            UnsureEmailStore.wasSent(prefs, accountName, email)
            prefs.edit().remove("invite_retry_count_${email.eventId}").commit()
            return false
        }

        /** The user's own calendar sync, as the other answers ask for it (EventConflictReceiver.requestSync). */
        private fun requestSync(context: Context, account: Account) {
            if (FullResyncHold.holdAnswerIfPreparing(account.name, userSyncNow = true)) return
            val bundle = SyncScheduling.userSyncExtras(context, account.name, userSyncNow = true, answering = account)
            ContentResolver.requestSync(account, SyncConstants.AUTHORITY_CALENDAR, bundle)
        }
    }
}
