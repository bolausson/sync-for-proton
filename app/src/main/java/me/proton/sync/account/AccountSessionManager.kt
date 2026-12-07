package me.proton.sync.account

import android.accounts.Account
import android.accounts.AccountManager
import me.proton.sync.ProtonSyncApp
import me.proton.sync.SyncLog
import me.proton.sync.crypto.SecureStorage
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AccountSessionManager @Inject constructor(
    private val accountManager: AccountManager
) {
    private val sessions = ConcurrentHashMap<String, AccountSession>()

    /**
     * Held by every write that checks which session an account holds and then writes (2.2.5): [storeSession],
     * [updateTokens], [clearKeyMaterial]. Without it a refresh of the session a re-authentication was replacing could read
     * the old id while the new session was half written and pair the old session's tokens with the new one's id.
     */
    private val writeLock = Any()

    fun getSession(account: Account): AccountSession {
        return sessions.getOrPut(account.name) { loadFromAccountManager(account) }
    }

    fun getSession(accountName: String): AccountSession? {
        return sessions[accountName] ?: run {
            val account = getAccount(accountName) ?: return null
            loadFromAccountManager(account).also { sessions[accountName] = it }
        }
    }

    fun storeSession(account: Account, session: AccountSession) {
        synchronized(writeLock) {
            sessions[account.name] = session
            // Persist to AccountManager (the final session of a sign-in or a restore, for an account that exists by then:
            // AccountProvisioner adds it first; a sign-in's attempt is never stored, its screen holds it)
            try {
                // All secrets are wrapped via SecureStorage before they touch AccountManager
                // (AES-256-GCM via hardware Keystore; B64: obfuscation fallback without one).
                // passwordMode deliberately stays plaintext: it is parsed with toIntOrNull()
                // on load, and a wrapped value would parse to null and silently downgrade a
                // two-password (mode 2) account to mode 1, breaking key unlock.
                accountManager.setAuthToken(account, AUTH_TOKEN_TYPE, SecureStorage.encrypt(session.accessToken))
                accountManager.setUserData(account, KEY_REFRESH_TOKEN, SecureStorage.encrypt(session.refreshToken))
                accountManager.setUserData(account, KEY_UID, SecureStorage.encrypt(session.uid))
                accountManager.setUserData(account, KEY_PASSWORD_MODE, session.passwordMode.toString())
                session.keySalt?.let { accountManager.setUserData(account, KEY_SALT, SecureStorage.encrypt(it)) }
                session.encPrivateKey?.let { accountManager.setUserData(account, KEY_ENC_PRIVATE_KEY, SecureStorage.encrypt(it)) }
                session.mailboxPassword?.let {
                    accountManager.setUserData(account, KEY_MAILBOX_PASSWORD, SecureStorage.encrypt(it))
                }
            } catch (_: Exception) {
                // The account may have been removed concurrently; nothing to persist then.
            }
        }
    }

    /**
     * Wipe cached key material when an unlock failure proves it is stale (wrong
     * passphrase, e.g. password changed remotely or two-password mode set up after
     * onboarding). Tokens are left intact so a re-auth flow can reuse the session.
     *
     * Clears: in-memory `mailboxPassword`, persisted `mailbox_password` user data,
     * and the `KeyManager` is left to re-unlock from fresh credentials on next login.
     *
     * Of the session [uid] only, the one whose unlock failed (2.2.5), as [updateTokens] takes tokens: a sync that read
     * the account's session before a re-authentication stored a new one, and failed after, used to wipe the NEW
     * session's mailbox password, and the account asked to sign in again at once. False when the account's session is
     * another one by now (nothing is cleared); true otherwise.
     */
    fun clearKeyMaterial(accountName: String, uid: String): Boolean = synchronized(writeLock) {
        sessions.computeIfPresent(accountName) { _, existing ->
            if (existing.uid == uid) existing.copy(mailboxPassword = null) else existing
        }
        val account = getAccount(accountName) ?: return@synchronized true
        try {
            // An empty stored id (unreadable after a lost Keystore key) keeps the old behaviour: the key material goes.
            val storedUid = accountManager.getUserData(account, KEY_UID)?.let { SecureStorage.decryptStrict(it) }
            if (!storedUid.isNullOrEmpty() && storedUid != uid) {
                false
            } else {
                accountManager.setUserData(account, KEY_MAILBOX_PASSWORD, null)
                true
            }
        } catch (_: Exception) {
            // Account may have been removed concurrently; nothing to do.
            true
        }
    }

    /**
     * The tokens a refresh of the session [uid] returned, for [accountName]. Each copy takes them only when it holds that
     * same session (2.2.5): the in-memory one, and the one stored in AccountManager (encrypted at rest; persisted when
     * the account exists). A refresh in flight while a re-authentication replaced the account's session used to land
     * its rotated tokens on the new session's id, a pair Proton refuses, and the account lost its working session. (A
     * sign-in's attempt is never here: its screen holds it, HumanVerification.SignInOwner.) True when a copy took them;
     * false when the account holds another session by now, or is gone: nobody keeps that session any more.
     */
    fun updateTokens(accountName: String, uid: String, accessToken: String, refreshToken: String): Boolean = synchronized(writeLock) {
        var taken = false
        sessions.computeIfPresent(accountName) { _, existing ->
            if (existing.uid == uid) {
                taken = true
                existing.copy(accessToken = accessToken, refreshToken = refreshToken)
            } else {
                existing
            }
        }
        val account = getAccount(accountName) ?: return@synchronized taken
        // An empty stored id (unreadable after a lost Keystore key) keeps the old behaviour: the tokens are stored.
        val storedUid = accountManager.getUserData(account, KEY_UID)?.let { SecureStorage.decryptStrict(it) }
        if (!storedUid.isNullOrEmpty() && storedUid != uid) return@synchronized taken
        accountManager.setAuthToken(account, AUTH_TOKEN_TYPE, SecureStorage.encrypt(accessToken))
        accountManager.setUserData(account, KEY_REFRESH_TOKEN, SecureStorage.encrypt(refreshToken))
        true
    }

    /**
     * True when [uid] is still the session [accountName] stores (2.2.5): a sync that worked with an older session (a
     * re-authentication stored a new one meanwhile) must not pause the account or ask it to sign in again for that old
     * session's failure. False without the account; true when either id is unknown (a session or a stored id that
     * could not be read, after a Keystore failure, proves no replacement: the old behaviour, pause and notification).
     */
    fun isAccountsSession(accountName: String, uid: String): Boolean = synchronized(writeLock) {
        if (uid.isEmpty()) return@synchronized true
        val account = getAccount(accountName) ?: return@synchronized false
        val storedUid = accountManager.getUserData(account, KEY_UID)?.let { SecureStorage.decryptStrict(it) }
        storedUid.isNullOrEmpty() || storedUid == uid
    }

    /** The session stored in AccountManager for [accountName], read past the in-memory one; null without an account. */
    fun getPersistedSession(accountName: String): AccountSession? = getAccount(accountName)?.let { loadFromAccountManager(it) }

    /**
     * The account's own session: the stored one, with the in-memory copy's tokens when that is the same session (a
     * refresh may have rotated them there first), never an older in-memory copy of another session. Falls back to
     * [getSession] for a name without an account.
     */
    fun getAccountsOwnSession(accountName: String): AccountSession? {
        val stored = getPersistedSession(accountName) ?: return getSession(accountName)
        val memory = sessions[accountName]
        return if (memory != null && memory.uid == stored.uid) memory else stored
    }

    fun removeSession(accountName: String) {
        sessions.remove(accountName)
    }

    fun removeStaleAccounts(activeNames: Set<String>) {
        val stale = sessions.keys - activeNames
        stale.forEach { sessions.remove(it) }
    }

    fun getAccount(accountName: String): Account? {
        return accountManager.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE)
            .firstOrNull { it.name == accountName }
    }

    fun getAllAccounts(): Array<Account> {
        return accountManager.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE)
    }

    private fun loadFromAccountManager(account: Account): AccountSession {
        // Raw stored values: either wrapped (KS:/B64:, written by 1.6.18+) or legacy
        // plaintext (pre-1.6.18). decryptStrict handles both without heuristics.
        val rawAccessToken = accountManager.peekAuthToken(account, AUTH_TOKEN_TYPE)
        val rawRefreshToken = accountManager.getUserData(account, KEY_REFRESH_TOKEN)
        val rawUid = accountManager.getUserData(account, KEY_UID)
        val rawKeySalt = accountManager.getUserData(account, KEY_SALT)
        val rawEncPrivateKey = accountManager.getUserData(account, KEY_ENC_PRIVATE_KEY)

        val session = AccountSession(
            accountName = account.name,
            accessToken = rawAccessToken?.let { SecureStorage.decryptStrict(it) } ?: "",
            refreshToken = rawRefreshToken?.let { SecureStorage.decryptStrict(it) } ?: "",
            uid = rawUid?.let { SecureStorage.decryptStrict(it) } ?: "",
            keySalt = rawKeySalt?.let { SecureStorage.decryptStrict(it) },
            encPrivateKey = rawEncPrivateKey?.let { SecureStorage.decryptStrict(it) },
            mailboxPassword = accountManager.getUserData(account, KEY_MAILBOX_PASSWORD)?.let {
                SecureStorage.decrypt(it)
            },
            passwordMode = accountManager.getUserData(account, KEY_PASSWORD_MODE)?.toIntOrNull() ?: 1
        )

        // Opportunistic migration: (re-)encrypt any secret still stored as legacy
        // plaintext OR as the B64: obfuscation fallback (which retries once the
        // Keystore recovers). Done as at-rest-only compare-and-set — NOT via
        // storeSession — so it never overwrites the in-memory session, and never
        // clobbers a token a concurrent updateTokens() rotated in the meantime.
        val needsMigration = listOfNotNull(rawAccessToken, rawRefreshToken, rawUid, rawKeySalt, rawEncPrivateKey)
            .any { it.isNotEmpty() && !SecureStorage.isHardwareEncrypted(it) }
        if (needsMigration) {
            SyncLog.i(TAG, "Encrypting stored credentials at rest for ${account.name}")
            migrateSecretsAtRest(account, rawAccessToken, rawRefreshToken, rawUid, rawKeySalt, rawEncPrivateKey)
        }

        return session
    }

    /**
     * Re-persist any not-yet-Keystore-encrypted secret (legacy plaintext, or a B64:
     * fallback from a prior Keystore outage) as real ciphertext, WITHOUT touching the
     * in-memory session. Each field is a compare-and-set against its currently stored
     * value: we only overwrite when it is STILL exactly what [loadFromAccountManager]
     * read, so a token that a concurrent [updateTokens] rotated + wrapped between the
     * read and here is left untouched instead of being clobbered with a stale value.
     */
    private fun migrateSecretsAtRest(
        account: Account,
        rawAccessToken: String?, rawRefreshToken: String?,
        rawUid: String?, rawKeySalt: String?, rawEncPrivateKey: String?,
    ) {
        try {
            rawAccessToken?.let { v ->
                if (v.isNotEmpty() && !SecureStorage.isHardwareEncrypted(v) &&
                    accountManager.peekAuthToken(account, AUTH_TOKEN_TYPE) == v
                ) {
                    accountManager.setAuthToken(account, AUTH_TOKEN_TYPE, SecureStorage.encrypt(v))
                }
            }
            migrateUserData(account, KEY_REFRESH_TOKEN, rawRefreshToken)
            migrateUserData(account, KEY_UID, rawUid)
            migrateUserData(account, KEY_SALT, rawKeySalt)
            migrateUserData(account, KEY_ENC_PRIVATE_KEY, rawEncPrivateKey)
        } catch (_: Exception) {
            // Best-effort; the next load retries. Never fatal to the session.
        }
    }

    private fun migrateUserData(account: Account, key: String, rawObserved: String?) {
        val v = rawObserved ?: return
        if (v.isEmpty() || SecureStorage.isHardwareEncrypted(v)) return
        if (accountManager.getUserData(account, key) == v) {
            accountManager.setUserData(account, key, SecureStorage.encrypt(v))
        }
    }

    companion object {
        private const val TAG = "AccountSession"
        const val AUTH_TOKEN_TYPE = "access"
        private const val KEY_REFRESH_TOKEN = "refresh_token"
        private const val KEY_UID = "uid"
        private const val KEY_SALT = "key_salt"
        private const val KEY_ENC_PRIVATE_KEY = "enc_private_key"
        private const val KEY_MAILBOX_PASSWORD = "mailbox_password"
        private const val KEY_PASSWORD_MODE = "password_mode"
    }
}
