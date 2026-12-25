package me.proton.sync.backup

import android.accounts.AccountManager
import android.content.Context
import androidx.preference.PreferenceManager
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.proton.sync.ProtonSyncApp
import me.proton.sync.SyncLog
import me.proton.sync.SyncPreferences
import me.proton.sync.SyncUtils
import me.proton.sync.account.AccountSessionManager
import me.proton.sync.api.ProtonApiClient
import me.proton.sync.crypto.CalendarDecryptor
import me.proton.sync.crypto.ContactDecryptor
import me.proton.sync.crypto.KeyManager
import me.proton.sync.crypto.SecureStorage

/**
 * Orchestrates a full backup run: for every Proton account, pull authoritative
 * calendars + contacts from the server ([CalendarBackupBuilder] / [ContactsBackupBuilder]),
 * apply the emptiness guard, then write to the user's SAF folder — either as loose
 * `.ics`/`.vcf` files in a timestamped run folder, or, when encryption is on, as a
 * single gpg-compatible `proton-backup-<ts>.gpg` archive.
 *
 * Every run is its own timestamped unit, so a new (even partial) run never overwrites
 * a previous good one; retention pruning keeps the most recent N. Reads from Proton —
 * never the phone's providers — so a glitched local copy can't poison the backup.
 * Until it is known what the run is called, its files wait in the app's cache ([BackupSpool]), not in memory.
 *
 * Runs regardless of subscription state: it's the user's data, never withheld.
 */
class BackupDataExporter(
    private val context: Context,
    private val apiClient: ProtonApiClient,
    private val calendarDecryptor: CalendarDecryptor,
    private val contactDecryptor: ContactDecryptor,
    private val sessionManager: AccountSessionManager,
    private val keyManager: KeyManager,
) {
    sealed class Result {
        data class Success(
            val accounts: Int, val calendars: Int, val events: Int, val contacts: Int,
            val encrypted: Boolean, val incomplete: Boolean, val missing: BackupMissing? = null
        ) : Result()
        /** Not whole for a reason that passes ([BackupPatience.leftSomething], or a full phone: [BackupSpool.Failed]) while another try follows ([runBackup]): nothing was written. */
        object TryAgain : Result()
        /** Source came back empty while a prior run had data — kept the good backup, wrote nothing. */
        object SkippedEmptyGuard : Result()
        object NoFolder : Result()
        /** A run that wrote nothing, for a [reason] the app words in its language when shown (BackupFailure). */
        data class Failure(val reason: BackupFailure) : Result()
    }

    /** A run either produced a [Result] or threw. Both have to be reported and recorded. */
    sealed class Outcome {
        data class Ran(val result: Result) : Outcome()
        data class Threw(val error: Throwable) : Outcome()
    }

    /**
     * Which kind of run [record]s a result, as its log line names it, under the tag of the side that started it (the
     * line "Manual backup started" is the Backups screen's).
     */
    internal enum class Trigger(val tag: String, private val label: String) {
        /** "Back up now" on the Backups screen, through [startRecorded]. */
        MANUAL("BackupSettings", "Manual"),

        /** The schedule (BackupScheduleWorker.runScheduled), and the backup-scheduled debug verb, which runs it. */
        SCHEDULED("BackupWorker", "Scheduled");

        /** The line a run logs once its result is recorded: [recorded] as stored, in no language ([BackupResultLines.encode]). */
        fun finishedLine(recorded: BackupResultLines.Recorded): String =
            "$label backup finished: ${BackupResultLines.encode(recorded)}"
    }

    /**
     * @param runTimestampLabel sortable label like `2026-06-03T031205` (caller supplies the clock).
     * @param attempt how many tries came before this one, where the caller tries again on its own (the schedule, 2.2.12): one that lost something to the
     * network writes nothing before [QUIET_TRIES], one that only lacks items Proton's servers never deliver is tried once more.
     * @param patientForMs how long failed requests are asked again ([BackupPatience]); @param stopped whether WorkManager stopped the run, which then ends with
     * a CancellationException before its next request, or before it writes.
     */
    suspend fun runBackup(
        runTimestampLabel: String,
        attempt: Int = QUIET_TRIES,
        patientForMs: Long = Long.MAX_VALUE,
        stopped: () -> Boolean = { false },
    ): Result =
        // Serialize the whole run so a manual "Back up now" and a scheduled run can't race on
        // the same folder / prefs. The Mutex is a companion-object singleton, shared across the
        // per-call instances that BackupDataExporter.from() creates.
        runMutex.withLock {
            val patience = BackupPatience(endsAfterMs = patientForMs, stopped = stopped, lastTry = attempt >= QUIET_TRIES)
            try {
                BackupSpool(context).use { spool -> runBackupLocked(runTimestampLabel, attempt, patience, spool) }
            } catch (e: BackupSpool.Failed) {
                SyncLog.e(TAG, "The backup could not be put together in the app's own storage; no backup written", e)
                // Space comes and goes, so the schedule tries again by itself, as after a failure of the network.
                if (attempt >= QUIET_TRIES) Result.Failure(BackupFailure.PHONE_FULL) else Result.TryAgain
            }
        }

    private suspend fun runBackupLocked(runTimestampLabel: String, attempt: Int, patience: BackupPatience, spool: BackupSpool): Result {
        patience.goOn() // stopped while it waited for another run
        if (!SafBackupStorage.hasValidPermission(context)) return Result.NoFolder

        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val includeCalendars = prefs.getBoolean(SyncPreferences.KEY_BACKUP_INCLUDE_CALENDARS, true)
        val includeContacts = prefs.getBoolean(SyncPreferences.KEY_BACKUP_INCLUDE_CONTACTS, true)

        val accounts = AccountManager.get(context).getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE)
        if (accounts.isEmpty()) return Result.Failure(BackupFailure.NO_ACCOUNTS)
        // With both boxes unticked (the screen lets the user, and a settings import can) a run used to unlock every
        // account's keys, fetch nothing and then report the emptiness guard's "the source returned no data", or that
        // there was nothing to back up: it says what happened instead, before anything is asked of Proton.
        if (!includeCalendars && !includeContacts) return Result.Failure(BackupFailure.NOTHING_SELECTED)

        // No network at all (flight mode): said at once, rather than after two minutes of trying (2.2.12).
        if (!hasNetwork()) {
            SyncLog.w(TAG, "The phone has no network; nothing backed up")
            return if (attempt >= QUIET_TRIES) Result.Failure(BackupFailure.NOTHING_READ) else Result.TryAgain
        }

        val calBuilder = CalendarBackupBuilder(apiClient, calendarDecryptor, keyManager::hasAddressKeys, keyManager::getAddressEmails, keyManager::calendarKeyRefused, SyncUtils::keysIncomplete, patience)
        val conBuilder = ContactsBackupBuilder(apiClient, contactDecryptor, patience)

        // Relative path within the run ("<account>/<file>") → content, in the app's cache until the run is known to be written.
        val files = LinkedHashMap<String, BackupPart>()
        var totalEvents = 0
        var totalContacts = 0
        var totalCalendars = 0

        var incomplete = false
        var missingCalendars = 0
        var missingEvents = 0
        var missingContacts = 0
        // Something whose size nobody knows is missing too, a list or a whole account: the counts alone would make little of it.
        var unknownMissing = false
        val usedFolders = HashSet<String>()
        for (account in accounts) {
            // Two names that differ only in what a file name cannot hold get a folder each: one's contacts replaced the other's (2.2.12).
            var acctDir = safeFileName(account.name)
            var n = 2
            while (!usedFolders.add(acctDir.lowercase())) acctDir = "${safeFileName(account.name)}-${n++}"

            // Unlock this account's keys exactly like the sync preflight does: both kinds. Proton encrypts and signs
            // contact cards with the primary user key (WebClients useSaveVCardContact.tsx), and wraps the calendar
            // passphrases to the address keys (corrected in 2.2.10, review finding ACC-6: this said contact cards were
            // address-key data, as SrpAuthHandler did until B-120). Without the unlock either kind fails to decrypt.
            try {
                unlockPatiently(account, patience)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                SyncLog.w(TAG, "Backup INCOMPLETE: keys not unlocked for ${account.name} (${e.javaClass.simpleName}); skipping account")
                incomplete = true
                unknownMissing = true
                continue
            }

            // Each builder is wrapped on its own. A builder that throws used to abort the entire
            // run before a single byte reached disk, so a contact the vCard writer rejected cost
            // the user their CALENDARS as well, and every other account with them. A backup is the
            // one thing that has to degrade rather than fail: whatever can be written, is, and the
            // run is flagged incomplete so nobody mistakes a partial for a whole one.
            if (includeCalendars) {
                val calResult = try {
                    calBuilder.buildAll(account.name, spool)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: BackupSpool.Failed) {
                    throw e
                } catch (e: Exception) {
                    SyncLog.e(TAG, "Backup INCOMPLETE: calendars failed for ${account.name}", e)
                    incomplete = true
                    unknownMissing = true
                    null
                }
                if (calResult != null) {
                    if (calResult.fetchFailed || calResult.skippedCalendars > 0 || calResult.failedEvents > 0) {
                        incomplete = true
                    }
                    if (calResult.fetchFailed) unknownMissing = true
                    missingCalendars += calResult.skippedCalendars
                    missingEvents += calResult.failedEvents
                    val usedNames = HashSet<String>()
                    for (c in calResult.calendars) {
                        var fn = c.fileBaseName
                        var i = 2
                        while (!usedNames.add(fn)) { fn = "${c.fileBaseName}-$i"; i++ }
                        files["$acctDir/$fn.ics"] = c.ics
                        totalEvents += c.eventCount
                        totalCalendars++
                    }
                }
            }
            if (includeContacts) {
                val part = spool.part()
                val vcf = try {
                    conBuilder.buildVcf(account.name, part)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: BackupSpool.Failed) {
                    throw e
                } catch (e: Exception) {
                    SyncLog.e(TAG, "Backup INCOMPLETE: contacts failed for ${account.name}", e)
                    incomplete = true
                    unknownMissing = true
                    null
                }
                if (vcf != null) {
                    if (vcf.fetchFailed || vcf.count < vcf.attempted) incomplete = true
                    if (vcf.fetchFailed) unknownMissing = true
                    missingContacts += (vcf.attempted - vcf.count).coerceAtLeast(0)
                    if (vcf.count > 0) {
                        files["$acctDir/contacts.vcf"] = part
                        totalContacts += vcf.count
                    }
                }
            }
        }

        // A list or a whole calendar that Proton does not deliver is an outage of its servers, not one item it never delivers.
        // The schedule tries again by itself, and only its last try leaves an incomplete backup, and the user a notice (2.2.12).
        if (incomplete && patience.leftSomething && attempt < (if (patience.leftToNetwork || unknownMissing || missingCalendars > 0) QUIET_TRIES else 1)) {
            SyncLog.w(TAG, "Backup not whole for now ($missingCalendars calendar(s), $missingEvents event(s), $missingContacts contact(s) missing or a list unread); nothing written, it is tried again")
            return Result.TryAgain
        }

        // Nothing at all, and not because there is nothing: said as that, not as an empty answer (2.2.12), and no file. The last good backup stays.
        if (totalEvents + totalContacts == 0 && incomplete) return Result.Failure(BackupFailure.NOTHING_READ)

        // Emptiness guard: never let a transient all-empty fetch stand in for a real backup.
        val totalItems = totalEvents + totalContacts
        val lastTotal = prefs.getInt(SyncPreferences.KEY_BACKUP_LAST_TOTAL, 0)
        if (totalItems == 0 && lastTotal > 0) {
            SyncLog.w(TAG, "Emptiness guard: fetched 0 items but a prior run had $lastTotal - keeping last good backup")
            return Result.SkippedEmptyGuard
        }
        if (files.isEmpty()) return Result.Failure(BackupFailure.NOTHING_FOUND)

        // The last look before writing: a run cut off or stopped by now is followed by another one.
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        patience.goOn()
        val runName = "${SafBackupStorage.RUN_PREFIX}$runTimestampLabel" + if (incomplete) SafBackupStorage.INCOMPLETE_SUFFIX else ""
        // A run whose app ended while it wrote left half a backup under a complete one's name.
        prefs.getString(SyncPreferences.KEY_BACKUP_WRITING, null)?.let { SafBackupStorage.markIncomplete(context, it) }
        // As the switch stands now: the screen can be used while the backup is read.
        val encrypt = prefs.getBoolean(SyncPreferences.KEY_BACKUP_ENCRYPTION_ENABLED, false)
        val written = if (encrypt) {
            val hasStoredPassphrase = prefs.getString(SyncPreferences.KEY_BACKUP_PASSPHRASE_ENC, null) != null
            val passphrase = loadPassphrase(prefs) ?: return Result.Failure(
                // Two different problems needing two different actions: set a password, versus set
                // it again because this device can no longer decrypt the one it stored.
                if (hasStoredPassphrase) BackupFailure.PASSPHRASE_UNREADABLE else BackupFailure.NO_PASSPHRASE
            )
            // Whole before the folder gets any of it, so a failed encryption leaves nothing there.
            val archive = spool.part()
            try {
                BackupArchiveCrypto.encrypt(files, passphrase, archive)
            } finally {
                passphrase.fill('\u0000')
            }
            prefs.edit().putString(SyncPreferences.KEY_BACKUP_WRITING, runName).commit()
            SafBackupStorage.writeRootFile(
                context, "$runName.${BackupArchiveCrypto.EXTENSION}", SafBackupStorage.GPG_MIME, archive::copyTo
            )
        } else {
            prefs.edit().putString(SyncPreferences.KEY_BACKUP_WRITING, runName).commit()
            SafBackupStorage.writeRun(context, runName) { put ->
                for ((path, part) in files) {
                    put(path, part::copyTo)
                    part.delete() // the folder may be on this phone, which then holds each file once
                }
            }
        }
        prefs.edit().remove(SyncPreferences.KEY_BACKUP_WRITING).commit()
        if (!written) return Result.Failure(BackupFailure.WRITE_FAILED)

        // Only advance the emptiness-guard baseline on a COMPLETE run, so a transient partial
        // doesn't quietly lower the bar the guard later compares against.
        if (!incomplete) prefs.edit().putInt(SyncPreferences.KEY_BACKUP_LAST_TOTAL, totalItems).apply()
        val keep = (prefs.getString(SyncPreferences.KEY_BACKUP_RETENTION, SyncPreferences.DEFAULT_BACKUP_RETENTION)
            ?.toIntOrNull() ?: 14).coerceAtLeast(1)
        // An incomplete run deletes no complete one, whatever the number (SafBackupStorage.toPrune).
        SafBackupStorage.pruneOldRuns(context, keep, complete = !incomplete)

        return Result.Success(accounts.size, totalCalendars, totalEvents, totalContacts, encrypt, incomplete, BackupMissing(missingCalendars, missingEvents, missingContacts).takeUnless { unknownMissing })
    }

    /**
     * The account's keys, unlocked as the sync's preflight does it, with a few tries while the reason is the network ([BackupPatience]): without them every
     * calendar of the account is left out, and the read of its addresses is a single request that fails quietly (SyncUtils.addressReadFailure).
     */
    private suspend fun unlockPatiently(account: android.accounts.Account, patience: BackupPatience) {
        // An answer that stays (a session that has ended, say) is none to wait for: the other accounts were downloaded again and again for it.
        var since = System.currentTimeMillis()
        val mayPass = {
            SyncUtils.keyReadFailure(account.name)?.let {
                it.cause is java.io.IOException || BackupPatience.passes(it.httpCode ?: 0) ||
                    // The 401 a refresh of the session leaves that got no answer, as BackupPatience.ask takes it.
                    (it.httpCode == 401 && me.proton.sync.api.SessionRefusals.unansweredSince(account.name, since) != null)
            } == true
        }
        patience.untilItWorks(passing = { it is java.io.IOException || it?.cause is java.io.IOException || mayPass() }) {
            if (mayPass()) SyncUtils.invalidateKeyCache(account.name)
            since = System.currentTimeMillis()
            SyncUtils.ensureKeysUnlocked(account, sessionManager::signedInSession, keyManager, apiClient, TAG)
        }
    }

    /** Whether the phone has a network at all; true where Android does not say. */
    private fun hasNetwork(): Boolean = try {
        (context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager).activeNetwork != null
    } catch (e: Exception) {
        true
    }

    /**
     * The stored backup passphrase, or null if there is none or it can no longer be read.
     *
     * [SecureStorage.decrypt] fails OPEN: when Keystore decryption fails, which happens after a
     * device repair, a Secure Folder move or a Keystore reset, it falls back to Base64-decoding the
     * raw ciphertext. Those bytes are not valid UTF-8, so it hands back a string of U+FFFD
     * replacement characters, and a string of U+FFFD is not blank. The archive was then encrypted
     * under that garbage and written out perfectly successfully, leaving the user with a .gpg that
     * cannot be opened with the password they know and no indication anything had gone wrong. A
     * backup that silently becomes unreadable is worse than one that fails loudly.
     *
     * [SecureStorage.decryptStrict] has no such fallback, and it is safe here because encrypt()
     * always writes one of the two prefixes, so the unprefixed legacy branch cannot be reached by
     * this key. Its Base64 heuristic would in any case have corrupted a legacy plaintext passphrase
     * that happened to look like Base64.
     */
    private fun loadPassphrase(prefs: android.content.SharedPreferences): CharArray? {
        val stored = prefs.getString(SyncPreferences.KEY_BACKUP_PASSPHRASE_ENC, null) ?: return null
        val plain = SecureStorage.decryptStrict(stored)
        return if (plain.isBlank()) null else plain.toCharArray()
    }

    private fun safeFileName(s: String): String =
        s.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1F]"), "_").trim().ifBlank { "account" }

    companion object {
        private const val TAG = "BackupExporter"

        /** Tries of the schedule that end without a word when the network left the backup incomplete (2.2.12), on WorkManager's backoff; the one after them writes what it has, and says so. */
        internal const val QUIET_TRIES = 4

        /**
         * The result's sentence in the app's language now: the scheduled run's notification and the dialog after "Back up
         * now" show it at once. The screen's line is worded again each time it is drawn, from what [record] stored
         * ([BackupResultLines.wording], B-115).
         *
         * Every run goes through [record] because there are two ways to run a backup and only one of them used to record
         * anything. The scheduled worker recorded every outcome; the manual button recorded none, while still calling
         * refreshUi() afterwards as though it had. So the label could only ever describe the last SCHEDULED run: a user
         * who pressed the button and watched it succeed was told "No backup yet", and a user whose scheduled run had
         * failed days earlier kept being shown that failure no matter how many manual backups succeeded since. A stale
         * failure could therefore look like the result of a backup the user had just run. Both callers now record and
         * word a result the same way, so the two paths cannot drift again.
         *
         * "Backed up 2 calendars, 340 events and 1 contact." has each count in the plural its number takes in the app's
         * language. Until 2.0.4 one string held all three numbers, which a plural cannot (it picks its form from one
         * number), so it read "calendar(s), event(s) and contact(s)" in every language.
         */
        fun summaryFor(context: Context, result: Result): String =
            BackupResultLines.wording(BackupResultLines.Recorded.of(result)).text(context)

        /**
         * Stamp an outcome, so the screen describes the run that actually happened last: what it did, in no language, for
         * the screen to word in the app's language whenever it draws the line ([BackupResultLines]). Every run records
         * through here, the scheduled one and "Back up now" alike, so it also takes away the line of a skip before it.
         *
         * And logs that the run finished, once per run, here where every run ends ([Trigger.finishedLine]): until 2.2.10
         * "Back up now" logged it from the screen's own coroutine, so a screen closed during the backup lost the line
         * while the run went on and recorded its result; and a scheduled run that timed out, threw or found no folder
         * logged none (B-115).
         */
        internal fun record(context: Context, recorded: BackupResultLines.Recorded, trigger: Trigger) {
            BackupResultLines.recordRun(PreferenceManager.getDefaultSharedPreferences(context), recorded, System.currentTimeMillis())
            SyncLog.i(trigger.tag, trigger.finishedLine(recorded))
        }

        /**
         * A scheduled backup skipped because Android's automatic sync is off (BackupScheduleWorker.runScheduled): a line
         * of its own under the last run's, which stays as it was, so the screen still says when the last backup was made.
         */
        fun recordSkippedAutoSyncOff(context: Context) =
            BackupResultLines.recordSkip(PreferenceManager.getDefaultSharedPreferences(context), System.currentTimeMillis())

        /**
         * What a thrown exception should be called on screen.
         *
         * This used to be the class name alone, and a real report arrived reading only
         * "Backup failed: IllegalArgumentException" — a sentence that narrows the cause to several
         * hundred lines of code and cannot be acted on by anyone, user or developer. The message is
         * the part that says WHICH argument, so it is kept. Trimmed because some platform messages
         * run to several lines, which would wrap the label off the screen.
         */
        fun describe(e: Throwable): String {
            val msg = e.message?.lines()?.joinToString(" ") { it.trim() }?.trim()?.take(160)
            return if (msg.isNullOrBlank()) e.javaClass.simpleName else "${e.javaClass.simpleName}: $msg"
        }

        /**
         * Scope for runs started from a screen, deliberately NOT the screen's own.
         *
         * The manual button used to run inside lifecycleScope, which is cancelled at ON_DESTROY.
         * Backing out while a backup was in flight therefore killed it partway, and the recording
         * went with it, so the screen kept describing some older run. A backup is not the user's
         * to lose by navigating; the run finishes and is written down either way, and the activity
         * only awaits it to update its own dialog.
         */
        private val runScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /**
         * Runs a backup, records its outcome whatever happens, and hands back a handle the caller
         * may await purely to update its UI. Abandoning the handle does not abandon the run, nor its
         * record and log line ([record]). "Back up now" is its only caller ([Trigger.MANUAL]).
         */
        fun startRecorded(context: Context, label: String): Deferred<Outcome> {
            val app = context.applicationContext
            // One at a time: a screen closed and opened again, or turned, waits for the run under way instead of starting another behind it.
            underWay?.takeIf { it.isActive }?.let { return it }
            return runScope.async {
                val outcome = try {
                    Outcome.Ran(from(app).runBackup(label))
                } catch (c: kotlinx.coroutines.CancellationException) {
                    throw c
                } catch (e: Throwable) {
                    // Throwable, not Exception: an Error (a single item too large for the memory, a library
                    // that does not load) caught nowhere leaves the screen showing a stale result forever.
                    SyncLog.e(TAG, "Backup failed", e)
                    Outcome.Threw(e)
                }
                record(app, BackupResultLines.Recorded.of(outcome), Trigger.MANUAL)
                outcome
            }.also { underWay = it }
        }

        /** The run a screen started last ([startRecorded]). */
        @Volatile private var underWay: Deferred<Outcome>? = null

        /** An outcome's sentence in the app's language now, thrown or not, as [summaryFor] words a result. */
        fun summaryOf(context: Context, outcome: Outcome): String =
            BackupResultLines.wording(BackupResultLines.Recorded.of(outcome)).text(context)

        /** Process-wide lock serializing backup runs (manual vs scheduled). */
        private val runMutex = Mutex()

        /** Build an exporter by pulling the shared singletons from the Hilt application graph. */
        fun from(context: Context): BackupDataExporter {
            val ep = EntryPointAccessors.fromApplication(
                context.applicationContext, BackupDependenciesEntryPoint::class.java
            )
            return BackupDataExporter(
                context.applicationContext, ep.apiClient(), ep.calendarDecryptor(), ep.contactDecryptor(),
                ep.sessionManager(), ep.keyManager()
            )
        }
    }
}

/** Hilt bridge so a plain Worker / Activity can reach the sync singletons without field injection. */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface BackupDependenciesEntryPoint {
    fun apiClient(): ProtonApiClient
    fun calendarDecryptor(): CalendarDecryptor
    fun contactDecryptor(): ContactDecryptor
    fun sessionManager(): AccountSessionManager
    fun keyManager(): KeyManager
}
