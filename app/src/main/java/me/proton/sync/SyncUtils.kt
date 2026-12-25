package me.proton.sync

import android.accounts.Account
import android.accounts.AccountManager
import android.content.ContentProviderClient
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.CalendarContract
import android.provider.ContactsContract
import androidx.preference.PreferenceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import android.content.SyncResult
import android.os.Bundle
import me.proton.sync.account.AccountSession
import me.proton.sync.account.AccountSessionManager
import me.proton.sync.api.HumanVerification
import me.proton.sync.api.ProtonApiClient
import me.proton.sync.api.ProtonRefusal
import me.proton.sync.api.SessionRefusals
import me.proton.sync.api.TokenRefresher
import me.proton.sync.api.protonErrorSuffix
import me.proton.sync.billing.SubscriptionGate
import me.proton.sync.crypto.KeyManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.locks.ReentrantLock

/**
 * Shared utilities for sync adapters.
 *
 * Consolidates common patterns used across CalendarSyncAdapter, CalendarMapper,
 * ContactsSyncAdapter, and ContactsMapper to avoid DRY violations:
 *
 * - [asCallerSyncAdapter] — ContentProvider URI wrapping (4 duplicates → 1)
 * - [isAuthFailure] — exception classification for re-login detection
 * - [ensureKeysUnlocked] — PGP key re-unlock after process restart
 * - [runUninterruptible] — uninterruptible coroutine execution for sync adapters
 * - [withSyncLock] — per-account concurrent sync prevention
 */
object SyncUtils {

    /**
     * Wraps a ContentProvider URI with sync adapter parameters.
     *
     * Android's ContentProvider requires CALLER_IS_SYNCADAPTER=true plus the account
     * name/type when a sync adapter modifies data. Without this, the provider either
     * rejects the operation or marks the row as DIRTY (triggering an upload loop).
     *
     * This function replaces four duplicate private implementations:
     * - CalendarSyncAdapter.asCallerSyncAdapter()
     * - CalendarMapper.asCallerSyncAdapter()
     * - ContactsSyncAdapter.syncAdapterUri()
     * - ContactsMapper.addCallerIsSyncAdapter()
     *
     * @param uri The base ContentProvider URI (e.g., CalendarContract.Events.CONTENT_URI)
     * @param account The sync account (provides name and type for the query parameters)
     * @return URI with caller_is_syncadapter, account_name, and account_type appended
     */
    fun asCallerSyncAdapter(uri: Uri, account: Account): Uri {
        return uri.buildUpon()
            .appendQueryParameter("caller_is_syncadapter", "true")
            .appendQueryParameter("account_name", account.name)
            .appendQueryParameter("account_type", account.type)
            .build()
    }

    /**
     * The contacts' data rows of [account] alone, for a query. The account goes into the address, by which every contacts provider narrows the
     * rows itself (an account it does not know has none), and never into the selection: for an app that targets Android 17, Google takes the
     * account columns out of the data table (2.3.0).
     */
    fun dataOf(account: Account): Uri = asCallerSyncAdapter(android.provider.ContactsContract.Data.CONTENT_URI, account)

    /**
     * Clear the DIRTY=1 flag on a contacts RawContacts row after a successful upload.
     *
     * Best-effort: any provider exception is logged and swallowed. Failure here is rare
     * (the upload itself just succeeded against the same provider) and not worth
     * propagating up the call stack — the next sync will retry the upload, which is
     * idempotent at the Proton API level (matched on UID).
     *
     * Whether a row was cleared: none is where it is deleted ([onlyIfNotDeleted]), changed since ([version]), or the call failed.
     */
    fun clearContactDirtyFlag(
        provider: ContentProviderClient,
        account: Account,
        rawContactId: Long,
        tag: String,
        /** Leave a row the user deleted in the meantime alone, so its deletion is still uploaded. */
        onlyIfNotDeleted: Boolean = false,
        /** Only while the row is still of this version (RawContacts.VERSION), which rises with every change of the contact (2.2.13). */
        version: Long? = null
    ): Boolean {
        val values = ContentValues().apply { put(ContactsContract.RawContacts.DIRTY, 0) }
        val only = listOfNotNull(
            if (onlyIfNotDeleted) "${ContactsContract.RawContacts.DELETED} = 0" else null,
            version?.let { "${ContactsContract.RawContacts.VERSION} = $it" }
        )
        return try {
            provider.update(
                asCallerSyncAdapter(
                    ContentUris.withAppendedId(ContactsContract.RawContacts.CONTENT_URI, rawContactId),
                    account
                ),
                values,
                if (only.isEmpty()) null else only.joinToString(" AND "),
                null
            ) > 0
        } catch (e: Exception) {
            SyncLog.w(tag, "Could not clear dirty flag for raw contact $rawContactId", e)
            false
        }
    }

    /**
     * Clear the DIRTY=1 flag on a calendar Events row after a successful upload.
     *
     * Best-effort: see [clearContactDirtyFlag] for rationale.
     */
    fun clearCalendarEventDirtyFlag(provider: ContentProviderClient, account: Account, androidEventId: Long, tag: String) {
        val values = ContentValues().apply { put(CalendarContract.Events.DIRTY, 0) }
        try {
            provider.update(
                ContentUris.withAppendedId(
                    asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account),
                    androidEventId
                ),
                values, null, null
            )
        } catch (e: Exception) {
            SyncLog.w(tag, "Could not clear dirty flag for local event $androidEventId", e)
        }
    }

    /**
     * Give a calendar Events row its DIRTY=1 flag back: [clearCalendarEventDirtyFlag] took it together with an edit the
     * user saved at that very moment (CalendarSyncAdapter.clearSentEdit, 2.2.10). Best-effort, like it.
     */
    fun markCalendarEventDirty(provider: ContentProviderClient, account: Account, androidEventId: Long, tag: String) {
        val values = ContentValues().apply { put(CalendarContract.Events.DIRTY, 1) }
        try {
            provider.update(
                ContentUris.withAppendedId(
                    asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account),
                    androidEventId
                ),
                values, null, null
            )
        } catch (e: Exception) {
            SyncLog.w(tag, "Could not mark local event $androidEventId as changed", e)
        }
    }

    /**
     * The address-book Account.name now always mirrors the parent account's display
     * name. Earlier versions (v1.3.79+) derived a separate email-shaped name from the
     * stored `proton_username` (e.g. parent="Alice" → child="alice@example.com"),
     * on the hypothesis that Samsung's "save new contact" picker subtitle requires
     * email-shaped names. We now know that subtitle is gated by Samsung's per-type
     * allowlist, which our type isn't
     * on — so the email-shape derivation gave us no benefit while making one logical
     * Proton account appear under two different names in Android Settings → Manage
     * accounts (one per provider).
     *
     * v1.4.14 collapses both to `parent.name`. The existing `migrateAddressBookAccount-
     * Names` runs on every app start and detects the new desired name (==parent.name);
     * mismatched children are renamed in-place and contact rows re-pointed to the new
     * account_name automatically.
     *
     * Until that start a renamed account's address book keeps its old name, and so it does without the contacts permission: it is
     * found by its link then (2.2.11), or the card's contacts switch addressed an account that does not exist.
     */
    fun addressBookAccountName(am: AccountManager, parentAccount: Account): String =
        am.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK)
            .firstOrNull { am.getUserData(it, SyncConstants.EXTRA_PARENT_ACCOUNT_NAME) == parentAccount.name }?.name
            // One without an address book of its own: never another account's, which goes by that name until the next start.
            ?: if (isAddressBookOfAnother(am, parentAccount.name, parentAccount.name)) parentAccount.name + " (contacts)" else parentAccount.name

    /**
     * Whether an address book named [name] is there that belongs to another account on the phone than [parentName]: one renamed,
     * whose address book takes its new name at the app's next start. Its name is free for nobody until then (2.2.11, B-127).
     */
    fun isAddressBookOfAnother(am: AccountManager, name: String, parentName: String): Boolean {
        val book = am.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK).firstOrNull { it.name == name } ?: return false
        val owner = am.getUserData(book, SyncConstants.EXTRA_PARENT_ACCOUNT_NAME) ?: return false
        return owner != parentName && am.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE).any { it.name == owner }
    }

    /**
     * Checks whether an exception indicates an authentication failure (token expired/invalid).
     *
     * Used by both sync adapters to decide whether to bump numAuthExceptions
     * (which triggers Android's re-login flow) vs numIoExceptions.
     *
     * Also returns true for [KeysNotUnlockedException]: if we cannot decrypt the
     * user's data with the cached key material, the user must re-authenticate
     * (typically because the mailbox password has changed or the account moved
     * to two-password mode).
     */
    fun isAuthFailure(e: Exception): Boolean {
        if (e is KeysNotUnlockedException) return true
        val msg = e.message ?: ""
        return msg.contains("401") || msg.contains("403") ||
            msg.contains("Unauthorized") || msg.contains("Invalid access token") ||
            msg.contains("Expired access token")
    }

    /**
     * Thrown by [ensureKeysUnlocked] when stored credentials cannot unlock the user's
     * key ring after multiple attempts. Distinct from token-expiry exceptions because
     * the remediation differs: re-entering the same login password will not help if
     * the account moved to two-password mode or the mailbox password was rotated.
     *
     * [signedOut] (2.2.10, B-120 review): the account was signed out (removed from the phone) while the unlock waited
     * for its lock or ran ([SignedInUnlock]), or its session was replaced while the unlock ran ([replaced]). Nothing is
     * wrong with its keys and nobody is left to ask: its caller stops without a pause or a "sign in again" notification.
     *
     * [sessionUid] (2.2.10, B-120 review F2): the session whose stored credentials failed, the one [ensureKeysUnlocked]
     * read under the unlock lock; null when not known. A sync waits there while another unlocks, and a sign-in or a
     * restore may store a new session meanwhile: the failure is that session's, and its caller clears that session's key
     * material and asks it to sign in again, not the one it read before it waited.
     *
     * [replaced] (2.2.10, review finding ACC-1), always with [signedOut]: the account is still here, but a restore over it
     * or a re-authentication stored another session while the unlock ran ([SignedInUnlock.replaced]). What the unlock made
     * from the former session was dropped; its caller stops as quietly as for a sign-out, as the restore and the sign-in
     * ask for the syncs of the new session themselves.
     */
    class KeysNotUnlockedException(
        val accountName: String,
        message: String,
        val signedOut: Boolean = false,
        val sessionUid: String? = null,
        val replaced: Boolean = false,
    ) : Exception(message)

    /**
     * Per-account lock that serialises [ensureKeysUnlocked]. When ContactsSync and
     * CalendarSync run in parallel for the same account (a typical "Sync all" tap),
     * both used to call [ensureKeysUnlocked] simultaneously, the cache-miss check
     * was non-atomic, and both threads ended up doing the full unlock work
     * end-to-end. Observed in v1.3.54 logs as 38 KeyManager unlock lines for
     * an account with 19 subkeys (each one logged twice).
     *
     * The lock is held only across the cache check + unlock work; once one thread
     * populates KeyManager's cache, the other waits, sees the cache hit on
     * `isKeyUnlocked(...)`, and returns immediately.
     */
    private val unlockLocks = ConcurrentHashMap<String, ReentrantLock>()

    /**
     * How long an unlocked key ring is trusted before the keys are fetched again.
     *
     * Proton adds keys to a live account: opting into post-quantum crypto generates a v6 user key
     * AND v6 address keys, and adding an address generates more. Keys are additive, so nothing
     * already decryptable breaks, but anything encrypted to a NEW key is unreadable to a ring that
     * predates it. `setupCalendarKeys` wraps the calendar passphrase to the primary ADDRESS key,
     * so a new primary is enough to fail calendar unlock outright.
     *
     * Without a bound the ring was trusted for the whole process lifetime and only a process death
     * could pick new keys up.
     *
     * The refetch costs one `getAddresses` call; re-adding keys already in the ring is deduped
     * inside KeyManager, so a refresh that finds nothing new is close to free.
     */
    private const val KEY_CACHE_TTL_MS = 30 * 60 * 1000L
    private val keysLoadedAt = ConcurrentHashMap<String, Long>()

    /**
     * Force the next [ensureKeysUnlocked] for this account to refetch instead of trusting the
     * cached ring. Call this when something fails in a way a missing key would explain, so the
     * retry self-heals rather than waiting out [KEY_CACHE_TTL_MS].
     */
    fun invalidateKeyCache(accountName: String) {
        keysLoadedAt.remove(accountName)
    }

    /** Whether [accountName]'s keys were read from Proton at [sinceMs] or later, and not found wanting since ([invalidateKeyCache]). */
    fun keysReadSince(accountName: String, sinceMs: Long): Boolean = (keysLoadedAt[accountName] ?: -1L) >= sinceMs

    /**
     * Drops the unlocked keys held under [accountName] and the key cache's clock ([invalidateKeyCache]), for a name that
     * is no account's any more, or whose account now has another session (2.2.10, B-120 review): a removal, the former
     * name of a renamed account, a restore over an account, a sign-out while an unlock ran ([SignedInUnlock]). Left there,
     * the keys stayed in memory, unwiped, until the app ended, and an account given that name within half an hour found
     * them "fresh" ([keyCacheIsFresh]) and worked with them: it encrypted its contact cards to the former account's user
     * key and signed them with it. Call it once the name's session is gone or replaced: a sync waiting for the keys then
     * reads no session, or the new one, under the unlock lock, and never makes the former keys again. A sync still at work under that name has lost its
     * keys, so what it cannot open is reported and tried again, not given up ([keysIncomplete], 2.2.12), until a load says otherwise.
     */
    fun forgetKeys(keyManager: KeyManager, accountName: String) {
        keysIncompleteByAccount[accountName] = true
        keyManager.clearKeyRing(accountName)
        invalidateKeyCache(accountName)
    }

    /**
     * Why a read of an account's addresses failed ([doEnsureKeysUnlocked]): Proton's HTTP status [httpCode] where it
     * answered, else the exception [cause] the read threw. The sync goes on without the address keys when the user key
     * unlocks, and a calendar with keys is then skipped, with this as its cause (calendar.AddressKeysMissing).
     */
    class AddressReadFailure(val httpCode: Int?, val cause: Throwable?)

    /** The last failed read of each account's addresses in this process, until one succeeds ([recordAddressRead]). */
    private val addressReadFailures = ConcurrentHashMap<String, AddressReadFailure>()

    /** [doEnsureKeysUnlocked]'s record of a read of [accountName]'s addresses: its [failure], or null when it succeeded. */
    internal fun recordAddressRead(accountName: String, failure: AddressReadFailure?) {
        if (failure == null) {
            addressReadFailures.remove(accountName)
        } else {
            addressReadFailures[accountName] = failure
            // A failed read says nothing about the keys: what an earlier read found no longer stands (AddressKeysLocked).
            addressKeyReads.remove(accountName)
        }
    }

    /** Why the last read of [accountName]'s addresses failed, or null when it succeeded or none failed in this process. */
    fun addressReadFailure(accountName: String): AddressReadFailure? = addressReadFailures[accountName]

    /** The last failed read of each account's user keys in this process, until one succeeds; the backup waits for either read (2.2.12). */
    private val userReadFailures = ConcurrentHashMap<String, AddressReadFailure>()

    /** Why the last read of [accountName]'s addresses or of its user keys failed, or null when neither did. */
    fun keyReadFailure(accountName: String): AddressReadFailure? = addressReadFailure(accountName) ?: userReadFailures[accountName]

    /** What the last SUCCESSFUL read of each account's addresses left it with, until a read fails (AddressKeysLocked). */
    private val addressKeyReads = ConcurrentHashMap<String, AddressKeysLocked.Read>()

    /**
     * [doEnsureKeysUnlocked]'s record of a read of [accountName]'s addresses that succeeded, after their keys were unlocked
     * ([addressKeys], every key of every address). Asks KeyManager which keys it can read only when none loaded.
     */
    private fun recordAddressKeys(
        accountName: String,
        addressKeys: List<me.proton.sync.api.models.UserKey>,
        keyManager: KeyManager,
        tag: String
    ) {
        val loaded = keyManager.hasAddressKeys(accountName)
        val active = addressKeys.filter { it.active == 1 }
        val readable = if (loaded || active.isEmpty()) active.size else active.count { keyManager.canParseKey(it.privateKey) }
        // Left out for their token's signature (B-131), which no sign-in changes: asked only when none loaded, as above.
        val leftOut = if (loaded) emptySet() else keyManager.addressKeysLeftOut(accountName)
        val notSigned = active.count { it.id in leftOut && keyManager.canParseKey(it.privateKey) }
        val state = AddressKeysLocked.state(active.size, readable, loaded, notSigned)
        recordAddressKeysRead(accountName, AddressKeysLocked.Read(state, active.size))
        if (state != AddressKeysLocked.State.LOADED) {
            SyncLog.w(tag, "No address key of $accountName loaded although its addresses were read: $state (${active.size} active, $readable readable)")
        }
    }

    /** Keep [read] as what the last successful read of [accountName]'s addresses left it with ([recordAddressKeys]). */
    internal fun recordAddressKeysRead(accountName: String, read: AddressKeysLocked.Read) {
        addressKeyReads[accountName] = read
    }

    /** What the last successful read of [accountName]'s addresses left it with, or null when the last read failed or none was made. */
    internal fun addressKeysRead(accountName: String): AddressKeysLocked.Read? = addressKeyReads[accountName]

    /**
     * Why the account must sign in again because the stored mailbox password opens none of its address keys
     * (AddressKeysLocked.signsInAgain), or null when it need not; [anyAddressKeyLoaded] is KeyManager.hasAddressKeys now.
     * Read by [runSyncPreflight] right after [ensureKeysUnlocked]: no address key loaded means that call read the
     * addresses itself (the cached ring is never fresh without one), so the record is this run's.
     */
    internal fun addressKeysLockedOut(accountName: String, anyAddressKeyLoaded: Boolean): String? {
        val read = addressKeyReads[accountName]
        if (!AddressKeysLocked.signsInAgain(read, anyAddressKeyLoaded)) return null
        return AddressKeysLocked.message(accountName, read?.activeKeys ?: 0)
    }

    /**
     * Per account: whether its last key load (doEnsureKeysUnlocked) left a key missing (2.2.9): a list of its user or address
     * keys could not be read, or an active key this app can read did not open, but for an address key refused for good
     * (AddressKeysLocked.noneMissing, 2.2.12). Read through [keysIncomplete].
     */
    private val keysIncompleteByAccount = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /**
     * Whether [accountName]'s last key load left a key missing, so that an item that did not decrypt is reported and tried
     * again (DecryptionFailures.reported). False when every active key this app can read opened, or was refused for good: an
     * item that still does not decrypt is then encrypted to a key no later sync opens (an inactive one after a password
     * reset, say), and failing every run over it would raise a notice the user cannot clear.
     */
    fun keysIncomplete(accountName: String): Boolean = keysIncompleteByAccount[accountName] == true

    /**
     * Per account: whether its last key load left one of its active user keys out of the ring its contact cards are
     * checked with (2.2.10, B-120 and B-100; KeyManager.checkCardSignature, hasCardCheckKey): Proton's list of them unread,
     * or one that did not open, that this build cannot read, or that did not go into that ring. Read through
     * [userKeysIncomplete]; [readableUserKeysIncompleteByAccount] leaves out the keys this build cannot read.
     */
    private val userKeysIncompleteByAccount = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val readableUserKeysIncompleteByAccount = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /**
     * Whether [accountName]'s last key load left one of its active user keys out of the ring its contact cards are checked
     * with, one this build cannot read included (the second B-120 review, KEYS-INCOMPLETE-SCOPE): a card no user key here
     * verifies may then be signed by the missing one, so it is no verdict on the card (ContactCardSignature.keyFieldsUse
     * waits, and the log line says so). Unlike [keysIncomplete], the address keys play no part: contact cards are encrypted
     * and signed with user keys only. False before any key load in this process, as [keysIncomplete] is.
     */
    fun userKeysIncomplete(accountName: String): Boolean = userKeysIncompleteByAccount[accountName] == true

    /**
     * [userKeysIncomplete] without the keys this build cannot read: Proton's list of the user keys unread, or one this
     * build can read that did not open or did not go into the card check ring. The one-time re-sign waits for it
     * (contacts.ContactCardResignPass, B-100): versions up to 2.2.7 signed with a key they could read, which this build
     * reads too, while a card signed by a key it cannot read fails both checks and is left alone, which is safe.
     */
    fun readableUserKeysIncomplete(accountName: String): Boolean = readableUserKeysIncompleteByAccount[accountName] == true

    /** Per account: whether its last read of the user keys found an active post-quantum (v6) one ([hasPostQuantumUserKey]). */
    private val postQuantumByAccount = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /**
     * Whether [accountName]'s last read of its user keys found an active post-quantum (v6) one: such an account may hold
     * events that 2.2.8 left without their encrypted fields or with stale ones (calendar.BlankEventRepair).
     */
    fun hasPostQuantumUserKey(accountName: String): Boolean = postQuantumByAccount[accountName] == true

    private fun keyCacheIsFresh(accountName: String, keyManager: KeyManager): Boolean {
        if (!keyManager.isKeyUnlocked(accountName) || !keyManager.hasAddressKeys(accountName)) return false
        val loadedAt = keysLoadedAt[accountName] ?: return false
        return System.currentTimeMillis() - loadedAt in 0 until KEY_CACHE_TTL_MS
    }

    /**
     * Re-unlocks PGP user and address keys if the process has restarted, or if the cached ring is
     * older than [KEY_CACHE_TTL_MS] or was dropped by [invalidateKeyCache].
     *
     * Both sync adapters call this before performing sync operations because
     * Android may kill and restart the sync adapter process, losing in-memory
     * key material. Retries up to 3 times with 500ms delay between attempts.
     *
     * @param account The account whose keys to unlock
     * @param sessionOf The account's session as it is now, null once the account is gone
     *   (AccountSessionManager.signedInSession): read under the unlock lock, for its mailboxPassword and
     *   encPrivateKey, again between the attempts and after the unlock ([SignedInUnlock], 2.2.10, B-120 review; a
     *   session replaced meanwhile counts as gone since review finding ACC-1)
     * @param keyManager The key manager to check/unlock keys
     * @param apiClient The API client to fetch address keys
     * @param tag Log tag for the calling adapter
     * @return the session the keys were unlocked with, the one read under the lock (a sign-in or a restore may have
     *   stored it while this call waited; 2.2.10, B-120 review F2); null when the cached keys were fresh and nothing
     *   was unlocked
     * @throws KeysNotUnlockedException when the keys did not unlock, naming the session whose credentials failed
     *   ([KeysNotUnlockedException.sessionUid]); [KeysNotUnlockedException.signedOut] when the account was signed out
     *   meanwhile, with [KeysNotUnlockedException.replaced] when its session was replaced instead
     */
    fun ensureKeysUnlocked(
        account: Account,
        sessionOf: (String) -> AccountSession?,
        keyManager: KeyManager,
        apiClient: ProtonApiClient,
        tag: String
    ): AccountSession? {
        // Fast path: ring populated AND not yet stale, no lock needed.
        if (keyCacheIsFresh(account.name, keyManager)) return null

        val lock = unlockLocks.getOrPut(account.name) { ReentrantLock() }
        lock.lock()
        try {
            // Re-check inside the lock: another thread may have unlocked while we
            // were waiting. This converts the second concurrent caller into a no-op
            // instead of duplicating ~20 PGP key extractions.
            if (keyCacheIsFresh(account.name, keyManager)) return null

            // The session read again here, under the lock: a sync that read it before a sign-out and waited here used to
            // unlock the user key of a removed account, the one call that still makes an account's ring, and its keys
            // stayed in memory until the app ended (2.2.10, B-120 review). Checked again after the unlock (SignedInUnlock),
            // and between its attempts: no attempt with the credentials of a session gone or replaced (review finding
            // ACC-1: a restore over the account stored another one meanwhile, and the next attempt made the ring again
            // from the former session's key).
            // Its failure names it, and it is returned: its caller judges the unlock by it, not by a session it read before.
            return SignedInUnlock.run(account.name, sessionOf, clear = { name -> forgetKeys(keyManager, name) }) { session ->
                val mbPassword = session.mailboxPassword
                    ?: throw KeysNotUnlockedException(account.name, "No cached mailbox password for ${account.name}", sessionUid = session.uid)
                val encPrivateKey = session.encPrivateKey
                    ?: throw KeysNotUnlockedException(account.name, "No cached encrypted private key for ${account.name}", sessionUid = session.uid)
                doEnsureKeysUnlocked(account, mbPassword, encPrivateKey, keyManager, apiClient, tag, session.uid) {
                    SignedInUnlock.sameSession(session, sessionOf(account.name))
                }
                session
            }
        } finally {
            lock.unlock()
        }
    }

    private fun doEnsureKeysUnlocked(
        account: Account,
        mbPassword: String,
        encPrivateKey: String,
        keyManager: KeyManager,
        apiClient: ProtonApiClient,
        tag: String,
        sessionUid: String,
        signedIn: () -> Boolean,
    ) {
        var lastError: String? = null
        for (attempt in 1..3) {
            // Signed out, or the session replaced, during the attempt before (review finding ACC-1): no further attempt,
            // whose user key would make the account's ring anew from the former session's credentials (SignedInUnlock
            // then drops what that attempt made).
            if (attempt > 1 && !signedIn()) break
            try {
                keyManager.unlockUserKeyWithMailboxPassword(account.name, mbPassword.toCharArray(), encPrivateKey)
                SyncLog.i(tag, "Re-unlocked keys for ${account.name} from stored credentials")
                var addressKeysRefreshed = false
                var userKeysRefreshed = false
                var userKeysComplete = false
                var addressKeysComplete = false
                var userKeysLoad: UserKeysLoad? = null
                runBlocking {
                    // Every user key before the address keys: their tokens may be encrypted to any of them (2.2.9).
                    val users = loadAllUserKeys(account, mbPassword, keyManager, apiClient, tag)
                    userKeysLoad = users
                    userKeysRefreshed = users != null
                    userKeysComplete = users?.complete == true
                    try {
                        val addressesResponse = apiClient.getAddresses(account.name)
                        if (addressesResponse.isSuccessful) {
                            recordAddressRead(account.name, null)
                            val allAddressKeys = addressesResponse.body()?.addresses?.flatMap { addr ->
                                (addr.keys ?: emptyList()).onEach { it.addressEmail = addr.email }
                            } ?: emptyList()
                            // Nothing to open counts as complete; otherwise every active key this app can read must open (2.2.9).
                            addressKeysComplete = allAddressKeys.isEmpty()
                            if (allAddressKeys.isNotEmpty()) {
                                val opened = keyManager.unlockAddressKeysWithMailboxPassword(account.name, mbPassword.toCharArray(), allAddressKeys)
                                addressKeysRefreshed = true
                                // One refused for good is not missing: no later sync opens it (2.2.12, B-131).
                                val refused = keyManager.addressKeysRefusedForGood(account.name)
                                val readable = allAddressKeys.filter { it.active == 1 && keyManager.canParseKey(it.privateKey) }
                                addressKeysComplete = AddressKeysLocked.noneMissing(
                                    readable.size, opened, readable.count { it.id in refused }, userKeysAllHere = users?.readableInCardCheck == true
                                )
                            }
                            // What the read left the account with, for the sign-in-again rule (AddressKeysLocked).
                            recordAddressKeys(account.name, allAddressKeys, keyManager, tag)
                        } else {
                            // Silent until 2.0.2.
                            SyncLog.w(tag, "Address keys not refreshed: HTTP ${addressesResponse.code()}${addressesResponse.protonErrorSuffix()}")
                            recordAddressRead(account.name, AddressReadFailure(addressesResponse.code(), null))
                        }
                    } catch (e: Exception) {
                        SyncLog.w(tag, "Failed to re-unlock address keys: ${e.message}")
                        recordAddressRead(account.name, AddressReadFailure(null, e))
                    }
                }
                // Verify what we promised — guards against silent partial unlocks.
                if (!keyManager.isKeyUnlocked(account.name)) {
                    throw IllegalStateException("KeyManager reports ${account.name} still locked after unlock call")
                }
                // Only start the freshness clock when the keys really were re-read from the API.
                // The address fetch above swallows its own failures, and stamping after one would
                // pin a ring that is already known to be stale for a full KEY_CACHE_TTL_MS. The same
                // for the user keys (2.2.9): a failed read of them is tried again by the next sync.
                if (addressKeysRefreshed && userKeysRefreshed) keysLoadedAt[account.name] = System.currentTimeMillis()
                keysIncompleteByAccount[account.name] = !(userKeysComplete && addressKeysComplete)
                // The user keys alone, for the contact card checks (B-120, B-100): the address keys sign no card.
                userKeysIncompleteByAccount[account.name] = userKeysLoad?.allInCardCheck != true
                readableUserKeysIncompleteByAccount[account.name] = userKeysLoad?.readableInCardCheck != true
                return // Success
            } catch (e: Exception) {
                lastError = e.message
                SyncLog.w(tag, "Key unlock attempt $attempt/3 failed for ${account.name}: $lastError")
                if (attempt < 3) Thread.sleep(500) // Brief delay before retry — runs on sync adapter thread, not UI
            }
        }
        throw KeysNotUnlockedException(
            account.name,
            "Could not unlock keys for ${account.name} after 3 attempts: $lastError",
            sessionUid = sessionUid,
        )
    }

    /**
     * What [loadAllUserKeys] made of an account's active user keys: [complete] when every one this app can read opened
     * (the account ring, which decrypts); [allInCardCheck] when every one is in the ring contact cards are checked with
     * (KeyManager.hasCardCheckKey), one this app cannot read counting as missing; [readableInCardCheck] the same for the
     * ones it can read (SyncUtils.userKeysIncomplete, readableUserKeysIncomplete; 2.2.10, the second B-120 review).
     */
    private class UserKeysLoad(val complete: Boolean, val allInCardCheck: Boolean, val readableInCardCheck: Boolean)

    /**
     * Loads every active user key of [account] into its ring with the stored mailbox password [mbPassword], and makes the
     * first active primary one the key its contact cards are written with (KeyManager.useUserKeyForWrites), as a sign-in
     * does. What it made of them ([UserKeysLoad]) when Proton's list of the user keys was read, null (logged) when it could
     * not be: the freshness clock then stays stopped, so the next sync reads them again, while the stored key keeps working.
     *
     * The stored session holds only the user key the sign-in unlocked first, and until 2.2.9 a restarted app rebuilt the
     * ring from that one key. Proton's post-quantum opt-in adds a second user key and splits the address keys' tokens
     * between the two (tested 2026-12-18): the existing address keys' tokens move to the new key, the new address keys'
     * tokens stay on the old one. A phone signed in before the opt-in then lost, at its next restart, the address key its
     * calendars' passphrases are wrapped to: every new or changed event arrived without its title and description, and
     * contacts made on the web after the opt-in never arrived. One signed in after it lost the old user key, which every
     * contact written before the opt-in is encrypted to. Proton locks every user key with the one key password
     * (KeyManager.addUserKeyWithMailboxPassword), so the stored mailbox password opens them all without a new sign-in.
     */
    private suspend fun loadAllUserKeys(
        account: Account,
        mbPassword: String,
        keyManager: KeyManager,
        apiClient: ProtonApiClient,
        tag: String
    ): UserKeysLoad? {
        val response = try {
            apiClient.getUser(account.name)
        } catch (e: Exception) {
            SyncLog.w(tag, "User keys of ${account.name} not refreshed: ${e.message}")
            userReadFailures[account.name] = AddressReadFailure(null, e)
            return null
        }
        if (!response.isSuccessful) {
            SyncLog.w(tag, "User keys of ${account.name} not refreshed: HTTP ${response.code()}${response.protonErrorSuffix()}")
            userReadFailures[account.name] = AddressReadFailure(response.code(), null)
            return null
        }
        userReadFailures.remove(account.name)
        val active = response.body()?.user?.keys?.filter { it.active == 1 }.orEmpty()
        postQuantumByAccount[account.name] = active.any { keyManager.keyVersion(it.privateKey) == 6 }
        val candidates = active.map { key ->
            me.proton.sync.crypto.UserKeyChoice.Candidate(
                id = key.id,
                active = true,
                primary = key.primary == 1,
                readable = keyManager.canParseKey(key.privateKey)
            )
        }
        // The key contact cards are written with first (2.2.10, B-120 review F8): its ring also gives the key's public half
        // for the contact card check, which the add below would otherwise open the key once more for.
        val writeKeyId = me.proton.sync.crypto.UserKeyChoice.forWrites(candidates)
        active.firstOrNull { it.id == writeKeyId }?.let { keyManager.useUserKeyForWrites(account.name, mbPassword.toCharArray(), it.privateKey) }
        var opened = 0
        for (key in active) {
            if (keyManager.addUserKeyWithMailboxPassword(account.name, mbPassword.toCharArray(), key.privateKey)) opened++
        }
        SyncLog.i(
            tag,
            "User keys of ${account.name}: ${active.size} active, $opened in the ring" +
                if (opened < active.size) ", ${active.size - opened} did not open with the stored mailbox password" else ""
        )
        return userKeysLoad(account.name, active, candidates.map { it.readable }, opened, keyManager)
    }

    /**
     * [loadAllUserKeys]' answer ([UserKeysLoad]) for [accountName]'s [active] user keys, [readable] telling which of them
     * this app can read, [opened] of them in the account ring. Not suspend, so the suspend function stays small.
     */
    private fun userKeysLoad(
        accountName: String,
        active: List<me.proton.sync.api.models.UserKey>,
        readable: List<Boolean>,
        opened: Int,
        keyManager: KeyManager,
    ): UserKeysLoad {
        val readableKeys = active.filterIndexed { i, _ -> readable[i] }
        return UserKeysLoad(
            complete = opened >= readableKeys.size,
            allInCardCheck = active.all { keyManager.hasCardCheckKey(accountName, it.privateKey) },
            readableInCardCheck = readableKeys.all { keyManager.hasCardCheckKey(accountName, it.privateKey) },
        )
    }

    /**
     * Runs a suspend [block] on [Dispatchers.IO] and waits uninterruptibly for completion.
     *
     * Android's sync framework interrupts the sync adapter thread to signal cancellation,
     * but we must finish in-progress API calls to avoid data corruption. This wrapper
     * launches the work on a separate coroutine scope and blocks the calling thread
     * with a [CountDownLatch] that ignores [InterruptedException].
     *
     * @return The exception thrown by [block], or null if it completed successfully.
     */
    fun runUninterruptible(block: suspend () -> Unit): Exception? {
        val latch = CountDownLatch(1)
        var error: Exception? = null
        CoroutineScope(Dispatchers.IO).launch {
            try {
                block()
            } catch (e: Exception) {
                error = e
            } finally {
                latch.countDown()
            }
        }
        while (true) {
            try { latch.await(); break } catch (_: InterruptedException) { /* keep waiting */ }
        }
        return error
    }

    // ---- Per-account sync locking ----

    /**
     * Shared lock map for preventing concurrent syncs of the same type+account.
     *
     * Keyed by `"$syncType:$accountName"` so that calendar and contacts locks
     * remain independent (they can sync concurrently for the same account).
     */
    private val syncLocks = ConcurrentHashMap<String, ReentrantLock>()

    // ---- Re-auth backoff ----
    //
    // After an auth/unlock failure the adapter writes `now + SYNC_PAUSE_AFTER_AUTH_FAIL_MS`
    // to a per-account pref. Subsequent scheduled syncs early-return until the timestamp
    // passes — which avoids waking the device every minute to retry a doomed call. The
    // pause is cleared on (re-)login completion (so the user's action immediately resumes
    // sync) and on manual sync requests (the user explicitly asked, respect that).

    /**
     * Returns true if this account's sync is currently paused due to a recent auth failure
     * AND the request is not user-initiated. Manual sync requests bypass the backoff.
     */
    fun isSyncPaused(context: Context, accountName: String, isManual: Boolean): Boolean {
        if (isManual) return false
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val until = prefs.getLong(SyncPreferences.syncPausedUntilKey(accountName), 0L)
        return pauseActive(until, System.currentTimeMillis())
    }

    /**
     * True while a pause that ends at [until] still holds at [now]. Never for longer than a pause lasts
     * ([SyncPreferences.SYNC_PAUSE_AFTER_AUTH_FAIL_MS]): a clock set back after the pause began made it last that much longer.
     */
    internal fun pauseActive(until: Long, now: Long): Boolean =
        until > now && until - now <= SyncPreferences.SYNC_PAUSE_AFTER_AUTH_FAIL_MS

    /**
     * True when a verification notification last posted at [last] may be posted again at [now]: once
     * [SyncPreferences.VERIFICATION_REPOST_MS] have passed, or when the clock was set back since (which would hold it back).
     */
    internal fun repostDue(last: Long, now: Long): Boolean {
        val elapsed = now - last
        return elapsed >= SyncPreferences.VERIFICATION_REPOST_MS || elapsed < 0
    }

    /**
     * Serialises a verification failure's record, pause and notification with the take-down of the notification and the
     * pause ([takeDownVerificationIfNoneLeft]): contacts and calendar end at the same moment in two threads, and a take-down
     * interleaved with the other type's failure left no notification, and no pause, while that type still failed.
     */
    private val VERIFICATION_LOCK = Any()

    /** Pause scheduled syncs for [accountName] for [SyncPreferences.SYNC_PAUSE_AFTER_AUTH_FAIL_MS]. */
    fun pauseSyncAfterAuthFailure(context: Context, accountName: String) {
        val until = System.currentTimeMillis() + SyncPreferences.SYNC_PAUSE_AFTER_AUTH_FAIL_MS
        PreferenceManager.getDefaultSharedPreferences(context)
            .edit()
            .putLong(SyncPreferences.syncPausedUntilKey(accountName), until)
            .apply()
    }

    /** The sync types whose failures for a human verification are recorded per account. */
    private val VERIFICATION_SYNC_TYPES = listOf("contacts", "calendar")

    /**
     * Records that a sync of [syncType] for [accountName] failed because Proton asks for a human verification
     * (savePostSyncResult posts the notification and the pause with it). Stored per type, not kept in memory: Android
     * ends the app's process between syncs, and the notification and the pause come down only once every type that
     * failed this way has run clean again ([clearVerificationFailure]).
     */
    fun noteVerificationFailure(context: Context, accountName: String, syncType: String) {
        PreferenceManager.getDefaultSharedPreferences(context)
            .edit()
            .putLong(SyncPreferences.verificationFailedKey(syncType, accountName), System.currentTimeMillis())
            .apply()
    }

    /**
     * After a clean sync of [syncType] for [accountName]: drops that type's record; true when it was the account's last
     * one, so the verification notification and the pause come down. While the other type still fails that way they
     * stay: taken down by one type's clean run, they came and went with every pair of syncs.
     */
    fun clearVerificationFailure(context: Context, accountName: String, syncType: String): Boolean {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val key = SyncPreferences.verificationFailedKey(syncType, accountName)
        if (!prefs.contains(key)) return false
        prefs.edit().remove(key).apply()
        return !hasVerificationFailure(context, accountName)
    }

    /**
     * True while a sync type of [accountName] that is switched on has a recorded failure for a human verification. A type
     * switched off (on the card or in Android's account settings) never runs clean again, so its record would keep the
     * notification and the pause up for good: it does not count.
     */
    fun hasVerificationFailure(context: Context, accountName: String): Boolean {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        return VERIFICATION_SYNC_TYPES.any {
            prefs.contains(SyncPreferences.verificationFailedKey(it, accountName)) && isTypeSwitchedOn(context, accountName, it)
        }
    }

    /**
     * True when [syncType] of [accountName] syncs (its switch); true too when that cannot be read, or when the account
     * it lives on is not there yet (an address book renamed with its account only at the next start).
     */
    private fun isTypeSwitchedOn(context: Context, accountName: String, syncType: String): Boolean = try {
        if (syncType == "contacts") {
            val am = AccountManager.get(context)
            // By its link: a renamed account's address book keeps its old name until the next start.
            val addressBook = Account(addressBookAccountName(am, Account(accountName, ProtonSyncApp.ACCOUNT_TYPE)), ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK)
            if (am.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK).none { it.name == addressBook.name }) {
                true
            } else {
                android.content.ContentResolver.getSyncAutomatically(addressBook, SyncConstants.AUTHORITY_CONTACTS)
            }
        } else {
            android.content.ContentResolver.getSyncAutomatically(Account(accountName, ProtonSyncApp.ACCOUNT_TYPE), SyncConstants.AUTHORITY_CALENDAR)
        }
    } catch (_: Exception) {
        true
    }

    /**
     * Whether a failure for a human verification posts the "verification required" notification now: not while a "sign in
     * again" notification of [accountName] is up (an update would add nothing), and once it has gone without the problem
     * being solved (tapped and left, swiped, a reboot) at most every [SyncPreferences.VERIFICATION_REPOST_MS], so a forced
     * run's retries never alert again and again. Decided on what is showing, not on the records: they outlive a
     * notification that has gone, and keyed on them no notification ever came back.
     */
    fun shouldPostVerificationNotice(context: Context, accountName: String): Boolean {
        if (ProtonSyncApp.isReLoginNotificationShowing(context, accountName)) return false
        val last = PreferenceManager.getDefaultSharedPreferences(context)
            .getLong(SyncPreferences.verificationPostedAtKey(accountName), 0L)
        return repostDue(last, System.currentTimeMillis())
    }

    /** Drops every such record of [accountName]: after a re-authentication (and the debug fixture's off). */
    fun clearVerificationFailures(context: Context, accountName: String) {
        PreferenceManager.getDefaultSharedPreferences(context).edit().apply {
            for (type in VERIFICATION_SYNC_TYPES) remove(SyncPreferences.verificationFailedKey(type, accountName))
        }.apply()
    }

    /**
     * The full re-sync direction a run carries in its [extras] (SyncPreferences.FORCED_RESYNC_*), else null. Since 2.2.10
     * (B-092) the flag decides no rule of a run: the re-sync's record does (FullResyncRecord), entry by entry, whoever
     * started the run. It keeps the log label, the retry rule (SyncScheduling.endsStaleManualRun) and the soft error of a
     * verification or a refused session ([savePostSyncResult]), and the adapters count those only while a record of the
     * run's type is open (FullResyncRuns), so a late retry of a re-sync whose job is done fails and retries like any run.
     */
    fun forcedResyncOf(extras: Bundle): String? = when {
        extras.getBoolean(SyncConstants.EXTRA_FORCE_REMOTE_TO_LOCAL, false) -> SyncPreferences.FORCED_RESYNC_REMOTE_TO_LOCAL
        extras.getBoolean(SyncConstants.EXTRA_FORCE_LOCAL_TO_REMOTE, false) -> SyncPreferences.FORCED_RESYNC_LOCAL_TO_REMOTE
        else -> null
    }

    /**
     * Drops the verification record of [syncType] for [accountName] (its sync ran clean), and takes the "verification
     * required" notification and the pause down when none is left ([takeDownVerificationIfNoneLeft]). True when they came
     * down.
     */
    fun dropVerificationFailure(context: Context, accountName: String, syncType: String, tag: String): Boolean {
        clearVerificationFailure(context, accountName, syncType)
        return takeDownVerificationIfNoneLeft(context, accountName, tag)
    }

    /**
     * Takes the "verification required" notification and the pause down when no switched-on sync type of [accountName] is
     * left failing that way, and the "sign in again" notification last posted is the verification one
     * ([SyncPreferences.reLoginReasonKey]: a session-expired or keys-locked one shares its id, and stays). Runs after a
     * clean sync, and when a type is switched off, whose record then no longer counts: a notification whose only failing
     * type was switched off stayed up otherwise. True when they came down.
     */
    fun takeDownVerificationIfNoneLeft(context: Context, accountName: String, tag: String): Boolean {
        synchronized(VERIFICATION_LOCK) {
            if (hasVerificationFailure(context, accountName)) return false
            val reason = PreferenceManager.getDefaultSharedPreferences(context)
                .getString(SyncPreferences.reLoginReasonKey(accountName), null)
            if (reason != ProtonSyncApp.AuthFailReason.VERIFICATION_REQUIRED.name) return false
            SyncLog.i(tag, "No sync of $accountName waits for a human verification any more; syncs resume")
            clearSyncPause(context, accountName)
            ProtonSyncApp.cancelReLoginNotification(context, accountName)
            return true
        }
    }

    /** Clear any active sync-pause for [accountName] — call on (re-)login completion. */
    fun clearSyncPause(context: Context, accountName: String) {
        PreferenceManager.getDefaultSharedPreferences(context)
            .edit()
            .remove(SyncPreferences.syncPausedUntilKey(accountName))
            .apply()
    }

    // ---- Sync preflight ----
    //
    // The shared chunk at the top of every doPerformSync: subscription gate, re-auth
    // backoff, session validation, key re-unlock. Identical between CalendarSyncAdapter
    // and ContactsSyncAdapter except for log labels and which Account ("session
    // account" — Calendar uses the sync-adapter Account directly; Contacts resolves
    // its parent via parent_account_name user data first).
    //
    // Returns:
    //  - [PreflightResult.Abort] — caller should `return` immediately. syncResult.stats
    //    has been bumped where appropriate; pause-pref / re-login notification have been
    //    fired where appropriate.
    //  - [PreflightResult.Proceed] with the validated session; caller continues with
    //    its sync body and post-sync persistence.

    /** Outcome of [runSyncPreflight]. */
    sealed class PreflightResult {
        /** Caller should return without doing any sync work. */
        object Abort : PreflightResult()
        /**
         * Preflight passed; proceed with sync using this session: the one the keys were unlocked with when the preflight
         * unlocked them (2.2.10, B-120 review F2), else the one it read. Its uid is the session the run is judged by
         * (savePostSyncResult's sessionStillCurrent).
         */
        data class Proceed(val session: AccountSession) : PreflightResult()
    }

    /**
     * Runs the shared preflight checks both sync adapters perform before their main
     * sync body. See top-of-file comment for the steps.
     *
     * @param parentAccount The "session account" — i.e. the main Proton account that
     *   owns the API tokens & key material. For Calendar this equals the sync-adapter
     *   Account; for Contacts it's the parent looked up from address-book user data.
     * @param syncTypeLabel Capitalized display label used in log messages (e.g.
     *   "Contacts" or "Calendar"). The pause-pref and re-login notification use
     *   parentAccount.name regardless.
     */
    fun runSyncPreflight(
        context: Context,
        parentAccount: Account,
        sessionManager: AccountSessionManager,
        keyManager: KeyManager,
        apiClient: ProtonApiClient,
        isManual: Boolean,
        syncResult: SyncResult,
        syncTypeLabel: String,
        tag: String
    ): PreflightResult {
        // Subscription gate — block sync if no active subscription (device-wide)
        if (!SubscriptionGate.isSyncAllowedCached(context)) {
            SyncLog.i(tag, "$syncTypeLabel sync skipped for ${parentAccount.name}: subscription inactive")
            return PreflightResult.Abort
        }

        // Re-auth backoff: scheduled syncs are skipped while a recent auth/unlock
        // failure is still in cooldown. Manual sync requests bypass.
        if (isSyncPaused(context, parentAccount.name, isManual)) {
            SyncLog.i(tag, "$syncTypeLabel sync skipped for ${parentAccount.name}: paused after recent auth failure")
            return PreflightResult.Abort
        }

        // Verify we have a valid, fully-authenticated session on the parent account. None once the account is off the
        // phone (2.2.10, B-120 review), at each read below: getSession with the Account read a removed account back in as
        // an empty session, and the checks below then asked the account the user had just removed to sign in again.
        var session = sessionManager.signedInSession(parentAccount.name) ?: return accountGone(tag, syncTypeLabel, parentAccount.name)
        if (session.accessToken.isEmpty()) {
            // A backup-restored session arrives with only a refresh token (no access
            // token). The reactive 401 path can't help here — the preflight would abort
            // before any request is made — so proactively exchange the refresh token for
            // an access token. Self-heals the very first sync after a backup import.
            //
            // Serialized: Calendar and Contacts sync fire concurrently on that
            // first post-restore sync. Proton's refresh endpoint ROTATES the refresh token,
            // so two unsynchronised calls would race — the second would fail on the
            // now-invalidated token and spuriously report "re-login required". The lock +
            // re-read make the loser observe the winner's freshly-minted token instead of
            // calling refresh at all. Since 2.2.10 (B-023) it is TokenRefreshAuthenticator's
            // lock, which every refresh of an account's own session takes: a call made
            // meanwhile outside the sync (the settings screen's) refreshed the same token
            // there, and the refresh that came second was refused, which now ends the session.
            //
            // Only Proton refusing the refresh token ends the session (2.2.10). Up to 2.2.9 a
            // refresh that got no answer (no network at the first sync after a restore, a
            // server error) asked the user to sign in again and paused the account for 30
            // minutes; it is a failed run now, an IO error recorded with the refresh's reason
            // (recordPreflightFailure), which Android retries only while its automatic sync is
            // on and the account is not on Manual only.
            var refreshFailure: TokenRefresher.Outcome.Failed? = null
            if (session.refreshToken.isNotEmpty()) {
                synchronized(me.proton.sync.api.TokenRefreshAuthenticator.REFRESH_LOCK) {
                    // Another adapter may have just refreshed.
                    session = sessionManager.signedInSession(parentAccount.name) ?: return accountGone(tag, syncTypeLabel, parentAccount.name)
                    if (session.accessToken.isEmpty() && session.refreshToken.isNotEmpty()) {
                        val outcome = TokenRefresher.refresh(session.uid, session.refreshToken)
                        if (outcome is TokenRefresher.Outcome.Failed) refreshFailure = outcome
                        val refreshed = (outcome as? TokenRefresher.Outcome.Refreshed)?.tokens
                        if (refreshed != null) {
                            if (!sessionManager.updateTokens(parentAccount.name, session.uid, refreshed.accessToken, refreshed.refreshToken)) {
                                // A re-authentication replaced this session while it was refreshed: only these new tokens
                                // can end it now (its end with the old ones finds them retired), recorded if that fails.
                                if (!me.proton.sync.api.SessionRevoker.endNowBlocking(session.uid, refreshed.accessToken)) {
                                    me.proton.sync.account.PendingSessionEnds.remember(
                                        context,
                                        session.copy(accessToken = refreshed.accessToken, refreshToken = refreshed.refreshToken),
                                    )
                                }
                            }
                            session = sessionManager.signedInSession(parentAccount.name) ?: return accountGone(tag, syncTypeLabel, parentAccount.name)
                            SyncLog.i(tag, "$syncTypeLabel: minted access token from stored refresh token for ${parentAccount.name}")
                        }
                    }
                }
            }
            if (session.accessToken.isEmpty()) {
                if (!sessionManager.isAccountsSession(parentAccount.name, session.uid)) {
                    // A re-authentication stored a new session while this one was refreshed: the next sync uses it.
                    SyncLog.i(tag, "$syncTypeLabel sync skipped for ${parentAccount.name}: a new sign-in replaced the session meanwhile")
                    syncResult.stats.numIoExceptions++
                    return PreflightResult.Abort
                }
                val unanswered = refreshFailure
                if (unanswered != null) {
                    // Not refused, only not answered: the session may still be valid. A failed run, never "sign in again".
                    SyncLog.w(tag, "$syncTypeLabel sync stopped for ${parentAccount.name}: its access token could not be refreshed (${unanswered.detail}); not asking to sign in again")
                    // For the app's version, a hard error, as savePostSyncResult ends such a run.
                    if (unanswered.reason.contains(ProtonRefusal.APP_VERSION_REASON)) syncResult.stats.numAuthExceptions++
                    else syncResult.stats.numIoExceptions++
                    recordPreflightFailure(context, parentAccount.name, syncTypeLabel, unanswered.reason, tag)
                    return PreflightResult.Abort
                }
                SyncLog.i(tag, "$syncTypeLabel sync skipped for ${parentAccount.name}: no access token (re-auth required)")
                pauseSyncAfterAuthFailure(context, parentAccount.name)
                ProtonSyncApp.notifyReLoginRequired(context, parentAccount.name, ProtonSyncApp.AuthFailReason.SESSION_EXPIRED)
                syncResult.stats.numAuthExceptions++
                return PreflightResult.Abort
            }
        }
        if (session.mailboxPassword == null) {
            SyncLog.i(tag, "$syncTypeLabel sync skipped for ${parentAccount.name}: keys not unlocked (awaiting 2FA / mailbox password)")
            syncResult.stats.numAuthExceptions++
            return PreflightResult.Abort
        }

        // Re-unlock keys if needed (process may have restarted). Throws
        // KeysNotUnlockedException if cached credentials no longer work, surfaced
        // here as a re-auth-required case. The unlock reads the session again under its lock, and a sign-in or a restore
        // may have stored a new one while this sync waited there: what follows is judged by the session the keys were
        // unlocked with (2.2.10, B-120 review F2), this sync's own only when the cached keys were fresh.
        var unlockedWith: AccountSession? = null
        try {
            unlockedWith = ensureKeysUnlocked(parentAccount, sessionManager::signedInSession, keyManager, apiClient, tag)
            // The same case for the address keys (2.2.0, owner 2026-11-23): the addresses were read, Proton marks keys of
            // them active, and the stored mailbox password opens none (a password changed elsewhere). Every sync skipped
            // the calendars and said "unexpected error"; the user is led to sign in again instead. Never for a read that
            // failed, which keeps the skip with its status or network cause, nor while any address key is loaded.
            addressKeysLockedOut(parentAccount.name, keyManager.hasAddressKeys(parentAccount.name))?.let {
                throw KeysNotUnlockedException(parentAccount.name, it, sessionUid = unlockedWith?.uid)
            }
        } catch (e: KeysNotUnlockedException) {
            if (e.signedOut) {
                // Removed from the phone while this sync waited for its keys or unlocked them (2.2.10, B-120 review): its
                // keys went with it, and nobody is left to pause or to ask to sign in again. Or its session was replaced
                // while they were unlocked (a restore over the account, a re-authentication; review finding ACC-1): what the
                // unlock made from the former session went, and the restore or the sign-in asks for the new one's syncs.
                SyncLog.i(tag, "$syncTypeLabel sync stopped for ${parentAccount.name}: ${SignedInUnlock.why(e)}")
                return PreflightResult.Abort
            }
            SyncLog.w(tag, "$syncTypeLabel sync aborted for ${parentAccount.name}: ${e.message}")
            // Of the session this sync unlocked with only: a re-authentication may have stored a new one meanwhile,
            // whose keys are fine, and which must not be paused or asked to sign in again (2.2.5). That is the session the
            // failure names, read under the unlock lock (2.2.10, B-120 review F2): up to then the one this sync read
            // before it waited there, so a restore's stale mailbox password that failed was kept and nobody was asked.
            if (sessionManager.clearKeyMaterial(parentAccount.name, e.sessionUid ?: session.uid)) {
                pauseSyncAfterAuthFailure(context, parentAccount.name)
                ProtonSyncApp.notifyReLoginRequired(context, parentAccount.name, ProtonSyncApp.AuthFailReason.KEYS_LOCKED)
            } else {
                SyncLog.i(tag, "$syncTypeLabel: a new sign-in replaced the session meanwhile; its keys are left as they are")
            }
            syncResult.stats.numAuthExceptions++
            return PreflightResult.Abort
        }

        return PreflightResult.Proceed(unlockedWith ?: session)
    }

    /**
     * [runSyncPreflight]'s quiet stop for an account no longer on the phone (2.2.10, B-120 review): nothing to record, pause
     * or ask, and its session is not read back in.
     */
    private fun accountGone(tag: String, syncTypeLabel: String, accountName: String): PreflightResult {
        SyncLog.i(tag, "$syncTypeLabel sync skipped for $accountName: the account is no longer on the phone")
        return PreflightResult.Abort
    }

    /**
     * Records a run [runSyncPreflight] stopped because its session's refresh got no answer about the session (no network,
     * too many requests, a server error; 2.2.10, B-023) as the failed run it is, as [savePostSyncResult] records one: its
     * time and [reason] (TokenRefresher.Outcome.Failed's, which names the network cause or the status) for the account
     * card, and the failure notification, whose text says whether Android retries it. The preflight's stop skipped all of
     * that, and a sync the user started while Android's automatic sync was off or the account on Manual only
     * (SYNC_EXTRAS_DO_NOT_RETRY: Android retries none of them) failed without a word. The adapters' labels, "Contacts" and
     * "Calendar", in lower case are the sync types the failure keys and the notification take.
     */
    private fun recordPreflightFailure(context: Context, parentAccountName: String, syncTypeLabel: String, reason: String, tag: String) {
        val syncType = syncTypeLabel.lowercase()
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putLong(SyncPreferences.lastSyncFailedKey(parentAccountName, syncType), System.currentTimeMillis())
            .putString(SyncPreferences.lastSyncErrorMsgKey(syncType, parentAccountName), reason)
            .apply()
        SyncNotificationHelper.notifyFailure(context, parentAccountName, syncType, reason)
        SyncLog.w(tag, "$syncTypeLabel sync FAILED for $parentAccountName: $reason")
    }

    /**
     * Handles error classification and post-sync persistence — both adapters do the
     * same dance after [runUninterruptible] returns:
     *   1. If err != null: log; if [isAuthFailure], bump numAuthExceptions, pause
     *      future scheduled syncs, and fire re-login notification (KEYS_LOCKED if
     *      [KeysNotUnlockedException], else SESSION_EXPIRED). Else bump numIoExceptions.
     *      A failed run, thrown or not, that met a session whose refresh token Proton
     *      refused is an expired session too (2.2.10, B-023: [endAsRefusedSession]); one
     *      whose 401 met a refresh that got no answer about the session is an IO error with
     *      that refresh's reason (SessionRefusals.unansweredSince).
     *   2. Compute syncFailed = err != null OR syncResult.hasError() (the latter
     *      catches per-row failures swallowed into stats counters).
     *   3. Drain swallowed-failure capture for this (syncType, account).
     *   4. On failure: write lastSyncFailed timestamp + error message pref, fire
     *      failure notification.
     *   5. On success: write lastSync timestamp, clear failure notification, end the full re-sync record the run
     *      started under (B-092, [resyncRecordId]); a Local to Remote one only once no row it prepared that the run's
     *      upload took still waits to go up ([resyncPreparedLeft], review findings R2-RECORD-END and RV-1 of the round-2
     *      merge).
     *   6. Log sync completion.
     *
     * The "Sync incomplete" fallback is intentional — it avoids the substrings
     * "auth", "401", "host" that would mis-classify in
     * [SyncNotificationHelper.friendlyMessage].
     *
     * Internal since 2.2.10: it takes the full re-sync's record (FullResyncRecord, internal) for [resyncPreparedLeft].
     */
    internal fun savePostSyncResult(
        context: Context,
        parentAccountName: String,
        syncType: String,           // "contacts" / "calendar" — used in pref keys
        syncTypeLabel: String,      // "Contacts" / "Calendar" — used in log messages
        err: Exception?,
        syncResult: SyncResult,
        tag: String,
        syncStartedMs: Long,        // when onPerformSync began: only a 9001 seen since then makes this a verification failure
        forcedResync: String? = null, // the full re-sync's direction when this run was a forced one with its record open (forcedResyncOf)
        // False when the account stores another session than the one this run worked with (a re-authentication finished
        // meanwhile; syncs go on with the account's own session during a sign-in since 2.2.5): that old session's failure
        // neither pauses the account nor asks it to sign in again, and is left to Android's retry, which uses the new one.
        sessionStillCurrent: Boolean = true,
        // The full re-sync record of [syncType] this run started under (FullResyncRuns.idAtStart, B-092): a clean run ends it.
        resyncRecordId: String? = null,
        // How many rows that record prepared that the run's upload took still wait to go up as its own, read only when a clean
        // run would end a Local to Remote record (the calendar's: FullResyncCalendar.preparedLeft; null when unreadable): while
        // one is left, it stays.
        resyncPreparedLeft: (FullResyncRecord.Record) -> Int? = { 0 },
        // What only the user can put right, of a run that went well otherwise (KeyAttention, 2.2.12): shown as a failure's reason is.
        attention: String? = null,
    ) {
        // Step 1: classify err (no-op if err is null)
        // Proton asked for a human verification on this account's requests (Code 9001, marked by AuthInterceptor).
        // It asks again on every call until it is answered, which only the sign-in screen can do: pause, and lead the
        // user there with a notification that says so, instead of a generic failure on every sync.
        // A run fails either way: by throwing (err), or by recording its failures and returning (syncResult.hasError(),
        // as the contacts and calendar fetches do when a call is refused). A device test of 2.2.4 showed a 9001 run of
        // the second kind, which a check on err alone missed. Only a 9001 this run saw counts: an earlier one does not
        // make an unrelated failure (no network, say) a verification failure.
        val verificationRequired = sessionStillCurrent && (err != null || syncResult.hasError()) &&
            HumanVerification.isRequired(parentAccountName, sinceMs = syncStartedMs)
        // A failed run that met a session Proton no longer accepts (B-023, 2.2.10): it refused the session's refresh token
        // during this run (SessionRefusals, marked by TokenRefreshAuthenticator). Up to 2.2.9 only a thrown 401 led here,
        // and a run that recorded its refused call (the calendar list) ended as an ordinary failure, with no "sign in
        // again" until a later run threw one. Only for the session the account still stores, as below.
        val sessionRefused = !verificationRequired && sessionStillCurrent && (err != null || syncResult.hasError()) &&
            SessionRefusals.refusedSince(parentAccountName, sinceMs = syncStartedMs)
        // The other outcome (2.2.10, B-023): a refresh during this run that got no answer about the session (no network for
        // it, too many requests, a server error) left its call's 401 standing, which read as an expired session: a thrown
        // one asked to sign in again and paused the account, a recorded one said "session expired". Its reason here, which
        // a 401 of this run stands for (SessionRefusals.unansweredReasonFor): an IO error with that reason instead.
        val refreshUnanswered = if (verificationRequired || sessionRefused || !sessionStillCurrent) null
        else SessionRefusals.unansweredSince(parentAccountName, sinceMs = syncStartedMs)
        // Always drain the swallowed-failure slot so a stale entry from a previous
        // run can't bleed into a later success.
        val swallowed = consumeSwallowedFailure(syncType, parentAccountName)
        // The reason shown: the thrown error's, else the first one the run recorded. A thrown error's text carries its
        // network cause as a recorded one does (NetworkCause.describe): its message alone ("Connection reset", "Failed to
        // connect to ...") was read as an unexpected error.
        val reason = NetworkCause.describe(err?.message, err) ?: swallowed
        val failure = SessionRefusals.unansweredReasonFor(reason, refreshUnanswered) ?: reason
        // Proton refused the run's list, or the refresh for it, for the app's version (Code 5003, 2.3.2; ProtonRefusal.reason).
        val versionRefused = !verificationRequired && !sessionRefused && sessionStillCurrent && (err != null || syncResult.hasError()) &&
            failure?.contains(ProtonRefusal.APP_VERSION_REASON) == true
        if (verificationRequired) {
            if (err != null) SyncLog.e(tag, "$syncTypeLabel sync failed for $parentAccountName", err)
            SyncLog.w(tag, "$syncTypeLabel: Proton asks for human verification for $parentAccountName; syncs pause until it signs in again")
            // A hard error only, as the thrown-error auth path is. An IO count left from the refused calls makes it a
            // soft error too, which Android retries with backoff, its user-sync extras kept, so each retry ran past the
            // pause, got 9001 again and re-posted the notification, until the user signed in.
            // A full re-sync's forced run keeps the soft error while its record is open: Android retries it once Proton stops
            // asking, and that retry, like any later sync, finishes the re-sync under the record (B-092).
            if (forcedResync == null) syncResult.stats.numIoExceptions = 0
            syncResult.stats.numAuthExceptions++
            // Under the lock a take-down holds too (VERIFICATION_LOCK), and the record first: a clean run of the other type,
            // ending at the same moment, never takes the notification and the pause down between them.
            synchronized(VERIFICATION_LOCK) {
                noteVerificationFailure(context, parentAccountName, syncType)
                pauseSyncAfterAuthFailure(context, parentAccountName)
                // This type's earlier failure notification (no internet, say) is out of date: this one says what to do.
                SyncNotificationHelper.clearFailure(context, parentAccountName, syncType)
                if (shouldPostVerificationNotice(context, parentAccountName)) {
                    ProtonSyncApp.notifyReLoginRequired(context, parentAccountName, ProtonSyncApp.AuthFailReason.VERIFICATION_REQUIRED)
                }
            }
        } else if (sessionRefused) {
            endAsRefusedSession(context, parentAccountName, syncTypeLabel, err, syncResult, tag, forcedResync)
        } else if (versionRefused) {
            if (err != null) SyncLog.e(tag, "$syncTypeLabel sync failed for $parentAccountName", err)
            // A hard error only, as above: Android's retries would fail the same way and post the notice again each time.
            if (forcedResync == null) syncResult.stats.numIoExceptions = 0
            syncResult.stats.numAuthExceptions++
        } else if (err != null) {
            SyncLog.e(tag, "$syncTypeLabel sync failed for $parentAccountName", err)
            if (isAuthFailure(err) && !sessionStillCurrent) {
                SyncLog.i(tag, "$syncTypeLabel: that was the session a new sign-in replaced meanwhile; not asking to sign in again")
                syncResult.stats.numIoExceptions++
            } else if (err !is KeysNotUnlockedException && SessionRefusals.unansweredReasonFor(err.message, refreshUnanswered) != null) {
                SyncLog.i(tag, "$syncTypeLabel: its 401 came with a session refresh that got no answer ($refreshUnanswered); not asking to sign in again")
                syncResult.stats.numIoExceptions++
            } else if (isAuthFailure(err)) {
                SyncLog.w(tag, "Auth failure detected for $parentAccountName, notifying user")
                syncResult.stats.numAuthExceptions++
                pauseSyncAfterAuthFailure(context, parentAccountName)
                val reason = if (err is KeysNotUnlockedException)
                    ProtonSyncApp.AuthFailReason.KEYS_LOCKED
                else
                    ProtonSyncApp.AuthFailReason.SESSION_EXPIRED
                ProtonSyncApp.notifyReLoginRequired(context, parentAccountName, reason)
            } else {
                syncResult.stats.numIoExceptions++
            }
        }

        // Step 2-5: persist timestamps & notifications
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val now = System.currentTimeMillis()
        // A run that worked with a session a re-authentication replaced meanwhile: its failure is the old session's, and
        // recording it would show "session expired, sign in again" right after the sign-in. Android's retry, or the sync
        // the re-authentication asked for, reports how the account really fares.
        val runFailed = err != null || syncResult.hasError()
        val replacedRun = runFailed && !sessionStillCurrent
        val syncFailed = runFailed && sessionStillCurrent
        if (replacedRun) {
            // Neither a failure nor a sync time: the account's own session has not been tried yet.
            SyncLog.i(tag, "$syncTypeLabel: a new sign-in replaced the session during this run; its failure is not recorded")
        } else if (syncFailed) {
            // A verification failure's own reason, which the account card's failure dialog explains (friendlyMessageRes):
            // the refused call's text alone ("HTTP 422 ...") read as a generic rejected request there.
            // A refused session's own reason too (B-023), which reads "session expired" there, whatever call failed first.
            // A 401 a refresh without an answer left standing gives way to that refresh's reason (no connection, a server
            // error, too many requests), which says what happened, where the 401 read "session expired".
            val errMsg = when {
                verificationRequired -> HumanVerification.SYNC_FAILURE_REASON
                sessionRefused -> SessionRefusals.SYNC_FAILURE_REASON
                else -> failure ?: "Sync incomplete"
            }
            prefs.edit()
                .putLong(SyncPreferences.lastSyncFailedKey(parentAccountName, syncType), now)
                .putString(SyncPreferences.lastSyncErrorMsgKey(syncType, parentAccountName), errMsg)
                .apply()
            // A verification failure already has its own notification, which says what to do; a second one per sync type
            // would only repeat a failure the user cannot act on there.
            if (!verificationRequired) SyncNotificationHelper.notifyFailure(context, parentAccountName, syncType, errMsg)
        } else {
            if (attention == null) {
                prefs.edit().putLong(SyncPreferences.lastSyncKey(parentAccountName, syncType), now).apply()
                SyncNotificationHelper.clearFailure(context, parentAccountName, syncType)
            } else {
                prefs.edit()
                    .putLong(SyncPreferences.lastSyncFailedKey(parentAccountName, syncType), now)
                    .putString(SyncPreferences.lastSyncErrorMsgKey(syncType, parentAccountName), attention)
                    .apply()
                SyncNotificationHelper.notifyFailure(context, parentAccountName, syncType, attention)
            }
            // The full re-sync this clean run finished (B-092, 2.2.10): its record ends, by id, so a run under an older
            // record never ends a newer one, and only when its preparation had finished before this run started; a Local to
            // Remote one only once none of the rows it prepared that this run's upload took still waits to go up (an upload
            // Proton keeps refusing), which would otherwise go up later as an ordinary edit, with its emails. A row held back
            // for the user's answer keeps nothing (review finding RV-1).
            FullResyncRuns.endAfterCleanRun(context, parentAccountName, syncType, resyncRecordId, syncStartedMs, tag, resyncPreparedLeft)
            // Proton stopped asking for this type: its record goes. The notification and the pause come down once no type
            // of the account is left failing for a verification, in this process or a later one; while the other type
            // still fails, they stay. The mark (HumanVerification) is left to age out: the other type's run, going on
            // alongside, may have got a 9001, and its failure must still find it.
            // Not while the account was asked during this run (the other type, alongside): this type's record stays, and a
            // later clean run takes everything down.
            if (!HumanVerification.isRequired(parentAccountName, sinceMs = syncStartedMs)) {
                dropVerificationFailure(context, parentAccountName, syncType, tag)
            }
            // An expired-session notice this clean run with the account's own session disproves (a refresh refused once,
            // say): it goes, with the sync pause it set and the account card's sign-in warning (B-104). Only one posted
            // before this run began (the other sync type may post one meanwhile), never a locked-keys one (only a sign-in
            // brings back the mailbox password it took), and not while a verification failure is recorded. Under the
            // lock the verification take-down holds too.
            synchronized(VERIFICATION_LOCK) {
                val staleReason = prefs.getString(SyncPreferences.reLoginReasonKey(parentAccountName), null)
                val postedAt = prefs.getLong(SyncPreferences.reLoginPostedAtKey(parentAccountName), Long.MAX_VALUE)
                if (staleReason == ProtonSyncApp.AuthFailReason.SESSION_EXPIRED.name && postedAt < syncStartedMs &&
                    !hasVerificationFailure(context, parentAccountName)
                ) {
                    SyncLog.i(tag, "$syncTypeLabel synced cleanly for $parentAccountName: its session-expired notice is out of date")
                    ProtonSyncApp.cancelReLoginNotification(context, parentAccountName)
                    clearSyncPause(context, parentAccountName)
                }
            }
        }

        // Says which it was. This line read "sync completed" whatever happened, so a run that
        // fetched nothing at all - every request 503 during Proton's outage - signed off in the log
        // exactly like a healthy one, two lines under the error that aborted it. Anyone reading
        // their own debug report saw a completed sync and no reason to look further.
        if (runFailed) {
            SyncLog.w(tag, "$syncTypeLabel sync FAILED for $parentAccountName: ${reason ?: "no reason recorded"}")
        } else {
            SyncLog.i(tag, "$syncTypeLabel sync completed for $parentAccountName" + if (attention == null) "" else ", which needs attention: $attention")
        }
    }

    /**
     * [savePostSyncResult]'s ending for a failed run that met a session Proton no longer accepts (B-023, 2.2.10;
     * SessionRefusals): as an expired session, in this run. The "sign in again" notification, and the pause of the
     * account's scheduled syncs, as a thrown 401 leads to. A hard error only, as for a human verification: an IO count left
     * from the refused calls makes Android retry the run with backoff, its user-sync extras kept, past the pause, and each
     * retry would fail the same way until the user signs in. A full re-sync's forced run keeps its soft error while its
     * record is open: Android's retry of it, like the re-authentication's own sync, finishes the re-sync under that record
     * once the account has signed in again (B-092).
     */
    private fun endAsRefusedSession(
        context: Context,
        parentAccountName: String,
        syncTypeLabel: String,
        err: Exception?,
        syncResult: SyncResult,
        tag: String,
        forcedResync: String?,
    ) {
        if (err != null) SyncLog.e(tag, "$syncTypeLabel sync failed for $parentAccountName", err)
        SyncLog.w(tag, "$syncTypeLabel: Proton refused the session of $parentAccountName; syncs pause until it signs in again")
        if (forcedResync == null) syncResult.stats.numIoExceptions = 0
        syncResult.stats.numAuthExceptions++
        pauseSyncAfterAuthFailure(context, parentAccountName)
        ProtonSyncApp.notifyReLoginRequired(context, parentAccountName, ProtonSyncApp.AuthFailReason.SESSION_EXPIRED)
    }

    // ---- Swallowed-failure capture ----
    //
    // Inner sync loops sometimes catch an exception, bump a `SyncResult.stats` counter
    // (numIoExceptions++ / numAuthExceptions++), and continue — so the rest of the
    // sync still completes. The doPerformSync exit handler then needs to surface the
    // *real* error text in the failure notification & dialog. Without capturing the
    // first swallowed message we'd synthesize a string like "Sync incomplete (io=1)"
    // which (a) is unhelpful to users and (b) trips
    // [SyncNotificationHelper.friendlyMessage] keyword matching (e.g. "auth" maps to
    // "session expired"). Each adapter records the first message it swallows; the
    // exit handler drains it once via [consumeSwallowedFailure].
    //
    // Keyed by `"$syncType:$accountName"` so contacts and calendar failures stay
    // separate even when both ran for the same account in one sync cycle.

    private val swallowedFailures = ConcurrentHashMap<String, String>()

    /** What a run noted that is no failure of its own ([recordSwallowedNote]), keyed like [swallowedFailures]. */
    private val swallowedNotes = ConcurrentHashMap<String, String>()

    /**
     * The single writer of a ContentResolver periodic sync, and the only one that knows the rule.
     *
     * The rule is: a periodic sync exists only while the subscription lets sync run, the type is
     * switched ON and the account's schedule is a real interval, and its period IS that interval.
     * It had been open-coded at eight call sites, six of which passed a hardcoded one hour and read
     * no preference at all. That is how "Manual only" kept coming back: fixing the picker left the
     * sync switches, provisioning, the rename paths and the restore each free to arm an hourly job
     * against a schedule that said none. The worst of them sat one row above the schedule setting:
     * toggle Contacts off and on and the hour was back, which is precisely the tap somebody
     * troubleshooting an unwanted sync would make. Even after that, provisioning, the setup
     * chooser, both rename paths and two dead settings helpers each still armed a hardcoded hour
     * until 2.0.2.
     *
     * The subscription is part of the rule because arming while it is inactive woke the phone for
     * syncs the gate only declined, and undid the removal the subscription observer had just made.
     *
     * @param parentAccountName the PARENT account the schedule belongs to. The contacts sync lives
     *   on the address-book child, whose preferences are keyed by the parent.
     * @param syncAllowed whether the subscription lets sync run. Read from the stored state by
     *   default; the subscription observer passes true, because it acts on the state it was just
     *   told and must not depend on when the store catches up.
     */
    fun applyPeriodicSync(
        context: Context,
        account: Account,
        authority: String,
        parentAccountName: String,
        syncAllowed: Boolean = SubscriptionGate.isSyncAllowedCached(context),
    ) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val seconds = SyncPreferences.getLongFromStringPref(
            prefs,
            SyncPreferences.eventLoopIntervalKey(parentAccountName),
            SyncConstants.DEFAULT_INITIAL_PERIODIC_SYNC_SECONDS,
        )
        val enabled = android.content.ContentResolver.getSyncAutomatically(account, authority)
        if (periodicSyncWanted(enabled, seconds, syncAllowed)) {
            android.content.ContentResolver.addPeriodicSync(
                account, authority, android.os.Bundle.EMPTY, seconds
            )
        } else {
            // Switched off, a manual schedule, or an inactive subscription. All mean no periodic
            // wakeup, and removePeriodicSync is a no-op when there is nothing to remove.
            android.content.ContentResolver.removePeriodicSync(account, authority, android.os.Bundle.EMPTY)
        }
    }

    /**
     * [applyPeriodicSync]'s rule on its own, so the unit tests exercise the shipped one. Manual only, -1 or any period of
     * 0 or below, arms none (SyncPreferences.isManualOnlyInterval, which the rest of the app reads it by too).
     */
    internal fun periodicSyncWanted(enabled: Boolean, seconds: Long, syncAllowed: Boolean): Boolean =
        syncAllowed && enabled && !SyncPreferences.isManualOnlyInterval(seconds)

    /**
     * Record the first swallowed (counted-but-not-thrown) failure for this sync run: [message], with the network cause of
     * [cause] after it when it has one (NetworkCause.describe), which is what the failure notification then names. Pass
     * the exception whenever the failure came from one: a message of the sync's own words ("could not be opened") says
     * nothing about the network on its own.
     */
    fun recordSwallowedFailure(syncType: String, accountName: String, message: String?, cause: Throwable? = null) {
        val text = NetworkCause.describe(message, cause)
        if (text.isNullOrBlank()) return
        swallowedFailures.putIfAbsent("$syncType:$accountName", text)
    }

    /**
     * Record a note about this sync run that is no failure of its own: [message], with the network cause of [cause] as
     * [recordSwallowedFailure] writes it. It is named only when the run failed and recorded no failure: a failure recorded
     * before or after it wins, so a note never stands in for why a run failed. For an external calendar synced without
     * the keys Proton did not give (CalendarSyncAdapter.prepareCalendarJob), which fails nothing: recorded as a failure,
     * it came first in the run and took the place of every failure recorded after it, a listing's HTTP status or a
     * network cause, so the user read an unexpected error.
     */
    fun recordSwallowedNote(syncType: String, accountName: String, message: String?, cause: Throwable? = null) {
        val text = NetworkCause.describe(message, cause)
        if (text.isNullOrBlank()) return
        swallowedNotes.putIfAbsent("$syncType:$accountName", text)
    }

    /**
     * Drain and return the first swallowed failure, else the first note ([recordSwallowedNote]), or null if neither was
     * recorded. Both are drained either way, so neither can bleed into a later run.
     */
    fun consumeSwallowedFailure(syncType: String, accountName: String): String? {
        val key = "$syncType:$accountName"
        val note = swallowedNotes.remove(key)
        return swallowedFailures.remove(key) ?: note
    }

    /**
     * Acquires a per-account sync lock, runs [block], then releases.
     *
     * If the lock is already held (concurrent sync for the same type+account),
     * logs a skip message and returns immediately without running [block].
     *
     * @param syncType "calendar" or "contacts", combined with [accountName] for the lock key
     * @param accountName The account name to lock on
     * @param tag Log tag for the "already in progress" message
     * @param block The sync work to execute under the lock
     */
    fun withSyncLock(syncType: String, accountName: String, tag: String, block: () -> Unit) {
        val lockKey = "$syncType:$accountName"
        val lock = syncLocks.getOrPut(lockKey) { ReentrantLock() }
        if (!lock.tryLock()) {
            SyncLog.i(tag, "${syncType.replaceFirstChar { it.uppercase() }} sync already in progress for $accountName, skipping")
            return
        }
        try {
            block()
        } finally {
            lock.unlock()
        }
    }
}
