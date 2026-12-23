package me.proton.sync.calendar

import android.accounts.Account
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import me.proton.sync.SyncLog
import me.proton.sync.SyncUtils
import me.proton.sync.backup.BackupDependenciesEntryPoint
import me.proton.sync.crypto.CalendarPassphraseSignature
import me.proton.sync.crypto.isPrimaryCalendarKey

/**
 * Debug builds only: the calendar-keys verb (SyncSettingsActivity.handleDebugCommand, debug_command calendar_keys; 2.2.12, B-028). Read-only:
 * unlocks every key of every calendar of the account as a sync does and logs under "DebugCommand" what each is used for; KeyManager logs the
 * verdict on each passphrase's signature. A sync opens a calendar's keys only when it looks at it, so this tells for all at once whether the check would
 * shut one out. GET requests only; calendars by the start of their id, never by name.
 */
internal object CalendarKeyDebug {
    private const val TAG = "DebugCommand"

    fun start(context: Context, scope: CoroutineScope, account: Account) {
        val appContext = context.applicationContext
        scope.launch(Dispatchers.IO) {
            try {
                log(appContext, account)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                SyncLog.w(TAG, "calendar_keys failed: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    private suspend fun log(context: Context, account: Account) {
        val deps = dagger.hilt.android.EntryPointAccessors.fromApplication(context, BackupDependenciesEntryPoint::class.java)
        val (keys, api) = deps.keyManager() to deps.apiClient()
        SyncUtils.ensureKeysUnlocked(account, deps.sessionManager()::signedInSession, keys, api, TAG)
        val calendars = api.getCalendars(account.name).body()?.calendars ?: return SyncLog.w(TAG, "calendar_keys: the calendars could not be read")
        var refused = 0
        for (calendar in calendars) {
            val calendarKeys = api.getCalendarKeys(account.name, calendar.id).body()?.keys.orEmpty()
            val passphrases = api.getCalendarPassphrase(account.name, calendar.id).body()?.getAllPassphrases().orEmpty()
            val used = calendarKeys.map { key ->
                val primary = isPrimaryCalendarKey(key.flags)
                val members = passphrases.firstOrNull { it.id == key.passphraseId }?.memberPassphrases.orEmpty()
                var result = if (members.isEmpty()) "no passphrase" else "does not open"
                for (member in members) try {
                    keys.unlockCalendarKey(account.name, calendar.id, primary, member.passphrase, member.signature, key.privateKey)
                    result = "opens"
                    break
                } catch (e: CalendarPassphraseSignature.Refused) {
                    result = "REFUSED"
                } catch (_: Exception) {
                }
                (if (primary) "own key: " else "older key: ") + result
            }
            if (keys.calendarKeyRefused(account.name, calendar.id)) refused++
            SyncLog.i(TAG, "calendar_keys: ${calendar.id.take(8)} (type ${calendar.type}, ${calendar.members?.size ?: 0} member(s)): ${used.ifEmpty { listOf("no keys") }.joinToString("; ")}")
        }
        SyncLog.i(TAG, "calendar_keys: ${account.name}: ${calendars.size} calendar(s), $refused refused; addresses without a usable key: ${keys.addressesWithoutUsableKey(account.name).size}")
    }
}
