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
     * Clear the DIRTY=1 flag on a contacts RawContacts row after a successful upload.
     *
     * Best-effort: any provider exception is logged and swallowed. Failure here is rare
     * (the upload itself just succeeded against the same provider) and not worth
     * propagating up the call stack — the next sync will retry the upload, which is
     * idempotent at the Proton API level (matched on UID).
     */
    fun clearContactDirtyFlag(
        provider: ContentProviderClient,
        account: Account,
        rawContactId: Long,
        tag: String,
        /** Leave a row the user deleted in the meantime alone, so its deletion is still uploaded. */
        onlyIfNotDeleted: Boolean = false
    ) {
        val values = ContentValues().apply { put(ContactsContract.RawContacts.DIRTY, 0) }
        try {
            provider.update(
                asCallerSyncAdapter(
                    ContentUris.withAppendedId(ContactsContract.RawContacts.CONTENT_URI, rawContactId),
                    account
                ),
                values,
                if (onlyIfNotDeleted) "${ContactsContract.RawContacts.DELETED} = 0" else null,
                null
            )
        } catch (e: Exception) {
            SyncLog.w(tag, "Could not clear dirty flag for raw contact $rawContactId", e)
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
     * @param am unused now — kept in the signature so the caller pattern doesn't change.
     */
    @Suppress("UNUSED_PARAMETER")
    fun addressBookAccountName(am: AccountManager, parentAccount: Account): String {
        return parentAccount.name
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
     */
    class KeysNotUnlockedException(val accountName: String, message: String) : Exception(message)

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
     * Per-account lock serialising the proactive refresh-token → access-token exchange in
     * [runSyncPreflight]. Contacts and Calendar sync fire concurrently for the same account
     * on the first sync after a backup import; without this both would hit Proton's
     * token-rotating refresh endpoint at once and the loser would fail on the invalidated
     * token. Held only across the re-read + refresh; the winner's tokens are then visible to
     * the loser via the in-memory session.
     */
    private val refreshLocks = ConcurrentHashMap<String, ReentrantLock>()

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
        val state = AddressKeysLocked.state(active.size, readable, loaded)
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
     * keys could not be read, or an active key this app can read did not open. Read through [keysIncomplete].
     */
    private val keysIncompleteByAccount = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /**
     * Whether [accountName]'s last key load left a key missing, so that an item that did not decrypt is reported and tried
     * again (DecryptionFailures.reported). False when every active key this app can read opened: an item that still does
     * not decrypt is then encrypted to a key the account no longer has (an inactive one after a password reset, say), and
     * failing every run over it would raise a notice the user cannot clear.
     */
    fun keysIncomplete(accountName: String): Boolean = keysIncompleteByAccount[accountName] == true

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
     * @param session The session containing mailboxPassword and encPrivateKey
     * @param keyManager The key manager to check/unlock keys
     * @param apiClient The API client to fetch address keys
     * @param tag Log tag for the calling adapter
     */
    fun ensureKeysUnlocked(
        account: Account,
        session: AccountSession,
        keyManager: KeyManager,
        apiClient: ProtonApiClient,
        tag: String
    ) {
        // Fast path: ring populated AND not yet stale, no lock needed.
        if (keyCacheIsFresh(account.name, keyManager)) return

        val lock = unlockLocks.getOrPut(account.name) { ReentrantLock() }
        lock.lock()
        try {
            // Re-check inside the lock — another thread may have unlocked while we
            // were waiting. This converts the second concurrent caller into a no-op
            // instead of duplicating ~20 PGP key extractions.
            if (keyCacheIsFresh(account.name, keyManager)) return

            val mbPassword = session.mailboxPassword
                ?: throw KeysNotUnlockedException(account.name, "No cached mailbox password for ${account.name}")
            val encPrivateKey = session.encPrivateKey
                ?: throw KeysNotUnlockedException(account.name, "No cached encrypted private key for ${account.name}")
            doEnsureKeysUnlocked(account, mbPassword, encPrivateKey, keyManager, apiClient, tag)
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
        tag: String
    ) {
        var lastError: String? = null
        for (attempt in 1..3) {
            try {
                keyManager.unlockUserKeyWithMailboxPassword(account.name, mbPassword.toCharArray(), encPrivateKey)
                SyncLog.i(tag, "Re-unlocked keys for ${account.name} from stored credentials")
                var addressKeysRefreshed = false
                var userKeysRefreshed = false
                var userKeysComplete = false
                var addressKeysComplete = false
                runBlocking {
                    // Every user key before the address keys: their tokens may be encrypted to any of them (2.2.9).
                    val users = loadAllUserKeys(account, mbPassword, keyManager, apiClient, tag)
                    userKeysRefreshed = users != null
                    userKeysComplete = users == true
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
                                addressKeysComplete = opened >= allAddressKeys.count { it.active == 1 && keyManager.canParseKey(it.privateKey) }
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
                return // Success
            } catch (e: Exception) {
                lastError = e.message
                SyncLog.w(tag, "Key unlock attempt $attempt/3 failed for ${account.name}: $lastError")
                if (attempt < 3) Thread.sleep(500) // Brief delay before retry — runs on sync adapter thread, not UI
            }
        }
        throw KeysNotUnlockedException(
            account.name,
            "Could not unlock keys for ${account.name} after 3 attempts: $lastError"
        )
    }

    /**
     * Loads every active user key of [account] into its ring with the stored mailbox password [mbPassword], and makes the
     * first active primary one the key its contact cards are written with (KeyManager.useUserKeyForWrites), as a sign-in
     * does. True when Proton's list of the user keys was read and every active one this app can read opened, false when
     * one did not open, null (logged) when the list could not be read: the freshness clock then stays stopped, so the next
     * sync reads them again, while the stored key keeps working.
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
    ): Boolean? {
        val response = try {
            apiClient.getUser(account.name)
        } catch (e: Exception) {
            SyncLog.w(tag, "User keys of ${account.name} not refreshed: ${e.message}")
            return null
        }
        if (!response.isSuccessful) {
            SyncLog.w(tag, "User keys of ${account.name} not refreshed: HTTP ${response.code()}${response.protonErrorSuffix()}")
            return null
        }
        val active = response.body()?.user?.keys?.filter { it.active == 1 }.orEmpty()
        postQuantumByAccount[account.name] = active.any { keyManager.keyVersion(it.privateKey) == 6 }
        var opened = 0
        for (key in active) {
            if (keyManager.addUserKeyWithMailboxPassword(account.name, mbPassword.toCharArray(), key.privateKey)) opened++
        }
        val candidates = active.map { key ->
            me.proton.sync.crypto.UserKeyChoice.Candidate(
                id = key.id,
                active = true,
                primary = key.primary == 1,
                readable = keyManager.canParseKey(key.privateKey)
            )
        }
        val writeKeyId = me.proton.sync.crypto.UserKeyChoice.forWrites(candidates)
        active.firstOrNull { it.id == writeKeyId }?.let { keyManager.useUserKeyForWrites(account.name, mbPassword.toCharArray(), it.privateKey) }
        SyncLog.i(
            tag,
            "User keys of ${account.name}: ${active.size} active, $opened in the ring" +
                if (opened < active.size) ", ${active.size - opened} did not open with the stored mailbox password" else ""
        )
        return opened >= candidates.count { it.readable }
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
            val addressBook = Account(accountName, ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK)
            if (AccountManager.get(context).getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK).none { it.name == accountName }) {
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
     * The full re-sync direction a run carries in its [extras] (SyncPreferences.FORCED_RESYNC_*), else null: only a run
     * asked for with the force flag applies a full re-sync's rules.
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
        /** Preflight passed; proceed with sync using this session. */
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

        // Verify we have a valid, fully-authenticated session on the parent account.
        var session = sessionManager.getSession(parentAccount)
        if (session.accessToken.isEmpty()) {
            // A backup-restored session arrives with only a refresh token (no access
            // token). The reactive 401 path can't help here — the preflight would abort
            // before any request is made — so proactively exchange the refresh token for
            // an access token. Self-heals the very first sync after a backup import.
            //
            // Serialize per account: Calendar and Contacts sync fire concurrently on that
            // first post-restore sync. Proton's refresh endpoint ROTATES the refresh token,
            // so two unsynchronised calls would race — the second would fail on the
            // now-invalidated token and spuriously report "re-login required". The lock +
            // re-read make the loser observe the winner's freshly-minted token instead of
            // calling refresh at all.
            if (session.refreshToken.isNotEmpty()) {
                val lock = refreshLocks.getOrPut(parentAccount.name) { ReentrantLock() }
                lock.lock()
                try {
                    session = sessionManager.getSession(parentAccount)  // another adapter may have just refreshed
                    if (session.accessToken.isEmpty() && session.refreshToken.isNotEmpty()) {
                        val refreshed = TokenRefresher.refresh(session.uid, session.refreshToken)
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
                            session = sessionManager.getSession(parentAccount)
                            SyncLog.i(tag, "$syncTypeLabel: minted access token from stored refresh token for ${parentAccount.name}")
                        }
                    }
                } finally {
                    lock.unlock()
                }
            }
            if (session.accessToken.isEmpty()) {
                if (!sessionManager.isAccountsSession(parentAccount.name, session.uid)) {
                    // A re-authentication stored a new session while this one was refreshed: the next sync uses it.
                    SyncLog.i(tag, "$syncTypeLabel sync skipped for ${parentAccount.name}: a new sign-in replaced the session meanwhile")
                    syncResult.stats.numIoExceptions++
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
        // KeysNotUnlockedException if cached credentials no longer work — surfaced
        // here as a re-auth-required case.
        try {
            ensureKeysUnlocked(parentAccount, session, keyManager, apiClient, tag)
            // The same case for the address keys (2.2.0, owner 2026-11-23): the addresses were read, Proton marks keys of
            // them active, and the stored mailbox password opens none (a password changed elsewhere). Every sync skipped
            // the calendars and said "unexpected error"; the user is led to sign in again instead. Never for a read that
            // failed, which keeps the skip with its status or network cause, nor while any address key is loaded.
            addressKeysLockedOut(parentAccount.name, keyManager.hasAddressKeys(parentAccount.name))?.let {
                throw KeysNotUnlockedException(parentAccount.name, it)
            }
        } catch (e: KeysNotUnlockedException) {
            SyncLog.w(tag, "$syncTypeLabel sync aborted for ${parentAccount.name}: ${e.message}")
            // Of the session this sync unlocked with only: a re-authentication may have stored a new one meanwhile,
            // whose keys are fine, and which must not be paused or asked to sign in again (2.2.5).
            if (sessionManager.clearKeyMaterial(parentAccount.name, session.uid)) {
                pauseSyncAfterAuthFailure(context, parentAccount.name)
                ProtonSyncApp.notifyReLoginRequired(context, parentAccount.name, ProtonSyncApp.AuthFailReason.KEYS_LOCKED)
            } else {
                SyncLog.i(tag, "$syncTypeLabel: a new sign-in replaced the session meanwhile; its keys are left as they are")
            }
            syncResult.stats.numAuthExceptions++
            return PreflightResult.Abort
        }

        return PreflightResult.Proceed(session)
    }

    /**
     * Handles error classification and post-sync persistence — both adapters do the
     * same dance after [runUninterruptible] returns:
     *   1. If err != null: log; if [isAuthFailure], bump numAuthExceptions, pause
     *      future scheduled syncs, and fire re-login notification (KEYS_LOCKED if
     *      [KeysNotUnlockedException], else SESSION_EXPIRED). Else bump numIoExceptions.
     *   2. Compute syncFailed = err != null OR syncResult.hasError() (the latter
     *      catches per-row failures swallowed into stats counters).
     *   3. Drain swallowed-failure capture for this (syncType, account).
     *   4. On failure: write lastSyncFailed timestamp + error message pref, fire
     *      failure notification.
     *   5. On success: write lastSync timestamp, clear failure notification.
     *   6. Log sync completion.
     *
     * The "Sync incomplete" fallback is intentional — it avoids the substrings
     * "auth", "401", "host" that would mis-classify in
     * [SyncNotificationHelper.friendlyMessage].
     */
    fun savePostSyncResult(
        context: Context,
        parentAccountName: String,
        syncType: String,           // "contacts" / "calendar" — used in pref keys
        syncTypeLabel: String,      // "Contacts" / "Calendar" — used in log messages
        err: Exception?,
        syncResult: SyncResult,
        tag: String,
        syncStartedMs: Long,        // when onPerformSync began: only a 9001 seen since then makes this a verification failure
        forcedResync: String? = null, // the full re-sync's direction when this run was a forced one (forcedResyncOf)
        // False when the account stores another session than the one this run worked with (a re-authentication finished
        // meanwhile; syncs go on with the account's own session during a sign-in since 2.2.5): that old session's failure
        // neither pauses the account nor asks it to sign in again, and is left to Android's retry, which uses the new one.
        sessionStillCurrent: Boolean = true,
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
        if (verificationRequired) {
            if (err != null) SyncLog.e(tag, "$syncTypeLabel sync failed for $parentAccountName", err)
            SyncLog.w(tag, "$syncTypeLabel: Proton asks for human verification for $parentAccountName; syncs pause until it signs in again")
            // A hard error only, as the thrown-error auth path is. An IO count left from the refused calls makes it a
            // soft error too, which Android retries with backoff, its user-sync extras kept, so each retry ran past the
            // pause, got 9001 again and re-posted the notification, until the user signed in.
            // A full re-sync's forced run keeps the soft error: Android's retry of it carries the force flag, and is what
            // finishes the re-sync as one once Proton stops asking.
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
        } else if (err != null) {
            SyncLog.e(tag, "$syncTypeLabel sync failed for $parentAccountName", err)
            if (isAuthFailure(err) && !sessionStillCurrent) {
                SyncLog.i(tag, "$syncTypeLabel: that was the session a new sign-in replaced meanwhile; not asking to sign in again")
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
        // Always drain the swallowed-failure slot so a stale entry from a previous
        // run can't bleed into a later success.
        val swallowed = consumeSwallowedFailure(syncType, parentAccountName)
        // A run that worked with a session a re-authentication replaced meanwhile: its failure is the old session's, and
        // recording it would show "session expired, sign in again" right after the sign-in. Android's retry, or the sync
        // the re-authentication asked for, reports how the account really fares.
        val runFailed = err != null || syncResult.hasError()
        val replacedRun = runFailed && !sessionStillCurrent
        val syncFailed = runFailed && sessionStillCurrent
        // The reason shown: the thrown error's, else the first one the run recorded. A thrown error's text carries its
        // network cause as a recorded one does (NetworkCause.describe): its message alone ("Connection reset", "Failed to
        // connect to ...") was read as an unexpected error.
        val reason = NetworkCause.describe(err?.message, err) ?: swallowed
        if (replacedRun) {
            // Neither a failure nor a sync time: the account's own session has not been tried yet.
            SyncLog.i(tag, "$syncTypeLabel: a new sign-in replaced the session during this run; its failure is not recorded")
        } else if (syncFailed) {
            // A verification failure's own reason, which the account card's failure dialog explains (friendlyMessageRes):
            // the refused call's text alone ("HTTP 422 ...") read as a generic rejected request there.
            val errMsg = if (verificationRequired) HumanVerification.SYNC_FAILURE_REASON else reason ?: "Sync incomplete"
            prefs.edit()
                .putLong(SyncPreferences.lastSyncFailedKey(parentAccountName, syncType), now)
                .putString(SyncPreferences.lastSyncErrorMsgKey(syncType, parentAccountName), errMsg)
                .apply()
            // A verification failure already has its own notification, which says what to do; a second one per sync type
            // would only repeat a failure the user cannot act on there.
            if (!verificationRequired) SyncNotificationHelper.notifyFailure(context, parentAccountName, syncType, errMsg)
        } else {
            prefs.edit().putLong(SyncPreferences.lastSyncKey(parentAccountName, syncType), now).apply()
            SyncNotificationHelper.clearFailure(context, parentAccountName, syncType)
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
            SyncLog.i(tag, "$syncTypeLabel sync completed for $parentAccountName")
        }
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

    /** [applyPeriodicSync]'s rule on its own, so the unit tests exercise the shipped one. */
    internal fun periodicSyncWanted(enabled: Boolean, seconds: Long, syncAllowed: Boolean): Boolean =
        syncAllowed && enabled && seconds > 0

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
