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

    /**
     * The session of [accountName] while the account is on the phone, null once it is gone (2.2.10, B-120 review): what a
     * sync's preflight starts from, and what an unlock of its keys reads under the account's unlock lock
     * (SyncUtils.runSyncPreflight and ensureKeysUnlocked, SignedInUnlock). [getSession] by name still answers from memory
     * after Android's Settings removed the account, until the accounts listener drops it, and [getSession] with the
     * Account reads a removed account back in as an empty session.
     */
    fun signedInSession(accountName: String): AccountSession? = if (getAccount(accountName) == null) null else getSession(accountName)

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
                    // The password the user typed (KeySaltChoice.storesTypedPassword, 2.2.12) never goes there merely obscured: the account asks to sign in again.
                    accountManager.setUserData(account, KEY_MAILBOX_PASSWORD, SecureStorage.encrypt(it).takeIf { wrapped ->
                        !me.proton.sync.api.KeySaltChoice.storesTypedPassword(session) || SecureStorage.isHardwareEncrypted(wrapped)
                    })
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

    /**
     * The session [account] holds goes, in memory and in AccountManager: its tokens and id, its keys and their passphrase
     * (2.2.10, the user's start-over, recovery.StartOver: the key that sealed them is lost, so nothing reads them any more).
     * The account stays, with the Proton name a sign-in finds it by, and asks to sign in again, as after a session Proton
     * ended; until then it has nothing to send a request with. Returns what could still be read of the session.
     */
    fun dropSession(account: Account): AccountSession = synchronized(writeLock) {
        val held = loadFromAccountManager(account)
        sessions.remove(account.name)
        accountManager.peekAuthToken(account, AUTH_TOKEN_TYPE)?.let { accountManager.invalidateAuthToken(account.type, it) }
        for (key in listOf(KEY_REFRESH_TOKEN, KEY_UID, KEY_SALT, KEY_ENC_PRIVATE_KEY, KEY_MAILBOX_PASSWORD)) {
            accountManager.setUserData(account, key, null)
        }
        held
    }

    /**
     * Drops the in-memory sessions of accounts no longer on the phone; returns their names (2.2.10: the caller drops their
     * unlocked keys too, B-022).
     */
    fun removeStaleAccounts(activeNames: Set<String>): Set<String> {
        val stale = sessions.keys - activeNames
        stale.forEach { sessions.remove(it) }
        return stale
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
        // The key passphrase: wrapped before the other secrets were, so its older forms need SecureStorage.decrypt.
        val rawMailboxPassword = accountManager.getUserData(account, KEY_MAILBOX_PASSWORD)

        val session = AccountSession(
            accountName = account.name,
            accessToken = rawAccessToken?.let { SecureStorage.decryptStrict(it) } ?: "",
            refreshToken = rawRefreshToken?.let { SecureStorage.decryptStrict(it) } ?: "",
            uid = rawUid?.let { SecureStorage.decryptStrict(it) } ?: "",
            keySalt = rawKeySalt?.let { SecureStorage.decryptStrict(it) },
            encPrivateKey = rawEncPrivateKey?.let { SecureStorage.decryptStrict(it) },
            mailboxPassword = rawMailboxPassword?.let { SecureStorage.decrypt(it) },
            passwordMode = accountManager.getUserData(account, KEY_PASSWORD_MODE)?.toIntOrNull() ?: 1
        )

        // Opportunistic migration: (re-)encrypt any secret still stored as legacy
        // plaintext OR as the B64: obfuscation fallback (which retries once the
        // Keystore recovers). Done as at-rest-only compare-and-set — NOT via
        // storeSession — so it never overwrites the in-memory session, and never
        // clobbers a token a concurrent updateTokens() rotated in the meantime.
        val needsMigration = listOfNotNull(rawAccessToken, rawRefreshToken, rawUid, rawKeySalt, rawEncPrivateKey, rawMailboxPassword)
            .any { it.isNotEmpty() && !SecureStorage.isHardwareEncrypted(it) }
        if (needsMigration) {
            SyncLog.i(TAG, "Encrypting stored credentials at rest for ${account.name}")
            migrateSecretsAtRest(account, rawAccessToken, rawRefreshToken, rawUid, rawKeySalt, rawEncPrivateKey, rawMailboxPassword)
        }

        return session
    }

    /**
     * Re-persist any not-yet-Keystore-encrypted secret (legacy plaintext, or a B64: fallback from a Keystore outage) as
     * real ciphertext, WITHOUT touching the in-memory session. What is encrypted is the secret ([reencryptedValue]),
     * never the stored text: encrypting a B64: value itself (through 2.2.7) wrapped it twice, and the next load read the
     * inner B64: text as the secret, so the account had to sign in again (B-025). The key passphrase is migrated too.
     * Each field is a compare-and-set against what [loadFromAccountManager] read, under [writeLock] like every other
     * write, so a token [updateTokens] rotated or a key passphrase [clearKeyMaterial] removed meanwhile is never put back.
     */
    private fun migrateSecretsAtRest(
        account: Account,
        rawAccessToken: String?, rawRefreshToken: String?,
        rawUid: String?, rawKeySalt: String?, rawEncPrivateKey: String?, rawMailboxPassword: String?,
    ) {
        synchronized(writeLock) {
            try {
                reencryptedValue(rawAccessToken, SecureStorage::decryptStrict, SecureStorage::encrypt)?.let { wrapped ->
                    if (accountManager.peekAuthToken(account, AUTH_TOKEN_TYPE) == rawAccessToken) {
                        accountManager.setAuthToken(account, AUTH_TOKEN_TYPE, wrapped)
                    }
                }
                migrateUserData(account, KEY_REFRESH_TOKEN, rawRefreshToken, SecureStorage::decryptStrict)
                migrateUserData(account, KEY_UID, rawUid, SecureStorage::decryptStrict)
                migrateUserData(account, KEY_SALT, rawKeySalt, SecureStorage::decryptStrict)
                migrateUserData(account, KEY_ENC_PRIVATE_KEY, rawEncPrivateKey, SecureStorage::decryptStrict)
                // The key passphrase too (B-025), read as loadFromAccountManager reads it.
                migrateUserData(account, KEY_MAILBOX_PASSWORD, rawMailboxPassword, SecureStorage::decrypt)
            } catch (_: Exception) {
                // Best-effort; the next load retries. Never fatal to the session.
            }
        }
    }

    private fun migrateUserData(account: Account, key: String, rawObserved: String?, read: (String) -> String) {
        val wrapped = reencryptedValue(rawObserved, read, SecureStorage::encrypt) ?: return
        if (accountManager.getUserData(account, key) == rawObserved) accountManager.setUserData(account, key, wrapped)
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

        /**
         * What the start-up migration stores for a secret stored as [raw], or null to leave it (B-025): the secret as
         * [read] gives it (plaintext from before 1.6.18 as it is, a B64: value as what it hides), [encrypt]ed. Null for
         * nothing stored, real Keystore ciphertext (KS:), a value that reads as empty, or the same text again (the
         * Keystore still failing gives the same B64: text: nothing to write).
         */
        internal fun reencryptedValue(raw: String?, read: (String) -> String, encrypt: (String) -> String): String? {
            if (raw.isNullOrEmpty() || SecureStorage.isHardwareEncrypted(raw)) return null
            val plain = read(raw).takeIf { it.isNotEmpty() } ?: return null
            return encrypt(plain).takeIf { it != raw }
        }
    }
}
