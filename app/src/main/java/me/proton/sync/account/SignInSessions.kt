package me.proton.sync.account

import me.proton.sync.api.HumanVerification

/**
 * The Proton sessions a sign-in screen creates and replaces, so that none stays behind on Proton (2.2.5).
 *
 * Every sign-in that gets past POST auth/v4 is a new Proton session, which the sign-in's next calls (second factor,
 * user information, key salts, addresses) need before the sign-in has finished. Up to 2.2.4 it was stored at once, over
 * the account's own session when the typed name was the account's, and nothing ever ended a session the app no longer
 * used:
 *  - a re-authentication's replaced session stayed valid on Proton until it expired;
 *  - an attempt that did not finish (the second factor or the keys refused for good, a verification cancelled after
 *    the password, the screen closed, Android ending the app while the user read a code) left its session valid on
 *    Proton and, for a re-authentication, left the account holding it, so the account's working session was gone too.
 * Proton limits how many sessions an account may have signed in (Code 10406, the device limit), and each one counts.
 *
 * Now the screen holds its attempt itself ([hold]), in its sign-in tag ([HumanVerification.SignInOwner]), which every
 * call of the sign-in carries: the calls after the password go out with the attempt (AuthInterceptor), which is never
 * refreshed while the sign-in runs (a 401 there starts the sign-in over, TokenRefreshAuthenticator): only an end that
 * has to refresh it first rotates its tokens, and the record follows at once (PendingSessionEnds.end). Nothing else in
 * the app ever sees it: the account's session, in memory and stored, stays as
 * it is until the sign-in finishes. (A first 2.2.5 build held the attempt in the app's session store under the typed
 * name, where the account's settings card, its syncs and its backups took it for the account's own session; a
 * re-authentication backed out of at the second factor left the card saying "authentication required".) [finish] ends
 * on Proton the session the final account had stored before the final one replaced it. [abandon] lets the attempt go
 * and ends its session on Proton, and drops the keys its key reads left under the typed name where no account owns them
 * ([forgetKeys], SignInKeyCopies). A process that ends first leaves a record of the attempt ([remember]) that the app's
 * next start ends (PendingSessionEnds). Never the final session: everything is compared by session id (uid). Two
 * sign-in screens at once each hold and end only their own attempt.
 *
 * Plain logic over the screen's tag and the store's functions, so a JVM test runs it. Kept in LoginStepState: memory
 * only (the sessions hold tokens).
 */
internal class SignInSessions(
    /** The screen's sign-in tag, which holds the attempt its calls go out with. */
    private val owner: HumanVerification.SignInOwner,
    /**
     * Ends a session on Proton with its own credentials, in the background (SessionRevoker); the reason, for the log;
     * and the attempt's record to drop once that end is settled (null: none), which a failed end keeps for a later try.
     */
    private val revoke: (AccountSession, String, String?) -> Unit,
    /** Records a session to be ended at the next start if this process does not get to it (an attempt, a replaced session); the record's id. */
    private val remember: (AccountSession) -> String? = { null },
    /** Drops such a record: the attempt became an account's session, or a replaced session turned out to be the final one. */
    private val unremember: (String) -> Unit = {},
    /**
     * Drops the unlocked keys an abandoned attempt's key reads may have left under the name it was typed with, given that
     * name (2.2.10, from the sign-out review): only where they are a copy no account here owns (SignInKeyCopies.drop),
     * never an account's own keys.
     */
    private val forgetKeys: (String) -> Unit = {},
) {
    /** The record of the held attempt for the next start ([remember]). */
    private var record: String? = null

    /** True while an attempt's session is held and the sign-in has not finished. */
    val holding: Boolean
        get() = owner.session != null

    /**
     * Holds [session], the session of an attempt that got past POST auth/v4, for the sign-in's next calls. An earlier
     * attempt of this screen that did not finish is abandoned first: its session is not used again.
     */
    fun hold(session: AccountSession) {
        val earlier = owner.session
        if (earlier != null && earlier.uid == session.uid) {
            owner.hold(session) // the same attempt again: its record stands
            return
        }
        if (earlier != null) abandon("an earlier sign-in attempt on this screen")
        owner.hold(session)
        record = remember(session)
    }

    /**
     * Records [previous], the session the account stores now and the finishing sign-in is about to replace, BEFORE the
     * final session is stored: a process that ends between the store and [finish] then leaves its end to the app's next
     * start, and one that ends before the store leaves a record the next start drops, the account still storing it.
     * Null when there is nothing to record. Hand the record to [finish].
     */
    fun recordReplaced(previous: AccountSession?): String? = previous?.takeIf { it.uid.isNotEmpty() }?.let(remember)

    /**
     * The sign-in finished with [final], now stored for its account: lets the attempt go, and ends on Proton
     * [previousOfFinal], the session that account had STORED before (read from storage just before the final one was
     * stored), unless it is the final session itself. That end is recorded like an attempt's ([previousRecord] from
     * [recordReplaced], else written now): a failed one (no network, a rate limit) or a process that ends first leaves it
     * to the app's next start, which never ends a session an account stores.
     */
    fun finish(final: AccountSession, previousOfFinal: AccountSession?, previousRecord: String? = null) {
        owner.release()
        record?.let(unremember)
        record = null
        if (previousOfFinal != null && previousOfFinal.uid.isNotEmpty() && previousOfFinal.uid != final.uid) {
            revoke(previousOfFinal, "the session this sign-in replaced", previousRecord ?: remember(previousOfFinal))
        } else {
            previousRecord?.let(unremember)
        }
    }

    /**
     * The sign-in will not finish ([why], for the log): the attempt is let go and its session ended on Proton, and the keys
     * its key reads may have unlocked under the name it was typed with are dropped where they are only a copy
     * ([forgetKeys]; 2.2.10: until then they stayed in memory until the next change of the accounts). Keys a key read still
     * running puts in place after this go when that read ends (LoginActivity.finishLogin's cancellation,
     * SignInKeyCopies.dropAfterCancelledReads; review finding R6-1). Nothing when no attempt is held. The record stays
     * until the end is settled, so a failed end (no network) is tried again at the next start.
     */
    fun abandon(why: String) {
        val attempt = owner.release() ?: return
        val pending = record
        record = null
        try {
            revoke(attempt, why, pending)
        } finally {
            forgetKeys(attempt.accountName)
        }
    }
}
