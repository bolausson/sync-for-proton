package me.proton.sync.settings

import android.accounts.Account
import android.accounts.AccountManager
import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import me.proton.sync.ProtonSyncApp
import me.proton.sync.SyncLog
import me.proton.sync.SyncUtils
import me.proton.sync.account.AccountSessionManager
import me.proton.sync.api.SessionRefusals
import me.proton.sync.api.TokenRefreshAuthenticator

/**
 * Debug builds' verbs about an account's Proton session (tools/debug/sync-debug.sh, through
 * SyncSettingsActivity.handleDebugCommand), 2.2.10:
 *  - session-refusal <account> on|unanswered|off|stop ([sessionRefusal], B-023): a test fixture, no network.
 *  - remove-account-android <account> ([removeThroughAndroid], B-022): the account removed the way Android's Settings
 *    remove it, which asks the authenticator first.
 */
internal object SessionDebug {
    private const val TAG = "DebugCommand"

    /**
     * The session-refusal fixture (B-023): on = every request made with [account]'s current session gets the 401 of a
     * session Proton ended, and its refresh is answered as refused (HTTP 422, Code 10013), without the network
     * (SessionRefusals.debugEndedSession, AuthInterceptor, TokenRefreshAuthenticator), so its next sync posts "sign in
     * again" and pauses in that same run. A session a sign-in stores afterwards has another id and works: the
     * notification's sign-in ends the test as it ends a real refusal. unanswered = the same 401s, but the refresh gets
     * HTTP 503 (Proton unavailable), which says nothing about the session (2.2.10): the next sync fails as a server error,
     * an IO error, and neither asks to sign in again nor pauses. off = Proton answers again, and the refusal's mark, the
     * account's sync pause and that notification go. stop = Proton answers again and the mark goes; the pause and the
     * notification stay for the next clean sync the user starts (sync, card-button) to take down, as when a refusal turns
     * out not to hold. Nothing is sent to Proton by any of them.
     */
    fun sessionRefusal(context: Context, account: Account, mode: String?) {
        val name = account.name
        when (mode) {
            "on", "unanswered" -> {
                val deps = dagger.hilt.android.EntryPointAccessors.fromApplication(
                    context.applicationContext, SessionDebugEntryPoint::class.java
                )
                val uid = deps.sessionManager().getSession(name)?.uid
                if (uid.isNullOrEmpty()) {
                    SyncLog.w(TAG, "session_refusal $mode ignored: '$name' holds no session")
                    return
                }
                val authenticator = deps.tokenRefreshAuthenticator()
                val unanswered = mode == "unanswered"
                SessionRefusals.debugEndedSession = SessionRefusals.DebugEndedSession(name, uid, unanswered) { authenticator.authenticate(null, it) }
                SyncLog.i(
                    TAG,
                    "session_refusal $mode: requests of '$name' with its current session get 401, and its refresh " +
                        (if (unanswered) "503 (Proton unavailable)" else "422 Code 10013") + ", without the network"
                )
            }
            "off" -> {
                disarm(name)
                SyncUtils.clearSyncPause(context, name)
                ProtonSyncApp.cancelReLoginNotification(context, name)
                SyncLog.i(TAG, "session_refusal off: '$name' answered by Proton again; the refusal's mark, the pause and the notification cleared")
            }
            "stop" -> {
                disarm(name)
                SyncLog.i(TAG, "session_refusal stop: '$name' answered by Proton again, the refusal's mark dropped; the pause and the notification are left to the next clean sync")
            }
            else -> SyncLog.w(TAG, "session_refusal: mode must be on, unanswered, off or stop, not '$mode'")
        }
    }

    /** Ends the fixture when it is armed for [name], and drops [name]'s refusal marks (real ones too). */
    private fun disarm(name: String) {
        if (SessionRefusals.debugEndedSession?.accountName == name) SessionRefusals.debugEndedSession = null
        SessionRefusals.clear(name)
    }

    /**
     * remove-account-android (B-022): [account] removed through AccountManager.removeAccount, the call Android's Settings,
     * Accounts make. Unlike the app's own Remove button (removeAccountExplicitly, remove_account), Android asks the
     * authenticator first (ProtonAccountAuthenticator.getAccountRemovalAllowed), which ends the session on Proton and
     * answers within RemovedAccountSession.REMOVAL_WAIT_MS. The address book and the account's settings then go through the
     * accounts listener (ProtonSyncApp), as after a removal in Settings. Logs Android's answer and how long it took. As
     * destructive as remove_account: signing back in needs the account's password.
     */
    fun removeThroughAndroid(activity: Activity, account: Account, done: () -> Unit) {
        SyncLog.w(TAG, "remove_account_android: removing '${account.name}' as Android's Settings do; the authenticator ends its session on Proton first")
        val startedAt = SystemClock.elapsedRealtime()
        AccountManager.get(activity).removeAccount(account, activity, { future ->
            val removed = try {
                future.result.getBoolean(AccountManager.KEY_BOOLEAN_RESULT)
            } catch (e: Exception) {
                SyncLog.w(TAG, "remove_account_android: no answer from Android: ${e.javaClass.simpleName}")
                null
            }
            SyncLog.i(TAG, "remove_account_android: Android answered after ${SystemClock.elapsedRealtime() - startedAt} ms: removed=$removed")
            if (!activity.isFinishing && !activity.isDestroyed) done()
        }, Handler(Looper.getMainLooper()))
    }
}

/** Hilt bridge for [SessionDebug]: the refresh authenticator its fixture hands the 401s to, and the session store. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface SessionDebugEntryPoint {
    fun tokenRefreshAuthenticator(): TokenRefreshAuthenticator
    fun sessionManager(): AccountSessionManager
}
