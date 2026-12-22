package me.proton.sync.account

import android.content.Context
import me.proton.sync.SyncLog
import me.proton.sync.api.SessionRevoker
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Ending the Proton session of an account that is being removed, whichever way it goes (B-022, 2.2.10).
 *
 * The app's own Remove button has ended the session first since 1.10.77 (DELETE auth/v4, with the session's own
 * credentials, recorded until settled: PendingSessionEnds). Removing the account in Android's Settings, Accounts did not:
 * Android deleted the account with its tokens, the app only cleared its local data, and the session stayed valid on
 * Proton, listed under the user's sessions and counted toward the device limit, until it expired. Android asks the
 * authenticator before such a removal (ProtonAccountAuthenticator.getAccountRemovalAllowed), and the answer can wait for
 * the end: at most [REMOVAL_WAIT_MS], and never longer whatever Proton does, because being unable to remove an account
 * from one's own phone would be the worse bug. Offline the end fails at once and the removal goes ahead; the record
 * keeps the session for the app's next start ([PendingSessionEnds.endLeftovers]), as for the button.
 */
internal object RemovedAccountSession {

    /** The longest Android's removal of an account waits for Proton to end its session; it goes ahead after it anyway. */
    const val REMOVAL_WAIT_MS = 5_000L

    /**
     * Starts ending [accountName]'s session on Proton, read now, before the removal destroys it: the account's own stored
     * session, with the in-memory tokens of that same session only (a re-authentication's attempt is held by its own
     * screen, which ends it itself when it closes). [onOutcome] gets how the end went, on a background thread. False when
     * the account holds nothing Proton could be told to end (no session id, no token): nothing was started, and
     * [onOutcome] is never called.
     */
    fun end(context: Context, accountName: String, onOutcome: (SessionRevoker.Outcome) -> Unit = {}): Boolean {
        val app = context.applicationContext
        val deps = dagger.hilt.android.EntryPointAccessors.fromApplication(
            app, me.proton.sync.backup.BackupDependenciesEntryPoint::class.java
        )
        val session = deps.sessionManager().getAccountsOwnSession(accountName)
        if (session == null || !canEnd(session)) {
            SyncLog.w(TAG, "No usable session for the account being removed, so Proton cannot be told to end it; it will expire on its own")
            return false
        }
        // Its own credentials, read above; on an expired access token it is refreshed once, with its own refresh token,
        // only to end it (SessionRevoker). Up to 2.2.4 an expired token left the session valid until it expired. Recorded
        // until the end is settled, so one that fails (no network) is tried again at the next start (PendingSessionEnds).
        // Marked as a removal: a start running meanwhile (Android started the app's process for this removal) keeps it
        // while the account still stores the session, instead of dropping it as a finished sign-in's.
        PendingSessionEnds.endRecorded(app, deps.apiClient(), session, "the removed account's session", removal = true, onOutcome = onOutcome)
        return true
    }

    /** How an end went, for the removal's log line (class names are shortened in a release build). */
    fun describe(outcome: SessionRevoker.Outcome): String = when (outcome) {
        SessionRevoker.Outcome.Ended -> "ended"
        SessionRevoker.Outcome.AlreadyGone -> "already gone"
        is SessionRevoker.Outcome.Refused -> "refused by Proton"
        is SessionRevoker.Outcome.Failed -> "not reached, tried again at the next start"
    }

    /** True when [session] carries what ending it on Proton takes: its id, and an access or a refresh token. */
    fun canEnd(session: AccountSession): Boolean =
        session.uid.isNotEmpty() && (session.accessToken.isNotEmpty() || session.refreshToken.isNotEmpty())

    /**
     * An answer that goes out once ([send]), whichever comes first: the end's outcome or the [REMOVAL_WAIT_MS] timer.
     * A second send is ignored, so Android is never answered twice.
     */
    class AnswerOnce(private val answer: () -> Unit) {
        private val sent = AtomicBoolean(false)

        /** Sends the answer when it has not gone yet; true when this call sent it. */
        fun send(): Boolean {
            if (!sent.compareAndSet(false, true)) return false
            answer()
            return true
        }
    }

    private const val TAG = "UserAction"
}
