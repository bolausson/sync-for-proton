package me.proton.sync.backup

import android.accounts.Account
import android.accounts.AccountManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.CalendarContract
import android.provider.ContactsContract
import androidx.preference.PreferenceManager
import me.proton.sync.BuildConfig
import me.proton.sync.FullResyncPreparation
import me.proton.sync.ProtonSyncApp
import me.proton.sync.SecretFields
import me.proton.sync.SyncLog
import me.proton.sync.SyncPreferences
import me.proton.sync.SyncScheduling
import me.proton.sync.SyncUtils
import me.proton.sync.account.AccountSession
import me.proton.sync.account.AccountSessionManager
import me.proton.sync.billing.SubscriptionGate
import me.proton.sync.crypto.SecureStorage
import me.proton.sync.db.SyncDatabase
import org.json.JSONObject

/**
 * Reads a `.sppbackup` file and restores it: parse envelope → (decrypt) → validate
 * → recreate accounts (via [AccountProvisioner], Keystore rewrap happens there) →
 * restore the allowlisted settings.
 *
 * The flow is staged so the UI can interleave prompts: [readEnvelope] first (cheap,
 * tells us whether a passphrase is needed and the source flavor), then
 * [decryptPayload] once the passphrase is in hand, then [collidingAccounts] to drive
 * the Skip/Overwrite prompt, then [apply].
 *
 * Never logs the payload.
 */
object ImportManager {

    private const val TAG = "ImportManager"

    /** Envelope metadata read before decryption — enough to drive the pre-flight UI. */
    data class EnvelopeInfo(
        val createdAt: String?,
        val sourceFlavor: String?,
        val sourceVersionCode: Int,
        val encrypted: Boolean,
        val raw: JSONObject
    ) {
        val flavorMismatch: Boolean
            get() = sourceFlavor != null && sourceFlavor != BuildConfig.FLAVOR

        /** Never [raw], the whole file (2.2.10, B-117): its settings name the accounts and carry their contact filter rules. */
        override fun toString(): String =
            "EnvelopeInfo(createdAt=$createdAt, sourceFlavor=$sourceFlavor, sourceVersionCode=$sourceVersionCode, " +
                "encrypted=$encrypted, raw=${SecretFields.REDACTED})"
    }

    data class ImportResult(
        val imported: Int,
        val skipped: Int,
        val overwritten: Int,
        val failed: Int,
        val settingsRestored: Boolean,
        /**
         * The app language the restore brought ("" = Auto), for the caller to apply on the main thread once the
         * import is over: through [setPendingLanguage] and [applyPendingLanguage], or [applyRestoredLanguage]. Null
         * when the backup carries none.
         */
        val restoredLanguage: String? = null,
    )

    sealed class ReadOutcome {
        data class Ok(val info: EnvelopeInfo) : ReadOutcome()
        /** [reason] is a stable code: bad_file, wrong_format, unsupported_version. */
        data class Error(val reason: String) : ReadOutcome()
    }

    /** Parse + validate the envelope header. Does NOT decrypt. */
    fun readEnvelope(context: Context, uri: Uri): ReadOutcome {
        return try {
            val text = context.contentResolver.openInputStream(uri)?.use {
                it.readBytes().toString(Charsets.UTF_8)
            } ?: return ReadOutcome.Error("bad_file")
            val root = JSONObject(text)
            if (root.optString("format") != BackupFormat.FORMAT) {
                return ReadOutcome.Error("wrong_format")
            }
            if (root.optInt("version", -1) != BackupFormat.VERSION) {
                return ReadOutcome.Error("unsupported_version")
            }
            ReadOutcome.Ok(
                EnvelopeInfo(
                    createdAt = root.optNullableString("created_at"),
                    sourceFlavor = root.optNullableString("source_flavor"),
                    sourceVersionCode = root.optInt("source_version_code", 0),
                    encrypted = root.optBoolean("encrypted", false),
                    raw = root
                )
            )
        } catch (e: Exception) {
            SyncLog.w(TAG, "Failed to read backup envelope: ${e.javaClass.simpleName}")
            ReadOutcome.Error("bad_file")
        }
    }

    /**
     * Resolve the envelope into a [BackupPayload]. For an encrypted envelope a
     * [passphrase] is required. Honors the KDF parameters recorded in the file so
     * a backup written with a different iteration count still decrypts.
     *
     * @throws BackupCrypto.WrongPassphraseException on a bad passphrase / corrupt file.
     */
    fun decryptPayload(info: EnvelopeInfo, passphrase: String?): BackupPayload {
        val root = info.raw
        if (!info.encrypted) {
            // A subscription id is only ever exported under a password; one in a cleartext file was
            // put there by hand, and is not honoured.
            return BackupPayload.fromJson(root.getJSONObject("payload")).copy(subscriptionId = null)
        }
        require(passphrase != null) { "passphrase required" }
        val kdf = root.getJSONObject("kdf")
        val algo = kdf.optString("algo", BackupCrypto.KDF_ALGO)
        check(algo == BackupCrypto.KDF_ALGO) { "unsupported kdf algo: $algo" }
        val iterations = kdf.optInt("iterations", BackupCrypto.ITERATIONS)
        val salt = BackupCrypto.unb64(kdf.getString("salt"))
        val iv = BackupCrypto.unb64(root.getString("iv"))
        val ciphertext = BackupCrypto.unb64(root.getString("payload"))
        val plain = BackupCrypto.decrypt(ciphertext, passphrase, salt, iv, iterations)
        return BackupPayload.fromJson(JSONObject(plain.toString(Charsets.UTF_8)))
    }

    /**
     * Backup display names that already exist on this device — either the same display
     * name, OR the same Proton account (uid) signed in under a different local name.
     * Matching on uid prevents importing a second copy of an already-present account.
     */
    fun collidingAccounts(context: Context, payload: BackupPayload): List<String> =
        payload.accounts.filter { findExistingMatch(context, it) != null }.map { it.displayName }

    /** The existing parent account that an incoming backup account collides with, if any. */
    private fun findExistingMatch(context: Context, acct: BackupAccount): Account? {
        val am = AccountManager.get(context)
        val accounts = am.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE)
        accounts.firstOrNull { it.name == acct.displayName }?.let { return it }   // exact name
        if (acct.uid.isNotEmpty()) {
            // uid is wrapped at rest since 1.6.18 and AES-GCM is non-deterministic, so
            // the comparison must decrypt the stored value, never compare ciphertext.
            accounts.firstOrNull {
                am.getUserData(it, "uid")?.let { raw -> SecureStorage.decryptStrict(raw) } == acct.uid
            }?.let { return it }  // same uid, other name
        }
        return null
    }

    /**
     * Recreate accounts and restore settings.
     *
     * Overwrite is done WITHOUT a destroy-then-rebuild: a same-name account is
     * re-provisioned in place (provisioning is idempotent) after its stale local sync
     * state is wiped, so a mid-way failure never leaves the user with no account. A
     * uid match under a *different* name provisions the new account first, then removes
     * the stale duplicate.
     *
     * @param overwriteNames colliding backup display names the user chose to overwrite; any
     *        colliding name NOT in this set is skipped. Non-colliding accounts are always imported.
     */
    suspend fun apply(
        context: Context,
        sessionManager: AccountSessionManager,
        keyManager: me.proton.sync.crypto.KeyManager,
        syncDatabase: SyncDatabase,
        payload: BackupPayload,
        overwriteNames: Set<String>,
        restoreSettings: Boolean
    ): ImportResult {
        var imported = 0
        var skipped = 0
        var overwritten = 0
        var failed = 0
        val provisioned = mutableListOf<String>()

        for (acct in payload.accounts) {
            val match = findExistingMatch(context, acct)
            val collides = match != null
            if (collides && acct.displayName !in overwriteNames) {
                skipped++
                continue
            }
            try {
                // The backup's name as it is, a colon included (2.2.10): only a new name at the alias prompt or in the
                // Display name rename is refused one (AccountIdentity.hasKeySeparator). Restored, the account keeps the
                // name it had, and KeyManager keeps its keys apart from those of an account whose name its own starts
                // with, or that starts with its own (KeyManager.clearKeyRing, crypto.AccountKeyNames).
                val session = AccountSession(
                    accountName = acct.displayName,
                    accessToken = "",                 // minted from the refresh token on first sync (preflight)
                    refreshToken = acct.refreshToken,
                    uid = acct.uid,
                    keySalt = acct.keySalt,
                    encPrivateKey = acct.encPrivateKey,
                    mailboxPassword = acct.mailboxPassword,
                    passwordMode = acct.passwordMode
                )
                if (match != null && match.name == acct.displayName) {
                    // Same-name overwrite: wipe stale mappings/provider rows, then re-provision in place.
                    overwriteInPlace(context, sessionManager, keyManager, syncDatabase, session, acct, match)
                } else {
                    // Fresh import, or a uid match under a different name. Provision the new account
                    // FIRST (so a failure can't lose the existing account), then drop the stale duplicate.
                    AccountProvisioner.provision(
                        context, sessionManager, session, acct.protonUsername,
                        requestInitialSync = false,
                        // This branch serves two different situations and they want opposite
                        // answers, so it must not pass a constant. A uid match under a different
                        // name is the SAME account wearing a new display name, and its switches
                        // belong to the user. A genuinely fresh import has no switches to respect
                        // and must end up syncing - and AccountProvisioner does NOT rescue a false
                        // here, since applySync is `if (isNewAccount || enableSync) enableSync`,
                        // which for a new account with false is simply off. Getting that wrong
                        // would have imported an account that never synced at all.
                        enableSync = match == null,
                        restoreSyncContacts = acct.syncContacts,
                        restoreSyncCalendar = acct.syncCalendar,
                        // The same account under another name: its address book's "All other contacts" choice comes
                        // along (B-108).
                        contactsSettingsFrom = match?.let {
                            Account(
                                me.proton.sync.SyncUtils.addressBookAccountName(android.accounts.AccountManager.get(context), it),
                                ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK
                            )
                        },
                    )
                    if (match != null) {
                        wipeLocalAccountData(context, syncDatabase, match.name)
                        removeAccount(context, sessionManager, keyManager, match.name)
                    }
                }
                provisioned.add(acct.displayName)
                if (collides) overwritten++ else imported++
            } catch (e: Exception) {
                SyncLog.e(TAG, "Failed to import account ${acct.displayName}", e)
                failed++
            }
        }

        var settingsRestored = false
        var restoredLanguage: String? = null
        if (restoreSettings) {
            settingsRestored = writeSettings(context, payload.settings)
            // Applied by the caller once the import is over (see writeSettings).
            restoredLanguage = payload.settings[SyncPreferences.KEY_APP_LANGUAGE_TAG] as? String
        }
        // The backup carries every account's intervals and fallback switches, skipped ones included,
        // and they were written after provisioning armed anything.
        if (settingsRestored) {
            SyncScheduling.reconcileAll(context)
            // And the calendar range and external calendars switch of accounts already on this phone, which only a
            // calendar sync applies. The provisioned ones get their first syncs below; the background rule decides
            // whether a request goes out at all.
            val stayed = AccountManager.get(context).getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE)
                .map { it.name }.filter { it !in provisioned }
            for (name in SyncScheduling.accountsWithRestoredCalendarSettings(payload.settings.keys, stayed)) {
                SyncScheduling.requestSettingsSync(context, Account(name, ProtonSyncApp.ACCOUNT_TYPE), "restored settings")
            }
        }

        // Now that settings (intervals, modes…) are in place, kick an initial sync per account. Only
        // while the subscription lets sync run, because the gate drops them otherwise: BackupFlowController
        // restores the subscription after this returns, and an id taken from the backup activates it a
        // moment later. The subscription observer's catch-up sync then runs them.
        if (SubscriptionGate.isSyncAllowedCached(context)) {
            for (name in provisioned) {
                val account = Account(name, ProtonSyncApp.ACCOUNT_TYPE)
                val abAccount = addressBookOf(context, name)
                AccountProvisioner.requestImmediateSync(context, account, abAccount)
            }
        } else if (provisioned.isNotEmpty()) {
            SyncLog.i(TAG, "Import: first sync of ${provisioned.size} account(s) waits for the subscription; it is requested when the subscription turns active")
        }

        SyncLog.i(TAG, "Import: imported=$imported overwritten=$overwritten skipped=$skipped failed=$failed settings=$settingsRestored")
        return ImportResult(imported, skipped, overwritten, failed, settingsRestored, restoredLanguage)
    }

    /** The address book of account [name], by its link: a renamed account's keeps its old name until the app's next start (2.2.11). */
    private fun addressBookOf(context: Context, name: String): Account = Account(
        SyncUtils.addressBookAccountName(AccountManager.get(context), Account(name, ProtonSyncApp.ACCOUNT_TYPE)), ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK
    )

    /**
     * The app language a restore brought ([ImportResult.restoredLanguage], "" = Auto), applied once the import is
     * over, on the main thread. The app's open screens then restart in it, so it must not run while the import's own
     * screen still has work to do. On Android 13 and later straight through Android's LocaleManager, which needs no
     * open screen (AppCompat's setApplicationLocales does nothing there while none is registered), and nothing when
     * Android holds that language already, so no screen restarts for nothing. On 12 and older through AppCompat,
     * which keeps its record and restarts its screens itself, and also skips a language it holds. Never throws.
     */
    fun applyRestoredLanguage(context: Context, tag: String) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val manager = context.getSystemService(android.app.LocaleManager::class.java) ?: return
                val wanted = android.os.LocaleList.forLanguageTags(tag)
                if (manager.applicationLocales == wanted) return
                manager.applicationLocales = wanted
            } else {
                androidx.appcompat.app.AppCompatDelegate.setApplicationLocales(
                    androidx.core.os.LocaleListCompat.forLanguageTags(tag)
                )
            }
            SyncLog.i(TAG, "Applied the restored app language '${tag.ifBlank { "Auto" }}'")
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not apply the restored language '$tag': ${e.javaClass.simpleName}")
        }
    }

    /**
     * Keeps a restored language ([ImportResult.restoredLanguage]) until it is applied ([applyPendingLanguage]): by the
     * import's last step; by a screen that replaces the import's screen meanwhile (a rotation restarts it while the
     * result dialog is up): settings as it starts, a sign-in screen as it starts or on its way to settings; and when the
     * app ended first, at the next start on Android 12 and older, by the first of those screens on 13 and later. On 13
     * and later the language Android holds now is kept with it, so a language picked in Android's own settings
     * meanwhile wins. Never part of a backup.
     */
    fun setPendingLanguage(context: Context, tag: String) {
        val held = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.getSystemService(android.app.LocaleManager::class.java)?.applicationLocales?.toLanguageTags()
        } else {
            null
        }
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putString(SyncPreferences.KEY_PENDING_APP_LANGUAGE, tag)
            .putString(SyncPreferences.KEY_PENDING_APP_LANGUAGE_OVER, held)
            .apply()
    }

    /** Whether a restored language waits to be applied ([setPendingLanguage]). */
    fun hasPendingLanguage(context: Context): Boolean =
        PreferenceManager.getDefaultSharedPreferences(context).contains(SyncPreferences.KEY_PENDING_APP_LANGUAGE)

    /** Forgets a restored language that waits ([setPendingLanguage]): a language picked in the app wins over it. */
    fun clearPendingLanguage(context: Context) {
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .remove(SyncPreferences.KEY_PENDING_APP_LANGUAGE)
            .remove(SyncPreferences.KEY_PENDING_APP_LANGUAGE_OVER)
            .apply()
    }

    /**
     * The restored language that waits ([setPendingLanguage]), applied once ([applyRestoredLanguage]) and forgotten.
     * On Android 13 and later not applied when Android now holds another language than when it began to wait: the
     * user picked one in Android's own settings since. Main thread. Its callers need no answer since 2.2.10: whether
     * applied or not, a screen created again is checked against the app's language after its onCreate
     * (AppLanguageHandOver.restoredScreens, B-026), so the settings screen no longer asks.
     */
    fun applyPendingLanguage(context: Context) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val tag = prefs.getString(SyncPreferences.KEY_PENDING_APP_LANGUAGE, null) ?: return
        val over = prefs.getString(SyncPreferences.KEY_PENDING_APP_LANGUAGE_OVER, null)
        clearPendingLanguage(context)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && over != null) {
            val now = context.getSystemService(android.app.LocaleManager::class.java)?.applicationLocales?.toLanguageTags()
            if (now != null && now != over) {
                SyncLog.i(
                    TAG,
                    "Restored app language '${tag.ifBlank { "Auto" }}' not applied: the app's language became " +
                        "'${now.ifBlank { "Auto" }}' meanwhile"
                )
                return
            }
        }
        applyRestoredLanguage(context, tag)
    }

    /**
     * The subscription step after [apply]: a subscription id from the backup is taken when this version
     * can use it and the install has none (direct version only, see SubscriptionManager.restoreFromBackup),
     * and validated at once; otherwise the existing subscription goes through the app start's check
     * (SubscriptionManager.connect), since new accounts can shift the device's gate: the play version reads
     * its purchases again, the direct version asks its licence proxy only when its last check is about an
     * hour old (2.2.10, B-010), its stored state standing until then. Returns whether the backup's id was taken.
     */
    fun restoreSubscription(
        subscriptionManager: me.proton.sync.billing.SubscriptionManager,
        payload: BackupPayload,
    ): Boolean {
        val taken = payload.subscriptionId?.let { subscriptionManager.restoreFromBackup(it) } == true
        if (!taken) subscriptionManager.connect()
        return taken
    }

    /**
     * A backup account restored over the account of its name on this phone ([match]): its stale sync state wiped
     * ([wipeLocalAccountData]), then the account re-provisioned in place with the backup's session.
     *
     * The wipe and the download that follows are a Remote to Local full re-sync's, so the account gets the same record
     * first (FullResyncRecord, B-092, 2.2.10; the owner, 2026-12-19): the syncs after it settle the downloaded entries the
     * phone marks as changed instead of uploading them back to Proton, and a group deleted or renamed on the phone before
     * the restore comes back as Proton has it, until the first clean sync of each type has finished the job. Both types,
     * whatever their switches say, as the wipe covers both. The records are ready once the wipe and the provisioning have
     * ended, however they ended, before the import asks for the first syncs.
     *
     * The keys the phone holds unlocked under the account's name go too, after the new session is stored (2.2.10, B-120
     * review): they are the replaced session's, and within half an hour of their last load the next sync took them as
     * fresh and never unlocked the restored session's own. A backup of another Proton account under this name then
     * worked with the former account's keys, and one whose stored mailbox password is stale went unnoticed for that long.
     * Dropped however the restore ended: a sync reads the account's session again under its unlock lock (SignedInUnlock),
     * so one that reads it after the store makes the keys from the session stored now, and one whose unlock read the
     * replaced session and made its keys again after this drop finds another session when it reads it once more, and drops
     * them (review finding ACC-1: up to then only a session gone counted there, and the former identity's keys stayed).
     * They go just before the store as well, after the wipe (found with review finding R7-ACC-REV-2): a sync of the
     * account still running kept encrypting with them until the drop after the store, while its requests already went out
     * with the restored session's tokens (AuthInterceptor reads the session at each request), so a contact or an event of
     * the former identity could reach the restored one's Proton account, encrypted to keys it does not hold. From that
     * drop on such a sync encrypts nothing, and keys an unlock makes again from the former session meanwhile go as above.
     * The marks of the one-time re-sign of the contact cards go after the store too, besides the wipe's (review finding
     * R7-ACC-REV-2): a contacts sync of the replaced session still looking at every contact stored its result after the
     * wipe, and the restored identity's cards were never looked at (contacts.ContactCardResignPass.keptForSession).
     */
    private suspend fun overwriteInPlace(
        context: Context,
        sessionManager: AccountSessionManager,
        keyManager: me.proton.sync.crypto.KeyManager,
        syncDatabase: SyncDatabase,
        session: AccountSession,
        acct: BackupAccount,
        match: Account
    ) {
        val prepared = FullResyncPreparation.Prepared(match.name, SyncPreferences.FORCED_RESYNC_REMOTE_TO_LOCAL)
        FullResyncPreparation.open(
            context, prepared, match, addressBookOf(context, match.name), "all", groupsRequired = false
        )
        for (type in prepared.records.keys) prepared.changing(type)
        try {
            wipeLocalAccountData(context, syncDatabase, acct.displayName)
            // Just before the restored session is stored, too (2.2.10, found with review finding R7-ACC-REV-2): see above.
            me.proton.sync.SyncUtils.forgetKeys(keyManager, acct.displayName)
            AccountProvisioner.provision(
                context, sessionManager, session, acct.protonUsername,
                requestInitialSync = false,
                // Not the default true. This branch overwrites an account that is ALREADY
                // on the phone, and its sync switches are the user's, not the backup's: a
                // contacts-only user who turned calendar sync off and cleared their events
                // would get both switched back on by a restore, and everything they had
                // removed would download again. AccountProvisioner keeps the stored value
                // when this is false and the account exists.
                enableSync = false,
                restoreSyncContacts = acct.syncContacts,
                restoreSyncCalendar = acct.syncCalendar,
            )
        } finally {
            FullResyncPreparation.readyAll(context, prepared)
            // After the new session is stored (AccountProvisioner.provision): see above.
            me.proton.sync.SyncUtils.forgetKeys(keyManager, acct.displayName)
            // And what the one-time re-sign of the contact cards kept, once more (review finding R7-ACC-REV-2): a pass of
            // the replaced session that stored after the wipe's forget goes here, and one that stores after this finds the
            // restored session and drops it itself (ContactCardResignPass.keptForSession).
            me.proton.sync.contacts.ContactCardResignPass.State.forget(
                PreferenceManager.getDefaultSharedPreferences(context), acct.displayName
            )
        }
    }

    /**
     * Remove a parent account + its address-book child + in-memory session. Caller is
     * responsible for wiping the account's Room/provider data first ([wipeLocalAccountData]).
     */
    private fun removeAccount(
        context: Context,
        sessionManager: AccountSessionManager,
        keyManager: me.proton.sync.crypto.KeyManager,
        displayName: String
    ) {
        val am = AccountManager.get(context)
        am.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE).firstOrNull { it.name == displayName }?.let {
            @Suppress("DEPRECATION")
            am.removeAccountExplicitly(it)
        }
        // Address-book child mirrors the parent display name (v1.4.14+).
        am.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK)
            .firstOrNull { it.name == displayName && !me.proton.sync.SyncUtils.isAddressBookOfAnother(am, displayName, displayName) }?.let {
            @Suppress("DEPRECATION")
            am.removeAccountExplicitly(it)
        }
        sessionManager.removeSession(displayName)
        // Cached private keys are keyed by account name; drop them with the account so a
        // re-import cannot reuse the replaced account's key material (and the key cache's clock with
        // them, SyncUtils.forgetKeys).
        me.proton.sync.SyncUtils.forgetKeys(keyManager, displayName)
    }

    /**
     * Clear an account's local sync state so a re-import re-downloads cleanly instead of
     * inheriting stale mappings. Mirrors the canonical wipe in
     * `SyncSettingsActivity.performFullResyncRemoteToLocal`: Room mappings (all three
     * tables, keyed by display name), the provider RawContacts (address-book child) and
     * calendar Events, plus the cached per-calendar sync-range prefs, and the marks of the one-time re-sign of the
     * contact cards (2.2.10, B-100, contacts.ContactCardResignPass; review finding ACC-3): the account restored over this
     * one may be another Proton identity, whose cards that pass never looked at.
     */
    private suspend fun wipeLocalAccountData(context: Context, db: SyncDatabase, displayName: String) {
        // Read what came from Proton BEFORE clearing the mappings, for the same reason the removal
        // and both forced resyncs do: a row with no mapping was created on this phone and exists
        // nowhere else, so wiping it is final.
        val contactMappings = db.contactSyncDao().getAllByAccount(displayName)
        // Not the contacts made since the phone's contacts storage was cleared, whose rows old mappings name (2.2.12).
        val rawContactIds = me.proton.sync.contacts.VanishedRows.rowsFromProton(context, addressBookOf(context, displayName), displayName, contactMappings)
        val protonEventIds = db.calendarEventSyncDao().androidEventIdsByAccount(displayName).toSet()

        db.contactSyncDao().deleteAllByAccount(displayName)
        db.calendarEventSyncDao().deleteAllByAccount(displayName)
        db.calendarSyncDao().deleteAllByAccount(displayName)
        // The contacts' collision answers and prompts about the copies wiped below go too, by the Proton ids read above
        // (2.2.10, review finding R2-CNP-2 of the round-2 merge), as the other two wipes drop them (SyncedDataRemover
        // .removeContacts and the Remote to Local re-sync, SH-1). Kept, an answer applied to the copy the first sync
        // downloads again: "Use Proton's" dropped its next edit on the phone, "Keep mine" settled its next collision without
        // a question, and "Skip" held it until the next manual sync.
        me.proton.sync.contacts.ContactConflictPrompts.forgetRemovedCopies(
            context, displayName, contactMappings.map { it.protonContactId }
        )

        val cr = context.contentResolver
        val abAccount = addressBookOf(context, displayName)
        val parentAccount = Account(displayName, ProtonSyncApp.ACCOUNT_TYPE)
        try {
            // DELETE AS A SYNC ADAPTER. A plain delete only tombstones the row, and a tombstone is
            // an instruction to the next sync: for calendar events it is catastrophic, because an
            // event carries its Proton id in the provider's own _sync_id column, which outlives the
            // Room mapping this function clears. Importing a backup therefore wiped the events,
            // left 26 tombstones that still knew their remote ids, and the very next sync deleted
            // every one of them from Proton. Verified on a device: "Found 26 dirty/deleted events
            // to process" followed by 26 "Deleted event ... from Proton" lines, after which the
            // server reported 0 events. Contacts escaped only by accident, because a contact
            // tombstone needs the Room mapping to resolve a remote id and that was already gone.
            // A hard delete leaves nothing behind to be pushed anywhere.
            for (chunk in rawContactIds.chunked(400)) {
                val placeholders = chunk.joinToString(",") { "?" }
                cr.delete(
                    me.proton.sync.SyncUtils.asCallerSyncAdapter(ContactsContract.RawContacts.CONTENT_URI, abAccount),
                    "${ContactsContract.RawContacts.ACCOUNT_NAME} = ? AND " +
                        "${ContactsContract.RawContacts.ACCOUNT_TYPE} = ? AND " +
                        "${ContactsContract.RawContacts._ID} IN ($placeholders)",
                    (listOf(abAccount.name, ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK) +
                        chunk.map { it.toString() }).toTypedArray()
                )
            }
            val calCursor = cr.query(
                CalendarContract.Calendars.CONTENT_URI,
                arrayOf(CalendarContract.Calendars._ID),
                "${CalendarContract.Calendars.ACCOUNT_NAME} = ? AND ${CalendarContract.Calendars.ACCOUNT_TYPE} = ?",
                arrayOf(displayName, ProtonSyncApp.ACCOUNT_TYPE),
                null
            )
            calCursor?.use { c ->
                while (c.moveToNext()) {
                    val calId = c.getLong(0)
                    // Keep the calendar entry, delete its events (matches performFullResyncRemoteToLocal).
                    // The rows that came from Proton by the wipe's own rule (PhoneOnlyRows.isFromProton): mapped, or
                    // carrying a Proton id without a mapping (a sync that died between the row and its mapping, the
                    // download's cancelled-date placeholders). Since 2.2.10 (B-092), as the restore now runs under the
                    // same record as that re-sync: a kept unmapped tombstone with a _SYNC_ID was adopted by the download
                    // and its deletion sent to Proton.
                    val ids = mutableListOf<Long>()
                    cr.query(
                        CalendarContract.Events.CONTENT_URI,
                        arrayOf(CalendarContract.Events._ID, CalendarContract.Events._SYNC_ID, CalendarContract.Events.ORIGINAL_SYNC_ID),
                        "${CalendarContract.Events.CALENDAR_ID} = ?",
                        arrayOf(calId.toString()),
                        null
                    )?.use { ec ->
                        while (ec.moveToNext()) {
                            val id = ec.getLong(0)
                            if (me.proton.sync.calendar.PhoneOnlyRows.isFromProton(id, ec.getString(1), ec.getString(2), protonEventIds)) ids.add(id)
                        }
                    }
                    for (chunk in ids.chunked(400)) {
                        val placeholders = chunk.joinToString(",") { "?" }
                        cr.delete(
                            me.proton.sync.SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, parentAccount),
                            "${CalendarContract.Events._ID} IN ($placeholders)",
                            chunk.map { it.toString() }.toTypedArray()
                        )
                    }
                }
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Provider wipe for '$displayName' partially failed: ${e.message}")
        }
        // Held server-to-local deletions asked about rows that no longer exist. The kept sets survive,
        // because those are decisions the user made, not bookkeeping. After the rows, whatever the wipe did (2.2.10, with
        // review finding R2-CNP-4 of the round-2 merge): the event uploads' counts it drops keep only those of the rows
        // still on the phone, the new events made on it, which the wipe spares.
        me.proton.sync.RemoteDeletionGuard.forgetAllHolds(context, displayName)

        // Drop cached per-calendar sync ranges so the next sync does a full fetch. And the last sync times:
        // the data they describe is gone, and a kept one told the subscription catch-up (with Android's
        // automatic sync off) that this account had synced, so its first sync after an inactive restore
        // was never asked for (SyncScheduling.catchUpRequest).
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        // The account's own, not those of an account whose name starts with this one's and an underscore (2.2.10).
        val rangeKeys = SyncPreferences.rangeKeysOf(
            prefs.all.keys, displayName, AccountManager.get(context).getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE).map { it.name }
        )
        prefs.edit().apply {
            rangeKeys.forEach { remove(it) }
            for (type in listOf("contacts", "calendar")) {
                remove(SyncPreferences.lastSyncKey(displayName, type))
                remove(SyncPreferences.lastSyncFailedKey(displayName, type))
            }
            apply()
        }
        // And what the one-time re-sign of the contact cards kept (2.2.10, review finding ACC-3): a restore of another
        // Proton identity under this name found the pass done ("scanned") and never looked at its cards, so the cards
        // versions up to 2.2.7 signed over another text stayed flagged in Proton Mail. A second look at the same identity
        // finds every card verified.
        me.proton.sync.contacts.ContactCardResignPass.State.forget(prefs, displayName)
    }

    /**
     * Apply allowlisted settings in one transaction, each written as the type its readers ask for
     * (BackupSettings.writeImported). A value that cannot be read as its key's type (only an edited backup
     * has one) is never stored as another type: Android's getters cast, so a String where a Boolean belongs
     * made every getBoolean reader of that key throw. It is skipped, or written as the key's safe value where
     * the default would do harm (BackupSettings.UNREADABLE_AS), and logged by key name, never by value.
     */
    private fun writeSettings(context: Context, settings: Map<String, Any?>): Boolean {
        if (settings.isEmpty()) return false
        val editor = PreferenceManager.getDefaultSharedPreferences(context).edit()
        val result = BackupSettings.writeImported(editor, settings)
        editor.apply()
        // "Verbose logging" applies at once, as its switch does (B-027): the level was read only at the app's start and
        // when the settings screen was created, so after a restore the switch could say on while logging stayed off.
        val verbose = PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean(SyncPreferences.KEY_VERBOSE_LOGGING, SyncPreferences.DEFAULT_VERBOSE_LOGGING)
        if (verbose != SyncLog.isVerboseEnabled()) {
            SyncLog.setVerboseEnabled(verbose)
            SyncLog.i(TAG, "Verbose logging ${if (verbose) "enabled" else "disabled"} by the restored settings")
        }
        // "Save logs to file" too, the same way: its switch shows the sink's state, which kept the old setting until the
        // next start, where file logging then turned on or off by itself. On only with a folder this phone still may
        // write to (a backup made elsewhere names one it cannot), otherwise the setting goes back to off.
        if (settings.containsKey(SyncPreferences.KEY_FILE_LOGGING)) {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            val wanted = prefs.getBoolean(SyncPreferences.KEY_FILE_LOGGING, false)
            when {
                !wanted && me.proton.sync.FileLogController.isActive() -> {
                    me.proton.sync.FileLogController.disable()
                    SyncLog.i(TAG, "File logging disabled by the restored settings")
                }
                wanted && !me.proton.sync.FileLogController.isActive() -> {
                    if (me.proton.sync.FileLogController.hasValidFolder(context)) {
                        me.proton.sync.FileLogController.initFromPrefs(context)
                        SyncLog.i(TAG, "File logging enabled by the restored settings")
                    } else {
                        prefs.edit().putBoolean(SyncPreferences.KEY_FILE_LOGGING, false).apply()
                        SyncLog.i(TAG, "File logging stays off: the restored settings name no folder this phone may write to")
                    }
                }
            }
        }
        for (key in result.skipped) {
            SyncLog.w(TAG, "Skipped restored setting $key: a ${kindOf(settings[key])} is not a valid ${BackupSettings.describe(key)}")
        }
        for (key in result.assumed) {
            SyncLog.w(
                TAG,
                "Restored setting $key as ${BackupSettings.unreadableAs(key)}, its safe value: " +
                    "a ${kindOf(settings[key])} is not a valid ${BackupSettings.describe(key)}"
            )
        }
        // The language is stored twice on purpose: our own key, written above, so the backup can carry it,
        // and the one that takes effect and lasts: Android's own on 13 and later, AppCompat's record on 12
        // and older (the autoStoreLocales opt-in in AndroidManifest.xml, see AppLanguageHandOver). The second
        // is not set here but by the caller once the import is over, on the main thread
        // (ImportResult.restoredLanguage, applyPendingLanguage): a new language restarts the open screens,
        // which in the middle of the import would end its screen and with it the result dialog, and
        // AppCompat may only restart a screen from the main thread (from this one it failed, and on
        // Android 12 could leave the screen unable to lay out).
        // "Update time zones online" takes effect at the next sync, which reads the preference written
        // above (TimeZoneRuleSource.snapshot) and re-times the events already stored when the rule source
        // changed. Ask for that sync now, as the switch itself does. Never ical4j's updater: that stays off
        // for good (IcalTimeZoneUpdates). Backups from before 1.11.5 do not carry it and change nothing.
        (BackupSettings.importValue(SyncPreferences.KEY_TIMEZONE_UPDATES, settings[SyncPreferences.KEY_TIMEZONE_UPDATES]) as? Boolean)?.let { enabled ->
            SyncLog.i(TAG, "Restored online time zone updates: ${if (enabled) "on" else "off"}")
            me.proton.sync.calendar.TimeZoneRuleSource.requestRetimeSyncs(context, "a restored time zone setting")
        }
        return result.written > 0
    }

    /** The kind of a restored value, for the log: its class, or "null" (JSONObject.NULL's class has no name). */
    private fun kindOf(raw: Any?): String =
        if (raw == null || raw == org.json.JSONObject.NULL) "null" else raw.javaClass.simpleName
}
