package me.proton.sync.calendar

import android.accounts.Account
import android.content.Context
import android.content.Intent
import androidx.preference.PreferenceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import me.proton.sync.SyncLog
import me.proton.sync.SyncPreferences
import me.proton.sync.backup.BackupDependenciesEntryPoint

/**
 * Debug builds only (sync-debug.sh email-fault, B-126): "lost" makes the answers to the account's next emails to guests get lost
 * after Proton took them, "unsent" before anything went, "off" none. "older" makes the waiting ones look five minutes older (they
 * are asked about from two on), "gone" deletes their messages on Proton besides, so the next calendar sync asks the user; "again" and "was-sent"
 * are the answers to every question shown (Send again REALLY sends); "show"
 * says how many wait.
 */
internal object UnsureEmailDebug {

    fun start(context: Context, account: Account, intent: Intent) {
        val mode = intent.getStringExtra("mode")
        intent.removeExtra("mode")
        val app = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            val prefs = PreferenceManager.getDefaultSharedPreferences(app)
            val key = SyncPreferences.debugEmailFaultKey(account.name)
            when (mode) {
                "lost", "unsent" -> prefs.edit().putString(key, mode).commit()
                "off" -> prefs.edit().remove(key).commit()
                "older", "gone" -> UnsureEmailStore.update(prefs, account.name) { all -> all.map { it.copy(sentAt = it.sentAt - 5 * 60_000L) } }
            }
            if (mode == "gone") {
                val api = dagger.hilt.android.EntryPointAccessors.fromApplication(app, BackupDependenciesEntryPoint::class.java).apiClient()
                for (email in UnsureEmailStore.read(prefs, account.name)) CalendarInviteSender.deleteDraft(api, account.name, email.draftId)
            }
            // The answer to every question on the phone, through the notification's own handler.
            if (mode == "again" || mode == "was-sent") for (email in UnsureEmailStore.read(prefs, account.name).filter { it.asked }) {
                UnsureEmailReceiver.answer(app, account, email.draftId, again = mode == "again")
            }
            val waiting = UnsureEmailStore.read(prefs, account.name)
            SyncLog.i("DebugCommand", "email_fault for '${account.name}': ${prefs.getString(key, null) ?: "off"}; ${waiting.size} email(s) wait: $waiting")
        }
    }
}
