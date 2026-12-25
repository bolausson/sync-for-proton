package me.proton.sync.backup

import android.accounts.Account
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.proton.sync.SyncLog
import me.proton.sync.SyncUtils

/**
 * Debug builds only: the backup-check verb (SyncSettingsActivity.handleDebugCommand, debug_command backup_check; 2.2.12). Builds the account's calendars as a
 * backup does (CalendarBackupBuilder, which DOWNLOADS every event) and logs under "DebugCommand" how many there are and what would make the backup call itself
 * incomplete. Writes no file outside the app's cache, where none stays; prunes none, records nothing. GET requests only.
 */
internal object BackupCheckDebug {
    private const val TAG = "DebugCommand"

    fun start(context: Context, scope: CoroutineScope, account: Account) {
        val appContext = context.applicationContext
        scope.launch(Dispatchers.IO) {
            try {
                val deps = dagger.hilt.android.EntryPointAccessors.fromApplication(appContext, BackupDependenciesEntryPoint::class.java)
                val keys = deps.keyManager()
                SyncUtils.ensureKeysUnlocked(account, deps.sessionManager()::signedInSession, keys, deps.apiClient(), TAG)
                val result = BackupSpool(appContext).use { spool -> CalendarBackupBuilder(
                    deps.apiClient(), deps.calendarDecryptor(), keys::hasAddressKeys, keys::getAddressEmails, keys::calendarKeyRefused, SyncUtils::keysIncomplete
                ).buildAll(account.name, spool) }
                SyncLog.i(TAG, "backup_check: ${account.name}: ${result.calendars.size} calendar(s), ${result.calendars.sumOf { it.eventCount }} event(s); " +
                    "${result.skippedCalendars} calendar(s) skipped, ${result.failedEvents} event(s) failed, list read failed ${result.fetchFailed}")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                SyncLog.w(TAG, "backup_check failed: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }
}
