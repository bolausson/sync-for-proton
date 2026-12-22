package me.proton.sync

import me.proton.sync.account.AccountSession

/**
 * An unlock of an account's keys only while the account is signed in with the session the unlock read (2.2.10, B-120
 * review): what [SyncUtils.ensureKeysUnlocked] runs under the account's unlock lock.
 *
 * A sync reads its session before it asks for the keys, and waits on the account's unlock lock while another sync unlocks
 * them. An account removed meanwhile (the Remove button, Android's Settings, a backup import that replaces it) had its
 * rings cleared, and the waiting sync then unlocked the user key with the session it had read before: the one call still
 * allowed to make an account's ring (KeyManager.unlockUserKeyWithMailboxPassword) made a new ring for an account that no
 * longer existed, and its keys stayed in memory, unwiped, until the app ended. So the session is read here, under the
 * lock, through the caller's lookup (AccountSessionManager.signedInSession, null once the account is gone):
 *  - no session: nothing is unlocked, and [signedOut] is thrown;
 *  - the session went while the unlock ran (its user key may have made a ring after the removal cleared the old one): the
 *    account's keys are dropped ([run]'s clear), and [signedOut] is thrown instead of the unlock's result or failure;
 *  - the session was replaced while the unlock ran ([replaced], review finding ACC-1): a restore over the account
 *    (ImportManager.overwriteInPlace) or a re-authentication stored another one. The unlock's credentials (mailbox password,
 *    encrypted user key) are the former session's, and its user key may have made the ring again after the restore cleared
 *    it: a restore of another Proton identity under the name then left the former identity's private key in the account's
 *    decryption ring and its public key in the ring its contact cards are checked with, until the app ended. The keys are
 *    dropped the same way, and [replaced] is thrown: the restore and the re-authentication ask for the syncs of the new
 *    session, whose unlock reads it here.
 * Every removal takes the session away before it clears the keys (SyncUtils.forgetKeys: SyncSettingsActivity.removeAccount,
 * ImportManager's removeAccount, the accounts listener and the rename's former name in ProtonSyncApp), and a restore over
 * an account stores its new session before it drops the former keys (ImportManager.overwriteInPlace). So a ring an unlock
 * makes from a session after that clearing is always found by the second read: the session is gone or another one, and
 * what the unlock made goes. Up to the ACC-1 fix only a session gone counted, and a replaced one kept what its unlock made.
 * Sessions are told apart by id ([sameSession]): a refresh keeps it, a sign-in or a restore brings another.
 *
 * The session read here may be newer than the one the sync read before it waited (a sign-in or a restore stored it
 * meanwhile): SyncUtils.ensureKeysUnlocked returns it, and its failures name it (KeysNotUnlockedException.sessionUid), so
 * the sync judges the unlock by the session it was made with (2.2.10, B-120 review F2).
 */
internal object SignedInUnlock {

    /**
     * [unlock] with [accountName]'s session as [lookup] reads it now, or [signedOut] without one; [clear] drops the
     * account's keys when the session is gone or another one after [unlock] ran, whether it succeeded or not, and the
     * call throws [signedOut] or [replaced].
     */
    fun <T> run(accountName: String, lookup: (String) -> AccountSession?, clear: (String) -> Unit, unlock: (AccountSession) -> T): T {
        val session = lookup(accountName) ?: throw signedOut(accountName)
        val outcome = runCatching { unlock(session) }
        val now = lookup(accountName)
        if (!sameSession(session, now)) {
            clear(accountName)
            throw if (now == null) signedOut(accountName) else replaced(accountName)
        }
        return outcome.getOrThrow()
    }

    /**
     * Whether [now], the account's session as read again, is still [session], the one an unlock read: the same id. An id
     * that could not be read (empty: a stored one unreadable after a lost Keystore key) proves no replacement, as
     * AccountSessionManager.isAccountsSession reads it. False once the account is gone (null). Also the guard between the
     * unlock's attempts (SyncUtils.doEnsureKeysUnlocked): no further attempt with the credentials of a session gone or
     * replaced, whose user key would make the ring anew.
     */
    fun sameSession(session: AccountSession, now: AccountSession?): Boolean =
        now != null && (session.uid.isEmpty() || now.uid.isEmpty() || session.uid == now.uid)

    /** What an unlock of a signed-out account throws: nothing for its caller to report (KeysNotUnlockedException.signedOut). */
    fun signedOut(accountName: String): SyncUtils.KeysNotUnlockedException =
        SyncUtils.KeysNotUnlockedException(accountName, "$accountName was signed out meanwhile", signedOut = true)

    /**
     * What an unlock throws whose session was replaced while it ran (review finding ACC-1): as quiet as [signedOut] for its
     * caller (the restore or the sign-in that stored the new session asks for its syncs), and told apart by
     * KeysNotUnlockedException.replaced, for the log ([why]).
     */
    fun replaced(accountName: String): SyncUtils.KeysNotUnlockedException =
        SyncUtils.KeysNotUnlockedException(
            accountName, "the session of $accountName was replaced meanwhile", signedOut = true, replaced = true,
        )

    /** Why an unlock that threw [e], one of [signedOut] and [replaced], stopped: for its caller's log line. */
    fun why(e: SyncUtils.KeysNotUnlockedException): String =
        if (e.replaced) "a new sign-in or a restore replaced its session meanwhile" else "the account was signed out meanwhile"
}
