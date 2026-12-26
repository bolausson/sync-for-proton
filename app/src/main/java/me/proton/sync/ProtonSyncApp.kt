package me.proton.sync

import android.accounts.Account
import android.accounts.AccountManager
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import me.proton.sync.SyncLog
import androidx.core.app.NotificationCompat
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.launch
import me.proton.sync.account.AccountSessionManager
import me.proton.sync.account.LoginActivity
import me.proton.sync.billing.SubscriptionManager
import me.proton.sync.calendar.EventConflictGuard
import me.proton.sync.db.SyncDatabase
import me.proton.sync.recovery.DataRecovery
import javax.inject.Inject
import android.content.ContentResolver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

@HiltAndroidApp
class ProtonSyncApp : Application(), androidx.work.Configuration.Provider {

    @Inject lateinit var accountSessionManager: AccountSessionManager
    @Inject lateinit var syncDatabase: SyncDatabase
    @Inject lateinit var subscriptionManager: SubscriptionManager

    /**
     * WorkManager's configuration (the library's defaults). WorkManager starts at its first use (the backup schedule in
     * [onCreate]), not from androidx.startup's provider before [onCreate]: the manifest takes WorkManager's initializer
     * out of that provider (B-096). Android starts an app's providers with its process only while it holds them under
     * their authorities, and a customer's phone (/e/OS 4.5.1, Android 16) held this app's without them: Android still
     * kept an earlier install's entries for the same authorities, so the direct install that replaced the Play version
     * went ahead without them (Android's own uninstall removes an app's entries, so how they first stayed behind on that
     * phone is unknown). The provider did not start with the app, WorkManager was never set up, and the first WorkManager
     * call stopped every start of 2.2.3 ("WorkManager is not initialized properly"). Restarting the phone clears those
     * entries; [logUnregisteredProviders] logs a phone in that state.
     */
    override val workManagerConfiguration: androidx.work.Configuration
        get() = androidx.work.Configuration.Builder().build()

    /**
     * The earliest the app's own code runs, before any ContentProvider. WorkManager starts at its first use in
     * [onCreate] ([workManagerConfiguration]), and a worker it starts can parse iCal, so ical4j's time-zone download is
     * switched OFF here, unconditionally and for good: since 1.11.5 no event time comes from ical4j, and "Update time
     * zones online" uses the app's own client instead (IcalTimeZoneUpdates, TimeZoneRuleSource).
     */
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        me.proton.sync.calendar.IcalTimeZoneUpdates.disable()
    }

    override fun onCreate() {
        super.onCreate()
        // Must precede any network/JCA use: Android 16 (targetSdk 36) drops the
        // platform BC provider and with it the default "BKS" keystore type, which
        // every OkHttp trust-manager init resolves. The license validate that
        // subscriptionManager.connect() below can start is the first such use.
        me.proton.sync.crypto.BouncyCastleSetup.ensureInstalled()
        // Before anything reads a setting. A stored value of the wrong type (an edited settings backup
        // restored by an older version) makes every reader of it throw, and several are read below outside
        // any try, so it stopped every start of the app. Logged after the start line, once the log file (if
        // the user keeps one) is open.
        val settingsRepair = repairSettingTypes()
        applyVerboseLoggingPref()
        // Tells when the app is left, which hides the subscription card's hidden Remove licence key again.
        registerActivityLifecycleCallbacks(me.proton.sync.settings.HiddenLicenceButton.lifecycleCallbacks)
        // Android 13 and later: a screen back from Recents after the app ended may still show a language the app has
        // since left; every screen created again from its saved state is checked and, if so, restarted in the right one
        // (B-026, 2.2.10: in 2.2.3 the settings screen only).
        registerActivityLifecycleCallbacks(AppLanguageHandOver.restoredScreens)
        // A button that spaces its letters shows a label's soft hyphens only where a word needs them, on every screen
        // (B-032, 2.2.10: each one widened its word in such a button).
        registerActivityLifecycleCallbacks(me.proton.sync.settings.SoftHyphenViews.screens)
        // This start could not open the app's data (2.2.10, recovery.DataRecovery; Hilt made the database, or an empty one
        // in its place, in super.onCreate() above): only what the recovery screen needs starts, and nothing below.
        if (DataRecovery.active) {
            startInRecovery(settingsRepair)
            return
        }
        // The Google Play version asks Google Play once for the age signal where a law requires that, some time after a
        // screen is up (B-002, 2.2.10). Here it only registers for that; the direct version does nothing.
        me.proton.sync.agesignal.AgeSignal.register(this)
        // And asks it now and then to offer its rating card on the settings screen, once syncing has worked for a month (B-112, 2.2.15).
        me.proton.sync.rating.RatingRequest.register(this)
        // Resume the user-chosen file log if it was enabled and the folder grant still holds.
        // This is the only path that writes the log to storage; without it the log lives in
        // memory only and does not survive the process.
        FileLogController.initFromPrefs(this)
        logStart(settingsRepair)
        // The app's data opens (again): the notification of the recovery state goes, if it was in one, and so does the file
        // of a copy its screen did not finish.
        me.proton.sync.backup.PhoneCopyFile.cleanUp(this)
        me.proton.sync.recovery.RecoveryNotice.over(this)
        // Sessions a sign-in left to end that a process did not get to (PendingSessionEnds): an attempt cut short when
        // Android ended the app (the user left for an emailed code or an authenticator app), or an end that failed (no
        // network) of an attempt, a replaced session or a removed account's. Ended now. The app runs in one process, so a
        // sign-in's record left belongs to a process that ended; a removed account's can be this process's own (2.2.10,
        // B-022: Android starts it to ask the authenticator before a removal), kept while the account still stores its
        // session (PendingSessionEnds.endLeftovers). Off the main thread: it reads encrypted preferences.
        Thread({
            try {
                val deps = dagger.hilt.android.EntryPointAccessors.fromApplication(
                    this, me.proton.sync.backup.BackupDependenciesEntryPoint::class.java
                )
                val sessions = deps.sessionManager()
                // Never a session an account stores: one whose record outlived the sign-in that made it the account's.
                val storedUids = sessions.getAllAccounts()
                    .mapNotNull { sessions.getPersistedSession(it.name)?.uid?.takeIf { uid -> uid.isNotEmpty() } }
                    .toSet()
                me.proton.sync.account.PendingSessionEnds.endLeftovers(this, deps.apiClient(), storedUids)
            } catch (e: Exception) {
                SyncLog.w(TAG, "Could not end the sessions left to end: ${e.javaClass.simpleName}")
            }
        }, "EndLeftoverSessions").start()
        // Before any activity starts. On Android 12 and older a restored language still waiting is applied first: the
        // app ended while the import's result dialog was up (ImportManager.setPendingLanguage), and AppCompat holds it
        // for every screen that attaches. On 13 and later the first settings or sign-in screen applies it instead: a
        // screen's record takes the app's language once, when it is created, and Android 15 and later attach one
        // restored from Recents only after this. Then AppLanguageHandOver: Android (13 and later) and AppCompat's own
        // record (12 and older) keep the app language, and KEY_APP_LANGUAGE_TAG is the settings backup's copy. On 12
        // and older that copy is the later choice wherever it differs from AppCompat's record (a pick from before
        // 2.2.3, or a language AppCompat held only in memory when the app ended), so it is handed to AppCompat. On 13
        // and later AppCompat's one-time hand-over of its record could otherwise reset the language the user picked.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) me.proton.sync.backup.ImportManager.applyPendingLanguage(this)
        AppLanguageHandOver.keepEarlierPick(this)
        AppLanguageHandOver.protect(this)
        // Debug builds only: the refusal fixture armed before the process ended (B-030, 2.2.10), before any sync can
        // send a request it answers. Release builds never arm it.
        if (BuildConfig.DEBUG) {
            val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)
            val armed = me.proton.sync.api.RefusalFixture.restore(prefs)
            if (armed > 0) SyncLog.w(TAG, "Refusal fixture armed for $armed account(s): its target is refused on the phone")
        }
        // The field evidence for event times: which tz data java.time uses here, whether it looks stuck,
        // and whether the app may contact tzurl.org ("Update time zones online").
        logTimeZoneSource()
        logCryptoBackends()
        // Log the Room schema version every launch so migrations are verifiable from a field log.
        // Reading readableDatabase opens the DB (and applies any pending migration) — do it off
        // the main thread.
        Thread {
            try {
                SyncLog.i(TAG, "Room DB schema version = ${syncDatabase.openHelper.readableDatabase.version}")
            } catch (e: Exception) {
                SyncLog.w(TAG, "Could not read Room DB schema version: ${e.message}")
            }
            logUnregisteredProviders()
            // One-time cleanup. The first v1.9.4 build kept an app-private log directory
            // unconditionally. That behaviour is gone, so remove what it left behind instead
            // of leaving up to a megabyte of logs on devices that never asked to store any.
            try {
                val legacy = java.io.File(filesDir, LEGACY_LOG_DIR)
                if (legacy.exists() && legacy.deleteRecursively()) {
                    SyncLog.i(TAG, "Removed the legacy automatic log directory")
                }
            } catch (_: Throwable) { /* best effort; never block start-up over a cleanup */ }
            // Event times are computed differently than when the stored ones were (an app update, a tz
            // data update): ask for a calendar sync once, so the re-time pass runs soon. Off the main
            // thread, like everything that touches AccountManager here.
            try {
                me.proton.sync.calendar.TimeZoneRuleSource.requestRetimeIfIdentityChanged(this)
            } catch (e: Exception) {
                SyncLog.w(TAG, "Could not check the event time identity: ${e.message}")
            }
            // What the removed event loop left behind: its scheduled jobs and its two settings per account, after
            // asking for the calendar sync a setting changed before the update still waited for. Runs at every
            // start, and finds nothing after the first.
            try {
                SyncScheduling.removeEventLoopLeftovers(this)
            } catch (e: Exception) {
                SyncLog.w(TAG, "Could not remove the event loop's leftovers: ${e.message}")
            }
        }.start()

        // Enable relaxed iCal parsing for malformed calendar data (ical4j; what it changes is pinned by IcalGoldenTest)
        System.setProperty("ical4j.parsing.relaxed", "true")
        System.setProperty("ical4j.unfolding.relaxed", "true")
        System.setProperty("ical4j.compatibility.outlook", "true")

        createNotificationChannel()

        // Re-arm the local data-backup schedule. Independent of the subscription gate —
        // a user's data backup is never withheld — so it lives here, not in the
        // subscription observer that arms the sync schedules.
        me.proton.sync.backup.BackupScheduleWorker.reschedule(this)

        migrateParentAccountNames()
        migrateAddressBookAccountNames()

        // Sync schedules are armed by the subscription observer, once SubscriptionManager emits a
        // non-Unknown state (cached or live), never unconditionally here: that was a double arm,
        // with the observer re-arming the moment the state resolved. The observer goes BEFORE
        // connect() because it reads the cached state first, before either backend can change it:
        // that is how it tells a plain start of an active install (re-arm only) from an activation
        // (re-arm and one catch-up sync). Otherwise the order does not matter, since a StateFlow
        // replays its current value to a collector that arrives late.
        observeSubscriptionForScheduling()

        // Connect the subscription backend (Play Billing, or the Paddle licence check in the
        // direct flavour) so the subscription gate resolves early. The direct flavour's check asks
        // its licence proxy at most about once an hour since 2.2.10 (B-010): in between, the stored
        // state stands, which the observer above has already read.
        subscriptionManager.connect()

        val accountManager = AccountManager.get(this)
        accountManager.addOnAccountsUpdatedListener({ accounts ->
            val activeNames = accounts
                .filter { it.type == ACCOUNT_TYPE }
                .map { it.name }
                .toSet()

            // While Android does not know the app's account types (the app was disabled and has just been enabled again), it
            // lists none of its accounts though it keeps them, so that list shows no removal (2.2.10, B-002's last review).
            // Through 2.2.9 everything kept of them went at such a start: their settings, filter rules and held questions,
            // and the rows without which the next sync deletes the address book and makes it again. No account can be added
            // meanwhile either, so none takes over what a removed one left; the next start with the types known clears it.
            // Nor does an empty list Android has corrected since it gave it ([hasNoAccounts], 2.2.12).
            if (activeNames.isEmpty() && !hasNoAccounts(accountManager)) {
                SyncLog.w(TAG, "Android does not know the app's accounts at this start; what is kept of them stays")
                return@addOnAccountsUpdatedListener
            }

            val removed = accountSessionManager.removeStaleAccounts(activeNames)
            // And their unlocked keys, which live in memory for the life of the process (2.2.10, B-022). The app's own
            // Remove button drops them itself; an account removed in Android's Settings kept them until the app ended.
            // With them the keys held under any other name that is no account here (2.2.10, B-120 review): a sign-in
            // typed with another name than the account's (a bare username for its address) left a copy of the keys
            // under the typed one, and an account given that name later found them and worked with them. The sign-in
            // screen drops such a copy itself since (account.SignInKeyCopies); this stays the backstop. Each name's own
            // keys only: those of an account whose name starts with it and a colon stay (KeyManager.clearKeyRing,
            // crypto.AccountKeyNames; up to the round 7 fixes, dropping "work" closed the rings of "work:team" too).
            try {
                val keys = keyManager()
                val unowned = (removed + keys.accountNames()) - activeNames
                unowned.forEach { SyncUtils.forgetKeys(keys, it) }
                if (unowned.isNotEmpty()) SyncLog.i(TAG, "Dropped the unlocked keys of ${unowned.size} name(s) that are no account here")
            } catch (e: Exception) {
                SyncLog.w(TAG, "Could not drop the keys of a removed account: ${e.javaClass.simpleName}")
            }

            // Remove orphaned address book accounts whose parent was removed.
            // Match by EXTRA_PARENT_ACCOUNT_NAME (set at login): the ab-account.name mirrors the
            // parent's name, but one made by an older version can carry a different name until
            // the start-up migration renames it. Fall back to .name comparison for an ab-account
            // without the link, so it is not wrongly classified as an orphan.
            val addressBookAccounts = accounts.filter { it.type == ACCOUNT_TYPE_ADDRESS_BOOK }
            for (abAccount in addressBookAccounts) {
                val parentName = accountManager.getUserData(abAccount, SyncConstants.EXTRA_PARENT_ACCOUNT_NAME)
                    ?: abAccount.name
                if (parentName !in activeNames) {
                    SyncLog.i(TAG, "Removing orphaned address book account: ${abAccount.name}")
                    accountManager.removeAccountExplicitly(abAccount)
                }
            }

            // Preferences and scheduled work for accounts that are gone. This listener already
            // reaps sessions, orphaned address-book accounts and Room rows, and skipped only these
            // two - which mattered little until v1.10.51 started HONOURING a stored interval of -1
            // rather than ignoring it. A leftover event_loop_interval_<name> = -1 from a removed
            // account then applied to a new account of the same name, and it would never sync in
            // the background with nothing on screen to explain why. The scheduled work is the same
            // shape of leak: work names are derived from the account name, so once the account is
            // gone every cancelAll/scheduleAll pass iterates live accounts and can never reach it.
            forgetRemovedAccounts(activeNames)

            // Room cleanup on a coroutine
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                try {
                    syncDatabase.contactSyncDao().deleteByAccountNotIn(activeNames)
                    syncDatabase.calendarSyncDao().deleteByAccountNotIn(activeNames)
                    syncDatabase.calendarEventSyncDao().deleteByAccountNotIn(activeNames)
                } catch (e: Exception) {
                    SyncLog.e(TAG, "Failed to clean up database for removed accounts", e)
                }
            }
        }, null, true)
    }

    /**
     * The rest of a start in the recovery state (2.2.10, recovery.DataRecovery), whose data does not open: what its screen
     * needs, the crypto provider, the stored settings' types and the screens' callbacks being up already. The log (its
     * file only where the user keeps one), the file of a copy the last start did not finish, removed, the language of the
     * screens, the notification channels, and the count of the screens on display. Nothing else of a normal start: no
     * schedule, no licence check, no clean-up of accounts, rows or settings, no session ended on Proton, no migration, and
     * the database is never read. The language steps are those of [onCreate], which says what each is for.
     */
    private fun startInRecovery(settingsRepair: String?) {
        registerActivityLifecycleCallbacks(DataRecovery.screens)
        FileLogController.initFromPrefs(this)
        logStart(settingsRepair)
        SyncLog.w(TAG, "The app's data does not open at this start (${DataRecovery.reason}): only the recovery screen is there")
        me.proton.sync.backup.PhoneCopyFile.cleanUp(this)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) me.proton.sync.backup.ImportManager.applyPendingLanguage(this)
        AppLanguageHandOver.keepEarlierPick(this)
        AppLanguageHandOver.protect(this)
        createNotificationChannel()
    }

    /** The first lines of every start's log. [settingsRepair]: what [repairSettingTypes] did, if anything. */
    private fun logStart(settingsRepair: String?) {
        SyncLog.i(TAG, "${getString(R.string.app_name)} ${getString(R.string.version_label)} starting (verbose=${SyncLog.isVerboseEnabled()})")
        settingsRepair?.let { SyncLog.w(TAG, it) }
    }

    /**
     * Whether Android, asked now, has no account of the app (2.2.12). The accounts listener is told a moment after its list was
     * read, and Android gives an empty one, with no error, while it does not know the app's account types and when it could not
     * open its account database. The types first: a list read after they are known lacks no account for want of them.
     */
    private fun hasNoAccounts(accountManager: AccountManager): Boolean = try {
        knowsAccountTypes(accountManager) && accountManager.getAccountsByType(ACCOUNT_TYPE).isEmpty()
    } catch (e: Exception) {
        false
    }

    /** Whether Android knows both account types of the app; false when it cannot be asked. */
    private fun knowsAccountTypes(accountManager: AccountManager): Boolean = try {
        accountManager.authenticatorTypes.map { it.type }.containsAll(listOf(ACCOUNT_TYPE, ACCOUNT_TYPE_ADDRESS_BOOK))
    } catch (e: Exception) {
        false
    }

    /**
     * One-shot migration: rename parent Proton accounts whose name still equals the user-chosen
     * alias to the email-shaped `proton_username` form, so that the Settings → Manage accounts
     * list is consistent with the address-book accounts (which were renamed in v1.3.79). This
     * is the bigger of the two account renames — the parent account name is keyed by every
     * SharedPreferences setting, every Room row, every CalendarContract.Calendars row, and
     * every authToken / userData entry on the AccountManager record.
     *
     * Must run BEFORE [migrateAddressBookAccountNames] so the address-book account's
     * EXTRA_PARENT_ACCOUNT_NAME points at the new parent name when the AB-side migration
     * does its parent lookup.
     *
     * Steps per stale parent:
     *  1. Add a new parent account with the email-shaped name.
     *  2. Copy all known user-data fields + auth token from old to new.
     *  3. Rename the account_name in every Room sync table (3 tables).
     *  4. Rename the account_name in CalendarContract.Calendars (events follow via FK).
     *  5. Rename every SharedPreferences key whose suffix or middle token is the old name.
     *  6. Update the linked address-book account's EXTRA_PARENT_ACCOUNT_NAME.
     *  7. Re-arm calendar sync settings (setIsSyncable / setSyncAutomatically / SyncUtils.applyPeriodicSync),
     *     and move the old name's scheduled work to the new name.
     *  8. Remove the old parent account.
     *  9. Drop the old name's in-memory session from AccountSessionManager, then its unlocked keys (2.2.10, B-120
     *     review), as every removal does. The new name starts without either: any held under it belong to no account.
     */
    private fun migrateParentAccountNames() {
        val am = AccountManager.get(this)
        // One that cannot be taken back yet leaves both accounts: nothing here may take one of them for a leftover.
        if (!finishBrokenRename(am)) return
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)
        val parents = am.getAccountsByType(ACCOUNT_TYPE)
        for (oldParent in parents) {
            // Email-shaped existing name is a user choice (custom-domain login like
            // a@example.org, or already-migrated `<username>@proton.me`). Don't
            // overwrite it — the v1.3.80 forced rename did exactly that and nuked
            // user-chosen display names. The migration only needs to upgrade bare
            // canonical usernames (`<username>` → `<username>@proton.me`).
            if (oldParent.name.contains('@')) continue
            // The @-check above only covers email-shaped renames. If the user picked
            // a bare custom name (e.g. `Alice`, or stripped the @ off a canonical
            // username), the migration would still want to "fix" it back to email-shape
            // on every launch. The user-chosen flag — set at login and by the in-app
            // rename dialog — is the durable signal that we should leave the name alone.
            if (prefs.getBoolean(SyncPreferences.displayNameUserChosenKey(oldParent.name), false)) continue
            val protonUsername = am.getUserData(oldParent, "proton_username")
            if (protonUsername.isNullOrEmpty()) continue
            val desired = if (protonUsername.contains('@')) protonUsername else "$protonUsername@proton.me"
            if (desired == oldParent.name) continue
            renameParentAccount(oldParent, desired)
        }
    }

    /** Point every calendar of the account [from] at the account [to]; how many. Their events stay with them. */
    private fun moveCalendars(from: String, to: String): Int {
        val calsUri = android.provider.CalendarContract.Calendars.CONTENT_URI.buildUpon()
            .appendQueryParameter(android.provider.CalendarContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(android.provider.CalendarContract.Calendars.ACCOUNT_NAME, from)
            .appendQueryParameter(android.provider.CalendarContract.Calendars.ACCOUNT_TYPE, ACCOUNT_TYPE)
            .build()
        return contentResolver.update(
            calsUri, android.content.ContentValues().apply { put(android.provider.CalendarContract.Calendars.ACCOUNT_NAME, to) },
            "${android.provider.CalendarContract.Calendars.ACCOUNT_NAME} = ? AND " +
                "${android.provider.CalendarContract.Calendars.ACCOUNT_TYPE} = ?",
            arrayOf(from, ACCOUNT_TYPE)
        ).also { check(it >= 0) { "no answer" } }
    }

    /**
     * Takes back a rename to the account [added] that failed on the way or broke off with the app, for the old name [oldName] to go
     * on: the calendars, the records, the settings where they had moved, the address book's link, then the account it added. Where
     * one of them does not come back that account stays, as Android removes the calendars with it and the accounts listener the
     * records and settings under its name; the next start tries again ([finishBrokenRename]). Whether all is back; never throws.
     */
    private fun undoRename(am: AccountManager, added: Account, oldName: String): Boolean {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)
        fun step(what: String, block: () -> Unit): Boolean = try { block(); true } catch (e: Exception) {
            SyncLog.w(TAG, "Parent rename: $what could not be taken back (${e.javaClass.simpleName})")
            false
        }
        val back = (!prefs.getBoolean(SyncPreferences.KEY_RENAME_CALENDARS_MOVED, false) || step("the calendars") { moveCalendars(added.name, oldName) }) &&
            step("the contacts' records") { kotlinx.coroutines.runBlocking { syncDatabase.contactSyncDao().renameAccount(added.name, oldName) } } &&
            step("the calendars' records") { kotlinx.coroutines.runBlocking { syncDatabase.calendarSyncDao().renameAccount(added.name, oldName) } } &&
            step("the events' records") { kotlinx.coroutines.runBlocking { syncDatabase.calendarEventSyncDao().renameAccount(added.name, oldName) } } &&
            (!prefs.getBoolean(SyncPreferences.KEY_RENAME_SETTINGS_MOVED, false) || step("the settings") { renameAccountInPrefs(added.name, oldName, moved = false) }) &&
            step("the address book's link") {
                am.getAccountsByType(ACCOUNT_TYPE_ADDRESS_BOOK).filter { am.getUserData(it, SyncConstants.EXTRA_PARENT_ACCOUNT_NAME) == added.name }
                    .forEach { am.setUserData(it, SyncConstants.EXTRA_PARENT_ACCOUNT_NAME, oldName) }
            } && step("the new account") { am.removeAccountExplicitly(added) }
        if (back) renameIsOver()
        SyncLog.w(TAG, "Parent rename: $oldName keeps its name" + if (back) "" else "; not all of it is back, the next start goes on")
        return back
    }

    private fun renameIsOver() {
        androidx.preference.PreferenceManager.getDefaultSharedPreferences(this).edit()
            .remove(SyncPreferences.KEY_RENAME_UNDER_WAY).remove(SyncPreferences.KEY_RENAME_CALENDARS_MOVED)
            .remove(SyncPreferences.KEY_RENAME_SETTINGS_MOVED).commit()
    }

    /**
     * A rename the app's end broke off is taken back at the next start (2.2.11, B-127), before anything looks at the accounts: with
     * both there, the older versions took the old one for a leftover and removed it, or the user had two for good. With the old one
     * gone already the rename was done. False while one is not taken back.
     */
    private fun finishBrokenRename(am: AccountManager): Boolean {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)
        val names = prefs.getString(SyncPreferences.KEY_RENAME_UNDER_WAY, null)?.split("\n")?.takeIf { it.size == 2 } ?: return true
        val accounts = am.getAccountsByType(ACCOUNT_TYPE)
        val added = accounts.firstOrNull { it.name == names[1] }
        if (added != null && accounts.any { it.name == names[0] }) return undoRename(am, added, names[0])
        renameIsOver()
        return true
    }

    /**
     * Atomically rename a parent Proton account from [oldParent].name to [desired].
     *
     * Re-points every place the account name appears: Room tables, CalendarContract,
     * SharedPreferences, the linked address-book account's parent link, and the
     * AccountSessionManager cache. Then drops the old AccountManager record, and the old
     * name's session and unlocked keys in memory (2.2.10, B-120 review: the keys stayed
     * there until the app ended, and an account renamed to that name within half an hour
     * found them fresh and wrote its contact cards with the former account's key).
     *
     * Used both by [migrateParentAccountNames] (the v1.3.80 one-shot upgrade of bare
     * canonical usernames) and by the in-app Display Name editor in
     * [me.proton.sync.settings.SyncSettingsActivity].
     *
     * Returns true if the rename succeeded (or the desired name already existed and the
     * stale copy was removed); false on any failure.
     */
    fun renameParentAccount(oldParent: Account, desired: String): Boolean {
        val am = AccountManager.get(this)
        if (desired == oldParent.name) return true
        // No colon in a new name (2.2.10, AccountIdentity.hasKeySeparator): the Display name dialog says so before it gets
        // here, and the start-up migration's names (a Proton sign-in name) never hold one.
        if (me.proton.sync.account.AccountIdentity.hasKeySeparator(desired)) {
            SyncLog.w(TAG, "Parent rename: a name with a colon is refused; the account keeps its name")
            return false
        }
        // Nor one another renamed account's address book still has (the Display name dialog says so before it gets here).
        if (SyncUtils.isAddressBookOfAnother(am, desired, oldParent.name)) {
            SyncLog.w(TAG, "Parent rename: another account's address book still has that name; the account keeps its name")
            return false
        }
        if (am.getAccountsByType(ACCOUNT_TYPE).any { it.name == desired }) {
            SyncLog.i(TAG, "Parent rename: target $desired already exists, removing legacy ${oldParent.name}")
            am.removeAccountExplicitly(oldParent)
            return true
        }
        SyncLog.i(TAG, "Parent rename: ${oldParent.name} → $desired")
        // The deletion prompt's notification id is built from the account name, while its state moves
        // with the preference keys, so the old notification would sit there for ever with nothing behind
        // it. Take it down; the next sync re-posts it under the new name from the migrated count.
        for (t in listOf(
            RemoteDeletionGuard.TYPE_CALENDAR,
            RemoteDeletionGuard.TYPE_CONTACTS,
            RemoteDeletionGuard.TYPE_CONTACTS_FILTER
        )) {
            SyncNotificationHelper.cancelRemoteDeletionPrompt(this, oldParent.name, t)
        }
        // Same for the per-event collision prompts, whose ids carry the account name too. Their
        // buttons name the old account, so answering one after the rename released a hold that had
        // already moved to the new name and the event stayed blocked for ever. The hold itself moves
        // with its preference key below, and the next sync posts the prompt again under the new name.
        for (protonEventId in EventConflictGuard.heldIds(this, oldParent.name)) {
            SyncNotificationHelper.cancelEventConflict(this, oldParent.name, protonEventId)
        }
        // And the calendar's question about a large deletion made on the phone (2.2.10, review finding R2-CNP-5 of the
        // round-2 merge; BulkDeletionGuard, B-020): its id and its buttons name the old account, while its state moves with
        // the bulk_del_ keys. Left up, Keep asked a restore and a sync for an account that no longer exists, Delete confirmed
        // nothing, and the next calendar sync posted a second prompt under the new name. That sync posts it again from the
        // moved state.
        SyncNotificationHelper.cancelBulkDeletionPrompt(this, oldParent.name)
        // And the prompts about new events held in shared calendars, and their summary, for the same reason: their key
        // moves with the preferences, the Android ids do not change, and the next sync posts them under the new name.
        val prefsForHolds = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)
        for (entry in me.proton.sync.calendar.NewEventHoldStore.snapshot(prefsForHolds, oldParent.name)) {
            SyncNotificationHelper.cancelNewEventHoldPrompt(this, oldParent.name, entry.eventId)
        }
        SyncNotificationHelper.cancelNewEventHoldSummary(this, oldParent.name)
        // And the questions about emails to guests, whose list moves with its key: the next sync asks under the new name.
        SyncNotificationHelper.retainUnsureEmailPrompts(this, oldParent.name, emptySet())
        // And the lasting notice of contact deletions Proton refused, whose id carries the name too, while its counts
        // move with the preferences. Forgetting what it named makes the next sync post it again under the new name; one
        // the user dismissed stays dismissed.
        if (SyncNotificationHelper.isContactDeletionsRefusedShown(this, oldParent.name)) {
            SyncNotificationHelper.cancelContactDeletionsRefused(this, oldParent.name)
            me.proton.sync.contacts.ContactDeletionFailures.forgetNoticed(prefsForHolds, oldParent.name)
        }
        // The same for the lasting notice of contacts this phone could not remove (contacts.ContactRemovalFailures, B-018).
        if (SyncNotificationHelper.isContactRemovalsFailedShown(this, oldParent.name)) {
            SyncNotificationHelper.cancelContactRemovalsFailed(this, oldParent.name)
            me.proton.sync.contacts.ContactRemovalFailures.forgetNoticed(prefsForHolds, oldParent.name)
        }
        // And for that of contacts Proton cannot give (contacts.ContactReadFailures, 2.2.12).
        if (SyncNotificationHelper.isContactsUnreadShown(this, oldParent.name)) {
            SyncNotificationHelper.cancelContactsUnread(this, oldParent.name)
            me.proton.sync.contacts.ContactReadFailures.forgetNoticed(prefsForHolds, oldParent.name)
        }
        // The same for the lasting notice of event deletions Proton refused (calendar.EventDeletionFailures).
        if (SyncNotificationHelper.isEventDeletionsRefusedShown(this, oldParent.name)) {
            SyncNotificationHelper.cancelEventDeletionsRefused(this, oldParent.name)
            me.proton.sync.calendar.EventDeletionFailures.forgetNoticed(prefsForHolds, oldParent.name)
        }
        // And for that of events the calendar download gave up on (calendar.EventDownloadFailures, 2.2.10, B-017).
        if (SyncNotificationHelper.isEventDownloadsFailedShown(this, oldParent.name)) {
            SyncNotificationHelper.cancelEventDownloadsFailed(this, oldParent.name)
            me.proton.sync.calendar.EventDownloadFailures.forgetNoticed(prefsForHolds, oldParent.name)
        }
        // And for that of events this phone could not remove (calendar.EventRemovalFailures, 2.2.10, B-018).
        if (SyncNotificationHelper.isEventRemovalsFailedShown(this, oldParent.name)) {
            SyncNotificationHelper.cancelEventRemovalsFailed(this, oldParent.name)
            me.proton.sync.calendar.EventRemovalFailures.forgetNoticed(prefsForHolds, oldParent.name)
        }
        // And for those of contact edits and event uploads that did not reach Proton (2.2.10: contacts.ContactEditRefusals,
        // calendar.EventUploadRefusals).
        if (SyncNotificationHelper.isContactEditsRefusedShown(this, oldParent.name)) {
            SyncNotificationHelper.cancelContactEditsRefused(this, oldParent.name)
            me.proton.sync.contacts.ContactEditRefusals.forgetNoticed(prefsForHolds, oldParent.name)
        }
        if (SyncNotificationHelper.isEventUploadsRefusedShown(this, oldParent.name)) {
            SyncNotificationHelper.cancelEventUploadsRefused(this, oldParent.name)
            me.proton.sync.calendar.EventUploadRefusals.forgetNoticed(prefsForHolds, oldParent.name)
        }
        // And the older contacts notices, refused new contacts and contacts too large, whose ids carry the name too:
        // neither comes back by itself, so one showing is marked, and the mark, moving with the preferences, makes the
        // next sync under the new name post it again (contacts.ContactNoticeReposts). One dismissed stays dismissed.
        if (SyncNotificationHelper.isContactsRejectedShown(this, oldParent.name)) {
            SyncNotificationHelper.cancelContactsRejected(this, oldParent.name)
            me.proton.sync.contacts.ContactNoticeReposts.mark(
                prefsForHolds, oldParent.name, me.proton.sync.contacts.ContactNoticeReposts.Notice.REJECTED
            )
        }
        if (SyncNotificationHelper.isContactsTooLargeShown(this, oldParent.name)) {
            SyncNotificationHelper.cancelContactsTooLarge(this, oldParent.name)
            me.proton.sync.contacts.ContactNoticeReposts.mark(
                prefsForHolds, oldParent.name, me.proton.sync.contacts.ContactNoticeReposts.Notice.TOO_LARGE
            )
        }
        // And the contacts' collision prompts, posted under a tag naming the account (2.2.10, SH-1): answered after the
        // rename, one names an account that no longer exists, and its answer is not stored. The answers already given move
        // with the preferences, and the next contacts sync asks again under the new name about each collision still open.
        me.proton.sync.contacts.ContactConflictPrompts.cancelForAccount(this, oldParent.name)
        var added: Account? = null
        return try {
            // The new name starts with no session and no keys in memory (2.2.10, B-120 review). No account has it, so
            // whatever is held under it belongs to none: the keys of a sign-in typed with that name, those of an account
            // removed in Android's Settings that the accounts listener has not reached yet. Its first sync unlocks the
            // moved account's own from the stored session.
            forgetSessionAndKeys(desired)
            val newParent = Account(desired, ACCOUNT_TYPE)
            // On disk before the account is: should the app end before the old one is gone, the next start knows (finishBrokenRename).
            renameIsOver()
            prefsForHolds.edit().putString(SyncPreferences.KEY_RENAME_UNDER_WAY, "${oldParent.name}\n$desired").commit()
            if (!am.addAccountExplicitly(newParent, null, null)) {
                renameIsOver()
                SyncLog.w(TAG, "Parent rename: could not add $desired, leaving ${oldParent.name} in place")
                return false
            }
            added = newParent

            // Copy all known user-data fields. SecureStorage-encrypted values (mailbox_password)
            // round-trip cleanly because the keystore key is per-app, not per-account.
            for (key in PARENT_USER_DATA_KEYS) {
                am.getUserData(oldParent, key)?.let { am.setUserData(newParent, key, it) }
            }
            am.peekAuthToken(oldParent, AccountSessionManager.AUTH_TOKEN_TYPE)?.let {
                am.setAuthToken(newParent, AccountSessionManager.AUTH_TOKEN_TYPE, it)
            }

            // Room tables
            kotlinx.coroutines.runBlocking {
                val a = syncDatabase.contactSyncDao().renameAccount(oldParent.name, desired)
                val b = syncDatabase.calendarSyncDao().renameAccount(oldParent.name, desired)
                val c = syncDatabase.calendarEventSyncDao().renameAccount(oldParent.name, desired)
                SyncLog.i(TAG, "Parent rename: re-pointed Room rows (contact=$a, calendar=$b, events=$c)")
            }

            // CalendarContract.Calendars — events stay bound to their calendar via FK.
            // Noted first, as the app can end right after the move; not for one the provider refused (no calendar permission).
            prefsForHolds.edit().putBoolean(SyncPreferences.KEY_RENAME_CALENDARS_MOVED, true).commit()
            val calsUpdated = try { moveCalendars(oldParent.name, desired) } catch (e: Exception) {
                if (e !is IllegalStateException) prefsForHolds.edit().remove(SyncPreferences.KEY_RENAME_CALENDARS_MOVED).commit()
                throw e
            }
            SyncLog.i(TAG, "Parent rename: re-pointed $calsUpdated calendar(s)")

            // SharedPreferences: every key of the account, by its prefix, in one edit (renameAccountInPrefs).
            renameAccountInPrefs(oldParent.name, desired, moved = true)

            // The "sign in again" notification is posted under the account's name: whichever one is up (its reason moved
            // with the keys above) moves to the new name. Left under the old one, a sign-in or a clean sync took down a
            // notification that was not there and the old one stayed.
            val reason = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)
                .getString(SyncPreferences.reLoginReasonKey(desired), null)
                ?.let { name -> AuthFailReason.entries.firstOrNull { it.name == name } }
            if (reason != null && isReLoginNotificationShowing(this, oldParent.name)) {
                cancelReLoginNotification(this, oldParent.name)
                // Silent: the same notification moving to the new name, not a new one to alert about.
                notifyReLoginRequired(this, desired, reason, silent = true)
            }

            // Update the linked address-book account's parent-link user-data.
            am.getAccountsByType(ACCOUNT_TYPE_ADDRESS_BOOK)
                .filter { am.getUserData(it, SyncConstants.EXTRA_PARENT_ACCOUNT_NAME) == oldParent.name }
                .forEach { am.setUserData(it, SyncConstants.EXTRA_PARENT_ACCOUNT_NAME, desired) }

            // Carry calendar sync state to the new parent.
            val syncOn = ContentResolver.getSyncAutomatically(oldParent, SyncConstants.AUTHORITY_CALENDAR)
            ContentResolver.setIsSyncable(newParent, SyncConstants.AUTHORITY_CALENDAR, 1)
            ContentResolver.setSyncAutomatically(newParent, SyncConstants.AUTHORITY_CALENDAR, syncOn)
            // The preferences were renamed above, so this reads the account's own interval.
            SyncUtils.applyPeriodicSync(this, newParent, SyncConstants.AUTHORITY_CALENDAR, desired)

            am.removeAccountExplicitly(oldParent)
            renameIsOver()
            // The in-memory session map is keyed by name; drop the old key so the next
            // getSession() rebuilds from AccountManager under the new name. Once the old account is
            // gone, so no sync reads its session back in, and then its unlocked keys (2.2.10, B-120
            // review): the accounts listener dropped keys only with a session it still held, which
            // this had taken away, so they stayed in memory, unwiped, until the app ended. An account
            // renamed to the old name within half an hour found them fresh, skipped its own unlock,
            // and encrypted and signed its contact cards with the former account's user key.
            forgetSessionAndKeys(oldParent.name)
            // Work names derive from the account name, and once renameAccountInPrefs has moved the
            // keys, forgetRemovedAccounts can no longer find the old name: its watchdogs ran for ever
            // against an account that does not exist, and the new name had none until the next start.
            SyncWorker.cancelForAccount(this, oldParent.name, "contacts")
            SyncWorker.cancelForAccount(this, oldParent.name, "calendar")
            SyncScheduling.scheduleWorkers(this, desired)
            SyncLog.i(TAG, "Parent rename: ${oldParent.name} → $desired complete")
            true
        } catch (e: Exception) {
            SyncLog.e(TAG, "Parent rename failed for ${oldParent.name}", e)
            // The account it added goes again while the old one is there (2.2.11, review of B-127): left beside it, the next start
            // took the old one for a leftover of a rename that was done, and removed it with all its contacts and events.
            if (added != null && am.getAccountsByType(ACCOUNT_TYPE).any { it.name == oldParent.name }) undoRename(am, added, oldParent.name)
            false
        }
    }

    /** The app's KeyManager, through the Hilt entry point: the Application is not injected with it. */
    private fun keyManager(): me.proton.sync.crypto.KeyManager = dagger.hilt.android.EntryPointAccessors.fromApplication(
        this, me.proton.sync.backup.BackupDependenciesEntryPoint::class.java
    ).keyManager()

    /**
     * [accountName]'s session in memory, then its unlocked keys (SyncUtils.forgetKeys), dropped for a name that is no
     * account (2.2.10, B-120 review): the session first, as in every removal, so a sync waiting for the keys reads none and
     * makes none (SignedInUnlock). A failure to reach the keys is logged, never thrown: [renameParentAccount] has moved the
     * account by then and must not report the rename as failed.
     */
    private fun forgetSessionAndKeys(accountName: String) {
        accountSessionManager.removeSession(accountName)
        try {
            SyncUtils.forgetKeys(keyManager(), accountName)
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not drop the keys held under a renamed account's name: ${e.javaClass.simpleName}")
        }
    }

    /**
     * Drops per-account preferences and scheduled work for accounts that no longer exist.
     *
     * Only names this app owns are considered: the key convention is `<setting>_<accountName>`, so
     * a name is taken from the suffix of a key we recognise (SyncPreferences.ACCOUNT_SCOPED_PREFIXES)
     * and removed only when AccountManager no longer lists it under any reading of the key
     * (SyncPreferences.keysOfRemovedAccounts). Since 2.2.10 also a key whose account name comes before a calendar's or
     * a contact's id, when no account that exists can own it (SyncPreferences.idKeysOfRemovedAccounts), and the contacts'
     * collision prompts of the accounts that are gone (contacts.ContactConflictPrompts). Anything unrecognised is left
     * alone.
     */
    private fun forgetRemovedAccounts(activeNames: Set<String>) {
        // The contacts' collision prompts of every account that is gone (2.2.10, SH-1), whatever keys it left: ongoing,
        // one stayed up after its account was removed, and answered once the account was signed in again under the same
        // name, it gave that account the answer to its previous life's question. Their answers go below, with the keys
        // whose account name comes before a contact's id (SyncPreferences.idKeysOfRemovedAccounts).
        val prompts = me.proton.sync.contacts.ContactConflictPrompts.cancelForRemovedAccounts(this, activeNames)
        if (prompts > 0) SyncLog.i(TAG, "Took down $prompts contact collision prompt(s) of removed account(s)")
        try {
            val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)
            val removed = SyncPreferences.keysOfRemovedAccounts(prefs.all.keys, activeNames)
            // And the keys whose account name is followed by a calendar's or a contact's id (2.2.10), which a re-added
            // account of the same name took over: no prefix reads them, so they go by the names that exist.
            me.proton.sync.calendar.CalendarDownloads.of(this)?.apply {
                dropOthers(activeNames)
                dropOld()
            }
            val idKeys = SyncPreferences.idKeysOfRemovedAccounts(prefs.all.keys, activeNames)
            if (removed.isEmpty() && idKeys.isEmpty()) return
            val stale = LinkedHashSet(removed.values)
            val edit = prefs.edit()
            for (key in removed.keys) edit.remove(key)
            for (key in idKeys) edit.remove(key)
            // Read before the keys go, because the prompts are keyed by account name and event id and
            // there is nothing left to name them by afterwards.
            val strandedPrompts = stale.associateWith { EventConflictGuard.heldIds(this, it) }
            // The same for the new events held in shared calendars: their key goes with the account's prefixes.
            val strandedHolds = stale.associateWith { name ->
                me.proton.sync.calendar.NewEventHoldStore.snapshot(prefs, name).map { it.eventId }
            }
            edit.apply()
            for (name in stale) {
                SyncWorker.cancelForAccount(this, name, "contacts")
                SyncWorker.cancelForAccount(this, name, "calendar")
                // Its held server-to-local deletions, and their ongoing prompts, go with it. Not via
                // ACCOUNT_SCOPED_PREFIXES: "remote_del_pending_contacts_" is also a prefix of the
                // contacts-filter key, so the account name would be read as "filter_<name>" and the
                // wrong entry deleted.
                RemoteDeletionGuard.forgetAllHolds(this, name)
                // And its Keep answers, which a re-added account must not inherit (B-107).
                RemoteDeletionGuard.forgetAllKept(this, name)
                // And the collision holds. Re-adding the same address inherited them otherwise: events
                // held out of both directions by a question asked of the account's previous life, about
                // local rows that a re-add does not bring back.
                EventConflictGuard.forgetAll(this, name)
                for (protonEventId in strandedPrompts[name].orEmpty()) {
                    SyncNotificationHelper.cancelEventConflict(this, name, protonEventId)
                }
                for (eventId in strandedHolds[name].orEmpty()) {
                    SyncNotificationHelper.cancelNewEventHoldPrompt(this, name, eventId)
                }
                SyncNotificationHelper.cancelNewEventHoldSummary(this, name)
                SyncNotificationHelper.retainUnsureEmailPrompts(this, name, emptySet())
                // And the lasting notice of its refused contact deletions: their counts went with its prefixes.
                SyncNotificationHelper.cancelContactDeletionsRefused(this, name)
                // And that of the contacts its phone could not remove (B-018), whose counts went the same way.
                SyncNotificationHelper.cancelContactRemovalsFailed(this, name)
                // And that of its refused event deletions, and its older contacts notices, whose lists went the same way.
                SyncNotificationHelper.cancelEventDeletionsRefused(this, name)
                // And that of the events its calendar download gave up on (2.2.10, B-017), whose counts went the same way.
                SyncNotificationHelper.cancelEventDownloadsFailed(this, name)
                // And that of the events its phone could not remove (2.2.10, B-018), whose counts went the same way.
                SyncNotificationHelper.cancelEventRemovalsFailed(this, name)
                // And those of its contact edits and event uploads that did not reach Proton (2.2.10), the same way.
                SyncNotificationHelper.cancelContactEditsRefused(this, name)
                SyncNotificationHelper.cancelEventUploadsRefused(this, name)
                SyncNotificationHelper.cancelContactsRejected(this, name)
                SyncNotificationHelper.cancelContactsTooLarge(this, name)
                SyncNotificationHelper.cancelContactsUnread(this, name)
                // And its "sign in again" notification, which names an account that no longer exists.
                cancelReLoginNotification(this, name)
            }
            if (stale.isNotEmpty()) SyncLog.i(TAG, "Forgot settings and scheduled work for removed account(s): ${stale.joinToString()}")
            if (idKeys.isNotEmpty()) SyncLog.i(TAG, "Forgot ${idKeys.size} calendar or contact key(s) of removed account(s)")
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not clean up preferences for removed accounts: ${e.javaClass.simpleName}")
        }
    }

    /**
     * Moves every SharedPreferences key of the account [oldName] to [newName]: those its removal
     * reads as its own, by their prefix (SyncPreferences.renamedAccountKey). Since 2.2.10 (review
     * finding R7-ACC-REV-1) only those: every key with an `_<oldName>` token moved until then, the
     * keys of an account called "work_personal" or "my_work" with those of "work", and they were
     * deleted for good at the next start as the keys of no account. This app's accounts on the
     * phone are read here, so a key that one of them owns stays with it. [moved]: what the record of the rename says of them then.
     */
    private fun renameAccountInPrefs(oldName: String, newName: String, moved: Boolean) {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)
        val names = AccountManager.get(this).getAccountsByType(ACCOUNT_TYPE).map { it.name }
        // Never a device-wide key, nor another account's (SyncPreferences.DEVICE_WIDE_KEYS, renamedAccountKey).
        val moves = prefs.all.mapNotNull { (key, value) ->
            SyncPreferences.renamedAccountKey(key, oldName, newName, names)?.let { Triple(key, it, value) }
        }
        val edit = prefs.edit()
        // Every old key removed before any new one is written: in one edit the last change of a key wins, so a key moved
        // to the name another of the account's keys had (a calendar id that starts with the rest of the new name) is
        // never removed again by that key's own move, whatever order the keys come in.
        for ((key, _, _) in moves) edit.remove(key)
        for ((_, newKey, value) in moves) {
            when (value) {
                is String -> edit.putString(newKey, value)
                is Boolean -> edit.putBoolean(newKey, value)
                is Int -> edit.putInt(newKey, value)
                is Long -> edit.putLong(newKey, value)
                is Float -> edit.putFloat(newKey, value)
                is Set<*> -> @Suppress("UNCHECKED_CAST") edit.putStringSet(newKey, value as Set<String>)
            }
        }
        // In the same write, so a rename that breaks off knows whether to bring them back ([undoRename]).
        edit.putBoolean(SyncPreferences.KEY_RENAME_SETTINGS_MOVED, moved).commit()
        if (moves.isNotEmpty()) SyncLog.i(TAG, "Parent migration: renamed ${moves.size} pref key(s)")
    }

    /**
     * Migration: rename address-book accounts whose name differs from the one
     * they should have, which is the parent account's name. From v1.3.79
     * until v1.4.14 dropped it, they had an email-shaped name derived from `proton_username`, so
     * one Proton account showed up under two names in Android's account list.
     *
     * Safe to call on every startup — it's a no-op once accounts are already migrated.
     * Steps per stale ab-account:
     *  1. Add a new ab-account with the desired name (preserving parent-link user-data).
     *  2. UPDATE every group (2.2.11), RawContact + Settings row from the old account_name to the new one
     *     (CALLER_IS_SYNCADAPTER so the provider doesn't dirty-flag every contact).
     *  3. Copy sync settings (setIsSyncable / setSyncAutomatically / SyncUtils.applyPeriodicSync).
     *  4. Remove the old ab-account.
     */
    private fun migrateAddressBookAccountNames() {
        val am = AccountManager.get(this)
        // Again while a name another account's address book had is free now; each pass but one that ends it moves one for good.
        for (pass in 1..MAX_ADDRESS_BOOK_PASSES) if (!moveAddressBooks(am)) return
    }

    /** One pass of [migrateAddressBookAccountNames]; whether another may move more. */
    private fun moveAddressBooks(am: AccountManager): Boolean {
        var moved = false
        var failed = false
        var waiting: Pair<Account, String>? = null
        for (oldAb in am.getAccountsByType(ACCOUNT_TYPE_ADDRESS_BOOK)) {
            val parentName = am.getUserData(oldAb, SyncConstants.EXTRA_PARENT_ACCOUNT_NAME) ?: oldAb.name
            // Its account's name, which it takes; none for one without an account.
            val desired = am.getAccountsByType(ACCOUNT_TYPE).firstOrNull { it.name == parentName }?.name ?: continue
            if (desired == oldAb.name) continue  // already migrated
            if (SyncUtils.isAddressBookOfAnother(am, desired, parentName)) {
                // Two accounts took each other's names, or one the other's old one: that address book moves first (2.2.11, B-127).
                // Through 2.2.10 it was taken for this account's, and one of the two lost its contacts.
                SyncLog.i(TAG, "Address-book migration: $desired is another account's address book still; ${oldAb.name} waits for it")
                // Not one that has stepped aside already, in a pass that broke off: the other one moves then.
                if (!oldAb.name.endsWith(MOVING)) waiting = oldAb to parentName
                continue
            }
            if (moveAddressBook(am, oldAb, desired, parentName)) moved = true else failed = true
        }
        val (book, parentName) = waiting ?: return false
        if (moved) return true
        // Each waits for the other: one steps aside, and takes its name with the next pass.
        // Under a name no account of the user's goes by; its own address book of that name, from a step that broke off, takes the rest.
        val taken = am.getAccountsByType(ACCOUNT_TYPE).mapTo(HashSet()) { it.name }
        am.getAccountsByType(ACCOUNT_TYPE_ADDRESS_BOOK).filter { am.getUserData(it, SyncConstants.EXTRA_PARENT_ACCOUNT_NAME) != parentName }.mapTo(taken) { it.name }
        return !failed && moveAddressBook(am, book, generateSequence(book.name + MOVING) { it + MOVING }.first { it !in taken }, parentName)
    }

    /** Moves the address book [oldAb] of the account [parentName] with all it holds to the name [desired]; whether it did. Never throws. */
    private fun moveAddressBook(am: AccountManager, oldAb: Account, desired: String, parentName: String): Boolean {
        val newAb = Account(desired, ACCOUNT_TYPE_ADDRESS_BOOK)
        // There already from an earlier move that broke off: only an old one without contacts just goes (AddressBookMove).
        val there = am.getAccountsByType(ACCOUNT_TYPE_ADDRESS_BOOK).any { it.name == desired }
        when (me.proton.sync.account.AddressBookMove.next(there, rawContactsIn(oldAb))) {
            me.proton.sync.account.AddressBookMove.Step.WAIT -> {
                SyncLog.w(TAG, "Address-book migration: the contacts cannot be read; ${oldAb.name} keeps its name for now")
                return false
            }
            me.proton.sync.account.AddressBookMove.Step.REMOVE_OLD -> {
                SyncLog.i(TAG, "Address-book migration: target $desired already exists, removing legacy ${oldAb.name}")
                me.proton.sync.backup.AccountProvisioner.ensureContactsSettings(this, newAb, created = false, takeOverFrom = oldAb)
                val switched = try { if (ContentResolver.getSyncAutomatically(oldAb, SyncConstants.AUTHORITY_CONTACTS)) switchContactsOn(newAb, parentName); true } catch (e: Exception) { false }
                if (!switched) return false
                return try { am.removeAccountExplicitly(oldAb) } catch (e: Exception) { false }
            }
            me.proton.sync.account.AddressBookMove.Step.MOVE -> Unit
        }
        SyncLog.i(TAG, "Address-book migration: ${oldAb.name} → $desired")
        // The address book added here, until the contacts are in it.
        var fresh: Account? = null
        var groupsMoved = false
        try {
            if (!there) {
                val added = am.addAccountExplicitly(newAb, null, android.os.Bundle().apply {
                    putString(SyncConstants.EXTRA_PARENT_ACCOUNT_NAME, parentName)
                    putString(SyncConstants.EXTRA_PARENT_ACCOUNT_TYPE, ACCOUNT_TYPE)
                })
                if (!added) {
                    SyncLog.w(TAG, "Address-book migration: could not add $desired, leaving ${oldAb.name} in place")
                    return false
                }
                fresh = newAb
            }

            // The old address book's Settings row, read before its contacts move: the user's choice of "All other
            // contacts", carried to the new name below (B-108). Through 2.2.7 the new row ticked it on again after
            // every rename of the account (the card's Display name).
            val oldSettings = try {
                me.proton.sync.backup.AccountProvisioner.readContactsSettings(this, oldAb)
            } catch (e: Exception) {
                SyncLog.w(TAG, "Address-book migration: could not read the contacts settings of ${oldAb.name}: ${e.javaClass.simpleName}")
                null
            }

            // The groups first: without them the contacts would be in none.
            // Noted before the call: one that gives no answer may have moved them.
            groupsMoved = true
            val groups = moveGroups(oldAb, desired)
            // Move RawContacts + Data rows from the old account_name to the new one.
            val rawUri = android.provider.ContactsContract.RawContacts.CONTENT_URI.buildUpon()
                .appendQueryParameter(android.provider.ContactsContract.CALLER_IS_SYNCADAPTER, "true")
                .appendQueryParameter(android.provider.ContactsContract.RawContacts.ACCOUNT_NAME, oldAb.name)
                .appendQueryParameter(android.provider.ContactsContract.RawContacts.ACCOUNT_TYPE, ACCOUNT_TYPE_ADDRESS_BOOK)
                .build()
            val rawValues = android.content.ContentValues().apply {
                put(android.provider.ContactsContract.RawContacts.ACCOUNT_NAME, desired)
            }
            val updated = contentResolver.update(
                rawUri, rawValues,
                "${android.provider.ContactsContract.RawContacts.ACCOUNT_NAME} = ? AND " +
                    "${android.provider.ContactsContract.RawContacts.ACCOUNT_TYPE} = ?",
                arrayOf(oldAb.name, ACCOUNT_TYPE_ADDRESS_BOOK)
            )
            // Everything that must not be lost is there: a failure from here on leaves both, and the next start finishes.
            fresh = null
            groupsMoved = false
            if (there) joinTwinGroups(newAb)
            SyncLog.i(TAG, "Address-book migration: re-pointed $updated raw contact(s) and $groups group(s)")

            // Android removes with it whatever is still in it: an update answers -1, and throws nothing, where the provider ended in it.
            if (rawContactsIn(oldAb) != 0) {
                SyncLog.w(TAG, "Address-book migration: ${oldAb.name} is not empty, or could not be read; it stays, and the next start moves the rest")
                return false
            }

            // Move ContactsContract.Settings row, with the old row's values (the defaults where it had none).
            me.proton.sync.backup.AccountProvisioner.writeContactsSettings(
                this, newAb, oldSettings ?: me.proton.sync.backup.AccountProvisioner.ContactsSettingsRow.DEFAULT
            )
            contentResolver.delete(
                android.provider.ContactsContract.Settings.CONTENT_URI.buildUpon()
                    .appendQueryParameter(android.provider.ContactsContract.CALLER_IS_SYNCADAPTER, "true")
                    .build(),
                "${android.provider.ContactsContract.Settings.ACCOUNT_NAME} = ? AND " +
                    "${android.provider.ContactsContract.Settings.ACCOUNT_TYPE} = ?",
                arrayOf(oldAb.name, ACCOUNT_TYPE_ADDRESS_BOOK)
            )

            // Copy sync settings.
            val syncOn = ContentResolver.getSyncAutomatically(oldAb, SyncConstants.AUTHORITY_CONTACTS)
            ContentResolver.setIsSyncable(newAb, SyncConstants.AUTHORITY_CONTACTS, 1)
            ContentResolver.setSyncAutomatically(newAb, SyncConstants.AUTHORITY_CONTACTS, syncOn)
            SyncUtils.applyPeriodicSync(this, newAb, SyncConstants.AUTHORITY_CONTACTS, parentName)

            am.removeAccountExplicitly(oldAb)
            SyncLog.i(TAG, "Address-book migration: ${oldAb.name} → $desired complete")
            return true
        } catch (e: Exception) {
            SyncLog.e(TAG, "Address-book migration failed for ${oldAb.name}", e)
            // Without the contacts still: it goes again, with the groups back in the old one. Where they do not go back both stay,
            // and the next start moves the rest.
            val back = !groupsMoved || try { moveGroups(newAb, oldAb.name); true } catch (_: Exception) { false }
            if (back) fresh?.let { am.removeAccountExplicitly(it) }
            return false
        }
    }

    /**
     * Two address books of one account came together in [book]: of two groups for the same label of Proton's the later one goes, and
     * its contacts are in the first. Both left, one of them would keep a contact taken out of the group on Proton. Never throws.
     */
    private fun joinTwinGroups(book: Account) = try {
        val groups = android.provider.ContactsContract.Groups.CONTENT_URI
        val first = HashMap<String, Long>()
        val twins = ArrayList<Pair<Long, Long>>()
        contentResolver.query(
            groups, arrayOf(android.provider.ContactsContract.Groups._ID, android.provider.ContactsContract.Groups.SOURCE_ID),
            "${android.provider.ContactsContract.Groups.ACCOUNT_NAME} = ? AND ${android.provider.ContactsContract.Groups.ACCOUNT_TYPE} = ? AND " +
                "${android.provider.ContactsContract.Groups.DELETED} = 0",
            arrayOf(book.name, book.type), "${android.provider.ContactsContract.Groups._ID} ASC"
        )?.use { c -> while (c.moveToNext()) c.getString(1)?.takeIf { it.isNotEmpty() }?.let { label -> first.putIfAbsent(label, c.getLong(0))?.let { twins += c.getLong(0) to it } } }
        for ((twin, kept) in twins) {
            contentResolver.update(
                SyncUtils.asCallerSyncAdapter(android.provider.ContactsContract.Data.CONTENT_URI, book),
                android.content.ContentValues().apply { put(android.provider.ContactsContract.CommonDataKinds.GroupMembership.GROUP_ROW_ID, kept) },
                "${android.provider.ContactsContract.Data.MIMETYPE} = ? AND ${android.provider.ContactsContract.CommonDataKinds.GroupMembership.GROUP_ROW_ID} = ?",
                arrayOf(android.provider.ContactsContract.CommonDataKinds.GroupMembership.CONTENT_ITEM_TYPE, twin.toString())
            )
            contentResolver.delete(SyncUtils.asCallerSyncAdapter(groups, book), "${android.provider.ContactsContract.Groups._ID} = ?", arrayOf(twin.toString()))
        }
    } catch (e: Exception) {
        SyncLog.w(TAG, "Address-book migration: groups for the same label of ${book.name} could not be joined (${e.javaClass.simpleName})")
    }

    /** Contacts sync of the address book [account] on, at the interval of its account [parentName]. */
    private fun switchContactsOn(account: Account, parentName: String) {
        ContentResolver.setIsSyncable(account, SyncConstants.AUTHORITY_CONTACTS, 1)
        ContentResolver.setSyncAutomatically(account, SyncConstants.AUTHORITY_CONTACTS, true)
        SyncUtils.applyPeriodicSync(this, account, SyncConstants.AUTHORITY_CONTACTS, parentName)
    }

    /**
     * The contact groups of the address book [from], under the name [to]. Left behind, as through 2.2.10, they went with the old
     * account: the contacts were in no group on the phone after every rename, and the next edit of one took it out of its groups on
     * Proton (2.2.11; ContactsSyncAdapter.giveBackGroups for the accounts renamed before).
     */
    private fun moveGroups(from: Account, to: String): Int = contentResolver.update(
        SyncUtils.asCallerSyncAdapter(android.provider.ContactsContract.Groups.CONTENT_URI, from),
        android.content.ContentValues().apply { put(android.provider.ContactsContract.Groups.ACCOUNT_NAME, to) },
        "${android.provider.ContactsContract.Groups.ACCOUNT_NAME} = ? AND ${android.provider.ContactsContract.Groups.ACCOUNT_TYPE} = ?",
        arrayOf(from.name, from.type)
    ).also { check(it >= 0) { "no answer" } }

    /** How many raw contacts the address book [account] holds, deleted ones waiting for their upload too; null when not readable. */
    private fun rawContactsIn(account: Account): Int? = try {
        contentResolver.query(
            android.provider.ContactsContract.RawContacts.CONTENT_URI, arrayOf(android.provider.ContactsContract.RawContacts._ID),
            "${android.provider.ContactsContract.RawContacts.ACCOUNT_NAME} = ? AND ${android.provider.ContactsContract.RawContacts.ACCOUNT_TYPE} = ?",
            arrayOf(account.name, account.type), null
        )?.use { it.count }
    } catch (e: Exception) {
        null
    }

    /**
     * Cancel all WorkManager periodic jobs and Android sync-framework periodic
     * schedules when the subscription goes inactive, and re-arm them when it
     * becomes active again. Avoids waking the device for work the sync adapters
     * will only immediately skip.
     *
     * An activation within a running process, or after a start with no open gate, also requests
     * one catch-up sync (SyncScheduling.requestCatchUpSyncs): syncs the gate dropped meanwhile,
     * such as the setup chooser's first sync or a restore's, are not replayed otherwise, and a
     * restored or newly signed-in account sat empty until its first scheduled sync. A plain start
     * of an active install only re-arms. SyncScheduling.Tracker decides which is which.
     *
     * The user's `setSyncAutomatically` on/off preference is intentionally left
     * alone: we only remove the *periodic* portion, so when the subscription
     * is renewed the user's toggle state is preserved.
     */
    private fun observeSubscriptionForScheduling() {
        // Read here, on the calling thread, before connect() can change the state: the cached
        // verdict is what separates a plain start from one where the gate was closed.
        val tracker = SyncScheduling.Tracker(activeAtStart = subscriptionManager.isSyncAllowed())
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            subscriptionManager.state.collect { state ->
                when (val action = tracker.next(state)) {
                    SyncScheduling.Action.ARM, SyncScheduling.Action.ARM_AND_CATCH_UP -> {
                        SyncLog.i(TAG, "Subscription active - arming sync schedules")
                        SyncScheduling.armAll(this@ProtonSyncApp)
                        if (action == SyncScheduling.Action.ARM_AND_CATCH_UP) {
                            SyncScheduling.requestCatchUpSyncs(this@ProtonSyncApp)
                        }
                    }
                    SyncScheduling.Action.DISARM -> {
                        SyncLog.i(TAG, "Subscription inactive - cancelling sync schedules")
                        SyncScheduling.disarmAll(this@ProtonSyncApp)
                    }
                    SyncScheduling.Action.NONE -> {}
                }
            }
        }
    }



    /**
     * One line on where event times come from: the tz data version java.time reads on this phone (ICU's,
     * see TimeZoneRuleSource.phoneTzdataVersion), whether it looks stuck (TzDataFreshness), and the
     * "Update time zones online" switch. Pure reads, no network.
     */
    private fun logTimeZoneSource() {
        try {
            val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)
            val version = me.proton.sync.calendar.TimeZoneRuleSource.phoneTzdataVersion()
            val outdated = me.proton.sync.calendar.TzDataFreshness.isOutdated(
                version, java.time.Year.now().value
            )
            val online = me.proton.sync.calendar.TimeZoneRuleSource.isOnlineEnabled(prefs)
            SyncLog.i(
                TAG,
                "Time zone data on this phone: ${version ?: "unknown"} (outdated: ${if (outdated) "yes" else "no"}); " +
                    "online time zone updates (tzurl.org): ${if (online) "on" else "off"}"
            )
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not read the time zone setup: ${e.message}")
        }
    }

    /**
     * Record which crypto backends actually loaded, so a field log says unambiguously what did the
     * work. The GopenPGP bridge is a native library: a packaging or minification mistake shows up
     * as UnsatisfiedLinkError at runtime rather than a build failure, so failing to load must be
     * visible rather than silent.
     *
     * NOT swallowed any more. GopenPGP is now the only OpenPGP implementation in the app, so a
     * bridge that fails to load means nothing can be decrypted at all — logging that as an error
     * and carrying on is the honest behaviour, and this line is the first thing to read in a
     * field report.
     */
    private fun logCryptoBackends() {
        try {
            SyncLog.i(TAG, "Crypto backends: ${bridge.Bridge.version()} (OpenPGP), BouncyCastle provider (JCA/TLS only)")
        } catch (e: Throwable) {
            SyncLog.e(TAG, "GopenPGP bridge failed to load - NOTHING can be decrypted: ${e.javaClass.simpleName}: ${e.message}", e)
        }
    }

    /**
     * Logs the app's content providers Android holds without their authorities (B-096). Android starts an app's
     * providers with its process only under their authorities, so such a provider does not start with the app:
     * androidx.startup's initializers are skipped (WorkManager no longer depends on them, [workManagerConfiguration]).
     * Sharing the debug log fails too: its FileProvider reads its paths from the entry Android still holds under the
     * authority, an earlier install's, with that install's resource ids (DebugLog.NeedsPhoneRestart). A phone gets there
     * when Android kept an earlier install's entries for the same authorities: it lets the new install go ahead, as the
     * entries name the same app, and holds its providers without them. Restarting the phone clears this; reinstalling
     * the app does not. On the background thread of [onCreate]: a PackageManager call.
     */
    private fun logUnregisteredProviders() {
        val unregistered = unregisteredAppProviders(this)
        when {
            unregistered == null -> SyncLog.w(TAG, "Could not read the app's providers")
            unregistered.isNotEmpty() -> SyncLog.w(
                TAG,
                "Android holds ${unregistered.joinToString()} of this app without an authority, so they do not start " +
                    "with the app: restarting the phone clears this"
            )
        }
    }

    /**
     * Puts every setting a settings backup carries back into the type its readers ask for
     * ([me.proton.sync.backup.BackupSettings.repairStoredTypes]). Returns the line to log, naming keys only
     * and never a value, or null when nothing was wrong. Never throws: a failed check leaves start-up as it
     * was before the check existed.
     */
    private fun repairSettingTypes(): String? = try {
        val repair = me.proton.sync.backup.BackupSettings.repairStoredTypes(
            androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)
        )
        if (repair.isEmpty) {
            null
        } else {
            "Settings stored with the wrong type, repaired before use:" + listOfNotNull(
                repair.converted.takeIf { it.isNotEmpty() }?.let { " converted ${it.joinToString()}" },
                repair.assumed.takeIf { it.isNotEmpty() }?.let { " unreadable, set to their safe value: ${it.joinToString()}" },
                repair.removed.takeIf { it.isNotEmpty() }?.let { " removed, so their defaults apply: ${it.joinToString()}" },
            ).joinToString(";")
        }
    } catch (e: Exception) {
        "Could not check the types of the stored settings: ${e.javaClass.simpleName}"
    }

    private fun applyVerboseLoggingPref() {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)
        val enabled = prefs.getBoolean(
            SyncPreferences.KEY_VERBOSE_LOGGING,
            SyncPreferences.DEFAULT_VERBOSE_LOGGING
        )
        SyncLog.setVerboseEnabled(enabled)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val authChannel = NotificationChannel(
                CHANNEL_AUTH,
                getString(R.string.notification_channel_auth),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = getString(R.string.notification_channel_auth_description)
            }
            val conflictChannel = NotificationChannel(
                CHANNEL_CONFLICT,
                getString(R.string.notification_channel_conflict),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = getString(R.string.notification_channel_conflict_description)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(authChannel)
            nm?.createNotificationChannel(conflictChannel)
        }
    }

    /**
     * Why are we asking the user to re-authenticate? Picks the appropriate notification
     * copy (token vs. decryption failure) and lets the user understand the difference.
     *
     *  - [SESSION_EXPIRED]: refresh token rejected, 401/403, account moved server-side.
     *    Re-entering the same login password will work.
     *  - [KEYS_LOCKED]: SRP login still works but the key passphrase is wrong (mailbox
     *    password rotated, account converted to two-password mode). The user may need
     *    to enter their *mailbox* password, not just their login password.
     *  - [VERIFICATION_REQUIRED]: Proton asks for a human verification (Code 9001) on every request of the
     *    account; the sign-in screen answers it, the sync cannot (since 2.2.4).
     *
     * Declared at outer-class level (not inside the companion) so external callers can
     * reference it as `ProtonSyncApp.AuthFailReason.X` — Kotlin does not surface nested
     * types declared inside a companion object via the outer class name.
     */
    enum class AuthFailReason { SESSION_EXPIRED, KEYS_LOCKED, VERIFICATION_REQUIRED }

    companion object {
        const val TAG = "ProtonSync"

        /** Directory the first v1.9.4 build wrote logs into unconditionally; deleted on start. */
        private const val LEGACY_LOG_DIR = "diaglog"
        const val ACCOUNT_TYPE = "me.proton.sync"
        /** More than any phone has Proton accounts. */
        private const val MAX_ADDRESS_BOOK_PASSES = 20
        /** The end of the name of an address book that made room for another one ([moveAddressBooks]). */
        private const val MOVING = " (moving)"
        const val ACCOUNT_TYPE_ADDRESS_BOOK = "me.proton.sync.address_book"
        const val BASE_URL = "https://mail-api.proton.me/"
        const val APP_VERSION = "Other"
        const val CHANNEL_AUTH = "proton_sync_auth"
        const val CHANNEL_CONFLICT = "proton_sync_conflict"
        private const val NOTIFICATION_ID_AUTH = 9001

        /** All AccountManager user-data keys we set on the parent Proton account. Used by
         *  [migrateParentAccountNames] to copy state from the legacy-named account to the
         *  email-shaped one before deleting the old. Add to this list if you introduce a
         *  new setUserData call on a parent ACCOUNT_TYPE account. */
        private val PARENT_USER_DATA_KEYS = arrayOf(
            "proton_username",
            "alias",
            "refresh_token",
            "uid",
            "key_salt",
            "enc_private_key",
            "mailbox_password",
            "password_mode"
        )

        /**
         * Takes [notifyReLoginRequired]'s notification for [accountName] down: after a re-authentication, after a clean
         * sync once Proton no longer asks for a human verification (SyncUtils.savePostSyncResult), and in the debug
         * verification-probe fixture.
         */
        /** True while [notifyReLoginRequired]'s notification for [accountName] is up (whatever its reason). */
        fun isReLoginNotificationShowing(context: Context, accountName: String): Boolean = try {
            val id = NOTIFICATION_ID_AUTH + accountName.hashCode()
            context.getSystemService(NotificationManager::class.java)?.activeNotifications?.any { it.id == id } == true
        } catch (_: Exception) {
            false
        }

        fun cancelReLoginNotification(context: Context, accountName: String) {
            androidx.preference.PreferenceManager.getDefaultSharedPreferences(context).edit()
                .remove(SyncPreferences.reLoginReasonKey(accountName))
                .remove(SyncPreferences.verificationPostedAtKey(accountName))
                .remove(SyncPreferences.reLoginPostedAtKey(accountName))
                .apply()
            try {
                context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID_AUTH + accountName.hashCode())
            } catch (_: Exception) {
            }
        }

        fun notifyReLoginRequired(
            context: Context,
            accountName: String,
            reason: AuthFailReason = AuthFailReason.SESSION_EXPIRED,
            silent: Boolean = false,
        ) {
            val intent = Intent(context, LoginActivity::class.java).apply {
                putExtra(LoginActivity.EXTRA_ACCOUNT_NAME, accountName)
                // Not EXTRA_ADD_ACCOUNT: this notification names an account that already exists
                // and has merely been signed out. Saying "add" sent the user through new-account
                // setup, display-name prompt and all.
                putExtra(SyncConstants.EXTRA_REAUTH, true)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                context, accountName.hashCode(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val (titleRes, messageRes) = when (reason) {
                AuthFailReason.SESSION_EXPIRED ->
                    R.string.notification_auth_title to R.string.notification_auth_message
                AuthFailReason.KEYS_LOCKED ->
                    R.string.notification_decrypt_failed_title to R.string.notification_decrypt_failed_message
                // Proton asks for a human verification (Code 9001) on every request of the account; the sign-in screen
                // this notification opens answers it.
                AuthFailReason.VERIFICATION_REQUIRED ->
                    R.string.notification_verification_title to R.string.notification_verification_message
            }

            // Remembered while it is up, so a rename posts the same one under the new name; and when a verification one
            // was posted, so it is not posted again too soon once it has gone (SyncUtils.shouldPostVerificationNotice).
            androidx.preference.PreferenceManager.getDefaultSharedPreferences(context).edit().apply {
                putString(SyncPreferences.reLoginReasonKey(accountName), reason.name)
                putLong(SyncPreferences.reLoginPostedAtKey(accountName), System.currentTimeMillis())
                if (reason == AuthFailReason.VERIFICATION_REQUIRED) {
                    putLong(SyncPreferences.verificationPostedAtKey(accountName), System.currentTimeMillis())
                }
            }.apply()

            // The expanded notification shows the whole message: without a style Android cuts it after two lines, and
            // with an address in it that cut the instruction off in every language, English included.
            val message = context.getString(messageRes, accountName)
            val notification = NotificationCompat.Builder(context, CHANNEL_AUTH)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle(context.getString(titleRes))
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                // A repeat (each failed sync until the user signs in) updates the notification still up without
                // another sound or heads-up; one the user swiped away alerts again.
                .setOnlyAlertOnce(true)
                .setSilent(silent)
                .build()

            try {
                val nm = context.getSystemService(NotificationManager::class.java)
                nm?.notify(NOTIFICATION_ID_AUTH + accountName.hashCode(), notification)
            } catch (e: SecurityException) {
                SyncLog.w(TAG, "Cannot post notification (permission denied): ${e.message}")
            }
        }
    }
}

/**
 * The short class names of the app's providers ([providers]: class name to authority) that Android holds without an
 * authority and so does not start with the app (B-096, ProtonSyncApp.logUnregisteredProviders).
 */
internal fun unregisteredProviders(providers: List<Pair<String, String?>>): List<String> =
    providers.filter { it.second.isNullOrEmpty() }.map { it.first.substringAfterLast('.') }

/**
 * [unregisteredProviders] for this app as Android holds it now (B-096); null when PackageManager could not be read. One
 * PackageManager call: off the main thread.
 */
internal fun unregisteredAppProviders(context: Context): List<String>? = try {
    unregisteredProviders(
        context.packageManager.getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_PROVIDERS)
            .providers.orEmpty().map { it.name to it.authority }
    )
} catch (_: Exception) {
    null
}
