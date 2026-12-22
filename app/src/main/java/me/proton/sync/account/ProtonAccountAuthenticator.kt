package me.proton.sync.account

import android.accounts.AbstractAccountAuthenticator
import android.accounts.Account
import android.accounts.AccountAuthenticatorResponse
import android.accounts.AccountManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import me.proton.sync.SyncLog
import me.proton.sync.recovery.DataRecovery

/**
 * The authenticator of the app's main account type (me.proton.sync). It adds accounts through LoginActivity and hands
 * out no tokens: the app reads its own session directly (AccountSessionManager, peekAuthToken), never through
 * getAuthToken. Before Android removes an account it ends the account's session on Proton ([getAccountRemovalAllowed]).
 */
class ProtonAccountAuthenticator(
    private val context: Context,
) : AbstractAccountAuthenticator(context) {

    override fun addAccount(
        response: AccountAuthenticatorResponse,
        accountType: String,
        authTokenType: String?,
        requiredFeatures: Array<out String>?,
        options: Bundle?
    ): Bundle {
        val intent = Intent(context, LoginActivity::class.java).apply {
            putExtra(AccountManager.KEY_ACCOUNT_AUTHENTICATOR_RESPONSE, response)
        }
        return Bundle().apply {
            putParcelable(AccountManager.KEY_INTENT, intent)
        }
    }

    /**
     * Refuses every caller. authenticator.xml sets customTokens="true", so Android passes each app's getAuthToken
     * request straight here, without its own permission prompt, and leaves checking the caller to the authenticator.
     * Up to 2.2.1 this returned the access token to any app that named the account. That was of low severity: the token
     * is useless on its own, because Proton's API also requires the session ID, which this never handed out (without it
     * Proton answers 401). customTokens stays true, so getAuthToken never hands out the copy Android stores for the app
     * (setAuthToken, wrapped by SecureStorage) either.
     */
    override fun getAuthToken(
        response: AccountAuthenticatorResponse,
        account: Account,
        authTokenType: String,
        options: Bundle?
    ): Bundle = Bundle().apply {
        putInt(AccountManager.KEY_ERROR_CODE, AccountManager.ERROR_CODE_UNSUPPORTED_OPERATION)
        putString(AccountManager.KEY_ERROR_MESSAGE, "Sync for Proton does not hand out its tokens")
    }

    override fun editProperties(response: AccountAuthenticatorResponse, accountType: String): Bundle {
        val intent = Intent(context, me.proton.sync.settings.SyncSettingsActivity::class.java)
        return Bundle().apply {
            putParcelable(AccountManager.KEY_INTENT, intent)
        }
    }

    override fun confirmCredentials(
        response: AccountAuthenticatorResponse,
        account: Account,
        options: Bundle?
    ): Bundle? = null

    override fun getAuthTokenLabel(authTokenType: String): String = "Proton Access Token"

    override fun updateCredentials(
        response: AccountAuthenticatorResponse,
        account: Account,
        authTokenType: String?,
        options: Bundle?
    ): Bundle? = null

    override fun hasFeatures(
        response: AccountAuthenticatorResponse,
        account: Account,
        features: Array<out String>
    ): Bundle {
        return Bundle().apply { putBoolean(AccountManager.KEY_BOOLEAN_RESULT, false) }
    }

    /**
     * Android asks this before it removes an account (Settings, Accounts, or any app calling AccountManager.removeAccount;
     * the app's own Remove button removes explicitly and ends the session itself). Up to 2.2.9 the default answered at
     * once, and the account's Proton session stayed valid until it expired (B-022): the session is ended on Proton first
     * now (RemovedAccountSession), and the answer waits for that, at most RemovedAccountSession.REMOVAL_WAIT_MS. It is
     * always "allowed", sent once: offline, refused or slow, the removal goes ahead, and an end that failed is tried again
     * at the app's next start. The answer carries the verdict only, never anything of the session.
     */
    override fun getAccountRemovalAllowed(response: AccountAuthenticatorResponse, account: Account): Bundle? {
        // Its session cannot be read in the recovery state (2.2.10), so it is left to expire: allowed at once.
        if (DataRecovery.stops(context, "Ending the session of the account being removed")) return removalAllowed()
        val answer = RemovedAccountSession.AnswerOnce { response.onResult(removalAllowed()) }
        val started = try {
            SyncLog.i(TAG, "Android is removing the account '${account.name}': ending its session on Proton first")
            RemovedAccountSession.end(context, account.name) { outcome ->
                if (answer.send()) SyncLog.i(TAG, "Removal of '${account.name}' allowed; its session on Proton: ${RemovedAccountSession.describe(outcome)}")
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not start ending the session of the account being removed: ${e.javaClass.simpleName}")
            false
        }
        // Every answer goes through the one AnswerOnce, so Android is never answered twice, whichever comes first.
        if (!started) {
            answer.send()
            return null
        }
        Handler(Looper.getMainLooper()).postDelayed({
            if (answer.send()) SyncLog.i(TAG, "Removal of '${account.name}' allowed without Proton's answer; its session's end goes on, and is tried again at the next start if it fails")
        }, RemovedAccountSession.REMOVAL_WAIT_MS)
        return null
    }

    /** The answer to [getAccountRemovalAllowed]: always allowed, and nothing else. */
    private fun removalAllowed() = Bundle().apply { putBoolean(AccountManager.KEY_BOOLEAN_RESULT, true) }

    private companion object {
        const val TAG = "UserAction"
    }
}
