package me.proton.sync.calendar

import android.accounts.Account
import android.accounts.AccountManager
import android.content.*
import android.database.Cursor
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.CalendarContract
import me.proton.sync.FullResyncRecord
import me.proton.sync.FullResyncRuns
import me.proton.sync.LogRedaction
import me.proton.sync.SecretFields
import me.proton.sync.SyncConstants
import me.proton.sync.SyncLog
import me.proton.sync.SyncPreferences
import me.proton.sync.SyncScheduling
import me.proton.sync.SyncTriggerType
import me.proton.sync.SyncUtils
import androidx.preference.PreferenceManager
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import me.proton.sync.ProtonSyncApp
import me.proton.sync.RemoteDeletionGuard
import me.proton.sync.SyncNotificationHelper
import me.proton.sync.account.AccountSessionManager
import me.proton.sync.api.AuthInterceptor
import me.proton.sync.api.ProtonApiClient
import me.proton.sync.api.ProtonApiError
import me.proton.sync.api.SendOnce
import me.proton.sync.api.UnansweredAttempt
import me.proton.sync.api.protonErrorSuffix
import me.proton.sync.api.models.CalendarEventDetail
import me.proton.sync.api.models.CalendarEventSyncData
import me.proton.sync.api.models.CalendarEventSyncOperation
import me.proton.sync.api.models.CalendarEventSyncRequest
import me.proton.sync.api.models.CalendarInfo
import me.proton.sync.api.models.CalendarKey
import me.proton.sync.api.models.CalendarPassphrase
import me.proton.sync.api.models.CalendarSettingsData
import me.proton.sync.api.models.EventAttendee
import me.proton.sync.api.models.EventNotification
import me.proton.sync.api.models.UpdateEventPersonalPartRequest
import me.proton.sync.api.models.EventPart
import me.proton.sync.api.models.ProtonAttendeeKeyPacket
import me.proton.sync.api.models.SyncAttendee
import me.proton.sync.crypto.CalendarDecryptor
import me.proton.sync.crypto.KeyManager
import me.proton.sync.crypto.isPrimaryCalendarKey
import me.proton.sync.db.daos.CalendarEventSyncDao
import me.proton.sync.db.daos.CalendarSyncDao
import me.proton.sync.db.daos.MappedRow
import me.proton.sync.db.entities.CalendarEventSyncEntity
import me.proton.sync.db.entities.CalendarSyncEntity
import net.fortuna.ical4j.data.CalendarBuilder
import net.fortuna.ical4j.model.component.VEvent
import java.io.StringReader

/**
 * Two-way calendar sync adapter for Proton Calendar.
 *
 * ## Sync Flow (Remote → Local)
 * 1. **modelevents/latest check** — skip calendar if unchanged since last sync
 * 2. **MetaDataOnly fetch** — lightweight metadata to detect changed events
 * 3. **Individual/full fetch** — download changed events (or all on fresh sync)
 * 4. **Decrypt & map** — CalendarDecryptor → CalendarMapper → ContentProvider
 * 5. **EXDATE exceptions** — create cancelled exception events for Samsung compatibility
 * 6. **reconcileDeletedEvents** — batch-check for locally deleted events → delete on server
 *
 * ## Sync Flow (Local → Remote)
 * 7. **uploadDirtyEvents** — detect DIRTY/DELETED flags in CalendarContract
 * 8. **Build iCal** — construct SharedEventContent (type-2 + type-3), CalendarEventContent,
 *    AttendeesEventContent with proper encryption and signing
 * 9. **EXDATE handling** — collect cancelled exceptions, merge, upload as parent update
 *
 * ## Key Design Decisions
 * - Per-account [ReentrantLock] prevents concurrent syncs
 * - Uninterruptible sync via [CountDownLatch] (framework thread interrupts don't cancel API calls)
 * - [DIRTY]=0 required for CalendarProvider instance generation (Samsung/Google Calendar)
 * - EXDATE written both as CalendarContract column AND as exception events (Samsung workaround)
 *
 * @see CalendarMapper for VEvent → Android ContentProvider mapping
 * @see CalendarDecryptor for multi-strategy event decryption
 * @see ICalUtils for date/time formatting utilities
 */
class CalendarSyncAdapter(
    context: Context,
    autoInitialize: Boolean,
    private val apiClient: ProtonApiClient,
    private val sessionManager: AccountSessionManager,
    private val calendarDecryptor: CalendarDecryptor,
    private val calendarSyncDao: CalendarSyncDao,
    private val calendarEventSyncDao: CalendarEventSyncDao,
    private val keyManager: KeyManager
) : AbstractThreadedSyncAdapter(context, autoInitialize, false) {

    companion object {
        private const val TAG = "CalendarSync"
        private const val PAGE_SIZE = 50
        private const val METADATA_PAGE_SIZE = 100
    }

    override fun onPerformSync(
        account: Account,
        extras: Bundle,
        authority: String,
        provider: ContentProviderClient,
        syncResult: SyncResult
    ) {
        if (me.proton.sync.recovery.DataRecovery.endsSync(context, account, authority, extras, syncResult)) return // the app's data does not open (2.2.10)
        // Off means off, wherever the request came from, and BEFORE the ongoing notification or
        // any result is recorded. requestSync ignores setSyncAutomatically and a dozen places ask
        // for a sync, so the adapter is the only place this can be settled once. It sits here
        // rather than inside the sync itself because returning from there left err == null, and
        // savePostSyncResult then wrote a lastSync timestamp and cleared the failure notice for a
        // sync that never ran: the status banner would claim everything was up to date, above two
        // counts of zero.
        if (!ContentResolver.getSyncAutomatically(account, SyncConstants.AUTHORITY_CALENDAR)) {
            SyncLog.i(TAG, "Calendar sync is switched off for ${account.name}; not syncing")
            return
        }
        // Android's retry of a manual sync the retry rule no longer allows, or a manual background request an older
        // version left queued: ended here, before the ongoing notification, with no result, so nothing retries it.
        if (SyncScheduling.endsStaleManualRun(context, account.name, extras, "Calendar", TAG)) return
        // On Manual only, a sync Android started by itself (its automatic sync or this type's switch turned on): ended
        // the same way. The app's own requests, and Android's upload after an edit, go on.
        if (SyncScheduling.endsUnaskedRun(context, account.name, extras, "Calendar", TAG)) return

        SyncNotificationHelper.showOngoing(context, account.name, "calendar")
        try {
            SyncUtils.withSyncLock("calendar", account.name, TAG) {
                doPerformSync(account, extras, authority, provider, syncResult)
            }
        } finally {
            SyncNotificationHelper.clearOngoing(context, account.name, "calendar")
        }
    }

    private fun doPerformSync(
        account: Account,
        extras: Bundle,
        authority: String,
        provider: ContentProviderClient,
        syncResult: SyncResult
    ) {
        // A human verification Proton asks for from now on, the preflight's requests included, is this run's
        // (SyncUtils.savePostSyncResult).
        val syncStartedMs = System.currentTimeMillis()
        val triggerType = SyncTriggerType.fromExtras(extras)
        SyncLog.i(TAG, "Starting calendar sync for ${account.name} (${triggerType.label})")

        val isManual = extras.getBoolean(ContentResolver.SYNC_EXTRAS_MANUAL, false)
        val syncSessionUid = when (val pf = SyncUtils.runSyncPreflight(
            context = context,
            parentAccount = account,
            sessionManager = sessionManager,
            keyManager = keyManager,
            apiClient = apiClient,
            isManual = isManual,
            syncResult = syncResult,
            syncTypeLabel = "Calendar",
            tag = TAG
        )) {
            is SyncUtils.PreflightResult.Abort -> return
            is SyncUtils.PreflightResult.Proceed -> pf.session.uid
        }
        // The full re-sync record this run starts under (B-092, 2.2.10): a clean run ends it (SyncUtils.savePostSyncResult).
        // A forced run keeps a verification failure a soft error, so Android's retry finishes the re-sync, only while it is
        // open: a late retry of a re-sync whose job is done fails like any run.
        val resyncAtStart = FullResyncRuns.idAtStart(context, account.name, FullResyncRecord.TYPE_CALENDAR, TAG)
        val forcedResync = if (resyncAtStart != null) SyncUtils.forcedResyncOf(extras) else null
        resyncDirtyAtStart = readResyncDirtyAtStart(account, provider)
        uploadTookOfRun.remove(account.name)
        localUploadFailures.remove(account.name)
        val notes = CalendarRunNotes()
        runNotes = notes

        // Run sync uninterruptibly — framework thread interrupts must not cancel API calls
        val err = SyncUtils.runUninterruptible {
            AuthInterceptor.withAccount(account.name) {
                // FIRST, before any write of this run reaches the account's events: events a calendar app saved in a shape
                // the provider's clean-up of a sync adapter's write leaves without a length (a series with an end time and
                // no length, a one-off event with a length and no end time) get it as Android keeps it for their kind
                // (2.2.10, B-016's other side), so the run's own writes leave them their length. Here and not in
                // performCalendarSync, which keeps its size (the ART limits).
                convertSeriesLengths(account, provider, null, "as the sync starts")
                performCalendarSync(account, provider, syncResult, triggerType)
                // A collision prompt goes with the event this run took off the phone or deleted on Proton, not at the start of
                // the next one (2.2.10, as the contacts' prompts go with their contact). Here for the same reason.
                sweepStaleConflictHolds(account, provider)
            }
        }
        runNotes = null

        SyncUtils.savePostSyncResult(
            context = context,
            parentAccountName = account.name,
            syncType = "calendar",
            syncTypeLabel = "Calendar",
            err = err,
            syncResult = syncResult,
            tag = TAG,
            syncStartedMs = syncStartedMs,
            forcedResync = forcedResync,
            sessionStillCurrent = sessionManager.isAccountsSession(account.name, syncSessionUid),
            resyncRecordId = resyncAtStart,
            resyncPreparedLeft = { record -> resyncPreparedLeft(account, provider, record) },
        )
        if (err == null && !syncResult.hasError()) askForSyncOfEditDuringRun(account, provider, extras, notes)
    }

    /**
     * After a clean run Android started for an edit on the phone (its upload sync), which leaves an edit made while it ran
     * ([notes], CalendarRunNotes.leavesEdit; 2.2.10, round 11), one that corrects a version Proton has just refused
     * included: that edit's own upload sync is asked for here, since Android did not ask. Its request has the extras of the
     * one before, and Android drops a request equal to the sync running ("Duplicate sync is already running", SyncManager),
     * so the edit waited for the next scheduled sync, on Manual only for the user's. For any other run Android's request
     * differs and comes about half a minute after the edit; a failed run is tried again by Android anyway. At most one per
     * such run: the sync asked for here is not Android's own, so an edit made while that one runs gets its request from
     * Android. And after any clean run, whatever started it, the sync whose download a change waits for
     * (CalendarRunNotes.awaitsDownload, SyncScheduling.requestFollowUpSync): that change was made before the run, whose success
     * says that it went up (review finding R11FIX-REV-3). Never fails the sync. Non-suspend.
     */
    private fun askForSyncOfEditDuringRun(account: Account, provider: ContentProviderClient, extras: Bundle, notes: CalendarRunNotes) {
        try {
            if (notes.downloadAwaited) return SyncScheduling.requestFollowUpSync(context, account, extras)
            if (!SyncScheduling.isAndroidsUploadSync(extras)) return
            val leaves = notes.leavesEdit(CalendarRunNotes.pendingRows(provider, account)) { rowId, read ->
                eventNow(provider, rowId, read)?.let { read.changedSince(it, EventAsRead.Sends.EVENT, guestOwnAddresses(account.name)) }.orEmpty().isNotEmpty()
            }
            if (!leaves) return
            SyncScheduling.requestSyncForEditDuringRun(context, account)
        } catch (e: Exception) {
            SyncLog.w(TAG, "Whether a change made on the phone is left after this sync could not be read, or its sync not asked for (${e.javaClass.simpleName})")
        }
    }

    /**
     * How many rows the Local to Remote full re-sync [record] prepared that this run's upload took ([uploadTookOfRun]) still
     * wait to go up as its own once a clean run is done (FullResyncCalendar.preparedLeft; 2.2.10, review findings
     * R2-RECORD-END and RV-1 of the round-2 merge), for the record's end (FullResyncRecord.endAfterCleanRun): while one is
     * left the record stays, so a row Proton keeps refusing goes up later as the re-sync's, with no emails, not as an
     * ordinary edit with them once the record is gone. A row held back for the user's answer, its series' collision
     * prompt included ([heldForAnswer]), was not taken and keeps nothing. Null when they cannot be read, which keeps the
     * record too. Non-suspend.
     */
    private fun resyncPreparedLeft(account: Account, provider: ContentProviderClient, record: FullResyncRecord.Record): Int? = try {
        FullResyncCalendar.preparedLeft(provider, account, record, uploadTookOfRun.remove(account.name))
    } catch (e: Exception) {
        SyncLog.w(TAG, "Full re-sync record ${record.id} (calendar, ${record.directionLabel}): the events it prepared could not be read to end it (${e.javaClass.simpleName}); it stays")
        null
    }

    /** One calendar's prepared metadata, handed to the parallel pass below. */
    private data class CalendarJob(
        val calInfo: CalendarInfo,
        val androidCalId: Long,
        val calKeys: List<CalendarKey>,
        val calPassphrases: List<CalendarPassphrase>,
        val isExternal: Boolean,
        /** The calendar's name on this phone, for the notices that name it (noticeUndownloadedEvents); never a log line. */
        val displayName: String
    ) {
        /**
         * The calendar as its sync's log lines name it (syncCalendarEvents' calLogName): by the start of its Proton id, its
         * name after it only with Verbose logging (LogNames; 2.2.10, review finding F4 of B-117).
         */
        val logName: String = me.proton.sync.LogNames.calendarWithId(calInfo.id.take(8), displayName)

        /** Never the calendar's name (2.2.10, B-117); the keys and passphrases only as counts. */
        override fun toString(): String =
            "CalendarJob(calInfo=$calInfo, androidCalId=$androidCalId, calKeys=${calKeys.size}, " +
                "calPassphrases=${calPassphrases.size}, isExternal=$isExternal, displayName=${SecretFields.shown(displayName)})"
    }

    /** Guards the read-modify-write of the one-time heal marker, written from parallel calendars. */
    private val healMarkerLock = Any()

    /**
     * This sync run's zone rules (TimeZoneRuleSource.snapshot), taken once at the start of
     * [performCalendarSync] and used by the download, the upload and the re-time pass alike, so a switch
     * flipped mid-run cannot mix rule sources inside one run. The adapter runs one sync at a time
     * (allowParallelSyncs = false); any snapshot is a valid one anyway, and a flip re-times at the next run.
     */
    @Volatile
    private var zoneRules: RuleSnapshot = RuleSnapshot.PHONE_ONLY

    /**
     * While a Remote to Local full re-sync of the calendar is open, the rows dirty when this run started, before its
     * download (B-092, 2.2.10; [readResyncDirtyAtStart]): where the provider gives no MUTATORS, the re-sync's settle clears
     * only rows that became dirty during the run. Null otherwise. Set at the start of every run (doPerformSync), not kept
     * as a local of the suspend functions, which would carry it across every suspension point (the ART limits); one sync
     * at a time, as for [zoneRules].
     */
    @Volatile
    private var resyncDirtyAtStart: Set<Long>? = null

    /**
     * Per account, while its upload runs ([uploadDirtyRows]): the uploads that failed on this phone for a reason it did not
     * expect (EventUploadRefusals.LocalFailures, 2.2.10), counted once every upload of the run is done
     * ([settleLocalUploadFailures]). By account name, as the uploads report them from deep inside, in parallel. Dropped as
     * every run starts (doPerformSync): what an upload that was cancelled left takes none of the next run's.
     */
    private val localUploadFailures = java.util.concurrent.ConcurrentHashMap<String, EventUploadRefusals.LocalFailures>()

    /**
     * Per account, the rows this run's upload took (FullResyncCalendar.uploadTook: its dirty and deleted rows, less those it
     * held back for the user's answer), kept where the upload judges a full re-sync's rows ([resyncUploadRows]), less those
     * it then held for the answer to their series' collision prompt ([heldForAnswer]), and read once the run is clean
     * ([resyncPreparedLeft]): only a row it took and could not send keeps a Local to Remote record open (2.2.10, review
     * findings RV-1 of the round-2 merge and F1 of round 7). Dropped as every run starts (doPerformSync), so a run whose
     * upload read no rows hands none on.
     */
    private val uploadTookOfRun = java.util.concurrent.ConcurrentHashMap<String, MutableSet<Long>>()

    /**
     * What this run keeps for its later steps ([CalendarRunNotes], 2.2.10, round 11), from the start of the run to its end
     * (doPerformSync), null outside one. A field, not a local of the suspend functions, which would carry it across every
     * suspension point (the ART limits); one sync at a time, as for [zoneRules].
     */
    @Volatile
    private var runNotes: CalendarRunNotes? = null

    /**
     * Rows of this run's upload that wait for the answer to their series' collision prompt ([rowIds], read only while a
     * Local to Remote full re-sync's record is open; null when they could not be read): [beforeParentUpload]'s cancelled
     * occurrences, [singleEditDeletesNow]'s single edits whose deletion asks for the series' update. Taken out of the rows
     * that may keep that record ([uploadTookOfRun]), as the series' own row, which readDirtyRows holds back, keeps none
     * (2.2.10, review finding F1 of round 7): the answer is the user's own, given after the press. Rows not read keep it.
     * Non-suspend.
     */
    private inline fun heldForAnswer(account: Account, rowIds: () -> Collection<Long>?) {
        val took = uploadTookOfRun[account.name] ?: return
        rowIds()?.let { took.removeAll(it.toSet()) }
    }

    private suspend fun performCalendarSync(
        account: Account,
        provider: ContentProviderClient,
        syncResult: SyncResult,
        triggerType: SyncTriggerType
    ) {
        // Read sync preferences
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        val includeExternal = prefs.getBoolean(SyncPreferences.includeExternalCalendarsKey(account.name), false)
        zoneRules = TimeZoneRuleSource.snapshot(context)

        // A removal of older events that was interrupted: finished first, whatever the setting is now, so that no step
        // after it sees a mapping whose row the removal already took.
        RangeTrimRunner.recover(context, provider, account, calendarEventSyncDao)

        applyBulkDeletionRestore(
            account = account,
            provider = provider
        )

        // Held server→local deletions whose local rows are gone: drop them before anything else.
        // Before the network, so a failed calendar list fetch below cannot leave a prompt up that asks
        // about events no longer on this phone, and before the per-calendar passes, because the held
        // count vetoes their unchanged-skip fast path, so the run that heals gets the fast path back.
        sweepStaleDeletionHolds(
            account = account,
            provider = provider
        )

        // And the re-keyed marks of events no longer on this phone.
        sweepRekeyedMarks(account)

        // And the collision prompts, for the same reason and with the same evidence.
        sweepStaleConflictHolds(
            account = account,
            provider = provider
        )

        // And the new events held in shared calendars whose row was deleted, moved or synced meanwhile.
        sweepNewEventHolds(account, provider)

        // And the retry counters left behind by events that no longer exist.
        sweepStaleRetryCounters(
            account = account,
            provider = provider
        )

        // Stored event times computed with other rules than this run's (the upgrade from ical4j's times, a
        // flip of "Update time zones online", a tz data update): tag them for the download to re-apply from
        // Proton, a dirty row only once its upload has gone. The pass itself writes nothing to the phone's
        // calendar, only tags and cursor clears in the app's own database (EventRetimePass; EventRetimePlanner
        // lists the rows it leaves alone). Before the calendar list, so the cursor clears it makes are what
        // existingCalMappings reads below, and before the download and the upload.
        runRetimePass(account, provider)
        // Events a missing key left without their title before 2.2.9: downloaded again once, by the same cursor clears.
        runBlankEventRepair(account, provider)

        val calendars = fetchCalendarList(
            account = account,
            syncResult = syncResult
        ) ?: return

        // New events sent to Proton whose answer did not arrive: looked for there, before anything comes down or goes up.
        linkSentCreates(account, provider, calendars, syncResult)

        // Complete set of calendar ids the server currently has. Used to detect a calendar that was
        // deleted + recreated under the same name (its OLD protonId is absent here): we re-key its
        // events to the new id rather than silently wiping them. Computed up-front (not the
        // incrementally-built serverCalIds below) so the check is correct regardless of iteration order.
        val allServerCalIds = calendars.map { it.id }.toSet()

        // The calendar this phone marks as the account's primary one (IS_PRIMARY), from Proton's default and the FULL
        // list, before the external skip below. prepareCalendarJob writes it as it touches each row, and
        // settlePrimaryCalendar brings the rows the loop does not touch in line afterwards. A failed or slow settings
        // read never stops the run: it only leaves the flag as it is. Also logs (verbose) each calendar's raw data.
        val primaryCalendar = decidePrimaryCalendar(account, calendars)

        // Disambiguate display names when multiple accounts exist
        val allAccounts = AccountManager.get(context).getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE)
        val multiAccount = allAccounts.size > 1

        StartOverEvents.linkCalendars(context, account, provider, calendarSyncDao, calendars) { fetchAllEventIds(account, it, "calendar ${it.id.take(8)}") }
        val existingCalMappings = calendarSyncDao.getAllByAccount(account.name)
            .associateBy { it.protonCalendarId }
        val serverCalIds = mutableSetOf<String>()

        // A row an earlier version kept for a calendar removed on Proton carries no kept-for marker: marked first, so
        // the listing below never hands it to another calendar of its name. The calendars the event mappings name, read
        // for the marking, tell the listing which removed calendars still have events kept in their row.
        val eventCalendarIds = markCalendarsKeptByOlderVersions(account, provider, existingCalMappings, allServerCalIds)

        val existingLocalCalendars = readAndDedupeLocalCalendars(
            account = account,
            provider = provider,
            existingCalMappings = existingCalMappings,
            listedIds = allServerCalIds,
            eventCalendarIds = eventCalendarIds
        )
        // What the loop writes into each row's IS_PRIMARY: taken now, before the loop claims rows out of
        // existingLocalCalendars, so it knows every row of this account and the rows two listed calendars share.
        val primaryRun = PrimaryCalendarRun.of(primaryCalendar, existingLocalCalendars, existingCalMappings.values, allServerCalIds)

        // Prepare calendar metadata (bootstrap, keys) and sync events in parallel
        val jobs = mutableListOf<CalendarJob>()
        // Android calendars the server still backs, including ones whose job could not be built.
        val serverBackedAndroidCalIds = mutableSetOf<Long>()
        for (calInfo in calendars) {
            serverCalIds.add(calInfo.id)
            // For "Remove older events", which leaves out a calendar the skip below keeps from syncing.
            RangeTrimRunner.noteCalendarType(prefs, account.name, calInfo.id, calInfo.type != 0)

            // The user turning external and holiday calendars off is a SETTING, not a failure, and it is
            // checked here rather than inside prepareCalendarJob so that a null from that function keeps the
            // single meaning the failure report below depends on. It did not: the skip returned null too, so
            // every sync of an account with a holiday or subscribed calendar and this setting off reported
            // itself FAILED, on every run, naming a calendar called 'null'. Found on the Note 10+ on
            // 2026-09-21, one version after the report was added and before either had been released.
            if (!includeExternal && calInfo.type != 0) {
                SyncLog.d(TAG, "Skipping external/holiday calendar ${calInfo.id} (type=${calInfo.type}) - 'Include external calendars' is OFF for ${account.name}; its events will NOT sync locally")
                continue
            }

            val job = prepareCalendarJob(
                account = account,
                provider = provider,
                calInfo = calInfo,
                multiAccount = multiAccount,
                allServerCalIds = allServerCalIds,
                existingCalMappings = existingCalMappings,
                existingLocalCalendars = existingLocalCalendars,
                serverBackedAndroidCalIds = serverBackedAndroidCalIds,
                primaryRun = primaryRun
            )
            if (job == null) {
                // Past the skip above, null means the calendar could not be PREPARED: its keys or passphrases
                // could not be read (a personal calendar's, or an external one's for want of a network or for a
                // passing failure at Proton: CalendarKeysFailure), none of them can be unlocked because no address
                // key is loaded (AddressKeysMissing), or its local calendar row could not be created. Either way
                // none of its events can be downloaded this run. Skipping it quietly left savePostSyncResult on its
                // success branch: no retry, the failure notification cleared, and the user told everything had synced.
                synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ }
                // A no-op when prepareCalendarJob recorded it already, with its cause: the first reason wins.
                recordCalendarNotOpened(account, calInfo, null)
                continue
            }
            jobs.add(job)
        }

        // Every row of this account the loop did not touch (external calendars while their switch is off, calendars
        // gone from Proton but kept on the phone, unmapped duplicates) brought to the same decision, and the choice logged.
        settlePrimaryCalendar(account, provider, primaryRun)

        // Sync all calendars in parallel
        val trimSeeds = java.util.concurrent.ConcurrentHashMap<Long, RangeTrimRunner.Seed>()
        if (jobs.isNotEmpty()) {
            val startTime = System.currentTimeMillis()
            coroutineScope {
                jobs.map { job ->
                    async(Dispatchers.IO) {
                        try {
                            syncCalendarEvents(account, provider, job.calInfo, job.androidCalId,
                                job.calKeys, job.calPassphrases, syncResult, job.isExternal, job.logName,
                                triggerType, trimSeeds)
                        } catch (e: Exception) {
                            SyncLog.e(TAG, "Failed to sync ${job.logName}: ${e.message}", e)
                            synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ }
                            SyncUtils.recordSwallowedFailure("calendar", account.name, e.message, e)
                        }
                    }
                }.awaitAll()
            }
            val elapsed = (System.currentTimeMillis() - startTime) / 1000
            SyncLog.i(TAG, "All ${jobs.size} calendars synced in parallel (${elapsed}s)")
        }
        noteZoneRuleFallbacks(account)
        // Once every calendar saved its download counts: the lasting notice of events given up on (2.2.10, B-017).
        noticeUndownloadedEvents(account.name, calendars, includeExternal, jobs, existingCalMappings)

        applyConfirmedRemoteDeletions(
            account = account,
            provider = provider,
            syncResult = syncResult
        )

        // "Remove older events from this phone", for the calendars it is on for and whose run was complete: after
        // every download and confirmed server deletion, before reconcile and the upload, so those see rows and
        // mappings that agree. Writes nothing to Proton.
        for (seed in trimSeeds.values) RangeTrimRunner.trim(context, provider, account, calendarEventSyncDao, seed)

        // Detect locally deleted events by reconciling sync mappings with CalendarContract.
        // Skip reconciliation if we had no pre-existing mappings (fresh sync after full re-sync)
        // to avoid falsely detecting just-inserted events as "deleted locally".
        if (existingCalMappings.isNotEmpty()) {
            reconcileDeletedEvents(account, provider, syncResult)
        } else {
            SyncLog.d(TAG, "Skipping reconcileDeletedEvents (no pre-existing calendar mappings, likely first sync after re-sync)")
        }

        // Upload locally modified events. An open full re-sync's record decides, row by row, which go up as the re-sync's
        // (B-092, 2.2.10): through 2.2.9 the run's trigger did, for every row of a forced run and none of any other.
        uploadDirtyEvents(account, provider, syncResult, calendars)

        removeCalendarsGoneFromServer(
            account = account,
            provider = provider,
            jobs = jobs,
            serverBackedAndroidCalIds = serverBackedAndroidCalIds,
            existingCalMappings = existingCalMappings,
            serverCalIds = serverCalIds
        )
    }

    /**
     * One calendar made ready for the parallel pass: its display name resolved, its local calendar row
     * created, reused or re-keyed, its mapping recorded and its keys fetched. Null means this calendar is
     * skipped for this run, exactly where the loop used to `continue`.
     */
    private suspend fun prepareCalendarJob(
        /**
         * Every Android calendar this run KNOWS the server still has, whether or not its job could be
         * built. removeCalendarsGoneFromServer reads it so that a calendar skipped for a key failure is
         * never mistaken for one deleted on Proton. That matters most right after a delete-and-recreate:
         * the Android row is reused by the new calendar, and treating it as orphaned proposes wiping a
         * calendar that is alive on the server.
         */
        serverBackedAndroidCalIds: MutableSet<Long>,
        account: Account,
        provider: ContentProviderClient,
        calInfo: CalendarInfo,
        multiAccount: Boolean,
        allServerCalIds: Set<String>,
        existingCalMappings: Map<String, CalendarSyncEntity>,
        existingLocalCalendars: MutableMap<String, MutableList<Long>>,
        /** This run's primary-calendar decision: what the row stores, 1 or 0, or null to keep its value (PrimaryCalendarRun). */
        primaryRun: PrimaryCalendarRun
    ): CalendarJob? {
        val isExternalCalendar = calInfo.type != 0

        // OUR entry in the member list, not simply the first one: see memberForUser. Everything below
        // that describes "this account on this calendar" reads from this one entry, so the colour, the
        // owner email and the permissions can no longer come from three different members.
        val userEmails = keyManager.getAddressEmails(account.name)
        val memberInfo = memberForUser(calInfo.members, userEmails)

        // Name and color may be at calendar level, member level, or in bootstrap. Colour is PER MEMBER,
        // so on a shared calendar another member's colour is not ours.
        var calName = calInfo.name ?: calInfo.description
        var calColorStr = calInfo.color ?: memberInfo?.color
        // The bootstrap read below was needed and failed: what it would have given is unknown, not absent (CalendarRowLabel).
        var bootstrapFailed = false

        // Try bootstrap endpoint if name is missing
        if (calName == null) {
            try {
                val bootstrapResp = apiClient.getCalendarBootstrap(account.name, calInfo.id)
                if (bootstrapResp.isSuccessful) {
                    // The user's own member's name and colour (bootstrapNameAndColor).
                    val (memberName, memberColor) = bootstrapNameAndColor(bootstrapResp.body(), userEmails)
                    calName = memberName
                    if (calColorStr == null) calColorStr = memberColor
                    SyncLog.d(TAG, "Resolved name='$calName'")
                } else {
                    bootstrapFailed = true
                    SyncLog.w(TAG, "Failed to fetch bootstrap for ${calInfo.id}: HTTP ${bootstrapResp.code()}${bootstrapResp.protonErrorSuffix()}")
                }
            } catch (e: Exception) {
                bootstrapFailed = true
                SyncLog.w(TAG, "Failed to fetch bootstrap for ${calInfo.id}: ${e.message}")
            }
        }

        // The placeholder name and the default colour where Proton gave none. Where the read above failed instead, an
        // existing row keeps its own (updateLocalCalendar), and a placeholder takes no row by name (below).
        val label = CalendarRowLabel.of(calName, calColorStr, calInfo.type, bootstrapFailed)
        var displayName = if (multiAccount) {
            "${account.name} - ${label.name}"
        } else {
            label.name
        }

        var calColor = parseColor(label.color)

        // Ensure local calendar exists. Resolve the user's email for OWNER_ACCOUNT —
        // CalendarContract uses this field as the default ATTENDEE_EMAIL when the
        // user adds themselves to a new event in Samsung/Google Calendar. Each
        // CalendarMember carries an immutable Email/AddressID bound at calendar
        // creation. For a personal calendar there's exactly one member; for shared
        // calendars we pick the member whose email matches one of *our* address keys,
        // falling back to the first member (memberForUser).
        // Already resolved above, together with the permissions it must agree with.
        val ownerEmail = memberInfo?.email ?: userEmails.firstOrNull() ?: account.name
        val existingMapping = existingCalMappings[calInfo.id]
        val androidCalId = if (existingMapping?.androidCalendarId != null) {
            updateLocalCalendar(provider, account, existingMapping.androidCalendarId, displayName, calColor, ownerEmail, calInfo.type, memberInfo?.permissions,
                isPrimary = primaryRun.forExistingRow(calInfo.id, existingMapping.androidCalendarId), label = label)
            existingMapping.androidCalendarId
        } else {
            // No mapping — check if a calendar already exists in CalendarContract (orphaned from
            // a previous sync, reinstall, or full re-sync that cleared mappings but not calendars).
            // Never one another calendar still on Proton maps to (CalendarRowClaims): taking that over merged two
            // calendars into one row.
            // Nor a row kept on this phone for a calendar removed on Proton: it is listed under that calendar's own key,
            // never its name (CalendarRowClaims.listingKey), and only that calendar takes it back, first (a re-share
            // keeps the Proton id). Its events were never sent anywhere, or the user kept them here.
            // Nor by a placeholder name (CalendarRowLabel), which is no calendar's own: a row of that name may be another
            // calendar's, a row an earlier failed read renamed among them.
            val sameNameRows = existingLocalCalendars[displayName]
            val orphanedCalId = CalendarRowClaims.reusableRow(sameNameRows, calInfo.id, existingCalMappings.values, allServerCalIds)
                .takeUnless { label.placeholder }
            val keptKey = CalendarRowClaims.keptRowKey(calInfo.id)
            val keptRow = existingLocalCalendars[keptKey]?.firstOrNull()
            val reusedCalId = keptRow ?: orphanedCalId
            if (reusedCalId == null && !sameNameRows.isNullOrEmpty()) {
                SyncLog.i(TAG, "Calendar ${calInfo.id.take(8)}${me.proton.sync.LogNames.named(displayName)} gets a row of its own: " +
                    if (label.placeholder) "its name is a placeholder, which takes no row" else "every row of its name belongs to another calendar still on Proton")
            }
            if (reusedCalId != null) {
                logReusedRow(calInfo, displayName, reusedCalId, reusedCalId == keptRow)
                updateLocalCalendar(provider, account, reusedCalId, displayName, calColor, ownerEmail, calInfo.type, memberInfo?.permissions,
                    isPrimary = primaryRun.forExistingRow(calInfo.id, reusedCalId), clearKeptMarker = reusedCalId == keptRow, label = label)
                // Remove from the map so it won't be reused by another Proton calendar
                existingLocalCalendars[displayName]?.remove(reusedCalId)
                existingLocalCalendars[keptKey]?.remove(reusedCalId)
                reusedCalId
            } else {
                // A new row stores an explicit 0 while the decision is unknown, never NULL (see insertLocalCalendar).
                insertLocalCalendar(provider, account, displayName, calColor, ownerEmail, calInfo.type, memberInfo?.permissions,
                    isPrimary = primaryRun.forNewRow(calInfo.id))
            }
        }

        if (androidCalId == null) {
            SyncLog.e(TAG, "Failed to create/update local calendar for ${calInfo.id}")
            return null
        }

        // A row that kept its own name or colour above is recorded under them, in its mapping and this run's lines: the
        // mapping's name is what the Default calendar picker and the prompts show.
        if (label.keepRowName || label.keepRowColor) {
            val kept = keptRowLabel(provider, account, androidCalId, calInfo.id, label, existingMapping, displayName, calColor)
            displayName = kept.first
            calColor = kept.second
        }

        val existingCalMapping = existingCalMappings[calInfo.id]
        calendarSyncDao.upsert(
            CalendarSyncEntity(
                accountName = account.name,
                protonCalendarId = calInfo.id,
                androidCalendarId = androidCalId,
                displayName = displayName,
                color = calColor,
                lastModelEventId = existingCalMapping?.lastModelEventId
            )
        )

        // Delete+recreate under the same name: this new protonId is reusing an Android calendar
        // that an OLD, now-deleted protonId still maps to. Move the old calendar's event mappings
        // onto the new id and drop the stale mapping, so the now-empty server calendar makes the
        // per-event RemoteDeletionGuard prompt (Delete from phone / Keep on phone) — instead of the
        // "remove calendars no longer on server" pass silently deleting the whole calendar.
        val supersededMappings = existingCalMappings.values.filter {
            it.androidCalendarId == androidCalId &&
                it.protonCalendarId != calInfo.id &&
                it.protonCalendarId !in allServerCalIds
        }
        for (old in supersededMappings) {
            // Marked first, and written through before the move, so a crash between the two can only leave a mark on
            // an id that did not move, which keeps nothing from the question. The marks keep these events out of the
            // external replacement and always bring them to the question: a feed subscribed under the old name may
            // share their content, but they may be the user's own events. Every re-key is marked, a read-only
            // predecessor's too (a feed removed and subscribed again): which calendar it was is not known for sure
            // here, since the Android calendar's access level is the successor's once updateLocalCalendar ran, and
            // asking once about a feed's old copies loses nothing.
            RemoteDeletionGuard.markRekeyed(
                context, account.name,
                calendarEventSyncDao.getAllByCalendar(account.name, old.protonCalendarId).mapTo(HashSet()) { it.protonEventId }
            )
            val moved = calendarEventSyncDao.reassignCalendar(account.name, old.protonCalendarId, calInfo.id)
            calendarSyncDao.deleteByProtonId(account.name, old.protonCalendarId)
            logRekeyed(old.protonCalendarId, calInfo.id, displayName, moved)
        }
        if (supersededMappings.isNotEmpty()) unpublishTakenOverRow(account, androidCalId)

        serverBackedAndroidCalIds.add(androidCalId)

        // Fetch calendar keys and passphrase for decryption
        var calKeys = emptyList<CalendarKey>()
        var calPassphrases = emptyList<CalendarPassphrase>()
        try {
            calKeys = fetchCalendarKeys(account.name, calInfo.id)
            calPassphrases = fetchCalendarPassphrases(account.name, calInfo.id)
        } catch (e: Exception) {
            if (!CalendarKeysFailure.skipsCalendar(isExternalCalendar, e)) {
                SyncLog.w(TAG, "No keys for external calendar ${calInfo.id} (expected): ${e.message}")
                // Expected for a subscribed calendar that carries none, and NOT expected when Proton answered
                // the fetch with a failure: the events are then written from the cleartext structural part
                // alone and quietly lose whatever was encrypted. A fetch the network broke, or one Proton answered
                // with a passing failure (401, 408, 429, 5xx), does not get here: that calendar is skipped below, like a
                // personal one (CalendarKeysFailure). It fails nothing, so it is a note: named only if the run fails
                // and records no failure of its own. Recorded as a failure, it came first and took the place of every
                // later failure's reason.
                SyncUtils.recordSwallowedNote(
                    "calendar", account.name,
                    "Could not read the keys for the external calendar '${calInfo.id.take(8)}'; its events may be missing details this run",
                    e
                )
            } else {
                if (isExternalCalendar) {
                    // Synced without its keys, the events this run downloads would be rebuilt from their
                    // unencrypted part alone and replace what the phone shows (CalendarKeysFailure).
                    SyncLog.e(TAG, "Skipping external calendar ${calInfo.id.take(8)}${me.proton.sync.LogNames.named(displayName)} for ${account.name} this run - its keys could not be read (no network, or a passing failure at Proton), so none of its events will download", e)
                } else {
                    SyncLog.e(TAG, "Skipping ENTIRE personal calendar ${calInfo.id.take(8)}${me.proton.sync.LogNames.named(displayName)} for ${account.name} - key/passphrase fetch failed, none of its events will download this run", e)
                }
                // The CALLER counts the failure, because syncResult is in scope there. Returning null here
                // means exactly one thing and the caller relies on it: a calendar that cannot be decrypted this
                // run (a personal one, or an external one whose keys the network or a passing failure at Proton kept
                // from it). Its reason is recorded here, where the exception is, so that it carries the fetch's
                // network cause (NetworkCause): recorded by the caller alone, a calendar that could not be opened for
                // want of a network read as an unexpected error.
                recordCalendarNotOpened(account, calInfo, e)
                return null
            }
        }

        // No address key loaded, as when the account's addresses could not be read at the start of this sync: no key of
        // this calendar can be unlocked, and every event this run downloaded would lose its title, location and
        // description. Skipped like a calendar whose keys could not be read (AddressKeysMissing).
        if (skippedForMissingAddressKeys(account, calInfo, calKeys, displayName)) return null

        return CalendarJob(calInfo, androidCalId, calKeys, calPassphrases, isExternalCalendar, displayName)
    }

    /**
     * Every local calendar of this account by display name, with the unmapped duplicates deleted; a row kept for a
     * calendar removed on Proton that is left after that is listed under that calendar's own key instead
     * (CalendarRowClaims.keptRowKey), which only that calendar looks up, unless a calendar of [listedIds] maps it while
     * no event mapping of that calendar is left ([eventCalendarIds]; CalendarRowClaims.listedAsKept).
     *
     * The SAME mutable lists are handed back, not copies: the preparation loop removes an id from one as it
     * claims an orphaned calendar, so that no second Proton calendar reuses the same Android row. A read-only
     * or deep-copied return would compile in some shapes and silently break that.
     */
    private fun readAndDedupeLocalCalendars(
        account: Account,
        provider: ContentProviderClient,
        existingCalMappings: Map<String, CalendarSyncEntity>,
        /** The calendars Proton listed this run. */
        listedIds: Set<String>,
        /** The calendars this account's event mappings with a local row name (markCalendarsKeptByOlderVersions). */
        eventCalendarIds: Set<String>
    ): MutableMap<String, MutableList<Long>> {
        // Query ALL existing local calendars for this account (for orphan detection and dedup)
        val existingLocalCalendars = mutableMapOf<String, MutableList<Long>>() // displayName → list of androidCalIds
        // Rows kept for a calendar removed on Proton (markKeptCalendarRow): (row, name, marker).
        val keptRows = ArrayList<Triple<Long, String, String>>()
        try {
            val calCursor = keptRowsQuery(provider, account)
            calCursor?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val name = c.getString(1) ?: ""
                    existingLocalCalendars.getOrPut(name) { mutableListOf() }.add(id)
                    val marker = if (c.columnCount > 2 && c.getType(2) == Cursor.FIELD_TYPE_STRING) c.getString(2) else null
                    marker?.takeIf { CalendarRowClaims.keptFor(it) != null }?.let { keptRows.add(Triple(id, name, it)) }
                }
            }
            // Clean up duplicates: if multiple Android calendars share a name, remove the extras — but
            // NEVER delete one a sync mapping points at (that would silently wipe its events, the exact
            // class of bug the deletion guard exists to prevent). Keep every mapped row plus one
            // unmapped, and delete only the unmapped extras.
            // Nor one that still holds events: a calendar removed on Proton whose events the user chose to keep
            // ("Keep on phone") stays behind unmapped, and so do phone-only rows after a resync wiped the mappings.
            // Deleting the calendar takes every row in it along, and those were the only copies.
            val mappedAndroidCalIds = existingCalMappings.values.mapNotNull { it.androidCalendarId }.toSet()
            for ((name, ids) in existingLocalCalendars) {
                if (ids.size > 1) {
                    val keeper = ids.firstOrNull { it in mappedAndroidCalIds } ?: ids.first()
                    val toDelete = ids.filter { it != keeper && it !in mappedAndroidCalIds }.filter { dupId ->
                        val rows = calendarRowCount(provider, account, dupId)
                        if (rows != 0) SyncLog.w(TAG, "Keeping calendar row $dupId${me.proton.sync.LogNames.named(name)}, a duplicate by name: it still holds ${rows ?: "an unknown number of"} event(s)")
                        rows == 0
                    }
                    if (toDelete.isNotEmpty()) {
                        SyncLog.w(TAG, "Found ${ids.size} calendars named alike${me.proton.sync.LogNames.named(name)}, row $keeper kept; removing ${toDelete.size} unmapped duplicate(s)")
                        for (dupId in toDelete) {
                            try {
                                provider.delete(
                                    ContentUris.withAppendedId(
                                        SyncUtils.asCallerSyncAdapter(CalendarContract.Calendars.CONTENT_URI, account),
                                        dupId
                                    ),
                                    null, null
                                )
                            } catch (e: Exception) {
                                SyncLog.w(TAG, "Failed to delete duplicate calendar $dupId", e)
                            }
                        }
                        ids.removeAll(toDelete.toSet())
                    }
                }
            }
            // Then a row kept for a calendar removed on Proton that is still here leaves its name's list for that
            // calendar's own key (CalendarRowClaims.listingKey): only that calendar takes it back, never another one
            // of its name, whose members would then get the events in it. Not one a listed calendar maps (a version up to
            // 2.1.0, installed over this one, reused it by name and left the marker), unless events kept for the removed
            // calendar still have their mappings: they sit in it, so it still goes back to that calendar
            // (CalendarRowClaims.listedAsKept).
            for ((id, name, marker) in keptRows) {
                if (!CalendarRowClaims.listedAsKept(id, marker, existingCalMappings.values, listedIds, eventCalendarIds)) continue
                if (existingLocalCalendars[name]?.remove(id) != true) continue
                existingLocalCalendars.getOrPut(CalendarRowClaims.listingKey(name, marker)) { mutableListOf() }.add(id)
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Failed to query existing local calendars: ${e.message}")
        }

        return existingLocalCalendars
    }

    /**
     * The rows of unmapped Android calendar [androidCalId] that hold something, or null when it cannot be read. Not a
     * deleted row, which an unmapped calendar can never send to Proton, and not one of the download's own cancelled-date
     * placeholders (cancelled, no _SYNC_ID, clean).
     */
    private fun calendarRowCount(provider: ContentProviderClient, account: Account, androidCalId: Long): Int? = try {
        val cancelled = CalendarContract.Events.STATUS_CANCELED
        provider.query(
            SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account),
            arrayOf(CalendarContract.Events._ID),
            "${CalendarContract.Events.CALENDAR_ID} = ? AND ${CalendarContract.Events.DELETED} = 0 AND (" +
                "${CalendarContract.Events.STATUS} IS NULL OR ${CalendarContract.Events.STATUS} != $cancelled OR " +
                "(${CalendarContract.Events._SYNC_ID} IS NOT NULL AND ${CalendarContract.Events._SYNC_ID} != '') OR " +
                "${CalendarContract.Events.DIRTY} = 1)",
            arrayOf(androidCalId.toString()),
            null
        )?.use { it.count }
    } catch (e: Exception) {
        SyncLog.w(TAG, "Could not count the events of calendar $androidCalId: ${e.message}")
        null
    }

    /** Proton's calendars for this account, or null when the list could not be read and the sync must stop. */
    private suspend fun fetchCalendarList(account: Account, syncResult: SyncResult): List<CalendarInfo>? {
        // Fetch calendar list from Proton
        val calendarsResponse = apiClient.getCalendars(account.name)
        if (!calendarsResponse.isSuccessful) {
            SyncLog.e(TAG, "Failed to fetch calendars: HTTP ${calendarsResponse.code()}${calendarsResponse.protonErrorSuffix()}")
            syncResult.stats.numIoExceptions++
            // Recorded, or the failure notification and the settings screen say only "Sync
            // incomplete" - the exact unhelpful string SyncUtils' swallowed-failure mechanism was
            // built to avoid, and which its KDoc names. The contacts sibling has always recorded
            // here and this one never did, so during a Proton outage a calendar failure
            // gave the user no reason at all while contacts named one.
            SyncUtils.recordSwallowedFailure(
                "calendar", account.name, "Failed to fetch calendars: HTTP ${calendarsResponse.code()}"
            )
            return null
        }

        val calendars = calendarsResponse.body()?.calendars ?: run {
            SyncLog.e(TAG, "Calendar list body null/empty for ${account.name} (HTTP ${calendarsResponse.code()}) - aborting calendar sync, NO events will download this run")
            syncResult.stats.numIoExceptions++
            SyncUtils.recordSwallowedFailure(
                "calendar", account.name,
                "Calendar list was empty (HTTP ${calendarsResponse.code()}); nothing downloaded"
            )
            return null
        }

        return calendars
    }

    /**
     * This run's primary-calendar decision ([PrimaryCalendarChooser]): Proton's default from settings/calendar, checked
     * against the full calendar list. Never throws and never fails the run; a settings read that fails or takes too
     * long is an Unknown decision, which writes nothing. Carries the Default calendar row's pick generation as read
     * just before the settings, so the settle pass keeps a choice made on that row during this run ([PrimaryCalendarPicks]).
     */
    private suspend fun decidePrimaryCalendar(
        account: Account,
        calendars: List<CalendarInfo>
    ): PrimaryCalendarChooser.Result {
        val userAddresses = keyManager.getAddressEmails(account.name)
        logCalendarMembership(calendars, userAddresses)
        val pickGeneration = PrimaryCalendarPicks.generation(account.name)
        val settings = fetchCalendarUserSettings(account)
        val result = PrimaryCalendarChooser.choose(calendars, userAddresses, settings).copy(pickGeneration = pickGeneration)
        if (PrimaryCalendarChooser.wantsAddressRefresh(result.decision, calendars, userAddresses)) {
            // The evidence ownMemberIdForWrites reads the same way: the next sync's preflight reads the account's
            // addresses again instead of waiting out the key cache. Nothing is requested, neither a sync nor, in this
            // run, another request.
            SyncUtils.invalidateKeyCache(account.name)
            SyncLog.i(TAG, "Primary calendar: a personal calendar lists members on none of the loaded addresses; the account's addresses are read again at the next sync")
        }
        return result
    }

    /** Verbose only: each calendar's raw data, with what the primary-calendar choice reads off our own member. */
    private fun logCalendarMembership(calendars: List<CalendarInfo>, userAddresses: Set<String>) {
        for (cal in calendars) {
            val own = ownMember(cal.members, userAddresses)
            SyncLog.d(
                TAG,
                "Calendar: id=${cal.id.take(20)}.., type=${cal.type}, owned=${isCalendarOwner(cal.members, userAddresses)}, " +
                    "own member flags=${own?.flags}, priority=${own?.priority}"
            )
        }
    }

    /**
     * Proton's calendar settings as the chooser reads them ([CalendarUserSettingsFetch]: Loaded with DefaultCalendarID,
     * which may be null, or Failed with the reason, within [CalendarUserSettingsFetch.TIMEOUT_MS]). Read-only, and never
     * thrown on, so the settings cost the run one request at most. In debug builds the default-calendar-fixture verb
     * may answer instead, and then nothing is asked.
     */
    private suspend fun fetchCalendarUserSettings(account: Account): PrimaryCalendarChooser.Settings {
        if (me.proton.sync.BuildConfig.DEBUG) {
            val raw = PreferenceManager.getDefaultSharedPreferences(context)
                .getString(SyncPreferences.debugDefaultCalendarFixtureKey(account.name), null)
            PrimaryCalendarDebug.fixtureSettings(raw)?.let {
                SyncLog.w(TAG, "settings/calendar not asked for ${account.name}: the debug fixture '$raw' answers")
                return it
            }
        }
        return CalendarUserSettingsFetch.fetch(apiClient, account.name)
    }

    /**
     * After the per-calendar loop: every row of this account brought to [run]'s decision, or to a choice made on the
     * Default calendar row during this run, through [PrimaryCalendarRows] (it reaches the rows the loop does not touch),
     * and the choice logged. Suspends only to read this account's calendar mappings, which say where the chosen calendar
     * sits, whatever the decision: a choice made on the row may name any calendar. The rest is [writePrimaryCalendar].
     */
    private suspend fun settlePrimaryCalendar(
        account: Account,
        provider: ContentProviderClient,
        run: PrimaryCalendarRun
    ) {
        var mappingError: String? = null
        val mappings = try {
            calendarSyncDao.getAllByAccount(account.name)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            mappingError = e.message ?: e.javaClass.simpleName
            null
        }
        writePrimaryCalendar(account, provider, run, mappings, mappingError)
    }

    /**
     * The non-suspend part of [settlePrimaryCalendar], under [PrimaryCalendarPicks.lock], so it and a choice made on the
     * Default calendar row never interleave. [PrimaryCalendarPicks.settle] says what to write: a pick made since this
     * run read Proton's settings is kept over the run's own decision; otherwise the target is
     * [PrimaryCalendarRows.targetFor]'s, from where the chosen calendar sits by [mappings] (this account's calendar
     * mappings; null when they could not be read, and then [mappingError] says why, and nothing is written). The
     * decision's name is [DefaultCalendarChoices.nameOf]'s, the one the row shows, worked out before the lock. Logs it
     * as [writeSettled] does, and a W line when nothing was written because the decision is unknown. Never throws.
     */
    private fun writePrimaryCalendar(
        account: Account,
        provider: ContentProviderClient,
        run: PrimaryCalendarRun,
        mappings: List<CalendarSyncEntity>?,
        mappingError: String?
    ) {
        val primary = run.result
        val decision = primary.decision
        val chosenId = (decision as? PrimaryCalendarChooser.Decision.Known)?.protonCalendarId
        val decisionName = chosenId?.let { id ->
            val calendar = primary.candidates.firstOrNull { it.id == id }
            DefaultCalendarChoices.nameOf(
                calendar, ownMember(calendar?.members, keyManager.getAddressEmails(account.name)),
                mappings?.firstOrNull { it.protonCalendarId == id }?.displayName, account.name
            )
        }
        val rows = mappings?.map { it.protonCalendarId to it.androidCalendarId }
        synchronized(PrimaryCalendarPicks.lock(account.name)) {
            val pick = PrimaryCalendarPicks.since(account.name, primary.pickGeneration)
            val settle = PrimaryCalendarPicks.settle(decision, decisionName, pick) { id ->
                PrimaryCalendarRows.locate(id, rows, run.liveProtonIds)
            }
            if (settle == null) {
                val unknown = decision as PrimaryCalendarChooser.Decision.Unknown
                SyncLog.w(
                    TAG,
                    "Primary calendar left as it was: " + when (unknown.reason) {
                        PrimaryCalendarChooser.UnknownReason.SETTINGS_FAILED -> "settings/calendar failed (${unknown.detail})"
                        PrimaryCalendarChooser.UnknownReason.NO_OWN_MEMBER -> unknown.detail
                        PrimaryCalendarChooser.UnknownReason.PARTIAL_ADDRESSES -> unknown.detail
                    }
                )
                return
            }
            writeSettled(account, provider, settle, mappingError)
        }
    }

    /**
     * [settle] written and logged, under [PrimaryCalendarPicks.lock]: one line naming the chosen calendar and the reason,
     * or the kept pick (a W line when no row could be made primary for it; when its calendar has no row yet, the rows
     * follow this run's own decision, [PrimaryCalendarPicks.Settle.followsRun], and a W line says so when that
     * decision's row turns out not to be one of the account's, so no row is primary), a "moved" line when the run's own
     * decision differs from the last one, and the record kept for the next run ([PrimaryCalendarMemory]). Mappings that
     * could not be read write nothing: the rows the loop touched carry this run's decision already and the others keep
     * what they store; taking it as "no row" would clear the 1 the loop just wrote.
     */
    private fun writeSettled(
        account: Account,
        provider: ContentProviderClient,
        settle: PrimaryCalendarPicks.Settle,
        mappingError: String?
    ) {
        val last = settle.last
        val chosenId = last.protonCalendarId
        val reason = PrimaryCalendarChooser.Reason.entries.firstOrNull { it.name == last.reason }?.text ?: last.reason
        // The calendar's name only with Verbose logging, else its id (LogNames).
        val shownCalendar = me.proton.sync.LogNames.calendar(last.name, chosenId?.take(8))
        val what = if (settle.keptPick) "kept $shownCalendar, set from the Default calendar row during this sync"
            else "$shownCalendar ($reason)"
        if (settle.chosen is PrimaryCalendarRows.ChosenRow.Unreadable) {
            SyncLog.w(
                TAG,
                "Primary calendar: $what; this account's calendar mappings could not be read ($mappingError), so " +
                    if (settle.keptPick) "the rows the calendar loop touched carry this run's own decision and the " +
                        "others were left as they were, until the next calendar sync settles them"
                    else "the rows the calendar loop did not touch were left as they were"
            )
            return
        }
        val target = settle.target
        var writeError: String? = null
        val applied = try {
            PrimaryCalendarRows.apply(provider, account, target)
        } catch (e: Exception) {
            writeError = e.message ?: e.javaClass.simpleName
            null
        }
        val found = settle.chosen as? PrimaryCalendarRows.ChosenRow.Found
        val rowId = (target as? PrimaryCalendarRows.Target.Primary)?.androidCalId
        when {
            chosenId == null -> SyncLog.i(TAG, "Primary calendar: none ($reason)")
            found != null && found.sharedWith > 0 -> SyncLog.w(
                TAG,
                "Primary calendar: $what, but its row ${found.androidCalId} also holds ${found.sharedWith} other " +
                    "calendar(s) on Proton, so no row is primary"
            )
            // Whether the run's own row is the account's shows only now: the write found it is not among its rows.
            settle.followsRun && applied?.chosenRowFound == false -> SyncLog.w(
                TAG,
                "Primary calendar: $what; its calendar has no row on this phone yet, and this run's own decision names " +
                    "row $rowId, which is not one of this account's calendars, so no row is primary until a sync brings it down"
            )
            settle.followsRun -> SyncLog.i(
                TAG,
                "Primary calendar: $what; its calendar has no row on this phone yet, so the rows follow this run's own " +
                    "decision (row $rowId) until a sync brings it down"
            )
            target !is PrimaryCalendarRows.Target.Primary -> SyncLog.i(
                TAG, "Primary calendar: $what; its calendar has no row on this phone yet, so the rows were left as they were"
            )
            rowId == null -> SyncLog.i(TAG, "Primary calendar: $what, but it has no row on this phone yet, so no row is primary")
            applied?.chosenRowFound == false -> SyncLog.w(
                TAG,
                "Primary calendar: $what, but its mapping names row $rowId, which is not one of this account's " +
                    "calendars, so no row is primary"
            )
            else -> SyncLog.i(TAG, "Primary calendar: $what")
        }
        when {
            writeError != null -> SyncLog.w(TAG, "Primary calendar: could not write the flag on this account's calendar rows: $writeError")
            applied == null -> SyncLog.w(TAG, "Primary calendar: this account's calendar rows could not be read, so the rows the calendar loop did not touch were not checked")
            applied.writes.isNotEmpty() -> SyncLog.i(
                TAG,
                "Primary calendar: the clean-up pass set IS_PRIMARY on ${applied.writes.size} row(s): " +
                    applied.writes.joinToString { "${it.id}=${it.value}" }
            )
        }

        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val key = SyncPreferences.primaryCalendarLastKey(account.name)
        val stored = prefs.getString(key, null)
        val previous = PrimaryCalendarMemory.decode(stored)
        if (!settle.keptPick && PrimaryCalendarMemory.moved(previous, last)) {
            // The record keeps no name, so the earlier calendar shows by its id; this run's by its name only with Verbose logging.
            fun shown(id: String?, n: String?) = if (id == null) "none" else me.proton.sync.LogNames.calendar(n, id.take(8))
            SyncLog.i(TAG, "Primary calendar moved: ${shown(previous?.protonCalendarId, previous?.name)} -> ${shown(chosenId, last.name)}")
        }
        // The row that holds the choice: none when the mapping names a row that is not this account's, and none for a
        // kept pick whose calendar has no row yet (the rows then follow this run's own decision). After a failed write
        // it is still the row chosen here, which for a kept pick the calendar loop may not have marked.
        val heldBy = last.androidCalId?.takeIf { applied?.chosenRowFound != false }
        val now = PrimaryCalendarMemory.encode(last.copy(androidCalId = heldBy))
        if (now != stored) prefs.edit().putString(key, now).apply()
    }

    private suspend fun applyBulkDeletionRestore(account: Account, provider: ContentProviderClient) {
        // Bulk-deletion "Keep on Proton" recovery: the user chose to keep the events that had
        // vanished locally. Re-download ONLY the affected calendars: wipe each one's local events
        // + its event mappings + its calendar mapping (so it re-reads as "changed" instead of
        // "unchanged-skip"), then the download below re-creates them from Proton. Untouched
        // calendars keep their mappings and aren't re-downloaded. The re-created events are on the
        // phone again when reconcileDeletedEvents runs, so it finds none of them missing.
        // Only the rows that came from Proton go (PhoneOnlyRows): the download brings those back, and nothing brings back
        // an event that exists only on this phone (not sent yet, waiting for the user's choice, kept here).
        // Nor the deletions the user confirmed with "Delete on Proton" that are still pending: Keep answered a question
        // that did not show them, so they keep their mappings, and the pass sends them as confirmed (B-020, 2.2.10;
        // BulkDeletionGuard.keptByRestore). Until 2.2.10 they came back here and lost their confirmation silently.
        val restoreCals = BulkDeletionGuard.consumeRestore(context, account.name)
        if (restoreCals != null && restoreCals.isNotEmpty()) {
            SyncLog.i(TAG, "Bulk-deletion restore for ${account.name}: re-downloading ${restoreCals.size} affected calendar(s)")
            val confirmed = BulkDeletionGuard.confirmedIds(context, account.name)
            for (protonCalId in restoreCals) {
                val mappings = calendarEventSyncDao.getAllByCalendar(account.name, protonCalId)
                val rowsById = mappings.associate { it.protonEventId to it.androidEventId }
                val kept = BulkDeletionGuard.keptByRestore(rowsById, confirmed) { existingEventRowIds(provider, account, it) }
                val androidCalId = calendarSyncDao.getByProtonId(account.name, protonCalId)?.androidCalendarId
                if (androidCalId != null) {
                    val mappedIds = mappings.mapNotNullTo(HashSet()) { it.androidEventId }
                    deleteProtonRowsOfCalendar(provider, account, androidCalId, protonCalId, mappedIds)?.let { (removed, stayed, keptOwn) ->
                        SyncLog.i(
                            TAG,
                            "Restore: removed $removed row(s) of calendar $protonCalId that came from Proton; $stayed " +
                                "event(s) that exist only on this phone stay; $keptOwn occurrence(s) this account deleted " +
                                "as a guest stay deleted"
                        )
                    }
                }
                forgetRestoredMappings(account, protonCalId, mappings, kept)
                calendarSyncDao.deleteByProtonId(account.name, protonCalId)
            }
        }
    }

    /**
     * The event mappings of [protonCalId], a calendar "Keep on Proton" downloads again ([applyBulkDeletionRestore]),
     * wiped, but those of [kept]: the deletions confirmed with "Delete on Proton" still pending in it, which stay off
     * the phone and confirmed (BulkDeletionGuard.keptByRestore; B-020, 2.2.10). By id, 400 per statement, when any is
     * kept.
     */
    private suspend fun forgetRestoredMappings(
        account: Account,
        protonCalId: String,
        mappings: List<CalendarEventSyncEntity>,
        kept: Set<String>
    ) {
        if (kept.isEmpty()) {
            calendarEventSyncDao.deleteByCalendar(account.name, protonCalId)
            return
        }
        for (chunk in mappings.map { it.protonEventId }.filter { it !in kept }.chunked(400)) {
            calendarEventSyncDao.deleteByProtonIds(account.name, chunk)
        }
        SyncLog.i(
            TAG,
            "Restore: ${kept.size} deletion(s) of calendar $protonCalId confirmed with Delete on Proton keep their " +
                "mapping: they stay off the phone and are sent as confirmed"
        )
    }

    /**
     * Deletes, as the sync adapter (a hard delete, nothing is sent to Proton), the rows of calendar [androidCalId] that
     * came from Proton ([PhoneOnlyRows.isFromProton]: one of [mappedIds], or a _SYNC_ID or ORIGINAL_SYNC_ID), 400 per
     * batch, and returns how many went, how many stayed as the phone's own, and how many of this account's own exclusions
     * of a series it was invited to stayed, or null when the rows could not be read or deleted (logged; the restore's
     * re-download then meets the rows that are still there, as the orphan reclaim knows them).
     *
     * Those exclusions (GuestExclusions.MARK) carry their series' ORIGINAL_SYNC_ID and so look like Proton's, but Proton
     * keeps none of them: deleted here, the guest's deleted occurrences came back on the phone for good (review finding
     * CAL-DL-2). They stay, linked to the series by that id: the provider points their ORIGINAL_ID at the series' new row
     * when the download inserts it again, its insert writes their dates into its EXDATE column with no placeholder beside
     * them ([keptGuestExclusions]), and the duplicate sweep leaves them until then (OrphanPlaceholders.pick). For that their
     * series are recorded as awaited in calendar [protonCalId] (AwaitedSeries; review finding R7-CALDL-REV-1: through it
     * the sweep left them only while the series' download counted a failure, and a passing one counts none), written to
     * disk before any row goes; a record that cannot be written leaves every row of the calendar as it is (null, logged),
     * as rows that cannot be read do.
     */
    private fun deleteProtonRowsOfCalendar(
        provider: ContentProviderClient,
        account: Account,
        androidCalId: Long,
        protonCalId: String,
        mappedIds: Set<Long>
    ): Triple<Int, Int, Int>? = try {
        val uri = SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account)
        val fromProton = ArrayList<Long>()
        var stayed = 0
        var keptOwn = 0
        // The series whose exclusions stay: their download is awaited (R7-CALDL-REV-1).
        val awaited = LinkedHashSet<String>()
        provider.query(
            uri,
            arrayOf(
                CalendarContract.Events._ID, CalendarContract.Events._SYNC_ID, CalendarContract.Events.ORIGINAL_SYNC_ID,
                GuestExclusions.MARK_COLUMN
            ),
            "${CalendarContract.Events.CALENDAR_ID} = ?",
            arrayOf(androidCalId.toString()),
            null
        )?.use { c ->
            fun text(i: Int) = if (c.getType(i) == Cursor.FIELD_TYPE_STRING) c.getString(i) else null
            while (c.moveToNext()) {
                val id = c.getLong(0)
                when (PhoneOnlyRows.restoreOf(id, text(1), text(2), text(3), mappedIds)) {
                    PhoneOnlyRows.Restore.DELETE -> fromProton.add(id)
                    PhoneOnlyRows.Restore.PHONE_ONLY -> stayed++
                    PhoneOnlyRows.Restore.GUEST_EXCLUSION -> {
                        keptOwn++
                        text(2)?.takeIf { it.isNotBlank() }?.let { awaited.add(it) }
                    }
                }
            }
        } ?: throw IllegalStateException("no cursor")
        if (awaited.isNotEmpty() &&
            !AwaitedSeries.add(PreferenceManager.getDefaultSharedPreferences(context), account.name, protonCalId, awaited)
        ) {
            throw IllegalStateException("the series whose exclusions stay could not be recorded; no row was deleted")
        }
        var removed = 0
        for (chunk in fromProton.chunked(400)) {
            removed += provider.delete(
                uri,
                "${CalendarContract.Events._ID} IN (${chunk.joinToString(",") { "?" }})",
                chunk.map { it.toString() }.toTypedArray()
            )
        }
        Triple(removed, stayed, keptOwn)
    } catch (e: Exception) {
        SyncLog.w(TAG, "Restore: failed to clear the events from Proton of calendar $androidCalId: ${e.message}")
        null
    }

    /**
     * Server-to-local deletion confirmation (RemoteDeletionGuard). The per-calendar passes above held any suspicious
     * server-side deletions; the ones the user confirmed with "Delete from phone" are removed here, skip-proof: by stored
     * id, so it works even if every calendar was unchanged-skipped on this run. Then the prompt is (re)shown while a
     * question waits, or taken down.
     *
     * Since 2.2.10 (related to B-020) a confirmed removal that fails stays confirmed and is tried again at every sync,
     * never asked about again, until it is removed or no longer needs removing; its failures count B-018's strikes, the
     * first three fail their run and from the third on the lasting notice names the event ([settleEventRemovalFailures]).
     * Until then the answer was cleared after this pass whatever happened: an event the phone could not remove lost it,
     * and a removed calendar's events, or ten or more events that were still half the mappings, were asked about again.
     */
    private suspend fun applyConfirmedRemoteDeletions(
        account: Account,
        provider: ContentProviderClient,
        syncResult: SyncResult
    ) {
        val gType = RemoteDeletionGuard.TYPE_CALENDAR
        val confirmed = RemoteDeletionGuard.confirmedIds(context, gType, account.name)
        if (confirmed.isNotEmpty()) {
            var deleted = 0
            val failed = HashSet<String>()
            for (protonId in confirmed) {
                val mapping = calendarEventSyncDao.getByProtonId(account.name, protonId) ?: continue
                val evId = mapping.androidEventId ?: continue
                val androidCalId = calendarSyncDao.getByProtonId(account.name, mapping.protonCalendarId)?.androidCalendarId
                try {
                    // As in deleteVanishedEvents: a row another mapping still names keeps living, only this mapping goes.
                    if (calendarEventSyncDao.protonIdsOfRow(account.name, evId).any { it !in confirmed }) {
                        calendarEventSyncDao.deleteByProtonId(account.name, protonId)
                        SyncLog.w(TAG, "Kept row $evId of confirmed deletion $protonId: another mapping still names it")
                        continue
                    }
                    // As in deleteVanishedEvents: a single edit whose deletion this phone began keeps its row (2.2.10).
                    if (!singleEditDeletionBegun(provider, evId) && deleteEventRow(provider, account, evId, androidCalId) > 0) deleted++
                    calendarEventSyncDao.deleteByProtonId(account.name, protonId)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    SyncLog.e(TAG, "Failed to delete confirmed event $protonId", e)
                    reportEventRemovalFailed(account.name, syncResult, protonId, e)
                    failed += protonId
                    continue
                }
                if (androidCalId != null) purgeAfterDelete(provider, account, androidCalId, protonId)
            }
            if (deleted > 0) syncResult.stats.numDeletes += deleted
            SyncLog.i(
                TAG,
                "Applied $deleted confirmed server-side event deletion(s) for ${account.name}" +
                    if (failed.isEmpty()) "" else "; ${failed.size} could not be removed and stay confirmed, tried again at the next sync"
            )
            // Those removed, or with nothing left to remove, are settled; the failed ones keep their answer.
            RemoteDeletionGuard.settleConfirmed(context, gType, account.name, confirmed, failed)
        }
        RemoteDeletionGuard.promptStoredQuestion(context, gType, account.name)
        settleEventRemovalFailures(account, provider)
    }

    /**
     * An event gone from Proton that this phone could not remove ([cause]: the provider's failure; 2.2.10, B-018 for the
     * calendar): one more strike (EventRemovalFailures). The first [EventRemovalFailures.MAX_REPORTED_FAILURES] fail the
     * run with the reason; later ones are logged, and the lasting notice names the event ([settleEventRemovalFailures]).
     * Returns whether this one fails the run, which the deletion pass reads to keep its calendar's cursor unsaved, so the
     * next sync tries again. Calendars run in parallel: the stats are counted under their lock. Non-suspend.
     */
    private fun reportEventRemovalFailed(accountName: String, syncResult: SyncResult, protonId: String, cause: Exception): Boolean {
        val failures = EventRemovalFailures.recordFailure(PreferenceManager.getDefaultSharedPreferences(context), accountName, protonId)
        if (EventRemovalFailures.failsRun(failures)) {
            synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ }
            SyncUtils.recordSwallowedFailure("calendar", accountName, EventRemovalFailures.REASON, cause)
            return true
        }
        SyncLog.w(
            TAG,
            "Event $protonId could not be removed from the phone $failures times; it is tried again, and no longer fails " +
                "the sync after ${EventRemovalFailures.MAX_REPORTED_FAILURES}"
        )
        return false
    }

    /**
     * After every removal of the run (2.2.10, B-018 for the calendar): the failures counted for events whose mapping no
     * longer names a row (removed by another path, or their calendar data wiped) or that the user kept with "Keep on
     * phone" are forgotten (EventRemovalFailures.retainStillToRemove), and the lasting notice is posted when an event
     * reached its third failure since a sync last settled it, brought up to date while still shown when one left, and
     * withdrawn once none is left (EventRemovalFailures.notice, the contacts' rule). Each event is named as the
     * rejected-events notice names it ([rejectedEventTitle] of its row's title), once per title; titles appear in the
     * notification only, never in the log. A mapping read that fails changes nothing: the next sync settles it.
     */
    private suspend fun settleEventRemovalFailures(account: Account, provider: ContentProviderClient) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val counted = EventRemovalFailures.counts(prefs, account.name).keys
        if (counted.isEmpty() && EventRemovalFailures.noticedIds(prefs, account.name).isEmpty()) return
        val rows = HashMap<String, Long>()
        try {
            for (chunk in counted.chunked(400)) {
                calendarEventSyncDao.mappedRows(account.name, chunk).forEach { rows[it.protonEventId] = it.androidEventId }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncLog.w(TAG, "The events this phone could not remove were not checked: the mappings could not be read (${e.javaClass.simpleName})")
            return
        }
        noticeFailedEventRemovals(account.name, provider, rows)
    }

    /**
     * [settleEventRemovalFailures]'s decision, given [rows], the Proton id to the row of each counted event still mapped
     * to one. Off the suspend function, for the ART limits.
     */
    private fun noticeFailedEventRemovals(accountName: String, provider: ContentProviderClient, rows: Map<String, Long>) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        // Kept ones here too, at every sync: their calendar's pass, which also drops them, waits for a change on Proton.
        EventRemovalFailures.retainStillToRemove(
            prefs, accountName, rows.keys, RemoteDeletionGuard.keptIds(context, RemoteDeletionGuard.TYPE_CALENDAR, accountName)
        )
        val now = EventRemovalFailures.givenUp(prefs, accountName)
        val notice = EventRemovalFailures.notice(EventRemovalFailures.noticedIds(prefs, accountName), now) {
            SyncNotificationHelper.isEventRemovalsFailedShown(context, accountName)
        }
        if (notice == me.proton.sync.contacts.ContactDeletionFailures.Notice.CANCEL) {
            SyncNotificationHelper.cancelEventRemovalsFailed(context, accountName)
        } else if (notice == me.proton.sync.contacts.ContactDeletionFailures.Notice.POST) {
            SyncNotificationHelper.notifyEventRemovalsFailed(
                context, accountName,
                now.mapNotNull { rows[it] }.map { rejectedEventTitle(localEventTitle(provider, it)) }.distinct()
            )
        }
        EventRemovalFailures.rememberNoticed(prefs, accountName, now)
    }

    private suspend fun removeCalendarsGoneFromServer(
        account: Account,
        provider: ContentProviderClient,
        jobs: List<CalendarJob>,
        serverBackedAndroidCalIds: Set<Long>,
        existingCalMappings: Map<String, CalendarSyncEntity>,
        serverCalIds: Set<String>
    ) {
        // Remove calendars no longer on server — but NEVER delete an Android calendar that a still-
        // present Proton calendar is now using. Delete+recreate under the same name gives the new
        // calendar a new protonId over the SAME Android calendar; deleting it here would wipe the
        // freshly-synced calendar (and all its events) with no prompt. Those events were already
        // re-keyed to the new id during setup, so for the reused case we only drop the stale mapping.
        // Not just the jobs: a calendar whose keys failed has no job this run, and treating its Android row
        // as orphaned is how a delete-and-recreate ends up proposing to wipe a calendar that is alive.
        val liveAndroidCalIds = jobs.map { it.androidCalId }.toSet() + serverBackedAndroidCalIds
        // New events the user published to a calendar removed here before they went up: they wait again, and are asked about.
        val waitingAgain = ArrayList<Long>()
        for ((protonId, mapping) in existingCalMappings) {
            val androidCalId = mapping.androidCalendarId
            if (protonId in serverCalIds || androidCalId == null) continue
            // "Remove older events" chosen for this calendar goes with its mapping, at each deleteByProtonId below, and
            // not while its events are only held: a holiday calendar joined again or a shared one shared again comes
            // back under the same Proton id, and must find its choice.
            fun forgetTrimChoice() = RangeTrimRunner.forgetCalendar(
                androidx.preference.PreferenceManager.getDefaultSharedPreferences(context), account.name, protonId
            )
            if (androidCalId in liveAndroidCalIds) {
                // Android calendar reused by a live Proton calendar — keep the calendar + its events;
                // just drop the obsolete mapping (events were moved to the new id during setup).
                calendarSyncDao.deleteByProtonId(account.name, protonId)
                forgetTrimChoice()
                SyncLog.w(TAG, "Not deleting Android calendar $androidCalId for removed Proton calendar $protonId - it is reused by a live calendar (delete+recreate same name)")
                continue
            }
            // Genuine calendar removal (Proton calendar gone, Android calendar not reused). ASK before
            // wiping a whole calendar's worth of events: hold them in the shared (account-level)
            // RemoteDeletionGuard and prompt. This always prompts for a non-empty removed calendar
            // (unlike a per-event shrink, which only prompts past ABS_MIN): a whole-calendar wipe is
            // always worth confirming. Held events share ONE Delete/Keep decision with any per-event
            // shrink held in the same run (account-level guard). The (now-empty) Android calendar row is
            // deleted only once its events are gone, so "Keep on phone" preserves BOTH events and calendar.
            val gType = RemoteDeletionGuard.TYPE_CALENDAR
            val calEventMappings = calendarEventSyncDao.getAllByCalendar(account.name, protonId)
            val keptHere = RemoteDeletionGuard.keptIds(context, gType, account.name)
            val nonKept = calEventMappings.filter { it.androidEventId != null && it.protonEventId !in keptHere }
                .mapTo(LinkedHashSet()) { it.protonEventId }
            val step = removedCalendarStep(nonKept, RemoteDeletionGuard.confirmedIds(context, gType, account.name))
            if (step.ask.isNotEmpty()) {
                // Hold + prompt: leave the calendar and its events in place until the user decides. The prompt shows the
                // question as stored (2.2.10): an answer given since the step was read holds nothing more, and posting
                // anyway showed a prompt for no event whose buttons did nothing.
                RemoteDeletionGuard.addPending(context, gType, account.name, step.ask)
                RemoteDeletionGuard.promptStoredQuestion(context, gType, account.name)
                SyncLog.w(TAG, "Held removal of calendar $protonId (${step.ask.size} event(s)) awaiting confirmation")
                continue
            }
            if (step.waiting.isNotEmpty()) {
                // Confirmed with "Delete from phone", but the phone could not remove them yet (2.2.10): the confirmed
                // pass above tries them again at every sync, without asking, and the calendar stays until they are gone.
                // Until 2.2.10 they were tried once more here, through Events/<id>, which ignores the account, then
                // asked about again.
                SyncLog.w(TAG, "Calendar $protonId removed on Proton: ${step.waiting.size} confirmed event(s) not removed yet; it stays until they are")
                continue
            }
            // Nothing left to remove: drop the calendar row unless kept events still live on it.
            if (calendarEventSyncDao.getAllByCalendar(account.name, protonId).isNotEmpty()) {
                // Kept events remain — preserve the Android calendar + its events, but drop the stale
                // Proton calendar mapping so we don't re-evaluate (and re-prompt for) a calendar that no
                // longer exists on Proton on every future sync. Marked first: only this calendar maps it again.
                markKeptCalendarRow(provider, account, androidCalId, protonId)
                waitingAgain.addAll(unpublishUnmappedRow(account, androidCalId, "calendar $protonId was removed on Proton before they went up"))
                calendarSyncDao.deleteByProtonId(account.name, protonId)
                forgetTrimChoice()
                SyncLog.w(TAG, "Calendar $protonId removed on Proton but kept event(s) remain - keeping them locally, dropping the stale mapping")
            } else {
                // Deleting the Android calendar takes every row in it along (the provider's calendar_cleanup trigger),
                // and a row that exists only on this phone (not sent yet, waiting for the user's choice in a calendar
                // someone shared, kept here) has no other copy. So Proton's leftovers go first, and the calendar stays,
                // unmapped, while rows of its own remain (or their number cannot be read).
                deleteLeftoverProtonRows(provider, account, androidCalId)
                val phoneOnly = phoneOnlyRowCount(provider, account, androidCalId)
                val keepRow = PhoneOnlyRows.keepRemovedCalendarRow(phoneOnly)
                try {
                    if (!keepRow) {
                        provider.delete(
                            ContentUris.withAppendedId(
                                SyncUtils.asCallerSyncAdapter(CalendarContract.Calendars.CONTENT_URI, account),
                                androidCalId
                            ),
                            null, null
                        )
                    } else {
                        // Kept: only this calendar maps the row again (a re-share), never another one of its name. What
                        // the user published to it and had not gone up can go nowhere now, and waits for a choice again.
                        markKeptCalendarRow(provider, account, androidCalId, protonId)
                        waitingAgain.addAll(unpublishUnmappedRow(account, androidCalId, "calendar $protonId was removed on Proton before they went up"))
                    }
                    // Kept or deleted, the calendar is no longer Proton's: its mapping goes either way.
                    calendarSyncDao.deleteByProtonId(account.name, protonId)
                    forgetTrimChoice()
                    calendarEventSyncDao.deleteByCalendar(account.name, protonId)
                    if (keepRow) {
                        SyncLog.w(
                            TAG,
                            "Calendar $protonId was removed on Proton, but ${phoneOnly ?: "an unknown number of"} event(s) " +
                                "exist only on this phone: keeping the calendar here"
                        )
                    } else {
                        SyncLog.i(TAG, "Removed calendar $protonId (androidId=$androidCalId) from phone")
                    }
                } catch (e: Exception) {
                    SyncLog.e(TAG, "Failed to delete calendar $protonId", e)
                }
            }
        }
        settleKeptCalendarRows(account, provider, serverCalIds, askAgain = waitingAgain.firstOrNull())
    }

    /**
     * After the calendars gone from Proton are settled: a row kept on this phone for one of them ([markKeptCalendarRow])
     * goes once nothing keeps it ([PhoneOnlyRows.removeKeptCalendarRow]; [serverCalIds] are the calendars Proton listed
     * this run), so it does not stay for good, empty, unmapped and writable in every calendar app, where nothing written
     * could reach Proton. Then the prompts of the new events a removal sent back to waiting are posted, [askAgain] (the
     * first of them) with an alert: what the user published there cannot go up any more. A mapping read that fails
     * keeps every row and posts nothing (logged); the next refresh posts the prompts.
     */
    private suspend fun settleKeptCalendarRows(
        account: Account,
        provider: ContentProviderClient,
        serverCalIds: Set<String>,
        askAgain: Long?
    ) {
        val kept = keptCalendarRows(provider, account)
        if (kept.isEmpty() && askAgain == null) return
        try {
            val mappedRows = calendarSyncDao.getAllByAccount(account.name).mapNotNullTo(HashSet()) { it.androidCalendarId }
            for ((androidCalId, protonId) in kept) {
                val keptEvents = calendarEventSyncDao.getAllByCalendar(account.name, protonId).size
                removeKeptCalendarRowIfEmpty(provider, account, androidCalId, protonId, serverCalIds, androidCalId in mappedRows, keptEvents)
            }
            if (askAgain != null) {
                val mappedEvents = calendarEventSyncDao.androidEventIdsByAccount(account.name).toHashSet()
                NewEventHolds.refreshPrompts(context, provider, account, mappedRows, mappedEvents, alertId = askAgain)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncLog.w(TAG, "The calendars kept on this phone for ${account.name} were not checked: the mappings could not be read (${e.javaClass.simpleName})")
        }
    }

    /**
     * This account's calendar rows that carry [markKeptCalendarRow]'s marker: row id to the removed Proton calendar it
     * was. Empty when they cannot be read, or the provider refuses CAL_SYNC1 ([keptRowsQuery] logs that).
     */
    private fun keptCalendarRows(provider: ContentProviderClient, account: Account): Map<Long, String> {
        val out = LinkedHashMap<Long, String>()
        try {
            keptRowsQuery(provider, account)?.use { c ->
                while (c.moveToNext()) {
                    if (c.columnCount < 3 || c.getType(2) != Cursor.FIELD_TYPE_STRING) continue
                    CalendarRowClaims.keptFor(c.getString(2))?.let { out[c.getLong(0)] = it }
                }
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "The calendar rows of ${account.name} kept for calendars removed on Proton could not be read: ${e.message}")
        }
        return out
    }

    /**
     * Deletes kept calendar row [androidCalId] (Proton calendar [protonId], removed there) when nothing keeps it
     * ([PhoneOnlyRows.removeKeptCalendarRow], from the two counts read just before), with the sync adapter's delete the
     * removal itself uses. The provider's calendar_cleanup trigger then takes only what the counts leave out: tombstones,
     * which an unmapped calendar can never send, and the download's cancelled-date placeholders.
     */
    private fun removeKeptCalendarRowIfEmpty(
        provider: ContentProviderClient,
        account: Account,
        androidCalId: Long,
        protonId: String,
        serverCalIds: Set<String>,
        rowMapped: Boolean,
        keptEventMappings: Int
    ) {
        val live = calendarRowCount(provider, account, androidCalId)
        val phoneOnly = phoneOnlyRowCount(provider, account, androidCalId)
        if (!PhoneOnlyRows.removeKeptCalendarRow(protonId, serverCalIds, rowMapped, keptEventMappings, live, phoneOnly)) return
        try {
            provider.delete(
                ContentUris.withAppendedId(SyncUtils.asCallerSyncAdapter(CalendarContract.Calendars.CONTENT_URI, account), androidCalId),
                null, null
            )
            SyncLog.i(TAG, "Removed calendar row $androidCalId from the phone: kept since calendar $protonId was removed on Proton, and nothing is left in it")
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not remove calendar row $androidCalId, kept since calendar $protonId was removed on Proton: ${e.message}")
        }
    }

    /**
     * New events the user published to calendar row [androidCalId] that can go nowhere now, the row having no mapping
     * any more ([why]): back to waiting (NewEventHoldStore.unpublishCalendar), so the user is asked again, with Move and
     * Keep (Publish only once a re-share maps the calendar again). Returns their event ids, oldest first, for the prompt.
     */
    private fun unpublishUnmappedRow(account: Account, androidCalId: Long, why: String): List<Long> {
        val again = NewEventHoldStore.unpublishCalendar(PreferenceManager.getDefaultSharedPreferences(context), account.name, androidCalId)
        if (again.isNotEmpty()) {
            SyncLog.w(TAG, "${again.size} new event(s) published to calendar row $androidCalId of ${account.name} wait for the user's choice again: $why")
        }
        return again.map { it.eventId }
    }

    /**
     * Deletes the rows of calendar [androidCalId] that came from Proton ([PhoneOnlyRows.FROM_PROTON_SQL]: a _SYNC_ID or
     * an ORIGINAL_SYNC_ID), as the sync adapter, so nothing is sent to Proton. For a calendar removed on Proton, before
     * its rows of its own decide whether it stays. Returns how many went, or null when it failed (logged).
     */
    private fun deleteLeftoverProtonRows(provider: ContentProviderClient, account: Account, androidCalId: Long): Int? = try {
        provider.delete(
            SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account),
            "${CalendarContract.Events.CALENDAR_ID} = ? AND ${PhoneOnlyRows.FROM_PROTON_SQL}",
            arrayOf(androidCalId.toString())
        )
    } catch (e: Exception) {
        SyncLog.w(TAG, "Could not remove Proton's rows of removed calendar $androidCalId: ${e.message}")
        null
    }

    /**
     * Marks calendar [androidCalId], removed on Proton as [protonId] but kept on this phone, with the calendar it was
     * ([CalendarRowClaims.keptForMarker], in its CAL_SYNC1): only that calendar maps the row again, never another one
     * of its name, so the events in it that never reached Proton cannot go up somewhere else. Logged when it fails;
     * returns whether the row was written.
     */
    private fun markKeptCalendarRow(provider: ContentProviderClient, account: Account, androidCalId: Long, protonId: String): Boolean = try {
        provider.update(
            ContentUris.withAppendedId(SyncUtils.asCallerSyncAdapter(CalendarContract.Calendars.CONTENT_URI, account), androidCalId),
            ContentValues().apply { put(CalendarContract.Calendars.CAL_SYNC1, CalendarRowClaims.keptForMarker(protonId)) },
            null, null
        ) > 0
    } catch (e: Exception) {
        SyncLog.w(TAG, "Could not mark calendar $androidCalId as kept for removed calendar $protonId (${e.message}): another calendar of its name could take it over")
        false
    }

    /**
     * Marks the calendar rows that a version up to 2.1.0 kept on this phone for a calendar removed on Proton ("Keep on
     * phone"), which carry no kept-for marker ([markKeptCalendarRow]), before the rows are listed by name
     * ([readAndDedupeLocalCalendars]): so another calendar of that name, someone else's above all, never takes one over
     * with the events in it that never reached Proton. Such a row still holds the events that version kept, whose
     * mappings name the removed calendar ([CalendarRowClaims.removedCalendarsWithEvents], by [existingCalMappings] and
     * [listedIds], this run's calendar list). Once marked it is a row this version keeps: only that calendar maps it
     * again, and it goes once nothing keeps it ([settleKeptCalendarRows]). Never a row a calendar uses: one a calendar
     * mapping points at, or, for a listed calendar without one (the run of a Local to Remote re-sync), one its mapped
     * events sit in ([eventsOfListedWithoutMapping]). Suspends only for the event mappings, and reads nothing more while
     * no removed calendar left mapped events behind or each such one has its marked row; the provider part is
     * [markRowsKeptByOlderVersions]. Returns the calendars this account's event mappings with a local row name, read
     * first, which the listing needs as well (CalendarRowClaims.listedAsKept).
     */
    private suspend fun markCalendarsKeptByOlderVersions(
        account: Account,
        provider: ContentProviderClient,
        existingCalMappings: Map<String, CalendarSyncEntity>,
        listedIds: Set<String>
    ): Set<String> {
        val eventCalendarIds = calendarEventSyncDao.mappedCalendarIdsByAccount(account.name).toSet()
        val removed = CalendarRowClaims.removedCalendarsWithEvents(eventCalendarIds, existingCalMappings.keys, listedIds)
        if (removed.isEmpty()) return eventCalendarIds
        val marked = keptCalendarRows(provider, account)
        val unmarked = removed - marked.values.toSet()
        if (unmarked.isEmpty()) return eventCalendarIds
        val eventsOfRemoved = LinkedHashMap<String, List<Long>>()
        for (protonId in unmarked) {
            eventsOfRemoved[protonId] = calendarEventSyncDao.getAllByCalendar(account.name, protonId).mapNotNull { it.androidEventId }
        }
        val eventsOfListed = eventsOfListedWithoutMapping(account, existingCalMappings, listedIds)
        markRowsKeptByOlderVersions(account, provider, eventsOfRemoved, eventsOfListed, existingCalMappings, marked.keys)
        return eventCalendarIds
    }

    /**
     * For [markCalendarsKeptByOlderVersions]: the Android event ids of the mapped events of every calendar Proton lists
     * ([listedIds]) that has no calendar mapping ([CalendarRowClaims.listedWithoutMapping]). Empty while each listed
     * calendar with events has its mapping; in the run of a Local to Remote re-sync, which deleted the calendar mappings
     * and kept the events', the events of every listed calendar: the rows they sit in are rows those calendars use.
     */
    private suspend fun eventsOfListedWithoutMapping(
        account: Account,
        existingCalMappings: Map<String, CalendarSyncEntity>,
        listedIds: Set<String>
    ): List<Long> {
        val unmapped = CalendarRowClaims.listedWithoutMapping(
            calendarEventSyncDao.mappedCalendarIdsByAccount(account.name), existingCalMappings.keys, listedIds
        )
        val out = ArrayList<Long>()
        for (protonId in unmapped) {
            calendarEventSyncDao.getAllByCalendar(account.name, protonId).mapNotNullTo(out) { it.androidEventId }
        }
        return out
    }

    /**
     * The provider half of [markCalendarsKeptByOlderVersions]: where the mapped events of each removed calendar sit
     * ([eventsOfRemoved], Android event ids; only the account's own calendars answer the sync adapter's read), and where
     * those of the listed calendars without a calendar mapping sit ([eventsOfListed]: rows those calendars use, so a row
     * 2.1.0 handed to one of them by name is never marked), then the rows [CalendarRowClaims.unmarkedKeptRows] names
     * marked and logged. [markedRows] carry a marker already. A read that fails marks nothing, and the next sync tries
     * again.
     */
    private fun markRowsKeptByOlderVersions(
        account: Account,
        provider: ContentProviderClient,
        eventsOfRemoved: Map<String, List<Long>>,
        eventsOfListed: List<Long>,
        existingCalMappings: Map<String, CalendarSyncEntity>,
        markedRows: Set<Long>
    ) {
        // The calendar rows the events [eventIds] sit in; throws when a read fails.
        fun rowsOf(eventIds: List<Long>): Set<Long> {
            val rows = HashSet<Long>()
            for (chunk in eventIds.chunked(400)) {
                provider.query(
                    SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account),
                    arrayOf(CalendarContract.Events.CALENDAR_ID),
                    "${CalendarContract.Events._ID} IN (${chunk.joinToString(",") { "?" }})",
                    chunk.map { it.toString() }.toTypedArray(),
                    null
                )?.use { c -> while (c.moveToNext()) rows.add(c.getLong(0)) } ?: throw IllegalStateException("no cursor")
            }
            return rows
        }
        val rowsOfRemoved = HashMap<String, Set<Long>>()
        val rowsOfListed = try {
            for ((protonId, eventIds) in eventsOfRemoved) rowsOfRemoved[protonId] = rowsOf(eventIds)
            rowsOf(eventsOfListed)
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not read where the events kept for ${eventsOfRemoved.size} calendar(s) removed on Proton, or the events of the calendars Proton lists, sit (${e.javaClass.simpleName}); no row is marked this sync")
            return
        }
        val mappedRows = CalendarRowClaims.rowsInUse(existingCalMappings.values, rowsOfListed)
        for ((row, protonId) in CalendarRowClaims.unmarkedKeptRows(rowsOfRemoved, mappedRows, markedRows)) {
            if (!markKeptCalendarRow(provider, account, row, protonId)) continue
            SyncLog.i(
                TAG,
                "Calendar row $row of ${account.name}, kept on this phone by an earlier version after calendar $protonId was " +
                    "removed on Proton: marked, so only that calendar maps it again"
            )
        }
    }

    /**
     * This account's calendar rows for [readAndDedupeLocalCalendars]: _ID, CALENDAR_DISPLAY_NAME and CAL_SYNC1, which
     * holds [markKeptCalendarRow]'s marker. Should a provider refuse that column, the rows are read without it, as
     * before the marker (logged): a row kept there is then listed by its name.
     */
    private fun keptRowsQuery(provider: ContentProviderClient, account: Account): Cursor? {
        val selection = "${CalendarContract.Calendars.ACCOUNT_NAME} = ? AND ${CalendarContract.Calendars.ACCOUNT_TYPE} = ?"
        val args = arrayOf(account.name, account.type)
        val columns = arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.CALENDAR_DISPLAY_NAME)
        return try {
            provider.query(CalendarContract.Calendars.CONTENT_URI, columns + CalendarContract.Calendars.CAL_SYNC1, selection, args, null)
        } catch (e: Exception) {
            SyncLog.w(TAG, "The calendar rows of ${account.name} could not be read with CAL_SYNC1 (${e.javaClass.simpleName}); reading them without it")
            provider.query(CalendarContract.Calendars.CONTENT_URI, columns, selection, args, null)
        }
    }

    /**
     * New events published to the calendar row [androidCalId] belonged to, before another Proton calendar of the same
     * name took the row over (a calendar deleted and re-created): back to waiting, so the user is asked again, about the
     * calendar the row is now.
     */
    private fun unpublishTakenOverRow(account: Account, androidCalId: Long) {
        val n = NewEventHoldStore.unpublishCalendar(PreferenceManager.getDefaultSharedPreferences(context), account.name, androidCalId).size
        if (n > 0) {
            SyncLog.w(TAG, "$n new event(s) published to the calendar that row $androidCalId belonged to wait for the user's choice again: another Proton calendar took the row over")
        }
    }

    /**
     * The live rows of calendar [androidCalId] that carry nothing of Proton's ([PhoneOnlyRows.PHONE_ONLY_SQL]), or null
     * when they cannot be counted.
     */
    private fun phoneOnlyRowCount(provider: ContentProviderClient, account: Account, androidCalId: Long): Int? = try {
        provider.query(
            SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account),
            arrayOf(CalendarContract.Events._ID),
            "${CalendarContract.Events.CALENDAR_ID} = ? AND ${CalendarContract.Events.DELETED} = 0 AND ${PhoneOnlyRows.PHONE_ONLY_SQL}",
            arrayOf(androidCalId.toString()),
            null
        )?.use { it.count }
    } catch (e: Exception) {
        SyncLog.w(TAG, "Could not count the events of calendar $androidCalId that exist only on this phone: ${e.message}")
        null
    }

    /**
     * Dump Google Calendar's editability-relevant columns for one event + the
     * parent calendar row. Helps diagnose "events still read-only after fix"
     * reports (from a tester, v1.4.26-v1.4.31) without requiring them to dump
     * SQLite. Verbose-only — short-circuits when verbose logging is off so the
     * cursor query overhead disappears entirely on normal builds. Best-effort:
     * cursor failures are swallowed so sync continues.
     */
    private fun dumpEditabilityDiagnostic(
        provider: ContentProviderClient,
        account: Account,
        androidCalId: Long,
        calInfo: CalendarInfo,
        calLogName: String,
        site: String
    ) {
        if (!SyncLog.isVerboseEnabled()) return
        try {
            // Pick any event on this calendar — we just want a representative row.
            provider.query(
                CalendarContract.Events.CONTENT_URI,
                arrayOf(
                    CalendarContract.Events._ID,
                    CalendarContract.Events.ORGANIZER,
                    CalendarContract.Events.GUESTS_CAN_MODIFY,
                    CalendarContract.Events.GUESTS_CAN_INVITE_OTHERS,
                    CalendarContract.Events.HAS_ATTENDEE_DATA
                ),
                "${CalendarContract.Events.CALENDAR_ID} = ?",
                arrayOf(androidCalId.toString()),
                "${CalendarContract.Events._ID} ASC LIMIT 1"
            )?.use { c ->
                if (c.moveToFirst()) {
                    SyncLog.d(TAG, "Diag[$site] $calLogName event[${c.getLong(0)}]: ORGANIZER=${LogRedaction.addressOrShape(c.getString(1))}, GUESTS_CAN_MODIFY=${c.getInt(2)}, GUESTS_CAN_INVITE_OTHERS=${c.getInt(3)}, HAS_ATTENDEE_DATA=${c.getInt(4)}")
                } else {
                    SyncLog.d(TAG, "Diag[$site] $calLogName: no events on this calendar yet")
                }
            }
            provider.query(
                ContentUris.withAppendedId(CalendarContract.Calendars.CONTENT_URI, androidCalId),
                arrayOf(
                    CalendarContract.Calendars.ACCOUNT_NAME,
                    CalendarContract.Calendars.ACCOUNT_TYPE,
                    CalendarContract.Calendars.OWNER_ACCOUNT,
                    CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL
                ),
                null, null, null
            )?.use { c ->
                if (c.moveToFirst()) {
                    SyncLog.d(TAG, "Diag[$site] $calLogName calendar[$androidCalId]: ACCOUNT_NAME='${c.getString(0)}', ACCOUNT_TYPE='${c.getString(1)}', OWNER_ACCOUNT='${c.getString(2)}', ACCESS_LEVEL=${c.getInt(3)}, ourMember.email='${memberForUser(calInfo.members, keyManager.getAddressEmails(account.name))?.email}', members=${calInfo.members?.size ?: 0}, ourPermissions=${memberForUser(calInfo.members, keyManager.getAddressEmails(account.name))?.permissions}")
                }
            }
        } catch (e: Exception) {
            SyncLog.d(TAG, "Diag[$site] readback failed: ${e.message}")
        }
    }

    /**
     * Where one calendar's event fetch should look this run, and why.
     *
     * Computed once by [resolveCalendarFetchPlan] so syncCalendarEvents itself carries neither the
     * preference plumbing nor the window arithmetic. See the note above the uploadModifiedEvent
     * support helpers for why this file keeps its big suspend functions thin.
     */
    private class CalendarFetchPlan(
        val syncMode: String,
        val syncStart: Long,
        val syncEnd: Long,
        val rangeKey: String,
        val currentRange: String,
        val lastRange: String?,
        val forceRefetch: Boolean,
        /** Event count at or below which the flat /events/ids path is cheaper than the dense sweep. */
        val sparseThreshold: Int,
        /** Number of dense-sweep windows the range spans; drives [sparseThreshold] and its log line. */
        val rangeWindows: Long,
        /** The Past events days this run's window was computed from (a custom range). */
        val pastDays: Long
    )

    /**
     * Resolve the fetch window, the range-change/heal flags, and the sparse-vs-dense break-even for
     * one calendar. Pure preference reads and arithmetic — the one side effect is marking the
     * one-time v1.6.21 re-link heal as done, which belongs with the decision that consumes it.
     */
    private fun resolveCalendarFetchPlan(
        prefs: android.content.SharedPreferences,
        account: Account,
        calInfo: CalendarInfo,
        calLogName: String,
        storedModelEventId: String?
    ): CalendarFetchPlan {
        val syncMode = prefs.getString(SyncPreferences.calendarSyncModeKey(account.name), SyncPreferences.DEFAULT_SYNC_MODE) ?: SyncPreferences.DEFAULT_SYNC_MODE
        // Below 1 day is 1, as the removal of older events counts it (SyncPreferences.calendarRangeDays, 2.2.10).
        val pastDays = SyncPreferences.calendarRangeDays(
            prefs.getString(SyncPreferences.calendarPastDaysKey(account.name), null), SyncPreferences.DEFAULT_PAST_DAYS
        )
        val futureDays = SyncPreferences.calendarRangeDays(
            prefs.getString(SyncPreferences.calendarFutureDaysKey(account.name), null), SyncPreferences.DEFAULT_FUTURE_DAYS
        )
        val now = System.currentTimeMillis() / 1000
        // Proton requires Start AND End on every events query (HTTP 400 / Code 2000
        // "The Start is required" otherwise). The `syncMode` flag picks how we compute
        // the bounds: "all" → epoch..2037 (sparse path will fetch every event by ID
        // regardless; dense path chunks across the full span); "custom" → the user-
        // chosen past/future day counts. The legacy 0-as-sentinel encoding for "All"
        // is gone — pastDays/futureDays are now always strict positive day counts and
        // are only consulted when syncMode == "custom".
        val syncStart: Long
        val syncEnd: Long
        if (syncMode == SyncPreferences.SYNC_MODE_ALL) {
            syncStart = SyncConstants.CALENDAR_QUERY_MIN_START
            syncEnd = SyncConstants.CALENDAR_QUERY_MAX_END
        } else {
            // Within Proton's range, All's bounds (2.2.10): a long Custom range (up to SyncPreferences.MAX_RANGE_DAYS)
            // asked for dates before 1970 or after 2037, where Proton holds no event.
            syncStart = maxOf(now - (pastDays * SyncConstants.SECONDS_PER_DAY), SyncConstants.CALENDAR_QUERY_MIN_START)
            syncEnd = minOf(now + (futureDays * SyncConstants.SECONDS_PER_DAY), SyncConstants.CALENDAR_QUERY_MAX_END)
        }
        if (syncMode == SyncPreferences.SYNC_MODE_ALL) {
            SyncLog.d(TAG, "$calLogName: fetch window mode=all (all-time start=$syncStart end=$syncEnd, tz=${java.util.TimeZone.getDefault().id}) - every event is fetched")
        } else {
            SyncLog.d(TAG, "$calLogName: fetch window mode=$syncMode start=$syncStart end=$syncEnd (pastDays=$pastDays futureDays=$futureDays, tz=${java.util.TimeZone.getDefault().id}) - events outside this range are not fetched")
        }

        // Detect if the sync range changed since last sync — if so, force a re-fetch
        val rangeKey = SyncPreferences.lastSyncRangeKey(account.name, calInfo.id)
        val currentRange = "${syncMode}_${pastDays}_${futureDays}"
        val lastRange = prefs.getString(rangeKey, null)

        // One-time heal (v1.6.21): force a single full re-fetch of each subscribed/external
        // (type != 0) calendar so recurring-override rows inserted UNLINKED by older builds get
        // re-processed and attached to their series (fixes the duplicate rendering) without the
        // user needing a manual force-resync. Tracked per-calendar-id so it fires exactly once
        // per calendar; personal (type 0) calendars are untouched.
        val healKey = "override_link_heal_1621_cals"
        val healedCals = synchronized(healMarkerLock) { prefs.getStringSet(healKey, emptySet()) ?: emptySet() }
        val healThisCalendar = calInfo.type != 0 && calInfo.id !in healedCals
        // Range changed explicitly, or range was never stored but we already synced before (upgrade path)
        val forceRefetch = (lastRange != null && lastRange != currentRange) ||
            (lastRange == null && storedModelEventId != null) ||
            healThisCalendar
        if (healThisCalendar) {
            SyncLog.i(TAG, "One-time re-link heal (v1.6.21): full re-fetch of subscribed $calLogName to attach recurring overrides")
            // Re-read inside the lock. This runs once per calendar from the parallel per-calendar
            // coroutines, so two calendars healing in the same run both read the set before either
            // wrote, and the second write dropped the first calendar's id. Its marker was lost, so it
            // did the full re-fetch again on the next sync, and every sync after that: a one-time heal
            // that never finished on any account with more than one subscribed calendar.
            synchronized(healMarkerLock) {
                val current = prefs.getStringSet(healKey, emptySet()) ?: emptySet()
                prefs.edit().putStringSet(healKey, current + calInfo.id).apply()
            }
        }

        // Window-count-aware threshold: the flat path stays cheaper up to ~(rangeWindows × permits)
        // events; floored at CALENDAR_HYBRID_FETCH_THRESHOLD so bounded ranges keep today's behavior.
        val chunkSeconds = SyncConstants.CALENDAR_QUERY_INITIAL_CHUNK_DAYS * SyncConstants.SECONDS_PER_DAY
        val rangeWindows = ((syncEnd - syncStart) + chunkSeconds - 1) / chunkSeconds
        val sparseThreshold = maxOf(
            SyncConstants.CALENDAR_HYBRID_FETCH_THRESHOLD.toLong(),
            rangeWindows * SyncConstants.CALENDAR_PARALLEL_GET_PERMITS
        ).toInt()

        return CalendarFetchPlan(
            syncMode = syncMode,
            syncStart = syncStart,
            syncEnd = syncEnd,
            rangeKey = rangeKey,
            currentRange = currentRange,
            lastRange = lastRange,
            forceRefetch = forceRefetch,
            sparseThreshold = sparseThreshold,
            rangeWindows = rangeWindows,
            pastDays = pastDays
        )
    }

    /**
     * Map each recurring series' UID to its master Proton event id, so single-occurrence overrides
     * (same UID, carrying a RECURRENCE-ID) can link to the correct parent.
     *
     * A cheap CLEARTEXT pre-pass: the signed type-2 SharedEvents part carries DTSTART/RRULE/
     * RECURRENCE-ID (the same source [extractEventCacheFields] reads), so a master (has RRULE, no
     * RECURRENCE-ID) is classified without decrypting anything. Running it up-front makes the
     * linking order-independent and immune to the per-event "unchanged" skip in the caller.
     *
     * Scans every CLEARTEXT part, not just type-2: personal calendars carry the signed iCal
     * (incl. RRULE) in type-2, subscribed/external (Google) calendars carry it in type-0 (see
     * [buildExternalEventICal]), and some parts arrive as already-cleartext iCal in a type-1/3
     * slot. A master whose RRULE lived outside type-2 was invisible here, so its overrides never
     * linked and rendered as duplicates on subscribed calendars. A master of RDATEs alone counts too
     * since 2.2.10 (B-016, DownloadTimes.isSeriesMaster).
     */
    private fun buildMasterIdByUid(events: List<CalendarEventDetail>): Map<String, String> {
        val masterIdByUid = HashMap<String, String>()
        for (event in events) {
            val cleartext = (event.sharedEvents.asSequence() +
                    event.calendarEvents.asSequence() +
                    (event.personalEvents?.asSequence() ?: emptySequence()))
                .filter { it.type == 0 || it.type == 2 || it.data.trimStart().startsWith("BEGIN:") }
                .joinToString("\n") { it.data.replace("\r\n ", "").replace("\r\n\t", "") }
            if (DownloadTimes.isSeriesMaster(cleartext)) masterIdByUid[event.uid] = event.id
        }
        return masterIdByUid
    }

    private suspend fun syncCalendarEvents(
        account: Account,
        provider: ContentProviderClient,
        calInfo: CalendarInfo,
        androidCalId: Long,
        calKeys: List<CalendarKey>,
        calPassphrases: List<CalendarPassphrase>,
        syncResult: SyncResult,
        isExternalCalendar: Boolean = false,
        /**
         * The calendar as every line of its sync names it (CalendarJob.logName): its id, its name only with Verbose logging.
         * Handed down to each helper below that logs, never shown to the user (2.2.10, review finding F4 of B-117).
         */
        calLogName: String = "a calendar",
        triggerType: SyncTriggerType = SyncTriggerType.ScheduledSync,
        /** Where a complete windowed run leaves its input for "Remove older events from this phone" (RangeTrimRunner). */
        trimSeeds: MutableMap<Long, RangeTrimRunner.Seed>? = null
    ) {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)

        // --- Step 1: Check if calendar has changed at all (modelevents/latest) ---
        val calMapping = calendarSyncDao.getByProtonId(account.name, calInfo.id)
        val plan = resolveCalendarFetchPlan(
            prefs, account, calInfo, calLogName, calMapping?.lastModelEventId
        )
        val syncMode = plan.syncMode
        val syncStart = plan.syncStart
        val syncEnd = plan.syncEnd
        val rangeKey = plan.rangeKey
        val currentRange = plan.currentRange
        val lastRange = plan.lastRange
        val forceRefetch = plan.forceRefetch
        val sparseThreshold = plan.sparseThreshold
        val storedModelEventId = calMapping?.lastModelEventId
        // A custom range moves with the calendar day, but nothing on Proton changes when an event enters it, so the
        // unchanged-skip below kept such an event off the phone until something else in this calendar changed or the
        // user tapped Sync now: an appointment made months ahead could be missing when it was due. Once per local day
        // the skip is not taken, and the run sweeps the window for what entered it (2.1.0). Marked done at the end of
        // a complete run only. Not for a calendar its last complete run fetched whole (the flat path): the phone has
        // every event of it already, and the sweep would only fetch each one again every day. One that run fetched by
        // the window, its count having failed, is swept like a large one.
        val sweepDayKey = SyncPreferences.lastSweepDayKey(account.name, calInfo.id)
        val today = java.time.LocalDate.now().toString()
        val syncsWhole = prefs.getBoolean(SyncPreferences.fetchedWholeKey(account.name, calInfo.id), false)
        val dailySweepDue = syncMode != SyncPreferences.SYNC_MODE_ALL && !syncsWhole && prefs.getString(sweepDayKey, null) != today
        var currentModelEventId: String? = null
        try {
            val modelResp = apiClient.getCalendarModelEventLatest(account.name, calInfo.id)
            if (modelResp.isSuccessful) {
                currentModelEventId = modelResp.body()?.get("CalendarModelEventID") as? String
                val unchanged = currentModelEventId != null && currentModelEventId == storedModelEventId && !forceRefetch
                // While a server→local deletion is HELD for this account, or since 2.2.10 confirmed and not given
                // up (RemoteDeletionGuard.unsettledCount), never take the unchanged-skip fast path: it would bypass
                // the prunes below, so an already-approved hold could delete events that have since reappeared on
                // Proton. Transient: only while one waits.
                val quiet = unchanged &&
                    RemoteDeletionGuard.unsettledCount(context, RemoteDeletionGuard.TYPE_CALENDAR, account.name) == 0
                val wouldSkip = quiet && !dailySweepDue
                if (unchanged && dailySweepDue) {
                    SyncLog.i(TAG, "$calLogName unchanged on Proton, but its custom range moved to $today: daily sweep for events that entered it")
                }
                if (quiet) {
                    // WORKAROUND: Proton's CalendarModelEventID does NOT change when an
                    // attendee's RSVP status changes (accept/decline/tentative). Neither the
                    // core event loop nor the modelevents endpoint reports attendee status
                    // updates. The official Proton web calendar has the same limitation —
                    // it fetches full event details on demand rather than detecting RSVP changes.
                    // As a workaround, re-fetch events that have attendees to check for status changes.
                    // Disabled by default — may use extra API calls on large calendars with many attendees.
                    // Runs on the bypass path too, and on the day's first run, whose daily sweep takes the
                    // skip's place: neither sweep can see RSVP-only changes (per-event LastEditTime is
                    // unchanged for them), so skipping this poll would make a user "Sync now", or a phone
                    // that syncs once a day, detect strictly less than a scheduled sync.
                    val pollAttendeeKey = SyncPreferences.pollAttendeeStatusKey(account.name)
                    val pollAttendees = PreferenceManager.getDefaultSharedPreferences(context)
                        .getBoolean(pollAttendeeKey, false)
                    if (pollAttendees) {
                        checkAttendeeStatusChanges(account, provider, calInfo, calLogName)
                    }
                }
                if (wouldSkip) {
                    if (triggerType == SyncTriggerType.UserSyncNow) {
                        // An explicit user tap on "Sync now" runs a real incremental sweep even when
                        // the cursor says unchanged — the non-destructive recovery for anything the
                        // cursor missed (absorption race, server-side gaps). Only the user-facing
                        // buttons set EXTRA_USER_SYNC_NOW; scheduled/worker syncs and internal
                        // MANUAL requests (re-auth, deletion receivers) keep the cheap skip.
                        SyncLog.i(TAG, "Manual sync (user): bypassing unchanged-skip for $calLogName (modelEventId=${currentModelEventId?.take(12)}…)")
                    } else {
                        dumpEditabilityDiagnostic(provider, account, androidCalId, calInfo, calLogName, "unchanged-skip")
                        SyncLog.i(TAG, "$calLogName unchanged, skipping (modelEventId=${currentModelEventId?.take(12)}…)")
                        // Not the events the repair reset whose unsent edit waits for them (RepairHold, B-113).
                        applyRepairPendingOnSkip(account, provider, calInfo, androidCalId, calKeys, calPassphrases, syncResult, isExternalCalendar, calLogName)
                        return
                    }
                }
                if (forceRefetch) {
                    SyncLog.i(TAG, "Sync range changed (${lastRange ?: "unset"} → $currentRange) for $calLogName, forcing re-fetch")
                }
            }
        } catch (e: Exception) {
            SyncLog.d(TAG, "modelevents/latest not available for ${calInfo.id}, doing full sync: ${e.message}")
        }

        StartOverEvents.link(context, account, provider, calendarEventSyncDao, calInfo.id, androidCalId) { fetchAllEventIds(account, calInfo, calLogName) }
        val existingEventMappings = calendarEventSyncDao.getAllByCalendar(account.name, calInfo.id)
            .associateBy { it.protonEventId }

        // --- Step 2: Hybrid dispatch — count once, then sparse or dense path ---
        // Flat /events/ids path: ~ceil(N/100) cursor pages + N per-event GETs (parallel, wall
        //   ≈ N / CALENDAR_PARALLEL_GET_PERMITS) — independent of the date range, no recurrence
        //   re-expansion (each recurring master is returned exactly once).
        // Windowed dense /events?Type= path: ~rangeWindows × 4 round-trips, SEQUENTIAL per Type
        //   bucket — independent of event count but driven by the DATE-RANGE WIDTH, and it
        //   re-returns every recurring master in every window it spans.
        // So the flat path wins while N ≲ rangeWindows × permits. The break-even is a function of
        // the WINDOW COUNT, not a fixed event count: ~70 in a bounded range (~8–16 windows) but
        // ~1300 in "All" mode (~276 windows). The old fixed-70 gate wrongly sent moderate calendars
        // down the slow windowed path (the 485 s fresh sync). See sparseThreshold below.
        // Proton's clock, from this response's Date header: the removal of older events trusts the phone's only near it.
        var serverDateMillis: Long? = null
        val totalEventCount: Int = try {
            val countResp = apiClient.getCalendarEventsCount(account.name, calInfo.id)
            serverDateMillis = countResp.headers().getDate("Date")?.time
            if (countResp.isSuccessful) {
                (countResp.body()?.get("Total") as? Number)?.toInt() ?: -1
            } else -1
        } catch (e: Exception) {
            countFailed(calLogName, e)
        }
        noteServerTotal(prefs, account.name, calInfo.id, calLogName, totalEventCount)

        // "All" mode ALWAYS takes the flat /events/ids + per-event GET path (regardless of count):
        // it's window-free and complete by construction, so serverEventIds becomes the authoritative
        // full id set (no dense under-fetch, no purge) and it avoids the ~1100 sequential window
        // calls of the retired dense sweep. The windowed dense path is kept only for custom (bounded)
        // mode, where its small window count makes it efficient.
        // Only the windowed dense fetch leaves events outside the range unfetched; the deletion pass is told its range.
        val fetchedRange = if (syncMode == SyncPreferences.SYNC_MODE_ALL || totalEventCount in 0..sparseThreshold) null else syncStart..syncEnd
        val fetch = if (fetchedRange == null) {
            fetchEventsFlat(account, calInfo, calLogName, totalEventCount, plan)
        } else {
            fetchEventsDense(account, provider, calInfo, androidCalId, calLogName, plan, existingEventMappings)
        } ?: run {
            // CRITICAL: a partial fetch would mark surviving server-side events as deleted, so nothing of this
            // calendar is written this run. The run is a failed one (the reason was recorded where the listing
            // failed: recordEventListingFailed); returning without a count let it report success.
            countFailedEventListing(syncResult)
            return
        }
        val filteredEvents = fetch.events
        val serverEventIds = fetch.serverEventIds
        // The failed GETs reported first (2.2.10, B-017): one given up on no longer holds the deletions and the cursor back.
        val downloadStrikes = downloadStrikesOf(prefs, account, calInfo, fetch)
        val fetchHadFailures = fetch.hadFailures && noteFailedEventGets(account, calInfo, fetch, syncResult, downloadStrikes)

        logFetched(filteredEvents.size, calLogName)

        // Compute the user's full address set once per sync — passed into CalendarMapper
        // so it can mark events whose ORGANIZER is a third party as guest-restricted
        // (Events.GUESTS_CAN_MODIFY=0). Hoisted out of the per-event loop because
        // KeyManager.getAddressEmails iterates the addressKeyRings map each call.
        val userAddressEmails = keyManager.getAddressEmails(account.name)
        // v1.4.26: also hand the calendar's owner email to the mapper. Multi-address
        // accounts (sign in as alias@example.com, calendar owned by primary@example.com) were
        // having their downloaded events flagged read-only because the organizer's
        // email wasn't in userAddressEmails at decode time. The user always controls
        // their own calendar regardless of which of their addresses signed an event,
        // so "organizer matches calendar owner" is a valid OR-condition for "user-owned".
        val calendarMemberEmail = memberForUser(calInfo.members, userAddressEmails)?.email

        // Map each recurring series' UID -> its master Proton event id, so single-occurrence
        // overrides (same UID, carrying a RECURRENCE-ID) link to the correct parent. Built in a
        // cheap CLEARTEXT pre-pass over ALL fetched events: the type-2 SharedEvents part is
        // cleartext-signed and carries DTSTART/RRULE/RECURRENCE-ID (same source extractEventCacheFields
        // reads), so we classify a master (has RRULE or RDATE, no RECURRENCE-ID) without decrypting. Doing this
        // up-front makes linking order-independent and immune to the per-event "unchanged" skip below.
        val masterIdByUid = buildMasterIdByUid(filteredEvents)

        // This calendar's default reminders, applied to every event that carries no Notifications of
        // its own. That is the normal case by a wide margin (measured: nearly all events), and
        // Proton's own editor shows these defaults on such events, so without this the phone shows
        // no reminder where Proton shows two. One request per calendar per sync. Not known when the read
        // failed, never "none" (DefaultReminders, B-012).
        val settingsRead = readCalendarSettings(account.name, calInfo.id)

        // Events the user has edited locally but not yet uploaded. The download phase runs BEFORE
        // uploadDirtyEvents, so without this an event changed on BOTH sides would be overwritten
        // and its DIRTY flag cleared before the local edit was ever sent. One query per calendar
        // rather than one per event.
        val dirtyRead: Set<Long>? = readDirtyEventIds(provider, androidCalId)
        val locallyDirtyIds: Set<Long> = dirtyRead ?: emptySet()

        // Events that already have reminder rows, so the backfill below can skip them without a
        // query per event. Read once per calendar. Null when the read failed: nothing is backfilled then.
        val eventIdsWithReminders: Set<Long>? = readEventIdsWithReminders(provider)
        val applyCtx = EventApplyContext(
            userAddressEmails = userAddressEmails,
            calendarMemberEmail = calendarMemberEmail,
            masterIdByUid = masterIdByUid,
            settingsRead = settingsRead,
            locallyDirtyIds = locallyDirtyIds,
            eventIdsWithReminders = eventIdsWithReminders,
            dirtyReadOk = dirtyRead != null,
            strikes = downloadStrikes,
            // An if, not takeIf: its inline lambda cost this suspend function 23 JVM locals (measured for 2.2.10).
            knownIds = if (fetchHadFailures) null else serverEventIds
        )
        // With the events the repair reset whose unsent edit waits for them and that this fetch did not bring (B-113).
        val toApply = filteredEvents +
            fetchRepairPending(account, provider, calInfo, calLogName, existingEventMappings, filteredEvents, applyCtx, syncResult)
        val backfilledReminders = applyFetchedEvents(
            account, provider, calInfo, androidCalId, calKeys, calPassphrases, syncResult,
            isExternalCalendar, calLogName, toApply, existingEventMappings, applyCtx
        )

        applyServerDeletions(
            account, provider, calLogName, syncResult,
            serverEventIds, existingEventMappings, fetchHadFailures, androidCalId, calInfo.id, isExternalCalendar,
            fetchedRange
        )
        // A complete windowed run, its server deletions applied (a run with failures defers them): the input for
        // "Remove older events from this phone", which runs once every calendar has synced. Not a run that took the
        // window only because its count failed: a calendar small enough to sync whole loses nothing (the dialog says
        // so), and its next whole run would bring the events straight back.
        if (trimSeeds != null && fetchedRange != null && totalEventCount > sparseThreshold && !fetchHadFailures) {
            RangeTrimRunner.seedOf(
                prefs, account.name, androidCalId, calInfo.id, calLogName, fetch.windowIds, fetch.allTimeIds, serverDateMillis,
                plan.pastDays
            )?.let { trimSeeds[androidCalId] = it }
        }

        // An event left unchanged for want of a key keeps the cursor unsaved too (2.2.9), so it is tried again; and since
        // 2.2.10 defaults that could not be read and a reset event that could not be fetched ([EventApplyContext.retryCalendar]),
        // and an event whose write failed while that still fails the run (B-017: EventDownloadFailures), or whose removal
        // did (B-018: removalRetryCalendars, which persistModelEventId reads itself).
        persistModelEventId(
            prefs, account, calInfo, calLogName,
            calMapping, currentModelEventId,
            fetchHadFailures || applyCtx.retryUndecryptable.get() || applyCtx.retryCalendar.get() || applyCtx.retryFailed.get(),
            backfilledReminders
        )

        // Save the current sync range so we can detect changes next time
        prefs.edit().putString(rangeKey, currentRange).apply()
        // And the day of this complete sweep of a custom range (the daily sweep above); not after a partial fetch,
        // so a failed run is swept again.
        if (syncMode != SyncPreferences.SYNC_MODE_ALL && !fetchHadFailures) {
            prefs.edit().putString(sweepDayKey, today)
                .putBoolean(SyncPreferences.fetchedWholeKey(account.name, calInfo.id), fetchedRange == null).apply()
        }
    }

    /**
     * The download counts of calendar [calInfo] for this run (EventDownloadStrikes, B-017), told whether [fetch]'s listing
     * is the calendar's whole one: the flat path's (no window), or the windowed path's all-time list. Not the window alone,
     * which the windowed path takes as its listing while the calendar has no mappings (its first run after the bulk-deletion
     * restore, or its first sync): a series outside the window is still on Proton, and only a whole listing tells that one
     * the restore awaits (AwaitedSeries) is gone (2.2.10, review finding R7-CALDL-REV-1). Off syncCalendarEvents, for the
     * ART limits.
     */
    private fun downloadStrikesOf(
        prefs: android.content.SharedPreferences,
        account: Account,
        calInfo: CalendarInfo,
        fetch: CalendarFetchResult
    ): EventDownloadStrikes =
        EventDownloadStrikes(prefs, account.name, calInfo.id, wholeListing = fetch.windowIds == null || fetch.allTimeIds != null)
            .also { strikes -> noteListed(calInfo.id, fetch, strikes) }

    /**
     * What [fetch] tells this run's upload of calendar [calendarId] (CalendarRunNotes.listed, 2.2.10, round 11): the events its
     * listing covered, Proton's whole list of the calendar's events where it made one (the flat path's listing, or the windowed
     * path's all-time ids), and the ones it fetched, or could not, each of which is the phone's own version only once its write
     * or the unchanged gate says so ([strikes]). Non-suspend.
     */
    private fun noteListed(calendarId: String, fetch: CalendarFetchResult, strikes: EventDownloadStrikes) {
        val notes = runNotes ?: return
        val whole = if (fetch.windowIds == null) fetch.serverEventIds else fetch.allTimeIds
        notes.listed(calendarId, fetch.windowIds, whole, fetch.events.map { it.id } + fetch.failedGets.map { it.eventId })
        strikes.onTaken = { eventId -> notes.taken(calendarId, eventId) }
    }

    /**
     * Calendar [calendarId] took its unchanged-skip: for this run's upload its events are the phone's own versions, as its last
     * complete download left them (CalendarRunNotes.unchanged, 2.2.10, round 11), where that download went through all of
     * them. Of a large calendar in a Custom range it went through the range's alone, and which those were is not kept, so
     * only the ones it gave up on are noted, and an edit there reads Proton's copy before it goes up. Non-suspend.
     */
    private fun noteUnchanged(accountName: String, calendarId: String) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val mode = prefs.getString(SyncPreferences.calendarSyncModeKey(accountName), SyncPreferences.DEFAULT_SYNC_MODE)
        val whole = mode == SyncPreferences.SYNC_MODE_ALL || prefs.getBoolean(SyncPreferences.fetchedWholeKey(accountName, calendarId), false)
        runNotes?.unchanged(calendarId, EventDownloadFailures.strikesOf(prefs, accountName, calendarId).keys, whole)
    }

    /**
     * syncCalendarEvents' event count when Proton's count failed with [e]: -1, which takes the windowed path, with its line.
     * Off the suspend function, for the ART limits.
     */
    private fun countFailed(calLogName: String, e: Exception): Int {
        SyncLog.w(TAG, "Failed to fetch event count for $calLogName: ${e.message}; falling back to dense path")
        return -1
    }

    /** syncCalendarEvents' line with the number of events it fetched ([count]). Off the suspend function, for the ART limits. */
    private fun logFetched(count: Int, calLogName: String) {
        SyncLog.i(TAG, "Fetched $count events for $calLogName")
    }

    /**
     * syncCalendarEvents' line with Proton's count of the calendar's events ([total], -1 when the count failed), which it
     * keeps for the estimate of "Remove older events" (RangeTrimDryRun). Off the suspend function, for the ART limits.
     */
    private fun noteServerTotal(
        prefs: android.content.SharedPreferences,
        accountName: String,
        calendarId: String,
        calLogName: String,
        total: Int
    ) {
        SyncLog.i(TAG, "$calLogName: server reports $total events")
        if (total >= 0) prefs.edit().putInt(SyncPreferences.serverTotalKey(accountName, calendarId), total).apply()
    }

    /**
     * Apply server-to-local deletions for one calendar, guarding against a transiently short
     * server response wiping local events.
     *
     * Never purges an event that still exists on the server: [serverEventIds] is the authoritative
     * id set from the fetch, and a run whose fetch was incomplete defers the whole pass rather than
     * risk deleting events it merely failed to retrieve. A normal small shrink deletes immediately;
     * a suspicious one is HELD for user confirmation (ids accumulate thread-safely across the
     * parallel calendars) and applied later by the post-parallel pass in performCalendarSync.
     * An event of a read-only external calendar that Proton re-imported under a new id, and that is on the
     * phone again under that id with its row's content to the letter, is not held unless that row holds
     * something of the user's or was moved there from a deleted calendar: its old copy goes at once, and on a
     * run that fetched only the sync range so do the calendar's old copies wholly outside it ([outsideRangeOf]),
     * except in the calendar's first complete pass since 2.1.0, which asks about everything not replaced. The
     * whole decision is the pure [planServerDeletions].
     */
    private suspend fun applyServerDeletions(
        account: Account,
        provider: ContentProviderClient,
        calLogName: String,
        syncResult: SyncResult,
        serverEventIds: Set<String>,
        existingEventMappings: Map<String, CalendarEventSyncEntity>,
        fetchHadFailures: Boolean,
        androidCalId: Long,
        protonCalendarId: String,
        isExternalCalendar: Boolean,
        /** The range this run fetched (epoch seconds) when it fetched only that range, else null. */
        fetchedRange: LongRange?
    ) {
        // Delete events no longer on server, but CONFIRM before a *suspicious* shrink (a transient
        // server response could otherwise wipe local events). A normal/small shrink deletes now;
        // a large one is HELD (ids accumulate thread-safely across the parallel calendars) and is
        // applied only after the user confirms, in the post-parallel pass in doPerformSync.
        val gType = RemoteDeletionGuard.TYPE_CALENDAR
        RemoteDeletionGuard.prunePending(context, gType, account.name, serverEventIds)
        RemoteDeletionGuard.pruneKept(context, gType, account.name, serverEventIds)
        RemoteDeletionGuard.pruneConfirmed(context, gType, account.name, serverEventIds)
        val evToDelete = vanishedEvents(account, provider, serverEventIds, existingEventMappings, RemoteDeletionGuard.keptIds(context, gType, account.name))
        forgetSettledRemovalFailures(account.name, existingEventMappings.keys, evToDelete.keys)
        var removalRetry = false
        if (evToDelete.isNotEmpty() && fetchHadFailures) {
            // This run's fetch was incomplete (under-fetch the /events/ids backfill couldn't fully
            // recover, or a failed id/body GET). serverEventIds may be missing events that DO exist
            // on the server, so deleting "absent" local events here would be data loss. Defer — the
            // model-event-id is not saved (above), so the next sync re-reconciles against a clean fetch.
            SyncLog.w(TAG, "$calLogName: NOT applying ${evToDelete.size} server-side deletion(s) - this run's fetch was incomplete; deferring to avoid purging un-fetched events")
        } else if (evToDelete.isNotEmpty()) {
            val trustedKey = SyncPreferences.replacementTrustedKey(account.name, protonCalendarId)
            val cautious = isExternalCalendar &&
                !androidx.preference.PreferenceManager.getDefaultSharedPreferences(context).getBoolean(trustedKey, false)
            val plan = planDeletions(
                account, provider, androidCalId, protonCalendarId, isExternalCalendar, serverEventIds,
                existingEventMappings, evToDelete, fetchedRange, cautious
            )
            if (cautious && plan.hold.isNotEmpty()) {
                SyncLog.i(TAG, "$calLogName: first complete deletion pass since 2.1.0: what is not on the phone again is asked about")
            }
            // Worded carefully, with the overlap: the counts are of DISJOINT id sets. "Removing 4 events no longer on
            // server (existing=4, server=4)" once read like the app deleting a calendar it had just confirmed was
            // intact, and a user reading their own debug log would report it as data loss.
            val stillOnServer = existingEventMappings.keys.count { it in serverEventIds }
            val counts = "of ${existingEventMappings.size} mapped, $stillOnServer still on the server; " +
                "server now lists ${serverEventIds.size}"
            // A read-only external calendar re-imported under new ids: an old copy whose event is on this phone again
            // under its new id (downloaded above) goes now, without the question, and so does any hold placed on it.
            if (plan.replaced.isNotEmpty()) {
                SyncLog.i(
                    TAG,
                    "Replacing ${plan.replaced.size} event(s) of read-only $calLogName that Proton re-imported " +
                        "under new ids: each is on this phone again under its new id with the same content " +
                        "($counts) - not asked"
                )
                removalRetry = deleteVanishedEvents(account, provider, syncResult, androidCalId, evToDelete.filterKeys { it in plan.replaced }) ||
                    removalRetry
                RemoteDeletionGuard.forgetPending(context, gType, account.name, plan.replaced)
            }
            // The same re-import outside the range this run fetched: those new copies were not fetched, so nothing
            // matches the old ones, which lie wholly outside the range.
            if (plan.outOfRange.isNotEmpty()) {
                SyncLog.i(
                    TAG,
                    "Removing ${plan.outOfRange.size} event(s) of read-only $calLogName outside the sync range " +
                        "whose Proton id is gone: Proton re-imported the calendar, and the new copies outside the range " +
                        "are not fetched ($counts) - not asked"
                )
                removalRetry = deleteVanishedEvents(account, provider, syncResult, androidCalId, evToDelete.filterKeys { it in plan.outOfRange }) ||
                    removalRetry
            }
            // A suspicious shrink, or events already held for the question: held until the user answers.
            if (plan.hold.isNotEmpty()) {
                RemoteDeletionGuard.addPending(context, gType, account.name, plan.hold)
                SyncLog.w(
                    TAG,
                    "Held ${plan.hold.size} server-side event deletion(s) for $calLogName awaiting confirmation " +
                        "($counts" + (if (plan.replaced.isEmpty()) "" else "; ${plan.replaced.size} replaced") + ")"
                )
            }
            // A normal small shrink: deleted now.
            if (plan.deleteNow.isNotEmpty()) {
                val wholesaleReplacement = stillOnServer == 0 && serverEventIds.isNotEmpty() && plan.replaced.isEmpty()
                SyncLog.i(
                    TAG,
                    "Removing ${plan.deleteNow.size} event(s) for $calLogName whose Proton id no longer exists " +
                        "($counts)" +
                        if (wholesaleReplacement) {
                            " - not one mapped id survived, which is what deleting and re-importing " +
                                "a calendar on Proton looks like; the server's events download as new"
                        } else {
                            ""
                        }
                )
                removalRetry = deleteVanishedEvents(account, provider, syncResult, androidCalId, evToDelete.filterKeys { it in plan.deleteNow }) ||
                    removalRetry
            }
            // plan.confirmed is not acted on here: the user confirmed exactly these with "Delete from phone", and the
            // skip-proof post-parallel pass (applyConfirmedRemoteDeletions) removes them by stored id, the ones it could
            // not remove again at every sync (2.2.10). Bounding the answer to what the user actually saw keeps it from
            // over-deleting if THIS run's server response is transiently short: the others are judged on their own.
        }
        if (removalRetry) removalRetryCalendars.add(removalRetryKey(account.name, protonCalendarId))
        // A pass that judged every vanished event of an external calendar ends its cautious first pass: whatever 2.0.4
        // may have moved onto it unmarked is held for the question by now, was confirmed by the user, or was the feed's
        // own copy to the letter. A pass that put them off for an incomplete fetch leaves the next one cautious.
        if (endsCautiousPass(isExternalCalendar, evToDelete.isNotEmpty() && fetchHadFailures)) {
            androidx.preference.PreferenceManager.getDefaultSharedPreferences(context).edit()
                .putBoolean(SyncPreferences.replacementTrustedKey(account.name, protonCalendarId), true).apply()
        }
    }

    /**
     * The mapped events of a calendar ([mappings]) that Proton's listing no longer has ([serverEventIds]), for
     * [applyServerDeletions] to take off the phone: less the ones the user kept ([kept]), and less those this phone deleted
     * itself with the answer lost (SentUpdate.DELETION, 2.2.10, round 11) while their row still asks for it ([deletionWaits]):
     * the upload settles them, as it tells the guests, whom nobody has told. One that Proton still lists was not deleted, so
     * what is kept of that deletion goes: left there, a later deletion on another device, whose client tells the guests, was
     * taken for this phone's, and they were told twice (review finding R11-REV-2). Non-suspend.
     */
    private fun vanishedEvents(
        account: Account,
        provider: ContentProviderClient,
        serverEventIds: Set<String>,
        mappings: Map<String, CalendarEventSyncEntity>,
        kept: Set<String>
    ): Map<String, CalendarEventSyncEntity> {
        for ((protonId, m) in mappings) {
            if (protonId in serverEventIds && SentUpdate.isDeletion(m.updateSent)) noteDeletionSent(account, m, quiet = false, kept = null)
        }
        return mappings.filter { (protonId, m) ->
            protonId !in serverEventIds && m.androidEventId != null && protonId !in kept &&
                !(SentUpdate.isDeletion(m.updateSent) && deletionWaits(provider, m.androidEventId))
        }
    }

    /**
     * Whether event row [rowId] still asks for its event's deletion on Proton: a row deleted on this phone, or a single edit
     * cancelled there and not settled (DIRTY). One a calendar app gave back since does not, and its event, gone from Proton, goes
     * like any other. True when it cannot be read, which leaves it to the upload. Non-suspend.
     */
    private fun deletionWaits(provider: ContentProviderClient, rowId: Long): Boolean = try {
        provider.query(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, rowId),
            arrayOf(CalendarContract.Events.DELETED, CalendarContract.Events.STATUS, CalendarContract.Events.DIRTY), null, null, null
        )?.use { c ->
            c.moveToFirst() && (c.getInt(0) != 0 ||
                (!c.isNull(1) && c.getInt(1) == CalendarContract.Events.STATUS_CANCELED && c.getInt(2) != 0))
        } ?: true
    } catch (e: Exception) {
        true
    }

    /**
     * The calendars ([removalRetryKey]) whose deletion pass met a removal that fails the run this sync (2.2.10, B-018 for
     * the calendar): [persistModelEventId] leaves their cursor unsaved, so the next sync tries the removal again instead
     * of taking the unchanged-skip. Set by [applyServerDeletions] and taken by persistModelEventId, each once per calendar
     * and run; kept here rather than passed from syncCalendarEvents, whose dex size an extra argument grew by over a
     * hundred units. The calendars of a run sync in parallel. One left by a run that stopped in between only keeps that
     * calendar's cursor unsaved once more. Also those with an event left on Proton for a create without an answer
     * ([leftForItsCreate], round 12).
     */
    private val removalRetryCalendars: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private fun removalRetryKey(accountName: String, protonCalendarId: String) = "$accountName|$protonCalendarId"

    /**
     * The failures counted for removals of this calendar's events ([mappedHere], its mappings before this run's download)
     * that are no longer to be removed: Proton lists them again, or the user kept them with "Keep on phone", or their row
     * went (2.2.10, B-018 for the calendar). [stillToRemove] keep theirs. Other calendars' are not touched: the calendars
     * run in parallel. Non-suspend.
     */
    private fun forgetSettledRemovalFailures(accountName: String, mappedHere: Set<String>, stillToRemove: Set<String>) {
        EventRemovalFailures.retain(PreferenceManager.getDefaultSharedPreferences(context), accountName) {
            it !in mappedHere || it in stillToRemove
        }
    }

    /**
     * [planServerDeletions] with its inputs. For an external calendar the rows of the vanished events are read once as
     * the phone holds them now ([readVanishedRows]): that decides which are on the phone again to the letter, which
     * hold something of the user's ([guardedVanished]), and which lie outside the range this run fetched.
     */
    private suspend fun planDeletions(
        account: Account,
        provider: ContentProviderClient,
        androidCalId: Long,
        protonCalendarId: String,
        isExternalCalendar: Boolean,
        serverEventIds: Set<String>,
        existingEventMappings: Map<String, CalendarEventSyncEntity>,
        evToDelete: Map<String, CalendarEventSyncEntity>,
        fetchedRange: LongRange?,
        cautious: Boolean
    ): DeletionPlan {
        val gType = RemoteDeletionGuard.TYPE_CALENDAR
        val rows = if (isExternalCalendar) readVanishedRows(provider, account, androidCalId, evToDelete) else emptyMap()
        return planServerDeletions(
            vanished = evToDelete.values.map { m ->
                if (isExternalCalendar) m.identity().copy(fingerprint = rows?.get(m.protonEventId)?.fingerprint) else m.identity()
            },
            current = if (isExternalCalendar) currentOnPhone(account, protonCalendarId, serverEventIds) else emptyList(),
            isExternal = isExternalCalendar,
            rekeyed = RemoteDeletionGuard.rekeyedIds(context, account.name),
            held = RemoteDeletionGuard.pendingIds(context, gType, account.name),
            confirmed = RemoteDeletionGuard.confirmedIds(context, gType, account.name),
            serverCount = serverEventIds.size,
            mapped = existingEventMappings.values.map { it.identity() },
            guarded = if (isExternalCalendar) guardedVanished(evToDelete.mapValues { it.value.sharedFingerprint }, rows) else emptySet(),
            outsideRange = if (isExternalCalendar) outsideRangeOf(rows, fetchedRange) else emptySet(),
            cautious = cautious
        )
    }

    /**
     * The rows of [events] in [androidCalId] as the phone holds them now, by Proton id, read as the sync adapter: their
     * shared content, DIRTY, DTSTART and LAST_DATE. Null when the provider cannot be read, which guards them all.
     */
    private fun readVanishedRows(
        provider: ContentProviderClient,
        account: Account,
        androidCalId: Long,
        events: Map<String, CalendarEventSyncEntity>
    ): Map<String, VanishedRow>? {
        val protonIdByRow = HashMap<Long, String>()
        for ((protonId, m) in events) m.androidEventId?.let { protonIdByRow[it] = protonId }
        if (protonIdByRow.isEmpty()) return emptyMap()
        val shared = EventConflictGuard.SHARED_COLUMNS
        val n = shared.size
        val out = HashMap<String, VanishedRow>()
        try {
            for (chunk in protonIdByRow.keys.chunked(400)) {
                val cursor = provider.query(
                    SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account),
                    shared + arrayOf(CalendarContract.Events._ID, CalendarContract.Events.DIRTY, CalendarContract.Events.LAST_DATE),
                    "${CalendarContract.Events.CALENDAR_ID} = ? AND " +
                        "${CalendarContract.Events._ID} IN (${chunk.joinToString(",") { "?" }})",
                    arrayOf(androidCalId.toString()) + chunk.map { it.toString() },
                    null
                ) ?: return null
                cursor.use { c ->
                    while (c.moveToNext()) {
                        val values = List(n) { i -> if (c.isNull(i)) null else c.getString(i) }
                        val protonId = protonIdByRow[c.getLong(n)] ?: continue
                        out[protonId] = VanishedRow(
                            fingerprint = EventConflictGuard.fingerprintOf(values),
                            dirty = !c.isNull(n + 1) && c.getInt(n + 1) != 0,
                            dtStart = values[EventConflictGuard.COLUMN_DTSTART]?.toLongOrNull(),
                            lastDate = if (c.isNull(n + 2)) null else c.getLong(n + 2)
                        )
                    }
                }
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not read the events gone from Proton: ${e.message}")
            return null
        }
        return out
    }

    /** This calendar's events that Proton lists and that have a row on the phone, after this run's download. */
    private suspend fun currentOnPhone(
        account: Account,
        protonCalendarId: String,
        serverEventIds: Set<String>
    ): List<EventIdentity> =
        calendarEventSyncDao.getAllByCalendar(account.name, protonCalendarId)
            .filter { it.androidEventId != null && it.protonEventId in serverEventIds }
            .map { it.identity() }

    private fun CalendarEventSyncEntity.identity() =
        EventIdentity(protonEventId, cachedUid, cachedRecurrenceId, sharedFingerprint)

    /**
     * Remove [events], gone from Proton, from the phone and from the mapping table, as the sync adapter, each series
     * with its EXDATE placeholders ([purgeExdatePlaceholders]).
     *
     * A row that another mapping still names keeps living: only the vanished mapping goes. Deleting it would leave that
     * mapping without its row, which reconcileDeletedEvents sends to Proton as a deletion. Two mappings on one row should
     * not exist; a debug fixture interleaving with a sync once produced exactly that, before it took the sync lock.
     */
    private suspend fun deleteVanishedEvents(
        account: Account,
        provider: ContentProviderClient,
        syncResult: SyncResult,
        androidCalId: Long,
        events: Map<String, CalendarEventSyncEntity>
    ): Boolean {
        var retry = false
        for ((protonId, mapping) in events) {
            val evId = mapping.androidEventId ?: continue
            try {
                val otherClaims = calendarEventSyncDao.protonIdsOfRow(account.name, evId).filter { it !in events }
                if (otherClaims.isNotEmpty()) {
                    calendarEventSyncDao.deleteByProtonId(account.name, protonId)
                    SyncLog.w(TAG, "Kept row $evId of vanished event $protonId: ${otherClaims.size} other mapping(s) still name it")
                    continue
                }
                // A single edit whose deletion this phone began (CancelledSingleEdits: its _SYNC_ID cleared for its
                // series' update) keeps its row as a date cancelled here, only its mapping goes (2.2.10, the review of
                // B-119): gone from Proton with the answer to its deletion lost, its row was deleted, and a provider that
                // ignores the EXDATE column (Samsung's) showed the series' occurrence there again. Only one whose deletion
                // mails nobody gets here since round 11, a full re-sync's or a repaired past one ([vanishedEvents]).
                val kept = singleEditDeletionBegun(provider, evId)
                val removed = if (kept) 0 else deleteEventRow(provider, account, evId, androidCalId)
                calendarEventSyncDao.deleteByProtonId(account.name, protonId)
                if (removed > 0) synchronized(syncResult.stats) { syncResult.stats.numDeletes++ }
                if (kept) {
                    SyncLog.i(TAG, "Kept row $evId of vanished single edit $protonId as a date cancelled on this phone")
                    continue
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Until 2.2.10 only logged: the event stayed on the phone and every sync reported success (B-018).
                SyncLog.e(TAG, "Failed to delete event $protonId", e)
                if (reportEventRemovalFailed(account.name, syncResult, protonId, e)) retry = true
                continue
            }
            purgeAfterDelete(provider, account, androidCalId, protonId)
        }
        return retry
    }

    /**
     * Whether row [evId] is a single edit whose deletion this phone began ([deleteCancelledSingleEdits]): a live cancelled
     * exception, still dirty, whose _SYNC_ID was cleared for its series' update. For [deleteVanishedEvents] and
     * [applyConfirmedRemoteDeletions], which keep such a row. False when it cannot be read. Non-suspend.
     */
    private fun singleEditDeletionBegun(provider: ContentProviderClient, evId: Long): Boolean = try {
        provider.query(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, evId),
            arrayOf(
                CalendarContract.Events._SYNC_ID, CalendarContract.Events.ORIGINAL_ID, CalendarContract.Events.STATUS,
                CalendarContract.Events.DELETED, CalendarContract.Events.DIRTY
            ),
            null, null, null
        )?.use { c ->
            c.moveToFirst() && c.getString(0).isNullOrBlank() && !c.isNull(1) && !c.isNull(2) &&
                c.getInt(2) == CalendarContract.Events.STATUS_CANCELED && c.getInt(3) == 0 && c.getInt(4) != 0
        } == true
    } catch (e: Exception) {
        false
    }

    /**
     * Hard-delete the row [evId] as the sync adapter, and only if it is in [androidCalId] (when known) and this account:
     * through the Events directory with a selection, for which AOSP's provider also adds the account from the uri,
     * never Events/<id>, which ignores it. A stale mapping (Calendar Storage's data cleared, row ids handed out again)
     * then deletes nothing of another calendar or account. Returns the number of rows deleted.
     */
    private fun deleteEventRow(provider: ContentProviderClient, account: Account, evId: Long, androidCalId: Long?): Int {
        // The fault of this change's device check, `tools/debug/sync-debug.sh remote-removal <account> fault`
        // (settings.RemoteRemovalDebug; debug builds only; 2.2.10, B-018 for the calendar, review finding DA-4).
        EventRemovalFailures.failIfDebugFault(evId)
        return provider.delete(
            SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account),
            if (androidCalId != null) {
                "${CalendarContract.Events._ID} = ? AND ${CalendarContract.Events.CALENDAR_ID} = ?"
            } else {
                "${CalendarContract.Events._ID} = ?"
            },
            if (androidCalId != null) arrayOf(evId.toString(), androidCalId.toString()) else arrayOf(evId.toString())
        )
    }

    /** [purgeExdatePlaceholders] after a series' row went, failing on its own: the event itself is gone either way. */
    private fun purgeAfterDelete(provider: ContentProviderClient, account: Account, androidCalId: Long, protonId: String) {
        try {
            purgeExdatePlaceholders(provider, account, androidCalId, protonId)
        } catch (e: Exception) {
            SyncLog.w(TAG, "Removed event $protonId, but not its cancelled-occurrence placeholders: ${e.message}")
        }
    }

    /**
     * Delete the cancelled EXDATE placeholder rows this app wrote for the series [masterProtonId] in [androidCalId].
     * They never have a mapping, the provider's sync-adapter delete of a row that had a _SYNC_ID keeps its exceptions
     * (AOSP), and the download clears only the placeholders of a master it writes, so every series that vanished from
     * Proton left its cancelled rows behind, and a re-imported feed one more set at every refresh.
     *
     * ONLY the rows this app wrote, which are the ones with DIRTY = 0. A cancelled occurrence the USER deleted is the
     * same shape of row and is the only record of that deletion until it is uploaded; this is a hard delete through
     * the sync-adapter uri, so purging it destroyed the deletion outright and the occurrence came back on the phone.
     *
     * And only rows WITHOUT a _SYNC_ID: the placeholders never carry one, but a Proton single edit with
     * STATUS:CANCELLED is written in exactly this shape (CalendarMapper: STATUS_CANCELED, ORIGINAL_SYNC_ID = the
     * series, DIRTY = 0) and does, with a mapping of its own. Purging it left a mapping without a row, which
     * reconcileDeletedEvents then sent to Proton as a deletion: the cancelled occurrence came back everywhere.
     *
     * And with [keepOwn] (2.2.10, GuestExclusions) never a row this account keeps as its own exclusion of a series it was
     * invited to: Proton holds no such exclusion, so the download's purge took it with the placeholders at the organiser's
     * next change and the deleted occurrence came back. Without [keepOwn] (the series gone, or no longer repeating) those
     * go too.
     *
     * Nor ever a row a mapping names, whatever it looks like (PlaceholderPurge, review finding R13-UI-1). Throws when the
     * rows or the mappings cannot be read, as a delete that fails does: nothing is deleted then.
     */
    private fun purgeExdatePlaceholders(
        provider: ContentProviderClient,
        account: Account,
        androidCalId: Long,
        masterProtonId: String,
        keepOwn: Boolean = false
    ): Int {
        // Read through the URI the delete goes through, so both see the same rows.
        val uri = SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account)
        val (unlinked, unlinkedArgs) = PlaceholderPurge.unlinked(androidCalId, masterProtonId)
        val rows = provider.query(uri, arrayOf(CalendarContract.Events._ID), unlinked, unlinkedArgs, null)
            ?.use { c -> buildList<Long> { while (c.moveToNext()) add(c.getLong(0)) } }
            ?: throw IllegalStateException("no cursor for the cancelled rows of a series")
        if (rows.isEmpty()) return 0
        val tracked = trackedRows(account, rows)
        if (tracked.isNotEmpty()) SyncLog.d(TAG, "Cancelled row(s) ${tracked.sorted().joinToString(",")} of series $masterProtonId are events of their own on Proton, no placeholders: left")
        val (selection, args) = PlaceholderPurge.selection(androidCalId, masterProtonId, keepOwn, tracked)
        return provider.delete(uri, selection, args)
    }

    /** Which of the event rows [ids] a mapping of [account] names, so are events of their own on Proton. Non-suspend: it blocks on this IO thread. */
    private fun trackedRows(account: Account, ids: Collection<Long>): Set<Long> = ids.chunked(400).flatMapTo(HashSet()) { chunk ->
        runBlocking { calendarEventSyncDao.getByAndroidIds(account.name, chunk) }.mapNotNull { it.androidEventId }
    }

    /**
     * The exclusions a guest's series keeps on the phone ([keptGuestExclusions]): their EXDATE values and occurrence starts,
     * and the marked rows that name no occurrence of the series as now written ([stale], 2.2.10), which go once it is.
     */
    private class KeptExclusions(val values: List<String>, val instants: Set<Long>, val stale: List<GuestExclusions.Kept> = emptyList())

    private val noKeptExclusions = KeptExclusions(emptyList(), emptySet())

    /**
     * The exclusions this account keeps on the phone for [event], a series it was invited to, written over row [rowId]
     * (GuestExclusions, 2.2.10): the marked cancelled rows of the series, their values in the form the EXDATE column holds
     * (the series' own zone, as the upload's write-back writes them, exdateValueFor). For a new row ([rowId] null) the marked
     * rows that name its Proton id: those the bulk-deletion restore ("Keep on Proton") kept while it writes the series again
     * (review finding CAL-DL-2), which then come back in its EXDATE column with no placeholder beside them. None for an
     * event this account organises (IsOrganizer 1: its exclusions go up), or for one that no longer repeats, whose purge
     * takes the marked rows too. A read that fails gives none and is logged: this write's column then holds Proton's values
     * alone, the rows themselves stay and still hide the occurrences, and the next download writes them again. Non-suspend.
     */
    private fun keptGuestExclusions(
        provider: ContentProviderClient,
        androidCalId: Long,
        rowId: Long?,
        event: CalendarEventDetail,
        vEvent: VEvent,
        times: EventTimeColumns?
    ): KeptExclusions {
        if (event.isOrganizer != 0 || !CalendarMapper.isSeries(vEvent)) return noKeptExclusions
        // No row: a row id no row has, so the read takes the rows by the series' Proton id alone.
        val kept = GuestExclusions.readKept(provider, androidCalId, rowId ?: -1L, event.id) ?: run {
            SyncLog.w(TAG, "Event ${event.id}: the occurrences deleted on this phone could not be read; its EXDATE column takes Proton's alone this time")
            return noKeptExclusions
        }
        if (kept.isEmpty()) return noKeptExclusions
        val zone = ICalUtils.normalizeTimezone(
            times?.exdateRowTimezone ?: (vEvent.startDate?.date as? net.fortuna.ical4j.model.DateTime)?.timeZone?.id ?: "UTC"
        )
        val stale = staleGuestExclusions(kept, vEvent, times)
        val live = if (stale.isEmpty()) kept else kept.filter { it.id !in stale }
        SyncLog.d(TAG, "Event ${event.id}: ${live.size} occurrence(s) deleted on this phone stay deleted (this account is a guest)")
        return KeptExclusions(live.map { guestExdateValue(it.instance, it.allDay, zone) }, live.mapTo(HashSet()) { it.instance }, kept.filter { it.id in stale })
    }

    /**
     * Marks as this account's own the occurrences of [event], a series it was invited to (IsOrganizer 0), that it deleted on
     * the phone under a version before 2.2.10 (GuestExclusions.olderOwn says which rows), before [keptGuestExclusions] reads
     * the marked rows for this write over row [rowId] (null: a new row, linked by the series' Proton id alone; review
     * finding R13-UPG-1). Those versions left them unmarked, so this write's purge took them as placeholders and the
     * occurrences showed again, against the owner's decision of 2026-12-19 that an occurrence a guest deletes stays deleted.
     * Once marked they are kept as 2.2.10's own are, and go when the series no longer has their occurrence. Never a row a
     * mapping names (an event of its own on Proton). Throws when the rows or their mappings cannot be read or the mark
     * cannot be written: the event is then not written this time and is tried again (EventDownloadFailures), as afterwards
     * nothing would tell these rows from placeholders. Non-suspend.
     */
    private fun markOlderGuestExclusions(provider: ContentProviderClient, account: Account, androidCalId: Long, rowId: Long?, event: CalendarEventDetail, vEvent: VEvent) {
        if (event.isOrganizer != 0 || !CalendarMapper.isSeries(vEvent)) return
        val (selection, args) = GuestExclusions.olderOwn(androidCalId, rowId ?: -1L, event.id)
        val found = provider.query(SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account), arrayOf(CalendarContract.Events._ID), selection, args, null)
            ?.use { c -> buildList<Long> { while (c.moveToNext()) add(c.getLong(0)) } }
            ?: throw IllegalStateException("no cursor for the occurrences deleted on this phone")
        if (found.isEmpty()) return
        val own = found - trackedRows(account, found)
        if (own.isEmpty()) return
        val marked = GuestExclusions.markOlderOwn(provider, account, androidCalId, rowId ?: -1L, event.id, own)
        SyncLog.i(TAG, "Event ${event.id}: $marked of ${own.size} occurrence(s) this account deleted on the phone before 2.2.10 marked as its own; they stay deleted")
    }

    /**
     * The marked rows of [kept] (a guest's own exclusions of the series [vEvent]) whose occurrence the series as the
     * download writes it ([times]) no longer has (SeriesInstants.occurs, 2.2.10): the organiser moved the series (its start
     * time, date or zone) or changed its rule. Proton web drops the series' own exclusions on such a change, and the
     * occurrence the guest deleted moves with the others; the marked row stayed, matched no occurrence, its stale date went
     * into the EXDATE column at every download, and a series moved back to the old time hid that occurrence again. A start
     * moved by whole periods (an organiser's client that deletes the first occurrence by moving DTSTART) keeps every later
     * occurrence, and so its rows. None when the times are ical4j's (the written columns are not known here) or the series
     * cannot be expanded: the rows stay. Non-suspend.
     */
    private fun staleGuestExclusions(kept: List<GuestExclusions.Kept>, vEvent: VEvent, times: EventTimeColumns?): Set<Long> {
        val start = times?.dtStart ?: return emptySet()
        val rrule = vEvent.getProperty<net.fortuna.ical4j.model.property.RRule>("RRULE")?.value
        return kept.filterTo(ArrayList()) {
            SeriesInstants.occurs(it.instance, start, times.eventTimezone, times.allDay, rrule, times.rdateColumn) == false
        }.mapTo(LinkedHashSet()) { it.id }
    }

    /**
     * Row [rowId]'s expansion set as it holds it now (EventExpansion.read), for the download's update of event [eventId] to
     * carry where Proton's copy leaves a column out (CalendarMapper.carryExpansion, 2.2.10), with the values of its EXDATE
     * column that name one of [kept]'s stale rows taken out (GuestExclusions.columnWithout, read in the row's own zone, the
     * one an earlier download wrote them in; review finding CAL-DL-3): a copy that writes no EXDATE (one missing a part)
     * left them in the column while their rows went, and a series moved back to that time hid the occurrence again in the
     * apps that read the column. Null when the row cannot be read or holds a BLOB in the set (logged): the update then goes
     * as Proton's copy has it, and the stale rows wait for the next download. Non-suspend.
     */
    private fun expansionToCarry(provider: ContentProviderClient, rowId: Long, eventId: String, kept: KeptExclusions): Map<String, String?>? {
        val row = try {
            EventExpansion.read(ResyncFingerprint.queryOf(provider), listOf(rowId))[rowId]
        } catch (e: Exception) {
            SyncLog.w(TAG, "Event $eventId: row $rowId could not be read before its update (${e.javaClass.simpleName}); it goes as Proton's copy has it")
            null
        } ?: return null
        if (row.values.any { it == ResyncFingerprint.BLOB_VALUE }) {
            SyncLog.w(TAG, "Event $eventId: row $rowId holds a value its update cannot carry back; it goes as Proton's copy has it")
            return null
        }
        if (kept.stale.isEmpty()) return row
        val exdate = row[CalendarContract.Events.EXDATE]
        val column = GuestExclusions.columnWithout(
            exdate, kept.stale,
            ICalUtils.normalizeTimezone(row[CalendarContract.Events.EVENT_TIMEZONE] ?: "UTC"),
            (row[CalendarContract.Events.ALL_DAY]?.trim()?.toLongOrNull() ?: 0L) != 0L
        )
        return if (column == exdate) row else row + (CalendarContract.Events.EXDATE to column)
    }

    /**
     * Delete the marked rows [ids] of event [eventId] that name no occurrence of it any more ([staleGuestExclusions]), as
     * the sync adapter and only while each is still a marked cancelled row, once the series was written without their
     * dates (a new row, or an update that carried its EXDATE column without them, [expansionToCarry]). Logs ids and counts.
     * A failure is logged: the next download finds them again. Non-suspend.
     */
    private fun dropStaleGuestExclusions(provider: ContentProviderClient, account: Account, eventId: String, ids: List<Long>) {
        var removed = 0
        val uri = SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account)
        for (id in ids) {
            try {
                removed += provider.delete(
                    uri,
                    "${CalendarContract.Events._ID} = ? AND ${GuestExclusions.MARK_COLUMN} = ? AND ${CalendarContract.Events.STATUS} = ?",
                    arrayOf(id.toString(), GuestExclusions.MARK, CalendarContract.Events.STATUS_CANCELED.toString())
                )
            } catch (e: Exception) {
                SyncLog.w(TAG, "Event $eventId: occurrence row $id kept deleted on this phone, no occurrence of it any more, could not be removed: ${e.javaClass.simpleName}")
            }
        }
        SyncLog.i(TAG, "Event $eventId: $removed of ${ids.size} occurrence(s) kept deleted on this phone are no occurrence of it " +
            "any more (the organiser moved the series or changed its rule); their rows went, and their dates left its EXDATE column")
    }

    /** [exdateValueFor], or the UTC form when java.time does not know [zone]. */
    private fun guestExdateValue(instance: Long, allDay: Boolean, zone: String): String = try {
        exdateValueFor(instance, allDay, zone)
    } catch (e: Exception) {
        exdateValueFor(instance, allDay, "UTC")
    }

    /**
     * Drop the re-keyed marks whose mapping is gone (deleted after the question, or wiped), so the set only ever
     * names events still on this phone (RemoteDeletionGuard.rekeyedIds). One preferences read when nothing is marked,
     * which is the normal case.
     */
    private suspend fun sweepRekeyedMarks(account: Account) {
        val marked = RemoteDeletionGuard.rekeyedIds(context, account.name)
        if (marked.isEmpty() || StartOverEvents.linking(context, account.name)) return
        val stillMapped = HashSet<String>()
        for (chunk in marked.chunked(400)) {
            calendarEventSyncDao.mappedRows(account.name, chunk).mapTo(stillMapped) { it.protonEventId }
        }
        RemoteDeletionGuard.keepOnlyRekeyed(context, account.name, stillMapped)
    }

    /**
     * Drop held server→local event deletions that have nothing left to delete on this phone.
     *
     * Account-level on purpose. The pending set is per (type, account), while [applyServerDeletions]
     * sees ONE calendar from a parallel coroutine, so a sweep placed next to its prunePending would
     * call every other calendar's holds stale; and the whole-calendar hold never goes through that
     * function at all. Two independent kinds of local evidence are consulted and a hold survives if
     * either one says the phone still has something, because this must never become more willing to
     * delete. Nothing is notified here: the block that shows the prompt already cancels it when the
     * held count reaches zero, and re-posts it with the corrected count otherwise.
     *
     * Costs one preferences read on a sync with nothing held, which is the normal case.
     */
    private suspend fun sweepStaleDeletionHolds(account: Account, provider: ContentProviderClient) {
        val gType = RemoteDeletionGuard.TYPE_CALENDAR
        // A "Delete from phone" given before 2.2.10 (a flag over the held events): confirmed events from now on, kept
        // until each is removed (applyConfirmedRemoteDeletions), before anything reads the question.
        RemoteDeletionGuard.adoptLegacyApproval(context, gType, account.name)
        val held = RemoteDeletionGuard.pendingIds(context, gType, account.name)
        if (held.isEmpty()) return
        // What the mapping table claims, checked against the provider: a mapping outlives a row that
        // was removed behind this app's back, and a hold kept alive by such a mapping is exactly the
        // state this sweep exists to end. A failed look must never read as an absence, so null keeps
        // every hold.
        val claims = mutableListOf<MappedRow>()
        for (chunk in held.chunked(400)) claims.addAll(calendarEventSyncDao.mappedRows(account.name, chunk))
        val liveRows = existingEventRowIds(provider, account, claims.map { it.androidEventId }.toSet())
            ?: return
        val stillMapped = claims.filter { it.androidEventId in liveRows }.map { it.protonEventId }.toSet()
        val unmapped = held - stillMapped
        val stillOnPhone =
            if (unmapped.isEmpty()) emptySet() else protonIdsOnPhone(account, provider, unmapped) ?: held
        val sweep = sweepHolds(held, stillMapped, stillOnPhone)
        if (sweep.stale.isEmpty()) return
        if (sweep.remaining.isEmpty()) {
            // Nothing is held any more, so clear rather than prune: clearPending also drops the
            // approved flag, which must not outlive the set of ids it was given for.
            RemoteDeletionGuard.clearPending(context, gType, account.name)
        } else {
            RemoteDeletionGuard.prunePending(context, gType, account.name, sweep.stale)
        }
        // The mappings of the swept ids describe a row that is gone, for an event Proton no longer has
        // either. Leaving them would re-hold the same ids on the very next sync, because a calendar
        // that is empty on Proton counts as a suspicious shrink every time, so the prompt would come
        // straight back. Nothing on the phone and nothing on Proton is touched here, only the bookkeeping.
        var forgotten = 0
        for (protonId in sweep.stale) {
            calendarEventSyncDao.deleteByProtonId(account.name, protonId)
            forgotten++
        }
        SyncLog.w(
            TAG,
            "Dropped $forgotten held deletion(s) for ${account.name}: gone from Proton and gone from " +
                "this phone, so there is nothing left to delete (${sweep.remaining.size} still held)"
        )
    }

    /**
     * Drop per-event retry counters whose event no longer exists.
     *
     * Three families count strikes against one event and each is cleared only when its operation
     * finally succeeds or gives up (a later send without a failure leaves the invitation counter as
     * it is), so an event deleted in between leaves its counter behind for the life of the install.
     * Two were found on a test phone at 2 strikes each, naming rows deleted days earlier, having
     * survived two account removals.
     *
     * Mostly bloat, but the Android-id families have an edge: a row id can be handed to a different
     * event later, and a `delete_reject_count_` left at 2 would cut a good delete short on its first
     * attempt. The invite family is keyed by Proton id, so its liveness comes from the mapping table.
     *
     * Fails closed in the only direction that matters: if the provider cannot be read, nothing is
     * swept, because removing a counter for an event that DOES exist hands it a free strike.
     *
     * The keys name no account, so a counter this account's rows and mappings do not explain is asked of
     * this app's other accounts too ([withOtherAccountsRows], [mappedInOtherAccounts]): until 2.2.0 each
     * account's sync dropped the other accounts' counters, and with two Proton accounts an upload or a
     * deletion Proton kept rejecting never reached its third strike (the invitation counter limits no
     * send). A removed account is not asked, so its counters go here (StaleEventCounters).
     *
     * The deletion pass's refusals and rejections (DeletionPassRefusals) are pruned first, by the mapping
     * table too ([pruneDeletionPassRefusals]). Until 2.2.0 the pass counted its rejections under
     * `delete_reject_count_<protonEventId>`, which this sweep dropped at every sync as naming no row, so
     * its third never came; the family is the tombstones' alone now, by row id, as it was written for.
     */
    private suspend fun sweepStaleRetryCounters(account: Account, provider: ContentProviderClient) {
        // The deletion pass's refusals, one list per account by Proton event id: those whose mapping is gone go.
        pruneDeletionPassRefusals(account)
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val allKeys = prefs.all.keys.toSet()
        val uploadPrefix = "upload_reject_count_"
        val deletePrefix = "delete_reject_count_"
        val invitePrefix = "invite_retry_count_"
        if (allKeys.none { it.startsWith(uploadPrefix) || it.startsWith(deletePrefix) || it.startsWith(invitePrefix) }) {
            return
        }

        // The Android-id families, checked against the provider. A tombstone still counts as existing:
        // its deletion has not been sent yet, so its strikes are still live. A row of another account of
        // this app counts too: the provider numbers every account's rows in one sequence.
        val androidIds = (allKeys.filter { it.startsWith(uploadPrefix) }.map { it.removePrefix(uploadPrefix) } +
            allKeys.filter { it.startsWith(deletePrefix) }.map { it.removePrefix(deletePrefix) })
            .mapNotNull { it.toLongOrNull() }
            .toSet()
        val liveAndroidIds = existingEventRowIds(provider, account, androidIds)
            ?.let { withOtherAccountsRows(provider, account, androidIds, it) }
            ?.mapTo(mutableSetOf()) { it.toString() }

        // The Proton-id family, checked against the mapping table, which is this app's own record of
        // what it has on the phone. Only the ids a counter actually names are asked about, so the
        // query stays bounded however many events the account has. A mapping of another account of
        // this app counts too.
        val countedProtonIds = allKeys.filter { it.startsWith(invitePrefix) }
            .map { it.removePrefix(invitePrefix) }
            .filter { it.isNotEmpty() }
        val mappedProtonIds = mutableSetOf<String>()
        for (chunk in countedProtonIds.chunked(400)) {
            calendarEventSyncDao.mappedRows(account.name, chunk).forEach { mappedProtonIds.add(it.protonEventId) }
        }
        mappedProtonIds.addAll(mappedInOtherAccounts(account, countedProtonIds - mappedProtonIds))

        val stale = staleCounterKeys(allKeys, uploadPrefix, liveAndroidIds) +
            staleCounterKeys(allKeys, deletePrefix, liveAndroidIds) +
            staleCounterKeys(allKeys, invitePrefix, mappedProtonIds)
        if (stale.isEmpty()) return

        val edit = prefs.edit()
        for (key in stale) edit.remove(key)
        edit.apply()
        SyncLog.i(
            TAG,
            "Dropped ${stale.size} retry counter(s) for events that no longer exist on this phone"
        )
    }

    /**
     * Drop collision holds whose event is gone from this phone, and take their prompts down.
     *
     * A held event deleted on Proton is deleted locally by [applyServerDeletions] like any other,
     * and its mapping goes with it, but the hold is kept in preferences and the notification stays
     * on screen. It then asks which version of an event to keep when neither version exists, and
     * both answers act on nothing: "Keep theirs" has nothing to download and "Keep mine" has
     * nothing to upload, so the prompt could not be got rid of at all. The hold also vetoes the
     * upload of the id for ever, and the unchanged-skip fast path with it.
     *
     * Before each sync's download and, since 2.2.10, once more when the sync is done (doPerformSync):
     * until then the prompt about an event that very sync took off the phone, or deleted on Proton,
     * asked on until the next calendar sync, hours later or, on Manual only, whenever the user
     * started one.
     *
     * Same two-evidence rule as [sweepStaleDeletionHolds], and for the same reason: a hold survives
     * if either the mapping or the provider says the phone still has the event, and a failed look
     * keeps every hold. Dropping a hold is not destructive, but it does discard a question the user
     * has not answered, so it must only happen on positive evidence that there is nothing to ask about.
     */
    private suspend fun sweepStaleConflictHolds(account: Account, provider: ContentProviderClient) {
        // The answered ones first: a "Keep mine" whose edit no longer waits, off performCalendarSync (the ART limits).
        sweepSettledKeepMine(account, provider)
        val held = EventConflictGuard.heldIds(context, account.name)
        if (held.isEmpty()) return
        val claims = mutableListOf<MappedRow>()
        for (chunk in held.chunked(400)) claims.addAll(calendarEventSyncDao.mappedRows(account.name, chunk))
        val liveRows = existingEventRowIds(provider, account, claims.map { it.androidEventId }.toSet())
            ?: return
        val stillMapped = claims.filter { it.androidEventId in liveRows }.map { it.protonEventId }.toSet()
        val unmapped = held - stillMapped
        val stillOnPhone =
            if (unmapped.isEmpty()) emptySet() else protonIdsOnPhone(account, provider, unmapped) ?: held
        val sweep = sweepHolds(held, stillMapped, stillOnPhone)
        if (sweep.stale.isEmpty()) return
        val dropped = EventConflictGuard.prune(context, account.name, sweep.remaining)
        for (protonId in dropped) {
            SyncNotificationHelper.cancelEventConflict(context, account.name, protonId)
        }
        SyncLog.w(
            TAG,
            "Dropped ${dropped.size} collision prompt(s) for ${account.name}: the event is gone from this " +
                "phone, so there is no version left to choose (${sweep.remaining.size} still held)"
        )
    }

    /**
     * Retire the "Keep mine" answers (EventConflictGuard.isLocalWins) whose edit no longer waits for an upload (2.2.10,
     * review finding R9CAL-REV-6; EventConflictGuard.settledLocalWins): their row is clean or deleted now, or the event has
     * no mapping any more (its rows wiped by a Remote to Local re-sync or a restore). Such an answer settled the event's next
     * collision too, for the phone's version, without a question. Where an upload ends without Proton taking the edit the
     * answer goes at once ([retireKeepMine]); this finds every other end, before the run's download asks for it. Returns at
     * once when nothing is marked, the normal case; mappings or rows that cannot be read keep every answer. Logs a count.
     */
    private suspend fun sweepSettledKeepMine(account: Account, provider: ContentProviderClient) {
        val marked = EventConflictGuard.localWinsIds(context, account.name)
        if (marked.isEmpty()) return
        try {
            val rowOf = HashMap<String, Long>()
            for (chunk in marked.chunked(400)) {
                calendarEventSyncDao.mappedRows(account.name, chunk).forEach { rowOf[it.protonEventId] = it.androidEventId }
            }
            val settled = StartOverEvents.settled(context, account.name, EventConflictGuard.settledLocalWins(marked, rowOf, unsentRows(provider, rowOf.values.toSet()) ?: return), rowOf.keys)
            if (settled.isEmpty()) return
            EventConflictGuard.clearLocalWins(context, account.name, settled)
            SyncLog.i(TAG, "Dropped ${settled.size} \"Keep mine\" answer(s) of ${account.name} whose edit waits no longer; the next collision of such an event asks again")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncLog.w(TAG, "The \"Keep mine\" answers of ${account.name} were not checked (${e.javaClass.simpleName})")
        }
    }

    /** Which of the event rows [ids] hold an unsent edit (live and DIRTY), or null when they could not be read. Non-suspend. */
    private fun unsentRows(provider: ContentProviderClient, ids: Set<Long>): Set<Long>? {
        val out = HashSet<Long>()
        for (chunk in ids.chunked(400)) {
            provider.query(
                CalendarContract.Events.CONTENT_URI, arrayOf(CalendarContract.Events._ID),
                "${CalendarContract.Events._ID} IN (${chunk.joinToString(",") { "?" }}) AND " +
                    "${CalendarContract.Events.DIRTY} = 1 AND ${CalendarContract.Events.DELETED} = 0",
                chunk.map { it.toString() }.toTypedArray(), null
            )?.use { c -> while (c.moveToNext()) out.add(c.getLong(0)) } ?: return null
        }
        return out
    }

    /**
     * The edit of event row [rowId] waits for no upload any more although Proton did not take it: given up after three
     * rejections, refused for good, out of the range Proton keeps, or an invitation's, whose answer alone went. The "Keep
     * mine" answer that chose it (EventConflictGuard) goes with its DIRTY flag (2.2.10, review finding R9CAL-REV-6). Until
     * then only an upload Proton took retired the answer ([finishUpdateSuccess]), so a later edit of the same event won its
     * collision without a question. One preferences read when nothing is marked, the normal case. Non-suspend: the mapping's
     * read blocks on this IO thread.
     */
    private fun retireKeepMine(account: Account, rowId: Long) {
        val marked = EventConflictGuard.localWinsIds(context, account.name)
        if (marked.isEmpty()) return
        val protonId = runBlocking { calendarEventSyncDao.getByAndroidId(account.name, rowId) }?.protonEventId ?: return
        if (protonId in marked) EventConflictGuard.clearLocalWins(context, account.name, protonId)
    }

    /**
     * Drop the new events held in shared calendars ([NewEventHoldStore]) whose question is gone: the row was deleted,
     * moved to another calendar, or reached Proton ([NewEventHolds.sweep]), on positive evidence only, and before the
     * upload reads its snapshot of them. Returns at once when nothing is held, which is the normal case; a mapping read
     * that fails keeps everything.
     */
    private suspend fun sweepNewEventHolds(account: Account, provider: ContentProviderClient) {
        if (NewEventHoldStore.snapshot(PreferenceManager.getDefaultSharedPreferences(context), account.name).isEmpty()) return
        val mapped = try {
            calendarEventSyncDao.androidEventIdsByAccount(account.name).toHashSet()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncLog.w(TAG, "The new events held for ${account.name} were not checked: the event mappings could not be read")
            return
        }
        NewEventHolds.sweep(context, provider, account, mapped)
    }

    /**
     * Which of [androidEventIds] still exist as rows, or null when the provider could not be read.
     * An empty input is not a question worth asking, so it answers with an empty set.
     */
    private fun existingEventRowIds(
        provider: ContentProviderClient,
        account: Account,
        androidEventIds: Set<Long>
    ): Set<Long>? {
        if (androidEventIds.isEmpty()) return emptySet()
        val found = mutableSetOf<Long>()
        try {
            for (chunk in androidEventIds.chunked(400)) {
                val cursor = provider.query(
                    SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account),
                    arrayOf(CalendarContract.Events._ID),
                    "${CalendarContract.Events._ID} IN (${chunk.joinToString(",") { "?" }})",
                    chunk.map { it.toString() }.toTypedArray(),
                    null
                ) ?: return null
                cursor.use { c -> while (c.moveToNext()) found.add(c.getLong(0)) }
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not check which mapped event rows still exist: ${e.message}")
            return null
        }
        return found
    }

    /**
     * [own], the rows of [androidEventIds] the syncing [account] still has ([existingEventRowIds]), with those another
     * account of this app still has, for [sweepStaleRetryCounters]: the per-row counters name no account, and the
     * provider numbers every account's rows in one sequence. Null when the rows of one of them could not be read
     * ([liveInAnyAccount]), so nothing of the Android-id families is swept, as when this account's could not be. Only
     * the ids [own] lacks are asked about, so one account, or counters of this account's rows alone, read nothing more.
     * Non-suspend.
     */
    private fun withOtherAccountsRows(
        provider: ContentProviderClient,
        account: Account,
        androidEventIds: Set<Long>,
        own: Set<Long>
    ): Set<Long>? {
        val missing = androidEventIds - own
        if (missing.isEmpty()) return own
        val answers = mutableListOf<Set<Long>?>(own)
        for (other in otherAccounts(account)) answers.add(existingEventRowIds(provider, other, missing))
        return liveInAnyAccount(answers)
    }

    /**
     * Which of [protonIds] another account of this app still maps to a row, for [sweepStaleRetryCounters]: an
     * invitation counter names no account, and its event is still known while any account has it. Asks nothing for an
     * empty list.
     */
    private suspend fun mappedInOtherAccounts(account: Account, protonIds: List<String>): Set<String> {
        if (protonIds.isEmpty()) return emptySet()
        val mapped = HashSet<String>()
        for (other in otherAccounts(account)) {
            for (chunk in protonIds.chunked(400)) {
                calendarEventSyncDao.mappedRows(other.name, chunk).forEach { mapped.add(it.protonEventId) }
            }
        }
        return mapped
    }

    /** This app's accounts but [account], as AccountManager lists them now ([otherAccountsToAsk]). Non-suspend. */
    private fun otherAccounts(account: Account): List<Account> {
        val listed = AccountManager.get(context).getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE).map { it.name }
        return otherAccountsToAsk(account.name, listed).map { Account(it, ProtonSyncApp.ACCOUNT_TYPE) }
    }

    /**
     * Which of [protonIds] a row in one of this account's calendars still carries in `_SYNC_ID`.
     *
     * Asked of the provider rather than of the mapping table, because a sync that died between
     * inserting a row and saving its mapping leaves a row with a Proton id and no mapping, and a
     * "Delete from phone" would still have that row to remove. Read as the sync adapter, so a
     * tombstone waiting to be uploaded counts as present for the same reason. Only `_SYNC_ID` is
     * matched, never ORIGINAL_SYNC_ID: that column carries the *parent's* id on an override row, and
     * a child alone is not what the user is being asked about.
     *
     * Null means the provider could not be read at all, which the caller treats as "keep every hold".
     */
    private fun protonIdsOnPhone(
        account: Account,
        provider: ContentProviderClient,
        protonIds: Set<String>
    ): Set<String>? {
        val found = mutableSetOf<String>()
        try {
            val calIds = mutableListOf<Long>()
            val calCursor = provider.query(
                SyncUtils.asCallerSyncAdapter(CalendarContract.Calendars.CONTENT_URI, account),
                arrayOf(CalendarContract.Calendars._ID),
                "${CalendarContract.Calendars.ACCOUNT_NAME} = ? AND ${CalendarContract.Calendars.ACCOUNT_TYPE} = ?",
                arrayOf(account.name, account.type),
                null
            ) ?: return null
            calCursor.use { c -> while (c.moveToNext()) calIds.add(c.getLong(0)) }
            if (calIds.isEmpty()) return emptySet()
            val calPlaceholders = calIds.joinToString(",") { "?" }
            val calArgs = calIds.map { it.toString() }
            for (chunk in protonIds.chunked(200)) {
                val idPlaceholders = chunk.joinToString(",") { "?" }
                val cursor = provider.query(
                    SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account),
                    arrayOf(CalendarContract.Events._SYNC_ID),
                    "${CalendarContract.Events.CALENDAR_ID} IN ($calPlaceholders) AND " +
                        "${CalendarContract.Events._SYNC_ID} IN ($idPlaceholders)",
                    (calArgs + chunk).toTypedArray(),
                    null
                ) ?: return null
                cursor.use { c -> while (c.moveToNext()) c.getString(0)?.let { found.add(it) } }
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not check which held deletions still have a local row: ${e.message}")
            return null
        }
        return found
    }

    /**
     * Persist this calendar's CalendarModelEventID so the next sync can unchanged-skip it.
     *
     * Deliberately conservative in three ways, each guarding against silently absorbing a change:
     *  - partial fetch failures this run leave the cursor untouched, so the next sync re-fetches
     *    the gap instead of believing the calendar is up to date;
     *  - no pre-run baseline (the opening modelevents read failed) likewise leaves it, since we
     *    cannot tell whether anything landed mid-run;
     *  - if the counter advanced DURING the run, save the id we STARTED from so the next sync sees
     *    "changed" and sweeps once more. Bounded by a re-check chain limit, because Proton's
     *    background indexing keeps advancing the counter for a while after a large import and that
     *    noise is indistinguishable from a real edit landing after our fetch.
     */
    private suspend fun persistModelEventId(
        prefs: android.content.SharedPreferences,
        account: Account,
        calInfo: CalendarInfo,
        calLogName: String,
        calMapping: CalendarSyncEntity?,
        currentModelEventId: String?,
        fetchHadFailures: Boolean,
        backfilledReminders: Int
    ) {
        // Save model event ID so next sync can skip unchanged calendars.
        // Re-read AFTER all work is done — captures server-side bumps that happened
        // during our sync run (Proton's background indexing of recent imports keeps
        // advancing the counter even when no user-visible events change). Without
        // this re-read, every scheduled poll runs a full ~4-minute metadata sweep
        // just to discover nothing changed (v1.4.16 fix). Race window: an event
        // created on Proton between our metadata fetch and this final read could be
        // missed; the next genuine change resets the chain.
        // A removal the deletion pass could not carry out also keeps the cursor unsaved while it fails the run (2.2.10,
        // B-018 for the calendar): taken here whatever else the run did, so it holds this run only.
        val retryRemoval = removalRetryCalendars.remove(removalRetryKey(account.name, calInfo.id))
        if (calMapping != null && (fetchHadFailures || retryRemoval)) {
            // Partial fetch failures this run — leave lastModelEventId as-is so the next sync does
            // NOT unchanged-skip and will re-fetch the events we dropped.
            SyncLog.i(TAG, "Not saving modelEventId for $calLogName (partial fetch failures, or events to try again) - next sync re-fetches")
        } else if (calMapping != null && currentModelEventId == null) {
            // No pre-run baseline (the modelevents read at the top of this function failed), so we
            // cannot tell whether anything landed mid-run. Saving the end-of-run id could absorb a
            // concurrent edit, so leave the cursor untouched and let the next sync re-check —
            // same conservative stance as the partial-fetch-failure branch above.
            SyncLog.i(TAG, "Not saving modelEventId for $calLogName (no pre-run baseline) - next sync re-checks")
        } else if (calMapping != null) {
            val preRunId = currentModelEventId
            val finalModelEventId = try {
                val resp = apiClient.getCalendarModelEventLatest(account.name, calInfo.id)
                if (resp.isSuccessful) resp.body()?.get("CalendarModelEventID") as? String else null
            } catch (e: Exception) {
                SyncLog.d(TAG, "Final modelevents/latest read failed for ${calInfo.id}: ${e.message}")
                null
            } ?: preRunId
            if (finalModelEventId != null && preRunId != null) {
                // v1.6.23 absorption-race fix: if the counter advanced DURING this run, something may
                // have landed after our fetch (e.g. another member's edit on a shared calendar).
                // Saving the final id would absorb that change silently — every later poll would log
                // "unchanged, skipping" and the edit would never sync (field-reported). Save the id we
                // STARTED from instead, so the next sync sees "changed" and sweeps once more.
                //
                // Bounded on purpose: Proton's background indexing can keep advancing the counter for
                // a while after a large import (the very reason the end-of-run re-read exists,
                // v1.4.16), and "the sweep applied nothing" cannot distinguish that noise from an edit
                // that landed after our fetch. So cap how many times in a row one calendar may
                // re-sweep; beyond the cap we accept the current id and stop. Any genuine later change
                // bumps the counter again and is picked up normally.
                val chainKey = "modelevent_recheck_chain_${account.name}_${calInfo.id}"
                val chain = prefs.getInt(chainKey, 0)
                val idToSave = when {
                    finalModelEventId == preRunId -> {
                        if (chain != 0) prefs.edit().remove(chainKey).apply()
                        finalModelEventId
                    }
                    chain < SyncConstants.CALENDAR_MODELEVENT_RECHECK_CHAIN_LIMIT -> {
                        prefs.edit().putInt(chainKey, chain + 1).apply()
                        SyncLog.i(TAG, "modelEventId advanced during sync of $calLogName " +
                            "(${preRunId.take(12)}… → ${finalModelEventId.take(12)}…) - saving pre-run id so " +
                            "the next sync re-checks (${chain + 1}/${SyncConstants.CALENDAR_MODELEVENT_RECHECK_CHAIN_LIMIT})")
                        preRunId
                    }
                    else -> {
                        prefs.edit().remove(chainKey).apply()
                        SyncLog.w(TAG, "modelEventId kept advancing across " +
                            "${SyncConstants.CALENDAR_MODELEVENT_RECHECK_CHAIN_LIMIT} consecutive syncs of $calLogName " +
                            "(server-side churn) - accepting current id to stop re-sweeping")
                        finalModelEventId
                    }
                }
                calendarSyncDao.upsert(calMapping.copy(lastModelEventId = idToSave))
                if (backfilledReminders > 0) {
                    SyncLog.i(TAG, "$calLogName: added the calendar's default reminders to $backfilledReminders previously-synced event(s)")
                }
                SyncLog.d(TAG, "Saved modelEventId for $calLogName")
            }
        }
    }

    /** Per-calendar lookups computed once, so the apply loop needn't re-query them per event. */
    private class EventApplyContext(
        val userAddressEmails: Set<String>,
        val calendarMemberEmail: String?,
        val masterIdByUid: Map<String, String>,
        /** This run's read of the calendar's settings: its default reminders, or why they are not known (B-012). */
        val settingsRead: CalendarSettingsRead,
        val locallyDirtyIds: Set<Long>,
        /** Null when the Reminders table could not be read: nothing is backfilled then ([needsReminderBackfill]). */
        val eventIdsWithReminders: Set<Long>?,
        /** False when [locallyDirtyIds] stands in for a read that failed: nothing is re-timed then ([isRetimeDue]). */
        val dirtyReadOk: Boolean = true,
        /**
         * Set when an event was left unchanged because a key is missing (noteUndecryptableEvent, 2.2.9): the calendar's
         * cursor is then not saved, so the next sync downloads it again instead of taking its unchanged-skip.
         */
        val retryUndecryptable: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false),
        /**
         * Set when the next sync must go through this calendar's events again although Proton did not change them (2.2.10):
         * its default reminders could not be read (DefaultReminders, B-012), or an event the repair reset with an unsent
         * edit could not be fetched (RepairHold, B-113). The cursor is then not saved, as for [retryUndecryptable].
         */
        val retryCalendar: java.util.concurrent.atomic.AtomicBoolean =
            java.util.concurrent.atomic.AtomicBoolean(DefaultReminders.retriesDownload(settingsRead.known)),
        /** Whether this run counted the failure of leaving events for the calendar's unknown defaults: once a calendar. */
        val defaultsHoldCounted: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false),
        /** The calendar's download counts (2.2.10, B-017): each event that could not be brought to the phone. */
        val strikes: EventDownloadStrikes,
        /** Every event Proton lists in the calendar, when this run's listing was complete: older counts are dropped. */
        val knownIds: Set<String>? = null,
        /**
         * Set when an event's write failed and that fails the run (noteEventNotWritten, 2.2.10, B-017): the cursor is not
         * saved either, so the next sync tries it again.
         */
        val retryFailed: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false)
    ) {
        /** The calendar's default reminders, or null when they could not be read ("not known", never "none"). */
        val calendarSettings: CalendarSettingsData? get() = settingsRead.settings
    }

    /**
     * Decrypt, map and write every fetched event into CalendarContract.
     *
     * This is where the download side's data-loss protections live, and all of them are
     * load-bearing:
     *  - the `existing.lastModified >= event.changeTime` skip gate, which is why unchanged
     *    events are cheap — several features had to work around it rather than remove it;
     *  - the [EventConflictGuard] hold / "keep mine" / fingerprint classification, which is what
     *    stops a newer server copy from silently destroying an unsent local edit;
     *  - `preserveDirty`, which keeps a pending personal-part (reminder or colour) edit
     *    uploadable after the server's shared fields have been applied;
     *  - one `applyBatch` per event covering the event row, its reminders and its attendees. A
     *    single rejected column fails the WHOLE batch, so never add an Events column here without
     *    first checking it is writable on UPDATE (this is how SELF_ATTENDEE_STATUS silently voided
     *    every event update for ten releases).
     *
     * Split out of syncCalendarEvents for the coroutine state-machine ceiling. The loop moved
     * verbatim, so every `continue` still refers to this same loop.
     *
     * @return how many previously-synced events were given the calendar's default reminders.
     */
    private suspend fun applyFetchedEvents(
        account: Account,
        provider: ContentProviderClient,
        calInfo: CalendarInfo,
        androidCalId: Long,
        calKeys: List<CalendarKey>,
        calPassphrases: List<CalendarPassphrase>,
        syncResult: SyncResult,
        isExternalCalendar: Boolean,
        calLogName: String,
        filteredEvents: List<CalendarEventDetail>,
        existingEventMappings: Map<String, CalendarEventSyncEntity>,
        ctx: EventApplyContext
    ): Int {
        val userAddressEmails = ctx.userAddressEmails
        val calendarMemberEmail = ctx.calendarMemberEmail
        val masterIdByUid = ctx.masterIdByUid
        val calendarSettings = ctx.calendarSettings
        val locallyDirtyIds = ctx.locallyDirtyIds
        val eventIdsWithReminders = ctx.eventIdsWithReminders

        var backfilledReminders = 0

        var processedCount = 0
        for (event in filteredEvents) {
            processedCount++

            val existing = StartOverEvents.known(provider, androidCalId, calInfo.type, event, existingEventMappings[event.id], locallyDirtyIds, userAddressEmails, calendarMemberEmail) { decryptAndParseVEvent(account, event, calKeys, calPassphrases, isExternalCalendar, calLogName).run { StartOverEvents.Copy(vEvent, times, proof) } }
            if (existing != null && event.changeTime > 0 && existing.lastModified >= event.changeTime &&
                !isRetimeDue(existing, ctx, provider)
            ) {
                backfilledReminders += finishUnchangedEvent(
                    existing = existing,
                    event = event,
                    calendarSettings = calendarSettings,
                    eventIdsWithReminders = eventIdsWithReminders,
                    locallyDirtyIds = locallyDirtyIds,
                    provider = provider,
                    account = account,
                    calInfo = calInfo
                )
                // It came down, and the phone has it as Proton does: an earlier failure of it no longer counts.
                ctx.strikes.succeeded(event.id)
                continue
            }
            // A row the repair reset only looks changed: with an unsent edit and Proton's copy still the phone's, the edit
            // goes up as it is instead of behind a collision prompt about a change nobody made (RepairHold, B-113).
            if (existing != null && stampsUnchangedReset(account, provider, calInfo, androidCalId, calKeys, calPassphrases,
                    isExternalCalendar, calLogName, event, existing, ctx)
            ) continue

            // Past this point the server copy is newer than ours. If the local row ALSO has unsent
            // edits, applying the server version would silently destroy them.
            var preserveLocalDirty = false
            val collision = classifyLocalCollision(
                account = account,
                provider = provider,
                calInfo = calInfo,
                calLogName = calLogName,
                event = event,
                existing = existing,
                locallyDirtyIds = locallyDirtyIds
            )
            if (collision == LocalCollision.SKIP_EVENT) continue
            if (collision == LocalCollision.PRESERVE_LOCAL_DIRTY) preserveLocalDirty = true
            // An event that inherits default reminders this run could not read waits for the next download (B-012).
            if (collision == LocalCollision.APPLY_SERVER && leavesForUnknownDefaults(account, event, ctx, syncResult)) continue

            // Orphan reclaim: with no Room mapping for this Proton event, a row may still
            // exist in CalendarContract carrying _SYNC_ID == event.id — e.g. the mapping was
            // cleared (forced resync / DB reset) while the OS calendar row survived, or a
            // prior sync threw between the row insert and the mapping upsert. Matching is
            // otherwise mapping-only, so without adopting that row we would INSERT a second
            // copy (the duplicate-event bug, worst on subscribed/custom-window calendars).
            // Reclaim it → UPDATE in place and re-map below instead of duplicating.
            val reclaimedId = if (existing == null) findLocalEventBySyncId(provider, androidCalId, event.id) else null
            if (reclaimedId != null) {
                SyncLog.i(TAG, "Reclaimed orphan local row $reclaimedId for event ${event.id} in $calLogName - updating in place instead of inserting a duplicate")
            }
            val effectiveExistingId = existing?.androidEventId ?: reclaimedId

            try {
                val downloaded = decryptAndParseVEvent(
                    account = account,
                    event = event,
                    calKeys = calKeys,
                    calPassphrases = calPassphrases,
                    isExternalCalendar = isExternalCalendar,
                    calLogName = calLogName
                )
                val vEvent = downloaded.vEvent

                // Exception/override handling. A single-occurrence override carries a RECURRENCE-ID
                // and shares its recurring master's UID; the master is the same-UID event that carries
                // an RRULE or an RDATE (an override never does). Record masters as we go, and link an override to
                // the master's Proton id (its _SYNC_ID). Matching by UID — NOT "the first other
                // mapping" — is what makes the override attach to the right series instead of an
                // arbitrary event.
                val recurrenceId = vEvent.getProperty<net.fortuna.ical4j.model.property.RecurrenceId>("RECURRENCE-ID")
                val eventUid = vEvent.uid?.value ?: event.uid
                // Master from the cleartext pre-pass (covers every master in this fetch), else an
                // earlier-synced master still in the DB (storedMasterOf). Matched by UID,
                // never arbitrarily: this is what attaches the override to its own series.
                val parentSyncId = if (recurrenceId != null) {
                    masterIdByUid[eventUid] ?: storedMasterOf(account, provider, calInfo, event.id, eventUid)
                } else null
                if (recurrenceId != null) {
                    SyncLog.d(TAG, "Exception event id=${event.id} uid=$eventUid RECURRENCE-ID=${recurrenceId.value} in $calLogName: parentSyncId=${parentSyncId ?: "<unresolved>"}${if (parentSyncId == null) " - recurring master not found (outside window or not yet synced); inserting UNLINKED" else ""}")
                }

                val androidEventId = writeFetchedEventRows(
                    provider = provider,
                    account = account,
                    calInfo = calInfo,
                    androidCalId = androidCalId,
                    calLogName = calLogName,
                    event = event,
                    downloaded = downloaded,
                    effectiveExistingId = effectiveExistingId,
                    parentSyncId = parentSyncId,
                    userAddressEmails = userAddressEmails,
                    calendarMemberEmail = calendarMemberEmail,
                    calendarSettings = calendarSettings,
                    locallyDirtyIds = locallyDirtyIds,
                    preserveLocalDirty = preserveLocalDirty,
                    processedCount = processedCount,
                    // Its mapping: whether the repair reset the series (B-113), whether this member cleared its reminders
                    // (B-035), and Proton's last copy, for what the write may empty (ClearedFields.forRow, CTS-1).
                    existing = existing
                )

                calendarEventSyncDao.upsert(
                    buildFetchedMapping(
                        account = account,
                        calInfo = calInfo,
                        event = event,
                        downloaded = downloaded,
                        eventUid = eventUid,
                        recurrenceId = recurrenceId,
                        provider = provider,
                        androidEventId = androidEventId,
                        existing = existing
                    )
                )
                ctx.strikes.succeeded(event.id)

                synchronized(syncResult.stats) { syncResult.stats.numInserts++ }
                if (processedCount % 50 == 0 || processedCount == filteredEvents.size) {
                    SyncLog.i(TAG, "$calLogName: decrypted $processedCount/${filteredEvents.size} events")
                    SyncNotificationHelper.updateProgress(
                        context, account.name, "calendar",
                        "decrypting", processedCount, filteredEvents.size
                    )
                }
            } catch (e: Throwable) {
                // One handler, which tells the failures apart (noteEventFailure): each catch clause of this suspend
                // function costs it some 1,800 dex units in the debug build (measured for 2.2.10: four clauses 9,750, one 4,106).
                noteEventFailure(account, calInfo, calLogName, event, e, syncResult, ctx)
            }
        }
        ctx.strikes.save(ctx.knownIds)

        return backfilledReminders
    }

    /**
     * The master of a single edit that this run's fetch does not hold: an earlier-synced event of the calendar with the
     * edit's UID ([eventUid]), no RECURRENCE-ID of its own, and an RRULE cached on its mapping. Since 2.2.10 (B-016) also
     * one of RDATEs alone, which caches no RRULE: its row on the phone carries the RDATE. Null when there is none, and
     * the edit is written unlinked as before.
     */
    private suspend fun storedMasterOf(
        account: Account,
        provider: ContentProviderClient,
        calInfo: CalendarInfo,
        eventId: String,
        eventUid: String
    ): String? {
        val sameUid = calendarEventSyncDao.getAllByCalendar(account.name, calInfo.id)
            .filter { it.cachedUid == eventUid && it.cachedRecurrenceId == null && it.protonEventId != eventId }
        sameUid.firstOrNull { it.cachedRrule != null }?.let { return it.protonEventId }
        return sameUid.firstOrNull { m -> m.androidEventId?.let { hasRdate(provider, it) } == true }?.protonEventId
    }

    /**
     * Whether the phone's row [androidEventId] has an RDATE; null when it cannot be read, which the download's proof counts
     * as holding one (ClearedFields.forRow, 2.2.10, CTS-1: a series the phone made of extra dates keeps them) and
     * [storedMasterOf] as none.
     */
    private fun hasRdate(provider: ContentProviderClient, androidEventId: Long): Boolean? = try {
        provider.query(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, androidEventId),
            arrayOf(CalendarContract.Events.RDATE), null, null, null
        )?.use { c -> if (c.moveToFirst()) !c.getString(0).isNullOrBlank() else null }
    } catch (e: Exception) {
        null
    }

    /**
     * Why an event of applyFetchedEvents did not come down, and what the run does about it: an encrypted part that did not
     * decrypt keeps 2.2.9's rule (noteUndecryptableEvent); any other exception, or the NotImplementedError a crypto stub
     * once threw, is a write that failed (noteEventNotWritten, 2.2.10, B-017). A cancelled run is no failure of the event
     * and goes on up, as does any other Error. Non-suspend, for the ART limits.
     */
    private fun noteEventFailure(
        account: Account,
        calInfo: CalendarInfo,
        calLogName: String,
        event: CalendarEventDetail,
        e: Throwable,
        syncResult: SyncResult,
        ctx: EventApplyContext
    ) {
        when (e) {
            is kotlinx.coroutines.CancellationException -> throw e
            is RowEditedMeanwhile -> leaveEditMadeMeanwhile(calLogName, event, e.rowId, ctx)
            is me.proton.sync.crypto.EventDecryptionIncomplete -> noteUndecryptableEvent(account, calInfo, event.id, e, syncResult, ctx)
            is Exception, is NotImplementedError -> noteEventNotWritten(account, calInfo, calLogName, event, e, syncResult, ctx)
            else -> throw e
        }
    }

    /**
     * An event edited or deleted on the phone after this calendar's changed rows were read, found as Proton's version was
     * about to be written over it (row [rowId]; RowEditedMeanwhile, 2.2.10, round 11). Through round 10 it was: the edit was
     * gone, its DIRTY flag with it. Nothing was written, its mapping keeps the version both sides had, and the calendar's
     * cursor is not saved, so the next sync fetches the event again and finds it changed on both sides: it asks which
     * version to keep, or merges the two where the phone's edit is this member's own ([classifyLocalCollision]). This run's
     * upload leaves the row alone ([readDirtyRows]). No failure of the event or of the run. Non-suspend.
     */
    private fun leaveEditMadeMeanwhile(calLogName: String, event: CalendarEventDetail, rowId: Long, ctx: EventApplyContext) {
        SyncLog.i(TAG, "Event ${event.id} in $calLogName: row $rowId was edited on the phone while this sync brought Proton's version down; " +
            "that is not written over it, and the next sync looks at both")
        runNotes?.edited(rowId)
        ctx.retryCalendar.set(true)
    }

    /**
     * An event the download could not write to the phone (2.2.10, B-017): its text did not parse, or the mapper, the
     * provider or the app's database refused it. Until 2.2.10 only counted as skipped, so the run reported a clean sync
     * while the event was missing on the phone, or out of date there. Now it is counted (EventDownloadFailures), and its
     * first [EventDownloadFailures.MAX_REPORTED] failures fail their run with a reason and keep the calendar's cursor
     * unsaved, so the next sync tries it again; later ones are logged and skipped, as before, so one event that never
     * writes does not fail every sync. Non-suspend, for the ART limits.
     */
    private fun noteEventNotWritten(
        account: Account,
        calInfo: CalendarInfo,
        calLogName: String,
        event: CalendarEventDetail,
        e: Throwable,
        syncResult: SyncResult,
        ctx: EventApplyContext
    ) {
        val strikes = ctx.strikes.failed(event.id)
        if (!EventDownloadFailures.failsRun(strikes)) {
            SyncLog.w(TAG, "Event ${event.id} in $calLogName could not be written again (failure $strikes), " +
                "no longer failing the sync for it: ${e.javaClass.simpleName}")
            runNotes?.gaveUp(calInfo.id, event.id)
            synchronized(syncResult.stats) { syncResult.stats.numSkippedEntries++ }
            return
        }
        SyncLog.e(TAG, "Failed to sync event id=${event.id} uid=${event.uid} in $calLogName, failure $strikes of " +
            "${EventDownloadFailures.MAX_REPORTED} that fail the sync", e)
        synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ }
        ctx.retryFailed.set(true)
        SyncUtils.recordSwallowedFailure("calendar", account.name, EventDownloadFailures.writeReason(calInfo.id), e)
    }

    /**
     * The events of this run whose GET failed (2.2.10, B-017; EventDownloadFailures): until 2.2.10 only counted, so the
     * run reported success while they were missing on the phone or out of date. One Proton calls gone is deleted since the
     * listing and fails nothing; one about the connection or the session fails the run every time, with Proton's status
     * or the network cause, and so does one that threw unless it is the only one of the fetch that threw
     * (EventDownloadFailures.classify); one Proton refused counts a failure of the event and fails its first runs.
     *
     * Returns whether this run's fetch still counts as incomplete: its all-time list failed, or a GET failed that is not
     * given up on. Until 2.2.10 every failed GET counted, so one event Proton refused for good held the calendar's
     * deletion pass back and kept its cursor unsaved at every sync for ever; given up on (its failures past
     * [EventDownloadFailures.MAX_REPORTED]), it does neither, as its id is in the listing either way and so is never
     * taken for deleted. Non-suspend.
     */
    private fun noteFailedEventGets(
        account: Account,
        calInfo: CalendarInfo,
        fetch: CalendarFetchResult,
        syncResult: SyncResult,
        strikes: EventDownloadStrikes
    ): Boolean {
        var incomplete = fetch.idsIncomplete
        val thrown = fetch.failedGets.count { it.httpCode == null }
        for (f in fetch.failedGets) {
            val status = f.httpCode?.let { "HTTP $it" + (f.protonCode?.let { code -> " (Code $code)" } ?: "") }
                ?: f.cause?.javaClass?.simpleName ?: "no event"
            val fails = when (EventDownloadFailures.classify(f, thrown)) {
                EventDownloadFailures.GetFailure.GONE -> {
                    SyncLog.i(TAG, "Event ${f.eventId} is gone from Proton since the listing ($status)")
                    incomplete = true
                    false
                }
                EventDownloadFailures.GetFailure.TRANSIENT -> true
                EventDownloadFailures.GetFailure.REFUSED -> {
                    val n = strikes.failed(f.eventId)
                    EventDownloadFailures.failsRun(n).also {
                        if (!it) SyncLog.w(TAG, "Event ${f.eventId} still not downloaded ($status, failure $n), no longer failing the sync for it")
                        if (!it) runNotes?.gaveUp(calInfo.id, f.eventId)
                    }
                }
            }
            if (!fails) continue
            incomplete = true
            SyncLog.w(TAG, "Event ${f.eventId} of calendar ${calInfo.id.take(8)} not downloaded: $status")
            synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ }
            SyncUtils.recordSwallowedFailure("calendar", account.name, EventDownloadFailures.getReason(calInfo.id, f.httpCode), f.cause)
        }
        return incomplete
    }

    /**
     * An event left as it is on the phone because an encrypted part of it did not decrypt (EventDecryptionIncomplete,
     * 2.2.9). Until 2.2.9 it was written without its title and description, recorded as synced and never downloaded again,
     * while the run reported success. When a key is missing (DecryptionFailures.reported) it is a failure of the run,
     * which says so and keeps the calendar's cursor unsaved ([EventApplyContext.retryUndecryptable]), and the account's
     * keys are read again by the next sync; with every key loaded it is skipped with a log line, as one encrypted to a key
     * the account no longer has. Such a one the phone already has ([eventId]) is marked to be downloaded again (round 11):
     * its calendar's cursor is saved, so nothing else says later that the phone has an older version of it than Proton, and
     * an edit of it on the phone would replace that version without a question ([resolveUpdateBaseline]). Logged without the
     * stack: a missing key fails every event of the calendar. Non-suspend, for the ART limits.
     */
    private fun noteUndecryptableEvent(
        account: Account,
        calInfo: CalendarInfo,
        eventId: String,
        e: me.proton.sync.crypto.EventDecryptionIncomplete,
        syncResult: SyncResult,
        ctx: EventApplyContext
    ) {
        if (!me.proton.sync.DecryptionFailures.reported(SyncUtils.keysIncomplete(account.name))) {
            SyncLog.w(TAG, "Left unchanged on the phone, though every key of the account loaded: ${e.message}")
            synchronized(syncResult.stats) { syncResult.stats.numSkippedEntries++ }
            runBlocking { calendarEventSyncDao.setSyncTag(account.name, listOf(eventId), EventRetimePlanner.RETIME_TAG) }
            runNotes?.gaveUp(calInfo.id, eventId)
            return
        }
        SyncLog.w(TAG, "Left unchanged on the phone: ${e.message}")
        synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ }
        ctx.retryUndecryptable.set(true)
        SyncUtils.invalidateKeyCache(account.name)
        SyncUtils.recordSwallowedFailure("calendar", account.name, me.proton.sync.DecryptionFailures.calendarReason(calInfo.id))
    }

    /**
     * The lasting notice of events the download gave up on (2.2.10, B-017; EventDownloadFailures): from an event's third
     * failure on, its calendar is named, because Android's own retries of the failed runs use the three up within minutes
     * and every later failure is only logged. Settled once every calendar of the run saved its counts. The counts of a
     * calendar the account no longer syncs go first ([calendars] is Proton's whole list; an external one is not synced
     * while [includeExternal] is off). Then, by the contacts' rule, the notice is posted when an event joined since a sync
     * last settled it, brought up to date while still shown when one left, and withdrawn once none is left; what it names
     * is kept last, so a sync that stopped between a third failure and this step leaves the next one to post it. Each
     * calendar by the name this run gave its row, else its mapping's, else the start of its id. Names appear in the
     * notification only, never in the log. Off the suspend function that calls it, for the ART limits.
     */
    private fun noticeUndownloadedEvents(
        accountName: String,
        calendars: List<CalendarInfo>,
        includeExternal: Boolean,
        jobs: List<CalendarJob>,
        existingCalMappings: Map<String, CalendarSyncEntity>
    ) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val synced = calendars.filter { includeExternal || it.type == 0 }.map { it.id }
        EventDownloadFailures.retainCalendars(prefs, accountName, synced.toSet())
        // And the series the bulk-deletion restore awaits in a calendar no longer synced (AwaitedSeries, R7-CALDL-REV-1).
        AwaitedSeries.retainCalendars(prefs, accountName, synced.toSet())
        val now = EventDownloadFailures.givenUp(prefs, accountName)
        val notice = EventDownloadFailures.notice(EventDownloadFailures.noticedIds(prefs, accountName), now) {
            SyncNotificationHelper.isEventDownloadsFailedShown(context, accountName)
        }
        if (notice == me.proton.sync.contacts.ContactDeletionFailures.Notice.CANCEL) {
            SyncNotificationHelper.cancelEventDownloadsFailed(context, accountName)
        } else if (notice == me.proton.sync.contacts.ContactDeletionFailures.Notice.POST) {
            val names = jobs.associate { it.calInfo.id to it.displayName }
            SyncNotificationHelper.notifyEventDownloadsFailed(
                context, accountName,
                EventDownloadFailures.calendarsOf(now, synced).map { id ->
                    names[id] ?: existingCalMappings[id]?.displayName?.takeIf { it.isNotBlank() } ?: id.take(8)
                }
            )
        }
        EventDownloadFailures.rememberNoticed(prefs, accountName, now)
    }

    /**
     * Whether the server's version may be applied over a local row that is also dirty.
     *
     * This is the guard that keeps a two-sided edit from silently losing one side: a held event and a
     * keep-mine event are skipped, a personal-only change keeps its dirty flag, and a genuine collision
     * holds BOTH versions and asks.
     */
    private fun classifyLocalCollision(
        account: Account,
        provider: ContentProviderClient,
        calInfo: CalendarInfo,
        calLogName: String,
        event: CalendarEventDetail,
        existing: CalendarEventSyncEntity?,
        locallyDirtyIds: Set<Long>
    ): LocalCollision {
        // It may be a new event of this phone's own, which Proton could not be asked for (SentCreate, 2.2.10, round 12).
        if (existing == null && leftForItsCreate(account, calInfo, event)) return LocalCollision.SKIP_EVENT
        val localRowId = existing?.androidEventId
        if (localRowId != null && localRowId in locallyDirtyIds) {
            if (EventConflictGuard.isHeld(context, account.name, event.id)) {
                // Already waiting on the user, so touch neither side. The prompt is re-posted only if
                // it is no longer on screen: a held event syncs in neither direction, so the prompt is
                // the only way out, and it goes away on its own at a reboot, at a swipe, and when the
                // account is renamed (its id carries the account name). Re-posting uses the same id, so
                // a prompt that is still standing is left exactly as it is rather than repeated.
                if (!SyncNotificationHelper.isEventConflictShowing(context, account.name, event.id)) {
                    SyncLog.i(TAG, "Collision prompt for event ${event.id} is no longer showing; posting it again")
                    notifyEventConflict(account, calInfo.id, event, localRowId, provider)
                }
                return LocalCollision.SKIP_EVENT
            }
            if (EventConflictGuard.isLocalWins(context, account.name, event.id)) {
                // User already chose "Keep mine" and the upload has not pushed it yet. Leave
                // the local row alone; applying the server's version here would overwrite the
                // very edit they just told us to keep, and re-running the collision check would
                // simply re-hold the event, which is why this marker exists.
                SyncLog.d(TAG, "Event ${event.id}: keeping the local version pending upload (user chose 'keep mine')")
                return LocalCollision.SKIP_EVENT
            }
        }
        // Proton's newer copy is this phone's own update, whose answer did not arrive (2.2.10, round 11): no question.
        if (existing != null && localRowId != null && isOwnLostUpdate(provider, event, existing, localRowId, locallyDirtyIds)) {
            return LocalCollision.SKIP_EVENT
        }
        if (localRowId != null && localRowId in locallyDirtyIds) {
            val currentFingerprint = EventConflictGuard.fingerprintLocalRow(provider, localRowId)
            // Since 2.2.10 with an organiser's guest list too, which the shared fingerprint leaves out (GuestBaseline).
            val shared = EventConflictGuard.classify(existing.sharedFingerprint, currentFingerprint)
            when (withGuestEdits(shared, account, provider, event, existing, localRowId)) {
                EventConflictGuard.Resolution.PERSONAL_ONLY -> {
                    // Only reminders or colour changed locally. Those are this member's personal
                    // part and go via PUT .../events/{id}/personal, so they do not collide with
                    // anything the server did: apply the server's version but KEEP the dirty
                    // flag so the personal change still uploads afterwards.
                    return LocalCollision.PRESERVE_LOCAL_DIRTY
                }
                EventConflictGuard.Resolution.CONFLICT -> {
                    EventConflictGuard.hold(context, account.name, event.id)
                    SyncLog.w(
                        TAG,
                        "Collision on event ${event.id} in $calLogName: shared fields changed " +
                            "both locally and on the server. Holding BOTH versions and asking the user; " +
                            "this event is skipped by download and upload until answered."
                    )
                    notifyEventConflict(account, calInfo.id, event, localRowId, provider)
                    return LocalCollision.SKIP_EVENT
                }
            }
        }
        // Deleted on this phone, its deletion not sent yet (2.2.10, round 9): Proton's newer copy goes into the tombstone and
        // its mapping without the event's times ([writeFetchedEventRows]), a one-off event's, a single edit's or a series'
        // alike. Not skipped (review finding R9CAL-REV-1): the deletion's cancellation is mailed from them, so a guest Proton
        // web added since the last sync heard nothing, and one of a meeting moved there got a SEQUENCE older than their copy.
        // The deletion still goes up (readDirtyRows reads deleted rows), and one Proton refuses for good still brings the
        // event back (restoreRefusedDelete: the tombstone and its mapping go, the next download writes the event anew).
        if (localRowId != null && LocalEdits.deletedOnPhone(locallyDirtyIds, localRowId)) return LocalCollision.APPLY_TO_DELETED

        return LocalCollision.APPLY_SERVER
    }

    /**
     * Whether Proton's copy of an event ([event]) is an update this phone sent whose answer did not arrive (SentUpdate; 2.2.10,
     * round 11) while something of the event still waits to go up: its row ([rowId]), or a cancelled occurrence of it, which
     * goes up as the series' update. The download then leaves the event alone, and this run's upload sends it once more, a
     * later edit included ([resolveUpdateBaseline] reads Proton's copy for it). Before, the user was asked which version to
     * keep although both sides held the same edit; and an edit undone on the phone meanwhile read as none at all, as the
     * mapping still holds the version before both, so Proton's was written over it. Non-suspend.
     */
    private fun isOwnLostUpdate(
        provider: ContentProviderClient,
        event: CalendarEventDetail,
        existing: CalendarEventSyncEntity,
        rowId: Long,
        locallyDirtyIds: Set<Long>
    ): Boolean {
        if (!SentUpdate.isCopyOf(existing.updateSent, event)) return false
        if (rowId !in locallyDirtyIds && rowId !in parentsOfRows(provider, locallyDirtyIds)) return false
        SyncLog.i(TAG, "Event ${event.id}: Proton's copy is the update this phone sent, whose answer did not arrive; nothing to ask, " +
            "row $rowId goes up once more with what waits on the phone")
        return true
    }

    /**
     * The collision guard's answer ([shared], from the shared fingerprint) once an organiser's guest list is in it
     * (GuestBaseline, 2.2.10): a personal-only change of a row whose guests differ from the ones the last sync recorded is
     * a collision, as an edited title is. Before, the download wrote Proton's guest list over the phone's and the upload
     * sent Proton's back, so a guest added or removed on the phone was lost when Proton had changed the event meanwhile.
     * The rows are read only for a personal-only change of an event this account organises. One whose guests no sync has
     * recorded, last synced before 2.2.10, is a collision unless they are Proton's ([guestEditNotRecorded]). Non-suspend.
     */
    private fun withGuestEdits(
        shared: EventConflictGuard.Resolution,
        account: Account,
        provider: ContentProviderClient,
        event: CalendarEventDetail,
        existing: CalendarEventSyncEntity,
        localRowId: Long
    ): EventConflictGuard.Resolution {
        val organises = event.isOrganizer != 0
        if (shared != EventConflictGuard.Resolution.PERSONAL_ONLY || !organises) return shared
        if (existing.guestFingerprint == null) {
            return GuestBaseline.resolve(shared, guestEditNotRecorded(provider, account, event, existing, localRowId))
        }
        val edited = GuestBaseline.editedOnPhone(existing.guestFingerprint, guestBaselineOf(provider, account.name, localRowId), organises)
        if (edited) {
            SyncLog.i(TAG, "Event ${event.id}: its guests were changed on this phone since the last sync, and Proton changed the event too")
        }
        return GuestBaseline.resolve(shared, edited)
    }

    /**
     * Whether event row [rowId], whose guests no sync has recorded (GuestBaseline), may hold a guest added or removed on the
     * phone ([withGuestEdits]; 2.2.10, review finding R11FIX-REV-1): unless they are exactly the ones Proton's copy ([event])
     * lists (GuestBaseline.areProtons), every page of them read. Also while an update of it has no answer yet
     * ([existing]'s updateSent): that update may have brought a guest to Proton who was never invited. Rows or pages that
     * cannot be read count as a change, as an unreadable list does. Not in a subscribed or holiday calendar (as every sync
     * notes it, RangeTrimRunner.noteCalendarType), of which nothing is ever sent. Through that finding the shared fields alone
     * decided for every event last synced by 2.2.9 or earlier: a guest added there while Proton had a newer version of the
     * event went without a word, on the phone too. Logs the event's id only. Non-suspend.
     */
    private fun guestEditNotRecorded(
        provider: ContentProviderClient,
        account: Account,
        event: CalendarEventDetail,
        existing: CalendarEventSyncEntity,
        rowId: Long
    ): Boolean {
        val external = SyncPreferences.calendarExternalKey(account.name, existing.protonCalendarId)
        if (PreferenceManager.getDefaultSharedPreferences(context).getBoolean(external, false)) return false
        val own = guestOwnAddresses(account.name)
        val same = existing.updateSent == null && try {
            val phone = readAttendeeEmailsOrNull(provider, rowId)?.let { RepairHold.guests(it, own) }
            val listed = serverAttendeesOf(account, existing.protonCalendarId, event)
            phone != null && GuestBaseline.areProtons(
                phone, if (listed == null) emptySet() else listed.statusByToken.keys.takeUnless { listed.truncated }, own,
                listOfNotNull(event.uid, existing.cachedUid)
            )
        } catch (e: Exception) {
            SyncLog.w(TAG, "Event ${event.id}: the guests Proton lists for it could not be read (${e.javaClass.simpleName})")
            false
        }
        if (!same) {
            SyncLog.i(TAG, "Event ${event.id}: no sync has recorded its guests, and the phone's are not known to be the ones Proton lists; " +
                "taken for changed on this phone, and Proton changed the event too")
        }
        return !same
    }

    /** A downloaded event as parsed: ical4j's VEVENT, plus its times read from the text ical4j parsed. */
    private class DownloadedEvent(
        val vEvent: VEvent,
        /** Null when the text could not be read with certainty: the event keeps ical4j's times, as before 1.11.5. */
        val times: EventTimeColumns?,
        /** The RECURRENCE-ID line exactly as Proton sent it, when ical4j saw one too: cached_recurrence_id. */
        val recurrenceIdLine: String?,
        /** What Proton's shared parts hold that an update must carry over (EventCarryOver, B-011); null when not known. */
        val carryOver: EventCarryOver.Lines? = null,
        /** What this copy proves gone on Proton, which a write over the event's row empties (ClearedFields, B-036, 2.2.10). */
        val proof: ClearedFields.Proof = ClearedFields.NONE
    ) {
        /**
         * Written into a row deleted on this phone, which takes none of its times ([writeFetchedEventRows]): its mapping
         * records them itself then ([buildFetchedMapping]; 2.2.10, review finding R9FIX-REV-1).
         */
        var intoDeletedRow = false
    }

    /**
     * The event's VEVENT, decrypted or rebuilt for an external calendar. Text without a VEVENT throws, as text ical4j cannot
     * read does: the event could not be written, which the run reports since 2.2.10 (B-017, noteEventNotWritten). Until
     * then it was dropped with a log line and counted nowhere.
     */
    private fun decryptAndParseVEvent(
        account: Account,
        event: CalendarEventDetail,
        calKeys: List<CalendarKey>,
        calPassphrases: List<CalendarPassphrase>,
        isExternalCalendar: Boolean,
        calLogName: String
    ): DownloadedEvent {
        // Try to decrypt/extract iCal data
        var iCalString: String
        // The shared parts as Proton holds them, for what an update must carry over (EventCarryOver, B-011, 2.2.10).
        val sharedParts = mutableListOf<Pair<Int, String>>()
        // Every part, whether it gave text and what it names: what this copy proves gone on Proton (ClearedFields, B-036, 2.2.10).
        var readout: ClearedFields.Readout? = ClearedFields.Readout()
        try {
            iCalString = calendarDecryptor.decryptEvent(
                account.name, event, calKeys, calPassphrases, sharedParts, readout
            )
        } catch (e: Exception) {
            // An event whose encrypted parts did not all decrypt is skipped in a subscribed calendar too (2.2.9): its
            // cleartext rebuild would be the same copy without a title, recorded as synced and never downloaded again.
            if (!isExternalCalendar || e is me.proton.sync.crypto.EventDecryptionIncomplete) throw e
            iCalString = buildExternalEventICal(event)
            sharedParts.clear()
            // Rebuilt from its clear parts and the API's times, it proves nothing gone (B-036).
            readout = null
        }

        // Parse iCal — fall back to API metadata for unparseable external events
        val parsed = parseEventICal(event, iCalString, isExternalCalendar)
        val vEvent = parsed.calendar.getComponents<VEvent>("VEVENT").firstOrNull()
        if (vEvent == null) {
            SyncLog.w(TAG, "No VEVENT in parsed iCal - event id=${event.id} uid=${event.uid} in $calLogName; iCal shape: ${iCalShape(iCalString)}")
            throw UnparseableEventException("no VEVENT")
        }

        // The times are read again from the very text ical4j just parsed, never from ical4j's values.
        val raw = RawEventTimes.scan(parsed.text)
        val hasRecurrenceId = vEvent.getProperty<net.fortuna.ical4j.model.property.RecurrenceId>("RECURRENCE-ID") != null
        return DownloadedEvent(
            vEvent = vEvent,
            times = downloadTimesFor(event, raw, vEvent),
            recurrenceIdLine = if (hasRecurrenceId) raw?.recurrenceId?.text else null,
            // Nothing to carry for an event rebuilt from an external calendar's metadata, which is never uploaded to: known
            // since 2.2.10 (CTS-2), so the re-time pass's stale-series heal does not take it for an older version's row.
            carryOver = EventCarryOver.ofDownload(sharedParts, isExternalCalendar),
            // Such a rebuilt copy proves nothing gone, nor do the API's times taking the place of text that did not parse (an
            // external calendar's, parseEventICal). Its made-up title, if it has one, is no title of the event's either
            // (ClearedFields.rebuilt).
            proof = if (parsed.rebuilt || readout == null) ClearedFields.rebuilt(vEvent.summary?.value) else readout.proof()
        )
    }

    /**
     * The event's time columns computed with java.time from the raw text ([DownloadTimes]) and this run's
     * rules ([zoneRules]), or null to keep ical4j's own values for this one event, as before 1.11.5. Logged
     * with the event id and the reason (a property name or a TZID), never with event content.
     */
    private fun downloadTimesFor(event: CalendarEventDetail, raw: RawEventTimes?, vEvent: VEvent): EventTimeColumns? = try {
        if (raw == null) throw DownloadTimes.Unevaluable("no VEVENT in the text")
        if (!DownloadTimes.agreesWithIcal4j(raw, vEvent)) throw DownloadTimes.Unevaluable("the text and ical4j disagree")
        DownloadTimes.compute(
            raw = raw,
            rules = zoneRules,
            deviceZone = java.time.ZoneId.systemDefault()
        )
    } catch (e: Exception) {
        SyncLog.w(TAG, "Event ${event.id}: times kept as ical4j computes them (${e.message})")
        null
    }

    /**
     * Whether an event the server has not changed must be downloaded again anyway: the re-time pass marked
     * it ([EventRetimePlanner.RETIME_TAG]) because its stored times were computed with other rules than this
     * run's. Only while the local row is clean AND still holds the last agreed state: a row with unsent edits
     * waits until its upload has gone, so the collision handling never sees a change Proton did not make, and a
     * row whose shared fields differ from its baseline keeps them. That is the planner's LEAVE_LOCAL_CHANGE rule,
     * checked again here because the tag outlives the upload: the give-up paths clear DIRTY while deliberately
     * keeping the edit on the phone (a refused update, the third strike), and re-applying Proton's version then
     * would destroy it. Nothing is re-applied when the calendar's dirty rows could not be read, and the row is
     * read afresh, so a failed batch read cannot make a dirty row look clean.
     */
    private fun isRetimeDue(existing: CalendarEventSyncEntity, ctx: EventApplyContext, provider: ContentProviderClient): Boolean {
        if (existing.syncTag != EventRetimePlanner.RETIME_TAG) return false
        val localId = existing.androidEventId ?: return false
        if (!ctx.dirtyReadOk || localId in ctx.locallyDirtyIds) return false
        val state = EventRetimePass.readRowState(provider, localId) ?: return false
        if (state.dirty || state.deleted) return false
        val baseline = existing.sharedFingerprint
        if (baseline != null && state.fingerprint != baseline) {
            // Worded as the re-time pass's own line since 2.2.10 (review finding CTS-3): the mark is also set for a stale
            // series (EventRetimePlanner.STALE_SERIES), whose exclusions and rule are in question, not its times.
            SyncLog.d(TAG, "Event ${existing.protonEventId} is not downloaded again: its shared fields differ from the last synced state")
            return false
        }
        SyncLog.d(TAG, "Re-timing event ${existing.protonEventId}")
        return true
    }

    /**
     * An unchanged event still needs its inherited reminders backfilled, its guest baseline recorded, and since 2.2.10 this
     * member's reminders and colour brought down when they changed on Proton (settleUnchangedPersonalPart).
     */
    private fun finishUnchangedEvent(
        existing: CalendarEventSyncEntity,
        event: CalendarEventDetail,
        calendarSettings: CalendarSettingsData?,
        eventIdsWithReminders: Set<Long>?,
        locallyDirtyIds: Set<Long>,
        provider: ContentProviderClient,
        account: Account,
        calInfo: CalendarInfo
    ): Int {
        var backfilledReminders = 0
        // Unchanged, so nothing to rewrite. One exception: an event that inherits the
        // calendar's default reminders has never received them, because this gate has
        // always skipped it. Give it them once, touching only the reminder rows.
        //
        // Never do this to an event with unsent local edits. "No reminder rows" is also
        // exactly what "the user just deleted every reminder" looks like, and this runs in
        // the download phase — before uploadDirtyEvents — so backfilling here would restore
        // the rows the user removed and then upload them straight back, making it
        // impossible to clear an event's reminders. Same hazard as the download-clobbers-
        // dirty collision case, which this branch sits above and therefore misses.
        val localId = existing.androidEventId
        // A row deleted on this phone whose deletion has not gone up yet needs nothing of an unchanged event (2.2.10, round
        // 9): no reminders and no colour, and the guests and the SEQUENCE its cancellation is made of are recorded already.
        // Its deletion goes up next, and one Proton refuses brings the event back anew (restoreRefusedDelete).
        if (localId != null && LocalEdits.deletedOnPhone(locallyDirtyIds, localId)) return backfilledReminders
        // Honour all three Notifications states; only `null` means "inherit".
        //   null  -> inherit the calendar defaults
        //   []    -> explicitly no reminders; back-fill nothing
        //   [...] -> exactly these
        // NOTE (measured 2026-07-26): the events feed reported `Notifications: null` for an event we had
        // sent `[]` for, which reads as "inherit", and the backfill put the defaults back. Since 2.2.10 the
        // mapping keeps a mark of this member's cleared reminders, and a null is "none" while it is set
        // (ClearedReminders, B-035).
        //
        // And never on a run whose read of the Reminders table failed (null): that read says nothing
        // about which events lack reminders, so it must not stand in for "none of them has any".
        val toBackfill = ClearedReminders.effective(
            event.notifications, existing.remindersCleared, defaultNotificationsFor(calendarSettings, event.fullDay == 1)
        )
        // Nor over reminders the phone removed since the last sync, sent or not (PersonalBaseline.allowsBackfill, 2.2.10):
        // a row settled without its personal part keeps them removed, as the user was told.
        var personal = existing.personalBaseline
        if (localId != null && !toBackfill.isNullOrEmpty() &&
            needsReminderBackfill(localId, eventIdsWithReminders, locallyDirtyIds) && PersonalBaseline.allowsBackfill(personal) &&
            backfillMissingReminders(provider, account, localId, toBackfill)
        ) {
            backfilledReminders++
            personal = personal?.let {
                PersonalBaseline.afterBackfill(it, toBackfill, PersonalBaseline.inheritsAfterDownload(event.notifications, existing.remindersCleared))
            }
        }
        // Never for a row with unsent edits: its guest list may be the user's, not Proton's.
        if (localId != null && localId !in locallyDirtyIds) {
            recordGuestBaseline(provider, account, calInfo, event, localId, onlyIfAbsent = true)
        }
        settleUnchangedMapping(provider, account, calInfo, existing, event, locallyDirtyIds)
        settleUnchangedPersonalPart(provider, account, calInfo, existing, event, toBackfill, personal, locallyDirtyIds, calendarSettings)
        // The ModifyTime this event has now, so the windowed listing does not fetch it again for a change the gate
        // keeps out (a guest's answer, a member's own reminders: listingSaysChanged).
        if (event.modifyTime > 0 && existing.cachedModifyTime != event.modifyTime) {
            try {
                runBlocking { calendarEventSyncDao.setModifyTime(account.name, existing.protonEventId, event.modifyTime) }
            } catch (e: Exception) {
                SyncLog.w(TAG, "Could not record the ModifyTime of event ${event.id}: ${e.message}")
            }
        }
        return backfilledReminders
    }

    /**
     * What an unchanged event's mapping learns from Proton's copy without a write of the row (2.2.10). The mark of reminders
     * this member cleared goes once Proton reports a list of its own for the event (ClearedReminders, B-035): such a change
     * moves only its ModifyTime, so the event is never applied for it. And a clean row of an event this account organises
     * that has no guest baseline yet (synced before 2.2.10) gets one now (GuestBaseline): its attendee rows are what the
     * last download wrote, Proton's guests, so a guest edit on the phone is told apart before Proton next changes the event.
     * A row with unsent edits gets none: its guests may be the user's. Non-suspend; one write each, never again once done.
     */
    private fun settleUnchangedMapping(
        provider: ContentProviderClient,
        account: Account,
        calInfo: CalendarInfo,
        existing: CalendarEventSyncEntity,
        event: CalendarEventDetail,
        locallyDirtyIds: Set<Long>
    ) {
        val localId = existing.androidEventId
        try {
            if (existing.remindersCleared && !ClearedReminders.keptAfterDownload(true, event.notifications)) {
                runBlocking { calendarEventSyncDao.setRemindersCleared(account.name, existing.protonEventId, false) }
                SyncLog.i(TAG, "Event ${event.id}: Proton reports a reminder list of its own for it, so the mark of reminders cleared on this phone goes")
            }
            if (localId != null && localId !in locallyDirtyIds && existing.guestFingerprint == null &&
                GuestBaseline.recorded(event.isOrganizer != 0, calInfo.type)
            ) {
                // Not one an app changed since the calendar's rows were read (2.2.10, round 11).
                guestBaselineOf(provider, account.name, localId)?.takeUnless { editedByAnApp(provider, localId) }?.let {
                    runBlocking { calendarEventSyncDao.setGuestFingerprint(account.name, existing.protonEventId, it) }
                }
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not update the mapping of unchanged event ${event.id}: ${e.message}")
        }
    }

    /**
     * This member's part of an event the download did not write (PersonalBaseline, 2.2.10): [baseline] is the mapping's record
     * as finishUnchangedEvent leaves it (after a backfill), [protonReminders] what Proton's reminders amount to for the phone
     * (ClearedReminders.effective; null when not known or there are none).
     *  - A clean row in a calendar the app uploads to that has no record yet (synced before 2.2.10) gets one, read from the
     *    row (PersonalBaseline.firstRecord), which says where an invitation's reminders are others than Proton's (K1-1); a list
     *    set in Proton web for one that only has the calendar's defaults on the phone comes down with it (firstLook).
     *  - With one, a change Proton made to this member's reminders or colour comes down when Proton's ModifyTime moved since
     *    the mapping last saw it (such a change moves only that, never the LastEditTime the gate compares, so the phone kept
     *    its old copy and an upload sent it back over Proton's), and the calendar's new defaults when the event inherits them
     *    (PersonalBaseline.defaultsMoved): each of the two parts only while the phone's is still the recorded one, as a
     *    change made on the phone is the user's, sent or not (PersonalBaseline.refresh). As a sync adapter writes, so a
     *    pending edit of the row keeps its dirty flag, and its upload then sends Proton's part back with it.
     * Non-suspend; one or two reads only for such a row, the write only when something differs.
     */
    private fun settleUnchangedPersonalPart(
        provider: ContentProviderClient,
        account: Account,
        calInfo: CalendarInfo,
        existing: CalendarEventSyncEntity,
        event: CalendarEventDetail,
        protonReminders: List<EventNotification>?,
        baseline: String?,
        locallyDirtyIds: Set<Long>,
        calendarSettings: CalendarSettingsData?
    ) {
        val localId = existing.androidEventId ?: return
        if (!PersonalBaseline.recorded(calInfo.type)) return
        try {
            val inherits = PersonalBaseline.inheritsAfterDownload(event.notifications, existing.remindersCleared)
            var record = baseline
            if (baseline == null) {
                val read = if (localId in locallyDirtyIds) null else readPersonalState(provider, localId)
                if (read != null && !read.dirty) {
                    val look = PersonalBaseline.firstLook(
                        read.state, protonReminders, inherits, invitation = event.isOrganizer == 0,
                        defaults = defaultNotificationsFor(calendarSettings, event.fullDay == 1), defaultsKnown = calendarSettings != null
                    )
                    look.refresh?.let { writePersonalRefresh(provider, account, localId, event.id, it) }
                    record = look.record
                }
            } else if ((existing.cachedModifyTime != null && event.modifyTime > 0 && event.modifyTime != existing.cachedModifyTime) ||
                PersonalBaseline.defaultsMoved(baseline, protonReminders, inherits)
            ) {
                val refresh = PersonalBaseline.refresh(baseline, readPersonalState(provider, localId)?.state, protonReminders, event.color, inherits)
                if (refresh != null) {
                    writePersonalRefresh(provider, account, localId, event.id, refresh)
                    record = refresh.baseline
                }
            }
            if (record != existing.personalBaseline) {
                runBlocking { calendarEventSyncDao.setPersonalBaseline(account.name, existing.protonEventId, record) }
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not settle this member's reminders and colour of unchanged event ${event.id}: ${e.message}")
        }
    }

    /**
     * A row whose pending personal edit the download kept (PendingPersonalPart, B-113) takes Proton's reminders or colour,
     * whichever of the two the phone did not change since the last sync (PersonalBaseline.refresh, 2.2.10), so the upload
     * after it does not send the phone's old copy of it back over Proton's. Its record stays as it was until that upload.
     * Non-suspend, never throws.
     */
    private fun refreshPendingPersonalPart(
        provider: ContentProviderClient,
        account: Account,
        calInfo: CalendarInfo,
        androidEventId: Long,
        existing: CalendarEventSyncEntity,
        event: CalendarEventDetail,
        protonReminders: List<EventNotification>?
    ) {
        if (!PersonalBaseline.recorded(calInfo.type)) return
        try {
            val inherits = PersonalBaseline.inheritsAfterDownload(event.notifications, existing.remindersCleared)
            PersonalBaseline.refresh(existing.personalBaseline, readPersonalState(provider, androidEventId)?.state, protonReminders, event.color, inherits)
                ?.let { writePersonalRefresh(provider, account, androidEventId, event.id, it) }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not bring this member's reminders and colour of event ${event.id} down: ${e.message}")
        }
    }

    /** Writes a [refresh] of this member's part into one row as a sync adapter (PersonalBaseline.Refresh): ids only in the log. */
    private fun writePersonalRefresh(provider: ContentProviderClient, account: Account, androidEventId: Long, eventId: String, refresh: PersonalBaseline.Refresh) {
        refresh.reminders?.let { reminders ->
            val ops = ArrayList<ContentProviderOperation>()
            ops.add(
                ContentProviderOperation
                    .newDelete(SyncUtils.asCallerSyncAdapter(CalendarContract.Reminders.CONTENT_URI, account))
                    .withSelection("${CalendarContract.Reminders.EVENT_ID} = ?", arrayOf(androidEventId.toString()))
                    .build()
            )
            if (reminders.isNotEmpty()) CalendarMapper.addReminderOpsForBackfill(ops, account, androidEventId, reminders)
            provider.applyBatch(ops)
        }
        refresh.color?.let { hex ->
            provider.update(
                ContentUris.withAppendedId(SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account), androidEventId),
                ContentValues().apply { put(CalendarContract.Events.EVENT_COLOR, Color.parseColor("#" + hex.trim().removePrefix("#"))) },
                null, null
            )
        }
        if (refresh.reminders != null || refresh.color != null) {
            SyncLog.i(TAG, "Event $eventId: this member's " + listOfNotNull(
                "reminders".takeIf { refresh.reminders != null }, "colour".takeIf { refresh.color != null }
            ).joinToString(" and ") + " changed on Proton since the last sync; the phone has them now")
        }
    }

    /**
     * The mapping row a fetched event leaves behind, cache fields and all. [existing] is the mapping before, null for an
     * event new to it: the mark of reminders this member cleared outlives the write while Proton reports no list of its own
     * (ClearedReminders, B-035).
     */
    private fun buildFetchedMapping(
        account: Account,
        calInfo: CalendarInfo,
        event: CalendarEventDetail,
        downloaded: DownloadedEvent,
        eventUid: String,
        recurrenceId: net.fortuna.ical4j.model.property.RecurrenceId?,
        provider: ContentProviderClient,
        androidEventId: Long,
        existing: CalendarEventSyncEntity? = null
    ): CalendarEventSyncEntity {
        val vEvent = downloaded.vEvent
        // Extract SEQUENCE from iCal for smart increment on future uploads
        val serverSequence = vEvent.getProperty<net.fortuna.ical4j.model.property.Sequence>("SEQUENCE")
            ?.sequenceNo ?: 0

        // Cache the server fields uploadModifiedEvent normally re-fetches via
        // GET /calendar/events/{id}. With these populated we can skip that GET
        // for organizer-owned events on the next upload.
        val cache = extractEventCacheFields(event)
        // The row and the guests as they stand, unless an app changed the event since the download wrote it: recorded as
        // what both sides have, that edit would have passed for no edit at all (2.2.10, round 11). Not known then, which
        // every reader takes as such: the collision check asks, and the next upload records what it sends. The guests before
        // the row and who wrote it last, so that an edit saved between these reads shows in the last of them.
        val guests = if (GuestBaseline.recorded(event.isOrganizer != 0, calInfo.type)) {
            guestBaselineOf(provider, account.name, androidEventId)
        } else null
        val written = rowBaseline(provider, androidEventId)
        val editedSince = runNotes?.takeWritten(androidEventId) == true && editedByAnApp(provider, androidEventId)
        val baseline = if (editedSince) null to null else written

        return CalendarEventSyncEntity(
            accountName = account.name,
            protonCalendarId = calInfo.id,
            protonEventId = event.id,
            androidEventId = androidEventId,
            // Never the repair's mark (RepairHold.RESET_STAMP, B-113): an event that came without either time is changed
            // for every reader at 1 as it was at 0, and its edits must not wait for a download that has just run.
            lastModified = event.changeTime.takeIf { it > RepairHold.RESET_STAMP } ?: (RepairHold.RESET_STAMP + 1),
            sequence = serverSequence,
            cachedSharedKeyPacket = cache.sharedKeyPacket,
            cachedDtStartLine = cache.dtStartLine,
            cachedDtEndLine = cache.dtEndLine,
            // Recurrence-resolution fields come from the fully-decrypted vEvent so
            // subscribed/external masters (whose RRULE is NOT in cleartext type-2) are
            // cached correctly and resolve via the DB fallback on later syncs. cache.*
            // still feeds SEQUENCE / upload diffing for organizer-owned personal events.
            cachedRrule = vEvent.getProperty<net.fortuna.ical4j.model.property.RRule>("RRULE")
                ?.value?.replace("\r", "")?.trim() ?: cache.rrule,
            cachedUid = eventUid.takeIf { it.isNotBlank() } ?: cache.uid,
            cachedIsOrganizer = cache.isOrganizer,
            // The whole line as Proton sent it (the shape the upload stores too), never ical4j's re-formatted
            // value, which drops the TZID and is wrong wherever ical4j misreads the zone. Only null-checked so
            // far; the re-time pass reads it. Null exactly when ical4j saw no RECURRENCE-ID, as before.
            cachedRecurrenceId = recurrenceId?.let { downloaded.recurrenceIdLine ?: it.value } ?: cache.recurrenceId,
            // Baseline for collision detection: the shared fields as they stand now,
            // which is the moment both sides agree. A later local edit that leaves this
            // unchanged was a personal-part change (reminder or colour) and is NOT a
            // collision. Costs one query per event we actually wrote, not per event
            // fetched, since unchanged events never reach here.
            sharedFingerprint = baseline.first,
            // And the time columns just written, which cached_dtstart_line/cached_dtend_line are Proton's text
            // for: while they stay so, the upload sends that text back (UploadTimes). A deleted row took none, so the ones
            // it would have taken: its deletion's cancellation reads the event's length from them (DeletedEventTimes).
            cachedTimes = if (downloaded.intoDeletedRow) CalendarMapper.timesAsWritten(vEvent, downloaded.times) else baseline.second,
            // Proton's ORGANIZER line, which the next upload keeps (resolveOrganizer), and the shared event id
            // a deletion's cancellation names.
            cachedOrganizerLine = cache.organizerLine,
            cachedSharedEventId = event.sharedEventId,
            // For the windowed fetch's listing, which has ModifyTime alone (listingSaysChanged).
            cachedModifyTime = event.modifyTime.takeIf { it > 0 },
            // What Proton's parts hold that the next update carries over (EventCarryOver, B-011); null when not known.
            cachedSignedExtras = downloaded.carryOver?.signed,
            cachedEncryptedExtras = downloaded.carryOver?.encrypted,
            // The guests just written, the baseline of a guest edit on the phone (GuestBaseline, 2.2.10): only for an event
            // this account organises in a calendar it can write, whose guest list its upload sends. One more read per event
            // written, as above.
            guestFingerprint = guests.takeUnless { editedSince },
            // Reminders this member cleared stay cleared while Proton reports no list of its own (B-035).
            remindersCleared = ClearedReminders.keptAfterDownload(existing?.remindersCleared == true, event.notifications),
            // This member's reminders and colour just written, the record of a change of them on either side (PersonalBaseline,
            // 2.2.10). Two more reads per event written, in the calendars the app uploads to.
            personalBaseline = personalBaselineAfterWrite(provider, calInfo, event, androidEventId, existing)
        )
    }

    /**
     * This member's part of an event as a download just left its row (PersonalBaseline, 2.2.10): its reminder rows and
     * colour, and whether Proton's reminders are the calendar's defaults. A row the download left dirty kept the phone's own
     * pending part (PendingPersonalPart), so its record stays the one before ([existing]) until its upload. Null outside
     * Proton's Type 0 calendars and when the row cannot be read ("not known"). Non-suspend.
     */
    private fun personalBaselineAfterWrite(
        provider: ContentProviderClient,
        calInfo: CalendarInfo,
        event: CalendarEventDetail,
        androidEventId: Long,
        existing: CalendarEventSyncEntity?
    ): String? {
        if (!PersonalBaseline.recorded(calInfo.type)) return null
        val read = readPersonalState(provider, androidEventId) ?: return null
        if (read.dirty) return existing?.personalBaseline
        return PersonalBaseline.encode(
            read.state, PersonalBaseline.inheritsAfterDownload(event.notifications, existing?.remindersCleared == true)
        )
    }

    /** An event row's own part as the provider holds it now ([PersonalBaseline.State]), and whether the row is dirty. */
    private class PersonalRead(val state: PersonalBaseline.State, val dirty: Boolean)

    /**
     * One row's reminder rows and EVENT_COLOR ([PersonalRead]), or null when they cannot be read. Two queries, the event's
     * last: a reminder changed between them shows as DIRTY then, so it is never recorded as what Proton has (2.2.10, round
     * 11; the other way round it was). Non-suspend.
     */
    private fun readPersonalState(provider: ContentProviderClient, androidEventId: Long): PersonalRead? = try {
        val rows = provider.query(
            CalendarContract.Reminders.CONTENT_URI,
            arrayOf(CalendarContract.Reminders.MINUTES, CalendarContract.Reminders.METHOD),
            "${CalendarContract.Reminders.EVENT_ID} = ?",
            arrayOf(androidEventId.toString()),
            null
        )?.use { r -> buildList<Pair<Int, Int>> { while (r.moveToNext()) add(r.getInt(0) to r.getInt(1)) } }
        if (rows == null) null else provider.query(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, androidEventId),
            arrayOf(CalendarContract.Events.EVENT_COLOR, CalendarContract.Events.DIRTY), null, null, null
        )?.use { c ->
            if (!c.moveToFirst()) return@use null
            val color = if (c.isNull(0)) null else c.getInt(0)
            val dirty = !c.isNull(1) && c.getInt(1) != 0
            PersonalRead(PersonalBaseline.state(rows, color), dirty)
        }
    } catch (e: Exception) {
        SyncLog.w(TAG, "Could not read this member's reminders and colour of event $androidEventId: ${e.message}")
        null
    }

    /**
     * An event row's guest baseline as it stands now (GuestBaseline, 2.2.10): the addresses of its attendee rows other than
     * this account's own ([guestOwnAddresses]), fingerprinted; null when the rows cannot be read. Non-suspend.
     */
    private fun guestBaselineOf(provider: ContentProviderClient, accountName: String, androidEventId: Long): String? =
        readAttendeeEmailsOrNull(provider, androidEventId)?.let { GuestBaseline.of(it, guestOwnAddresses(accountName)) }

    /**
     * The addresses the guest baseline leaves out as this account's own: its Proton addresses and the account's name, the
     * same set wherever the baseline is taken or compared, so a stored one never differs for the set alone.
     */
    private fun guestOwnAddresses(accountName: String): Set<String> =
        ownAddresses(keyManager.getAddressEmails(accountName), accountName)

    /** The addresses of an event row's attendee rows, as written, or null when they cannot be read. One query, no log per row. */
    private fun readAttendeeEmailsOrNull(provider: ContentProviderClient, androidEventId: Long): List<String?>? = try {
        provider.query(
            CalendarContract.Attendees.CONTENT_URI,
            arrayOf(CalendarContract.Attendees.ATTENDEE_EMAIL),
            "${CalendarContract.Attendees.EVENT_ID} = ?",
            arrayOf(androidEventId.toString()),
            null
        )?.use { c -> buildList<String?> { while (c.moveToNext()) add(if (c.isNull(0)) null else c.getString(0)) } }
    } catch (e: Exception) {
        SyncLog.w(TAG, "Could not read the guests of event $androidEventId: ${e.message}")
        null
    }

    /**
     * A row's baseline in one read: its shared fingerprint (EventConflictGuard) and the record of its time
     * columns (SyncedTimes); nulls when the row cannot be read, which every reader treats as "not known".
     */
    private fun rowBaseline(provider: ContentProviderClient, androidEventId: Long): Pair<String?, String?> {
        val values = EventConflictGuard.readSharedValues(provider, androidEventId) ?: return null to null
        return EventConflictGuard.fingerprintOf(values) to SyncedTimes.encode(values)
    }

    /**
     * Whether an app other than this one changed event row [rowId] since it was last marked clean (DIRTY, and MUTATORS names
     * one: the provider empties that column when a sync adapter marks the row clean, and names there every app that changes
     * the event, its reminders or its guests; LocalEventOrigin): what the sync records of a row it takes for clean is then
     * not Proton's (2.2.10, round 11). Not a row the provider itself marked, which names no app. False when it cannot be
     * read, as before. Non-suspend.
     */
    private fun editedByAnApp(provider: ContentProviderClient, rowId: Long): Boolean = try {
        provider.query(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, rowId),
            arrayOf(CalendarContract.Events.DIRTY, CalendarContract.Events.MUTATORS), null, null, null
        )?.use { c ->
            c.moveToFirst() && !c.isNull(0) && c.getInt(0) != 0 &&
                LocalEventOrigin.entries(LocalEventOrigin.mutatorsText(c.getType(1)) { c.getString(1) }).any { it != context.packageName }
        } == true
    } catch (e: Exception) {
        false
    }

    /**
     * What [event], as just read, changed of the copy [existing] records that its guests have to answer again for
     * (PendingPersonalPart.changeOf). Nothing where one of the two is not known: then nothing is taken for moved.
     */
    private fun changeSince(existing: CalendarEventSyncEntity, event: CalendarEventDetail): PendingPersonalPart.Change {
        val now = extractEventCacheFields(event)
        return PendingPersonalPart.changeOf(
            existing.cachedDtStartLine, existing.cachedDtEndLine, existing.cachedRrule, now.dtStartLine, now.dtEndLine, now.rrule
        )
    }

    /**
     * Whether row [rowId]'s own answer stays over [event], given Proton's (PendingPersonalPart.keepsAnswer): whether the pending
     * edit is that answer alone, by the record of this member's reminders and colour ([existing], PersonalBaseline); without a
     * record nothing says so. Non-suspend; reads the row only for an event whose times or rule changed.
     */
    private fun answerKept(provider: ContentProviderClient, rowId: Long, existing: CalendarEventSyncEntity, event: CalendarEventDetail): (Int?) -> Boolean {
        val change = changeSince(existing, event)
        val state = if (change == PendingPersonalPart.Change.NONE) null else readPersonalState(provider, rowId)?.state
        val alone = state != null && existing.personalBaseline != null &&
            !PersonalBaseline.remindersEdited(existing.personalBaseline, state) && !PersonalBaseline.colorEdited(existing.personalBaseline, state)
        return { protonsAnswer -> PendingPersonalPart.keepsAnswer(protonsAnswer, change, alone) }
    }

    /** Writes one fetched event to the provider: its row, reminders, attendees, overrides and guest baseline. */
    private fun writeFetchedEventRows(
        provider: ContentProviderClient,
        account: Account,
        calInfo: CalendarInfo,
        androidCalId: Long,
        calLogName: String,
        event: CalendarEventDetail,
        downloaded: DownloadedEvent,
        effectiveExistingId: Long?,
        parentSyncId: String?,
        userAddressEmails: Set<String>,
        calendarMemberEmail: String?,
        calendarSettings: CalendarSettingsData?,
        locallyDirtyIds: Set<Long>,
        preserveLocalDirty: Boolean,
        processedCount: Int,
        /**
         * The event's mapping before this write, null for a new or reclaimed row: whether the one-time repair reset it (a
         * series' new occurrences may then take its restored fields, B-113), whether this member cleared its reminders
         * (ClearedReminders, B-035), and Proton's last copy as far as known (what the write may empty, ClearedFields.forRow).
         */
        existing: CalendarEventSyncEntity? = null
    ): Long {
        // The debug build's download-fault fixture (B-017), never set otherwise.
        EventDownloadFailures.throwIfDebugFault(event.id)
        val vEvent = downloaded.vEvent
        // A series the repair reset: its new occurrences on the phone may hold its old row's fields (B-113).
        val refillsOccurrences = existing?.lastModified == RepairHold.RESET_STAMP
        // What this write may empty on the row (B-036), less what the phone may hold alone (2.2.10, review finding CTS-1):
        // an RDATE or EXRULE no upload ever sent stays where Proton's copy is not its source (ClearedFields.forRow), and
        // whether the row has an RDATE is read only when that decides the write, for a series the phone made of them.
        val proof = ClearedFields.forRow(downloaded.proof, readOnlyFeed = calInfo.type != 0, lastCopy = existing?.let { EventCarryOver.of(it) }) {
            effectiveExistingId?.let { hasRdate(provider, it) }
        }
        // Proton keeps each attendee's RSVP in the cleartext Attendees[] array,
        // keyed by x-pm-token — the encrypted iCal PARTSTAT is frozen at creation
        // time and never reflects responses. Hand the real statuses to the mapper so a
        // received-and-accepted invite shows correctly (incl. SELF_ATTENDEE_STATUS).
        // Every page of it since 2.2.10 (B-015, downloadStatusesOf).
        val attendeeStatusByToken = downloadStatusesOf(provider, account, calInfo, event, vEvent, effectiveExistingId)
        // This member's reminders as the phone gets them, explained where the mapper takes them below; since 2.2.10 a pending
        // personal edit's refresh takes them too (refreshPendingPersonalPart).
        val protonReminders = ClearedReminders.effective(
            event.notifications, existing?.remindersCleared == true, defaultNotificationsFor(calendarSettings, event.fullDay == 1)
        )
        // Those a version before 2.2.10 left unmarked count among them from here on (review finding R13-UPG-1).
        markOlderGuestExclusions(provider, account, androidCalId, effectiveExistingId, event, vEvent)
        // The exclusions this account keeps on the phone for a series it was invited to (GuestExclusions, 2.2.10): its EXDATE
        // column keeps them with Proton's, no placeholder doubles them, and the purge below leaves their rows.
        val kept = keptGuestExclusions(provider, androidCalId, effectiveExistingId, event, vEvent, downloaded.times)
        // The row's expansion set as it holds it, which an update carries where Proton's copy leaves a column out (EventExpansion,
        // 2.2.10), less the dates of the guest's own exclusions that name no occurrence any more (review finding CAL-DL-3).
        val rowExpansion = effectiveExistingId?.let { expansionToCarry(provider, it, event.id, kept) }
        // A row deleted on this phone, its deletion not sent yet (2.2.10, round 9; review findings R9CAL-REV-1 and REV-4): as
        // the read right before this write gives it, so also one deleted since the calendar's read of its rows and one
        // without a mapping that carries Proton's id (the reclaim), or as that earlier read gave it when this one failed. It
        // takes Proton's title, place, guests and the rest its deletion's cancellation is mailed from, and its mapping
        // follows, but nothing the provider would show it by again (CalendarMapper.withoutExpansion): no times, no rule, no
        // link, no reminders and no cancelled dates.
        val deletedRow = effectiveExistingId != null && (rowExpansion?.let { EventExpansion.isDeleted(it) } == true ||
            LocalEdits.deletedOnPhone(locallyDirtyIds, effectiveExistingId))
        if (deletedRow) SyncLog.d(TAG, "Event ${event.id}: row $effectiveExistingId is deleted on this phone, its deletion not sent yet; it takes Proton's version without its times")

        // Map to Android calendar event
        val ops = CalendarMapper.mapToAndroidOps(
            vEvent = vEvent,
            account = account,
            androidCalendarId = androidCalId,
            existingEventId = effectiveExistingId,
            protonEventId = event.id,
            parentSyncId = parentSyncId,
            userAddressEmails = userAddressEmails,
            calendarMemberEmail = calendarMemberEmail,
            protonAttendeeStatusByToken = attendeeStatusByToken,
            // Per-event colour lives only in this API field, never in the iCal.
            protonEventColor = event.color,
            // Cleartext, so it survives a failed decrypt of the AttendeesEvents part and
            // can be used to tell "genuinely no guests" from "we failed to read them".
            protonHasAttendees = !event.effectiveAttendees.isNullOrEmpty(),
            // Reminders live ONLY in this API field. Proton does not emit VALARMs, so
            // without this the phone never sees a reminder set in Proton. Only `null` means
            // "inherit the calendar's defaults" — an empty list is Proton storing
            // "explicitly no reminders", and substituting the defaults for it put the
            // reminders straight back on the next sync after the user cleared them. Since 2.2.10
            // a null is "none" too while this member's mark says it cleared them (B-035).
            protonNotifications = protonReminders,
            // Personal-part-only local change: leave DIRTY alone so the pending reminder or
            // colour edit still uploads after we apply the server's shared fields. Since 2.2.10
            // the edit itself too: its reminder rows, colour and own answer (PendingPersonalPart).
            preserveDirty = preserveLocalDirty,
            keepsAnswer = if (preserveLocalDirty && existing != null && effectiveExistingId != null) {
                answerKept(provider, effectiveExistingId, existing, event)
            } else { _ -> true },
            rowDeleted = deletedRow,
            // Every time column from the raw text with java.time (null: ical4j's, as before 1.11.5).
            times = downloaded.times,
            // The title, description, location and series columns Proton's copy proves gone are emptied (B-036, 2.2.10).
            goneOnProton = proof,
            keptExdates = kept.values,
            rowExpansion = rowExpansion
        )

        // A series the repair reset: its row's fields before this write, which a new occurrence made from it copied (B-113).
        val seriesBefore = if (refillsOccurrences && effectiveExistingId != null &&
            vEvent.getProperty<net.fortuna.ical4j.model.property.RRule>("RRULE") != null
        ) readTextFields(provider, effectiveExistingId) else null

        // A dirty row still as a Local to Remote full re-sync stamped it, into which the collision check lets Proton's newer
        // version (only personal changes on the phone): stamped again below for what is written, so the push-back of
        // Proton's version still goes up as the re-sync's and mails nobody (B-092, 2.2.10). So is a deleted row's, whose
        // deletion is the re-sync's too (round 9).
        val resyncRestamp = if ((preserveLocalDirty || deletedRow) && effectiveExistingId != null) {
            resyncRecordToRestamp(provider, account, effectiveExistingId)
        } else null

        // Not over an edit the user made since the collision check (2.2.10, round 11): a row without unsent changes then must
        // hold none now, as the batch itself looks first ([CalendarRunNotes.noEditOf]), and one with a personal change alone
        // must still be that. A row the calendar's read found edited or deleted was judged with that, a new one has no edit.
        if (effectiveExistingId != null && !deletedRow) {
            if (preserveLocalDirty && existing != null && !changedPersonallyOnly(provider, account, event, existing, effectiveExistingId)) {
                throw RowEditedMeanwhile(effectiveExistingId)
            }
            if (effectiveExistingId !in locallyDirtyIds) ops.add(0, CalendarRunNotes.noEditOf(account, effectiveExistingId))
        }
        val results = applyToRow(provider, ops, effectiveExistingId)
        // A guest's own exclusions that name no occurrence of the series as now written go after it (2.2.10), once their dates
        // have left its EXDATE column: a new row's never held them, an update carried the column without them (rowExpansion,
        // CAL-DL-3). A row that could not be read keeps them for the next download, and so does a deleted one, whose column
        // this write leaves.
        if (kept.stale.isNotEmpty() && !deletedRow && (effectiveExistingId == null || rowExpansion != null)) {
            dropStaleGuestExclusions(provider, account, event.id, kept.stale.map { it.id })
        }
        if (seriesBefore != null && effectiveExistingId != null) {
            refillCopiedOccurrences(provider, account, effectiveExistingId, seriesBefore)
        }
        // A pending personal edit kept the phone's reminders and colour; the one of the two it did not change takes Proton's
        // (PersonalBaseline, 2.2.10), so the upload after this does not send the phone's old copy back over Proton's.
        if (preserveLocalDirty && effectiveExistingId != null && existing != null) {
            refreshPendingPersonalPart(provider, account, calInfo, effectiveExistingId, existing, event, protonReminders)
        }

        // effectiveExistingId is non-null for both a mapped event and a reclaimed
        // orphan (both are UPDATEs); only a genuine new event parses the insert URI.
        val androidEventId = effectiveExistingId ?: ContentUris.parseId(results[0].uri!!)
        if (!preserveLocalDirty && !deletedRow) runNotes?.written(androidEventId)
        downloaded.intoDeletedRow = deletedRow
        forgetOwedOfOtherVersion(event, existing)
        if (resyncRestamp != null) restampAfterDownload(provider, account, androidEventId, resyncRestamp, event.id)

        // A fresh INSERT that carried SELF_ATTENDEE_STATUS leaves the event with TWO rows
        // for the user's own address: the one we just inserted from Proton's attendee list,
        // and the one AOSP's CalendarProvider2 fabricates for OWNER_ACCOUNT. Collapse them.
        if (effectiveExistingId == null) {
            dedupeAttendeeRows(provider, account, androidEventId)
        }

        if (processedCount == 1) {
            dumpEditabilityDiagnostic(provider, account, androidCalId, calInfo, calLogName, "post-write")
        }

        // Samsung's CalendarProvider ignores the EXDATE column — create cancelled
        // exception events for each EXDATE so all calendar apps hide excluded occurrences.
        // For a series of RDATEs alone too since 2.2.10 (B-016), whose excluded dates showed on Samsung phones.
        // And since 2.2.10 a master written over its row loses its earlier placeholders even when it has no EXDATE any
        // more, or no longer repeats (CalendarMapper.placeholderWork): they hid the occurrences Proton restored. Only when
        // Proton's copy proves that (ClearedFields): a copy missing a part, or rebuilt, keeps them, as it keeps the columns,
        // and so does a row that goes on repeating by extra dates only the phone holds (CTS-1). A series deleted on the phone
        // gets none (round 9): it shows no occurrence, and they would stay behind once its row goes.
        val placeholders = CalendarMapper.placeholderWork(
            isSeries = CalendarMapper.isSeries(vEvent),
            hasExdates = vEvent.getProperties<net.fortuna.ical4j.model.property.ExDate>("EXDATE")?.isNotEmpty() == true,
            rowExisted = effectiveExistingId != null,
            isOverride = vEvent.getProperty<net.fortuna.ical4j.model.property.RecurrenceId>("RECURRENCE-ID") != null,
            rowDeleted = deletedRow,
            exclusionsGone = ClearedFields.exclusionsGone(proof)
        )
        if (placeholders != CalendarMapper.PlaceholderWork.NONE) {
            try {
                // Clear any prior cancelled EXDATE exception rows for this master first.
                // These rows never get a Room mapping, so on every re-fetch of a changed
                // master they would otherwise STACK (invisible STATUS_CANCELED rows that
                // inflate the local-vs-mapping count). Delete-then-reinsert keeps exactly
                // one set; harmless on a fresh insert (nothing matches).
                //
                // ONLY the rows this app wrote, which are the ones with DIRTY = 0. A cancelled
                // occurrence the USER deleted is the same shape of row and is the only record of that
                // deletion until it is uploaded; this is a hard delete through the sync-adapter uri, so
                // purging it destroyed the deletion outright and the occurrence came back on the phone.
                //
                // And only rows WITHOUT a _SYNC_ID: the placeholders never carry one, but a Proton single
                // edit with STATUS:CANCELLED is written in exactly this shape (CalendarMapper: STATUS_CANCELED,
                // ORIGINAL_SYNC_ID = the series, DIRTY = 0) and does, with a mapping of its own. Purging it
                // left a mapping without a row, which reconcileDeletedEvents then sent to Proton as a deletion:
                // the cancelled occurrence came back everywhere. The re-time pass re-applies series Proton did
                // not change, so this could fire with nobody having touched anything.
                // A guest's own exclusions stay while the event repeats (GuestExclusions): they are the phone's alone.
                val purged = purgeExdatePlaceholders(provider, account, androidCalId, event.id, keepOwn = CalendarMapper.isSeries(vEvent))
                if (placeholders == CalendarMapper.PlaceholderWork.PURGE) {
                    if (purged > 0) SyncLog.i(TAG, "Cleared $purged EXDATE exception row(s) of event ${event.id}, whose version from Proton excludes no occurrence any more")
                } else {
                    if (purged > 0) SyncLog.d(TAG, "Cleared $purged stale EXDATE exception row(s) for master ${event.id} before re-inserting")
                    val exOps = CalendarMapper.buildExdateExceptionOps(
                        vEvent, account, androidCalId, androidEventId, event.id, downloaded.times, skip = kept.instants
                    )
                    if (exOps.isNotEmpty()) {
                        val inserted = provider.applyBatch(exOps)
                        // Proton's cancelled dates of a series still as a Local to Remote full re-sync prepared it: stamped
                        // for that re-sync too, so the series still goes up as its own (B-092 review F2, 2.2.10).
                        if (resyncRestamp != null) stampResyncPlaceholders(provider, account, inserted, resyncRestamp, event.id)
                    }
                }
            } catch (e: Exception) {
                SyncLog.w(TAG, "Failed to create EXDATE exceptions for event ${event.id}: ${e.message}")
            }
        }

        // Not for a row with unsent guest edits: its rows may be the user's, not Proton's (the mapper
        // leaves them alone when Proton's cleartext list cannot be trusted).
        if (androidEventId !in locallyDirtyIds) {
            recordGuestBaseline(provider, account, calInfo, event, androidEventId, onlyIfAbsent = false)
        }

        return androidEventId
    }

    /**
     * [ops], the download's batch for one event, applied; [rowId]: the row it writes over, null for a new one. A batch
     * refused because that row holds an edit by now (CalendarRunNotes.noEditOf) wrote nothing and throws
     * [RowEditedMeanwhile]; any other refusal is the event's failure, as before. Non-suspend.
     */
    private fun applyToRow(provider: ContentProviderClient, ops: ArrayList<ContentProviderOperation>, rowId: Long?): Array<ContentProviderResult> = try {
        provider.applyBatch(ops)
    } catch (e: OperationApplicationException) {
        throw if (rowId != null && CalendarRunNotes.holdsEdit(provider, rowId) == true) RowEditedMeanwhile(rowId) else e
    }

    /**
     * Whether the unsent change of row [rowId] is still this member's own alone, as the collision check found it
     * ([classifyLocalCollision], PRESERVE_LOCAL_DIRTY), looked at again right before Proton's version is written into the
     * row (2.2.10, round 11): an event's title edited since, its reminder being changed already, was written over as well,
     * and the upload sent Proton's title back. Non-suspend.
     */
    private fun changedPersonallyOnly(
        provider: ContentProviderClient,
        account: Account,
        event: CalendarEventDetail,
        existing: CalendarEventSyncEntity,
        rowId: Long
    ): Boolean {
        val shared = EventConflictGuard.classify(existing.sharedFingerprint, EventConflictGuard.fingerprintLocalRow(provider, rowId))
        return withGuestEdits(shared, account, provider, event, existing, rowId) == EventConflictGuard.Resolution.PERSONAL_ONLY
    }

    /**
     * The open Local to Remote full re-sync's id when row [rowId], which this app is about to write into, is still as that
     * re-sync stamped it (ResyncFingerprint.stillAsStamped, B-092, 2.2.10), else null: a row changed since the press stays
     * one that goes up as in any sync. Read before the download writes Proton's newer version into a dirty row, and before
     * an EXDATE update the re-sync sent writes its dates back into the series (B-092 review F1).
     */
    private fun resyncRecordToRestamp(provider: ContentProviderClient, account: Account, rowId: Long): String? {
        val record = FullResyncRuns.open(context, account.name, FullResyncRecord.TYPE_CALENDAR, TAG)?.takeIf { it.localToRemote }
            ?: return null
        return record.id.takeIf { ResyncFingerprint.stillAsStamped(provider, rowId, it) }
    }

    /** Row [rowId] stamped again for re-sync record [recordId] after the download wrote Proton's event [eventId] into it. */
    private fun restampAfterDownload(provider: ContentProviderClient, account: Account, rowId: Long, recordId: String, eventId: String) {
        if (ResyncFingerprint.restamp(provider, account, rowId, recordId)) {
            SyncLog.d(TAG, "Event $eventId: Proton's newer version written into a row the full re-sync prepared; stamped again for it")
        } else {
            SyncLog.w(TAG, "Event $eventId: Proton's newer version written into a row the full re-sync prepared, which could not be stamped again; it goes up as in any sync")
        }
    }

    /**
     * Row [rowId] stamped again for re-sync record [recordId] after this app's own write into it ([what], for the log; B-092
     * review, 2.2.10): the dates of an EXDATE update the re-sync sent, written back into its series (F1), or a series'
     * restored fields given to a new occurrence made from it ([refillCopiedOccurrences], the download's paths of F2). The
     * row, read again before it goes up, then stays the re-sync's instead of reading this app's write as a change made since
     * the press, which would send it with the ordinary emails.
     */
    private fun restampOwnWrite(provider: ContentProviderClient, account: Account, rowId: Long, recordId: String, what: String) {
        if (ResyncFingerprint.restamp(provider, account, rowId, recordId)) {
            SyncLog.d(TAG, "Event row $rowId: $what, a row the full re-sync prepared; stamped again for it")
        } else {
            SyncLog.w(TAG, "Event row $rowId: $what, a row the full re-sync prepared, which could not be stamped again; it goes up as in any sync")
        }
    }

    /**
     * The cancelled-date rows the download has just inserted ([inserted]) for a series still as the open Local to Remote
     * full re-sync [recordId] prepared it, stamped for that re-sync (FullResyncCalendar.stampInserted; B-092 review F2,
     * 2.2.10). The purge before them removes only placeholders that are not dirty, and the re-sync marked every one, so the
     * download adds a new set next to the prepared one; where the provider marks the rows the sync adapter inserts
     * (Samsung's did, v1.4.17), those were unstamped pending cancellations, which turned the whole series ordinary and could
     * mail every guest an update for a series nobody changed on the phone. Only these rows, which hold Proton's own dates: a
     * cancellation the user makes meanwhile is a row of its own, unstamped, and keeps its email. A failure is logged; the
     * series then goes up as in any sync.
     */
    private fun stampResyncPlaceholders(
        provider: ContentProviderClient,
        account: Account,
        inserted: Array<ContentProviderResult>,
        recordId: String,
        eventId: String
    ) {
        try {
            val done = FullResyncCalendar.stampInserted(provider, account, inserted, recordId)
            SyncLog.i(TAG, "Event $eventId: ${done.stamped} cancelled-date row(s) written for a series the full re-sync prepared, " +
                "stamped for it; ${done.dirty} of them marked as changed by the phone")
        } catch (e: Exception) {
            SyncLog.w(TAG, "Event $eventId: the cancelled-date rows written for a series the full re-sync prepared could not be " +
                "stamped (${e.javaClass.simpleName}); the series goes up as in any sync")
        }
    }

    /**
     * The guests' answers the download writes for [event], by lower-cased token: every page of Proton's list
     * (allAttendeesOf) since 2.2.10 (B-015). Until then only the first page that comes with the event was read, so a guest
     * past it got the PARTSTAT the encrypted card was created with, never their answer. When a page cannot be read, the
     * guests no page that was read names keep the answers their rows on the phone ([existingRowId]) have, rather than
     * falling back to that PARTSTAT (downloadStatusesByToken). Blocking like allAttendeesOf, off the suspend functions.
     */
    private fun downloadStatusesOf(
        provider: ContentProviderClient,
        account: Account,
        calInfo: CalendarInfo,
        event: CalendarEventDetail,
        vEvent: VEvent,
        existingRowId: Long?
    ): Map<String, Int> {
        val (list, complete) = allAttendeesOf(account, calInfo.id, event) ?: return emptyMap()
        val server = list.associate { it.token.lowercase() to it.status }
        if (complete || existingRowId == null) return server
        val local = readAttendeesOrNull(provider, existingRowId) ?: return server
        return downloadStatusesByToken(server, complete, local.map { it.email to it.status }, listOfNotNull(vEvent.uid?.value, event.uid))
    }

    /** Outcome of one calendar's event fetch, whichever path produced it. */
    private class CalendarFetchResult(
        /** The events whose bodies we actually fetched this run, to decrypt and upsert. */
        val events: List<CalendarEventDetail>,
        /**
         * Every event id the server knows about — NOT only those whose GET succeeded. The
         * server→local deletion pass is driven from this, so a transient per-event failure must
         * never drop an id here, or a still-present event would be deleted locally.
         */
        val serverEventIds: MutableSet<String>,
        /**
         * True when some per-event GET failed. The caller then leaves the model-event-id unsaved,
         * so the next sync won't unchanged-skip and re-fetches the gap, and defers the deletion
         * pass rather than purging events this run may simply have missed.
         */
        val hadFailures: Boolean,
        /**
         * The windowed fetch only (null on the flat path): the events this run's window returned, and Proton's
         * all-time id list when it was fetched. "Remove older events from this phone" needs both (RangeTrimRunner).
         * The events downloaded by id outside the window (refreshOutsideWindow, 2.2.10) are in [events] but never in
         * [windowIds], which stays what Proton's window returned.
         */
        val windowIds: Set<String>? = null,
        val allTimeIds: Set<String>? = null,
        /** Every per-event GET that failed, with why (2.2.10, B-017): the run reports them (noteFailedEventGets). */
        val failedGets: List<EventDownloadFailures.FailedGet> = emptyList(),
        /** The windowed fetch's all-time id list failed: [hadFailures] for a reason no GET gives up on. */
        val idsIncomplete: Boolean = false
    )

    /**
     * One event by id, for the flat path, the windowed path's changed events and its refresh outside the window: the
     * event, or null with why its GET failed added to [failures] (2.2.10, B-017). Until 2.2.10 a failure was only
     * counted, so the run could not say why, and a successful answer without an event was not even that: the event
     * was missing and the calendar's cursor saved over it. Proton's error body is read here for its Code, which also
     * closes it.
     */
    private suspend fun getEventOrNote(
        account: Account,
        calInfo: CalendarInfo,
        eventId: String,
        failures: MutableCollection<EventDownloadFailures.FailedGet>
    ): CalendarEventDetail? = try {
        val r = apiClient.getCalendarEvent(account.name, calInfo.id, eventId)
        val event = if (r.isSuccessful) r.body()?.event else null
        if (event == null) {
            val body = if (r.isSuccessful) null else try { r.errorBody()?.string() } catch (_: Exception) { null }
            failures.add(EventDownloadFailures.FailedGet(eventId, r.code(), ProtonApiError.parse(body)?.first, null))
        }
        event
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        SyncLog.w(TAG, "Failed to fetch event $eventId: ${e.message}")
        failures.add(EventDownloadFailures.FailedGet(eventId, null, null, e))
        null
    }

    /**
     * FLAT / SPARSE fetch path: page /events/ids with cursor pagination, then parallel-GET each
     * event by id under a semaphore.
     *
     * Window-free and complete by construction, so its id set is authoritative. Taken by "All" mode
     * always, and by bounded ranges whose event count sits under the break-even in
     * [CalendarFetchPlan.sparseThreshold].
     *
     * Returns null when the id listing itself fails — the caller must abort the sync, because a
     * partial id set would make the deletion pass purge events that still exist on the server.
     */
    private suspend fun fetchEventsFlat(
        account: Account,
        calInfo: CalendarInfo,
        calLogName: String,
        totalEventCount: Int,
        plan: CalendarFetchPlan
    ): CalendarFetchResult? {
        val syncMode = plan.syncMode
        val sparseThreshold = plan.sparseThreshold
        val rangeWindows = plan.rangeWindows
        val filteredEvents: List<CalendarEventDetail>
        val serverEventIds: MutableSet<String>
        var fetchHadFailures = false

            // ---- FLAT / SPARSE PATH ----
            // 1) Page through /events/ids with cursor pagination
            // 2) Parallel-fetch each event by ID with a concurrency cap
            // 3) No client-side date filter — compare to existingEventMappings
            val flatReason = if (syncMode == SyncPreferences.SYNC_MODE_ALL)
                "All-mode flat full-fetch ($totalEventCount events)"
            else
                "sparse ($totalEventCount events ≤ threshold $sparseThreshold for $rangeWindows window(s))"
            SyncLog.i(TAG, "$calLogName: $flatReason - using /events/ids + per-event GET")
            val allIds = mutableListOf<String>()
            var afterId: String? = null
            while (true) {
                val resp = try {
                    apiClient.getCalendarEventIds(account.name, calInfo.id, limit = 100, afterId = afterId)
                } catch (e: Exception) {
                    SyncLog.e(TAG, "Failed to fetch event IDs for $calLogName: ${e.message}, aborting sync")
                    recordEventListingFailed(account, calInfo, null, e)
                    return null
                }
                if (!resp.isSuccessful) {
                    SyncLog.e(TAG, "Failed to fetch event IDs for $calLogName: HTTP ${resp.code()}${resp.protonErrorSuffix()}, aborting sync")
                    recordEventListingFailed(account, calInfo, resp.code(), null)
                    return null
                }
                @Suppress("UNCHECKED_CAST")
                val pageIds = resp.body()?.get("IDs") as? List<String> ?: emptyList()
                if (pageIds.isEmpty()) break
                allIds.addAll(pageIds)
                if (pageIds.size < 100) break
                afterId = pageIds.last()
            }
            if (allIds.size != totalEventCount) {
                SyncLog.w(TAG, "$calLogName: /events/ids returned ${allIds.size} ids but server Total=$totalEventCount - MISMATCH")
            } else {
                SyncLog.d(TAG, "$calLogName: /events/ids returned ${allIds.size} ids (matches server Total)")
            }

            // Parallel GETs, semaphore-bounded, chunked so we don't allocate one coroutine per id
            // up-front on large calendars and can report progress (this is the dominant phase now
            // that calendars up to ~rangeWindows×permits route here). A failed GET (incl. 429/5xx)
            // is counted and dropped from THIS round — its id stays in serverEventIds (so it's never
            // deleted) and we suppress the model-id save below so the next sync re-fetches it.
            // The All-mode full-fetch GETs every event (thousands), so it uses a higher concurrency
            // cap to beat the retired dense sweep; the count-gated sparse path stays at the proven-safe
            // 5 (it's small by definition and needn't risk the higher, less-proven rate).
            val sparsePermits = if (syncMode == SyncPreferences.SYNC_MODE_ALL)
                SyncConstants.CALENDAR_FULLFETCH_GET_PERMITS else SyncConstants.CALENDAR_PARALLEL_GET_PERMITS
            val sem = Semaphore(sparsePermits)
            val failedGets = java.util.concurrent.ConcurrentLinkedQueue<EventDownloadFailures.FailedGet>()
            val fetched = mutableListOf<CalendarEventDetail>()
            var fetchedSoFar = 0
            for (idBatch in allIds.chunked(100)) {
                val batch = coroutineScope {
                    idBatch.map { id ->
                        async {
                            sem.withPermit { getEventOrNote(account, calInfo, id, failedGets) }
                        }
                    }.awaitAll()
                }
                fetched.addAll(batch.filterNotNull())
                fetchedSoFar += idBatch.size
                SyncNotificationHelper.updateProgress(context, account.name, "calendar", "downloading", fetchedSoFar, allIds.size)
            }
            if (failedGets.isNotEmpty()) {
                fetchHadFailures = true
                SyncLog.w(TAG, "$calLogName: sparse fetch had ${failedGets.size} failed GET(s) - not saving model-event-id, so the next sync re-fetches the gap")
            }

            // No client-side date filtering. The seed event's startTime/endTime
            // describe only the FIRST occurrence; for recurring events with no UNTIL
            // a window-intersection check on the seed silently drops events whose
            // recurrences fall inside the window. Android's calendar provider expands
            // the RRULE locally and renders only occurrences in the user's visible
            // view, so over-syncing here is harmless. v1.4.11 fix.
            SyncLog.i(TAG, "$calLogName: sparse path fetched ${fetched.size} events")

            filteredEvents = fetched
            // Authoritative server set = the ids /events/ids reported, NOT only those whose GET
            // succeeded. A transient per-event GET failure must not drop an id here, otherwise the
            // deletion pass would treat a still-present event as "gone from server" and remove it
            // locally. (filteredEvents stays = the events we actually fetched, to upsert this round.)
            serverEventIds = allIds.toMutableSet()

        return CalendarFetchResult(filteredEvents, serverEventIds, fetchHadFailures, failedGets = failedGets.toList())
    }

    /**
     * DENSE fetch path: the chunked, windowed /events?Type= sweep across all 4 Type buckets.
     *
     * Kept for custom (bounded) ranges, where the small window count makes it efficient. Because
     * the sweep is window/Type/timezone-shaped it can under-fetch, so the deletion authority is
     * sourced separately from the all-time /events/ids list rather than from what the sweep saw.
     *
     * Returns null on any fetch error — the caller must abort, because proceeding with partial data
     * would mistakenly mark surviving server-side events as deleted.
     */
    private suspend fun fetchEventsDense(
        account: Account,
        provider: ContentProviderClient,
        calInfo: CalendarInfo,
        androidCalId: Long,
        calLogName: String,
        plan: CalendarFetchPlan,
        existingEventMappings: Map<String, CalendarEventSyncEntity>
    ): CalendarFetchResult? {
        val syncMode = plan.syncMode
        val syncStart = plan.syncStart
        val syncEnd = plan.syncEnd
        val forceRefetch = plan.forceRefetch
        val filteredEvents: List<CalendarEventDetail>
        val serverEventIds: MutableSet<String>
        var fetchHadFailures = false
        var authoritativeServerIds: Set<String>? = null

            // ---- DENSE PATH (existing chunked logic) ----
            // Skip metadata check when there are no existing mappings (fresh sync / re-sync)
            // or when sync range changed (all out-of-range events need re-fetch anyway).
            val skipMetadata = existingEventMappings.isEmpty() || forceRefetch
            if (skipMetadata && existingEventMappings.isEmpty()) {
                SyncLog.i(TAG, "$calLogName: no existing mappings, skipping metadata check - direct full fetch")
            } else if (skipMetadata) {
                SyncLog.i(TAG, "$calLogName: sync range changed, skipping metadata check - direct full fetch")
            }

        // Proton's CalendarEventsQuery requires Start/End/Timezone/Type. Type partitions the
        // event space into 4 buckets (PartDayInsideWindow=0, PartDayBeforeWindow=1,
        // FullDayInsideWindow=2, FullDayBeforeWindow=3) — to retrieve every event in the
        // window we must fetch each bucket separately and merge. See
        // proton-calendar/.../getPaginatedEvents.ts. Timezone shapes which events fall into
        // the FullDay vs PartDay buckets, so we pass the device's local TZ.
        val queryTimezone = java.util.TimeZone.getDefault().id

        /**
         * Iteratively chunk through `[syncStart, syncEnd]` for one Type bucket.
         *
         * Outcome of one fetch attempt at a given chunk size:
         *   * Success → events are collected, window advances by chunkSize.
         *   * "Time window is too big" → halve `chunkSize` (shared across types via the
         *     enclosing closure) and retry the *same* window without advancing. The
         *     newly-discovered chunk size is then reused for every remaining window in
         *     this Type and for all subsequent Type buckets — no re-probing.
         *   * Any other HTTP error → abort the whole sync (caller returns null).
         *
         * This replaces v1.4.6's recursive halving (which re-probed on every subtree
         * and produced O(span/cap) leaf calls + a similar number of internal "too big"
         * probes — roughly 4× more API calls than necessary).
         */
        // Start at the empirically-known cap (90 days, measured 2026-04-30 — see
        // SyncConstants.CALENDAR_QUERY_INITIAL_CHUNK_DAYS). If the user's chosen
        // window is smaller than that we just send the whole thing in one chunk.
        // The halve-on-fail safety net below still kicks in if Proton ever tightens
        // the cap; in the common case no halving fires and no probe round-trips are
        // wasted on every sync.
        // Shared chunk-size state across the 4 parallel Type-bucket fetches. Reads
        // happen via [AtomicLong.get]; halving uses [compareAndSet] so two coroutines
        // simultaneously hitting "Time window is too big" can't double-halve — the
        // loser of the CAS just adopts the new value and retries. (@Volatile would
        // work for a class field but Kotlin disallows it on local vars, hence
        // AtomicLong.)
        val chunkSize = java.util.concurrent.atomic.AtomicLong(
            minOf(
                syncEnd - syncStart,
                SyncConstants.CALENDAR_QUERY_INITIAL_CHUNK_DAYS * SyncConstants.SECONDS_PER_DAY
            )
        )
        val chunkFloor = SyncConstants.CALENDAR_QUERY_MIN_SPAN_SECONDS

        // Progress tracking across all 4 Type buckets — used for log output and the
        // ongoing sync notification. v1.4.20: parallel fetch means these need to be
        // thread-safe. estimatedTotalChunks is the initial estimate; we don't recompute
        // on halving because computing "what's left" is fuzzy with parallel types and a
        // brief progress-bar overshoot is acceptable.
        fun estimateChunksPerType(currentChunk: Long): Int =
            ((syncEnd - syncStart + currentChunk - 1) / currentChunk).toInt().coerceAtLeast(1)
        val estimatedTotalChunks = 4 * estimateChunksPerType(chunkSize.get())
        val chunksDone = java.util.concurrent.atomic.AtomicInteger(0)
        val lastProgressLogChunks = java.util.concurrent.atomic.AtomicInteger(0)
        val lastProgressLogMs = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())

        suspend fun fetchTypeRange(
            type: Int,
            metaOnly: Int,
            pageSize: Int,
            phase: String  // "scanning" (metadata sweep) or "downloading" (full event fetch)
        ): List<CalendarEventDetail>? {
            val typeStartMs = System.currentTimeMillis()
            val initialChunk = chunkSize.get()
            val perTypeChunks = estimateChunksPerType(initialChunk)
            SyncLog.i(TAG, "$calLogName: $phase Type=$type - ~$perTypeChunks chunks @ ${initialChunk / SyncConstants.SECONDS_PER_DAY}d each")
            val collected = mutableListOf<CalendarEventDetail>()
            var windowStart = syncStart
            while (windowStart < syncEnd) {
                val currentChunk = chunkSize.get()  // snapshot per window iteration
                val windowEnd = minOf(windowStart + currentChunk, syncEnd)
                var page = 0
                var windowDone = false
                while (!windowDone) {
                    val resp = apiClient.getCalendarEvents(
                        accountName = account.name,
                        calendarId = calInfo.id,
                        page = page,
                        pageSize = pageSize,
                        start = windowStart,
                        end = windowEnd,
                        timezone = queryTimezone,
                        type = type,
                        metaDataOnly = metaOnly
                    )
                    if (!resp.isSuccessful) {
                        val label = if (metaOnly == 1) "event metadata" else "events"
                        val requestUrl = resp.raw().request.url.toString()
                        val errorBody = try { resp.errorBody()?.string()?.take(500) } catch (_: Exception) { null }
                        val isWindowTooBig = resp.code() == 400 &&
                            errorBody != null &&
                            errorBody.contains("Time window is too big")
                        if (isWindowTooBig && currentChunk > chunkFloor) {
                            // CAS-style halve: only the coroutine that "saw" the failing
                            // size halves it; if another coroutine already halved, we
                            // just adopt the new size and retry without halving again.
                            val newChunk = maxOf(currentChunk / 2, chunkFloor)
                            val didHalve = chunkSize.compareAndSet(currentChunk, newChunk)
                            if (didHalve) {
                                val previousDays = currentChunk / SyncConstants.SECONDS_PER_DAY
                                val newDays = newChunk / SyncConstants.SECONDS_PER_DAY
                                SyncLog.i(TAG, "Window too big for $calLogName Type=$type at ${previousDays}d, reducing chunk to ${newDays}d (shared with other Type buckets)")
                            }
                            // Don't advance windowStart — retry the same start with the smaller chunk.
                            break  // restart inner pagination at page=0 with the new chunk size
                        }
                        val spanDays = (windowEnd - windowStart) / SyncConstants.SECONDS_PER_DAY
                        SyncLog.e(TAG, "Failed to fetch $label for $calLogName (Type=$type, Page=$page, span=${spanDays}d): HTTP ${resp.code()}${ProtonApiError.describe(errorBody)}, aborting sync")
                        SyncLog.e(TAG, "  Request URL: $requestUrl")
                        // Proton's status is the reason. A request that throws is not caught in this function:
                        // the exception ends the calendar's sync, which performCalendarSync counts and records
                        // with its cause.
                        recordEventListingFailed(account, calInfo, resp.code(), null)
                        return null
                    }
                    val events = resp.body()?.events
                    if (events == null) {
                        SyncLog.d(TAG, "$calLogName: null events body Type=$type window starting $windowStart page=$page - treating window as empty (possible silent drop)")
                        windowDone = true
                    } else {
                        collected.addAll(events)
                        // Proton's More decides, not a short page: it filters each page after paging it (2.2.10).
                        if (EventListPaging.hasMore(resp.body()?.more, pageSize, events.size, page)) {
                            page++
                        } else {
                            if (page + 1 >= EventListPaging.MAX_PAGES) {
                                SyncLog.w(TAG, "$calLogName: Type=$type window starting $windowStart still had more after ${EventListPaging.MAX_PAGES} pages; stopping there")
                            }
                            windowDone = true
                        }
                    }
                }
                if (windowDone) {
                    windowStart = windowEnd
                    val done = chunksDone.incrementAndGet()
                    // Log every 30 chunks or every 5s, whichever fires first; also push
                    // a notification update so the user sees the sweep advancing.
                    val nowMs = System.currentTimeMillis()
                    if (done - lastProgressLogChunks.get() >= 30 || nowMs - lastProgressLogMs.get() >= 5_000) {
                        SyncLog.i(TAG, "$calLogName: $phase $done/$estimatedTotalChunks chunks (Type=$type, ${collected.size} events in this bucket)")
                        SyncNotificationHelper.updateProgress(
                            context, account.name, "calendar",
                            phase, done, estimatedTotalChunks
                        )
                        lastProgressLogChunks.set(done)
                        lastProgressLogMs.set(nowMs)
                    }
                }
                // else: chunk was too big — loop continues with the same windowStart and the smaller chunkSize
            }
            val typeElapsedSec = (System.currentTimeMillis() - typeStartMs) / 1000
            SyncLog.i(TAG, "$calLogName: Type=$type done - ${collected.size} events in ${typeElapsedSec}s")
            return collected
        }

        /**
         * Fetch all pages across all 4 Type buckets and merge into a deduped list (by event ID).
         * Returns null on HTTP error — callers must treat that as fatal and abort the sync,
         * because partial data would mistakenly mark surviving server-side events as deleted.
         *
         * v1.4.20: the 4 Type buckets now run in parallel via [coroutineScope] + [async].
         * They're independent server queries (PartDayInsideWindow / PartDayBeforeWindow /
         * FullDayInsideWindow / FullDayBeforeWindow) so concurrent execution gives a
         * roughly 4× speedup on dense full-fetches. The shared chunk-size [AtomicLong]
         * is halved via compareAndSet so simultaneous "Time window is too big" responses
         * don't double-halve. If any Type returns null we still wait for the others to
         * finish (a few extra seconds in the worst case) before aborting — keeps the
         * code simple.
         *
         * @param phase Notification/log phase label: "scanning" for metadata sweep
         *              (metaOnly=1) or "downloading" for full event fetch (metaOnly=null).
         */
        suspend fun fetchAllEvents(metaOnly: Int?, pageSize: Int, phase: String): List<CalendarEventDetail>? {
            val perTypeResults = coroutineScope {
                (0..3).map { type ->
                    async { fetchTypeRange(type, metaOnly ?: 0, pageSize, phase) }
                }.awaitAll()
            }
            if (perTypeResults.any { it == null }) return null
            val merged = LinkedHashMap<String, CalendarEventDetail>()
            for (typeEvents in perTypeResults) {
                for (e in typeEvents!!) merged.putIfAbsent(e.id, e)
            }
            SyncLog.d(TAG, "$calLogName: dense $phase merge - perType sizes=${perTypeResults.map { it!!.size }} merged=${merged.size} unique")
            return merged.values.toList()
        }

        // Fetch lightweight metadata first (only when we have existing events to compare against)
        val allMetadata = mutableListOf<CalendarEventDetail>()
        if (!skipMetadata) {
            val metadata = fetchAllEvents(metaOnly = 1, pageSize = METADATA_PAGE_SIZE, phase = "scanning")
                ?: return null  // CRITICAL: do not proceed — empty metadata would delete all local events
            allMetadata.addAll(metadata)
            SyncLog.i(TAG, "$calLogName: checking metadata ${allMetadata.size} events...")
        }

        // No client-side date filter — see comment in sparse path. Trust Proton's
        // server-side Type-bucket filtering, which correctly includes recurring events
        // whose seed sits before the window but whose occurrences fall inside it
        // (Type=1 PartDayBeforeWindow / Type=3 FullDayBeforeWindow exist for exactly
        // this case). v1.4.11 fix: the previous client-side intersection check on
        // (startTime, endTime) silently dropped recurring events because those columns
        // describe only the seed instance.
        val filteredMetadata = allMetadata

        // Find which events are new or changed
        val changedEventIds = mutableListOf<String>()
        if (!skipMetadata) {
            for (meta in filteredMetadata) {
                val existing = existingEventMappings[meta.id]
                // The listing carries ModifyTime alone (listingSaysChanged, B-099).
                if (existing == null || existing.syncTag == EventRetimePlanner.RETIME_TAG ||
                    listingSaysChanged(meta.lastEditTime, meta.modifyTime, existing.lastModified, existing.cachedModifyTime)
                ) {
                    changedEventIds.add(meta.id)
                }
            }
            // Whether a listing ever carries LastEditTime too, and differs (B-099).
            val withLastEdit = filteredMetadata.count { it.lastEditTime > 0 }
            val withoutModifyTime = filteredMetadata.count { it.modifyTime <= 0 }
            val times = "$calLogName: listing of ${filteredMetadata.size} events, $withLastEdit with LastEditTime, " +
                "$withoutModifyTime without ModifyTime"
            if (withLastEdit > 0 || withoutModifyTime > 0) SyncLog.i(TAG, times) else SyncLog.d(TAG, times)
        }

        // Server→local DELETION must be authoritative — never purge an event that still exists on the
        // server. "All" mode no longer reaches this dense branch (it takes the flat /events/ids path,
        // whose serverEventIds is already the full id set). For custom (bounded-window) mode, source the
        // DELETION set from the all-time /events/ids — but NOT into changedEventIds: the body fetch
        // stays windowed (the user's date window is preserved), while out-of-window events that still
        // exist server-side are KEPT rather than purged. Whenever deletion is possible (existing
        // mappings); skipped on a fresh import (nothing to delete). ALSO on a run that skips the
        // metadata sweep because the range changed (and the upgrade and heal runs that force the same):
        // until 2.1.0 those took the window itself as the record of what Proton still has, so narrowing
        // the range made every mapped event outside the new window look deleted on Proton. A few of them
        // were deleted from the phone at once, unsent edits included; more were held behind a false
        // "no longer on Proton" prompt.
        if (syncMode != SyncPreferences.SYNC_MODE_ALL && existingEventMappings.isNotEmpty()) {
            val ids = fetchAllEventIds(account, calInfo, calLogName)
            if (ids != null) {
                authoritativeServerIds = ids
                SyncLog.i(TAG, "$calLogName: custom-mode deletion authority = ${ids.size} all-time /events/ids (body fetch stays windowed)")
            } else {
                fetchHadFailures = true
                SyncLog.w(TAG, "$calLogName: custom-mode /events/ids fetch failed - deferring the deletion pass")
            }
        }

        // Every per-event GET of this run that failed, with why (2.2.10, B-017): the changed events' and the refresh's.
        val failedGets = java.util.concurrent.ConcurrentLinkedQueue<EventDownloadFailures.FailedGet>()

        // --- Step 3: Fetch full data only for changed events ---
        filteredEvents = if (!skipMetadata && changedEventIds.isEmpty()) {
            SyncLog.i(TAG, "No changed events in $calLogName (${filteredMetadata.size} total)")
            emptyList()
        } else if (skipMetadata || (changedEventIds.size == filteredMetadata.size && changedEventIds.size > PAGE_SIZE)) {
            // Fresh sync OR all events changed with many events — full fetch
            if (!skipMetadata) {
                SyncLog.i(TAG, "$calLogName: ${changedEventIds.size}/${filteredMetadata.size} events changed - full fetch")
            }
            // Custom-mode only: "All" mode now takes the flat /events/ids path (which is complete by
            // construction). The body fetch here stays windowed by design; the deletion set is made
            // authoritative for custom mode earlier (see the fetchAllEventIds reconcile above).
            val allEvents = fetchAllEvents(metaOnly = null, pageSize = PAGE_SIZE, phase = "downloading")
                ?: return null  // CRITICAL: do not proceed with partial data
            SyncLog.i(TAG, "$calLogName: downloaded ${allEvents.size} events")
            allEvents  // No client-side filter — see comment on filteredMetadata.
        } else {
            // Fetch changed events in parallel with a concurrency cap (same pattern
            // as the sparse path). Sequential fetching at ~350 ms/event was the
            // dominant cost on first-import syncs (6m for 1000 events) — 5-way
            // parallelism brings it down to ~1m. v1.4.16.
            SyncLog.i(TAG, "$calLogName: ${changedEventIds.size}/${filteredMetadata.size} events changed - fetching individually")
            val sem = Semaphore(SyncConstants.CALENDAR_PARALLEL_GET_PERMITS)
            val doneCounter = java.util.concurrent.atomic.AtomicInteger(0)
            val total = changedEventIds.size
            val fetched = coroutineScope {
                changedEventIds.map { eventId ->
                    async {
                        sem.withPermit {
                            val event = getEventOrNote(account, calInfo, eventId, failedGets)
                            val n = doneCounter.incrementAndGet()
                            if (n % 20 == 0 || n == total) {
                                SyncLog.i(TAG, "$calLogName: fetched $n/$total changed events")
                                SyncNotificationHelper.updateProgress(
                                    context, account.name, "calendar",
                                    "downloading", n, total
                                )
                            }
                            event
                        }
                    }
                }.awaitAll()
            }.filterNotNull()
            if (failedGets.isNotEmpty()) {
                // Without this, the model-event-id save below would mark the calendar as
                // up-to-date and the unchanged-skip would leave the event stale until some
                // OTHER change bumps the calendar's CalendarModelEventID.
                fetchHadFailures = true
                SyncLog.w(TAG, "$calLogName: changed-event fetch had ${failedGets.size} failed GET(s) - not saving model-event-id, so the next sync re-fetches the gap")
            }
            fetched
        }

        // Track ALL event IDs the server knows about (from metadata or full fetch),
        // not just the ones we fetched in detail.  Otherwise an incremental sync that
        // fetches 0 changed events would see an empty set and delete every local event.
        serverEventIds = authoritativeServerIds?.toMutableSet()
            ?: if (filteredMetadata.isNotEmpty()) {
                filteredMetadata.map { it.id }.toMutableSet()
            } else {
                // When metadata was skipped (fresh sync), use the fetched events
                filteredEvents.map { it.id }.toMutableSet()
            }

        // What Proton's window returned, before the refresh below adds what it did not (2.2.10, B-013).
        val windowIds = filteredMetadata.mapTo(HashSet()) { it.id }.also { ids -> filteredEvents.mapTo(ids) { it.id } }
        val refreshed = refreshOutsideWindow(
            account, provider, calInfo, androidCalId, calLogName, plan, existingEventMappings, windowIds,
            authoritativeServerIds, failedGets
        )

        return CalendarFetchResult(
            filteredEvents + refreshed, serverEventIds, fetchHadFailures || failedGets.isNotEmpty(),
            windowIds = windowIds,
            allTimeIds = authoritativeServerIds,
            failedGets = failedGets.toList(),
            idsIncomplete = existingEventMappings.isNotEmpty() && authoritativeServerIds == null
        )
    }

    /**
     * The mapped events a windowed run downloads by id although Proton's window did not return them (2.2.10, B-013):
     * still in Proton's all-time list, with a row on the phone that reaches into the sync range or is marked to be
     * downloaded again (OutOfWindowRefresh). Until 2.2.10 an event Proton moved from inside the range to outside it
     * kept its old time on the phone, and an event outside the range was never re-timed or repaired. They join the
     * run's events, whose gate applies only what Proton changed; a failed GET joins [failures] like any other. None
     * without this run's all-time list ([allTimeIds]): which events are still on Proton is not known then.
     */
    private suspend fun refreshOutsideWindow(
        account: Account,
        provider: ContentProviderClient,
        calInfo: CalendarInfo,
        androidCalId: Long,
        calLogName: String,
        plan: CalendarFetchPlan,
        existingEventMappings: Map<String, CalendarEventSyncEntity>,
        windowIds: Set<String>,
        allTimeIds: Set<String>?,
        failures: MutableCollection<EventDownloadFailures.FailedGet>
    ): List<CalendarEventDetail> {
        if (allTimeIds == null || existingEventMappings.isEmpty()) return emptyList()
        val rows = OutOfWindowRefresh.readRows(provider, androidCalId) ?: return emptyList()
        // A series counts only by an occurrence inside the window (2.2.10): its first and last dates alone made every
        // series without one there come down by id at every run.
        val (inFrom, inTo) = OutOfWindowRefresh.innerWindow(plan.syncStart * 1000, plan.syncEnd * 1000)
        val occurring = OutOfWindowRefresh.readOccurring(provider, androidCalId, inFrom, inTo)
        val picked = OutOfWindowRefresh.pick(
            existingEventMappings.values, windowIds, allTimeIds, rows, plan.syncStart * 1000, plan.syncEnd * 1000, occurring
        )
        if (picked.ids.isEmpty()) return emptyList()
        SyncLog.i(
            TAG,
            "$calLogName: downloading ${picked.ids.size} event(s) by id that Proton's window did not return: " +
                "${picked.inRange} in the sync range on this phone, ${picked.marked} marked to download again"
        )
        val sem = Semaphore(SyncConstants.CALENDAR_PARALLEL_GET_PERMITS)
        return coroutineScope {
            picked.ids.map { id -> async { sem.withPermit { getEventOrNote(account, calInfo, id, failures) } } }.awaitAll()
        }.filterNotNull()
    }

    /**
     * The events the one-time repair reset ([RepairHold.RESET_STAMP]) whose row has an unsent edit and that this run's fetch
     * did not bring ([fetched]), fetched by id so the download re-applies them before the upload sends the edit (B-113,
     * 2.2.10): one outside a custom range, which the windowed listing never names, or one whose request failed in the fetch.
     * Until then RepairHold holds the row's upload. Also for a calendar Proton has not changed ([applyRepairPendingOnSkip]),
     * so every sync that downloads looks at them. One gone from Proton is left to the deletion pass. A request that fails
     * fails the run with its reason and keeps the calendar's cursor unsaved, so the next sync tries again; events the
     * collision guard owns (a prompt waiting, "Keep mine") are not fetched, as the download would leave them alone anyway.
     * Non-suspend (its requests block on this IO thread), so syncCalendarEvents gains no suspension point.
     */
    private fun fetchRepairPending(
        account: Account,
        provider: ContentProviderClient,
        calInfo: CalendarInfo,
        calLogName: String,
        existingEventMappings: Map<String, CalendarEventSyncEntity>,
        fetched: List<CalendarEventDetail>,
        ctx: EventApplyContext,
        syncResult: SyncResult
    ): List<CalendarEventDetail> {
        val mappings = existingEventMappings.values.map { RepairHold.Mapping(it.protonEventId, it.androidEventId, it.lastModified) }
        if (mappings.none { it.lastModified == RepairHold.RESET_STAMP }) return emptyList()
        // A series goes up with its cancelled occurrences' exclusions too (uploadCancelledOccurrenceParent): its row waits
        // for the same download when one of its occurrences has the unsent edit.
        val waiting = ctx.locallyDirtyIds + parentsOfRows(provider, ctx.locallyDirtyIds)
        val ids = RepairHold.pendingIds(mappings, fetched.mapTo(HashSet()) { it.id }, waiting) {
            EventConflictGuard.isHeld(context, account.name, it) || EventConflictGuard.isLocalWins(context, account.name, it)
        }
        if (ids.isEmpty()) return emptyList()
        SyncLog.i(TAG, "$calLogName: ${ids.size} event(s) the repair reset have an unsent edit and were not fetched; fetching them by id before the upload")
        val out = ArrayList<CalendarEventDetail>()
        for (id in ids) {
            try {
                val response = runBlocking { apiClient.getCalendarEvent(account.name, calInfo.id, id) }
                val event = if (response.isSuccessful) response.body()?.event else null
                if (event != null) {
                    out.add(event)
                    continue
                }
                val errorBody = if (response.isSuccessful) null else try { response.errorBody()?.string()?.take(500) } catch (_: Exception) { null }
                if (!response.isSuccessful && RepairHold.eventGone(response.code(), errorBody)) {
                    SyncLog.i(TAG, "Event $id is no longer on Proton; the deletion pass decides about its row")
                    continue
                }
                SyncLog.w(TAG, "Could not fetch event $id again: HTTP ${response.code()}${ProtonApiError.describe(errorBody)}")
                repairFetchFailed(account, syncResult, ctx, response.code(), null)
            } catch (e: Exception) {
                SyncLog.w(TAG, "Could not fetch event $id again: ${e.message}")
                repairFetchFailed(account, syncResult, ctx, null, e)
            }
        }
        return out
    }

    /** The series rows (ORIGINAL_ID) of the occurrence rows [ids], for [fetchRepairPending]; empty when unreadable. Non-suspend. */
    private fun parentsOfRows(provider: ContentProviderClient, ids: Set<Long>): Set<Long> {
        val out = HashSet<Long>()
        try {
            for (chunk in ids.toList().chunked(400)) {
                provider.query(
                    CalendarContract.Events.CONTENT_URI, arrayOf(CalendarContract.Events.ORIGINAL_ID),
                    "${CalendarContract.Events._ID} IN (${chunk.joinToString(",") { "?" }}) AND ${CalendarContract.Events.ORIGINAL_ID} IS NOT NULL",
                    chunk.map { it.toString() }.toTypedArray(), null
                )?.use { c -> while (c.moveToNext()) out.add(c.getLong(0)) }
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not read the series of edited occurrences: ${e.message}")
        }
        return out
    }

    /** A by-id fetch of [fetchRepairPending] failed: the run fails with the reason, and the cursor stays unsaved. Non-suspend. */
    private fun repairFetchFailed(account: Account, syncResult: SyncResult, ctx: EventApplyContext, httpCode: Int?, cause: Throwable?) {
        ctx.retryCalendar.set(true)
        synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ }
        SyncUtils.recordSwallowedFailure("calendar", account.name, RepairHold.fetchFailedReason(httpCode), cause)
    }

    /**
     * [fetchRepairPending] for a calendar that takes its unchanged-skip (B-113, 2.2.10). Proton changed nothing in it since
     * the last download, but a row the repair reset may have been edited on the phone since, or lie outside a custom range
     * no listing names, and its edit waits for a download (RepairHold.waitsForDownload). So those events are fetched by id
     * and applied here too. Leaving them to the upload instead, which can only fail the run and clear the calendar's
     * cursor so the next sync downloads the whole calendar, would repeat that at every other sync for an event that cannot
     * be applied at all (no key of the account opens it), each time with an "unexpected error". Here such an event costs
     * one request a sync and waits, failing no run once every key of the account is loaded. For a calendar without reset
     * rows: one count in the app's database. The cursor is left as it is: nothing in the calendar changed. Non-suspend
     * (it blocks on this IO thread, as [fetchRepairPending] does), so syncCalendarEvents gains no suspension point: one
     * there grew it by a sixth.
     */
    private fun applyRepairPendingOnSkip(
        account: Account,
        provider: ContentProviderClient,
        calInfo: CalendarInfo,
        androidCalId: Long,
        calKeys: List<CalendarKey>,
        calPassphrases: List<CalendarPassphrase>,
        syncResult: SyncResult,
        isExternalCalendar: Boolean,
        calLogName: String
    ) = runBlocking {
        noteUnchanged(account.name, calInfo.id)
        repairPendingOnSkip(account, provider, calInfo, androidCalId, calKeys, calPassphrases, syncResult, isExternalCalendar, calLogName)
    }

    /** The body of [applyRepairPendingOnSkip]. */
    private suspend fun repairPendingOnSkip(
        account: Account,
        provider: ContentProviderClient,
        calInfo: CalendarInfo,
        androidCalId: Long,
        calKeys: List<CalendarKey>,
        calPassphrases: List<CalendarPassphrase>,
        syncResult: SyncResult,
        isExternalCalendar: Boolean,
        calLogName: String
    ) {
        if (calendarEventSyncDao.countWithLastModified(account.name, calInfo.id, RepairHold.RESET_STAMP) == 0) return
        val dirty = readDirtyEventIds(provider, androidCalId)?.takeIf { it.isNotEmpty() } ?: return
        val mappings = calendarEventSyncDao.getAllByCalendar(account.name, calInfo.id).associateBy { it.protonEventId }
        val pending = RepairHold.pendingIds(
            mappings.values.map { RepairHold.Mapping(it.protonEventId, it.androidEventId, it.lastModified) },
            emptySet(), dirty + parentsOfRows(provider, dirty)
        )
        if (pending.isEmpty()) return
        val userAddressEmails = keyManager.getAddressEmails(account.name)
        val ctx = EventApplyContext(
            userAddressEmails = userAddressEmails,
            calendarMemberEmail = memberForUser(calInfo.members, userAddressEmails)?.email,
            masterIdByUid = emptyMap(),
            settingsRead = readCalendarSettings(account.name, calInfo.id),
            locallyDirtyIds = dirty,
            eventIdsWithReminders = readEventIdsWithReminders(provider),
            // A reset event this pass cannot write counts like any download's (B-017); applyFetchedEvents saves the counts.
            strikes = EventDownloadStrikes(PreferenceManager.getDefaultSharedPreferences(context), account.name, calInfo.id)
        )
        val fetched = fetchRepairPending(account, provider, calInfo, calLogName, mappings, emptyList(), ctx, syncResult)
        if (fetched.isEmpty()) return
        applyFetchedEvents(
            account, provider, calInfo, androidCalId, calKeys, calPassphrases, syncResult,
            isExternalCalendar, calLogName, fetched, mappings, ctx
        )
    }

    /**
     * A row the repair reset ([RepairHold.RESET_STAMP]) with an unsent edit whose Proton copy is still the one the phone's
     * row was last synced with ([RepairHold.unchangedOnProton]: the shared fields a download of it would leave are the
     * row's baseline, and the guests are the phone's). Its mapping then takes Proton's stamps and caches, its baseline
     * and its row stay as they are, and its edit goes up as it is (B-113, 2.2.10). The mark alone makes an event look
     * changed on Proton, so the collision guard asked about a change nobody made for a shared edit of any row the repair
     * reset that Proton had not changed (on an account with a post-quantum key, nearly all of them), and its "Use
     * Proton's" dropped the user's edit. True when it stamped; false leaves the event to the usual apply, which meets a
     * failure here again (no key opens it, no VEVENT) and reports it. Non-suspend.
     */
    private fun stampsUnchangedReset(
        account: Account,
        provider: ContentProviderClient,
        calInfo: CalendarInfo,
        androidCalId: Long,
        calKeys: List<CalendarKey>,
        calPassphrases: List<CalendarPassphrase>,
        isExternalCalendar: Boolean,
        calLogName: String,
        event: CalendarEventDetail,
        existing: CalendarEventSyncEntity,
        ctx: EventApplyContext
    ): Boolean {
        val rowId = existing.androidEventId ?: return false
        if (existing.lastModified != RepairHold.RESET_STAMP || rowId !in ctx.locallyDirtyIds) return false
        // The collision guard's own: it leaves them alone.
        if (EventConflictGuard.isHeld(context, account.name, event.id) || EventConflictGuard.isLocalWins(context, account.name, event.id)) {
            return false
        }
        val current = EventConflictGuard.readSharedValues(provider, rowId) ?: return false
        val phoneGuests = readAttendeesOrNull(provider, rowId) ?: return false
        val downloaded = try {
            decryptAndParseVEvent(account, event, calKeys, calPassphrases, isExternalCalendar, calLogName)
        } catch (e: Exception) {
            null
        } ?: return false
        val vEvent = downloaded.vEvent
        val own = PendingPersonalPart.ownEmails(ctx.userAddressEmails, ctx.calendarMemberEmail, account.name)
        // The proof the download would hold for this row (ClearedFields.forRow, 2.2.10, CTS-1), the row's RDATE as read now:
        // an RDATE the phone made stays as written, so it never reads as a change on Proton.
        val proof = ClearedFields.forRow(downloaded.proof, readOnlyFeed = calInfo.type != 0, lastCopy = EventCarryOver.of(existing)) {
            !current.getOrNull(EventConflictGuard.COLUMN_RDATE).isNullOrBlank()
        }
        if (!RepairHold.unchangedOnProton(
                baseline = existing.sharedFingerprint,
                asWritten = CalendarMapper.sharedValuesAsWritten(vEvent, androidCalId, event.id, account.name, downloaded.times, current, proof),
                protonGuests = RepairHold.guests(CalendarMapper.attendeeEmails(vEvent), own),
                phoneGuests = RepairHold.guests(phoneGuests.map { it.email }, own),
                // Or Proton's guests are still the ones last synced, and the phone's differ by an edit of its own (2.2.10).
                guestsUnchanged = GuestBaseline.unchangedOnProton(
                    existing.guestFingerprint, GuestBaseline.of(CalendarMapper.attendeeEmails(vEvent), guestOwnAddresses(account.name))
                )
            )
        ) return false
        val fetched = buildFetchedMapping(
            account = account,
            calInfo = calInfo,
            event = event,
            downloaded = downloaded,
            eventUid = vEvent.uid?.value ?: event.uid,
            recurrenceId = vEvent.getProperty<net.fortuna.ical4j.model.property.RecurrenceId>("RECURRENCE-ID"),
            provider = provider,
            androidEventId = rowId,
            existing = existing
        )
        // The baselines last agreed on, as the row was not written: its edit may be the guests too, which then stay the
        // recorded ones (GuestBaseline); with none recorded the phone's are Proton's, as checked above. Its reminders and
        // colour too, which its edit may be (PersonalBaseline).
        val stamped = fetched.copy(
            sharedFingerprint = existing.sharedFingerprint, cachedTimes = existing.cachedTimes, syncTag = existing.syncTag,
            guestFingerprint = existing.guestFingerprint ?: fetched.guestFingerprint, personalBaseline = existing.personalBaseline
        )
        runBlocking { calendarEventSyncDao.upsert(stamped) }
        runNotes?.taken(calInfo.id, event.id)
        SyncLog.i(TAG, "Event ${event.id}: the repair reset it, and Proton's copy is still the one this phone has; its edit goes up as it is")
        return true
    }

    /**
     * Whether the download leaves a new or changed event as it is: it inherits its calendar's default reminders, which this
     * run could not read (DefaultReminders.leavesEvent, B-012, 2.2.10). Its mapping is not touched, so the next download
     * applies it whole; the run fails once per calendar with the reason, and the calendar's cursor stays unsaved. Only for
     * an event the collision guard lets through as it is: a row with an unsent edit keeps its own reminder rows anyway
     * (PendingPersonalPart). Non-suspend, for the ART limits.
     */
    private fun leavesForUnknownDefaults(account: Account, event: CalendarEventDetail, ctx: EventApplyContext, syncResult: SyncResult): Boolean {
        val read = ctx.settingsRead
        if (!DefaultReminders.leavesEvent(event.notifications, read.known)) return false
        SyncLog.i(TAG, "Event ${event.id} inherits its calendar's default reminders, which could not be read: left as it is until they can be")
        ctx.retryCalendar.set(true)
        if (ctx.defaultsHoldCounted.compareAndSet(false, true)) {
            synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ }
            SyncUtils.recordSwallowedFailure("calendar", account.name, DefaultReminders.downloadHeldReason(read.httpCode), read.cause)
        }
        return true
    }

    /** The text fields a new occurrence copies from its series' row ([refillCopiedOccurrences]), in RepairHold.copiedFields' order. */
    private val occurrenceTextColumns = arrayOf(
        CalendarContract.Events.TITLE, CalendarContract.Events.DESCRIPTION, CalendarContract.Events.EVENT_LOCATION
    )

    /** A row's [occurrenceTextColumns], or null when it cannot be read. Non-suspend. */
    private fun readTextFields(provider: ContentProviderClient, androidEventId: Long): List<String?>? = try {
        provider.query(
            CalendarContract.Events.CONTENT_URI, occurrenceTextColumns,
            "${CalendarContract.Events._ID} = ?", arrayOf(androidEventId.toString()), null
        )?.use { c -> if (c.moveToFirst()) List(occurrenceTextColumns.size) { c.getString(it) } else null }
    } catch (e: Exception) {
        SyncLog.w(TAG, "Could not read the text fields of event $androidEventId: ${e.message}")
        null
    }

    /**
     * After a series the repair reset was re-applied ([seriesBefore]: its row's title, description and location before
     * that), the new occurrences made from it on this phone and not sent yet take the series' restored fields where they
     * still hold its old ones (RepairHold.copiedFields, B-113, 2.2.10). A calendar app makes such an occurrence (one
     * instance moved or edited) from the series' row as the phone had it, blank under 2.2.8 when a key was missing, or
     * stale, and re-applying the series never touches it, so the occurrence went up to Proton with an empty or stale title,
     * description and location. A field the user changed for that one occurrence is left alone, and a cancelled occurrence
     * (an instance deleted) needs none. Written as the sync adapter, so the row keeps its dirty flag and goes up next.
     * Logs ids and column names only. Non-suspend.
     */
    private fun refillCopiedOccurrences(provider: ContentProviderClient, account: Account, seriesRowId: Long, seriesBefore: List<String?>) {
        try {
            val seriesAfter = readTextFields(provider, seriesRowId) ?: return
            val rows = ArrayList<Pair<Long, List<String?>>>()
            provider.query(
                CalendarContract.Events.CONTENT_URI,
                arrayOf(CalendarContract.Events._ID) + occurrenceTextColumns,
                "${CalendarContract.Events.ORIGINAL_ID} = ? AND ${CalendarContract.Events.DIRTY} = 1 AND " +
                    "${CalendarContract.Events.DELETED} = 0 AND ${CalendarContract.Events._SYNC_ID} IS NULL AND " +
                    "(${CalendarContract.Events.STATUS} IS NULL OR ${CalendarContract.Events.STATUS} != ${CalendarContract.Events.STATUS_CANCELED})",
                arrayOf(seriesRowId.toString()), null
            )?.use { c ->
                while (c.moveToNext()) rows.add(c.getLong(0) to List(occurrenceTextColumns.size) { c.getString(it + 1) })
            }
            for ((rowId, fields) in rows) {
                val refill = RepairHold.copiedFields(fields, seriesBefore, seriesAfter)
                if (refill.isEmpty()) continue
                val values = ContentValues()
                for ((i, value) in refill) values.put(occurrenceTextColumns[i], value)
                // A new occurrence a Local to Remote full re-sync prepared stays its own after this write (B-092, 2.2.10).
                val resyncRestamp = resyncRecordToRestamp(provider, account, rowId)
                provider.update(
                    ContentUris.withAppendedId(SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account), rowId),
                    values, null, null
                )
                if (resyncRestamp != null) restampOwnWrite(provider, account, rowId, resyncRestamp, "its series' restored fields written into it")
                SyncLog.i(TAG, "New occurrence $rowId of series $seriesRowId took the series' restored " +
                    refill.keys.joinToString(", ") { occurrenceTextColumns[it] } + ", which it held as the series' old one")
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not give the new occurrences of series $seriesRowId its restored fields: ${e.message}")
        }
    }

    /**
     * Page the authoritative, window/Type/TZ-free /events/ids list for a calendar — the
     * count-authoritative server id set (the same endpoint the sparse path trusts). Returns the
     * full id set, or null if a page request failed (caller treats the run as incomplete).
     */
    private suspend fun fetchAllEventIds(
        account: Account,
        calInfo: CalendarInfo,
        calLogName: String
    ): Set<String>? {
        val allIds = LinkedHashSet<String>()
        var afterId: String? = null
        while (true) {
            val resp = try {
                apiClient.getCalendarEventIds(account.name, calInfo.id, limit = 100, afterId = afterId)
            } catch (e: Exception) {
                SyncLog.e(TAG, "$calLogName: /events/ids fetch failed: ${e.message}")
                return null
            }
            if (!resp.isSuccessful) {
                SyncLog.e(TAG, "$calLogName: /events/ids fetch HTTP ${resp.code()}${resp.protonErrorSuffix()}")
                return null
            }
            @Suppress("UNCHECKED_CAST")
            val pageIds = resp.body()?.get("IDs") as? List<String> ?: emptyList()
            if (pageIds.isEmpty()) break
            allIds.addAll(pageIds)
            if (pageIds.size < 100) break
            afterId = pageIds.last()
        }
        return allIds
    }

    /**
     * Map a Proton calendar Type to the CalendarContract access level. Subscribed (Type=1)
     * and holiday (Type=2) calendars are read-only on Proton — every edit is rejected with
     * code=2011 and reverted on the next sync. CAL_ACCESS_READ makes Samsung/Google
     * Calendar gray out editing up-front instead of letting the user make changes that
     * silently bounce. (View-only *shared* Type=0 calendars can still 2011 — the recovery
     * handler in reconcileDeletedEvents stays the authority for those.)
     */
    private fun accessLevelFor(calendarType: Int, memberPermissions: Int? = null): Int = when {
        calendarType != 0 -> CalendarContract.Calendars.CAL_ACCESS_READ
        // A Type-0 calendar SHARED with the user view-only accepts no writes either. Proton answers
        // such an upload with 400 Code 2026, and with the calendar presented as writable the phone's
        // calendar app happily lets the user create an event that then retries for ever. Seen in the
        // field: one event rejected on every sync, with no way for the user to see why.
        //
        // Only DOWNGRADE on positive evidence. A null permission means the field was absent or the
        // member list was empty, and guessing read-only there would lock somebody out of their own
        // calendar - worse than the bug being fixed.
        !writableByPermissions(memberPermissions) -> CalendarContract.Calendars.CAL_ACCESS_READ
        else -> CalendarContract.Calendars.CAL_ACCESS_OWNER
    }


    /**
     * A new calendar row. [isPrimary] is this run's primary-calendar decision for it (PrimaryCalendarChooser), false
     * while the decision is unknown: the column always gets an explicit 1 or 0, never NULL, because the provider reads
     * a NULL as `ownerAccount = account_name` and could make a shared calendar look primary.
     */
    private fun insertLocalCalendar(
        provider: ContentProviderClient,
        account: Account,
        displayName: String,
        color: Int,
        ownerEmail: String,
        calendarType: Int,
        memberPermissions: Int?,
        isPrimary: Boolean,
    ): Long? {
        val values = ContentValues().apply {
            put(CalendarContract.Calendars.ACCOUNT_NAME, account.name)
            put(CalendarContract.Calendars.ACCOUNT_TYPE, account.type)
            put(CalendarContract.Calendars.NAME, displayName)
            put(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, displayName)
            put(CalendarContract.Calendars.CALENDAR_COLOR, color)
            put(CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL, accessLevelFor(calendarType, memberPermissions))
            // OWNER_ACCOUNT MUST be the user's email, not the (possibly aliased) account.name
            // — Samsung/Google Calendar auto-fill new events' ATTENDEE_EMAIL from this field
            // when the user marks themselves as a participant. If we wrote the alias here,
            // Proton's `/mail/v4/messages/{id}` send would later reject the invite with
            // code=2001 "Invalid package address" because the attendee row carries a non-email
            // identifier.
            put(CalendarContract.Calendars.OWNER_ACCOUNT, ownerEmail)
            put(CalendarContract.Calendars.VISIBLE, 1)
            put(CalendarContract.Calendars.SYNC_EVENTS, 1)
            put(CalendarContract.Calendars.CALENDAR_TIME_ZONE, java.util.TimeZone.getDefault().id)
            // Allow both visual (METHOD_ALERT) and email (METHOD_EMAIL) reminders so the
            // Android picker shows "Notification / E-Mail" like Google Calendar does.
            // Proton's API supports both via the Notifications field's Type=0/1 enum.
            put(CalendarContract.Calendars.ALLOWED_REMINDERS,
                "${CalendarContract.Reminders.METHOD_DEFAULT},${CalendarContract.Reminders.METHOD_ALERT},${CalendarContract.Reminders.METHOD_EMAIL}")
            put(CalendarContract.Calendars.ALLOWED_AVAILABILITY, "${CalendarContract.Events.AVAILABILITY_BUSY},${CalendarContract.Events.AVAILABILITY_FREE}")
            put(CalendarContract.Calendars.ALLOWED_ATTENDEE_TYPES, "${CalendarContract.Attendees.TYPE_NONE},${CalendarContract.Attendees.TYPE_REQUIRED},${CalendarContract.Attendees.TYPE_OPTIONAL}")
            put(CalendarContract.Calendars.IS_PRIMARY, if (isPrimary) 1 else 0)
            put(CalendarContract.Calendars.CAN_MODIFY_TIME_ZONE, 1)
            put(CalendarContract.Calendars.CAN_ORGANIZER_RESPOND, 1)
            put(CalendarContract.Calendars.MAX_REMINDERS, 5)
        }

        val uri = provider.insert(
            SyncUtils.asCallerSyncAdapter(CalendarContract.Calendars.CONTENT_URI, account),
            values
        )
        return uri?.let { ContentUris.parseId(it) }
    }

    /**
     * An existing calendar row, rewritten on every sync. [isPrimary] is this run's primary-calendar decision for it
     * (PrimaryCalendarRun): true or false writes 1 or 0, null (the decision is unknown for a calendar that could be the
     * default, or the row is not one this account's read found) leaves the stored value alone, so a failed settings
     * read never moves or clears the flag. NULL is never written (see insertLocalCalendar). [clearKeptMarker]: the row
     * was kept for this calendar after its removal on Proton (markKeptCalendarRow) and is mapped again now. [label]: the
     * row keeps its own name and colour where this run could not read the calendar's (CalendarRowLabel), so a failed read
     * never renames it to a placeholder.
     */
    private fun updateLocalCalendar(
        provider: ContentProviderClient,
        account: Account,
        androidCalId: Long,
        displayName: String,
        color: Int,
        ownerEmail: String,
        calendarType: Int,
        memberPermissions: Int?,
        isPrimary: Boolean?,
        clearKeptMarker: Boolean = false,
        label: CalendarRowLabel.Label,
    ) {
        val values = ContentValues().apply {
            if (!label.keepRowName) put(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, displayName)
            if (!label.keepRowColor) put(CalendarContract.Calendars.CALENDAR_COLOR, color)
            // Heal legacy calendars whose OWNER_ACCOUNT was set to the alias (account.name)
            // before the v1.3.103 fix. See comment in insertLocalCalendar above.
            put(CalendarContract.Calendars.OWNER_ACCOUNT, ownerEmail)
            // Also heals calendars created before subscribed/holiday calendars were
            // marked read-only (see accessLevelFor above).
            put(CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL, accessLevelFor(calendarType, memberPermissions))
            put(CalendarContract.Calendars.CALENDAR_TIME_ZONE, java.util.TimeZone.getDefault().id)
            // Allow both visual (METHOD_ALERT) and email (METHOD_EMAIL) reminders so the
            // Android picker shows "Notification / E-Mail" like Google Calendar does.
            // Proton's API supports both via the Notifications field's Type=0/1 enum.
            put(CalendarContract.Calendars.ALLOWED_REMINDERS,
                "${CalendarContract.Reminders.METHOD_DEFAULT},${CalendarContract.Reminders.METHOD_ALERT},${CalendarContract.Reminders.METHOD_EMAIL}")
            put(CalendarContract.Calendars.ALLOWED_AVAILABILITY, "${CalendarContract.Events.AVAILABILITY_BUSY},${CalendarContract.Events.AVAILABILITY_FREE}")
            put(CalendarContract.Calendars.ALLOWED_ATTENDEE_TYPES, "${CalendarContract.Attendees.TYPE_NONE},${CalendarContract.Attendees.TYPE_REQUIRED},${CalendarContract.Attendees.TYPE_OPTIONAL}")
            if (isPrimary != null) put(CalendarContract.Calendars.IS_PRIMARY, if (isPrimary) 1 else 0)
            put(CalendarContract.Calendars.CAN_MODIFY_TIME_ZONE, 1)
            put(CalendarContract.Calendars.CAN_ORGANIZER_RESPOND, 1)
            put(CalendarContract.Calendars.MAX_REMINDERS, 5)
            if (clearKeptMarker) putNull(CalendarContract.Calendars.CAL_SYNC1)
        }
        provider.update(
            ContentUris.withAppendedId(
                SyncUtils.asCallerSyncAdapter(CalendarContract.Calendars.CONTENT_URI, account),
                androidCalId
            ),
            values, null, null
        )
    }

    /**
     * The name and colour this run records for row [androidCalId], which kept its own where [label] says so
     * (updateLocalCalendar): the row's current ones, else what its mapping [stored], else [displayName] and [color]
     * (CalendarRowLabel.keptName). Off the suspend function that calls it, for the ART limits.
     */
    private fun keptRowLabel(
        provider: ContentProviderClient,
        account: Account,
        androidCalId: Long,
        protonCalendarId: String,
        label: CalendarRowLabel.Label,
        stored: CalendarSyncEntity?,
        displayName: String,
        color: Int,
    ): Pair<String, Int> {
        var currentName: String? = null
        var currentColor: Int? = null
        try {
            provider.query(
                ContentUris.withAppendedId(SyncUtils.asCallerSyncAdapter(CalendarContract.Calendars.CONTENT_URI, account), androidCalId),
                arrayOf(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, CalendarContract.Calendars.CALENDAR_COLOR),
                null, null, null
            )?.use { c ->
                if (c.moveToFirst()) {
                    if (!c.isNull(0)) currentName = c.getString(0)
                    if (!c.isNull(1)) currentColor = c.getInt(1)
                }
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not read calendar row $androidCalId: ${e.message}")
        }
        val name = if (label.keepRowName) CalendarRowLabel.keptName(currentName, stored?.displayName, displayName) else displayName
        val kept = if (label.keepRowColor) CalendarRowLabel.keptColor(currentColor, stored?.color, color) else color
        SyncLog.i(TAG, "Calendar ${protonCalendarId.take(8)}${me.proton.sync.LogNames.named(name)} keeps its name" +
            (if (label.keepRowColor) " and colour" else "") + " on this phone: Proton's could not be read this run")
        return name to kept
    }

    /**
     * prepareCalendarJob's line for a calendar that takes an existing row ([reusedCalId]) instead of a duplicate, [kept]
     * when it is the row kept on this phone since the calendar was removed on Proton. The calendar by its id, its name only
     * with Verbose logging (LogNames; 2.2.10, review finding F4 of B-117). Off the suspend function, for the ART limits.
     */
    private fun logReusedRow(calInfo: CalendarInfo, displayName: String, reusedCalId: Long, kept: Boolean) {
        SyncLog.i(TAG, "Reusing existing calendar row $reusedCalId for " +
            "${me.proton.sync.LogNames.calendarWithId(calInfo.id.take(8), displayName)} instead of creating duplicate" +
            if (kept) ": kept on this phone since it was removed on Proton, and back now" else "")
    }

    /**
     * prepareCalendarJob's line for a calendar deleted and created again on Proton ([oldId] to [newId]) whose [moved] event
     * mappings were re-keyed. Its name only with Verbose logging (LogNames; 2.2.10, review finding F4 of B-117). Off the
     * suspend function, for the ART limits.
     */
    private fun logRekeyed(oldId: String, newId: String, displayName: String, moved: Int) {
        SyncLog.w(TAG, "Calendar ${oldId.take(8)}…→${newId.take(8)}…${me.proton.sync.LogNames.named(displayName)} was " +
            "deleted+recreated on Proton; re-keyed $moved event mapping(s) so they go through the deletion prompt instead " +
            "of a silent wipe")
    }

    /** A mapped calendar as the deletion pass's lines name it: by its id, its name only with Verbose logging (LogNames). */
    private fun calendarLogName(calMapping: CalendarSyncEntity): String =
        me.proton.sync.LogNames.calendarWithId(calMapping.protonCalendarId.take(8), calMapping.displayName)

    /**
     * The reason a calendar that could not be prepared gives its run (performCalendarSync, prepareCalendarJob), with the
     * network cause of [cause] after it when it has one (NetworkCause). The first reason a run records wins, so where
     * Proton refused the calendar's keys ([CalendarKeysFailure.Refused]) the reason with Proton's status goes first: it
     * picks the text the failure shows (the server error, too many requests), which "could not be opened" alone did not.
     * The calendar by the start of its id, as every recorded reason names it: the run's FAILED line carries the reason, and
     * a calendar's name reaches the log only with Verbose logging (LogNames; 2.2.10, review finding F4 of B-117).
     */
    private fun recordCalendarNotOpened(account: Account, calInfo: CalendarInfo, cause: Throwable?) {
        CalendarKeysFailure.refusedStatus(cause)?.let { status ->
            SyncUtils.recordSwallowedFailure("calendar", account.name, CalendarKeysFailure.reason(calInfo.id, status))
        }
        SyncUtils.recordSwallowedFailure(
            "calendar", account.name,
            "Calendar '${calInfo.id.take(8)}' could not be opened, so none of its events were downloaded",
            cause
        )
    }

    /**
     * Whether [calInfo] is skipped for this run because it has keys ([calKeys]) while none of the account's address keys
     * is loaded (AddressKeysMissing): no key of it can be unlocked then, and its events would be written without what was
     * encrypted in them. Logs and records the reason, with the cause of the failed read of the account's addresses where
     * there is one (SyncUtils.addressReadFailure), or, where the read succeeded, why no key loaded (me.proton.sync
     * .AddressKeysLocked: no active address key, or none this app can read), recorded first. The caller returns null,
     * which performCalendarSync counts as a failed run. Off the suspend function that calls it, for the ART limits.
     */
    private fun skippedForMissingAddressKeys(
        account: Account,
        calInfo: CalendarInfo,
        calKeys: List<CalendarKey>,
        displayName: String
    ): Boolean {
        if (!AddressKeysMissing.skipsCalendar(calKeys.isNotEmpty(), keyManager.hasAddressKeys(account.name))) return false
        val failure = SyncUtils.addressReadFailure(account.name)
        val read = SyncUtils.addressKeysRead(account.name)
        val why = failure?.httpCode?.let { "the account's addresses could not be read: HTTP $it" }
            ?: failure?.cause?.let { "the account's addresses could not be read: ${it.javaClass.simpleName}" }
            ?: read?.let { "the addresses were read: ${it.state}, ${it.activeKeys} active key(s)" }
            ?: "no address key unlocked"
        SyncLog.e(
            TAG,
            "Skipping calendar ${calInfo.id.take(8)}${me.proton.sync.LogNames.named(displayName)} for ${account.name} this run - " +
                "no address key is loaded ($why), so none of its keys can be unlocked and none of its events will download"
        )
        me.proton.sync.AddressKeysLocked.reason(calInfo.id, read)?.let { SyncUtils.recordSwallowedFailure("calendar", account.name, it) }
        SyncUtils.recordSwallowedFailure("calendar", account.name, AddressKeysMissing.reason(calInfo.id, failure?.httpCode), failure?.cause)
        return true
    }

    /**
     * The reason a calendar whose event listing failed gives its run (fetchEventsFlat, fetchEventsDense): Proton's HTTP
     * status [httpCode] where it answered, or the network cause of [cause] (EventListingFailure, NetworkCause), which
     * pick the text the failure shows. syncCalendarEvents counts the failure (countFailedEventListing). The first reason
     * a run records wins.
     */
    private fun recordEventListingFailed(account: Account, calInfo: CalendarInfo, httpCode: Int?, cause: Throwable?) =
        SyncUtils.recordSwallowedFailure("calendar", account.name, EventListingFailure.reason(calInfo.id, httpCode), cause)

    /**
     * A calendar whose event listing failed downloaded none of its events this run, so the run counts as failed: the
     * failure is shown with the reason recordEventListingFailed recorded, and Android retries the sync where it retries
     * failed syncs. Off the suspend function that calls it, for the ART limits.
     */
    private fun countFailedEventListing(syncResult: SyncResult) {
        synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ }
    }

    /**
     * This calendar's keys, or a throw.
     *
     * A failed fetch must never come back as an empty list. Both callers read an empty list as a fact about
     * the calendar, because an external one legitimately has no keys, so a swallowed HTTP failure let a
     * PERSONAL calendar sync with nothing to decrypt with and every event surfaced as [Encrypted Event].
     * The guard that exists for exactly this, "Skipping ENTIRE personal calendar", could never fire.
     *
     * Both callers already do the right thing with a throw: prepareCalendarJob skips the whole calendar for
     * the run, and prepareUploadContexts counts an IO error so the framework retries the sync. An empty list
     * from a 2xx still means what it always meant.
     *
     * The throw for Proton's answer carries its status (CalendarKeysFailure.Refused, an IOException with the same
     * message), for the reason a skipped calendar records (recordCalendarNotOpened).
     */
    private suspend fun fetchCalendarKeys(accountName: String, calendarId: String): List<CalendarKey> {
        val response = apiClient.getCalendarKeys(accountName, calendarId)
        if (!response.isSuccessful) {
            throw CalendarKeysFailure.Refused(
                response.code(), "keys fetch failed for calendar $calendarId: HTTP ${response.code()}${response.protonErrorSuffix()}"
            )
        }
        return response.body()?.keys ?: emptyList()
    }

    /** This calendar's passphrases, or a throw, for the same reason as [fetchCalendarKeys]. */
    private suspend fun fetchCalendarPassphrases(accountName: String, calendarId: String): List<CalendarPassphrase> {
        val response = apiClient.getCalendarPassphrase(accountName, calendarId)
        if (!response.isSuccessful) {
            val errorBody = response.errorBody()?.string() ?: "no body"
            throw CalendarKeysFailure.Refused(
                response.code(),
                "passphrase fetch failed for calendar $calendarId: HTTP ${response.code()}" + ProtonApiError.describe(errorBody)
            )
        }
        return response.body()?.getAllPassphrases() ?: emptyList()
    }

    /**
     * Collapse duplicate [CalendarContract.Attendees] rows on one event down to one row per
     * address, keeping the most decisive RSVP.
     *
     * An event we were invited to comes out of a fresh INSERT with the user's own address listed
     * TWICE: once from Proton's attendee list, and once fabricated by AOSP's `CalendarProvider2`,
     * which calls `createAttendeeEntry` for `OWNER_ACCOUNT` whenever the INSERT carries
     * `SELF_ATTENDEE_STATUS`. We cannot simply omit that column — it is the field calendar apps
     * read to decide whether to offer the RSVP buttons, and it is rejected outright on UPDATE, so
     * there is no way to set it afterwards. Cleaning up after the provider is the portable fix; how
     * the fabricated row is shaped varies by OEM, so matching on it directly would not travel.
     *
     * Two things went wrong with the duplicate: guest lists showed the user twice, and the RSVP
     * upload keyed its status map by address, so the stale twin decided the answer that got sent.
     * That second one is fixed at the call site too ([rsvpDecisiveness]); this removes the cause.
     */
    private fun dedupeAttendeeRows(
        provider: ContentProviderClient,
        account: Account,
        androidEventId: Long
    ) {
        try {
            // rowId -> (emailLower, status), in cursor order.
            val rows = ArrayList<Triple<Long, String, Int>>()
            provider.query(
                CalendarContract.Attendees.CONTENT_URI,
                arrayOf(
                    CalendarContract.Attendees._ID,
                    CalendarContract.Attendees.ATTENDEE_EMAIL,
                    CalendarContract.Attendees.ATTENDEE_STATUS
                ),
                "${CalendarContract.Attendees.EVENT_ID} = ?",
                arrayOf(androidEventId.toString()),
                null
            )?.use { c ->
                while (c.moveToNext()) {
                    val email = c.getString(1)?.lowercase()?.trim() ?: continue
                    rows.add(Triple(c.getLong(0), email, c.getInt(2)))
                }
            }
            if (rows.size < 2) return

            // Winner per address: most decisive status, ties broken by the earlier row so the one
            // we inserted from Proton's list survives ahead of the fabricated twin.
            val keep = HashMap<String, Long>()
            val best = HashMap<String, Int>()
            for ((rowId, email, status) in rows) {
                val prev = best[email]
                if (prev == null || rsvpDecisiveness(status) < rsvpDecisiveness(prev)) {
                    best[email] = status
                    keep[email] = rowId
                }
            }
            val doomed = rows.map { it.first }.filter { it !in keep.values }
            if (doomed.isEmpty()) return

            val uri = SyncUtils.asCallerSyncAdapter(CalendarContract.Attendees.CONTENT_URI, account)
            val ops = ArrayList<ContentProviderOperation>(doomed.size)
            for (rowId in doomed) {
                ops.add(
                    ContentProviderOperation.newDelete(uri)
                        .withSelection("${CalendarContract.Attendees._ID} = ?", arrayOf(rowId.toString()))
                        .build()
                )
            }
            provider.applyBatch(ops)
            SyncLog.d(TAG, "Removed ${doomed.size} duplicate attendee row(s) on event $androidEventId")
        } catch (e: Exception) {
            // Never fatal: a duplicate guest row is cosmetic next to losing the event.
            SyncLog.w(TAG, "Could not dedupe attendee rows on event $androidEventId: ${e.message}")
        }
    }

    /**
     * Rank an Android attendee status by how decisive an answer it is, lowest first:
     * ACCEPTED / DECLINED / TENTATIVE are real replies; INVITED and NONE are not.
     *
     * Used to pick between several local Attendees rows carrying the SAME address, which is the
     * normal case for an event we were invited to (see the call site).
     */
    private fun rsvpDecisiveness(status: Int): Int = when (status) {
        CalendarContract.Attendees.ATTENDEE_STATUS_ACCEPTED -> 0
        CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED -> 1
        CalendarContract.Attendees.ATTENDEE_STATUS_TENTATIVE -> 2
        CalendarContract.Attendees.ATTENDEE_STATUS_INVITED -> 3
        else -> 4
    }

    /**
     * Push this member's personal part (reminders + per-event colour) via the dedicated endpoint.
     *
     * Kept separate from the events/sync payload on purpose. A sync update carries the attendee
     * list, which a non-organiser is not allowed to touch, so on a shared calendar Proton rejects
     * the whole update with code 2011 and the member's own reminder or colour change dies with it.
     * This call has nothing to do with the attendee list, so it succeeds regardless. It runs AFTER
     * the sync update, whatever that update's outcome, because an update that carries no
     * Notifications resets this member's reminders to the calendar defaults (see the call site).
     * Since 2.2.10 an invitation's upload sends it too, after the answer, when the user changed them on
     * this phone (uploadAttendeeRsvp, InviteePersonalPart), and the body always carries Notifications,
     * null for the calendar's defaults, as Proton's clients send it (UpdateEventPersonalPartRequest.Json).
     *
     * Failures are logged and swallowed, and the result says whether Proton accepted the call: the
     * personal part is a nicety, and letting it abort the real event update would be a much worse
     * trade. Extracted as its own function deliberately: the upload code that calls it sits near
     * the Kotlin coroutine state-machine size limit, and inlining another suspend call there broke
     * codegen.
     */
    private suspend fun pushPersonalPart(
        account: Account,
        protonCalendarId: String,
        protonEventId: String,
        notifications: List<EventNotification>?,
        color: String?
    ): Boolean {
        return try {
            val response = apiClient.updateEventPersonalPart(
                accountName = account.name,
                calendarId = protonCalendarId,
                eventId = protonEventId,
                body = UpdateEventPersonalPartRequest(notifications = notifications, color = color)
            )
            if (response.isSuccessful) {
                // The endpoint echoes the stored event back, so report what Proton actually kept
                // rather than what we asked for. A 200 with the fields unchanged would otherwise
                // look like success.
                @Suppress("UNCHECKED_CAST")
                val stored = response.body()?.get("Event") as? Map<String, Any>
                // "defaults" for null and 0 for an empty list, which the log used to show alike (B-035, 2.2.10).
                val storedNotifications = if (stored?.containsKey("Notifications") == true) {
                    ClearedReminders.logForm(stored["Notifications"] as? List<*>)
                } else "?"
                val storedColor = stored?.get("Color") as? String
                SyncLog.d(
                    TAG,
                    "Personal part updated for $protonEventId (sent notifications=${ClearedReminders.logForm(notifications)} color=${color ?: "none"}; " +
                        "server now has notifications=$storedNotifications color=${storedColor ?: "none"})"
                )
                true
            } else {
                // Reading the error body for its Code and Error also closes it.
                SyncLog.w(TAG, "Personal part update failed for $protonEventId: HTTP ${response.code()}${response.protonErrorSuffix()}")
                false
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Personal part update failed for $protonEventId: ${e.message}")
            false
        }
    }

    /**
     * True when every local attendee row on this event is a provider-fabricated "phantom" and none
     * of them is a real participant, so the upload must send no attendee list at all.
     *
     * Requires BOTH signals, since either alone has a false positive:
     *  - `HAS_ATTENDEE_DATA = 0`, which we write from Proton's cleartext `Attendees[]` array, so it
     *    is Proton stating the event has no guests. Unknown (-1) counts as "leave it alone".
     *  - every row's address belongs to this user: one of their Proton addresses or the account name
     *    ([ownAddresses]). The calendar's OWNER_ACCOUNT, the address the provider fabricates these
     *    rows for, is our own member's on any calendar this app uploads to, so it is among them; a
     *    member that is not ours never counts, or a real guest at its address would be dropped.
     *    Keying on "lone attendee == OWNER_ACCOUNT" alone would delete a genuine sole guest who
     *    happens to use the owner address.
     */
    private fun isPhantomOnlyAttendeeList(
        provider: ContentProviderClient,
        account: Account,
        androidEventId: Long,
        attendeeEmails: List<String>
    ): Boolean {
        val selfAddresses = ownAddresses(keyManager.getAddressEmails(account.name), account.name)

        for (email in attendeeEmails) {
            if (email.lowercase() !in selfAddresses) return false
        }
        if (readHasAttendeeData(provider, androidEventId) != 0) return false

        SyncLog.i(
            TAG,
            "Dropping ${attendeeEmails.size} phantom attendee row(s) on event $androidEventId " +
                "(${attendeeEmails.joinToString()}): Proton reports no guests, so these are " +
                "provider-fabricated self entries, not participants"
        )
        return true
    }

    /**
     * Read `Events.HAS_ATTENDEE_DATA` for one event. On events that came from Proton this column is
     * written from the cleartext `Attendees[]` array, so 0 is Proton's own answer to "does this
     * event have guests". Returns -1 when it cannot be read, which the phantom guard treats as
     * "unknown" and therefore leaves the attendee rows alone.
     */
    private fun readHasAttendeeData(provider: ContentProviderClient, androidEventId: Long): Int {
        return try {
            provider.query(
                CalendarContract.Events.CONTENT_URI,
                arrayOf(CalendarContract.Events.HAS_ATTENDEE_DATA),
                "${CalendarContract.Events._ID} = ?",
                arrayOf(androidEventId.toString()),
                null
            )?.use { c -> if (c.moveToFirst()) c.getInt(0) else -1 } ?: -1
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not read HAS_ATTENDEE_DATA for event $androidEventId: ${e.message}")
            -1
        }
    }

    /**
     * Android event ids on this calendar with unsent local edits (`DIRTY = 1`), excluding rows the
     * user has deleted (those are handled by the deletion path). One query per calendar; the
     * per-event alternative would be a query per fetched event.
     *
     * The same query reads the rows deleted on this phone whose deletion has not gone up yet (`DELETED = 1`, whatever
     * their DIRTY), kept apart in [LocalEdits.deleted] (2.2.10, round 9): the download writes Proton's newer copy into them
     * without the event's times ([classifyLocalCollision], [writeFetchedEventRows]) and leaves an unchanged event's alone
     * ([finishUnchangedEvent]). As a set the result is the edited rows alone, as before; declared as one, so the suspend
     * functions that read it compile as before (the ART limits).
     *
     * Null when the provider could not be read. The collision check then carries on as before with an empty
     * set ("no collisions detected", deliberately NOT "everything might be dirty", which would hold the entire
     * calendar on one failure), but the re-time gate ([isRetimeDue]) re-applies nothing on such a run.
     */
    private fun readDirtyEventIds(provider: ContentProviderClient, androidCalendarId: Long): Set<Long>? {
        return try {
            val rows = ArrayList<Pair<Long, Boolean>>()
            val cursor = provider.query(
                CalendarContract.Events.CONTENT_URI,
                arrayOf(CalendarContract.Events._ID, CalendarContract.Events.DELETED),
                "${CalendarContract.Events.CALENDAR_ID} = ? AND (${CalendarContract.Events.DIRTY} = 1 OR ${CalendarContract.Events.DELETED} = 1)",
                arrayOf(androidCalendarId.toString()),
                null
            ) ?: return null
            cursor.use { c -> while (c.moveToNext()) rows.add(c.getLong(0) to (c.getLong(1) != 0L)) }
            LocalEdits.of(rows)
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not read dirty event ids for calendar $androidCalendarId: ${e.message}")
            null
        }
    }

    /**
     * Ask the user which side of a collision to keep. One notification per event, since the choice
     * is irreversible and a grouped "apply to all" is a poor way to make it.
     *
     * On a shared calendar the remote edit may be someone else's, in which case keeping the local
     * version replaces their work. The event part carries an `Author`, so we can name them rather
     * than guess.
     */
    private fun notifyEventConflict(
        account: Account,
        protonCalendarId: String,
        event: CalendarEventDetail,
        androidEventId: Long,
        provider: ContentProviderClient
    ) {
        val title = readEventTitle(provider, androidEventId)
        val remoteAuthor = event.sharedEvents.firstNotNullOfOrNull { it.author }
            ?: event.calendarEvents.firstNotNullOfOrNull { it.author }
        val authorIsSomeoneElse = remoteAuthor != null &&
            remoteAuthor.lowercase() !in keyManager.getAddressEmails(account.name) &&
            !remoteAuthor.equals(account.name, ignoreCase = true)
        SyncNotificationHelper.notifyEventConflict(
            context = context,
            accountName = account.name,
            protonCalendarId = protonCalendarId,
            protonEventId = event.id,
            androidEventId = androidEventId,
            eventTitle = title,
            otherEditor = if (authorIsSomeoneElse) remoteAuthor else null
        )
    }

    private fun readEventTitle(provider: ContentProviderClient, androidEventId: Long): String {
        return try {
            provider.query(
                CalendarContract.Events.CONTENT_URI,
                arrayOf(CalendarContract.Events.TITLE),
                "${CalendarContract.Events._ID} = ?",
                arrayOf(androidEventId.toString()),
                null
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: ""
        } catch (e: Exception) {
            ""
        }
    }

    /**
     * Android event ids that already have at least one reminder row. Reminders carry no calendar
     * id, so this reads the whole (small) table once rather than querying per event.
     *
     * Null when the table could not be read, never an empty set in its place. Empty reads as "no event
     * has reminders", and the backfill then rewrote the reminder rows of every unchanged event without
     * unsent edits that Proton gives reminders, on every calendar the run fetched. A null backfills
     * nothing this run ([needsReminderBackfill]); the next run that fetches the calendar catches up.
     */
    private fun readEventIdsWithReminders(provider: ContentProviderClient): Set<Long>? {
        return try {
            val ids = HashSet<Long>()
            val cursor = provider.query(
                CalendarContract.Reminders.CONTENT_URI,
                arrayOf(CalendarContract.Reminders.EVENT_ID),
                null, null, null
            )
            if (cursor == null) {
                SyncLog.w(TAG, "Could not read existing reminder rows (no cursor); no reminders are backfilled this run")
                return null
            }
            cursor.use { c -> while (c.moveToNext()) ids.add(c.getLong(0)) }
            ids
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not read existing reminder rows: ${e.message}; no reminders are backfilled this run")
            null
        }
    }

    /**
     * Give an already-synced event the reminders it should have.
     *
     * Needed because the per-event skip gate means an unchanged event is never rewritten, so the
     * ~96% of events that inherit the calendar defaults would otherwise never receive them: the
     * fix would only ever reach events that happen to change later. This backfills them once,
     * touching ONLY the reminder rows and never the event row itself.
     *
     * Deliberately conservative: the caller only reaches here for an unchanged event with no unsent
     * edits that its snapshot says has no reminder rows, and never when the snapshot could not be taken
     * ([needsReminderBackfill]). An event whose reminders the user deleted
     * uploads an explicit empty list, and the events feed was measured reporting `Notifications: null`
     * for it afterwards (see the note where the download calls this), which made [expected] the calendar's
     * defaults and added them back. Since 2.2.10 the mapping's mark of cleared reminders makes it none
     * there (ClearedReminders, B-035), so this is never reached for such an event.
     *
     * Nor over an edit made since that snapshot, minutes old in a large calendar (2.2.10, round 11): a reminder the user had
     * just added was deleted for the defaults, which the upload then sent. The batch looks at the row first
     * (CalendarRunNotes.noEditOf). Returns whether the reminders were written.
     */
    private fun backfillMissingReminders(
        provider: ContentProviderClient,
        account: Account,
        androidEventId: Long,
        expected: List<EventNotification>?
    ): Boolean {
        if (expected.isNullOrEmpty()) return false
        return try {
            val ops = ArrayList<ContentProviderOperation>()
            ops.add(CalendarRunNotes.noEditOf(account, androidEventId))
            // Clear first, so the back-fill is idempotent. The caller only reaches here when its
            // per-calendar "already has reminders" snapshot said this event had none, but that
            // snapshot is taken once per calendar per pass: a manual sync and the scheduled sync
            // that follows it can both read "none" before either writes, and the inserts then
            // stack up. Observed on hardware as two identical 15-minute reminders on one event.
            // Deleting first is a no-op in the normal case and collapses the race in the bad one.
            ops.add(
                ContentProviderOperation
                    .newDelete(SyncUtils.asCallerSyncAdapter(CalendarContract.Reminders.CONTENT_URI, account))
                    .withSelection("${CalendarContract.Reminders.EVENT_ID} = ?", arrayOf(androidEventId.toString()))
                    .build()
            )
            CalendarMapper.addReminderOpsForBackfill(ops, account, androidEventId, expected)
            if (ops.size > 2) provider.applyBatch(ops)
            ops.size > 2
        } catch (e: Exception) {
            if (e is OperationApplicationException && CalendarRunNotes.holdsEdit(provider, androidEventId) == true) {
                SyncLog.i(TAG, "Event $androidEventId was edited on the phone while this sync ran; its reminders are left as they are")
            } else {
                SyncLog.w(TAG, "Could not backfill reminders on event $androidEventId: ${e.message}")
            }
            false
        }
    }

    /**
     * A calendar's default reminders. Every event with no `Notifications` of its own inherits
     * these, which on a real account was nearly all events, so ignoring them means showing no
     * reminders where Proton's own UI shows them.
     *
     * A failed read is "not known" (settings null, with Proton's status or the exception), never "no defaults" (B-012,
     * 2.2.10): the download then leaves an inheriting event's reminder rows alone and the upload holds the calendar's new
     * and changed events (DefaultReminders). Not fatal to the sync: neither is worth losing the whole calendar over.
     */
    private suspend fun readCalendarSettings(accountName: String, protonCalendarId: String): CalendarSettingsRead {
        if (me.proton.sync.BuildConfig.DEBUG && PreferenceManager.getDefaultSharedPreferences(context)
                .getBoolean(SyncPreferences.debugCalendarSettingsFixtureKey(accountName), false)
        ) {
            // Debug builds only: the settings-fixture verb (EventCacheDebug).
            SyncLog.w(TAG, "Calendar settings for $protonCalendarId not asked: the debug fixture answers HTTP 503")
            return CalendarSettingsRead(null, httpCode = 503)
        }
        return try {
            val response = apiClient.getCalendarSettings(accountName, protonCalendarId)
            if (response.isSuccessful) {
                val settings = response.body()?.calendarSettings
                if (settings == null) SyncLog.w(TAG, "Calendar settings for $protonCalendarId came without CalendarSettings")
                CalendarSettingsRead(settings)
            } else {
                // Reading the error body for its Code and Error also closes it.
                SyncLog.w(TAG, "Could not read calendar settings for $protonCalendarId: HTTP ${response.code()}${response.protonErrorSuffix()}")
                CalendarSettingsRead(null, httpCode = response.code())
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            SyncLog.w(TAG, "Could not read calendar settings for $protonCalendarId: ${e.message}")
            CalendarSettingsRead(null, cause = e)
        }
    }

    /**
     * The defaults that apply to one event. Full-day and part-day have separate lists because their
     * triggers mean different things: part-day is typically "-PT15M" (before the start), full-day
     * "PT12H" (noon on the day, since the event starts at midnight).
     */
    private fun defaultNotificationsFor(settings: CalendarSettingsData?, isFullDay: Boolean): List<EventNotification>? {
        val list = if (isFullDay) settings?.defaultFullDayNotifications else settings?.defaultPartDayNotifications
        return list?.takeIf { it.isNotEmpty() }
    }

    /** Order-insensitive comparison of two reminder sets. */
    private fun sameNotifications(a: List<EventNotification>?, b: List<EventNotification>?): Boolean {
        val setA = a?.map { it.type to it.trigger.trim().uppercase() }?.toSet() ?: emptySet()
        val setB = b?.map { it.type to it.trigger.trim().uppercase() }?.toSet() ?: emptySet()
        return setA == setB
    }

    /**
     * Android's `Reminders.MINUTES` counts minutes BEFORE the event, so a positive value is a
     * negative ISO duration. A NEGATIVE value means after the start, which is how all-day reminders
     * are stored ("on the day at 12:00" is -720), and must become a POSITIVE duration.
     *
     * The old code hardcoded "-PT{minutes}M", which turned an all-day reminder into the malformed
     * "-PT-720M". Dormant until v1.6.25 started bringing Proton's all-day reminders down to the
     * device in the first place.
     */
    private fun minutesBeforeToTrigger(minutes: Int): String = when {
        minutes > 0 -> "-PT${minutes}M"
        minutes < 0 -> "PT${-minutes}M"
        else -> "PT0S"
    }

    private fun parseColor(hexColor: String): Int {
        return try {
            Color.parseColor(if (hexColor.startsWith("#")) hexColor else "#$hexColor")
        } catch (e: Exception) {
            Color.BLUE
        }
    }

    /**
     * WORKAROUND: Proton's CalendarModelEventID does NOT change when an attendee's
     * RSVP status changes (accept/decline/tentative). Neither the core event loop
     * (/core/v5/events) nor the calendar modelevents endpoint reports these changes.
     * The official Proton web calendar has the same limitation — it fetches full event
     * details on demand when displaying an event popover.
     *
     * This method re-fetches events that have attendees and updates their local
     * status if it changed on the server.
     */
    private suspend fun checkAttendeeStatusChanges(
        account: Account,
        provider: ContentProviderClient,
        calInfo: CalendarInfo,
        calLogName: String
    ) {
        // Find local events with attendees in this calendar
        val mappings = calendarEventSyncDao.getAllByCalendar(account.name, calInfo.id)
        if (mappings.isEmpty()) return

        // Query which local events have attendee data.
        //
        // DIRTY events are deliberately excluded. This poll exists to bring Proton's RSVP changes
        // DOWN, and it overwrites the local attendee status whenever the two differ — but it runs
        // in the download phase, BEFORE uploadDirtyEvents. On an event the user has just answered,
        // the local row is the newer truth and has not been sent yet, so polling it reverted the
        // user's accept/decline to Proton's stale value and the upload then dutifully pushed that
        // stale value back. The RSVP could never leave the device. Anything dirty is left alone;
        // the next poll picks it up once the upload has cleared the flag.
        val eventsWithAttendees = mutableListOf<CalendarEventSyncEntity>()
        for (mapping in mappings) {
            val androidId = mapping.androidEventId ?: continue
            try {
                val cursor = provider.query(
                    ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, androidId),
                    arrayOf(CalendarContract.Events.HAS_ATTENDEE_DATA, CalendarContract.Events.DIRTY),
                    null, null, null
                )
                cursor?.use { c ->
                    if (c.moveToFirst() && c.getInt(0) == 1 && c.getInt(1) == 0) {
                        eventsWithAttendees.add(mapping)
                    }
                }
            } catch (_: Exception) { /* Intentional: provider query failure for one event is non-fatal — skip and continue */ }
        }

        if (eventsWithAttendees.isEmpty()) return
        SyncLog.d(TAG, "$calLogName: checking attendee status for ${eventsWithAttendees.size} events")

        var updatedCount = 0
        for (mapping in eventsWithAttendees) {
            try {
                val resp = apiClient.getCalendarEvent(account.name, calInfo.id, mapping.protonEventId)
                if (!resp.isSuccessful) { resp.errorBody()?.close(); continue }
                val protonEvent = resp.body()?.event ?: continue
                updatedCount += pollGuestStatuses(provider, account, calInfo, mapping, protonEvent)
            } catch (e: Exception) {
                SyncLog.d(TAG, "Failed to check attendee status for event ${mapping.protonEventId}: ${e.message}")
            }
        }

        if (updatedCount > 0) {
            SyncLog.i(TAG, "$calLogName: updated $updatedCount attendee statuses")
        }
    }

    /**
     * One event of the optional guest-status check: its guests' answers on Proton, every page of them (allAttendeesOf,
     * 2.2.10, B-015), brought onto the phone's attendee rows that differ ([polledStatusChanges], which matches each row by
     * every token Proton may hold for it). Until 2.2.10 only the first page was read, so a guest past it never got their
     * answer, and a guest Proton web had tokenised by the canonical address never matched. Returns how many rows changed.
     * Logs row ids, never an address. Non-suspend: the page reads block, as allAttendeesOf's do everywhere.
     */
    private fun pollGuestStatuses(
        provider: ContentProviderClient,
        account: Account,
        calInfo: CalendarInfo,
        mapping: CalendarEventSyncEntity,
        protonEvent: CalendarEventDetail
    ): Int {
        val androidEventId = mapping.androidEventId ?: return 0
        val (attendees, _) = allAttendeesOf(account, calInfo.id, protonEvent) ?: return 0
        val statusByToken = attendees.associate { it.token.lowercase() to it.status }
        val rowIds = ArrayList<Long>()
        val emails = ArrayList<String>()
        val statuses = ArrayList<Int>()
        provider.query(
            CalendarContract.Attendees.CONTENT_URI,
            arrayOf(CalendarContract.Attendees._ID, CalendarContract.Attendees.ATTENDEE_EMAIL, CalendarContract.Attendees.ATTENDEE_STATUS),
            "${CalendarContract.Attendees.EVENT_ID} = ?",
            arrayOf(androidEventId.toString()),
            null
        )?.use { c ->
            while (c.moveToNext()) {
                val email = c.getString(1) ?: continue
                rowIds.add(c.getLong(0))
                emails.add(email)
                statuses.add(c.getInt(2))
            }
        } ?: return 0
        val uids = listOfNotNull(protonEvent.uid, mapping.cachedUid)
        val changes = polledStatusChanges(emails, statuses, statusByToken, uids)
        if (changes.isEmpty()) return 0
        // In one batch that looks at the event first (CalendarRunNotes.noEditOf, 2.2.10, round 11): the events were found
        // without unsent changes before the first of them was read from Proton, and an answer the user gave since was written
        // over with Proton's old one, which the upload then sent.
        val ops = arrayListOf(CalendarRunNotes.noEditOf(account, androidEventId))
        for ((index, status) in changes) {
            // NOTE: do NOT mirror this onto Events.SELF_ATTENDEE_STATUS here.
            // The CalendarProvider rejects that column on UPDATE
            // (IllegalArgumentException, see CalendarMapper.mapToAndroidOps), so
            // this threw on every RSVP change. The Attendees row updated here
            // is the supported route: the provider derives the event's
            // self-status from it.
            ops.add(
                ContentProviderOperation.newUpdate(
                    ContentUris.withAppendedId(SyncUtils.asCallerSyncAdapter(CalendarContract.Attendees.CONTENT_URI, account), rowIds[index])
                ).withValue(CalendarContract.Attendees.ATTENDEE_STATUS, status).build()
            )
        }
        try {
            provider.applyBatch(ops)
        } catch (e: OperationApplicationException) {
            SyncLog.i(TAG, "Event $androidEventId was changed on the phone meanwhile; its guests' answers from Proton wait for the next check")
            return 0
        }
        for ((index, status) in changes) {
            SyncLog.i(TAG, "Updated attendee row ${rowIds[index]} of event $androidEventId to status $status from Proton")
        }
        return changes.size
    }

    /**
     * Find an existing CalendarContract event row on [androidCalId] whose _SYNC_ID equals
     * [protonEventId], regardless of whether a Room mapping still points to it. Used to
     * re-adopt an orphan row (mapping lost / never written) instead of inserting a duplicate.
     * Returns the row _ID, or null if none. Never an exception row (ORIGINAL_SYNC_ID), so a reclaim
     * never latches onto one carrying the same id. A row deleted on this phone only where no live one carries
     * the id (2.2.10, round 9, with review finding R9CAL-REV-4): adopted, its mapping is what sends the deletion to
     * Proton, which must not follow from deleting one of two copies of an event.
     */
    private fun findLocalEventBySyncId(
        provider: ContentProviderClient,
        androidCalId: Long,
        protonEventId: String
    ): Long? = try {
        provider.query(
            CalendarContract.Events.CONTENT_URI,
            arrayOf(CalendarContract.Events._ID, CalendarContract.Events.DELETED, CalendarContract.Events.ORIGINAL_SYNC_ID),
            "${CalendarContract.Events.CALENDAR_ID} = ? AND ${CalendarContract.Events._SYNC_ID} = ?",
            arrayOf(androidCalId.toString(), protonEventId),
            null
        )?.use { c ->
            var live: Long? = null
            var deleted: Long? = null
            while (live == null && c.moveToNext()) {
                val id = c.getLong(0)
                val isException = !c.isNull(2) && c.getString(2).isNotEmpty()
                if (isException) continue // never reclaim an EXDATE/override child as the master
                if (c.isNull(1) || c.getInt(1) == 0) live = id else if (deleted == null) deleted = id
            }
            live ?: deleted
        }
    } catch (e: Exception) {
        SyncLog.w(TAG, "findLocalEventBySyncId failed for $protonEventId on calId=$androidCalId: ${e.message}")
        null
    }

    /**
     * Heal an install that already accumulated duplicate/orphan LOCAL rows before the
     * reclaim fix. LOCAL-ONLY: never calls Proton, only removes redundant CalendarContract
     * rows via the sync-adapter URI (hard delete, no tombstones). Two classes:
     *  (a) Visible duplicates — 2+ non-exception rows share the same _SYNC_ID. When at least
     *      one is the tracked (mapped) row, delete the untracked sibling(s); the tracked copy
     *      always survives. A group with NO mapped row is left alone (its mapping was merely
     *      lost — the download path re-adopts one via _SYNC_ID next fetch).
     *  (b) Stacked placeholders: the download's cancelled-occurrence placeholders of one occurrence (ORIGINAL_SYNC_ID,
     *      ORIGINAL_INSTANCE_TIME); one stays, unless another row of that occurrence hides it already, and no other row of
     *      it ever goes ([StackedPlaceholders], [sweepStackedPlaceholders]). Since 2.2.10 (the reviews of B-119 and of the
     *      guest's deletions): through 2.2.9 every cancelled row counted, so Proton's own cancelled single edit, a deletion
     *      made on this phone that had not gone up, or a guest's own exclusion could be the row that went.
     *  (c) Since 2.2.10, the download's cancelled-occurrence placeholders whose series is gone from the phone
     *      ([OrphanPlaceholders], [sweepOrphanPlaceholders]): left by series deleted before 2.1.0 purged them.
     * Locally-created, not-yet-synced rows (null _SYNC_ID, or DIRTY for a placeholder) are never touched.
     */
    private fun sweepDuplicateLocalRows(
        provider: ContentProviderClient,
        account: Account,
        androidCalId: Long,
        eventMappings: List<me.proton.sync.db.entities.CalendarEventSyncEntity>,
        calLogName: String
    ) {
        val mappedIds = eventMappings.mapNotNull { it.androidEventId }.toHashSet()
        val rows = ArrayList<OrphanPlaceholders.Row>()
        try {
            provider.query(
                CalendarContract.Events.CONTENT_URI,
                arrayOf(
                    CalendarContract.Events._ID,
                    CalendarContract.Events._SYNC_ID,
                    CalendarContract.Events.ORIGINAL_SYNC_ID,
                    CalendarContract.Events.ORIGINAL_INSTANCE_TIME,
                    CalendarContract.Events.STATUS,
                    CalendarContract.Events.ORIGINAL_ID,
                    CalendarContract.Events.DIRTY,
                    GuestExclusions.MARK_COLUMN
                ),
                "${CalendarContract.Events.CALENDAR_ID} = ?",
                arrayOf(androidCalId.toString()),
                null
            )?.use { c ->
                // By name: the projection is shared by the classes below, and a column added for one shifts nothing.
                val mark = c.getColumnIndexOrThrow(GuestExclusions.MARK_COLUMN)
                while (c.moveToNext()) {
                    rows.add(
                        OrphanPlaceholders.Row(
                            id = c.getLong(0), syncId = c.getString(1), originalSyncId = c.getString(2),
                            originalId = if (c.isNull(5)) null else c.getLong(5),
                            status = if (c.isNull(4)) -1 else c.getInt(4), dirty = !c.isNull(6) && c.getInt(6) != 0,
                            originalInstance = if (c.isNull(3)) null else c.getLong(3),
                            marked = c.getString(mark) == GuestExclusions.MARK
                        )
                    )
                }
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Duplicate sweep: query failed for $calLogName (calId=$androidCalId): ${e.message}")
            return
        }

        val toDelete = LinkedHashSet<Long>()

        // (a) visible duplicates: non-exception rows grouped by _SYNC_ID
        rows.filter { it.originalSyncId.isNullOrEmpty() && !it.syncId.isNullOrEmpty() }
            .groupBy { it.syncId }
            .forEach { (_, group) ->
                if (group.size < 2) return@forEach
                if (group.any { it.id in mappedIds }) {
                    group.filter { it.id !in mappedIds }.forEach { toDelete.add(it.id) }
                }
            }

        // (b) stacked placeholders: one per occurrence at most, none beside a row that hides it already, and never any other
        // row (2.2.10: Proton's own cancelled single edit, a deletion not sent yet, a guest's own exclusion)
        val stacked = sweepStackedPlaceholders(provider, account, rows, mappedIds, toDelete, calLogName)

        // (c) placeholders whose series is gone from the phone (2.2.10); a guest's own exclusion stays while its series'
        // download is awaited (review findings CAL-DL-2 and R7-CALDL-REV-1)
        sweepOrphanPlaceholders(provider, account, rows, mappedIds, toDelete + stacked, seriesAwaited(account, eventMappings, rows), calLogName)

        if (toDelete.isEmpty()) return
        SyncLog.i(TAG, "Duplicate sweep: $calLogName has ${rows.size} local rows, ${mappedIds.size} tracked; removing ${toDelete.size} redundant duplicate row(s) (tracked copies kept)")
        val eventsUri = SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account)
        var removed = 0
        for (id in toDelete) {
            try {
                removed += provider.delete(ContentUris.withAppendedId(eventsUri, id), null, null)
            } catch (e: Exception) {
                SyncLog.w(TAG, "Duplicate sweep: failed to delete row $id: ${e.message}")
            }
        }
        SyncLog.i(TAG, "Duplicate sweep: removed $removed redundant row(s) from $calLogName")
    }

    /**
     * Class (b) of [sweepDuplicateLocalRows] (2.2.10, the reviews of B-119 and of the guest's deletions): the placeholders
     * [StackedPlaceholders.pick] finds among [rows] ([mappedIds]: the calendar's mapped rows), deleted as the sync adapter
     * with the placeholder's conditions in the selection ([StackedPlaceholders.DELETE_SELECTION]), so a row the user, the
     * upload or the download changed meanwhile stays. [alreadyGoing]: the rows class (a) deletes, left to it. Returns the
     * rows picked, which class (c) leaves alone. Logs ids and counts only. Never throws.
     */
    private fun sweepStackedPlaceholders(
        provider: ContentProviderClient,
        account: Account,
        rows: List<OrphanPlaceholders.Row>,
        mappedIds: Set<Long>,
        alreadyGoing: Set<Long>,
        calLogName: String
    ): Set<Long> {
        val picked = StackedPlaceholders.pick(rows, mappedIds).filterTo(LinkedHashSet()) { it !in alreadyGoing }
        if (picked.isEmpty()) return picked
        val uri = SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account)
        var removed = 0
        for (id in picked) {
            try {
                removed += provider.delete(uri, StackedPlaceholders.DELETE_SELECTION, arrayOf(id.toString()))
            } catch (e: Exception) {
                SyncLog.w(TAG, "Duplicate sweep: failed to delete stacked placeholder $id: ${e.message}")
            }
        }
        SyncLog.i(TAG, "Duplicate sweep: removed $removed of ${picked.size} cancelled-occurrence placeholder(s) stacked on " +
            "another row of their occurrence in $calLogName")
        return picked
    }

    /**
     * The Proton ids of the series of [eventMappings]' calendar whose download is awaited, for [sweepOrphanPlaceholders]: a
     * guest's own exclusion of one of them is no placeholder of a series gone (review finding CAL-DL-2). They are the
     * series whose exclusions the bulk-deletion restore kept while it downloads them again (AwaitedSeries), until the
     * download writes them or a whole listing no longer has them, whatever keeps them off the phone meanwhile (review
     * finding R7-CALDL-REV-1: through it only the counts below kept a series waiting, and a GET that failed for a passing
     * reason, an event that does not decrypt, defaults that could not be read or a listing that failed count none); the
     * events the calendar still maps, whose row may be lost while the mapping waits for the deletion pass or for the
     * bulk-deletion question (a series whose row a provider lost: its exclusions stay for "Keep on Proton", and go once a
     * deletion took the mapping); and the events Proton still lists whose download counted a failure
     * (EventDownloadFailures' counts). The record and the counts are saved as each calendar's download ends. A record of
     * the restore that cannot be read has every guest's own exclusion of [rows] wait (its series' id), as nothing then
     * tells which series the restore awaits.
     */
    private fun seriesAwaited(
        account: Account,
        eventMappings: List<CalendarEventSyncEntity>,
        rows: List<OrphanPlaceholders.Row>
    ): Set<String> {
        val calendarId = eventMappings.firstOrNull()?.protonCalendarId ?: return emptySet()
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val out = eventMappings.mapTo(HashSet()) { it.protonEventId }
        try {
            out.addAll(AwaitedSeries.of(prefs, account.name, calendarId))
        } catch (e: Exception) {
            SyncLog.w(TAG, "Duplicate sweep: the series awaited after a restore could not be read (${e.javaClass.simpleName}); " +
                "no guest's own exclusion goes this time")
            rows.filter { it.marked }.mapNotNullTo(out) { it.originalSyncId }
        }
        try {
            out.addAll(EventDownloadFailures.strikesOf(prefs, account.name, calendarId).keys)
        } catch (e: Exception) {
            SyncLog.w(TAG, "Duplicate sweep: the download counts could not be read: ${e.javaClass.simpleName}")
        }
        return out
    }

    /**
     * Class (c) of [sweepDuplicateLocalRows] (2.2.10): the placeholders [OrphanPlaceholders.pick] finds among [rows] whose
     * ORIGINAL_ID no row of any calendar holds either (a series moved to another calendar keeps them), deleted as the sync
     * adapter with the placeholder's conditions in the selection, so a row the user or the download changed meanwhile
     * stays. [mappedIds]: the calendar's mapped rows, never picked. [alreadyGoing]: the rows the other classes delete, left to
     * them. [waiting]: the calendar's series whose download is awaited, whose guest's own exclusions stay ([seriesAwaited]).
     * Logs ids and counts only. Never throws.
     */
    private fun sweepOrphanPlaceholders(
        provider: ContentProviderClient,
        account: Account,
        rows: List<OrphanPlaceholders.Row>,
        mappedIds: Set<Long>,
        alreadyGoing: Set<Long>,
        waiting: Set<String>,
        calLogName: String
    ) {
        val picked = OrphanPlaceholders.pick(rows, waiting, mappedIds).filter { it !in alreadyGoing }
        if (picked.isEmpty()) return
        try {
            val byId = rows.associateBy { it.id }
            val originals = picked.mapNotNull { byId[it]?.originalId }.distinct()
            val existing = HashSet<Long>()
            for (chunk in originals.chunked(400)) {
                provider.query(
                    CalendarContract.Events.CONTENT_URI, arrayOf(CalendarContract.Events._ID),
                    "${CalendarContract.Events._ID} IN (${chunk.joinToString(",") { "?" }})",
                    chunk.map { it.toString() }.toTypedArray(), null
                )?.use { c -> while (c.moveToNext()) existing.add(c.getLong(0)) }
            }
            val orphans = picked.filter { id -> byId[id]?.originalId.let { it == null || it !in existing } }
            if (orphans.isEmpty()) return
            val uri = SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account)
            var removed = 0
            for (id in orphans) removed += provider.delete(uri, OrphanPlaceholders.DELETE_SELECTION, arrayOf(id.toString()))
            SyncLog.i(TAG, "Duplicate sweep: removed $removed of ${orphans.size} cancelled-occurrence placeholder(s) of series " +
                "gone from $calLogName")
        } catch (e: Exception) {
            SyncLog.w(TAG, "Duplicate sweep: placeholders of series gone from $calLogName not removed: ${e.message}")
        }
    }

    /**
     * DIAGNOSTIC ONLY (no mutation). Dumps the structure of a calendar's local rows so the
     * true duplicate mechanism is visible in a user's saved log: orphan re-inserts (two rows
     * with the same _SYNC_ID), recurring-master + un-linked RECURRENCE-ID override (an active
     * exception row whose parent master isn't present / isn't linked, which the OS then renders
     * ALONGSIDE the master's own occurrence = a visible duplicate), or stacked cancelled
     * exceptions. Titles never reach the log, not even hashed: rows with the same title share a
     * "title#n" number that means something only within this one dump. (A plain String.hashCode
     * was logged here before, and a word list recovers short titles such as "Dentist" from it.)
     * Output is capped.
     */
    private fun dumpDuplicateDiagnostics(
        provider: ContentProviderClient,
        androidCalId: Long,
        eventMappings: List<me.proton.sync.db.entities.CalendarEventSyncEntity>,
        calLogName: String
    ) {
        val mappedIds = eventMappings.mapNotNull { it.androidEventId }.toHashSet()
        data class Row(
            val id: Long, val syncId: String?, val origSyncId: String?, val origInst: Long,
            val status: Int, val dtStart: Long, val hasRrule: Boolean, val titleKey: String
        ) {
            /** Without [titleKey], from which a short title is guessed back (see above; 2.2.10, B-117). */
            override fun toString(): String =
                "Row(id=$id, syncId=$syncId, origSyncId=$origSyncId, origInst=$origInst, status=$status, dtStart=$dtStart, " +
                    "hasRrule=$hasRrule)"
        }
        val rows = ArrayList<Row>()
        try {
            provider.query(
                CalendarContract.Events.CONTENT_URI,
                arrayOf(
                    CalendarContract.Events._ID, CalendarContract.Events._SYNC_ID,
                    CalendarContract.Events.ORIGINAL_SYNC_ID, CalendarContract.Events.ORIGINAL_INSTANCE_TIME,
                    CalendarContract.Events.STATUS, CalendarContract.Events.DTSTART,
                    CalendarContract.Events.RRULE, CalendarContract.Events.TITLE
                ),
                "${CalendarContract.Events.CALENDAR_ID} = ?", arrayOf(androidCalId.toString()), null
            )?.use { c ->
                while (c.moveToNext()) {
                    val title = c.getString(7) ?: ""
                    rows.add(
                        Row(
                            c.getLong(0), c.getString(1), c.getString(2),
                            if (c.isNull(3)) 0L else c.getLong(3),
                            if (c.isNull(4)) -1 else c.getInt(4),
                            if (c.isNull(5)) 0L else c.getLong(5),
                            !c.getString(6).isNullOrEmpty(),
                            "t${title.length}h${title.hashCode()}"
                        )
                    )
                }
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "DupDiag $calLogName: query failed: ${e.message}"); return
        }

        val syncIds = rows.mapNotNull { it.syncId }.toHashSet()
        val cancelled = rows.count { it.status == CalendarContract.Events.STATUS_CANCELED }
        val overrides = rows.count { !it.origSyncId.isNullOrEmpty() }
        val masters = rows.count { it.hasRrule }
        val unmapped = rows.count { it.id !in mappedIds }
        SyncLog.i(TAG, "DupDiag $calLogName: total=${rows.size} tracked=${mappedIds.size} unmapped=$unmapped cancelled=$cancelled masters(rrule)=$masters overrides(origSyncId)=$overrides")

        // (1) Override/exception rows — flag those whose parent master is absent (un-linkable)
        //     or that are ACTIVE (not cancelled), i.e. candidates to render as a visible dup.
        val titleNumbers = HashMap<String, Int>()
        fun titleLabel(key: String) = "title#" + titleNumbers.getOrPut(key) { titleNumbers.size + 1 }
        var shown = 0
        rows.filter { !it.origSyncId.isNullOrEmpty() }.forEach { r ->
            val masterPresent = r.origSyncId in syncIds
            if ((!masterPresent || r.status != CalendarContract.Events.STATUS_CANCELED) && shown++ < 25) {
                SyncLog.i(TAG, "DupDiag override id=${r.id} sync=${r.syncId?.take(8)} origSync=${r.origSyncId?.take(8)} masterPresent=$masterPresent status=${r.status} mapped=${r.id in mappedIds} ${titleLabel(r.titleKey)}")
            }
        }

        // (2) Visually-identical non-cancelled rows grouped by (titleKey, dtStart) = the dupes the user sees
        shown = 0
        rows.filter { it.status != CalendarContract.Events.STATUS_CANCELED }
            .groupBy { it.titleKey to it.dtStart }.filter { it.value.size > 1 }.forEach { (_, g) ->
                if (shown++ < 25) SyncLog.i(TAG, "DupDiag content-dup ${titleLabel(g.first().titleKey)} @${g.first().dtStart} x${g.size}: " +
                    g.joinToString("; ") { "id=${it.id} sync=${it.syncId?.take(8)} origSync=${it.origSyncId?.take(8)} rrule=${it.hasRrule} mapped=${it.id in mappedIds}" })
            }

        // (3) Same _SYNC_ID on >1 row (orphan re-inserts — what the sweep targets; expected empty here)
        shown = 0
        rows.filter { !it.syncId.isNullOrEmpty() }.groupBy { it.syncId }.filter { it.value.size > 1 }.forEach { (sid, g) ->
            if (shown++ < 15) SyncLog.i(TAG, "DupDiag same-syncId ${sid?.take(10)} x${g.size}: " +
                g.joinToString("; ") { "id=${it.id} mapped=${it.id in mappedIds} status=${it.status} origSync=${it.origSyncId != null} rrule=${it.hasRrule}" })
        }
    }

    /**
     * Detect events that were deleted locally by checking which sync mappings
     * no longer have a corresponding event in CalendarContract.
     * Delete those events on the Proton server. A suspiciously large set of deletions
     * is held for the user's confirmation instead (see BulkDeletionGuard), and one the user
     * confirmed stays confirmed until Proton takes it or it is given up (B-020, 2.2.10). One Proton
     * refuses for the third time is given up, and the event comes back with the next
     * sync (DeletionPassRefusals); so is one it rejects for the third time, or refuses on
     * a read-only calendar, and the rejected-events notice names each.
     */
    private suspend fun reconcileDeletedEvents(
        account: Account,
        provider: ContentProviderClient,
        syncResult: SyncResult
    ) {
        // Every deletion goes out through this account's own membership (ownMemberIdForWrites), found by the
        // addresses its keys were loaded for. With none loaded (the key preflight could not fetch them) no
        // membership can be found: skip the whole pass, and above all leave an approved bulk deletion alone,
        // so the next run, which reads the addresses again, carries it out instead of asking again.
        if (keyManager.getAddressEmails(account.name).isEmpty()) {
            SyncLog.w(TAG, "No addresses with keys loaded for this account: local deletions wait for the next sync")
            return
        }
        // An interrupted removal of older events (RangeTrimRunner) removes rows before their mappings: each mapping it
        // left would go to Proton as a deletion here. Everything waits until the next sync's first step finishes it.
        if (RangeTrimRunner.removalUnfinished(context, account.name)) {
            SyncLog.w(TAG, "An interrupted removal of older events is not finished yet: local deletions wait for the next sync")
            return
        }
        val allCalMappings = calendarSyncDao.getAllByAccount(account.name)

        // Bulk-deletion safety (see BulkDeletionGuard): the deletions the user confirmed via the notification are carried
        // out, and stay confirmed until Proton takes them or this pass gives them up (B-020, 2.2.10); any other
        // suspiciously large deletion is held for the confirm prompt instead of being deleted on Proton.
        val bulk = BulkDeletionGuard.startPass(context, account.name)

        for (calMapping in allCalMappings) {
            val eventMappings = calendarEventSyncDao.getAllByCalendar(account.name, calMapping.protonCalendarId)
            if (eventMappings.isEmpty()) continue

            // Batch query: get ALL existing Android event IDs for this calendar in one query
            val existingAndroidIds = mutableSetOf<Long>()
            val androidCalId = calMapping.androidCalendarId
            if (androidCalId != null) {
                try {
                    val cursor = provider.query(
                        CalendarContract.Events.CONTENT_URI,
                        arrayOf(CalendarContract.Events._ID),
                        "${CalendarContract.Events.CALENDAR_ID} = ?",
                        arrayOf(androidCalId.toString()),
                        null
                    )
                    cursor?.use { c ->
                        while (c.moveToNext()) existingAndroidIds.add(c.getLong(0))
                    }
                } catch (e: Exception) {
                    SyncLog.e(TAG, "Failed to query existing events for calendar $androidCalId", e)
                    // Its question and its confirmed deletions stay as they are until a pass can read it (B-020).
                    bulk.notRead(calMapping.protonCalendarId, eventMappings.map { it.protonEventId })
                    continue
                }
            }
            SyncLog.d(TAG, "reconcileDeletedEvents: ${eventMappings.size} mappings, ${existingAndroidIds.size} local events for ${calendarLogName(calMapping)}")

            // DIAGNOSTIC (v1.6.20): dump the row structure so the true duplicate mechanism
            // is visible in a user's log even when the calendar was "unchanged, skipping"
            // (which bypasses the per-event download logging). Titles never reach the log (see
            // dumpDuplicateDiagnostics).
            if (androidCalId != null) {
                dumpDuplicateDiagnostics(provider, androidCalId, eventMappings, calendarLogName(calMapping))
            }

            // Heal already-accumulated duplicate/orphan rows (LOCAL-only, never touches Proton).
            // A local count exceeding the mapping count is the duplicate signature.
            if (androidCalId != null && existingAndroidIds.size > eventMappings.size) {
                sweepDuplicateLocalRows(provider, account, androidCalId, eventMappings, calendarLogName(calMapping))
            }

            // Find mappings whose Android event no longer exists
            val deletedMappings = eventMappings.filter { mapping ->
                mapping.androidEventId != null && mapping.androidEventId !in existingAndroidIds
            }

            if (deletedMappings.isEmpty()) continue

            // A confirmed deletion goes without asking again; the others are held when they look like a bulk deletion.
            val toSend = planPassDeletions(bulk, calMapping, eventMappings, deletedMappings, existingAndroidIds) ?: continue

            SyncLog.i(TAG, "${toSend.size} events deleted locally, syncing deletions to Proton")

            // Get member ID once for all deletions in this calendar
            val calResponse = apiClient.getCalendars(account.name)
            val calInfo = calResponse.body()?.calendars?.firstOrNull { it.id == calMapping.protonCalendarId }
            // Our own membership. Another member's id is not ours to delete through, not even as a fallback.
            val memberId = ownMemberIdForWrites(account, calInfo)
            if (memberId == null) {
                SyncLog.e(TAG, "Could not find member ID for calendar ${calMapping.protonCalendarId}")
                // A failed read of the calendars, or no member on a loaded address, fails the run (CalendarWriteFailures).
                deletionsWithoutMember(account, syncResult, calResponse, calInfo)
                continue
            }

            for (mapping in toSend) {
                SyncLog.i(TAG, "Event ${mapping.protonEventId} deleted locally (Android ID ${mapping.androidEventId}), deleting on Proton")
                try {
                    val response = apiClient.syncCalendarEvents(
                        accountName = account.name,
                        calendarId = mapping.protonCalendarId,
                        body = CalendarEventSyncRequest(
                            memberId = memberId,
                            events = listOf(CalendarEventSyncOperation(id = mapping.protonEventId, deletionReason = 0))
                        )
                    )
                    // By the operation's own verdict, as in the upload's delete path (settleDeleteResponse).
                    val op = if (response.isSuccessful) firstSyncOpResult(response.body()) else null
                    val errorBody = if (op != null) null else (response.errorBody()?.string() ?: "no body")
                    val verdict = when {
                        op != null -> deleteOpVerdict(op.code, op.error)
                        response.code() == 400 && (hasErrorCode(errorBody!!, 2011) || hasErrorCode(errorBody, 2026)) ->
                            DeleteOpVerdict.REFUSED
                        else -> null
                    }
                    when (verdict) {
                        DeleteOpVerdict.DELETED, DeleteOpVerdict.ALREADY_GONE -> {
                            calendarEventSyncDao.deleteByProtonId(account.name, mapping.protonEventId)
                            clearDeleteRejectionStrikes(deleteStrikeKey(null, mapping.protonEventId))
                            forgetDeletionPassRefusals(account.name, mapping.protonEventId)
                            syncResult.stats.numDeletes++
                            SyncLog.i(TAG, "Successfully deleted event ${mapping.protonEventId} from Proton (opCode=${op?.code ?: "none"})")
                        }
                        DeleteOpVerdict.REFUSED -> {
                            // The row is already gone here: drop the mapping and let the next sync download it again.
                            // Named in the rejected-events notice, as every deletion the pass gives up (passDeletionGivenUp).
                            calendarEventSyncDao.deleteByProtonId(account.name, mapping.protonEventId)
                            resetCalendarCursor(account, mapping.protonCalendarId)
                            passDeletionGivenUp(account.name, mapping.protonEventId, deleteRefusalReason())
                            SyncLog.w(TAG, "Proton refuses deleting event ${mapping.protonEventId} (code=${op?.code ?: 400}); " +
                                "it comes back with the next sync")
                        }
                        DeleteOpVerdict.REJECTED -> {
                            // Three strikes, as the upload's delete path: an unknown rejection must not be re-sent for
                            // ever, and while the mapping stands the download's per-event skip keeps the event away
                            // from the phone as well. Counted by Proton id in DeletionPassRefusals: 2.1.0's
                            // delete_reject_count_ key was dropped by the stale-counter sweep at every sync start.
                            // Named with Proton's own error, as the upload's delete path names its third rejection.
                            if (passDeletionRejected(account.name, mapping.protonEventId, op ?: SyncOpResult(null, null))) {
                                calendarEventSyncDao.deleteByProtonId(account.name, mapping.protonEventId)
                                resetCalendarCursor(account, mapping.protonCalendarId)
                                passDeletionGivenUp(account.name, mapping.protonEventId, DeletionPassRefusals.rejectionReason(op))
                                SyncLog.w(TAG, "Giving up the delete of event ${mapping.protonEventId}; it comes back with the next sync")
                            }
                        }
                        null -> {
                            SyncLog.e(TAG, "Failed to delete event on Proton: HTTP ${response.code()}${ProtonApiError.describe(errorBody)}")
                            // Logged alone until 2.2.0, so the run reported success (CalendarWriteFailures). A refusal fails
                            // its first two syncs; the third gives the deletion up and the event comes back (DeletionPassRefusals).
                            if (reconcileDeletionFailed(account, syncResult, response.code(), mapping.protonEventId, ProtonApiError.parse(errorBody)?.first)) {
                                giveUpPassDeletion(account, mapping)
                            }
                        }
                    }
                } catch (e: Exception) {
                    SyncLog.e(TAG, "Network error deleting event ${mapping.protonEventId}", e)
                    // The mapping stays, so the deletion goes again at the next sync; the run now says so, with the cause.
                    syncResult.stats.numIoExceptions++
                    SyncUtils.recordSwallowedFailure("calendar", account.name, CalendarWriteFailures.DELETION_NOT_SENT, e)
                }
            }
        }

        // After the per-calendar pass: the confirm prompt for what is held now, or none, and the confirmed deletions
        // still pending stay confirmed (B-020).
        settleBulkDeletionQuestion(account, bulk)
    }

    /**
     * The bulk-deletion guard's plan for one calendar of the deletion pass ([reconcileDeletedEvents]; BulkDeletionGuard):
     * the mapped events whose rows are gone ([deletedMappings]) that go to Proton now, in their order, or null when none
     * does. A deletion the user confirmed goes without asking again (B-020, 2.2.10); the others are held for the question
     * when they look like a bulk deletion, as before. Only the mapped rows still on the phone count as local: an event that
     * exists only on the phone (held for the user's choice, kept there, not sent yet) must not switch the whole-calendar
     * rule off. Non-suspend, for the ART limits.
     */
    private fun planPassDeletions(
        bulk: BulkDeletionPass,
        calMapping: CalendarSyncEntity,
        eventMappings: List<CalendarEventSyncEntity>,
        deletedMappings: List<CalendarEventSyncEntity>,
        existingAndroidIds: Set<Long>
    ): List<CalendarEventSyncEntity>? {
        val present = BulkDeletionGuard.mappedRowsPresent(eventMappings.mapNotNull { it.androidEventId }, existingAndroidIds)
        val plan = bulk.plan(calMapping.protonCalendarId, deletedMappings.map { it.protonEventId }, present, eventMappings.size)
        val calendar = me.proton.sync.LogNames.calendar(calMapping.displayName, calMapping.protonCalendarId.take(8))
        if (plan.hold.isNotEmpty()) {
            SyncLog.w(TAG, "Suspicious bulk deletion HELD for $calendar: ${plan.hold.size}/${eventMappings.size} mapped events " +
                "missing locally (local=${existingAndroidIds.size}, mapped still on the phone=$present); " +
                "NOT deleting on Proton - awaiting user confirmation")
        }
        if (plan.confirmed > 0) {
            SyncLog.i(TAG, "${plan.confirmed} deletion(s) in $calendar confirmed with Delete on Proton: sent without asking again")
        }
        if (plan.send.isEmpty()) return null
        return deletedMappings.filter { it.protonEventId in plan.send }
    }

    /**
     * The end of the deletion pass ([reconcileDeletedEvents]): the bulk-deletion question (BulkDeletionGuard) is now about
     * what this pass held, and its prompt shows that count, or goes when nothing is held; until 2.2.9 it went only after
     * an approved pass, so a question whose rows had come back stayed up. The confirmed deletions this pass did not
     * settle, whose mappings are still there, stay confirmed (B-020, 2.2.10): until 2.2.9 the approval went at the end of
     * the pass whatever Proton answered, and a deletion it refused, or that could not be sent, was asked about again at
     * the next sync. Only the ids the pass may keep are looked up, so the query stays bounded.
     */
    private suspend fun settleBulkDeletionQuestion(account: Account, bulk: BulkDeletionPass) {
        val candidates = bulk.confirmedCandidates()
        val stillMapped = HashSet<String>()
        for (chunk in candidates.toList().chunked(400)) {
            calendarEventSyncDao.mappedRows(account.name, chunk).forEach { stillMapped.add(it.protonEventId) }
        }
        val held = BulkDeletionGuard.finishPass(context, account.name, bulk, stillMapped)
        // A "Keep on Proton" given while this pass ran answered the question: the next sync restores the calendars, and
        // no prompt asks again meanwhile (until 2.2.9 the pass posted it again).
        if (held > 0 && !BulkDeletionGuard.restoreRequested(context, account.name)) {
            SyncNotificationHelper.showBulkDeletionPrompt(context, account.name, held)
        } else {
            SyncNotificationHelper.cancelBulkDeletionPrompt(context, account.name)
        }
        val pending = BulkDeletionGuard.confirmedIds(context, account.name).size
        if (pending > 0) {
            SyncLog.i(TAG, "Bulk deletion: $pending confirmed deletion(s) of ${account.name} not taken by Proton yet; " +
                "sent again at the next sync without asking")
        }
    }

    /**
     * Subset of [CalendarEventDetail] that uploadModifiedEvent's UPDATE path needs.
     * Cached on [CalendarEventSyncEntity] so we can skip the per-event GET round-trip
     * (~230 ms) when re-uploading the same event.
     */
    private data class EventCacheFields(
        val sharedKeyPacket: String?,
        val dtStartLine: String?,
        val dtEndLine: String?,
        val rrule: String?,
        val uid: String?,
        val isOrganizer: Int?,
        // RECURRENCE-ID of a single-occurrence override (null for masters/standalone).
        // Persisted as cached_recurrence_id so the master-selection DB fallback can
        // exclude RANGE=THISANDFUTURE overrides (which also carry an RRULE).
        val recurrenceId: String?,
        // The ORGANIZER line of the signed part, unfolded: "" when it has none, null when there is no signed part.
        val organizerLine: String?,
        // The signed part's SEQUENCE, null when it has none: what an update counts from (UpdateCache.sequenceBase, 2.2.10).
        val sequence: Int? = null
    ) {
        /** The ORGANIZER line only as there or not (2.2.10, B-117): it holds the organiser's name and address. */
        override fun toString(): String =
            "EventCacheFields(sharedKeyPacket=$sharedKeyPacket, dtStartLine=$dtStartLine, dtEndLine=$dtEndLine, " +
                "rrule=$rrule, uid=$uid, isOrganizer=$isOrganizer, recurrenceId=$recurrenceId, " +
                "organizerLine=${SecretFields.shown(organizerLine)}, sequence=$sequence)"
    }

    /**
     * Extract the type-2 (cleartext signed) iCal lines we compare against for SEQUENCE
     * diffing, plus the SharedKeyPacket and isOrganizer flag. Only meaningful for
     * organizer-owned events; for events we were invited to (no SharedKeyPacket) the
     * upload path needs the full GET anyway.
     */
    private fun extractEventCacheFields(event: CalendarEventDetail): EventCacheFields {
        val type2Data = event.sharedEvents
            .filter { it.type == 2 }
            .joinToString("\n") { it.data.replace("\r\n ", "").replace("\r\n\t", "") }
        val structural = ICalUtils.type2StructuralLines(type2Data)
        // No trailing colon: RECURRENCE-ID can carry params (;TZID=, ;VALUE=DATE).
        // Matches the in-memory master pre-pass classifier in syncCalendarEvents.
        val recurrenceId = type2Data.lines().firstOrNull { it.startsWith("RECURRENCE-ID") }
            ?.replace("\r", "")?.trim()
        val organizerLine = if (type2Data.isBlank()) null else
            type2Data.lines().firstOrNull { it.startsWith("ORGANIZER", ignoreCase = true) }?.replace("\r", "")?.trim() ?: ""
        return EventCacheFields(
            sharedKeyPacket = event.sharedKeyPacket,
            dtStartLine = structural.dtStart,
            dtEndLine = structural.dtEnd,
            rrule = structural.rrule,
            uid = event.uid.takeIf { it.isNotBlank() },
            isOrganizer = event.isOrganizer,
            recurrenceId = recurrenceId,
            organizerLine = organizerLine,
            sequence = UpdateCache.signedSequence(type2Data)
        )
    }

    /** The five values the Proton-attendee rewrap either replaces together or leaves exactly as they were. */
    private class AttendeeRewrap(
        val addedProtonAttendees: List<ProtonAttendeeKeyPacket>?,
        val finalSharedKeyPacketB64: String,
        val finalDataPacketB64: String,
        val finalSessionKey: KeyManager.EventSessionKey?,
        val attendeesEventContent: List<EventPart>?
    )

    /** What the download must do about a local row that also changed. */
    private enum class LocalCollision {
        /** No two-sided edit: apply the server's version and let the dirty flag clear as usual. */
        APPLY_SERVER,
        /** Apply the server's shared fields but KEEP dirty, so the pending personal part still uploads. */
        PRESERVE_LOCAL_DIRTY,
        /**
         * The row was deleted on this phone and its deletion has not gone up yet (2.2.10, round 9): Proton's version goes
         * into the row and its mapping, without the event's times and reminders, for the deletion's cancellation
         * ([writeFetchedEventRows]). Never left for reminders not known this run ([leavesForUnknownDefaults]): it takes none.
         */
        APPLY_TO_DELETED,
        /**
         * Touch neither side and write nothing: held, keep-mine, a collision just raised, or what may be a new event of this
         * phone's own ([leftForItsCreate]).
         */
        SKIP_EVENT
    }

    /** What a create needs after its payload is built: the operation, and the three values read afterwards. */
    private class CreatePayload(
        val syncOp: CalendarEventSyncOperation,
        val overridePlan: GuestStatusPlan?,
        val finalSharedKeyPacketB64: String,
        val finalSessionKey: KeyManager.EventSessionKey?
    )

    /** What an update needs to know about the server's copy before it can build anything. */
    private class UpdateBaseline(
        val existingSharedKeyPacket: String?,
        val existingEvent: CalendarEventDetail?,
        val isOrganizerOnServer: Int,
        val authoritativeUid: String?,
        val serverDtStart: String?,
        val serverDtEnd: String?,
        val serverRrule: String?,
        /** Proton's ORGANIZER line ("" for none), from the cache or the GET; null when neither had it. */
        val serverOrganizerLine: String?,
        /** What Proton's stored parts hold that the update carries over (EventCarryOver, B-011); null when not known. */
        val carryOver: EventCarryOver.Lines? = null,
        /** Proton's SEQUENCE, from the GET; null when the cache stood in for it (UpdateCache.sequenceBase, 2.2.10). */
        val serverSequence: Int? = null,
        /**
         * Proton's RECURRENCE-ID line, from the GET; null when its copy has none or the cache stood in for it
         * ([settleRecurrenceId], 2.2.10, round 9).
         */
        val serverRecurrenceId: String? = null,
        /** Proton's clock at the GET, in seconds (its answer's Date); null without a GET or a Date ([answerTime], round 11). */
        val serverSeconds: Long? = null
    )

    /**
     * Per-calendar metadata captured once before the per-event upload loop.
     *
     * Each event upload needs the calendar's memberId (from /calendars), its keys,
     * and unlocked private keys held in KeyManager. Re-fetching these per event
     * costs three sequential HTTP round-trips (~400 ms) and dominates the upload
     * loop wall time. We snapshot them once per unique calendar, then reuse.
     */
    private data class CalendarUploadContext(
        val protonCalendarId: String,
        val calInfo: CalendarInfo,
        val memberId: String,
        /**
         * Needed so an upload can tell "inherits the calendar defaults" from "pinned reminders". Not known when the read
         * failed: the calendar's new and changed events then wait for the next sync (DefaultReminders, B-012).
         */
        val settingsRead: CalendarSettingsRead,
        /** The calendar's name on this phone (its mapping's), for log lines. */
        val displayName: String? = null,
        /** Whether this run counted the failure of holding the calendar's events for its unknown defaults: once a run. */
        val settingsHoldCounted: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false)
    ) {
        val calendarSettings: CalendarSettingsData? get() = settingsRead.settings

        /**
         * Never the calendar's name (2.2.10, B-117): the log names a calendar by its id, its name only with Verbose logging
         * (LogNames).
         */
        override fun toString(): String =
            "CalendarUploadContext(protonCalendarId=$protonCalendarId, calInfo=$calInfo, memberId=$memberId, " +
                "settingsRead=$settingsRead, displayName=${SecretFields.shown(displayName)}, " +
                "settingsHoldCounted=$settingsHoldCounted)"
    }

    /**
     * Build a [CalendarUploadContext] for the given Android calendar id by
     * resolving the Proton calendar, fetching the calendar entry (for memberId
     * and member email), then fetching keys + passphrases and unlocking each
     * key into KeyManager. Returns null when the calendar can't be prepared
     * (no mapping, no member of this account's own ([ownMemberIdForWrites]), or
     * network failure looking up keys). Its own read of the calendars failing, no
     * member on an address whose keys loaded, and no key unlocking also fail the run
     * (CalendarWriteFailures, [uploadContextFailed]): the rows wait as before, but the
     * run used to report success.
     */
    private suspend fun prepareCalendarUploadContext(
        account: Account,
        androidCalId: Long,
        syncResult: SyncResult
    ): CalendarUploadContext? {
        val calMapping = calendarSyncDao.getAllByAccount(account.name)
            .firstOrNull { it.androidCalendarId == androidCalId }
            ?: return null
        val protonCalendarId = calMapping.protonCalendarId

        val calResponse = apiClient.getCalendars(account.name)
        if (!calResponse.isSuccessful) {
            uploadContextFailed(account, syncResult, CalendarWriteFailures.calendarsNotReadForUpload(calResponse.code()))
            return null
        }
        val calInfo = calResponse.body()?.calendars?.firstOrNull { it.id == protonCalendarId }
            ?: return null
        val memberId = ownMemberIdForWrites(account, calInfo)
        if (memberId == null) {
            // Its reason is recorded where the member is looked for (reloadKeysForUnknownMembership).
            if (CalendarWriteFailures.countsMissingOwnMember(calInfo.members)) uploadContextFailed(account, syncResult, null)
            return null
        }

        val calKeys = fetchCalendarKeys(account.name, protonCalendarId)
        val calPassphrases = fetchCalendarPassphrases(account.name, protonCalendarId)
        var anyCalendarKeyUnlocked = false
        for (calKey in calKeys) {
            val passphrase = calPassphrases.firstOrNull { it.id == calKey.passphraseId } ?: continue
            for (mp in passphrase.memberPassphrases) {
                try {
                    keyManager.unlockCalendarKey(
                        accountName = account.name,
                        calendarId = protonCalendarId,
                        isPrimary = isPrimaryCalendarKey(calKey.flags),
                        encryptedPassphrase = mp.passphrase,
                        passphraseSignature = mp.signature,
                        armoredCalendarKey = calKey.privateKey
                    )
                    anyCalendarKeyUnlocked = true
                    break
                } catch (_: Exception) { /* Intentional: try next member passphrase — only one will match for the current address key */ }
            }
        }
        if (calKeys.isNotEmpty() && !anyCalendarKeyUnlocked) {
            // Every member passphrase failing is what a stale key ring looks like: the passphrase
            // is wrapped to the primary ADDRESS key, and Proton generates new address keys on a
            // live account (opting into post-quantum crypto does exactly that). Drop the cached
            // ring so the next sync re-reads the keys, instead of failing identically until the
            // TTL expires or the process dies.
            SyncLog.w(TAG, "No calendar key unlocked for $protonCalendarId; forcing a key refresh on the next sync")
            SyncUtils.invalidateKeyCache(account.name)
            // And refuse the context. Handing one back meant every create in this calendar failed to
            // encrypt, cleared its own dirty flag and was never retried: the event stayed on the phone,
            // never reached Proton, and the sync reported success. With no context the rows are skipped
            // with their dirty flag intact, so the next sync, which re-reads the keys because the cache
            // was just invalidated, uploads them.
            SyncUtils.recordSwallowedFailure(
                "calendar", account.name,
                "None of the keys for one calendar could be unlocked, so nothing was uploaded to it. This usually means the account's address keys changed; the next sync re-reads them."
            )
            // Counted too: recorded alone, the reason was thrown away by a run that reported success.
            uploadContextFailed(account, syncResult, null)
            return null
        }

        return CalendarUploadContext(
            protonCalendarId = protonCalendarId,
            calInfo = calInfo,
            memberId = memberId,
            settingsRead = readCalendarSettings(account.name, protonCalendarId),
            displayName = calMapping.displayName.takeIf { it.isNotEmpty() }
        )
    }

    /**
     * The memberId this account writes [calInfo] through: its own entry ([ownMember]), never simply the
     * first one. Null when the calendar is unknown, or when no entry is ours, which gets a line of its
     * own: the caller then sends nothing to this calendar, and its changes wait on the phone for a later
     * sync instead of going up under somebody else's membership. Non-suspend, so it adds no state to the
     * upload's coroutines.
     */
    private fun ownMemberIdForWrites(account: Account, calInfo: CalendarInfo?): String? {
        if (calInfo == null) return null
        val userAddresses = keyManager.getAddressEmails(account.name)
        val member = ownMember(calInfo.members, userAddresses)
        if (member == null) {
            SyncLog.w(TAG, "No member of calendar ${calInfo.id} is this account's " +
                "(${calInfo.members?.size ?: 0} member(s), ${userAddresses.size} address(es) with keys): " +
                "nothing is written to it this run, and never through another member")
            reloadKeysForUnknownMembership(account, calInfo)
        }
        return member?.id
    }

    /**
     * No member of [calInfo] is on an address whose keys loaded: what a key ring older than the account looks like, a
     * calendar on an address added since, or shared with one. Read the keys again at the next sync, as the "No calendar
     * key unlocked" path does, rather than wait out the key cache, and say why nothing went up. For the upload context
     * ([ownMemberIdForWrites]) and for new events held unasked in such a calendar ([applyNewEventHolds]), which never
     * reach the upload context. Nothing for a calendar without members.
     */
    private fun reloadKeysForUnknownMembership(account: Account, calInfo: CalendarInfo) {
        if (calInfo.members.isNullOrEmpty()) return
        SyncUtils.invalidateKeyCache(account.name)
        SyncUtils.recordSwallowedFailure(
            "calendar", account.name,
            "One calendar belongs to an address this app has not loaded yet, so nothing was uploaded to it. The next sync re-reads the account's addresses."
        )
    }

    /**
     * A calendar's upload context could not be prepared ([prepareCalendarUploadContext]): count the failure, and record
     * [reason] when the caller did not record one already (the first reason a run records wins). Its rows stay pending as
     * before; the run used to report success, so with Android's automatic sync off nothing told the user to tap Sync, and
     * the reason recorded was thrown away (CalendarWriteFailures). Off the suspend function that calls it, for the ART
     * limits.
     */
    private fun uploadContextFailed(account: Account, syncResult: SyncResult, reason: String?) {
        synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ }
        if (reason != null) SyncUtils.recordSwallowedFailure("calendar", account.name, reason)
    }

    /**
     * The deletion pass ([reconcileDeletedEvents]) found no member of the calendar of the account's own, so none of that
     * calendar's deletions went to Proton: a failure when its read of the calendars ([calResponse]) failed, with Proton's
     * status, or when the calendar has members none of which is on an address whose keys loaded (reason recorded by
     * [reloadKeysForUnknownMembership]). A calendar gone from a list read whole, or listed without members, fails nothing,
     * as before. The mappings stay, so the deletions go again at the next sync (CalendarWriteFailures). Non-suspend.
     */
    private fun deletionsWithoutMember(
        account: Account,
        syncResult: SyncResult,
        calResponse: retrofit2.Response<*>,
        calInfo: CalendarInfo?
    ) {
        if (!CalendarWriteFailures.missingMemberFails(calResponse.isSuccessful, calInfo)) return
        synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ }
        if (!calResponse.isSuccessful) {
            SyncUtils.recordSwallowedFailure("calendar", account.name, CalendarWriteFailures.calendarsNotReadForDeletions(calResponse.code()))
        }
    }

    /**
     * A deletion of the deletion pass ([reconcileDeletedEvents]) Proton answered with the failure [httpCode] (any but the
     * read-only calendar's 400, whose event comes back): counted, with the status, which picks the text shown, and the
     * mapping stays, so the deletion goes again at the next sync (CalendarWriteFailures). A refusal of the deletion itself
     * also counts a strike for [protonEventId] (DeletionPassRefusals): the third is not counted as a failure but returns
     * true, and the caller gives the deletion up ([giveUpPassDeletion]). An answer about the connection or the session
     * counts no strike and fails every run it comes in, a human verification ([protonCode] 9001 with a 422) too since
     * 2.2.10. Non-suspend.
     */
    private fun reconcileDeletionFailed(
        account: Account,
        syncResult: SyncResult,
        httpCode: Int,
        protonEventId: String,
        protonCode: Int?
    ): Boolean {
        val refusals = if (EventDeletionFailures.isRefusal(httpCode, protonCode)) {
            DeletionPassRefusals.recordRefusal(PreferenceManager.getDefaultSharedPreferences(context), account.name, protonEventId)
        } else 0
        if (DeletionPassRefusals.givesUp(httpCode, refusals, protonCode)) {
            SyncLog.w(TAG, "Proton refused the deletion of event $protonEventId $refusals times (HTTP $httpCode); giving it up, " +
                "it comes back with the next sync")
            return true
        }
        synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ }
        SyncUtils.recordSwallowedFailure("calendar", account.name, EventDeletionFailures.reason(httpCode))
        return false
    }

    /**
     * Give up a deletion of the deletion pass that Proton refused for the third time ([reconcileDeletionFailed]), the way
     * the pass gives up one it refused on a read-only calendar or rejected three times: the mapping goes and the
     * calendar's download cursor is reset, so the next sync downloads the event again as Proton has it (the
     * unchanged-skip and the per-event LastEditTime gate need a cursor and a mapping) and maps it to the row it writes.
     * Nothing is deleted, on the phone or on Proton. The cursor goes first: should the mapping's removal fail, the
     * deletion is sent again at the next sync and given up again, its strikes being kept until then. Then
     * [passDeletionGivenUp], with the refused deletion's text ([deleteRefusalReason]).
     */
    private suspend fun giveUpPassDeletion(account: Account, mapping: CalendarEventSyncEntity) {
        resetCalendarCursor(account, mapping.protonCalendarId)
        calendarEventSyncDao.deleteByProtonId(account.name, mapping.protonEventId)
        passDeletionGivenUp(account.name, mapping.protonEventId, deleteRefusalReason())
    }

    /**
     * One more rejection of a deletion of the deletion pass ([reconcileDeletedEvents]): Proton answered 200 and rejected
     * its operation (DeleteOpVerdict.REJECTED). Counted by Proton event id in DeletionPassRefusals, apart from the HTTP
     * refusals ([reconcileDeletionFailed]). 2.1.0 kept the count under delete_reject_count_<protonEventId>, which
     * [sweepStaleRetryCounters] drops at the start of every sync because it names no row: the third never came, and the
     * deletion was sent again at every sync, silently. A rejection fails no run, as before. True on the third: the caller
     * gives the deletion up as it always meant to (mapping, cursor), then [passDeletionGivenUp] with Proton's own error
     * (DeletionPassRefusals.rejectionReason). Should dropping the mapping fail, the count stays at three and the next
     * rejection gives the deletion up again. Non-suspend.
     */
    private fun passDeletionRejected(accountName: String, protonEventId: String, op: SyncOpResult): Boolean {
        val rejections = DeletionPassRefusals.recordRejection(
            PreferenceManager.getDefaultSharedPreferences(context), accountName, protonEventId
        )
        val givesUp = DeletionPassRefusals.rejectionGivesUp(rejections)
        SyncLog.e(TAG, "Delete of event $protonEventId rejected by Proton (code=${op.code} error='${ProtonApiError.clean(op.error)}') " +
            "- attempt $rejections/${DeletionPassRefusals.REJECTION_GIVE_UP_AT}, " + (if (givesUp) "giving it up" else "retrying next sync"))
        return givesUp
    }

    /**
     * After the deletion pass gave a deletion up: refused on a read-only calendar (its REFUSED branch), rejected for
     * the third time (its REJECTED branch, [passDeletionRejected]) or refused for the third time
     * ([giveUpPassDeletion]). Each dropped the mapping and reset the calendar's cursor first, so the event comes back
     * in all three. The deletion's strikes (both lists, DeletionPassRefusals) and any rejection strike 2.1.0 left go,
     * as its mapping did, and the user is told with the rejected-events notice (the next upload posts it at its end,
     * [postRejectedEvents], RejectedEventNotices), in a line that gives [reason], from the caller (owner, 2026-11-23).
     * The read-only refusal and the third refusal give the existing text ([deleteRefusalReason]: "this account cannot delete it on
     * Proton, so it comes back to this phone with the next sync"). The third rejection gives Proton's own error
     * (DeletionPassRefusals.rejectionReason), as the upload's delete path names its own third rejection
     * ([settleDeleteResponse]): a rejection may pass at a later attempt (DeleteOpVerdict.REJECTED), so it is not Proton
     * saying that this account cannot delete it. The row is gone and with it the title, so the event is named as an
     * untitled one ([rejectedEventTitle] of nothing): the app keeps no title of its own, and the row's id may belong to
     * another event by now. One line for each deletion given up, never merged: untitled, the lines of different events
     * read the same, and one line would tell of one event where several come back. Non-suspend.
     */
    private fun passDeletionGivenUp(accountName: String, protonEventId: String, reason: String) {
        forgetDeletionPassRefusals(accountName, protonEventId)
        clearDeleteRejectionStrikes(deleteStrikeKey(null, protonEventId))
        RejectedEventNotices.addPass(accountName, rejectedEventTitle("") to reason)
    }

    /** Forget the deletion pass's refusals of [protonEventId]: Proton took the deletion, or it was given up. Non-suspend. */
    private fun forgetDeletionPassRefusals(accountName: String, protonEventId: String) {
        DeletionPassRefusals.forget(PreferenceManager.getDefaultSharedPreferences(context), accountName, protonEventId)
    }

    /**
     * The deletion pass's refusals of events whose mapping is gone are dropped (DeletionPassRefusals): Proton deleted the
     * event, the pass gave it up or put it back, a calendar went, or a forced download cleared the mappings. Only the ids
     * counted are looked up, so the query stays bounded. Called first by [sweepStaleRetryCounters], at the start of a sync
     * and before the download maps an event again: a forced download maps it under the same Proton id, and an old count
     * must not cut its next deletion short.
     */
    private suspend fun pruneDeletionPassRefusals(account: Account) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val counted = DeletionPassRefusals.countedIds(prefs, account.name)
        if (counted.isEmpty()) return
        val mapped = HashSet<String>()
        for (chunk in counted.toList().chunked(400)) {
            calendarEventSyncDao.mappedRows(account.name, chunk).forEach { mapped.add(it.protonEventId) }
        }
        DeletionPassRefusals.retain(prefs, account.name) { it in mapped }
    }

    /**
     * Surface every event an upload or the deletion pass gave up on, waiting in [RejectedEventNotices], so the user knows
     * instead of them vanishing silently: each title with the server's reason, the pass's deletions first. Called at the end
     * of every upload, however it ends ([uploadDirtyEvents]'s finally, B-021, 2.2.10), and nowhere else. Non-suspend: it
     * runs in a cancelled coroutine too.
     */
    private fun postRejectedEvents(accountName: String) {
        val gaveUp = RejectedEventNotices.take(accountName)
        if (gaveUp.isEmpty()) return
        try {
            SyncNotificationHelper.notifyEventsRejected(context, accountName, gaveUp)
        } catch (e: Exception) {
            // Never in place of what ended the upload: this runs in its finally.
            SyncLog.w(TAG, "Could not post the rejected-events notice for ${gaveUp.size} event(s): ${e.message}")
        }
    }

    /**
     * The upload of a sync run ([uploadDirtyRows]), then the rejected-events notice of every line that waits, however the
     * upload ended (B-021, 2.2.10). The lines wait in [RejectedEventNotices] until a notice took them, and an upload never
     * opens them empty: a sync cancelled for a dropped connection, or a request that threw out of the upload, used to post
     * nothing, and the next upload dropped those lines, so the events given up were never named. Posting from the finally
     * also names a line an earlier upload could not post.
     */
    private suspend fun uploadDirtyEvents(
        account: Account,
        provider: ContentProviderClient,
        syncResult: SyncResult,
        /** This run's calendar list: which calendars someone else shared with this account (readDirtyRows' holds). */
        calendars: List<CalendarInfo>
    ) {
        try {
            // Events a calendar app saved in such a shape while the download ran: given their length before the upload
            // reads them, as the run's start gave it to those saved before (B-016's other side, 2.2.10). The upload's own
            // writes back (_SYNC_ID, UID, DIRTY = 0) would otherwise leave them none on the phone.
            convertSeriesLengths(account, provider, null, "before the upload")
            // Then single edits cancelled on the phone under 2.2.9 or earlier, handed to this upload once
            // (CancelledEditRepair): after the lengths, since the repair's own write as the sync adapter would strip a single
            // edit a calendar app saved with DURATION and no DTEND.
            runCancelledEditRepair(account, provider)
            uploadDirtyRows(account, provider, syncResult, calendars)
        } finally {
            postRejectedEvents(account.name)
        }
    }

    /**
     * Events a calendar app saved in a shape the provider's clean-up of a sync adapter's write leaves without a length (a
     * repeating event with an end time, DTEND, and no length, DURATION; a one-off event or a single edit with a length and
     * no end time), given their length as Android keeps it for their kind before this run's own writes reach them
     * (SeriesLengths; 2.2.10, the other side of B-016): every one of the account's calendars when [ids] is null (as the sync
     * starts and before the upload), else rows [ids] alone (the row an upload is about to read, [readEventRow]). The
     * account's pass also gives an event an earlier version's write already left with neither the length its mapping's time
     * record holds. A mapping's baselines whose row was written are kept in step, so an unchanged row does not look changed
     * to the collision check or to the upload's time record. [phase] names the moment in the log line, which gives counts
     * and row ids only.
     *
     * A failure is logged and changes nothing else: a row not written then loses its length at the provider's clean-up of
     * the next write, as before 2.2.10, and the next pass tries it again; the rows written keep theirs, and their baselines
     * follow them all the same (SeriesLengths.Pass). Returns the rows written. Non-suspend, so the upload's suspend
     * functions do not grow for it (the ART limits); the mappings are read and written through runBlocking, as the upload's
     * other non-suspend helpers do.
     */
    private fun convertSeriesLengths(
        account: Account,
        provider: ContentProviderClient,
        ids: Collection<Long>?,
        phase: String
    ): List<SeriesLengths.Converted> {
        val pass = try {
            runBlocking {
                if (ids == null) {
                    SeriesLengths.passCalendars(provider, account, calendarEventSyncDao, FullResyncCalendar.calendarIds(provider, account))
                } else SeriesLengths.passRows(provider, account, calendarEventSyncDao, ids)
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Event lengths of ${account.name} could not be kept as Android expects $phase " +
                "(${e.javaClass.simpleName}); the next pass tries again")
            return emptyList()
        }
        if (pass.eventful) {
            val line = "Event lengths of ${account.name} kept as Android expects $phase: ${pass.summary()}"
            if (pass.failure == null) SyncLog.i(TAG, line) else SyncLog.w(TAG, line)
        }
        return pass.written
    }

    /** The upload itself, for [uploadDirtyEvents]: every dirty or deleted row of the account's calendars, sent or held. */
    private suspend fun uploadDirtyRows(
        account: Account,
        provider: ContentProviderClient,
        syncResult: SyncResult,
        /** This run's calendar list: which calendars someone else shared with this account (readDirtyRows' holds). */
        calendars: List<CalendarInfo>
    ) {
        // A full re-sync's record, read here whatever started this run (B-092, 2.2.10). Remote to Local: the downloaded rows
        // the phone's provider marked as changed (Samsung's set DIRTY on the rows the download inserted, v1.4.17) are settled
        // instead of uploaded back to Proton, and everything else, the user's own edits and events made on the phone
        // included, goes up as in any sync. Through 2.2.9 the forced run cleared every downloaded row's mark, edits made
        // meanwhile too, and uploaded nothing, and a run without the flag uploaded every marked row again.
        val resync = FullResyncRuns.open(context, account.name, FullResyncRecord.TYPE_CALENDAR, TAG)
        if (resync != null && resync.remoteToLocal && !settleResyncDownloads(account, provider, syncResult, resync)) return
        val dirtyRows = readDirtyRows(
            account = account,
            provider = provider,
            calendars = calendars
        ) ?: return
        // Local to Remote: the rows still as its preparation stamped them go up as the re-sync's, with no invitation, update
        // or cancellation emails (they are reconciliation, not edits); a row created, changed or deleted since goes up with
        // the ordinary rules and their emails. Through 2.2.9 every row of the forced run went up without emails, edits made
        // meanwhile and new events too, and a run without the flag mailed guests about every prepared row.
        val resyncRows = resyncUploadRows(account, provider, syncResult, resync, dirtyRows) ?: return
        val calendarContexts = prepareUploadContexts(
            account = account,
            dirtyRows = dirtyRows,
            syncResult = syncResult
        )
        // This run's failures on the phone, counted once every upload is done (EventUploadRefusals.LocalFailures, 2.2.10).
        localUploadFailures[account.name] = EventUploadRefusals.LocalFailures()

        // One parent EXDATE upload per series per run, shared by all its cancelled occurrences.
        val parentExdateOutcomes = java.util.concurrent.ConcurrentHashMap<Long, UploadOutcome>()
        // Proton's own single edits a calendar app cancelled go first, each series' update before its edits' deletion
        // (2.2.10, the review of B-119); the rows they leave go on below.
        val rows = sendCancelledSingleEdits(
            account, provider, dirtyRows, calendarContexts, parentExdateOutcomes,
            { r -> resyncNoEmails(account, provider, resync, resyncRows, r, syncResult) }, syncResult
        )
        // Run uploads with bounded concurrency. 8-way was triggering Proton's
        // "Too many recent API requests" (HTTP 429) on bulk forced syncs — each event
        // makes 1–2 API calls, so 8 in flight ≈ 24 req/s into the rate limiter. 3 is
        // the empirical sweet spot: still ~3× faster than serial, no 429s observed.
        val uploadSemaphore = Semaphore(3)
        val parentExdateLocks = java.util.concurrent.ConcurrentHashMap<Long, Mutex>()
        val tombstoneCount = java.util.concurrent.atomic.AtomicInteger(0)
        // Counts every row that finished its DELETE/MODIFY/SKIP path so the ongoing
        // notification can show "uploading 50/600" progress. Bumped in a finally so
        // failures and skips still advance the bar.
        val processedCount = java.util.concurrent.atomic.AtomicInteger(0)
        val totalRows = rows.size
        // syncResult.stats fields are plain Longs; we use `syncResult.stats` itself as
        // the lock target so the same monitor is shared with stats++ inside
        // uploadModifiedEvent (called from this parallel block).
        coroutineScope { rows.map { row ->
            async(Dispatchers.IO) {
                uploadSemaphore.withPermit {
                    // Whether the row goes up as the re-sync's is asked again right before it is sent (B-092 review F1): the
                    // decision above was taken for every row at once, minutes before the last of them goes up.
                    val noEmails = { resyncNoEmails(account, provider, resync, resyncRows, row, syncResult) }
                    try {
                        if (row.deleted == 1) {
                            noEmails()?.let { quiet ->
                                uploadDeletedRow(
                                    account = account,
                                    provider = provider,
                                    row = row,
                                    calendarContexts = calendarContexts,
                                    parentExdateLocks = parentExdateLocks,
                                    suppressAttendeeEmails = quiet,
                                    syncResult = syncResult,
                                    tombstoneCount = tombstoneCount
                                )
                            }
                        } else {
                            uploadModifiedRow(
                                account = account,
                                provider = provider,
                                row = row,
                                calendarContexts = calendarContexts,
                                parentExdateLocks = parentExdateLocks,
                                parentExdateOutcomes = parentExdateOutcomes,
                                noEmails = noEmails,
                                syncResult = syncResult
                            )
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // One row must not take the run down with it. These are siblings in a
                        // coroutineScope, so anything thrown here cancelled every other upload in flight
                        // and the whole upload phase with them: a single unreadable row, or a database
                        // error on one deletion, discarded every other event's upload for that sync,
                        // reported as one failure. The row keeps its dirty flag and comes back next sync.
                        SyncLog.e(
                            TAG,
                            "Upload of event ${row.androidEventId} failed; the rest of this upload continues and the event tries again next sync",
                            e
                        )
                        synchronized(syncResult.stats) { syncResult.stats.numSkippedEntries++ }
                    } finally {
                        val n = processedCount.incrementAndGet()
                        if (n % 50 == 0 || n == totalRows) {
                            SyncNotificationHelper.updateProgress(
                                context, account.name, "calendar",
                                "uploading", n, totalRows
                            )
                        }
                    }
                }
            }
        }.awaitAll() }
        val finalTombstones = tombstoneCount.get()
        if (finalTombstones > 0) {
            SyncLog.i(TAG, "Cleaned up $finalTombstones unmapped tombstones total")
        }
        // The uploads that failed on this phone count now, by B-017's rule, before their notice is settled below (2.2.10).
        settleLocalUploadFailures(account, syncResult)
        // The refusal counts of deletions no longer pending go (EventDeletionFailures), and the lasting notice of the
        // deletions refused for good is settled from what is left.
        pruneEventDeletionRefusals(account.name, dirtyRows)
        noticeRefusedEventDeletions(account.name, provider)
        // And those of the creates and edits that did not reach Proton (EventUploadRefusals, 2.2.10).
        settleEventUploadRefusals(account.name, provider, dirtyRows)

        // Cancellations an earlier sync could not send. After this run's uploads, so a guest re-added in the
        // same run is already off the queue; ones queued just now wait for the next sync (their turn is later).
        // In every run since 2.2.10 (B-092): they are no part of a full re-sync, and the retry checks each guest list again.
        retryPendingCancellations(account, provider)
    }

    /**
     * The rows dirty when this run starts, while a Remote to Local full re-sync of the calendar is open (B-092, 2.2.10;
     * [resyncDirtyAtStart]): where the provider gives no MUTATORS, its settle clears only rows that became dirty during the
     * run. Null otherwise, and when they cannot be read.
     */
    private fun readResyncDirtyAtStart(account: Account, provider: ContentProviderClient): Set<Long>? =
        FullResyncRuns.open(context, account.name, FullResyncRecord.TYPE_CALENDAR, TAG)?.takeIf { it.remoteToLocal }
            ?.let { FullResyncCalendar.dirtyAtStart(provider, account) }

    /**
     * The Remote to Local settle of this run under [record] (FullResyncCalendar.settle), before the upload reads its rows:
     * the mappings' baselines of the dirty rows that carry a Proton id are read here. False when the rows could not be read:
     * the run then fails with the reason and uploads nothing, so no downloaded row goes back to Proton unjudged, and the
     * record stays for the next sync.
     */
    private suspend fun settleResyncDownloads(
        account: Account,
        provider: ContentProviderClient,
        syncResult: SyncResult,
        record: FullResyncRecord.Record
    ): Boolean {
        val read = try {
            FullResyncCalendar.candidates(provider, account)
        } catch (e: Exception) {
            return failResyncUpload(account, record, e, syncResult)
        }
        val baselines = HashMap<Long, String?>()
        for (chunk in read.rows.filter { it.protonId }.map { it.id }.chunked(400)) {
            for (m in calendarEventSyncDao.getByAndroidIds(account.name, chunk)) {
                val rowId = m.androidEventId ?: continue
                baselines[rowId] = m.sharedFingerprint.takeIf { read.mutatorsReadable || personalPartAsRecorded(provider, account, rowId, m) }
            }
        }
        FullResyncCalendar.settle(provider, account, record, read, baselines, context.packageName, resyncDirtyAtStart, TAG)
        return true
    }

    /**
     * For a provider that keeps no writers (MUTATORS), whether the rest of event row [rowId], which its shared baseline says
     * nothing of, is still what the download recorded ([mapping]): this member's reminders and colour (PersonalBaseline) and
     * an organiser's guests (GuestBaseline). Without the writers the Remote to Local settle told an edit made since the event
     * came down by the shared columns alone, and took the mark of one of those off (2.2.10, round 11). An invitation's own
     * answer is recorded nowhere, so its row is kept for the upload, which sends nothing when the answer is Proton's.
     * Non-suspend.
     */
    private fun personalPartAsRecorded(provider: ContentProviderClient, account: Account, rowId: Long, mapping: CalendarEventSyncEntity): Boolean {
        if (mapping.cachedIsOrganizer == 0) return false
        val personal = readPersonalState(provider, rowId)?.state ?: return false
        if (PersonalBaseline.remindersEdited(mapping.personalBaseline, personal) || PersonalBaseline.colorEdited(mapping.personalBaseline, personal)) {
            return false
        }
        return mapping.guestFingerprint == null || mapping.guestFingerprint == guestBaselineOf(provider, account.name, rowId)
    }

    /**
     * The rows of this upload that go up as a Local to Remote full re-sync's ([record], FullResyncCalendar.resyncUploads),
     * with one line of the counts; empty without such a record. Null when the rows could not be read: the run then fails
     * with the reason and uploads nothing this time.
     */
    private fun resyncUploadRows(
        account: Account,
        provider: ContentProviderClient,
        syncResult: SyncResult,
        record: FullResyncRecord.Record?,
        dirtyRows: List<DirtyRow>
    ): Set<Long>? {
        // What this upload takes, for the end of a Local to Remote record after a clean run ([resyncPreparedLeft]; review
        // finding RV-1 of the round-2 merge): never a row held back for the user's answer.
        if (record?.localToRemote == true) {
            uploadTookOfRun[account.name] = FullResyncCalendar.uploadTook(
                dirtyRows, RemoteDeletionGuard.unappliedIds(context, RemoteDeletionGuard.TYPE_CALENDAR, account.name)
            )
        }
        if (record == null || !record.localToRemote || dirtyRows.isEmpty()) return emptySet()
        val rows = try {
            FullResyncCalendar.resyncUploads(provider, record, dirtyRows)
        } catch (e: Exception) {
            failResyncUpload(account, record, e, syncResult)
            return null
        }
        SyncLog.i(
            TAG,
            "Full re-sync record ${record.id} (calendar, Local to Remote, prepared ${FullResyncRuns.minutesAgo(record.createdAt)} " +
                "min ago): ${rows.size} event(s) still as prepared go up as the re-sync's, with no emails; " +
                "${dirtyRows.size - rows.size} go up as in any sync (created, changed or deleted since the press, or of a " +
                "series that was)"
        )
        return rows
    }

    /**
     * Whether [row] goes up as the open Local to Remote full re-sync's ([record]), with no emails, asked right before it is
     * sent (2.2.10, finding F1 of the B-092 review): only a row the start of the upload put in [decided] whose rows are
     * still as stamped now (FullResyncCalendar.stillResync). The start decided for every row at once and the upload then
     * took minutes, so an edit made meanwhile went up with no emails. Null when they cannot be read now: the row is not
     * sent this time and keeps its mark, and the run fails with the reason, as when the start could not read them.
     * Non-suspend, for the ART limits of the upload's functions.
     */
    private fun resyncNoEmails(
        account: Account,
        provider: ContentProviderClient,
        record: FullResyncRecord.Record?,
        decided: Set<Long>,
        row: DirtyRow,
        syncResult: SyncResult
    ): Boolean? {
        if (record == null || !record.localToRemote || row.androidEventId !in decided) return false
        return try {
            FullResyncCalendar.stillResync(provider, record, row).also {
                if (!it) SyncLog.i(TAG, "Event ${row.androidEventId} changed after this upload of full re-sync record ${record.id} began; it goes up as in any sync, with its emails")
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Event ${row.androidEventId} is not sent this time: whether it is still as full re-sync record ${record.id} prepared it could not be read (${e.javaClass.simpleName})")
            synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ }
            SyncUtils.recordSwallowedFailure("calendar", account.name, FullResyncCalendar.UNREADABLE_ROW_REASON, e)
            null
        }
    }

    /**
     * A run under full re-sync record [record] that could not read the rows it has to judge ([e]): it fails with the
     * reason, uploads nothing this time, and the record stays, so the next sync judges them. Returns false.
     */
    private fun failResyncUpload(account: Account, record: FullResyncRecord.Record, e: Exception, syncResult: SyncResult): Boolean {
        SyncLog.w(TAG, "Full re-sync record ${record.id} (calendar, ${record.directionLabel}): the phone's events could not be read to apply it (${e.javaClass.simpleName}); nothing is uploaded this time")
        synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ }
        SyncUtils.recordSwallowedFailure("calendar", account.name, FullResyncCalendar.UNREADABLE_REASON, e)
        return false
    }

    /**
     * The rows this upload has to deal with: every dirty or deleted event of this account's calendars, minus the
     * ones held for a collision decision and the new events another app wrote into a calendar someone else shared
     * with the account ([holdNewEventsFromOtherApps]; [calendars] is this run's calendar list). Null when there is
     * nothing to do at all (no calendars of ours, or the provider gave no cursor): the caller then uploads nothing, and
     * posts only the lines of the rejected-events notice that wait (B-021).
     */
    private suspend fun readDirtyRows(
        account: Account,
        provider: ContentProviderClient,
        calendars: List<CalendarInfo>
    ): MutableList<DirtyRow>? {
        // FIRST, before the rows are read: an answer given while this runs (Keep, Publish, Move) is then either in
        // this snapshot or applied to rows read after it, never half of each. Move writes the row before it drops the
        // entry, so a row read in its new calendar is judged there; Keep and Publish change the entry alone.
        val holdSnapshot = NewEventHoldStore.snapshot(PreferenceManager.getDefaultSharedPreferences(context), account.name)
        // And the events waiting for the answer to a collision prompt, for the same reason (2.2.10, review finding R13-UI-1):
        // read after the rows, a "Keep Proton's" given in between left its row in this run as changed and no longer held, so
        // the version the user had just dropped went up, and a cancelled occurrence deleted the event on Proton. One answered
        // from here on waits for the sync its answer asks for.
        val heldProtonIds = EventConflictGuard.heldIds(context, account.name)
        // Collect all local calendar IDs belonging to this account.
        val calIds = mutableListOf<Long>()
        val calCursor = provider.query(
            SyncUtils.asCallerSyncAdapter(CalendarContract.Calendars.CONTENT_URI, account),
            arrayOf(CalendarContract.Calendars._ID),
            "${CalendarContract.Calendars.ACCOUNT_NAME} = ? AND ${CalendarContract.Calendars.ACCOUNT_TYPE} = ?",
            arrayOf(account.name, account.type),
            null
        )
        calCursor?.use { c -> while (c.moveToNext()) calIds.add(c.getLong(0)) }
        if (calIds.isEmpty()) return null

        // Query dirty events (includes soft-deleted rows where DELETED=1).
        // CalendarContract keeps deleted rows until the sync adapter removes them.
        val cursor = queryDirtyEvents(provider, calIds) ?: return null

        // Snapshot the rows so we can close the cursor before making network calls. By column name and type
        // (DirtyRowReader): the retry without MUTATORS has one column fewer, and getString on a BLOB throws.
        val dirtyRows = mutableListOf<DirtyRow>()
        try {
            val columns = DirtyRowReader.columns(cursor.columnNames)
            while (cursor.moveToNext()) {
                dirtyRows.add(DirtyRowReader.read(columns, cursor::getType, cursor::getString, cursor::getLong))
            }
        } finally {
            cursor.close()
        }
        // Before the start-over's hold: a row it takes out was found changed all the same, and is no edit made during the run.
        runNotes?.uploading(dirtyRows.associate { it.androidEventId to (it.deleted == 1) })
        StartOverEvents.hold(context, account.name, dirtyRows)

        // Events awaiting a collision decision are HELD: the download already refused to apply the
        // server's version, so the upload must equally refuse to push the local one. Otherwise
        // "hold both until the user chooses" would quietly become "local always wins".
        if (heldProtonIds.isNotEmpty() && dirtyRows.isNotEmpty()) {
            // One lookup per held id rather than a full-table scan: holds are rare and usually
            // number in the single digits.
            val heldByAndroidId = HashMap<Long, String>()
            for (protonId in heldProtonIds) {
                calendarEventSyncDao.getByProtonId(account.name, protonId)?.androidEventId
                    ?.let { heldByAndroidId[it] = protonId }
            }
            // A DELETION is not a "which version do you want" question: the user has answered it, and the
            // answer is neither. Holding it back like an edit left the deletion unsent on every run, so the
            // event stayed in the user's Proton calendar while the phone showed it gone, and the prompt kept
            // asking about an event that was no longer there. Found on a device, not in review.
            for (row in dirtyRows.filter { it.deleted == 1 && it.androidEventId in heldByAndroidId }) {
                val protonId = heldByAndroidId.getValue(row.androidEventId)
                EventConflictGuard.release(context, account.name, protonId)
                EventConflictGuard.clearLocalWins(context, account.name, protonId)
                SyncNotificationHelper.cancelEventConflict(context, account.name, protonId)
                heldByAndroidId.remove(row.androidEventId)
                SyncLog.i(
                    TAG,
                    "Collision on $protonId resolved by a local deletion: sending the deletion and taking " +
                        "the prompt down"
                )
            }
            val before = dirtyRows.size
            dirtyRows.removeAll { it.androidEventId in heldByAndroidId }
            val held = before - dirtyRows.size
            if (held > 0) {
                SyncLog.i(TAG, "Holding $held event(s) out of this upload: awaiting the user's collision decision")
            }
        }
        leaveRowsEditedDuringDownload(dirtyRows)

        holdNewEventsFromOtherApps(account, provider, dirtyRows, calendars, holdSnapshot)

        if (dirtyRows.isNotEmpty()) {
            SyncLog.i(TAG, "Found ${dirtyRows.size} dirty/deleted events to process")
        }
        return dirtyRows
    }

    /**
     * Takes out of [dirtyRows] the rows edited or deleted on the phone while this run's download brought Proton's newer version
     * of their event ([leaveEditMadeMeanwhile], 2.2.10, round 11): sent now, the edit would replace that version without the
     * question the next sync asks, and a deletion's cancellation would be made of the older one. Non-suspend, off readDirtyRows.
     */
    private fun leaveRowsEditedDuringDownload(dirtyRows: MutableList<DirtyRow>) {
        val notes = runNotes ?: return
        val before = dirtyRows.size
        dirtyRows.removeAll { notes.editedMeanwhile(it.androidEventId) }
        val left = before - dirtyRows.size
        if (left > 0) SyncLog.i(TAG, "Leaving $left event(s) out of this upload: edited on the phone while Proton's newer version of them came down; the next sync looks at both")
    }

    /**
     * The dirty and deleted events of the calendars [calIds]: _ID, CALENDAR_ID, DELETED, _SYNC_ID, ORIGINAL_ID,
     * ORIGINAL_SYNC_ID and UID_2445, which tell a new event from one of Proton's and its series, and MUTATORS, the
     * app(s) that wrote the row: for the log line of a new event, and for the hold of one another app wrote into a
     * calendar someone else shared ([NewEventHoldRules.verdict]). MUTATORS is public API since 18, below this app's
     * minSdk, and the stock provider's events view carries it; should a provider refuse the column anyway, the query
     * runs again without it, and such a new event then counts as one with no writer recorded, which is held.
     *
     * The query with the column is tried twice before that: a hold made from a read without it stays until the user
     * answers, so a failure that passes (a busy database) must not hold the calendar apps' new events of a whole run.
     */
    private fun queryDirtyEvents(provider: ContentProviderClient, calIds: List<Long>): Cursor? {
        val selection = "(${CalendarContract.Events.DIRTY} = 1 OR ${CalendarContract.Events.DELETED} = 1) AND " +
            "${CalendarContract.Events.CALENDAR_ID} IN (${calIds.joinToString(",") { "?" }})"
        val args = calIds.map { it.toString() }.toTypedArray()
        val columns = arrayOf(
            CalendarContract.Events._ID, CalendarContract.Events.CALENDAR_ID, CalendarContract.Events.DELETED,
            CalendarContract.Events._SYNC_ID, CalendarContract.Events.ORIGINAL_ID, CalendarContract.Events.ORIGINAL_SYNC_ID,
            CalendarContract.Events.UID_2445,
        )
        val withWriter = columns + CalendarContract.Events.MUTATORS
        return try {
            provider.query(CalendarContract.Events.CONTENT_URI, withWriter, selection, args, null)
        } catch (first: Exception) {
            try {
                provider.query(CalendarContract.Events.CONTENT_URI, withWriter, selection, args, null).also {
                    SyncLog.w(TAG, "The dirty-event query with MUTATORS failed once (${first.javaClass.simpleName}) and worked the second time")
                }
            } catch (e: Exception) {
                // A failure that is not about the column fails the retry the same way and is thrown from there, as before.
                SyncLog.w(TAG, "The dirty-event query with MUTATORS failed twice (${e.javaClass.simpleName}); retrying without it, so new events are logged without their writer, and those in calendars shared with this account wait for the user's choice")
                provider.query(CalendarContract.Events.CONTENT_URI, columns, selection, args, null)
            }
        }
    }

    /**
     * New events that an app which is not a calendar app wrote into a calendar someone else shared with this account:
     * held out of this upload until the user chooses ([NewEventHoldRules.plan] decides, [NewEventHoldStore] keeps
     * them, [NewEventHolds] asks). Takes out of [dirtyRows] the rows of waiting and kept series, new holds and their
     * rows, and new rows of calendars whose membership is undecided; [holdSnapshot] is the store as it was before the
     * rows were read. Only reads the account's mappings here (suspend); the rest is [applyNewEventHolds]. A mapping read
     * that fails fails the upload, so nothing new goes up unchecked.
     */
    private suspend fun holdNewEventsFromOtherApps(
        account: Account,
        provider: ContentProviderClient,
        dirtyRows: MutableList<DirtyRow>,
        calendars: List<CalendarInfo>,
        holdSnapshot: List<NewEventHoldRules.Entry>
    ) {
        // W and K rows stay DIRTY, so they always come back here; with no row there is nothing to hold or to re-post.
        if (dirtyRows.isEmpty()) return
        val mappings = calendarSyncDao.getAllByAccount(account.name)
        val mappedIds = calendarEventSyncDao.androidEventIdsByAccount(account.name).toHashSet()
        val parentProtonCalendars = parentProtonCalendarsOf(account, dirtyRows, mappedIds)
        applyNewEventHolds(account, provider, dirtyRows, calendars, holdSnapshot, mappings, mappedIds, parentProtonCalendars)
    }

    /**
     * The Proton calendars of each mapped parent row of the live exceptions in [dirtyRows] that have no Proton event of
     * their own (no _SYNC_ID, not in [mappedIds], this account's mapped event ids), by parent row id: where such a parent
     * lives on Proton, for NewEventHoldRules.livesApart. Only those mappings are read, a few hundred per query.
     */
    private suspend fun parentProtonCalendarsOf(
        account: Account,
        dirtyRows: List<DirtyRow>,
        mappedIds: Set<Long>
    ): Map<Long, Set<String>> {
        val parents = dirtyRows.mapNotNullTo(LinkedHashSet()) { r ->
            r.originalId?.takeIf { it in mappedIds && r.deleted != 1 && r.syncId.isNullOrBlank() && r.androidEventId !in mappedIds }
        }
        if (parents.isEmpty()) return emptyMap()
        val out = HashMap<Long, MutableSet<String>>()
        for (chunk in parents.chunked(400)) {
            for (m in calendarEventSyncDao.getByAndroidIds(account.name, chunk)) {
                m.androidEventId?.let { out.getOrPut(it) { HashSet() }.add(m.protonCalendarId) }
            }
        }
        return out
    }

    /**
     * The non-suspend part of [holdNewEventsFromOtherApps]: each mapped calendar's decision from this run's list
     * ([NewEventHoldRules.holdDecision], our member found by the addresses whose keys loaded) and whether someone else
     * shared it with this account ([NewEventHoldRules.sharedWithAccount]), the plan, the store
     * writes, the log lines and the prompts. The calendar editors are listed only when a verdict needs them.
     * [parentProtonCalendars] is where mapped parents of exceptions made on this phone live on Proton.
     */
    private fun applyNewEventHolds(
        account: Account,
        provider: ContentProviderClient,
        dirtyRows: MutableList<DirtyRow>,
        calendars: List<CalendarInfo>,
        holdSnapshot: List<NewEventHoldRules.Entry>,
        mappings: List<CalendarSyncEntity>,
        mappedIds: Set<Long>,
        parentProtonCalendars: Map<Long, Set<String>>
    ) {
        val userAddresses = keyManager.getAddressEmails(account.name)
        val listed = calendars.associateBy { it.id }
        val decisions = HashMap<Long, NewEventHoldRules.HoldDecision>()
        // Shared with this account by someone else, with or without the right to write: a parent row that never reached
        // Proton keeps its dates in other calendars on the phone while it sits in one (owner, 2026-11-22).
        val shared = HashSet<Long>()
        val names = HashMap<Long, String>()
        val undecidedInfo = HashMap<Long, CalendarInfo>()
        for (m in mappings) {
            val androidCalId = m.androidCalendarId ?: continue
            names.putIfAbsent(androidCalId, m.displayName)
            val info = listed[m.protonCalendarId] ?: continue
            val decision = NewEventHoldRules.holdDecision(info.type, info.members, userAddresses)
            if (decision == NewEventHoldRules.HoldDecision.UNDECIDED) undecidedInfo.putIfAbsent(androidCalId, info)
            if (NewEventHoldRules.sharedWithAccount(info.type, info.members, userAddresses)) shared.add(androidCalId)
            // A row two calendars map to gets the stricter decision, whichever the upload would take.
            decisions.merge(androidCalId, decision) { a, b -> NewEventHoldRules.stricter(a, b) }
        }
        val ownPackage = context.packageName
        val pm = context.packageManager
        var editors: Set<String>? = null
        var editorsListed = false
        val verdictOf: (NewEventHoldRules.Row) -> NewEventHoldRules.Verdict = { row ->
            if (!editorsListed) {
                editorsListed = true
                editors = CalendarEditors.packages(context)
                if (editors == null) {
                    SyncLog.w(TAG, "The calendar apps on this phone could not be listed: every new event another app wrote into a calendar shared with ${account.name} waits for the user's choice")
                }
            }
            val known = editors.orEmpty()
            NewEventHoldRules.verdict(row.mutators, row.mutatorsReadable, ownPackage) { entry ->
                CalendarEditors.isEditor(entry, known) { uid -> pm.getPackagesForUid(uid) }
            }
        }
        val rows = dirtyRows.map {
            NewEventHoldRules.Row(
                id = it.androidEventId, calendarId = it.androidCalId, deleted = it.deleted == 1, syncId = it.syncId,
                originalId = it.originalId, originalSyncId = it.originalSyncId, uid = it.uid, mutators = it.mutators,
                mutatorsReadable = it.mutatorsReadable,
            )
        }
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val mappedCalendarIds = mappings.mapNotNullTo(HashSet()) { it.androidCalendarId }
        // A published series whose calendar has no mapping now can go nowhere (Proton removed the calendar before it went
        // up, and the answer came while that sync ran): it waits for the user's choice again, in this run's plan too.
        val nowhere = NewEventHoldRules.publishedNowhere(holdSnapshot, mappedCalendarIds)
        val askAgain = nowhere.mapTo(LinkedHashSet()) { it.calendarId }
            .flatMap { unpublishUnmappedRow(account, it, "the calendar has no mapping any more, so they cannot go up") }
        val entries = holdSnapshot.map { if (it in nowhere) it.copy(state = NewEventHoldRules.State.WAITING) else it }
        // Where the parent rows not in the run sit, and which of those calendars are this account's: one of them without
        // a decision this run (Proton no longer lists it, or the phone keeps it for a removed calendar) keeps the dates
        // of a parent that never reached Proton out, as a calendar shared with the account does (owner, 2026-11-22).
        val (parentCalendars, accountCalendars) = parentCalendarsOf(account, provider, rows, decisions, mappedIds)
        val plan = NewEventHoldRules.plan(
            rows, entries, decisions, mappedIds, verdictOf, System.currentTimeMillis(),
            parentCalendars = parentCalendars,
            parentHomes = NewEventHoldRules.homesOf(
                parentProtonCalendars, mappings.mapNotNull { m -> m.androidCalendarId?.let { m.protonCalendarId to it } }
            ),
            accountCalendars = accountCalendars,
            sharedCalendars = shared
        )
        NewEventHoldStore.addHolds(prefs, account.name, plan.newHolds)
        // The parent's tombstone goes up now (one never synced is only removed on the phone): its question ends, or passes
        // to a row of the series left with its UID, a split's clone above all, as the sweep settles a parent deleted for
        // good. Its prompt comes down either way.
        for (e in plan.dropEntries) NewEventHolds.passOnOrDrop(context, provider, prefs, account, e, row = null, mappedEventIds = mappedIds)
        val out = HashSet<Long>()
        plan.skipped.mapTo(out) { it.id }
        plan.undecided.mapTo(out) { it.id }
        plan.apart.mapTo(out) { it.id }
        if (out.isNotEmpty()) dirtyRows.removeAll { it.androidEventId in out }
        if (plan.apart.isNotEmpty()) {
            SyncLog.w(
                TAG,
                "Keeping ${plan.apart.size} event(s) out of this upload: a changed date of a repeating event, made on " +
                    "this phone and left in another calendar than the event's own (an app moved the event without it); " +
                    "going up where it sits, it would put the event in a second calendar of ${account.name}"
            )
        }

        // Calendar names and the writing app's package only with Verbose logging (LogNames).
        for (e in plan.newHolds) {
            SyncLog.i(
                TAG,
                "Holding new event ${e.eventId} in calendar ${e.calendarId}${me.proton.sync.LogNames.named(names[e.calendarId])} (" +
                    (me.proton.sync.LogNames.app(e.writer)?.let { "written by $it" } ?: "no writer recorded") +
                    "): a calendar another Proton user shared with this account; nothing is sent to Proton until the user chooses"
            )
        }
        if (plan.skipped.isNotEmpty()) {
            val counts = NewEventHoldStore.counts(prefs, account.name)
            SyncLog.i(
                TAG,
                "Holding ${plan.skipped.size} event(s) out of this upload: ${counts.waiting} waiting for the user's choice, " +
                    "${counts.kept} kept on this phone"
            )
        }
        for (calId in plan.undecided.map { it.calendarId }.distinct()) {
            SyncLog.w(
                TAG,
                "New events in calendar $calId${me.proton.sync.LogNames.named(names[calId])} wait for the next sync: no member of it is one " +
                    "of this account's ${userAddresses.size} loaded address(es), so whose calendar it is is not known"
            )
            // These rows never reach the upload context, whose own check would ask for the keys again.
            undecidedInfo[calId]?.let { reloadKeysForUnknownMembership(account, it) }
        }
        NewEventHolds.refreshPrompts(
            context, provider, account, mappedCalendarIds, mappedIds,
            alertId = plan.newHolds.firstOrNull()?.eventId ?: askAgain.firstOrNull()
        )
    }

    /**
     * Where the parent rows sit, by row id, of the exceptions in [rows] whose upload depends on it
     * ([NewEventHoldRules.parentCalendarCounts]: made on this phone, in a calendar that holds or is undecided by
     * [decisions], with this account's [mappedIds]; or live, wherever they sit, with a parent that never reached Proton)
     * and whose parent is not one of [rows]: for [NewEventHoldRules.plan], which keeps such an exception out when its
     * parent sits in another calendar, and a date of a parent that never reached Proton while that parent sits in a
     * calendar shared with this account (owner, 2026-11-22). Read through the plain Events URI, so a parent moved to
     * another account's calendar counts as elsewhere too, and one in another account of this app as not read
     * ([NewEventHoldRules.parentCalendar]: whether that calendar is shared with that account is not known here); a parent
     * that is gone is missing. When the read fails, every such parent gets [NewEventHoldRules.UNREAD_CALENDAR], an id no
     * calendar has, so those exceptions wait for the next run. Second, the calendars of this account among those
     * ([NewEventHoldRules.inAccount], from the same read), for the plan's accountCalendars: one without a decision this
     * run keeps the dates out too (owner, 2026-11-22).
     */
    private fun parentCalendarsOf(
        account: Account,
        provider: ContentProviderClient,
        rows: List<NewEventHoldRules.Row>,
        decisions: Map<Long, NewEventHoldRules.HoldDecision>,
        mappedIds: Set<Long>
    ): Pair<Map<Long, Long>, Set<Long>> {
        val inRun = rows.mapTo(HashSet()) { it.id }
        val wanted = rows.mapNotNullTo(LinkedHashSet()) { r ->
            r.originalId?.takeIf { it !in inRun && NewEventHoldRules.parentCalendarCounts(r, decisions, mappedIds) }
        }
        if (wanted.isEmpty()) return emptyMap<Long, Long>() to emptySet<Long>()
        val out = HashMap<Long, Long>()
        val ofAccount = HashSet<Long>()
        return try {
            for (chunk in wanted.chunked(400)) {
                provider.query(
                    CalendarContract.Events.CONTENT_URI,
                    arrayOf(
                        CalendarContract.Events._ID, CalendarContract.Events.CALENDAR_ID,
                        CalendarContract.Events.ACCOUNT_NAME, CalendarContract.Events.ACCOUNT_TYPE
                    ),
                    "${CalendarContract.Events._ID} IN (${chunk.joinToString(",") { "?" }})",
                    chunk.map { it.toString() }.toTypedArray(),
                    null
                )?.use { c ->
                    while (c.moveToNext()) {
                        out[c.getLong(0)] = NewEventHoldRules.parentCalendar(c.getLong(1), c.getString(2), c.getString(3), account.name, account.type)
                        if (NewEventHoldRules.inAccount(c.getString(2), c.getString(3), account.name, account.type)) ofAccount.add(c.getLong(1))
                    }
                } ?: throw IllegalStateException("no cursor")
            }
            out to ofAccount
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not read where ${wanted.size} repeating event(s) sit (${e.javaClass.simpleName}); their changed and cancelled dates wait for the next sync")
            wanted.associateWith { NewEventHoldRules.UNREAD_CALENDAR } to emptySet<Long>()
        }
    }

    /**
     * The upload context of every calendar these rows belong to, fetched once per calendar rather than per event.
     */
    private suspend fun prepareUploadContexts(
        account: Account,
        dirtyRows: List<DirtyRow>,
        syncResult: SyncResult
    ): Map<Long, CalendarUploadContext?> {
        // Pre-fetch per-calendar metadata once so we don't pay 3 round-trips per event
        // (getCalendars + fetchCalendarKeys + fetchCalendarPassphrases). The keys are
        // already memoized inside KeyManager.unlockCalendarKey, but the surrounding
        // HTTP fetches are not.
        val uniqueAndroidCalIds = dirtyRows.map { it.androidCalId }.toSet()
        val calendarContexts = mutableMapOf<Long, CalendarUploadContext?>()
        for (androidCalId in uniqueAndroidCalIds) {
            calendarContexts[androidCalId] = try {
                prepareCalendarUploadContext(account, androidCalId, syncResult)
            } catch (e: Exception) {
                // Network drops while preparing the upload context (e.g. UnknownHostException
                // from getCalendars / fetchCalendarKeys) used to silently null out this
                // calendar's context — the per-event uploads then no-op and the sync was
                // recorded as success. Bump numIoExceptions so the framework retries AND
                // doPerformSync's hasError() check writes the failure timestamp.
                SyncLog.e(TAG, "Failed to prepare upload context for androidCalId=$androidCalId: ${e.message}", e)
                synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ }
                SyncUtils.recordSwallowedFailure("calendar", account.name, e.message, e)
                null
            }
        }
        return calendarContexts
    }

    /**
     * One deleted row: tell Proton, or just drop a tombstone that was never synced. [parentExdateLocks]: the run's lock per
     * series row, which a guest's deleted single edit takes ([guestEditDeletedLocked]).
     */
    private suspend fun uploadDeletedRow(
        account: Account,
        provider: ContentProviderClient,
        row: DirtyRow,
        calendarContexts: Map<Long, CalendarUploadContext?>,
        parentExdateLocks: java.util.concurrent.ConcurrentHashMap<Long, Mutex>,
        suppressAttendeeEmails: Boolean,
        syncResult: SyncResult,
        tombstoneCount: java.util.concurrent.atomic.AtomicInteger
    ) {
        // ---- DELETE path ----
        val stored = calendarEventSyncDao.getByAndroidId(account.name, row.androidEventId)
        if (stored != null) {
            val uploadContext = calendarContexts[row.androidCalId]
            if (uploadContext == null) {
                SyncLog.e(TAG, "Could not find member ID for calendar ${stored.protonCalendarId}")
                return
            }
            // Its IsOrganizer read from Proton where its mapping records none and that decides (2.2.10): not read, it waits.
            val mapping = deletedRowMapping(account, provider, stored, row, suppressAttendeeEmails, syncResult) ?: return
            // A single edit of a series this account was invited to goes as Proton web deletes it (GuestExclusions, 2.2.10);
            // a single edit by its row (isSingleEdit, review finding F3 of round 7).
            if (GuestExclusions.isGuestSingleEdit(mapping.cachedIsOrganizer, isSingleEdit(row, mapping)) &&
                guestEditDeletedLocked(account, provider, row, mapping, uploadContext, parentExdateLocks, suppressAttendeeEmails, syncResult)
            ) return
            // Asked at every try of the deletion: an edited occurrence only its organiser had goes quietly once its series is gone too.
            val quiet = suppressAttendeeEmails || isOrganizersOwnEdit(account, provider, row, mapping)
            val deleteCalInfo = uploadContext.calInfo
            val memberId = uploadContext.memberId
            noteDeletionSent(account, mapping, quiet)
            val response = try {
                apiClient.syncCalendarEvents(
                    accountName = account.name,
                    calendarId  = mapping.protonCalendarId,
                    body = CalendarEventSyncRequest(
                        memberId = memberId,
                        events = listOf(CalendarEventSyncOperation(id = mapping.protonEventId, deletionReason = 0))
                    )
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                // A cancelled sync is nothing the deletion did (2.2.10): never counted as its failure.
                throw e
            } catch (e: Exception) {
                deletionThrew(account, mapping, quiet, e, syncResult)
                return
            }

            settleDeleteResponse(
                account, provider, row.androidEventId, mapping, deleteCalInfo, response, quiet, syncResult
            )
            // The edited occurrences of a series Proton deleted now, each as the deleted row it has just become (DeletedSeries).
            for (edit in editsDeletedWith.remove(row.androidEventId).orEmpty()) {
                uploadDeletedRow(account, provider, edit, calendarContexts, parentExdateLocks, suppressAttendeeEmails, syncResult, tombstoneCount)
            }
        } else {
            dropUnsyncedTombstone(account, provider, row.androidEventId, tombstoneCount)
        }
    }

    /**
     * The deleted row [rowId] without a mapping, removed: its event was never synced to Proton (created and deleted on the phone
     * between two syncs). Not while its create may have reached Proton and that could not be asked this run (SentCreate,
     * 2.2.10, round 12): it waits, for its deletion to go there. Non-suspend, off uploadDeletedRow.
     */
    private fun dropUnsyncedTombstone(
        account: Account,
        provider: ContentProviderClient,
        rowId: Long,
        tombstoneCount: java.util.concurrent.atomic.AtomicInteger
    ) {
        if (runNotes?.awaitsCreate(rowId) == true) return
        val n = tombstoneCount.incrementAndGet()
        if (n % 50 == 0) {
            SyncLog.i(TAG, "Cleaned up $n unmapped tombstones...")
        }
        try {
            provider.delete(
                ContentUris.withAppendedId(
                    SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account),
                    rowId
                ),
                null, null
            )
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not remove tombstone for unmapped local event $rowId", e)
        }
    }

    /**
     * Proton's own single edits whose row a calendar app cancelled, or deleted while excluding their date, before the run's
     * other uploads ([CancelledSingleEdits], 2.2.10, the review of B-119): one this account organises, cancelled on this
     * phone, or deleted with its occurrence still hidden on the phone ([deletedSingleEditAction]), goes as Proton web
     * deletes such an occurrence ([deleteCancelledSingleEdits]); one as Proton has it, Proton's own cancelled single edit,
     * is settled without asking for its series' update; the rest go on as before. Returns the rows the upload goes on with:
     * [dirtyRows] without the ones dealt with or waiting here (those stay dirty for the next sync). [noEmails] is the full
     * re-sync's question for a row (resyncNoEmails). When the mappings or the rows cannot be read, every exception row of
     * Proton's they concern waits, with the reason recorded: a cancelled one would otherwise be settled with nothing sent.
     * A row whose handling throws waits alone, with its reason ([planCancelledSingleEdits], [deleteCancelledSingleEdits];
     * review finding F2 of the merge of B-119): through that review a throw here ended the whole upload, every other row
     * of the run waited a sync, and the run's refusal counts and notices were not settled. Opens the run's record of
     * Proton's copies read ([protonCopiesOfRun]).
     */
    private suspend fun sendCancelledSingleEdits(
        account: Account,
        provider: ContentProviderClient,
        dirtyRows: List<DirtyRow>,
        calendarContexts: Map<Long, CalendarUploadContext?>,
        parentExdateOutcomes: java.util.concurrent.ConcurrentHashMap<Long, UploadOutcome>,
        noEmails: (DirtyRow) -> Boolean?,
        syncResult: SyncResult
    ): List<DirtyRow> {
        protonCopiesOfRun[account.name] = java.util.concurrent.ConcurrentHashMap()
        val repaired = repairedRowsWaiting(account, provider)
        val rows = leaveEditsToSeries(account, provider, dirtyRows)
        val exceptions = rows.filter { it.originalId != null }
        if (exceptions.isEmpty()) return rows
        val plan = planCancelledSingleEdits(account, provider, exceptions, calendarContexts, repaired, syncResult)
        val deleted = if (plan.edits.isEmpty()) 0 else deleteCancelledSingleEdits(account, provider, plan.edits, parentExdateOutcomes, noEmails, syncResult)
        CancelledSingleEdits.summary(deleted, plan.settled, plan.out.size - plan.settled - deleted)?.let { SyncLog.i(TAG, it) }
        return if (plan.out.isEmpty()) rows else rows.filter { it.androidEventId !in plan.out }
    }

    /**
     * The edited occurrences of series row [seriesRow] ([series], its mapping), deleted on this phone, that go with it
     * (DeletedSeries.goes; [organizer]: who organises it), as the rows their deletions go up from: live rows that are events of
     * their own in the series' calendar on Proton, which the app's mappings tell. A row without one was never there. Throws when
     * the rows cannot be read. Non-suspend: the mappings' read blocks on this IO thread.
     */
    private fun editsGoingWith(
        account: Account,
        provider: ContentProviderClient,
        seriesRow: Long,
        series: CalendarEventSyncEntity,
        organizer: Int? = series.cachedIsOrganizer
    ): List<DirtyRow> {
        val edits = DeletedSeries.liveEdits(provider, seriesRow, series.protonEventId).filter { DeletedSeries.goes(organizer, it.cancelled) }.map { it.row }
        if (edits.isEmpty()) return edits
        val onProton = HashSet<Long>()
        for (chunk in edits.map { it.androidEventId }.chunked(400)) {
            for (m in runBlocking { calendarEventSyncDao.getByAndroidIds(account.name, chunk) }) {
                if (m.protonCalendarId == series.protonCalendarId) m.androidEventId?.let { onProton.add(it) }
            }
        }
        return edits.filter { it.androidEventId in onProton }
    }

    /**
     * The run's rows [dirtyRows] without the edited occurrences changed on this phone whose series was deleted on it as well
     * (DeletedSeries, 2.2.10, round 12): each goes with the series, once Proton took its deletion ([markEditsDeleted]). Sent
     * before it as the change it is, or as an occurrence cancelled of its own with an update of the deleted series, its guests
     * would hear of it twice. It stays as it is until then, so where the series' deletion fails or is refused it waits for the
     * next sync. An invitation's edits that stay when the series goes go on as before. Non-suspend.
     */
    private fun leaveEditsToSeries(account: Account, provider: ContentProviderClient, dirtyRows: List<DirtyRow>): List<DirtyRow> {
        val left = HashSet<Long>()
        for ((series, changed) in DeletedSeries.changedEdits(dirtyRows)) {
            try {
                val mapping = runBlocking { calendarEventSyncDao.getByAndroidId(account.name, series.androidEventId) } ?: continue
                // Who organises it may only be read from Proton with its deletion ([deletedRowMapping]): this account until then.
                val going = editsGoingWith(account, provider, series.androidEventId, mapping, mapping.cachedIsOrganizer ?: 1).mapTo(HashSet()) { it.androidEventId }
                changed.mapNotNullTo(left) { row -> row.androidEventId.takeIf { it in going } }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                SyncLog.w(TAG, "The edited occurrences of deleted series ${series.androidEventId} could not be read (${e.javaClass.simpleName}); its ${changed.size} changed one(s) wait for the next sync")
                changed.mapTo(left) { it.androidEventId }
            }
        }
        if (left.isEmpty()) return dirtyRows
        SyncLog.i(TAG, "${left.size} occurrence(s) changed on this phone belong to a series deleted on it too: they go with it, not as changes")
        return dirtyRows.filter { it.androidEventId !in left }
    }

    /**
     * The edited occurrences of a series whose deletion Proton took, by the series' row, for the caller that sent it to send
     * theirs ([markEditsDeleted], [uploadDeletedRow]).
     */
    private val editsDeletedWith = java.util.concurrent.ConcurrentHashMap<Long, List<DirtyRow>>()

    /**
     * Proton took this phone's deletion of row [seriesRow] ([series], its mapping): the edited occurrences that go with it
     * ([editsGoingWith], DeletedSeries, 2.2.10, round 12) are deleted on the phone now as a calendar app deletes an event, not
     * as the sync adapter does. The provider then keeps each row, marked as deleted, with its guests, and it is one more event
     * deleted on this phone whose deletion the upload sends: at once ([editsDeletedWith]), or at the next sync should that fail
     * or this run end here. None for an event without any, a one-off one or a single edit. Before the series' own record goes:
     * a throw leaves the series deleted on the phone and its deletion recorded (SentUpdate.DELETION), so the next sync finds it
     * gone by this phone's hand and does this again. [quiet]: the series' deletion was a full re-sync's, which mails nobody. An
     * edit still as that re-sync prepared it is stamped again after this app's own delete, or the next try of its deletion would
     * read as the user's and mail its guests, whom nobody told of the series (review finding R12-REV-3). Logs ids and counts.
     * Non-suspend.
     */
    private fun markEditsDeleted(account: Account, provider: ContentProviderClient, seriesRow: Long, series: CalendarEventSyncEntity, quiet: Boolean) {
        editsDeletedWith.remove(seriesRow)
        val edits = editsGoingWith(account, provider, seriesRow, series)
        if (edits.isEmpty()) return
        for (edit in edits) {
            // Without its Proton id the provider takes a row for one that was never synced and drops it with its guests.
            if (edit.syncId.isNullOrBlank()) {
                runBlocking { calendarEventSyncDao.getByAndroidId(account.name, edit.androidEventId) }
                    ?.let { writeSyncIdBack(provider, account, edit.androidEventId, it.protonEventId) }
            }
            val resyncRestamp = if (quiet) resyncRecordToRestamp(provider, account, edit.androidEventId) else null
            provider.delete(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, edit.androidEventId), null, null)
            if (resyncRestamp != null) restampOwnWrite(provider, account, edit.androidEventId, resyncRestamp, "deleted with its series")
        }
        editsDeletedWith[seriesRow] = edits
        SyncLog.i(TAG, "Series ${series.protonEventId} (row $seriesRow) is deleted: its ${edits.size} edited occurrence(s) go with it (rows ${edits.joinToString(",") { it.androidEventId.toString() }})")
    }

    /**
     * Whether the deletion of deleted row [row] ([mapping], its own) tells nobody because it is an edited occurrence whose guests
     * never heard of the edit, its series gone as well (DeletedSeries.tellsNobody), as Proton web leaves it out of its
     * cancellations: read from Proton's copy, only where the deletion may mail anybody ([deletionMayMail]). False when that could
     * not be read. Non-suspend.
     */
    private fun isOrganizersOwnEdit(account: Account, provider: ContentProviderClient, row: DirtyRow, mapping: CalendarEventSyncEntity): Boolean = try {
        isSingleEdit(row, mapping) && mapping.cachedIsOrganizer != 0 &&
            deletionMayMail(account, provider, mapping, row.androidEventId, suppressAttendeeEmails = false) &&
            DeletedSeries.tellsNobody(deletedEditOccurrence(provider, row.androidEventId)) {
                runBlocking { apiClient.getCalendarEvent(account.name, mapping.protonCalendarId, mapping.protonEventId) }.body()?.event?.isPersonalSingleEdit
            }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    /**
     * One single edit [sendCancelledSingleEdits] deletes: its dirty [row], its own [mapping], its calendar's [context];
     * [tombstone]: its row was deleted, not cancelled ([deletedSingleEditAction]); [repaired]: one the one-time repair of
     * cancellations made before 2.2.10 handed over (CancelledEditRepair), whose date the series' update tells nobody of
     * ([exdatesToldApartOf]); [quiet]: such a one whose occurrence has passed (CancelledEditRepair.quiet), whose deletion
     * mails nobody either. One still to come mails its guests its cancellation as any single edit deleted on the phone
     * does (the owner's decision of 2026-12-19, "Email future ones"). [seriesGone]: its series is not on the phone any more
     * ([seriesGone]), so its deletion goes with no update of a series.
     */
    private class SingleEditDeletion(
        val row: DirtyRow,
        val mapping: CalendarEventSyncEntity,
        val context: CalendarUploadContext,
        val tombstone: Boolean = false,
        val repaired: Boolean = false,
        val quiet: Boolean = false,
        val seriesGone: Boolean = false
    )

    /**
     * [row]'s deletion for [sendCancelledSingleEdits] ([mapping], its own; [context], its calendar's; [tombstone] as for
     * [SingleEditDeletion]): one of the rows the one-time repair handed over ([repaired], [repairedRowsWaiting]) goes as
     * [SingleEditDeletion.repaired], and [SingleEditDeletion.quiet] when its occurrence has passed, read from its shared
     * values as the plan read them ([shared]; a tombstone's are read here) at the clock's time now
     * (CancelledEditRepair.quiet). Non-suspend.
     */
    private fun singleEditDeletion(
        provider: ContentProviderClient,
        row: DirtyRow,
        mapping: CalendarEventSyncEntity,
        context: CalendarUploadContext,
        tombstone: Boolean,
        repaired: Set<Long>,
        shared: List<String?>?,
        seriesGone: Boolean = false
    ): SingleEditDeletion {
        if (row.androidEventId !in repaired) return SingleEditDeletion(row, mapping, context, tombstone, seriesGone = seriesGone)
        val values = shared ?: EventConflictGuard.readSharedValues(provider, row.androidEventId)
        val quiet = CancelledEditRepair.quiet(values, System.currentTimeMillis(), java.time.ZoneId.systemDefault())
        return SingleEditDeletion(row, mapping, context, tombstone, repaired = true, quiet = quiet, seriesGone = seriesGone)
    }

    /** What [planCancelledSingleEdits] decided: the rows dealt with or waiting ([out]), the deletions to send ([edits]), how many it [settled]. */
    private class CancelledEditsPlan {
        val out = HashSet<Long>()
        val edits = ArrayList<SingleEditDeletion>()
        var settled = 0
    }

    /**
     * The dirty exception rows of the run ([exceptions]) judged for [sendCancelledSingleEdits], off its suspend function:
     * each live cancelled row of Proton's by [cancelledSingleEditAction], each tombstone of a single edit of Proton's by
     * [deletedSingleEditAction]; [repaired], the rows the one-time repair handed over ([repairedRowsWaiting]). Their mappings read
     * first: unreadable, every exception row waits, with the reason recorded. A row whose judgement throws waits alone,
     * its failure counted as an upload's ([singleEditThrew]).
     */
    private fun planCancelledSingleEdits(
        account: Account,
        provider: ContentProviderClient,
        exceptions: List<DirtyRow>,
        calendarContexts: Map<Long, CalendarUploadContext?>,
        repaired: Set<Long>,
        syncResult: SyncResult
    ): CancelledEditsPlan {
        val plan = CancelledEditsPlan()
        val mappings = singleEditMappings(account, exceptions, syncResult)
        if (mappings == null) {
            exceptions.mapTo(plan.out) { it.androidEventId }
            return plan
        }
        val live = exceptions.filter { it.deleted != 1 && (it.androidEventId in mappings || !it.syncId.isNullOrBlank()) }
        val cancelled = if (live.isEmpty()) emptyMap() else cancelledSharedValues(account, provider, live.map { it.androidEventId }, syncResult)
        if (cancelled == null) live.mapTo(plan.out) { it.androidEventId }
        for (row in live) {
            val shared = cancelled?.get(row.androidEventId) ?: continue
            planRow(account, row, plan, syncResult) {
                planCancelledEdit(account, provider, row, mappings[row.androidEventId], shared, calendarContexts[row.androidCalId], repaired, plan, syncResult)
            }
        }
        for (row in exceptions) {
            if (row.deleted != 1) continue
            val mapping = mappings[row.androidEventId] ?: continue
            planRow(account, row, plan, syncResult) {
                val uploadContext = calendarContexts[row.androidCalId]
                val (action, known) = deletedSingleEditAction(account, provider, row, mapping, uploadContext, syncResult)
                if (action == CancelledSingleEdits.Action.WAIT) plan.out.add(row.androidEventId)
                if (action == CancelledSingleEdits.Action.DELETE && uploadContext != null) {
                    plan.out.add(row.androidEventId)
                    plan.edits.add(singleEditDeletion(provider, row, known, uploadContext, tombstone = true, repaired, shared = null))
                }
            }
        }
        return plan
    }

    /** [step] for [row] of [plan] ([planCancelledSingleEdits]); one that throws keeps the row waiting, its failure counted. */
    private inline fun planRow(account: Account, row: DirtyRow, plan: CancelledEditsPlan, syncResult: SyncResult, step: () -> Unit) {
        try {
            step()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            plan.out.add(row.androidEventId)
            singleEditThrew(account, syncResult, row, e)
        }
    }

    /**
     * One live cancelled exception row of Proton's ([row]; [mapping], its own, when it has one; [shared], its shared values
     * now; [uploadContext], its calendar's) put into [plan] by its action ([cancelledSingleEditAction]). Non-suspend.
     */
    private fun planCancelledEdit(
        account: Account,
        provider: ContentProviderClient,
        row: DirtyRow,
        mapping: CalendarEventSyncEntity?,
        shared: List<String?>,
        uploadContext: CalendarUploadContext?,
        repaired: Set<Long>,
        plan: CancelledEditsPlan,
        syncResult: SyncResult
    ) {
        val alone = mapping != null && seriesGone(account, provider, row)
        val (action, known) = cancelledSingleEditAction(account, row, mapping, shared, uploadContext, syncResult, alone)
        when (action) {
            // A mapped row without its Proton id gets it back first (one an earlier run cleared for its series' update
            // whose series is no longer this account's to update, or one whose write-back failed): as before, the
            // set leaves it out and a refusal of its series never deletes its row (settleCancelledOccurrence).
            CancelledSingleEdits.Action.AS_BEFORE ->
                if (known != null && row.syncId.isNullOrBlank()) writeSyncIdBack(provider, account, row.androidEventId, known.protonEventId)
            CancelledSingleEdits.Action.SETTLE -> {
                // The same for one settled here (review finding R13-UI-1): clean without it, the row read as a placeholder.
                if (known != null && row.syncId.isNullOrBlank()) writeSyncIdBack(provider, account, row.androidEventId, known.protonEventId)
                clearSentEdit(provider, account, row.androidEventId, EventAsRead(shared))
                plan.out.add(row.androidEventId)
                plan.settled++
            }
            CancelledSingleEdits.Action.WAIT -> plan.out.add(row.androidEventId)
            CancelledSingleEdits.Action.DELETE -> {
                plan.out.add(row.androidEventId)
                if (known != null && uploadContext != null) {
                    plan.edits.add(singleEditDeletion(provider, row, known, uploadContext, tombstone = false, repaired, shared, alone))
                }
            }
        }
    }

    /**
     * Whether the series of exception row [row] is gone from the phone: no row of it, not even a deleted one, and no mapping by
     * either link, which one whose row the provider lost still has. The edited occurrence is an event by itself then
     * (CancelledSingleEdits; 2.2.10, round 12). False for a row that names no series, and when the rows cannot be read.
     * Non-suspend: the mappings' read blocks on this IO thread.
     */
    private fun seriesGone(account: Account, provider: ContentProviderClient, row: DirtyRow): Boolean {
        val seriesRow = row.originalId ?: return false
        val mapped = runBlocking {
            calendarEventSyncDao.getByAndroidId(account.name, seriesRow)
                ?: row.originalSyncId?.takeIf { it.isNotBlank() }?.let { calendarEventSyncDao.getByProtonId(account.name, it) }
        }
        return mapped == null && existingEventRowIds(provider, account, setOf(seriesRow))?.isEmpty() == true
    }

    /**
     * The mappings of [rows] by row, read for [planCancelledSingleEdits]; null when they could not be read (the run then
     * records why, and those rows wait). Non-suspend: the reads block on this IO thread.
     */
    private fun singleEditMappings(account: Account, rows: List<DirtyRow>, syncResult: SyncResult): Map<Long, CalendarEventSyncEntity>? = try {
        val mappings = HashMap<Long, CalendarEventSyncEntity>()
        for (chunk in rows.map { it.androidEventId }.chunked(400)) {
            for (m in runBlocking { calendarEventSyncDao.getByAndroidIds(account.name, chunk) }) m.androidEventId?.let { mappings[it] = m }
        }
        mappings
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        SyncLog.w(TAG, "The records of ${rows.size} changed or deleted occurrence(s) could not be read (${e.javaClass.simpleName}); they wait for the next sync")
        synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ }
        SyncUtils.recordSwallowedFailure("calendar", account.name, "Changed occurrences could not be read, so they were not uploaded this time", e)
        null
    }

    /**
     * A row of the cancelled or deleted single edits' step ([row]) whose handling threw [e] ([planCancelledSingleEdits],
     * [deleteCancelledSingleEdits]): it waits for the next sync, dirty. A live row's failure counts as an upload's that
     * threw ([uploadThrew]); a tombstone's as the run's parallel uploads count one (skipped), or, about the connection or
     * the device, failing the run: an upload's strike would not stay with a deleted row (EventUploadRefusals.pendingOf).
     * Logged by id. Non-suspend.
     */
    private fun singleEditThrew(account: Account, syncResult: SyncResult, row: DirtyRow, e: Exception) {
        SyncLog.e(TAG, "Occurrence ${row.androidEventId} could not be dealt with before the run's other uploads; it waits for the next sync", e)
        if (row.deleted != 1 || me.proton.sync.contacts.ContactUploadRefusals.isPassingThrow(e)) {
            uploadThrew(account, syncResult, row.androidEventId, "Could not send a deleted occurrence to Proton: ${e.message}", e)
        } else {
            synchronized(syncResult.stats) { syncResult.stats.numSkippedEntries++ }
        }
    }

    /**
     * The rows the one-time repair of cancellations made before 2.2.10 handed to the upload (CancelledEditRepair,
     * [runCancelledEditRepair]) that still wait: live, cancelled and dirty. The others leave the record, so a row settled
     * and cancelled again later goes with its emails. As recorded when the rows cannot be read. Non-suspend.
     */
    private fun repairedRowsWaiting(account: Account, provider: ContentProviderClient): Set<Long> {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val key = SyncPreferences.cancelledEditQuietKey(account.name)
        val recorded = CancelledEditRepair.parseIds(prefs.getStringSet(key, null))
        if (recorded.isEmpty()) return recorded
        val waiting = CancelledEditRepair.stillWaiting(provider, recorded) ?: return recorded
        if (waiting.size != recorded.size) {
            if (waiting.isEmpty()) prefs.edit().remove(key).apply()
            else prefs.edit().putStringSet(key, CancelledEditRepair.formatIds(waiting)).apply()
        }
        return waiting
    }

    /**
     * The shared values (EventConflictGuard.SHARED_COLUMNS) of the rows [ids] that are live and cancelled, by row, for
     * [sendCancelledSingleEdits]; null when they could not be read (the run then records why). Non-suspend.
     */
    private fun cancelledSharedValues(account: Account, provider: ContentProviderClient, ids: List<Long>, syncResult: SyncResult): Map<Long, List<String?>>? =
        try {
            ResyncFingerprint.readStatesOf(ResyncFingerprint.queryOf(provider), ids)
                .filter { !it.deleted && it.status == CalendarContract.Events.STATUS_CANCELED }
                .associate { it.id to it.shared }
        } catch (e: Exception) {
            SyncLog.w(TAG, "${ids.size} changed occurrence(s) of Proton's own could not be read (${e.javaClass.simpleName}); they wait for the next sync")
            synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ }
            SyncUtils.recordSwallowedFailure("calendar", account.name, "Changed occurrences could not be read, so they were not uploaded this time", e)
            null
        }

    /**
     * The action on one dirty, live, cancelled exception row of Proton's ([row], its mapping [mapping] when it has one, its
     * shared values now [shared], its calendar's [uploadContext], null when not prepared this run) for
     * [sendCancelledSingleEdits], and the mapping it goes on with (CancelledSingleEdits.action). Where the mapping records no
     * IsOrganizer, or no baseline for an event this account organises (CancelledSingleEdits.needsProtonCopy, 2.2.10),
     * Proton's copy is read first ([readProtonCopy]): its IsOrganizer is cached, and its STATUS tells a row cancelled on
     * this phone from Proton's own cancelled single edit; not read, the row waits. A deletion goes now only while its
     * series' update can ([singleEditDeletesNow]), and with none for one whose series is gone ([alone], [seriesGone]).
     * Non-suspend.
     */
    private fun cancelledSingleEditAction(
        account: Account,
        row: DirtyRow,
        mapping: CalendarEventSyncEntity?,
        shared: List<String?>,
        uploadContext: CalendarUploadContext?,
        syncResult: SyncResult,
        alone: Boolean
    ): Pair<CancelledSingleEdits.Action, CalendarEventSyncEntity?> {
        // Its deletion went to Proton already and the answer never came (SentUpdate, 2.2.10, review finding R11-REV-4): it goes
        // once more, and a copy of Proton's that is gone is no reason to wait.
        if (mapping != null && SentUpdate.isDeletion(mapping.updateSent)) return singleEditDeletesNow(account, uploadContext, row, syncResult, alone) to mapping
        val fingerprint = EventConflictGuard.fingerprintOf(shared)
        var known = mapping
        var cancelledOnProton: Boolean? = null
        // Only where the calendar's upload context was prepared: without it nothing of the calendar goes up this run.
        if (mapping != null && uploadContext != null && CancelledSingleEdits.needsProtonCopy(fingerprint, mapping.sharedFingerprint, mapping.cachedIsOrganizer, alone)) {
            val copy = readProtonCopy(account, mapping, row.androidEventId, syncResult)
            known = copy.mapping ?: return CancelledSingleEdits.Action.WAIT to mapping
            cancelledOnProton = copy.cancelled
        }
        val action = CancelledSingleEdits.action(
            mapping != null, row.syncId, fingerprint, known?.sharedFingerprint, known?.cachedIsOrganizer, cancelledOnProton, alone
        )
        if (action != CancelledSingleEdits.Action.DELETE) return action to known
        return singleEditDeletesNow(account, uploadContext, row, syncResult, alone) to known
    }

    /**
     * The action on one tombstone of a single edit of Proton's ([row]; [mapping], its own; [uploadContext], its calendar's,
     * null when not prepared this run) for [sendCancelledSingleEdits], and the mapping it goes on with (2.2.10, review
     * finding F2 of the merge of B-119). [CancelledSingleEdits.Action.DELETE] for one this account organises whose
     * occurrence the phone still hides ([deletedEditOccurrence]: a calendar app that deletes the edit's row writes its date
     * into the series' EXDATE column, or leaves a cancelled row there), while its series' update can go up in this run
     * ([singleEditDeletesNow]): it goes as a cancelled one, the series' update first, mailing its guests the occurrence's
     * cancellation alone, as Proton web deletes such an occurrence. Through that review the two went up side by side, and
     * with both email switches on the guests got the series' update and the cancellation for one deleted occurrence.
     * Where its mapping records no IsOrganizer, Proton's copy tells first ([readProtonCopy]; not read for a passing reason,
     * it waits). A single edit by its row, an exception row (ORIGINAL_ID), not by its mapping's RECURRENCE-ID, which one
     * last written before 1.6.13 lacks (review finding F3 of round 7: such an edit's deletion went beside its series'
     * update). Any other goes on as before ([CancelledSingleEdits.Action.AS_BEFORE]: uploadDeletedRow), its guests'
     * cancellation following what the phone shows (sendDeletionCancellations). Non-suspend.
     */
    private fun deletedSingleEditAction(
        account: Account,
        provider: ContentProviderClient,
        row: DirtyRow,
        mapping: CalendarEventSyncEntity,
        uploadContext: CalendarUploadContext?,
        syncResult: SyncResult
    ): Pair<CancelledSingleEdits.Action, CalendarEventSyncEntity> {
        val asBefore = CancelledSingleEdits.Action.AS_BEFORE to mapping
        if (uploadContext == null || row.originalId == null || mapping.cachedIsOrganizer == 0) return asBefore
        if (deletedEditOccurrence(provider, row.androidEventId) != CancelledSingleEdits.Occurrence.EXCLUDED) return asBefore
        val known = if (mapping.cachedIsOrganizer != null) mapping else {
            val copy = readProtonCopy(account, mapping, row.androidEventId, syncResult, lastingWaits = false)
            copy.mapping ?: return (if (copy.gone || copy.lasting) CancelledSingleEdits.Action.AS_BEFORE else CancelledSingleEdits.Action.WAIT) to mapping
        }
        if (known.cachedIsOrganizer != 1) return CancelledSingleEdits.Action.AS_BEFORE to known
        return singleEditDeletesNow(account, uploadContext, row, syncResult) to known
    }

    /**
     * What the phone shows at the occurrence of single edit row [rowId], deleted on the phone (a tombstone; 2.2.10, review
     * finding F2 of the merge of B-119; CancelledSingleEdits.occurrenceOf): [CancelledSingleEdits.Occurrence.EXCLUDED]
     * while its series' row lives and hides it (its EXDATE column holds its start, or a live cancelled row of the series
     * stands at it), [CancelledSingleEdits.Occurrence.BACK] when the series' own occurrence shows there again,
     * [CancelledSingleEdits.Occurrence.UNKNOWN] when that cannot be told (its series deleted too, not on the phone, or a
     * row not read). Non-suspend.
     */
    private fun deletedEditOccurrence(provider: ContentProviderClient, rowId: Long): CancelledSingleEdits.Occurrence {
        val occurrence = readOccurrence(provider, rowId) ?: return CancelledSingleEdits.Occurrence.UNKNOWN
        val seriesId = occurrence.seriesRowId ?: return CancelledSingleEdits.Occurrence.UNKNOWN
        val series = readSeriesExclusions(provider, seriesId) ?: return CancelledSingleEdits.Occurrence.UNKNOWN
        return CancelledSingleEdits.occurrenceOf(
            seriesLive = !series.deleted,
            inColumn = occurrence.instance in GuestExclusions.instantsOf(series.column, series.zone, series.allDay),
            hiddenByRow = { cancelledRowAt(provider, seriesId, occurrence.instance, rowId) }
        )
    }

    /**
     * Whether a live cancelled row of series [seriesId] other than row [except] stands at its occurrence that started at
     * [instance] ([deletedEditOccurrence]); null when that cannot be read. Non-suspend.
     */
    private fun cancelledRowAt(provider: ContentProviderClient, seriesId: Long, instance: Long, except: Long): Boolean? = try {
        provider.query(
            CalendarContract.Events.CONTENT_URI, arrayOf(CalendarContract.Events._ID),
            "${CalendarContract.Events.ORIGINAL_ID} = ? AND ${CalendarContract.Events.ORIGINAL_INSTANCE_TIME} = ? AND " +
                "${CalendarContract.Events.STATUS} = ? AND ${CalendarContract.Events.DELETED} = 0 AND ${CalendarContract.Events._ID} != ?",
            arrayOf(seriesId.toString(), instance.toString(), CalendarContract.Events.STATUS_CANCELED.toString(), except.toString()), null
        )?.use { it.count > 0 }
    } catch (e: Exception) {
        null
    }

    /**
     * [CancelledSingleEdits.deleteNow] for single edit [row], whose calendar has [uploadContext] (null: not prepared this
     * run) and whose series is row ORIGINAL_ID: its mapping read, and its IsOrganizer read from Proton where the mapping
     * records none ([readProtonCopy], 2.2.10; not read, the edit waits). A wait for the calendar's default reminders fails
     * the run once per calendar with its reason, as every upload held for them does (uploadHold), also when these single
     * edits are the calendar's only changes. One that waits for the answer to its series' collision prompt keeps no open
     * Local to Remote full re-sync's record ([heldForAnswer], CancelledSingleEdits.waitsForAnswer; review finding F1 of
     * round 7). One whose series is gone from the phone ([alone], [seriesGone]) waits for no update of it. Non-suspend.
     */
    private fun singleEditDeletesNow(
        account: Account,
        uploadContext: CalendarUploadContext?,
        row: DirtyRow,
        syncResult: SyncResult,
        alone: Boolean = false
    ): CancelledSingleEdits.Action {
        if (alone) return if (uploadContext == null) CancelledSingleEdits.Action.WAIT else CancelledSingleEdits.Action.DELETE
        val seriesRowId = row.originalId
        var series = seriesRowId?.let { runBlocking { calendarEventSyncDao.getByAndroidId(account.name, it) } }
        if (series != null && series.cachedIsOrganizer == null && uploadContext != null) {
            series = readProtonCopy(account, series, seriesRowId!!, syncResult).mapping
                ?: return CancelledSingleEdits.Action.WAIT
        }
        val remindersUnread = uploadContext != null && DefaultReminders.holdsUpload(uploadContext.settingsRead)
        val seriesOrganized = if (series == null) false else series.cachedIsOrganizer?.let { it == 1 }
        val seriesHeld = series != null && EventConflictGuard.isHeld(context, account.name, series.protonEventId)
        val action = CancelledSingleEdits.deleteNow(
            context = uploadContext != null,
            seriesOrganized = seriesOrganized,
            seriesHeld = seriesHeld,
            seriesReset = series != null && RepairHold.waitsForDownload(
                series.lastModified, keepMine = EventConflictGuard.isLocalWins(context, account.name, series.protonEventId)
            ),
            remindersUnread = remindersUnread
        )
        if (CancelledSingleEdits.waitsForAnswer(uploadContext != null, seriesOrganized, seriesHeld)) {
            heldForAnswer(account) { listOf(row.androidEventId) }
        }
        if (remindersUnread && uploadContext != null && uploadContext.settingsHoldCounted.compareAndSet(false, true)) {
            val settings = uploadContext.settingsRead
            synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ }
            SyncUtils.recordSwallowedFailure("calendar", account.name, DefaultReminders.uploadHeldReason(settings.httpCode), settings.cause)
        }
        return action
    }

    /**
     * What [readProtonCopy] read of an event: its [mapping] as the upload goes on with it (Proton's IsOrganizer and
     * RECURRENCE-ID cached where it recorded none), null when Proton's copy could not be read; whether that copy is
     * [cancelled]; whether it is [gone] from Proton; whether it could not be read for a reason of the event's own
     * ([lasting], told apart only where the caller goes on without it).
     */
    private class ProtonCopy(
        val mapping: CalendarEventSyncEntity?,
        val cancelled: Boolean = false,
        val gone: Boolean = false,
        val lasting: Boolean = false
    ) {
        /** This copy for a caller's own [current] mapping: Proton's IsOrganizer and RECURRENCE-ID where it records none. */
        fun over(current: CalendarEventSyncEntity): ProtonCopy = if (mapping == null) this else
            ProtonCopy(
                current.copy(
                    cachedIsOrganizer = current.cachedIsOrganizer ?: mapping.cachedIsOrganizer,
                    cachedRecurrenceId = current.cachedRecurrenceId ?: mapping.cachedRecurrenceId
                ),
                cancelled, gone, lasting
            )
    }

    /**
     * What this run's upload read of Proton's copies, by account, then by row and [readProtonCopy]'s way of taking a lasting
     * failure (2.2.10, review findings F3 and F6 of the merge of B-119): each event is read once per run, whoever asks
     * again (the guests' way of a single edit whose record lacks IsOrganizer and the baseline asked after the step of the
     * cancelled single edits had read it: two GETs, two lines, at every sync while it waited), and a failure is counted
     * once. Opened by each upload ([sendCancelledSingleEdits]); outside one nothing is kept.
     */
    private val protonCopiesOfRun = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.ConcurrentHashMap<Pair<Long, Boolean>, ProtonCopy>>()

    /**
     * Proton's copy of the event of [mapping], read with one GET, for what its mapping does not record and the upload needs
     * to choose its way (2.2.10): a mapping from before the app cached IsOrganizer, or from before it recorded the shared
     * baseline (last written before 1.6.25). Through the review of the merge of B-119 an organiser's single edit cancelled on
     * the phone was then settled with nothing sent, and a guest's deleted occurrence took the organiser's way (the series'
     * answer sent again, the occurrence back later). Its IsOrganizer is cached in the mapping as the download caches it
     * (only where none was: CalendarEventSyncDao.setIsOrganizer), its RECURRENCE-ID too (a mapping last written before
     * 1.6.13 has none: [protonCopyOf]), and whether the copy is cancelled is read from its cleartext cards
     * (CancelledSingleEdits.cancelledOnProton). Not read ([ProtonCopy.mapping] null), the upload of row
     * [rowId] waits, its row dirty: an event gone from Proton is the deletion pass's ([ProtonCopy.gone], nothing counted),
     * any other failure counts as an upload's does (reportUploadNotTaken, uploadThrew: one about the connection or the
     * session fails the run, a refusal counts its strikes). With [lastingWaits] false (a deleted row's, which goes without
     * it: deletedRowMapping) a failure for a reason of the event's own, a refusal or an answer that does not read, is only
     * logged and returned ([ProtonCopy.lasting]): a tombstone keeps no upload's strikes (EventUploadRefusals.pendingOf), so
     * through the review of the merge of B-119 it failed every sync and never reached the notice, its deletion never sent.
     * Read once per run and row ([protonCopiesOfRun]). Non-suspend: the request blocks on this IO thread.
     */
    private fun readProtonCopy(
        account: Account,
        mapping: CalendarEventSyncEntity,
        rowId: Long,
        syncResult: SyncResult,
        lastingWaits: Boolean = true
    ): ProtonCopy {
        val run = protonCopiesOfRun[account.name]
        run?.get(rowId to lastingWaits)?.let { return it.over(mapping) }
        return fetchProtonCopy(account, mapping, rowId, syncResult, lastingWaits).also { run?.put(rowId to lastingWaits, it) }
    }

    /** [readProtonCopy]'s request and how its answer counts. Non-suspend. */
    private fun fetchProtonCopy(
        account: Account,
        mapping: CalendarEventSyncEntity,
        rowId: Long,
        syncResult: SyncResult,
        lastingWaits: Boolean
    ): ProtonCopy = try {
        val response = runBlocking { apiClient.getCalendarEvent(account.name, mapping.protonCalendarId, mapping.protonEventId) }
        val event = if (response.isSuccessful) response.body()?.event else null
        if (event == null) {
            val errorBody = if (response.isSuccessful) "no event in the answer" else
                (try { response.errorBody()?.string()?.take(500) } catch (_: Exception) { null } ?: "no body")
            if (!response.isSuccessful && RepairHold.eventGone(response.code(), errorBody)) {
                SyncLog.i(TAG, "Event ${mapping.protonEventId} (row $rowId) is no longer on Proton; the deletion pass decides about it")
                ProtonCopy(null, gone = true)
            } else if (!lastingWaits && EventUploadRefusals.isRefusal(response.code(), ProtonApiError.parse(errorBody)?.first)) {
                SyncLog.w(TAG, "Event ${mapping.protonEventId} (row $rowId): Proton's copy could not be read (HTTP ${response.code()}${ProtonApiError.describe(errorBody)}); its deletion goes without it")
                ProtonCopy(null, lasting = true)
            } else {
                SyncLog.w(TAG, "Event ${mapping.protonEventId} (row $rowId) waits: Proton's copy could not be read (HTTP ${response.code()}${ProtonApiError.describe(errorBody)})")
                reportUploadNotTaken(account, syncResult, rowId, response.code(), errorBody, "read an event from Proton", null)
                ProtonCopy(null)
            }
        } else {
            protonCopyOf(account, mapping, rowId, event)
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        if (!lastingWaits && !me.proton.sync.contacts.ContactUploadRefusals.isPassingThrow(e)) {
            SyncLog.w(TAG, "Event ${mapping.protonEventId} (row $rowId): Proton's copy could not be read (${e.javaClass.simpleName}); its deletion goes without it")
            ProtonCopy(null, lasting = true)
        } else {
            SyncLog.w(TAG, "Event ${mapping.protonEventId} (row $rowId) waits: Proton's copy could not be read (${e.javaClass.simpleName})")
            uploadThrew(account, syncResult, rowId, "Could not read an event from Proton: ${e.message}", e)
            ProtonCopy(null)
        }
    }

    /**
     * What [fetchProtonCopy] read of Proton's copy [event] of the event of [mapping] (row [rowId]): what the mapping lacks
     * taken from it and cached as the download caches it, only where none was recorded, its IsOrganizer
     * (CalendarEventSyncDao.setIsOrganizer) and, since the review of round 7 (finding F3), its RECURRENCE-ID line as the
     * download reads it from the signed card (extractEventCacheFields; none for a series or a single event;
     * CalendarEventSyncDao.setRecurrenceId), which a mapping last written before 1.6.13 lacks; and whether the copy is
     * cancelled, from its cleartext cards (CancelledSingleEdits.cancelledOnProton). Logs ids only. Non-suspend.
     */
    private fun protonCopyOf(account: Account, mapping: CalendarEventSyncEntity, rowId: Long, event: CalendarEventDetail): ProtonCopy {
        val cancelled = CancelledSingleEdits.cancelledOnProton(cleartextCards(event.sharedEvents) + cleartextCards(event.calendarEvents))
        if (mapping.cachedIsOrganizer == null) {
            runBlocking { calendarEventSyncDao.setIsOrganizer(account.name, mapping.protonEventId, event.isOrganizer) }
        }
        val learned = if (mapping.cachedRecurrenceId != null) null else extractEventCacheFields(event).recurrenceId?.takeIf { it.isNotBlank() }
        if (learned != null) runBlocking { calendarEventSyncDao.setRecurrenceId(account.name, mapping.protonEventId, learned) }
        SyncLog.i(TAG, "Event ${mapping.protonEventId} (row $rowId) read from Proton for what its record lacks: IsOrganizer=${event.isOrganizer}, " +
            (if (cancelled) "cancelled there" else "not cancelled there") +
            (if (learned != null) ", a single edit (its RECURRENCE-ID now recorded)" else ""))
        return ProtonCopy(
            mapping.copy(cachedIsOrganizer = mapping.cachedIsOrganizer ?: event.isOrganizer, cachedRecurrenceId = mapping.cachedRecurrenceId ?: learned),
            cancelled = cancelled
        )
    }

    /** The Data of [parts]' cleartext cards (Type 0 or 2), which need no key; none for a missing list. */
    private fun cleartextCards(parts: List<EventPart>?): List<String?> =
        parts.orEmpty().filter { it.type == 0 || it.type == 2 }.map { it.data }

    /**
     * [edits] ([sendCancelledSingleEdits]: single edits of series this account organises that the phone cancelled, or
     * deleted with their occurrence still hidden), as Proton web deletes them, series by series ([CancelledSingleEdits]):
     * each cancelled row's _SYNC_ID cleared, its mapping kept, so its date joins the series' set ([readyForSeriesUpdate]);
     * the series' update (uploadCancelledOccurrenceParent, its outcome kept in [parentExdateOutcomes] for the run's other
     * rows of the series) when it has to go first ([seriesUpdateGoes]); then, the update taken, each edit deleted on Proton
     * ([deleteCancelledSingleEdit]). An update refused for good puts the edits back as Proton has them ([restoreRefused]);
     * any other outcome leaves them dirty, with their mappings, for the next sync, which goes on from there. One series'
     * step that throws, or one edit's, leaves the others going (review finding F2 of the merge of B-119): its edits wait,
     * a cancelled row's Proton id back unless its series' update went ([singleEditsThrew]). Returns how many edits were
     * deleted.
     */
    private suspend fun deleteCancelledSingleEdits(
        account: Account,
        provider: ContentProviderClient,
        edits: List<SingleEditDeletion>,
        parentExdateOutcomes: java.util.concurrent.ConcurrentHashMap<Long, UploadOutcome>,
        noEmails: (DirtyRow) -> Boolean?,
        syncResult: SyncResult
    ): Int {
        var deleted = 0
        for ((parentId, ofSeries) in edits.groupBy { it.row.originalId ?: -1L }) {
            val (ready, outcome) = try {
                updateSeriesOfEdits(account, provider, parentId, ofSeries, parentExdateOutcomes, noEmails, syncResult) ?: continue
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                singleEditsThrew(account, provider, ofSeries, parentExdateOutcomes[parentId], e, syncResult)
                continue
            }
            for (edit in ready) {
                try {
                    if (settleEditBySeries(account, provider, edit, parentId, outcome, noEmails, syncResult)) deleted++
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    singleEditsThrew(account, provider, listOf(edit), outcome, e, syncResult)
                }
            }
        }
        return deleted
    }

    /**
     * Series [parentId]'s step for its single edits [ofSeries] ([deleteCancelledSingleEdits]): made ready
     * ([readyForSeriesUpdate]), their dates read, and the series' update sent when it has to go first ([seriesUpdateGoes]),
     * its outcome kept for the run's other rows of the series ([parentExdateOutcomes]). The edits it goes on with and that
     * outcome ([UploadOutcome.DONE] when no update had to go); null when none is ready (they wait).
     */
    private suspend fun updateSeriesOfEdits(
        account: Account,
        provider: ContentProviderClient,
        parentId: Long,
        ofSeries: List<SingleEditDeletion>,
        parentExdateOutcomes: java.util.concurrent.ConcurrentHashMap<Long, UploadOutcome>,
        noEmails: (DirtyRow) -> Boolean?,
        syncResult: SyncResult
    ): Pair<List<SingleEditDeletion>, UploadOutcome>? {
        val (ready, quiet) = readyForSeriesUpdate(provider, account, ofSeries, noEmails) ?: return null
        val seen = ready.map { cancelledRowExdates(provider, it.row.androidEventId, parentId) }
        val outcome = if (!seriesUpdateGoes(provider, parentId, ready, seen)) {
            UploadOutcome.DONE
        } else {
            uploadSeriesOfEdits(account, provider, parentId, ready.first(), quiet, exdatesToldApartOf(account, ready, seen, quiet), syncResult)
                .also { parentExdateOutcomes[parentId] = it }
        }
        return ready to outcome
    }

    /**
     * Whether series [parentId]'s update goes up before the deletion of its single edits [ready] ([seen], each one's as
     * read, in the same order): a date of theirs is not in its EXDATE column yet (CancelledSingleEdits.seriesUpdateNeeded),
     * or a deleted edit's row ([SingleEditDeletion.tombstone]) goes with a series row that waits for an upload of its own
     * ([isRowDirty]): the calendar app wrote the edit's date into its EXDATE column, which goes up with it, first. Never one
     * of a series that is gone from the phone ([SingleEditDeletion.seriesGone], 2.2.10, round 12). Non-suspend.
     */
    private fun seriesUpdateGoes(provider: ContentProviderClient, parentId: Long, ready: List<SingleEditDeletion>, seen: List<CancelledRow>): Boolean =
        !ready.first().seriesGone && (
            CancelledSingleEdits.seriesUpdateNeeded(seen.map { it.exdate }, seen.first().parentExdateColumn) ||
                (ready.any { it.tombstone } && isRowDirty(provider, parentId))
            )

    /**
     * Single edit [edit] of series [parentId] settled by its series' [outcome] ([deleteCancelledSingleEdits]): taken, its
     * event deleted on Proton ([deleteCancelledSingleEdit]; quiet for a full re-sync's row, [noEmails], or one the one-time
     * repair handed over whose occurrence has passed, [SingleEditDeletion.quiet]: one still to come mails its guests its
     * cancellation as any other, the owner's decision of 2026-12-19); refused for good, put back as Proton has it
     * ([restoreRefused], the series named as what Proton refused); otherwise it waits, a cancelled row with its Proton id
     * written back, as [singleEditsThrew] does: without it a start-over (recovery.StartOver) could not link the row, whose
     * date then went to the guests with the series while the edit stayed on Proton. True when Proton deleted it, or had it
     * gone already.
     */
    private suspend fun settleEditBySeries(
        account: Account,
        provider: ContentProviderClient,
        edit: SingleEditDeletion,
        parentId: Long,
        outcome: UploadOutcome,
        noEmails: (DirtyRow) -> Boolean?,
        syncResult: SyncResult
    ): Boolean = when (outcome) {
        UploadOutcome.DONE -> {
            val ownQuiet = noEmails(edit.row)
            ownQuiet != null && deleteCancelledSingleEdit(account, provider, edit, ownQuiet || edit.quiet, syncResult)
        }
        UploadOutcome.GAVE_UP -> {
            restoreRefused(
                account, provider, edit.mapping, edit.row.androidEventId, deleteRefusalReason(), syncResult,
                keepRow = !edit.tombstone, seriesRefused = true
            )
            false
        }
        UploadOutcome.RETRY -> {
            if (!edit.tombstone) writeSyncIdBack(provider, account, edit.row.androidEventId, edit.mapping.protonEventId)
            SyncLog.i(TAG, "Single edit ${edit.row.androidEventId} waits: the update of its series $parentId did not reach Proton")
            false
        }
    }

    /**
     * Single edits [edits] whose step threw [e] ([deleteCancelledSingleEdits]; [outcome], their series' update's, null when
     * it did not go): each waits for the next sync, dirty, a cancelled row's Proton id written back unless that update was
     * taken, so no upload of the run sends its date without its deletion (as [readyForSeriesUpdate] does); counted by row
     * ([singleEditThrew]). Non-suspend.
     */
    private fun singleEditsThrew(
        account: Account,
        provider: ContentProviderClient,
        edits: List<SingleEditDeletion>,
        outcome: UploadOutcome?,
        e: Exception,
        syncResult: SyncResult
    ) {
        for (edit in edits) {
            if (outcome != UploadOutcome.DONE && !edit.tombstone) writeSyncIdBack(provider, account, edit.row.androidEventId, edit.mapping.protonEventId)
            singleEditThrew(account, syncResult, edit.row, e)
        }
    }

    /**
     * The single edits of one series ([ofSeries]) made ready for its update ([deleteCancelledSingleEdits]): each cancelled
     * row's _SYNC_ID cleared ([clearSingleEditSyncId]), so its date joins the set (a deleted row's is left: no set takes
     * a deleted row), and then the full re-sync's question for the update ([noEmails]), asked of a row that covers what
     * the update carries (CancelledSingleEdits.updateAsker): a live cancelled edit, whose question reads the series' rows as
     * they now are, else the series' own row. Through the review of round 7 (finding F2) it was asked of the first edit, and
     * a tombstone's question reads the tombstone alone: a series changed after a Local to Remote full re-sync's press went
     * up with no emails beside a deleted edit still as prepared. Each edit's own deletion still asks its own row
     * ([settleEditBySeries]). Null when no row could be written, or the question could not be read: those written get their
     * Proton id back ([writeSyncIdBack]), so no upload of the run sends their dates without their deletion, and all wait for
     * the next sync. Non-suspend.
     */
    private fun readyForSeriesUpdate(
        provider: ContentProviderClient,
        account: Account,
        ofSeries: List<SingleEditDeletion>,
        noEmails: (DirtyRow) -> Boolean?
    ): Pair<List<SingleEditDeletion>, Boolean>? {
        val ready = ofSeries.filter { it.tombstone || clearSingleEditSyncId(provider, account, it.row.androidEventId) }
        val asker = CancelledSingleEdits.updateAsker(ready.map { it.row to it.tombstone }) ?: return null
        val quiet = noEmails(asker)
        if (quiet == null) {
            for (edit in ready) if (!edit.tombstone) writeSyncIdBack(provider, account, edit.row.androidEventId, edit.mapping.protonEventId)
            return null
        }
        return ready to quiet
    }

    /**
     * Series [parentId]'s update for the cancelled single edits that ask for it ([deleteCancelledSingleEdits]; [first], the
     * first of them, gives its calendar), with [toldApart], the EXDATE values of those whose guests get the occurrence's own
     * cancellation in this run ([exdatesToldApartOf]), kept for its guests' plan while it goes up ([exdatesToldApart],
     * planUpdateGuests): an update whose only change is those dates mails nobody (2.2.10, one email per deleted
     * occurrence). Proton web sends the single edit's CANCEL alone when its organiser deletes it (getDeleteRecurringEventActions,
     * SINGLE: sendIcs with the edit as cancelVevent, the series' update with the EXDATE goes without one); through the review
     * of the merge of B-119 the guests got that cancellation and the series' update email too.
     */
    private suspend fun uploadSeriesOfEdits(
        account: Account,
        provider: ContentProviderClient,
        parentId: Long,
        first: SingleEditDeletion,
        quiet: Boolean,
        toldApart: Set<String>,
        syncResult: SyncResult
    ): UploadOutcome {
        if (toldApart.isNotEmpty()) exdatesToldApart[parentId] = toldApart
        try {
            return uploadCancelledOccurrenceParent(account, provider, parentId, first.row.androidCalId, syncResult, first.context, quiet)
        } finally {
            exdatesToldApart.remove(parentId)
        }
    }

    /**
     * The EXDATE values of [ready]'s single edits ([seen], each one's as read, in the same order) whose guests get the
     * occurrence's own cancellation when the edit's deletion goes in this run ([deletionCancellationGoes]), or that the
     * one-time repair of cancellations made before 2.2.10 handed over ([SingleEditDeletion.repaired]: the update tells
     * nobody of those, whose guests hear of an occurrence still to come by its own cancellation alone, with the
     * cancellations switch on, and of a past one nothing); none for a full re-sync's series ([quiet]), which mails nobody
     * anyway. Non-suspend.
     */
    private fun exdatesToldApartOf(account: Account, ready: List<SingleEditDeletion>, seen: List<CancelledRow>, quiet: Boolean): Set<String> {
        if (quiet) return emptySet()
        return ready.indices.mapNotNullTo(HashSet()) { i ->
            seen[i].exdate?.takeIf { ready[i].repaired || deletionCancellationGoes(account, ready[i].mapping, ready[i].context.calInfo) }
        }
    }

    /**
     * The EXDATE values, by series row, that the update of that series going up now tells nobody about by itself
     * ([uploadSeriesOfEdits]): each one's occurrence, a single edit, gets its own cancellation in this run, or none at all
     * (the one-time repair's past ones, and the others with the cancellations switch off). Read by planUpdateGuests
     * (CancelledSingleEdits.exdatesTold, [ownSharedChange]), set only for the time of that one update.
     */
    private val exdatesToldApart = java.util.concurrent.ConcurrentHashMap<Long, Set<String>>()

    /**
     * Row [rowId]'s _SYNC_ID cleared as the sync adapter, its row left cancelled and dirty, its mapping as it is
     * ([deleteCancelledSingleEdits]): its date then joins its series' set (CancelledExdates). False when the row could not
     * be written. Non-suspend.
     */
    private fun clearSingleEditSyncId(provider: ContentProviderClient, account: Account, rowId: Long): Boolean = try {
        provider.update(
            ContentUris.withAppendedId(SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account), rowId),
            ContentValues().apply {
                putNull(CalendarContract.Events._SYNC_ID)
                put(CalendarContract.Events.DIRTY, 1)
            },
            null, null
        ) > 0
    } catch (e: Exception) {
        SyncLog.w(TAG, "Single edit $rowId waits: its row could not be written (${e.javaClass.simpleName})")
        false
    }

    /**
     * [edit]'s event deleted on Proton once its series' update carried its date ([deleteCancelledSingleEdits]), settled as
     * any deletion ([settleDeleteResponse]: a cancelled row kept as a date cancelled on this phone, a deleted row's
     * tombstone removed); [quiet], as [settleEditBySeries] decided it (a full re-sync's row, or a repaired one whose
     * occurrence has passed), mails nobody, and its log line says which (review finding R6-2). True when Proton took it,
     * or had it gone already. A request that threw waits for the next sync, reported as uploadDeletedRow reports one, and
     * recorded before it goes as that one is ([noteDeletionSent]; review finding R11-REV-4): with its answer lost, the edit was
     * found gone at the next sync and nobody told its guests, as the series' update leaves that to this deletion
     * ([exdatesToldApart]).
     */
    private suspend fun deleteCancelledSingleEdit(
        account: Account,
        provider: ContentProviderClient,
        edit: SingleEditDeletion,
        quiet: Boolean,
        syncResult: SyncResult
    ): Boolean {
        val mapping = edit.mapping
        logSingleEditDeletion(edit, quiet)
        noteDeletionSent(account, mapping, quiet)
        val response = try {
            apiClient.syncCalendarEvents(
                accountName = account.name,
                calendarId = mapping.protonCalendarId,
                body = CalendarEventSyncRequest(
                    memberId = edit.context.memberId,
                    events = listOf(CalendarEventSyncOperation(id = mapping.protonEventId, deletionReason = 0))
                )
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            deletionThrew(account, mapping, quiet, e, syncResult)
            return false
        }
        return settleDeleteResponse(
            account, provider, edit.row.androidEventId, mapping, edit.context.calInfo, response, quiet, syncResult, keepRow = !edit.tombstone
        )
    }

    /**
     * [edit]'s deletion line ([CancelledSingleEdits.deletionLine]) for [deleteCancelledSingleEdit], as it goes: [quiet] as
     * [settleEditBySeries] decided it, a full re-sync's row too, beside the repair's past-or-future ([SingleEditDeletion.quiet];
     * review finding R6-2). Non-suspend, for the ART limits of the upload's functions.
     */
    private fun logSingleEditDeletion(edit: SingleEditDeletion, quiet: Boolean) {
        SyncLog.i(
            TAG,
            CancelledSingleEdits.deletionLine(
                edit.row.androidEventId, edit.mapping.protonEventId, edit.tombstone, edit.repaired, edit.quiet, quiet, edit.seriesGone
            )
        )
    }

    /**
     * The mapping a deleted row's deletion goes on with ([uploadDeletedRow]): [mapping] as it is, but where it records no
     * IsOrganizer (a mapping from before the app cached it, v1.3.83) and that decides, Proton's copy gives it first
     * ([readProtonCopy], 2.2.10), cached as the download caches it:
     *  - a single edit ([isSingleEdit]: told by deleted row [row] first, since the review of round 7, finding F3, as such an
     *    old mapping records no RECURRENCE-ID either, added in 1.6.13): an invitation's goes as Proton web deletes it for a
     *    guest; until then such an old one took the plain deletion, which left the series' occurrence showing for the guest
     *    on Proton;
     *  - an event whose deletion may mail its guests a cancellation ([deletionMayMail]): sendDeletionCancellations mails
     *    only for an event this account organises, and an old mapping's deletion mailed nobody with the switch on;
     *  - a series with edited occurrences: who organises it decides which of them go with it (DeletedSeries, round 12).
     * And for this account's own event whose row is no single edit, in a record from before 1.6.25 (no baseline, so no
     * RECURRENCE-ID that tells, which 1.6.13 added) whose deletion may mail: a single edit the download could not link to
     * its series is told by Proton's copy alone (GuestExclusions.deletionReadsCopy). The read records Proton's
     * RECURRENCE-ID ([protonCopyOf]): the cancellation of such a single edit then goes to nobody
     * (mailDeletionCancellations) instead of naming the series' UID alone, which cancelled the whole series for its guests
     * (review finding F3 of round 7).
     * Null when that could not be read for a reason about the connection or the session: the tombstone waits, the run
     * failing with it. Gone from Proton, or not read for a reason of the event's own (a refusal, an answer that does not
     * read: [ProtonCopy.lasting]), it goes as before 2.2.10, the plain deletion with no cancellation while IsOrganizer is not
     * known (2.2.10, review finding F4 of the merge of B-119: counted as an upload's refusal, such a failure was dropped
     * with the tombstone's other upload counts at the end of every run, so it failed every sync, never reached the notice,
     * and the deletion never went). Non-suspend.
     */
    private fun deletedRowMapping(
        account: Account,
        provider: ContentProviderClient,
        mapping: CalendarEventSyncEntity,
        row: DirtyRow,
        suppressAttendeeEmails: Boolean,
        syncResult: SyncResult
    ): CalendarEventSyncEntity? {
        val readsCopy = GuestExclusions.deletionReadsCopy(
            mapping.cachedIsOrganizer, isSingleEdit(row, mapping), !mapping.cachedRecurrenceId.isNullOrBlank(), mapping.sharedFingerprint != null
        ) {
            deletionMayMail(account, provider, mapping, row.androidEventId, suppressAttendeeEmails) ||
                (mapping.cachedIsOrganizer == null && editsGoingWith(account, provider, row.androidEventId, mapping, organizer = 1).isNotEmpty())
        }
        if (!readsCopy) return mapping
        val copy = readProtonCopy(account, mapping, row.androidEventId, syncResult, lastingWaits = false)
        return copy.mapping ?: mapping.takeIf { copy.gone || copy.lasting }
    }

    /**
     * The deletion about to go up for the deleted row's event ([mapping]), kept with its mapping before the request
     * (SentUpdate.DELETION, 2.2.10, round 11): should its answer not arrive, the next sync still tells the guests. Only for an
     * event this account organises, whose deletion mails anybody, and not for a full re-sync's row ([quiet]). The answer of a
     * deletion Proton took takes the mapping with it. Where the event is still there [kept] says what stays instead: what was
     * there before the request, or nothing (SentUpdate.afterKept; [deletionThrew], [vanishedEvents]; review finding R11-REV-2).
     * A record that cannot be written only leaves the guests untold, as before. Non-suspend.
     */
    private fun noteDeletionSent(account: Account, mapping: CalendarEventSyncEntity, quiet: Boolean, kept: String? = SentUpdate.DELETION) {
        if (quiet || mapping.cachedIsOrganizer != 1) return
        try {
            runBlocking { calendarEventSyncDao.setUpdateSent(account.name, mapping.protonEventId, kept) }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not record the deletion of event ${mapping.protonEventId} (${e.javaClass.simpleName})")
        }
    }

    /**
     * The request that was to delete the event of [mapping] on Proton threw [e] ([uploadDeletedRow], [deleteCancelledSingleEdit]):
     * the run fails with its cause named (NetworkCause; counted with no reason it read "Sync incomplete", an unexpected error,
     * also when the network was why), and the row waits for the next sync. What [noteDeletionSent] kept stays, as Proton may
     * have deleted the event, unless nothing went out at all (DefaultCalendarChoices.nothingSent: no address, no connection, no
     * route, no secure one, for every attempt): then what was there before does ([mapping], read before; review finding
     * R11-REV-2). [quiet] as for [noteDeletionSent]. Non-suspend.
     */
    private fun deletionThrew(account: Account, mapping: CalendarEventSyncEntity, quiet: Boolean, e: Exception, syncResult: SyncResult) {
        SyncLog.e(TAG, "Network error deleting event ${mapping.protonEventId}", e)
        synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ }
        SyncUtils.recordSwallowedFailure("calendar", account.name, "Could not send a deleted event to Proton", e)
        if (DefaultCalendarChoices.nothingSent(e)) noteDeletionSent(account, mapping, quiet, kept = mapping.updateSent)
    }

    /**
     * Proton answered the deletion of the event of [mapping] over HTTP ([httpCode], [protonCode]) and nothing says that it is gone
     * ([settleDeleteResponse], [deletionResult]): what stays of the note of that deletion (SentUpdate.afterKept). Where Proton does
     * not find the event, which an earlier deletion of this phone's may be why, and this run has no whole list of the calendar to
     * tell ([listed] null: it took its unchanged-skip), the calendar's cursor goes, so the next sync lists it and settles the
     * deletion (SentUpdate.needsList; review finding R11FIX-REV-2): without it the same answer came back at every sync until
     * something else in the calendar changed on Proton. [quiet] as for [noteDeletionSent]. Non-suspend.
     */
    private fun noteDeletionNotTaken(
        account: Account,
        mapping: CalendarEventSyncEntity,
        quiet: Boolean,
        httpCode: Int,
        protonCode: Int?,
        repeated: Boolean,
        listed: Boolean?
    ) {
        val kept = SentUpdate.afterKept(mapping.updateSent, httpCode, protonCode, repeated)
        noteDeletionSent(account, mapping, quiet, kept)
        if (SentUpdate.needsList(kept, httpCode, protonCode, listed)) runBlocking { resetCalendarCursor(account, mapping.protonCalendarId) }
    }

    /**
     * Whether row [row] of the upload ([mapping], its own) is a single edit (GuestExclusions.isSingleEdit): by the row, an
     * exception row (ORIGINAL_ID, ORIGINAL_SYNC_ID), then by the mapping's RECURRENCE-ID, which a mapping last written before
     * 1.6.13 lacks (2.2.10, review finding F3 of round 7). Non-suspend.
     */
    private fun isSingleEdit(row: DirtyRow, mapping: CalendarEventSyncEntity): Boolean =
        GuestExclusions.isSingleEdit(row.originalId, row.originalSyncId, mapping.cachedRecurrenceId)

    /**
     * Whether the deletion of deleted row [rowId] ([mapping], its own) may mail its guests a cancellation, as far as the phone
     * tells without Proton: not for a full re-sync's row ([suppressAttendeeEmails]), the cancellations switch on, and guests
     * recorded for it or on its row (sendDeletionCancellations reads the same). Non-suspend.
     */
    private fun deletionMayMail(account: Account, provider: ContentProviderClient, mapping: CalendarEventSyncEntity, rowId: Long, suppressAttendeeEmails: Boolean): Boolean {
        if (suppressAttendeeEmails) return false
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        if (!prefs.getBoolean(SyncPreferences.sendCalendarCancellationsKey(account.name), false)) return false
        return !prefs.getStringSet(SyncPreferences.eventAttendeesKey(mapping.protonEventId), null).isNullOrEmpty() ||
            readAttendees(provider, rowId).isNotEmpty()
    }

    /**
     * One changed row: a cancelled occurrence goes up as its parent's EXDATE set, anything else as itself. [noEmails] says
     * whether it goes up as a full re-sync's, with no emails ([resyncNoEmails]), null when that cannot be read (the row
     * then waits for the next sync); asked inside the event's lock, right before the upload reads the row, since another
     * upload of the same series can hold that lock for as long as its request takes (B-092 review F1, 2.2.10).
     */
    private suspend fun uploadModifiedRow(
        account: Account,
        provider: ContentProviderClient,
        row: DirtyRow,
        calendarContexts: Map<Long, CalendarUploadContext?>,
        parentExdateLocks: java.util.concurrent.ConcurrentHashMap<Long, Mutex>,
        parentExdateOutcomes: java.util.concurrent.ConcurrentHashMap<Long, UploadOutcome>,
        noEmails: () -> Boolean?,
        syncResult: SyncResult
    ) {
        // ---- MODIFIED path: upload create/update to Proton ----
        // Check if this is a single-occurrence deletion (exception with STATUS_CANCELED)
        val exceptionCheck = try {
            provider.query(
                ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, row.androidEventId),
                arrayOf(CalendarContract.Events.ORIGINAL_ID, CalendarContract.Events.STATUS),
                null, null, null
            )?.use { c ->
                if (c.moveToFirst()) Pair(
                    if (!c.isNull(0)) c.getLong(0) else null,
                    c.getInt(1)
                ) else null
            }
        } catch (_: Exception) { null }

        if (exceptionCheck != null && exceptionCheck.first != null &&
            exceptionCheck.second == CalendarContract.Events.STATUS_CANCELED) {
            // This is a single-occurrence deletion of a recurring event.
            // Android does NOT update the parent's EXDATE — the sync adapter must
            // construct EXDATE from the exception's ORIGINAL_INSTANCE_TIME and send
            // it to the server.
            val parentId = exceptionCheck.first!!
            SyncLog.i(TAG, "Local event ${row.androidEventId} is a cancelled occurrence (parent=$parentId)")
            // This row is the only record of the deletion, so it stays pending until the
            // parent's update is settled: accepted by Proton, or given up for good and
            // reported. It used to be cleared after any attempt, so a dropped connection or an
            // HTTP error lost the deletion: the phone hid the occurrence, Proton and every
            // other device kept it, and nothing ever tried again.
            //
            // Every cancelled occurrence of the same series asks for exactly the same upload (the
            // parent carrying the complete EXDATE set), so the parent goes up once per run and the
            // other rows read that outcome. Cancelling two occurrences used to send the same
            // update twice in parallel, racing on SEQUENCE and spending two of the parent's three
            // rejection strikes on one attempt.
            val uploadContext = calendarContexts[row.androidCalId]
            val parentOutcome = if (uploadContext == null) {
                SyncLog.e(TAG, "Skipping cancelled-occurrence parent $parentId: no calendar context for androidCalId=${row.androidCalId}")
                null
            } else {
                parentExdateLocks.computeIfAbsent(parentId) { Mutex() }.withLock {
                    parentExdateOutcomes[parentId]?.also {
                        SyncLog.d(TAG, "Parent $parentId already went up in this run ($it); reusing that outcome")
                    } ?: noEmails()?.let { quiet ->
                        uploadCancelledOccurrenceParent(
                            account, provider, parentId, row.androidCalId, syncResult, uploadContext, quiet
                        ).also { parentExdateOutcomes[parentId] = it }
                    } ?: UploadOutcome.RETRY
                }
            }
            settleCancelledOccurrence(provider, account, row.androidEventId, parentId, parentOutcome)
        } else {
            val uploadContext = calendarContexts[row.androidCalId]
            if (uploadContext == null) {
                SyncLog.e(TAG, "Skipping event ${row.androidEventId}: no calendar context for androidCalId=${row.androidCalId}")
            } else {
                // A row with no Proton event yet goes up as a create (uploadModifiedEvent decides the same way), and its
                // line names the app that wrote it, so a third-party insert into the wrong calendar shows in the log. Its
                // lookup cannot fail the row: a failure only gives the "modified" line (see uploadStartLine).
                SyncLog.i(TAG, LocalEventOrigin.uploadStartLine(row.androidEventId, row.mutators, uploadContext.displayName) {
                    calendarEventSyncDao.getByAndroidId(account.name, row.androidEventId)?.protonEventId
                })
                try {
                    uploadOwnRow(account, provider, row, uploadContext, parentExdateLocks, parentExdateOutcomes, noEmails, syncResult)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    // Never counted as this event's failure (2.2.10): a cancelled sync is nothing the event did.
                    throw e
                } catch (e: Exception) {
                    SyncLog.e(TAG, "Failed to upload modified event ${row.androidEventId}", e)
                    // Without this the run ends "Calendar sync FAILED: no reason recorded" and the
                    // notification says "an unexpected error occurred", while the cause sits one line
                    // above in the log. Every sibling failure path already names its reason.
                    uploadThrew(account, syncResult, row.androidEventId, "Could not upload an event to Proton: ${e.message}", e)
                }
            }
        }
    }

    /**
     * A changed row that is not a cancelled occurrence ([uploadModifiedRow]), uploaded as itself under its event's lock.
     * Its own suspend function since 2.2.10, so the second way up it can take stays out of uploadModifiedRow's state
     * machine (the ART limits). Throws what the upload throws; the caller counts it.
     */
    private suspend fun uploadOwnRow(
        account: Account,
        provider: ContentProviderClient,
        row: DirtyRow,
        uploadContext: CalendarUploadContext,
        parentExdateLocks: java.util.concurrent.ConcurrentHashMap<Long, Mutex>,
        parentExdateOutcomes: java.util.concurrent.ConcurrentHashMap<Long, UploadOutcome>,
        noEmails: () -> Boolean?,
        syncResult: SyncResult
    ) {
        // The same event can be asked for twice in one run: once as itself, because the user
        // edited it, and once as the parent carrying a cancelled occurrence's EXDATE. They ran
        // in parallel on separate coroutines, raced on SEQUENCE, and spent two of the parent's
        // three rejection strikes on one attempt. One lock per event id serialises them.
        //
        // Serialising alone is not enough, because order then decides the outcome: the plain
        // payload carries no EXDATE, since Android never writes one onto the parent, so if it
        // landed second it undid the deletion and the occurrence came back everywhere. Both
        // payloads now carry the same set, collected the same way, so the order stops
        // mattering. For an event with no cancelled occurrences the set is empty, and since 2.2.10 (B-119) for one whose
        // only cancelled occurrences are Proton's own single edits too (CancelledExdates).
        //
        // Serialised, both still went up, one after the other, through 2.2.9: the same update
        // twice, with update emails switched on a second email to the guests about one change,
        // and one refusal counted twice, so the strikes ran out in half the syncs. Since 2.2.10
        // an event with cancelled occurrences goes up once per run, as their parent does
        // (uploadCancelledOccurrenceParent, which also writes the set back to the row once
        // Proton took it), and whichever asks second reads the first one's outcome.
        //
        // Inside the lock, an outcome a deleted occurrence's row stored in this run is read first (2.2.10, review finding
        // R2-M1 of the round-2 merge), as that row reads it: an outcome is stored only for an event that had deleted
        // occurrences, whose upload carried this row's own content too. Only without one are the full re-sync's check
        // ([noEmails], B-092 review F1), then the set, read, right before the upload reads the row, so both see the series as
        // it is when it goes up, not before the wait for the lock; when the check cannot be read, the row waits for the next
        // sync. With the set read first, an occurrence whose deletion Proton refused for good could be shown again (its row
        // removed, settleCancelledOccurrence) between that upload and this read: the set came back empty, and the series
        // went up a second time in one run. And the check read the phone, and could fail the run, for a row already sent.
        //
        // As itself only while no cancelled occurrence of it waits too ([goesUpAlone], 2.2.10, the review of the merge of
        // B-119 with the guest's deletions): the set leaves Proton's own single edits out, so an empty set no longer says
        // that none asks for the series' upload, and one that asked after an upload kept no outcome sent the series again.
        parentExdateLocks.computeIfAbsent(row.androidEventId) { Mutex() }.withLock {
            parentExdateOutcomes[row.androidEventId]?.also {
                SyncLog.d(TAG, "Event ${row.androidEventId} already went up in this run with its deleted occurrences ($it); reusing that outcome")
            } ?: noEmails()?.let { quiet ->
                val (ownExdates, ownExdateTz) = collectCancelledExdates(provider, row.androidEventId)
                if (goesUpAlone(provider, row.androidEventId, ownExdates)) {
                    uploadModifiedEvent(
                        account, provider, row.androidEventId, row.androidCalId, syncResult,
                        uploadContext, quiet,
                        extraExdates = ownExdates, extraExdateTz = ownExdateTz
                    )
                } else {
                    uploadCancelledOccurrenceParent(
                        account, provider, row.androidEventId, row.androidCalId, syncResult, uploadContext, quiet
                    ).also { parentExdateOutcomes[row.androidEventId] = it }
                }
            }
        }
    }

    /**
     * Whether event row [id] goes up as itself from [uploadOwnRow], with [exdates] (its EXDATE set) carried as it is: only
     * when the set holds no date and no cancelled occurrence of it waits for the upload ([hasPendingCancellations]).
     * Otherwise it goes up as the series of those occurrences (uploadCancelledOccurrenceParent), its outcome kept for them,
     * so the series goes up once in the run with its own change and all its new EXDATEs, whichever of its rows asks first
     * (2.2.10, the review of the merge of B-119 with the guest's deletions). Through that merge the empty set alone decided,
     * and the set leaves out Proton's own single edits (CancelledExdates): the series went up as itself with no outcome
     * kept, and a cancelled single edit of it that asked afterwards sent the series a second time when the first upload had
     * not been taken. Non-suspend.
     */
    private fun goesUpAlone(provider: ContentProviderClient, id: Long, exdates: List<String>): Boolean =
        exdates.isEmpty() && !hasPendingCancellations(provider, id)

    /**
     * Whether a live cancelled occurrence of series row [id] waits for the upload (DIRTY), one that asks for the series'
     * upload ([uploadModifiedRow]); true when that cannot be read, so the series goes the way that keeps its outcome for
     * them. Non-suspend.
     */
    private fun hasPendingCancellations(provider: ContentProviderClient, id: Long): Boolean = try {
        provider.query(
            CalendarContract.Events.CONTENT_URI, arrayOf(CalendarContract.Events._ID),
            "${CalendarContract.Events.ORIGINAL_ID} = ? AND ${CalendarContract.Events.STATUS} = ? AND " +
                "${CalendarContract.Events.DIRTY} = 1 AND ${CalendarContract.Events.DELETED} = 0",
            arrayOf(id.toString(), CalendarContract.Events.STATUS_CANCELED.toString()), null
        )?.use { it.count > 0 } ?: true
    } catch (e: Exception) {
        true
    }

    /**
     * Settle a delete Proton answered, by its operation's own verdict: HTTP 200 alone says nothing,
     * and a refused delete used to count as done.
     *
     * Deleted, or already gone (2501, also over HTTP where this run's list of the calendar lacks the event too:
     * [deletionResult]): the event's records here go, and the guests get a cancellation
     * when this delete removed it, or an earlier one of this phone's whose answer did not arrive did, at another sync or in
     * this very call (SentUpdate.deletedHere, 2.2.10, round 11; whoever deleted it elsewhere was offered to tell them by their
     * own client). Any other answer settles what is kept of the deletion (SentUpdate.afterKept; [noteDeletionNotTaken]).
     * Refused (2011 or 2026, per operation or as HTTP 400): Proton keeps the event, so it is
     * restored ([restoreRefusedDelete]) instead of its guests being told it is cancelled. Any other
     * rejection is tried twice more, then restored the same way; an HTTP error is retried next sync, and
     * fails the sync with its status where EventDeletionFailures says so ([reportDeletionNotTaken]).
     *
     * [keepRow] (2.2.10, the review of B-119): the row is no tombstone but a single edit a calendar app cancelled on this
     * phone, whose date its series' update already carried ([deleteCancelledSingleEdits]). Deleted or already gone, it
     * stays as a date cancelled on this phone (its _SYNC_ID was cleared before that update), its mapping goes and its
     * DIRTY is cleared. True then, false for every other answer. Refused for good, it stays too, until the next download
     * writes Proton's single edit over it ([restoreRefused]): deleted, the series' own occurrence showed there meanwhile
     * where the provider ignores the series' EXDATE column. A tombstone's guests are mailed by what the phone shows at
     * its occurrence (sendDeletionCancellations): none where a single edit's row went and its series' own occurrence shows
     * there again.
     */
    private suspend fun settleDeleteResponse(
        account: Account,
        provider: ContentProviderClient,
        androidEventId: Long,
        mapping: CalendarEventSyncEntity,
        calInfo: CalendarInfo,
        response: retrofit2.Response<Map<String, Any>>,
        suppressAttendeeEmails: Boolean,
        syncResult: SyncResult,
        keepRow: Boolean = false
    ): Boolean {
        val repeated = UnansweredAttempt.before(response.raw())
        // v1.4.24: include calendar ID + response body so we can tell *why* a particular event delete
        // is rejected (e.g. attendee events that need RSVP=declined instead of DELETE).
        val errorBody = if (response.isSuccessful) null else try { response.errorBody()?.string()?.take(500) } catch (_: Exception) { null }
        val protonCode = ProtonApiError.parse(errorBody)?.first
        val listed = runNotes?.onProton(mapping.protonCalendarId, mapping.protonEventId)
        val op = deletionResult(response.code(), response.body(), protonCode, listed)
        if (op != null) {
            if (!response.isSuccessful) SyncLog.i(TAG, "Proton does not find event ${mapping.protonEventId} to delete it " +
                "(HTTP ${response.code()}${ProtonApiError.describe(errorBody)}), and its calendar's list of this sync lacks it too: it is gone")
            val verdict = deleteOpVerdict(op.code, op.error)
            if (verdict == DeleteOpVerdict.REFUSED || verdict == DeleteOpVerdict.REJECTED) {
                noteDeletionSent(account, mapping, suppressAttendeeEmails, SentUpdate.afterKept(mapping.updateSent, response.code(), op.code, repeated))
            }
            when (verdict) {
                DeleteOpVerdict.DELETED, DeleteOpVerdict.ALREADY_GONE -> {
                    if (SentUpdate.deletedHere(verdict, mapping.updateSent, repeated)) {
                        SyncLog.i(TAG, "Deleted event ${mapping.protonEventId} from Proton (local id $androidEventId, opCode=${op.code ?: "none"})" +
                            if (verdict == DeleteOpVerdict.DELETED) "" else ": gone by this phone's own deletion, whose answer did not arrive")
                        // A deleted series' edited occurrences go with it: marked before anything of its own is settled.
                        if (!keepRow) markEditsDeleted(account, provider, androidEventId, mapping, suppressAttendeeEmails)
                        // The record first: whatever becomes of this run, nobody is mailed the cancellation twice.
                        if (!suppressAttendeeEmails) {
                            calendarEventSyncDao.setUpdateSent(account.name, mapping.protonEventId, null)
                            sendDeletionCancellations(account, provider, androidEventId, mapping, calInfo, keepRow)
                        }
                    } else {
                        SyncLog.i(TAG, "Event ${mapping.protonEventId} was already gone from Proton (code=${op.code}); removing it here, nobody is emailed")
                    }
                    forgetInviteRecords(mapping.protonEventId)
                    clearDeleteRejectionStrikes(deleteStrikeKey(androidEventId, mapping.protonEventId))
                    forgetEventDeletionRefusals(account.name, androidEventId)
                    calendarEventSyncDao.deleteByProtonId(account.name, mapping.protonEventId)
                    if (keepRow) clearCancelledRow(provider, account, androidEventId)
                    else removeTombstone(provider, account, androidEventId)
                    synchronized(syncResult.stats) { syncResult.stats.numDeletes++ }
                    return keepRow
                }
                DeleteOpVerdict.REFUSED -> {
                    SyncLog.w(TAG, "Proton refuses deleting event ${mapping.protonEventId} (code=${op.code} error='${ProtonApiError.clean(op.error)}'); " +
                        "restoring it on the phone, nobody is emailed")
                    restoreRefused(account, provider, mapping, androidEventId, deleteRefusalReason(), syncResult, keepRow)
                }
                DeleteOpVerdict.REJECTED -> {
                    if (bumpDeleteRejectionStrike(deleteStrikeKey(androidEventId, mapping.protonEventId), mapping.protonEventId, op)) {
                        restoreRefused(account, provider, mapping, androidEventId, op.error ?: "Proton error code ${op.code}", syncResult, keepRow)
                    } else {
                        synchronized(syncResult.stats) { syncResult.stats.numSkippedEntries++ }
                    }
                }
            }
            return false
        }
        noteDeletionNotTaken(account, mapping, suppressAttendeeEmails, response.code(), protonCode, repeated, listed)
        // v1.4.25: Code 2011 = "This calendar does not allow editing events": the event is on a
        // subscribed (Type=1) or holiday (Type=2) calendar that's read-only on Proton. 2026 ("insufficient
        // permissions") means the same for a view-only SHARE of a Type-0 calendar; without handling it the
        // tombstone was re-sent on every sync for ever. Matching is exact, because a plain contains() also
        // matches Code 20110, and throwing away a user's deletion on an unrelated error is not recoverable.
        val isReadOnlyCalendar = response.code() == 400 && errorBody != null &&
            (hasErrorCode(errorBody, 2011) || hasErrorCode(errorBody, 2026))
        if (isReadOnlyCalendar) {
            SyncLog.i(TAG, "Event ${mapping.protonEventId} is on a read-only Proton calendar (${mapping.protonCalendarId}); " +
                "restoring it on the phone")
            restoreRefused(account, provider, mapping, androidEventId, deleteRefusalReason(), syncResult, keepRow)
        } else {
            SyncLog.e(TAG, "Failed to delete event ${mapping.protonEventId} on Proton (calendar=${mapping.protonCalendarId}): HTTP ${response.code()}${ProtonApiError.describe(errorBody)}")
            // Leave the tombstone: the delete is retried next sync. Until 2.2.0 every such answer failed the run with no
            // reason, so a refusal for good read "unexpected error" at every sync for ever (EventDeletionFailures).
            reportDeletionNotTaken(account, syncResult, androidEventId, response.code(), protonCode)
        }
        return false
    }

    /**
     * Put back an event whose delete Proton refused for good. The phone only has the deleted row, which
     * cannot be undeleted, so it goes, with the mapping, and the calendar's download cursor is reset:
     * the next sync, scheduled or not, then downloads the event again as Proton has it. Without the
     * reset a scheduled sync took the unchanged-skip (a refused delete does not move Proton's cursor),
     * and the event stayed missing until the calendar next changed. The invite records stay: the event
     * and its guests still exist. The user is told, by the event's name.
     */
    private suspend fun restoreRefusedDelete(
        account: Account,
        provider: ContentProviderClient,
        mapping: CalendarEventSyncEntity,
        androidEventId: Long,
        reason: String,
        syncResult: SyncResult
    ) {
        val title = localEventTitle(provider, androidEventId)
        calendarEventSyncDao.deleteByProtonId(account.name, mapping.protonEventId)
        removeTombstone(provider, account, androidEventId)
        resetCalendarCursor(account, mapping.protonCalendarId)
        clearDeleteRejectionStrikes(deleteStrikeKey(androidEventId, mapping.protonEventId))
        // No longer a pending deletion: its HTTP refusals go, so the lasting notice no longer names it this run.
        forgetEventDeletionRefusals(account.name, androidEventId)
        // A series and its edited occurrences are separate rows with one title: name it once.
        RejectedEventNotices.addUpload(account.name, rejectedEventTitle(title) to reason, once = true)
        synchronized(syncResult.stats) { syncResult.stats.numSkippedEntries++ }
    }

    /**
     * The one-time repair of events a missing key left blank (BlankEventRepair, 2.2.9): their stored modify times are
     * cleared and their calendars' cursors too, so this run downloads and re-applies them, before its upload. Done once per account
     * (SyncPreferences.blankEventRepairKey); a provider that could not be read leaves it for the next sync. Never fails
     * the sync.
     */
    private suspend fun runBlankEventRepair(account: Account, provider: ContentProviderClient) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val key = SyncPreferences.blankEventRepairKey(account.name)
        if (prefs.getBoolean(key, false)) return
        // After a complete key load only: the downloads then decrypt, and whether the account holds a post-quantum key
        // (everything is downloaded again then, BlankEventRepair.takes) is known.
        if (SyncUtils.keysIncomplete(account.name)) {
            SyncLog.i(TAG, "Blank-event repair for ${account.name} waits for a sync with every key loaded")
            return
        }
        try {
            val postQuantum = SyncUtils.hasPostQuantumUserKey(account.name)
            val mappings = calendarEventSyncDao.getAllMappedByAccount(account.name)
            val rows = BlankEventRepair.readRows(provider, mappings.mapNotNull { it.androidEventId }) ?: return
            val blank = mappings.filter { m -> m.androidEventId?.let { rows[it] }?.let { BlankEventRepair.takes(it, postQuantum) } == true }
            // RESET_STAMP also holds the upload of such a row with an unsent edit until a download re-applied it (RepairHold, B-113).
            for (m in blank) calendarEventSyncDao.upsert(m.copy(lastModified = RepairHold.RESET_STAMP, cachedModifyTime = null))
            for (protonCalendarId in blank.map { it.protonCalendarId }.toSet()) resetCalendarCursor(account, protonCalendarId)
            prefs.edit().putBoolean(key, true).apply()
            SyncLog.i(
                TAG,
                "Blank-event repair for ${account.name}: ${blank.size} of ${mappings.size} synced event(s) are downloaded again" +
                    if (postQuantum) " (post-quantum account: all of them)" else " (those without a title)"
            )
        } catch (e: Exception) {
            SyncLog.w(TAG, "Blank-event repair for ${account.name} not done this run: ${e.message}")
        }
    }

    /**
     * The one-time repair of single edits of Proton's that a calendar app cancelled under 2.2.9 or earlier
     * (CancelledEditRepair, 2.2.10, review finding F1 of the merge of B-119): those versions sent only their date, as an
     * EXDATE of the series, and cleared the row, so the edit stayed on Proton, for the guests and on every other device.
     * The rows cancelled on this phone since their last sync (their mappings' baselines tell, by STATUS alone) are marked
     * DIRTY, so this run's upload deletes them as Proton web does, mailing the guests of an occurrence still to come its
     * cancellation and nobody else (SyncPreferences.cancelledEditQuietKey, read by [repairedRowsWaiting];
     * CancelledEditRepair.quiet). Once per account (SyncPreferences.cancelledEditRepairKey), after the download and before
     * the upload reads its rows; rows or records that could not be read leave it for the next sync. Never fails the sync.
     * Logs counts only. Non-suspend: the reads block on this IO thread.
     *
     * The record of the rows taken is written to disk (commit) before the first row is marked (review finding CAL-DL-1):
     * a mark that throws, or the process ending between the marks and the record, left rows dirty that no record named, so
     * they went up as ordinary cancellations, with emails, and no later repair found them (it takes clean rows only). A row
     * recorded but not marked falls out of the record at the upload, which keeps only the rows still waiting
     * ([repairedRowsWaiting]). A record that cannot be written marks nothing, and the next sync tries again.
     */
    private fun runCancelledEditRepair(account: Account, provider: ContentProviderClient) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val key = SyncPreferences.cancelledEditRepairKey(account.name)
        if (prefs.getBoolean(key, false)) return
        try {
            val baselines = HashMap<Long, String>()
            for (m in runBlocking { calendarEventSyncDao.getAllMappedByAccount(account.name) }) {
                val id = m.androidEventId ?: continue
                val baseline = m.sharedFingerprint ?: continue
                if (!m.cachedRecurrenceId.isNullOrBlank()) baselines[id] = baseline
            }
            val found = CancelledEditRepair.candidates(ResyncFingerprint.queryOf(provider), baselines)
            val quietKey = SyncPreferences.cancelledEditQuietKey(account.name)
            val recorded = CancelledEditRepair.parseIds(prefs.getStringSet(quietKey, null))
            if (found.isNotEmpty() && !prefs.edit().putStringSet(quietKey, CancelledEditRepair.formatIds(recorded + found)).commit()) {
                SyncLog.w(TAG, "The repair of single edits cancelled before 2.2.10 is not done this run (its record could not be written); the next sync tries again")
                return
            }
            val marked = found.filterTo(LinkedHashSet()) { CancelledEditRepair.mark(provider, account, it) }
            // A row that changed since the read is not marked: it leaves the record again.
            if (marked.size < found.size) prefs.edit().putStringSet(quietKey, CancelledEditRepair.formatIds(recorded + marked)).apply()
            prefs.edit().putBoolean(key, true).apply()
            SyncLog.i(TAG, CancelledEditRepair.summary(found.size, marked.size))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncLog.w(TAG, "The repair of single edits cancelled before 2.2.10 is not done this run (${e.javaClass.simpleName}); the next sync tries again")
        }
    }

    /**
     * An event whose deletion Proton refused for good, put back as Proton has it: a tombstone by [restoreRefusedDelete];
     * the live row of a single edit cancelled on this phone ([keepRow], deleteCancelledSingleEdit) by [restoreCancelledEdit],
     * which keeps the row for the next download to write Proton's copy over it, its Proton id written back (its deletion
     * cleared it for its series' update, readyForSeriesUpdate), its deletion's refusal count forgotten, its DIRTY cleared (it
     * is no longer a deletion to send) and shown again ([clearCancelledRow]). [seriesRefused]: it was its series' update that
     * Proton refused, and the edit's deletion never went (the log says so).
     *
     * The id back before DIRTY goes (2.2.10, review finding F1 of the merge of B-119): left without one, the clean,
     * cancelled, unmarked row was a download placeholder by every test, so the series' next download purged it
     * (purgeExdatePlaceholders) and the next deletion pass sent the edit's deletion for its mapping left without a row,
     * and until then every update of the series sent its date as an EXDATE (CancelledExdates) beside the live single edit.
     */
    private suspend fun restoreRefused(
        account: Account,
        provider: ContentProviderClient,
        mapping: CalendarEventSyncEntity,
        androidEventId: Long,
        reason: String,
        syncResult: SyncResult,
        keepRow: Boolean,
        seriesRefused: Boolean = false
    ) {
        if (!keepRow) return restoreRefusedDelete(account, provider, mapping, androidEventId, reason, syncResult)
        restoreCancelledEdit(account, provider, mapping, androidEventId, reason, syncResult, seriesRefused)
        writeSyncIdBack(provider, account, androidEventId, mapping.protonEventId)
        forgetEventDeletionRefusals(account.name, androidEventId)
        clearCancelledRow(provider, account, androidEventId, shown = true)
    }

    /** Make the next sync download [protonCalendarId] again instead of taking its unchanged-skip. */
    private suspend fun resetCalendarCursor(account: Account, protonCalendarId: String) {
        val calMapping = calendarSyncDao.getByProtonId(account.name, protonCalendarId) ?: return
        if (calMapping.lastModelEventId != null) calendarSyncDao.upsert(calMapping.copy(lastModelEventId = null))
    }

    /**
     * The re-time pass: bring event times already on the phone in line with this run's rules ([zoneRules]),
     * once per account and rule identity (TimeZoneRuleSource.retimeIdentity: the algorithm, the switch, the
     * phone's tz data, the newest tzurl release seen). Unchanged events are never downloaded again by
     * themselves (the per-event LastEditTime gate), so without this a fix of the time computation, a flip of
     * "Update time zones online" or a tz data update would never reach the events already stored.
     *
     * What it does is decided by [EventRetimePlanner] from what [EventRetimePass] reads: clean rows that differ
     * are marked (sync_tag RETIME_TAG) and their calendars' cursors cleared, so this very run downloads and
     * re-applies them through the normal path ([isRetimeDue]); dirty rows that differ are only marked and are
     * re-applied once their upload has gone (which sends Proton's own text for the times the user did not
     * touch, UploadTimes). Nothing on the phone or on Proton is written by the pass itself.
     *
     * Bookkeeping in [RetimeState]: a failure is retried at the next two syncs, then given up until the identity
     * changes; rows left unchecked because their online rules could not be had in this process make the check
     * incomplete, and it runs again in the next process. Never fails the sync. Kept out of performCalendarSync for
     * the coroutine size ceiling.
     */
    private suspend fun runRetimePass(account: Account, provider: ContentProviderClient) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val key = SyncPreferences.timeZoneRetimeKey(account.name)
        val stored = prefs.getString(key, null)
        val before = TimeZoneRuleSource.retimeIdentity(context, zoneRules)
        if (!RetimeState.shouldRun(stored, before, TimeZoneRuleSource.processToken)) return
        SyncLog.i(TAG, "Re-time: checking ${account.name}'s stored event times for $before (previously ${stored ?: "never"})")
        try {
            val entities = calendarEventSyncDao.getAllMappedByAccount(account.name)
            val outcome = EventRetimePass.evaluate(context, provider, account, entities, zoneRules)
            for (chunk in outcome.tagIds.chunked(400)) {
                calendarEventSyncDao.setSyncTag(account.name, chunk, EventRetimePlanner.RETIME_TAG)
            }
            for (protonCalendarId in outcome.calendarsToRefetch) resetCalendarCursor(account, protonCalendarId)
            // Taken again after the check: in ON mode its fetches may have seen a newer tzurl release, and the
            // rows were just checked against exactly that, unless some rules came from an older one (a CDN's stale
            // copy) or could not be had at all: then another process checks again.
            val after = TimeZoneRuleSource.retimeIdentity(context, zoneRules)
            val incomplete = outcome.unavailable > 0 || zoneRules.usedStaleOnlineRules()
            prefs.edit().putString(
                key, RetimeState.afterRun(stored, before, after, incomplete, TimeZoneRuleSource.processToken)
            ).apply()
            SyncLog.i(TAG, "Re-time: ${account.name}: ${outcome.summary}" +
                if (incomplete) " | incomplete: checked again in another process" else "")
        } catch (e: Exception) {
            val next = RetimeState.afterFailure(stored, before)
            prefs.edit().putString(key, next).apply()
            if (next == before) {
                SyncLog.w(TAG, "Re-time: ${account.name} failed ${RetimeState.MAX_FAILURES} times, not retried until the rules change: ${e.message}")
            } else {
                SyncLog.w(TAG, "Re-time: ${account.name} failed ($next), retried at the next sync: ${e.message}")
            }
        }
    }

    /**
     * After the downloads: rows written with the phone's rules while the online ones could not be had, or with
     * rules from an older tz release, make the account's re-time check run again in another process
     * ([TimeZoneRuleSource.noteDownloadFallbacks]). Non-suspend, for the coroutine size ceiling.
     */
    private fun noteZoneRuleFallbacks(account: Account) {
        TimeZoneRuleSource.noteDownloadFallbacks(context, account.name, zoneRules)
    }

    /** Why a refused delete is back, in the user's language, for the rejection notification. */
    private fun deleteRefusalReason(): String =
        context.getString(me.proton.sync.R.string.notification_events_rejected_delete)

    /**
     * Count one more rejection of a delete. Its own key, never `upload_reject_count_`: the deleted row
     * keeps the Android id of the event, and strikes left from failed updates would cut the delete short.
     * @return true on the third strike: give up.
     */
    private fun bumpDeleteRejectionStrike(strikeKey: String, protonEventId: String, op: SyncOpResult): Boolean {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val key = strikeKey
        val strike = prefs.getInt(key, 0) + 1
        if (strike >= 3) {
            SyncLog.e(TAG, "Delete of event $protonEventId rejected by Proton (code=${op.code} error='${ProtonApiError.clean(op.error)}') " +
                "- attempt $strike/3, giving up and restoring it on the phone")
            prefs.edit().remove(key).apply()
            return true
        }
        SyncLog.e(TAG, "Delete of event $protonEventId rejected by Proton (code=${op.code} error='${ProtonApiError.clean(op.error)}') " +
            "- attempt $strike/3, retrying next sync")
        prefs.edit().putInt(key, strike).apply()
        return false
    }

    private fun clearDeleteRejectionStrikes(strikeKey: String) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        if (prefs.contains(strikeKey)) prefs.edit().remove(strikeKey).apply()
    }

    /**
     * An event deleted on this phone whose deletion Proton answered with the failure [httpCode] (settleDeleteResponse).
     * The tombstone stays and the deletion is sent again at the next sync, as before. The run fails with Proton's status
     * where EventDeletionFailures says so: every time for a status about the connection or the session, and on its first
     * few syncs only for a refusal of the deletion itself, which is still sent again at every sync but fails no further
     * run. A request that threw is counted where it is caught (uploadDeletedRow). [protonCode]: the Code of Proton's
     * answer, which tells a human verification, the session's, from a refusal (2.2.10). Off the suspend functions that
     * call it, for the ART limits.
     */
    private fun reportDeletionNotTaken(account: Account, syncResult: SyncResult, androidEventId: Long, httpCode: Int, protonCode: Int?) {
        val refusals = if (EventDeletionFailures.isRefusal(httpCode, protonCode)) {
            EventDeletionFailures.recordRefusal(PreferenceManager.getDefaultSharedPreferences(context), account.name, androidEventId)
        } else 0
        if (EventDeletionFailures.failsRun(httpCode, refusals, protonCode)) {
            synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ }
            SyncUtils.recordSwallowedFailure("calendar", account.name, EventDeletionFailures.reason(httpCode))
        } else {
            SyncLog.w(
                TAG,
                "Proton refused the deletion of event $androidEventId $refusals times (HTTP $httpCode); it stays pending, " +
                    "and no longer fails the sync after ${EventDeletionFailures.MAX_REPORTED_REFUSALS}"
            )
        }
    }

    /** Forget the refusals of the deletion of [androidEventId]: Proton took it (EventDeletionFailures). */
    private fun forgetEventDeletionRefusals(accountName: String, androidEventId: Long) {
        EventDeletionFailures.forget(PreferenceManager.getDefaultSharedPreferences(context), accountName, androidEventId)
    }

    /**
     * Forget the refusals of deletions no longer pending: a deleted row that is not among this upload's rows ([dirtyRows])
     * is gone, or nobody sends it any more. Its count must not go on to a row a cleared calendar storage gives the same id.
     * A live exception row keeps its count while it is among them too (2.2.10, the review of B-119): a single edit of
     * Proton's cancelled on this phone, whose deletion goes up from its live row (deleteCancelledSingleEdit) and stays
     * pending as that row while Proton refuses it. No other live row is ever counted.
     */
    private fun pruneEventDeletionRefusals(accountName: String, dirtyRows: List<DirtyRow>) {
        val pending = HashSet<Long>()
        for (row in dirtyRows) if (row.deleted == 1 || row.originalId != null) pending.add(row.androidEventId)
        EventDeletionFailures.retain(PreferenceManager.getDefaultSharedPreferences(context), accountName) { it in pending }
    }

    /**
     * The lasting notice of events deleted on this phone whose deletion Proton refused for good (the third refusal and
     * on): posted when one joined since an upload last settled it, brought up to date while still shown when one left,
     * and withdrawn once none is left (EventDeletionFailures.notice, the contacts' rule). Each event is named as the
     * rejected-events notice names it ([rejectedEventTitle] of the deleted row's title), once per title, as a series and
     * its edited occurrences share one. What it names is kept at the end, so an upload that stopped between a third
     * refusal and this step leaves the next one to post it. The deletions stay pending. Titles appear in the
     * notification only, never in the log. Off the suspend function that calls it, for the ART limits.
     */
    private fun noticeRefusedEventDeletions(accountName: String, provider: ContentProviderClient) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val now = EventDeletionFailures.refusedForGood(prefs, accountName)
        val notice = EventDeletionFailures.notice(EventDeletionFailures.noticedIds(prefs, accountName), now) {
            SyncNotificationHelper.isEventDeletionsRefusedShown(context, accountName)
        }
        if (notice == me.proton.sync.contacts.ContactDeletionFailures.Notice.CANCEL) {
            SyncNotificationHelper.cancelEventDeletionsRefused(context, accountName)
        } else if (notice == me.proton.sync.contacts.ContactDeletionFailures.Notice.POST) {
            SyncNotificationHelper.notifyEventDeletionsRefused(
                context, accountName, now.sorted().map { rejectedEventTitle(localEventTitle(provider, it)) }.distinct()
            )
        }
        EventDeletionFailures.rememberNoticed(prefs, accountName, now)
    }

    /**
     * The strike key of a delete: the row's id while it exists, the Proton id once only the mapping is left. Only the
     * row's is counted ([bumpDeleteRejectionStrike], an event deleted on the phone). The Proton id's was the deletion
     * pass's rejection count until 2.2.0, now kept in DeletionPassRefusals: nothing writes or reads it any more, the pass
     * only clears one 2.1.0 left, and the stale-counter sweep drops it too.
     */
    private fun deleteStrikeKey(androidEventId: Long?, protonEventId: String): String =
        if (androidEventId != null) "delete_reject_count_$androidEventId" else "delete_reject_count_$protonEventId"

    /** Drop what was recorded about an event's invitations, once the event is gone. */
    private fun forgetInviteRecords(protonEventId: String) {
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .remove(SyncPreferences.eventAttendeesKey(protonEventId))
            .remove("invite_sent_$protonEventId")
            .remove("invite_failed_$protonEventId")
            .remove("invite_reask_$protonEventId")
            .remove("invite_pending_$protonEventId")
            .remove("invite_owed_$protonEventId")
            .remove("invite_removed_$protonEventId")
            .remove("invite_retry_count_$protonEventId")
            .apply()
    }

    /** Remove a deleted row for good, as sync adapter: the provider refuses it otherwise. */
    private fun removeTombstone(provider: ContentProviderClient, account: Account, androidEventId: Long) {
        try {
            provider.delete(
                ContentUris.withAppendedId(
                    SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account), androidEventId
                ),
                null, null
            )
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not remove tombstone for local event $androidEventId", e)
        }
    }

    /** An event row's title (a deleted row keeps it), empty when it cannot be read. */
    private fun localEventTitle(provider: ContentProviderClient, androidEventId: Long): String = try {
        provider.query(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, androidEventId),
            arrayOf(CalendarContract.Events.TITLE), null, null, null
        )?.use { if (it.moveToFirst()) it.getString(0) else null } ?: ""
    } catch (_: Exception) {
        ""
    }

    /**
     * Email the guests of an event this account just deleted on Proton: a cancellation built from the
     * deleted row, which Android keeps with its guests until the sync adapter removes it
     * ([deletedEventCancellation]). What is not sent now is queued ([PendingCancellations]) before the
     * event's records here go, as nothing else would be left to rebuild it from. Non-suspend.
     *
     * Since 2.2.10 (review finding F2 of the merge of B-119) the email follows what the phone shows: a single edit whose
     * row a calendar app deleted ([rowKept] false: a tombstone, not a cancelled row) while its series lives on and still
     * shows that occurrence ([deletedEditOccurrence], its date neither in the series' EXDATE column nor under a cancelled
     * row) is no deleted occurrence: the series' own occurrence is back there, on the phone and on Proton, and its guests
     * got a cancellation of it. A single edit by its row: [deletedEditOccurrence] tells nothing (UNKNOWN) of a row that is
     * no exception, and through the review of round 7 (finding F3) the check was asked only of a mapping recording a
     * RECURRENCE-ID, which one last written before 1.6.13 lacks, so the guests of such an edit got the cancellation. And a
     * cancellation that cannot be built (a row that does not read as one) is logged and left: thrown, it stopped the
     * deletion's settle, and the next sync found the event gone and mailed nobody anyway.
     */
    private fun sendDeletionCancellations(
        account: Account,
        provider: ContentProviderClient,
        androidEventId: Long,
        mapping: CalendarEventSyncEntity,
        calInfo: CalendarInfo,
        rowKept: Boolean
    ) {
        if (!deletionCancellationGoes(account, mapping, calInfo)) return
        if (!rowKept && deletedEditOccurrence(provider, androidEventId) == CancelledSingleEdits.Occurrence.BACK) {
            SyncLog.i(TAG, "No cancellation for deleted single edit ${mapping.protonEventId}: its series' own occurrence shows there again, on the phone and on Proton")
            return
        }
        try {
            mailDeletionCancellations(account, provider, androidEventId, mapping, calInfo)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncLog.w(TAG, "Not sending cancellations for deleted event ${mapping.protonEventId}: they could not be built (${e.javaClass.simpleName})")
        }
    }

    /**
     * [sendDeletionCancellations]' email itself, once it goes: to the guests Proton has for the event ([deletedEventGuests]),
     * with the times Proton has for it ([DeletedEventTimes]) and one SEQUENCE above Proton's, all of which the run's download
     * brought to the deleted row's records when the event changed on Proton since the last sync ([writeFetchedEventRows];
     * 2.2.10, review finding R9CAL-REV-1). Non-suspend.
     */
    private fun mailDeletionCancellations(
        account: Account,
        provider: ContentProviderClient,
        androidEventId: Long,
        mapping: CalendarEventSyncEntity,
        calInfo: CalendarInfo
    ) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        // An event this account organised in Proton may have no record here, yet its guests were invited (by
        // Proton's own client), and a record this app keeps itself may lack one added there: the deleted event's own guest
        // rows then, as its last sync left them.
        val onRow = readAttendees(provider, androidEventId).map { it.email }
        val guests = deletedEventGuests(
            recorded = prefs.getStringSet(SyncPreferences.eventAttendeesKey(mapping.protonEventId), null),
            onRow = onRow,
            asSynced = GuestBaseline.asSynced(mapping.guestFingerprint, GuestBaseline.of(onRow, guestOwnAddresses(account.name)))
        )
        if (guests.isEmpty()) return
        val userAddrs = keyManager.getAddressEmails(account.name)
        val calendarMemberEmail = memberForUser(calInfo.members, userAddrs)?.email ?: account.name
        val excludeEmails = userAddrs.map { it.lowercase() }.toSet() + calendarMemberEmail.lowercase()
        val recipients = guests.filter { it.lowercase() !in excludeEmails }
        if (recipients.isEmpty()) return

        val tomb = try { readEventRow(provider, androidEventId) } catch (e: Exception) {
            SyncLog.w(TAG, "Could not read deleted event $androidEventId: ${e.message}")
            null
        }
        // The UID the guests received. Never an invented one: readEventRow makes one up for a row
        // without UID, and a cancellation naming it would cancel nothing.
        val uid = mapping.cachedUid?.takeIf { it.isNotBlank() } ?: storedEventUid(provider, androidEventId)
        if (tomb == null || uid == null) {
            SyncLog.w(TAG, "Not sending cancellations for deleted event ${mapping.protonEventId}: " +
                (if (tomb == null) "the deleted row could not be read" else "its UID is unknown"))
            return
        }
        // An override whose RECURRENCE-ID cannot be rebuilt (an unlinked exception row: no ORIGINAL_ID) would
        // go out as a cancellation of the whole series, which is what its UID names. Say nothing instead.
        val parts = buildIcalParts(tomb, emptyList(), null, null, null)
        if (parts.recurrenceIdStr.isEmpty() && mapping.cachedRecurrenceId != null) {
            SyncLog.w(TAG, "Not sending cancellations for deleted event ${mapping.protonEventId}: it is one occurrence " +
                "of a series and the phone no longer says which one")
            return
        }
        // The times Proton, and so every guest, has for it: the deleted row may still hold older ones, or the phone's own.
        val times = DeletedEventTimes.of(
            mapping.cachedDtStartLine, mapping.cachedDtEndLine, mapping.cachedRrule,
            row = DeletedEventTimes(tomb.dtStartMillis, parts.effectiveDtEndMillis, tomb.allDay == 1, tomb.timezone, parts.rruleStr),
            record = mapping.cachedTimes
        )
        val event = deletedEventCancellation(
            uid = uid, summary = tomb.title, location = tomb.location, dtStart = times.startMillis,
            effectiveDtEnd = times.endMillis, allDay = times.allDay, timezone = times.timezone,
            rruleLine = times.rruleLine, recurrenceIdLine = parts.recurrenceIdStr, organizer = calendarMemberEmail,
            organizerName = inviteOrganizerName(mapping.cachedOrganizerLine, account), storedSequence = mapping.sequence,
            userAddresses = userAddrs,
            recipients = recipients, sharedEventId = mapping.cachedSharedEventId
        )
        sendOrQueueCancellations(account, prefs, event, event.attendees, wholeEvent = true, "deleted event ${mapping.protonEventId}")
    }

    /**
     * Whether the deletion of the event of [mapping] in calendar [calInfo] mails its guests a cancellation
     * ([sendDeletionCancellations], and the series' update of a single edit deleted on the phone, exdatesToldApartOf): the
     * cancellations switch is on, and this account organises the event on a calendar it owns (Proton's OWNER /
     * SUPER_OWNER bits on this account's own member): deleting an invitation, or an event of a calendar merely shared with
     * this account, must not email anybody's guests. The recorded guest list is keyed by the Proton event id, which two
     * accounts on this phone share for a calendar they both have, so this check cannot be left to the fallback.
     * Non-suspend.
     */
    private fun deletionCancellationGoes(account: Account, mapping: CalendarEventSyncEntity, calInfo: CalendarInfo): Boolean {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        if (!prefs.getBoolean(SyncPreferences.sendCalendarCancellationsKey(account.name), false)) return false
        if (mapping.cachedIsOrganizer != 1 || !ownsCalendar(account, calInfo)) {
            SyncLog.d(TAG, "No cancellations for event ${mapping.protonEventId}: not this account's own event to cancel")
            return false
        }
        return true
    }

    /**
     * The UID stored on an event row: its own, or for an edited occurrence its series' (as the guests
     * received it). Null when neither is stored.
     */
    private fun storedEventUid(provider: ContentProviderClient, androidEventId: Long): String? = try {
        provider.query(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, androidEventId),
            arrayOf(CalendarContract.Events.UID_2445, CalendarContract.Events.ORIGINAL_ID), null, null, null
        )?.use { c ->
            if (!c.moveToFirst()) return@use null
            val own = c.getString(0)?.takeIf { it.isNotBlank() }
            val parentId = if (c.isNull(1)) null else c.getLong(1)
            val parentUid = parentId?.let { id ->
                provider.query(
                    ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id),
                    arrayOf(CalendarContract.Events.UID_2445), null, null, null
                )?.use { p -> if (p.moveToFirst()) p.getString(0)?.takeIf { it.isNotBlank() } else null }
            }
            // Still cut from the start, as through 2.2.9, not as a new event's UID now is (EventUid, B-033): this answers
            // only for a mapping without a cached UID, which every create, update and download has recorded since 1.3.83,
            // so only for an event last synced before that, by versions that cut from the start (1.2.48 on). A row on
            // Proton holds Proton's UID anyway (written back after its create, or downloaded), which no cut changes.
            (parentUid ?: own)?.take(SyncConstants.MAX_UID_LENGTH)
        }
    } catch (_: Exception) {
        null
    }

    /**
     * Send [event]'s cancellation to [recipients], and queue whoever it did not reach
     * ([PendingCancellations]) so a later sync sends it again. Non-suspend.
     */
    private fun sendOrQueueCancellations(
        account: Account,
        prefs: android.content.SharedPreferences,
        event: CalendarInviteSender.EventInfo,
        recipients: List<CalendarInviteSender.AttendeeInfo>,
        wholeEvent: Boolean,
        what: String
    ) {
        if (recipients.isEmpty()) return
        val inviteSender = CalendarInviteSender(
            apiClient, account.name, keyManager,
            includeTitleInSubject = prefs.getBoolean(SyncPreferences.inviteSubjectIncludeTitleKey(account.name), false)
        )
        // Safe: runs on Dispatchers.IO via SyncUtils.runUninterruptible, not UI thread
        val failed = try {
            runBlocking { inviteSender.sendCancellations(event, recipients, wholeEvent) }.failed
        } catch (e: Exception) {
            SyncLog.w(TAG, "Failed to send cancellations for $what: ${e.message}")
            recipients.map { it.email.lowercase() }.toSet()
        }
        if (failed.isEmpty()) return
        val now = System.currentTimeMillis()
        val entry = PendingCancellations.firstFailure(
            PendingCancellations.of(event, recipients.filter { it.email.lowercase() in failed }, wholeEvent), now
        )
        PendingCancellationStore.update(prefs, account.name) { PendingCancellations.enqueue(it, entry) }
        SyncLog.w(TAG, "Cancellation for $what did not reach ${failed.joinToString(", ")}; queued, next attempt " +
            "in ${PendingCancellations.backoffMillis(1) / 60_000} min")
    }

    /**
     * Send the queued cancellations whose turn has come ([PendingCancellations]): at most
     * [PendingCancellations.MAX_PER_RUN] per run, at the start of each upload that may email (never in a
     * forced sync), so a failed cancellation goes out with a later sync of any kind. Switched-off
     * cancellation emails drop the queue. Non-suspend.
     */
    private fun retryPendingCancellations(account: Account, provider: ContentProviderClient) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val queued = PendingCancellationStore.read(prefs, account.name)
        if (queued.isEmpty()) return
        if (!prefs.getBoolean(SyncPreferences.sendCalendarCancellationsKey(account.name), false)) {
            PendingCancellationStore.update(prefs, account.name) { emptyList() }
            SyncLog.i(TAG, "Cancellation emails are switched off: dropped ${queued.size} queued cancellation(s)")
            return
        }
        val now = System.currentTimeMillis()
        val due = PendingCancellations.due(queued, now)
        if (due.isEmpty()) {
            SyncLog.d(TAG, "${queued.size} queued cancellation(s), none due yet")
            return
        }
        val userAddrs = keyManager.getAddressEmails(account.name)
        if (userAddrs.isEmpty()) {
            SyncLog.w(TAG, "${due.size} queued cancellation(s) wait: this account's addresses are not known yet")
            return
        }
        val ownAddrs = userAddrs.map { it.lowercase() }.toSet()
        val inviteSender = CalendarInviteSender(
            apiClient, account.name, keyManager,
            includeTitleInSubject = prefs.getBoolean(SyncPreferences.inviteSubjectIncludeTitleKey(account.name), false)
        )
        for (entry in due) {
            // A guest who is on the event again must not be told it was cancelled: their invitation and this
            // cancellation would race, and the event would vanish from their calendar.
            // Not known when the phone's events could not be read: the entry waits, no attempt counted.
            val guestsNow = currentGuestsOfUid(account, provider, entry.uid, entry.recurrenceIdLine) ?: continue
            val target = entry.copy(recipients = entry.recipients.filter { normalizeGuestEmail(it.email) !in guestsNow })
            if (target.recipients.isEmpty()) {
                SyncLog.i(TAG, "Dropping the queued cancellation to ${entry.recipients.joinToString(", ") { it.email }}: " +
                    "they are guests of this ${if (entry.recurrenceIdLine.isNullOrBlank()) "event" else "occurrence"} again")
                PendingCancellationStore.update(prefs, account.name) { q -> q.filter { it.key != entry.key } }
                continue
            }
            val names = target.recipients.joinToString(", ") { it.email }
            val next = if (entry.organizer.lowercase() !in ownAddrs) {
                SyncLog.w(TAG, "Dropping the queued cancellation to $names: it was to be sent from ${entry.organizer}, " +
                    "which is no longer an address of this account")
                null
            } else {
                val event = PendingCancellations.eventOf(target, userAddrs)
                SyncLog.i(TAG, "Retrying the cancellation to $names (attempt ${entry.attempts + 1}/${PendingCancellations.MAX_ATTEMPTS})")
                // Safe: runs on Dispatchers.IO via SyncUtils.runUninterruptible, not UI thread
                val failed = try {
                    runBlocking { inviteSender.sendCancellations(event, event.attendees, target.wholeEvent) }.failed
                } catch (e: Exception) {
                    target.recipients.map { it.email.lowercase() }.toSet()
                }
                val after = PendingCancellations.afterAttempt(target, failed, System.currentTimeMillis())
                if (after != null && PendingCancellations.isExhausted(after, now)) {
                    SyncLog.w(TAG, "Giving up the cancellation to ${after.recipients.joinToString(", ") { it.email }} " +
                        "after ${after.attempts} attempts")
                    null
                } else after
            }
            // Against the queue as it stands now: another upload may have queued or purged recipients meanwhile.
            PendingCancellationStore.update(prefs, account.name) { q ->
                val merged = PendingCancellations.mergeAfterAttempt(q.firstOrNull { it.key == entry.key }, target, next)
                q.filter { it.key != entry.key } + listOfNotNull(merged)
            }
        }
    }

    /**
     * Who is a guest of the event with this UID RIGHT NOW, used to decide whether a queued cancellation is still
     * owed: it skips whoever is back.
     *
     * [recurrenceIdLine] makes it occurrence-aware, and that is the whole point. An occurrence's queued
     * entry carries its PARENT's UID, because that is the UID the iTIP message must use, so asking by UID
     * alone returned the guests of the whole series: they were always still guests, the cancellation was
     * always dropped as "they are guests of this event again", and nobody was ever told that one
     * occurrence had been called off. With a line given, only a LIVE override of that same instance
     * counts (ICalUtils.sameOccurrence): by the line the upload builds from its row, or by the one its
     * mapping records.
     *
     * The mapping's since 2.2.10 (round 9, review finding R9CAL-REV-3): a single edit the download could not link to its
     * series has no ORIGINAL_ID to build a line from, and once its queued cancellations carried the recorded line, such a
     * row counted for nobody, so a guest back on that occurrence was told that it was canceled.
     *
     * Only [account]'s own rows (2.2.10, found with that finding): on a phone with a guest's account beside the organiser's,
     * the guest's copy of the event, which still lists everybody, made each queued cancellation read as answered, and it was
     * dropped unsent.
     *
     * A cancelled row counts for nobody (2.2.10, the review of B-119): its guests were called off with it. A single edit
     * deleted on Proton from its cancelled row keeps that row on the phone (settleDeleteResponse's keepRow), whose guests
     * would otherwise read as guests of the occurrence again, and a queued cancellation of it would be dropped unsent.
     *
     * Null when the rows or their guests could not be read: whether anybody is back is not known then, and the cancellation
     * waits for the next sync (2.2.10; read as nobody before, it went to a guest who was).
     */
    private fun currentGuestsOfUid(
        account: Account,
        provider: ContentProviderClient,
        uid: String,
        recurrenceIdLine: String?
    ): Set<String>? = try {
        val wanted = recurrenceIdLine?.trim().orEmpty()
        val rows = ArrayList<Pair<Long, String?>>()
        val cursor = provider.query(
            // As the account's sync adapter, so the provider gives the rows of this account's calendars alone.
            SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account),
            arrayOf(
                CalendarContract.Events._ID,
                CalendarContract.Events.ORIGINAL_ID,
                CalendarContract.Events.ORIGINAL_INSTANCE_TIME,
                CalendarContract.Events.ORIGINAL_ALL_DAY,
                CalendarContract.Events.EVENT_TIMEZONE
            ),
            "${CalendarContract.Events.UID_2445} = ? AND ${CalendarContract.Events.DELETED} = 0 AND " +
                "(${CalendarContract.Events.STATUS} IS NULL OR ${CalendarContract.Events.STATUS} != ?)",
            arrayOf(uid, CalendarContract.Events.STATUS_CANCELED.toString()), null
        ) ?: throw IllegalStateException("no cursor for the event's rows")
        cursor.use { c ->
            while (c.moveToNext()) {
                // The line the upload writes for a linked single edit, in the zone it writes (readEventRow normalises it).
                val rowLine = if (c.isNull(1) || c.isNull(2)) null else ICalUtils.recurrenceIdLine(
                    c.getLong(2), c.getInt(3) == 1, ICalUtils.normalizeTimezone(c.getString(4) ?: "UTC")
                )
                rows.add(c.getLong(0) to rowLine)
            }
        }
        val ids = rows.filter { (id, rowLine) ->
            wanted.isEmpty() || ICalUtils.sameOccurrence(rowLine, wanted) || ICalUtils.sameOccurrence(recordedRecurrenceId(account, id), wanted)
        }.map { it.first }
        ids.flatMap { id ->
            (readAttendeesOrNull(provider, id) ?: throw IllegalStateException("no guests for row $id")).map { normalizeGuestEmail(it.email) }
        }.toSet()
    } catch (e: Exception) {
        SyncLog.w(TAG, "Could not read the current guests of a queued cancellation: ${e.message}")
        null
    }

    /** The RECURRENCE-ID line the mapping of event row [rowId] records (ICalUtils.cachedRecurrenceIdLine), "" for none. Non-suspend. */
    private fun recordedRecurrenceId(account: Account, rowId: Long): String =
        ICalUtils.cachedRecurrenceIdLine(runBlocking { calendarEventSyncDao.getByAndroidId(account.name, rowId) }?.cachedRecurrenceId)

    /**
     * Settle a cancelled occurrence once its parent's EXDATE upload has ended ([cancelledRowAction]):
     * accepted clears the row, pending keeps it for the next sync, and a refusal for good shows the
     * occurrence again, as Proton and every other device still have it (the refusal was reported).
     *
     * A guest's cancelled single edit whose own deletion went up (GuestExclusions, 2.2.10) settles by that answer instead
     * ([editSettles], [settleEditDeletion]), whatever the series' outcome says. An organiser's single edit the phone
     * cancelled never comes here: [sendCancelledSingleEdits] takes it out of the run's rows first.
     */
    private fun settleCancelledOccurrence(
        provider: ContentProviderClient,
        account: Account,
        rowId: Long,
        parentId: Long,
        outcome: UploadOutcome?
    ) {
        editSettles.remove(rowId)?.let { own ->
            if (own == CancelledRowAction.KEEP_PENDING) {
                SyncLog.w(TAG, "Cancelled single edit $rowId of parent $parentId stays pending: its deletion did not reach Proton, retrying next sync")
            } else {
                clearCancelledRow(provider, account, rowId, shown = own == CancelledRowAction.RESTORE)
            }
            return
        }
        val row = if (outcome == UploadOutcome.GAVE_UP) cancelledRowExdates(provider, rowId, parentId)
            else CancelledRow(null, null, false)
        var action = cancelledRowAction(outcome, row.exdate, row.parentExdateColumn)
        if (action == CancelledRowAction.RESTORE && row.onProton) {
            // This row is Proton's own single edit of the series, not a local-only exclusion. Deleting it here
            // would leave its sync mapping without a row, which the next sync reads as "deleted on the phone"
            // and then deletes that edit on Proton as well: the occurrence would come back everywhere at the
            // series' time, with the edit's own content lost. Leave the row as it is instead.
            SyncLog.w(TAG, "Occurrence $rowId of parent $parentId is Proton's own single edit, so it stays as it is " +
                "although its deletion was refused")
            action = CancelledRowAction.CLEAR_DIRTY
        }
        when (action) {
            CancelledRowAction.CLEAR_DIRTY -> clearCancelledRow(provider, account, rowId)
            CancelledRowAction.KEEP_PENDING -> SyncLog.w(TAG, "Cancelled occurrence $rowId stays pending: the EXDATE " +
                "update of parent $parentId did not reach Proton, retrying next sync")
            CancelledRowAction.RESTORE -> try {
                provider.delete(
                    ContentUris.withAppendedId(SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account), rowId),
                    null, null
                )
                SyncLog.w(TAG, "Proton kept occurrence $rowId of parent $parentId (its deletion was refused for good); " +
                    "showing it again on the phone")
            } catch (e: Exception) {
                SyncLog.w(TAG, "Could not show refused-deleted occurrence $rowId again; it stays pending", e)
            }
        }
    }

    /** What [settleCancelledOccurrence] needs about a cancelled occurrence row. */
    private class CancelledRow(val exdate: String?, val parentExdateColumn: String?, val onProton: Boolean)

    /** A cancelled occurrence's EXDATE value, its parent's EXDATE column, and whether it is an event of its own on Proton. */
    private fun cancelledRowExdates(provider: ContentProviderClient, rowId: Long, parentId: Long): CancelledRow = try {
        var parentTz = "UTC"
        var parentColumn: String? = null
        provider.query(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, parentId),
            arrayOf(CalendarContract.Events.EVENT_TIMEZONE, CalendarContract.Events.EXDATE), null, null, null
        )?.use { c ->
            if (c.moveToFirst()) {
                parentTz = ICalUtils.normalizeTimezone(c.getString(0) ?: "UTC")
                parentColumn = c.getString(1)
            }
        }
        var onProton = false
        val rowExdate = provider.query(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, rowId),
            arrayOf(
                CalendarContract.Events.ORIGINAL_INSTANCE_TIME,
                CalendarContract.Events.ORIGINAL_ALL_DAY,
                CalendarContract.Events._SYNC_ID
            ), null, null, null
        )?.use { c ->
            if (!c.moveToFirst()) null else {
                onProton = !c.isNull(2) && c.getString(2).isNotBlank()
                if (c.isNull(0)) null else exdateValueFor(c.getLong(0), !c.isNull(1) && c.getInt(1) == 1, parentTz)
            }
        }
        CancelledRow(rowExdate, parentColumn, onProton)
    } catch (e: Exception) {
        SyncLog.w(TAG, "Could not read cancelled occurrence $rowId: ${e.message}")
        CancelledRow(null, null, false)
    }

    /**
     * Upload the parent of a cancelled occurrence with the complete EXDATE set, and once Proton accepted
     * it, write that set back to the local parent row so every calendar app hides the excluded
     * occurrences, not just the app that created the exception.
     *
     * Only once accepted: the write-back used to follow any outcome, so an upload Proton refused for
     * good still hid the occurrence on the phone for ever while Proton, and every other device, kept it,
     * under a notification saying the change was not saved. While pending, the cancelled row itself
     * hides the occurrence; a refusal shows it again ([settleCancelledOccurrence]).
     *
     * Called once per parent per run (see the caller's lock): all its cancelled occurrences want the same
     * upload, and since 2.2.10 so does the parent's own row when it is dirty too (uploadModifiedRow), which
     * sent the same update a second time before. Never throws but for a cancellation - a failure is reported
     * ([uploadThrew], as the parent's own upload reports one: through 2.2.9 every failure here failed every
     * sync for as long as it lasted) and returns [UploadOutcome.RETRY], which keeps every one of those
     * occurrences pending for the next sync.
     *
     * Since 2.2.10 a series waiting for the answer to its collision prompt waits with its deleted occurrences
     * ([beforeParentUpload]): their upload sent the series' own row, the change the prompt asks about included, as if the
     * user had chosen "Keep mine". And a series this account was invited to (GuestExclusions) sends nothing for them: Proton
     * keeps no guest's exclusion of a plain occurrence, and the answer it used to send again is no part of a deletion. It
     * goes up only for its own change (an answer, this member's reminders), and its deleted occurrences are kept on the
     * phone, a deleted single edit sent as Proton web sends it ([keepGuestExclusions]). The set leaves out Proton's own
     * single edits (CancelledExdates, B-119): with no date in it the series goes up only for its own change
     * ([parentUpdateGoes]). A single edit this account organises that the phone cancelled is no longer one of those once
     * its deletion began ([sendCancelledSingleEdits] calls this for its series first, then deletes the edit).
     */
    private suspend fun uploadCancelledOccurrenceParent(
        account: Account,
        provider: ContentProviderClient,
        parentId: Long,
        androidCalId: Long,
        syncResult: SyncResult,
        uploadContext: CalendarUploadContext,
        suppressAttendeeEmails: Boolean
    ): UploadOutcome = try {
        // The mapping as it is before the upload: whether the upload saved a new one is told by comparing, never by the
        // two clocks (Proton's stamp against this phone's time), which a phone running ahead got wrong. With its IsOrganizer
        // read from Proton where it records none (2.2.10): who organises the series decides the way of its deleted dates.
        val mappingBefore = withKnownOrganizer(account, parentId, syncResult)
        val guest = GuestExclusions.isGuestCopy(mappingBefore?.cachedIsOrganizer)
        val before = beforeParentUpload(account, provider, parentId, mappingBefore, syncResult)
        // Collect ALL cancelled exceptions for this parent to build complete EXDATE
        val (exdates, exdateTz) = collectCancelledExdates(provider, parentId)
        val outcome = before ?: if (!parentUpdateGoes(provider, parentId, exdates.size, guest)) UploadOutcome.DONE else uploadModifiedEvent(
            account, provider, parentId, androidCalId, syncResult, uploadContext, suppressAttendeeEmails,
            extraExdates = exdates, extraExdateTz = exdateTz
        )

        if (guest) {
            // A guest's series: its deleted occurrences are kept on the phone once its own upload, if any, went through.
            keepGuestExclusions(account, provider, parentId, uploadContext, mappingBefore, outcome, before == null, suppressAttendeeEmails, syncResult)
        } else {
            // Write EXDATE back to local parent event in CalendarContract
            // so ALL calendar apps (Google, Samsung) see the exclusion, not just
            // the app that created the exception.
            if (outcome == UploadOutcome.DONE && exdates.isNotEmpty()) {
                // This app's own write into a series the full re-sync prepared, which went up as the re-sync's: stamped again
                // after it, so the series' own row, which this run reads again right before it goes up, stays the re-sync's
                // (B-092 review F1, 2.2.10). A series changed since the press is not, and goes up as in any sync.
                val resyncRestamp = if (suppressAttendeeEmails) resyncRecordToRestamp(provider, account, parentId) else null
                // Only when it adds an exclusion (2.2.10), with the row's whole expansion set (writeParentExdates).
                if (writeParentExdates(provider, account, parentId, exdates)) {
                    if (resyncRestamp != null) restampOwnWrite(provider, account, parentId, resyncRestamp, "its cancelled dates written back into it")
                    // The upload re-baselined the shared fingerprint BEFORE this write-back, so it lacks the
                    // new EXDATE, and the next reminder-only edit would look like a shared change (emailing
                    // every guest). Only when the upload itself saved the mapping (it differs from the one before).
                    // From what went up with those dates in it, never from the row, which may hold an edit made since
                    // (2.2.10, round 11): recorded, that edit would have passed for the version both sides have. A new
                    // series' create notes it too (review finding R13-CAL-2: its record lacked the dates until the next
                    // upload or download of the series, so a reminder edit mailed its guests and a change on Proton asked).
                    val parentMapping = calendarEventSyncDao.getByAndroidId(account.name, parentId)
                    val sent = runNotes?.takeSent(parentId)?.withExdates(exdates)
                    if (parentMapping != null && parentMapping != mappingBefore && sent != null) {
                        calendarEventSyncDao.upsert(
                            parentMapping.copy(sharedFingerprint = sent.fingerprint, cachedTimes = sent.times)
                        )
                    }
                }
            }
            outcome
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        // Never counted as the event's failure (2.2.10), as in uploadModifiedRow: a cancelled sync is nothing it did.
        throw e
    } catch (e: Exception) {
        SyncLog.e(TAG, "Failed to upload the EXDATE update of parent $parentId", e)
        uploadThrew(account, syncResult, parentId, "Could not send a deleted occurrence to Proton: ${e.message}", e)
        UploadOutcome.RETRY
    }

    /**
     * [exdates], the cancelled dates series [parentId]'s update sent ([uploadCancelledOccurrenceParent]), written back into
     * its EXDATE column as the sync adapter, so every calendar app sees the exclusions, not just the app that cancelled the
     * occurrences. Only when it adds one (2.2.10): an event whose own edit went up too, with occurrences deleted at earlier
     * syncs, has them in its row already, and a write that changes nothing would only mark the row anew for providers that
     * do so, and re-baseline it for nothing. The write carries the row's whole expansion set as it reads it then, and only
     * while the row still holds it (EventExpansion.update, 2.2.10): an update without DTSTART leaves the provider's instances
     * as they were. True when it wrote; a failure is logged. Non-suspend, off the upload's suspend function.
     */
    private fun writeParentExdates(provider: ContentProviderClient, account: Account, parentId: Long, exdates: Collection<String>): Boolean = try {
        var count = 0
        val written = EventExpansion.update(provider, account, parentId) { row ->
            val existing = row[CalendarContract.Events.EXDATE]
            val all = CancelledExdates.merged(existing, exdates)
            count = all.size
            if (all.size > CancelledExdates.merged(existing, emptyList()).size) mapOf(CalendarContract.Events.EXDATE to all.joinToString(",")) else null
        } > 0
        if (written) SyncLog.d(TAG, "Wrote EXDATE back to local parent $parentId: $count exclusions")
        written
    } catch (e: Exception) {
        SyncLog.w(TAG, "Failed to write EXDATE to local parent $parentId: ${e.message}")
        false
    }

    /**
     * The outcome of the upload of series [parentId] ([mapping]) that its deleted occurrences ask for, when it does not go
     * up (2.2.10), else null:
     *  - [UploadOutcome.RETRY] while the series waits for the answer to its collision prompt (EventConflictGuard): its
     *    deleted occurrences wait with it, as its own row does (readDirtyRows holds that one out). Their upload sent the
     *    series' row, the change the prompt asks about included, as if "Keep mine" had been chosen. Counted as skipped,
     *    failing no run: the prompt is the way out. Those waiting for the upload keep no open Local to Remote full
     *    re-sync's record either ([heldForAnswer], review finding F1 of round 7).
     *  - [UploadOutcome.DONE] for a series this account was invited to (GuestExclusions) whose own row has nothing to send:
     *    Proton keeps no guest's exclusion of a plain occurrence, and the answer it used to send again is no part of a
     *    deletion. Its own change (an answer, this member's reminders) still goes up.
     *  - [UploadOutcome.RETRY] while who organises the series is not known: its mapping records no IsOrganizer, and Proton's
     *    copy could not be read ([withKnownOrganizer], 2.2.10). Its deleted dates wait for the next sync.
     * Null otherwise: the series goes up with its EXDATE set. A single edit this account organises that the phone cancelled
     * is no part of this: [sendCancelledSingleEdits] sends its series' update and then its deletion, before the run's other
     * uploads. Non-suspend.
     */
    private fun beforeParentUpload(
        account: Account,
        provider: ContentProviderClient,
        parentId: Long,
        mapping: CalendarEventSyncEntity?,
        syncResult: SyncResult
    ): UploadOutcome? {
        val protonId = mapping?.protonEventId ?: return null
        if (EventConflictGuard.isHeld(context, account.name, protonId)) {
            SyncLog.i(TAG, "Deleted occurrences of event $parentId (protonId=$protonId) wait: the event waits for the answer to its collision prompt")
            synchronized(syncResult.stats) { syncResult.stats.numSkippedEntries++ }
            heldForAnswer(account) { waitingOccurrences(provider, parentId) }
            return UploadOutcome.RETRY
        }
        // Who organises it could not be read from Proton (withKnownOrganizer, 2.2.10): its deleted dates wait for the next sync.
        if (mapping.cachedIsOrganizer == null) return UploadOutcome.RETRY
        if (GuestExclusions.isGuestCopy(mapping.cachedIsOrganizer)) return if (!isRowDirty(provider, parentId)) UploadOutcome.DONE else null
        return null
    }

    /**
     * The rows of series row [parentId]'s cancelled occurrences that wait for the upload (dirty, live, cancelled:
     * GuestExclusions.readPending), whoever organises it: those that wait with it for the answer to its collision prompt
     * ([beforeParentUpload], [heldForAnswer]). Null when they cannot be read. Non-suspend.
     */
    private fun waitingOccurrences(provider: ContentProviderClient, parentId: Long): List<Long>? =
        GuestExclusions.readPending(provider, parentId)?.map { it.id }

    /**
     * Series row [rowId]'s mapping (null when it has none), with its IsOrganizer read from Proton where it records none, a
     * mapping from before the app cached it ([readProtonCopy], 2.2.10; cached there as the download caches it): until then
     * a guest's series with deleted occurrences took the organiser's way, and its answer went up again for them. As it is
     * when that could not be read, which the caller then waits for ([beforeParentUpload]). Non-suspend: the reads block
     * on this IO thread, off uploadCancelledOccurrenceParent's state machine.
     */
    private fun withKnownOrganizer(account: Account, rowId: Long, syncResult: SyncResult): CalendarEventSyncEntity? {
        val mapping = runBlocking { calendarEventSyncDao.getByAndroidId(account.name, rowId) }
        if (mapping == null || mapping.cachedIsOrganizer != null) return mapping
        return readProtonCopy(account, mapping, rowId, syncResult).mapping ?: mapping
    }

    /** Whether row [id] waits for an upload of its own (DIRTY); true when it cannot be read, so no upload is skipped for it. */
    private fun isRowDirty(provider: ContentProviderClient, id: Long): Boolean = try {
        provider.query(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id), arrayOf(CalendarContract.Events.DIRTY), null, null, null
        )?.use { c -> !c.moveToFirst() || c.isNull(0) || c.getInt(0) != 0 } ?: true
    } catch (e: Exception) {
        true
    }

    /**
     * Whether series [parentId]'s update goes up for its cancelled occurrences ([uploadCancelledOccurrenceParent]) with
     * [dates] dates in its EXDATE set: always with one. With none (2.2.10, B-119: the cancelled rows that asked are Proton's
     * own single edits, which the set leaves out, CancelledExdates) only for the series' own change, while its row waits for
     * an upload of its own ([isRowDirty]): that upload is the run's one upload of the series, whichever of its rows asks
     * first (the review of the merge of B-119 with the guest's deletions: an empty set answered DONE and sent nothing, and
     * the series' own row then read that outcome as its own upload and waited a sync). Logs the organiser's line, not a
     * guest's ([guest]). Non-suspend.
     */
    private fun parentUpdateGoes(provider: ContentProviderClient, parentId: Long, dates: Int, guest: Boolean): Boolean {
        val goes = dates > 0 || isRowDirty(provider, parentId)
        if (!guest) SyncLog.i(TAG, CancelledExdates.uploadLine(parentId, dates, goes))
        return goes
    }

    /**
     * How each cancelled single edit of a guest's series settles, by row, once its own deletion went up or waits
     * ([settleEditDeletion], [guestEditCancelled]): read once by [settleCancelledOccurrence], whatever the series' outcome
     * says for its other rows.
     */
    private val editSettles = java.util.concurrent.ConcurrentHashMap<Long, CancelledRowAction>()

    /**
     * The deleted occurrences of [parentId], a series this account was invited to ([series], GuestExclusions, 2.2.10), once
     * its own upload, if it had one (an answer), went through ([outcome] DONE; any other is returned as it is, and every
     * row waits with it). Nothing of the series goes up for them:
     *  - a single edit cancelled on the phone goes up as Proton web deletes it ([guestEditCancelled]);
     *  - every plain occurrence is the guest's own exclusion (GuestExclusions.ownOf), marked so the download keeps it,
     *    unless the series' EXDATE column holds it already: then it is a placeholder of one of Proton's exclusions that the
     *    phone marked as changed, and it is only settled;
     *  - every value of those not yet in the series' EXDATE column is written into it ([writeGuestColumn]), as the organiser's
     *    path writes back the set Proton took, so the calendar apps that read the column hide them too.
     * Returns [UploadOutcome.DONE]: every row settles by it (settleCancelledOccurrence), a single edit by its own answer.
     * [ownSent]: the series' own change went up in this call (its row waited for an upload of its own), which the log says.
     * Non-suspend: its requests block on this IO thread. Throws what a provider write throws, which the caller reports.
     */
    private fun keepGuestExclusions(
        account: Account,
        provider: ContentProviderClient,
        parentId: Long,
        uploadContext: CalendarUploadContext,
        series: CalendarEventSyncEntity?,
        outcome: UploadOutcome,
        ownSent: Boolean,
        suppressAttendeeEmails: Boolean,
        syncResult: SyncResult
    ): UploadOutcome {
        if (series == null || outcome != UploadOutcome.DONE) return outcome
        val row = readSeriesExclusions(provider, parentId)
        val pending = GuestExclusions.readPending(provider, parentId)
        if (row == null || pending == null) {
            SyncLog.w(TAG, "Deleted occurrences of event $parentId (a guest's copy) wait: the series or its occurrences could not be read")
            return UploadOutcome.RETRY
        }
        // Deleted on the phone itself: its own deletion goes up, and nothing of it is left to keep an occurrence out of.
        if (row.deleted) return UploadOutcome.DONE
        val zone = row.zone
        val held = GuestExclusions.instantsOf(row.column, zone, row.allDay)
        val excluded = ArrayList<GuestExclusions.Pending>()
        for (edit in pending.filter { it.onProton }) {
            if (guestEditCancelled(account, provider, uploadContext, series, edit, syncResult)) excluded.add(edit)
        }
        val edits = excluded.size
        val own = GuestExclusions.ownOf(pending, held)
        val marked = GuestExclusions.mark(provider, account, own.filter { !it.marked }.map { it.id })
        excluded.addAll(own)
        val added = excluded.filter { it.instance !in held }.map { guestExdateValue(it.instance, it.allDay, zone) }
        val written = writeGuestColumn(account, provider, parentId, row.column, added, suppressAttendeeEmails)
        SyncLog.i(
            TAG,
            "Event $parentId is a guest's copy: ${pending.size} deleted occurrence(s) waited, $marked newly kept on this phone " +
                "(Proton keeps no guest's exclusion of an occurrence), $edits single edit(s) deleted on Proton as its web does, " +
                (if (ownSent) "the series' own change went up apart from them" else "nothing else sent") +
                if (written) "; its EXDATE column now holds them" else ""
        )
        return UploadOutcome.DONE
    }

    /**
     * A series row's EXDATE column, the zone its values are written in (normalised), whether the row is a tombstone, and
     * whether the series is all-day (its values name dates, GuestExclusions.instantsOf).
     */
    private class SeriesExclusions(val column: String?, val zone: String, val deleted: Boolean, val allDay: Boolean)

    /** Series row [id]'s [SeriesExclusions], or null when it cannot be read. */
    private fun readSeriesExclusions(provider: ContentProviderClient, id: Long): SeriesExclusions? = try {
        provider.query(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id),
            arrayOf(
                CalendarContract.Events.EXDATE, CalendarContract.Events.EVENT_TIMEZONE, CalendarContract.Events.DELETED,
                CalendarContract.Events.ALL_DAY
            ),
            null, null, null
        )?.use { c ->
            if (!c.moveToFirst()) null
            else SeriesExclusions(
                c.getString(0), ICalUtils.normalizeTimezone(c.getString(1) ?: "UTC"), !c.isNull(2) && c.getInt(2) == 1,
                !c.isNull(3) && c.getInt(3) == 1
            )
        }
    } catch (e: Exception) {
        null
    }

    /**
     * [added] written into series row [seriesId]'s EXDATE column ([column], as read), where it lacks one of them
     * (GuestExclusions.columnWith), as the sync adapter: the calendar apps that read the column hide those occurrences too.
     * The series' baseline follows (EventConflictGuard): this app wrote what the phone keeps, which no upload sends, and
     * left unrecorded it made the next answer given while the organiser changed the event a collision about a change nobody
     * made. Stamped again for an open Local to Remote full re-sync the series still belongs to ([suppressAttendeeEmails],
     * as the organiser's write-back is, B-092 review F1). The write carries the row's whole expansion set as it reads it
     * then, and only while the row still holds it (EventExpansion.update, 2.2.10): an update without DTSTART leaves the
     * provider's instances as they were. True when it wrote. Non-suspend.
     */
    private fun writeGuestColumn(
        account: Account,
        provider: ContentProviderClient,
        seriesId: Long,
        column: String?,
        added: List<String>,
        suppressAttendeeEmails: Boolean
    ): Boolean {
        if (GuestExclusions.columnWith(column, added) == null) return false
        val resyncRestamp = if (suppressAttendeeEmails) resyncRecordToRestamp(provider, account, seriesId) else null
        // The baseline follows only where the row is the recorded version until this write (2.2.10, round 11), or a clean one
        // of a mapping without a record: a change of the series' own is a collision with or without these dates, and recorded
        // with them it passed for what both sides have.
        val mapping = runBlocking { calendarEventSyncDao.getByAndroidId(account.name, seriesId) }
        val before = EventConflictGuard.readSharedValues(provider, seriesId)
        val recorded = before != null && if (mapping?.sharedFingerprint == null) !isRowDirty(provider, seriesId)
        else EventConflictGuard.fingerprintOf(before) == mapping.sharedFingerprint
        val written = EventExpansion.update(provider, account, seriesId) { row ->
            GuestExclusions.columnWith(row[CalendarContract.Events.EXDATE], added)?.let { mapOf(CalendarContract.Events.EXDATE to it) }
        }
        if (written == 0) return false
        if (resyncRestamp != null) restampOwnWrite(provider, account, seriesId, resyncRestamp, "its deleted occurrences written into it")
        if (mapping != null && before != null && recorded) {
            val held = GuestExclusions.columnWith(before[EventConflictGuard.COLUMN_EXDATE], added) ?: before[EventConflictGuard.COLUMN_EXDATE]
            val now = EventAsRead(before.mapIndexed { i, value -> if (i == EventConflictGuard.COLUMN_EXDATE) held else value })
            runBlocking { calendarEventSyncDao.upsert(mapping.copy(sharedFingerprint = now.fingerprint, cachedTimes = now.times)) }
        }
        return true
    }

    /** Proton's answer to a guest's deletion of a single edit ([sendGuestEditDeletion]): the verdict, its Code and Error, and the HTTP status. */
    private class GuestEditAnswer(val verdict: GuestExclusions.EditVerdict, val code: Int?, val error: String?, val http: Int)

    /**
     * A single edit of [series], a series this account was invited to, that the phone cancelled ([edit], its pending row;
     * GuestExclusions, 2.2.10): sent as Proton web deletes it ([sendGuestEditDeletion]) and its row settled by the answer
     * ([settleEditDeletion]): taken or gone, the row becomes the guest's own exclusion. True when the occurrence stays
     * excluded on the phone. Left alone (false, settled with the series): an edit Proton itself cancelled that the phone
     * marked as changed (its row is as last synced, GuestExclusions.cancelledOnPhone; or, where its mapping records no
     * baseline, Proton's copy is cancelled too, readProtonCopy), and one Proton web deletes without an exclusion (not a
     * Proton-to-Proton invitation). Non-suspend.
     */
    private fun guestEditCancelled(
        account: Account,
        provider: ContentProviderClient,
        uploadContext: CalendarUploadContext,
        series: CalendarEventSyncEntity,
        edit: GuestExclusions.Pending,
        syncResult: SyncResult
    ): Boolean {
        val stored = runBlocking { calendarEventSyncDao.getByAndroidId(account.name, edit.id) } ?: return false
        // What the mapping does not record (IsOrganizer, the baseline: one from before either was) is read from Proton's
        // copy first (2.2.10): through the review of the merge of B-119 such an edit was left alone, settled with nothing sent.
        // Not read, it waits; gone from Proton, the deletion pass decides. A single edit by its row (a pending exception row
        // with an event of its own on Proton), not by its mapping's RECURRENCE-ID, which one last written before 1.6.13
        // lacks: through the review of round 7 (finding F3) such an edit was settled with nothing sent.
        val copy = if (stored.cachedIsOrganizer != null && stored.sharedFingerprint != null) null
            else readProtonCopy(account, stored, edit.id, syncResult)
        if (copy != null && copy.mapping == null) {
            if (!copy.gone) editSettles[edit.id] = CancelledRowAction.KEEP_PENDING
            return false
        }
        val mapping = copy?.mapping ?: stored
        if (!GuestExclusions.isGuestSingleEdit(mapping.cachedIsOrganizer, singleEdit = true)) return false
        if (!GuestExclusions.cancelledOnPhone(EventConflictGuard.fingerprintLocalRow(provider, edit.id), mapping.sharedFingerprint, copy?.cancelled)) return false
        // Waiting for the answer to its collision prompt: neither side moves until then, as for any upload of it.
        if (EventConflictGuard.isHeld(context, account.name, mapping.protonEventId)) {
            editSettles[edit.id] = CancelledRowAction.KEEP_PENDING
            return false
        }
        val answer = sendGuestEditDeletion(account, uploadContext, mapping.protonEventId, series.protonEventId, edit.instance, edit.id, syncResult)
            ?: return false
        return settleEditDeletion(account, provider, edit.id, mapping, answer, syncResult)
    }

    /**
     * Settle cancelled single edit [rowId] of a series this account was invited to ([mapping], its own) by Proton's answer to
     * the guest's deletion of it ([answer]), recorded for its settle, which the series' outcome does not decide ([editSettles]):
     *  - taken, or gone from Proton already: its mapping and records go, its row is unlinked (no _SYNC_ID) and becomes the
     *    guest's own exclusion (GuestExclusions.MARK), which the phone keeps whatever the guest's copy on Proton holds
     *    later, and settles now;
     *  - refused for good (2011, 2026, or a third refusal of another kind): Proton keeps it, so the next download writes
     *    Proton's single edit over the row again ([restoreCancelledEdit]) and the user is told;
     *  - any other refusal, and an answer about the connection or the session: the row stays pending. A refusal over HTTP
     *    also fails the run with Proton's status, as a deleted row's does (reportDeletionNotTaken); through the review of
     *    2.2.10's guest deletions its first two runs ended as successful with no reason.
     * An organiser's single edit cancelled on the phone goes another way: its series' update first, then its deletion as a
     * deleted row's ([deleteCancelledSingleEdits]). True when taken or gone. Non-suspend.
     */
    private fun settleEditDeletion(
        account: Account,
        provider: ContentProviderClient,
        rowId: Long,
        mapping: CalendarEventSyncEntity,
        answer: GuestEditAnswer,
        syncResult: SyncResult
    ): Boolean {
        val strikeKey = deleteStrikeKey(rowId, mapping.protonEventId)
        editSettles[rowId] = when (answer.verdict) {
            GuestExclusions.EditVerdict.TAKEN, GuestExclusions.EditVerdict.GONE -> {
                clearDeleteRejectionStrikes(strikeKey)
                forgetInviteRecords(mapping.protonEventId)
                runBlocking { calendarEventSyncDao.deleteByProtonId(account.name, mapping.protonEventId) }
                provider.update(
                    ContentUris.withAppendedId(SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account), rowId),
                    ContentValues().apply {
                        putNull(CalendarContract.Events._SYNC_ID)
                        put(GuestExclusions.MARK_COLUMN, GuestExclusions.MARK)
                    },
                    null, null
                )
                CancelledRowAction.CLEAR_DIRTY
            }
            GuestExclusions.EditVerdict.REFUSED -> {
                restoreCancelledEdit(account, provider, mapping, rowId, deleteRefusalReason(), syncResult)
                CancelledRowAction.RESTORE
            }
            GuestExclusions.EditVerdict.REJECTED -> if (bumpDeleteRejectionStrike(strikeKey, mapping.protonEventId, SyncOpResult(answer.code, answer.error))) {
                restoreCancelledEdit(account, provider, mapping, rowId, answer.error ?: "Proton error code ${answer.code}", syncResult)
                CancelledRowAction.RESTORE
            } else {
                synchronized(syncResult.stats) { syncResult.stats.numSkippedEntries++ }
                if (answer.http !in 200..299) reportDeletionNotTaken(account, syncResult, rowId, answer.http, answer.code)
                CancelledRowAction.KEEP_PENDING
            }
            GuestExclusions.EditVerdict.RETRY -> CancelledRowAction.KEEP_PENDING
        }
        return answer.verdict == GuestExclusions.EditVerdict.TAKEN || answer.verdict == GuestExclusions.EditVerdict.GONE
    }

    /**
     * A cancelled single edit whose deletion Proton refused for good: a guest's ([settleEditDeletion]), or one this account
     * organises, its series' update refused ([seriesRefused]: its own deletion was never sent) or its own deletion
     * ([restoreRefused], 2.2.10). Proton keeps it, so its mapping is set to download again (and its calendar's cursor), and
     * the next download writes Proton's copy over the row, which shows the occurrence again as Proton and every other
     * device have it; the user is told why ([reason]). Non-suspend.
     */
    private fun restoreCancelledEdit(
        account: Account,
        provider: ContentProviderClient,
        mapping: CalendarEventSyncEntity,
        rowId: Long,
        reason: String,
        syncResult: SyncResult,
        seriesRefused: Boolean = false
    ) {
        SyncLog.w(
            TAG,
            if (seriesRefused) "Proton keeps single edit ${mapping.protonEventId} (row $rowId): it refused the update of its series that its deletion waits for; it is downloaded again"
            else "Proton keeps single edit ${mapping.protonEventId} (row $rowId) whose deletion it refused; it is downloaded again"
        )
        runBlocking {
            // Nothing of a deletion is waited for any more: Proton has the event (SentUpdate, review finding R11-REV-4).
            calendarEventSyncDao.upsert(mapping.copy(lastModified = 0, cachedModifyTime = null, updateSent = null))
            resetCalendarCursor(account, mapping.protonCalendarId)
        }
        clearDeleteRejectionStrikes(deleteStrikeKey(rowId, mapping.protonEventId))
        RejectedEventNotices.addUpload(account.name, rejectedEventTitle(localEventTitle(provider, rowId)) to reason, once = true)
        synchronized(syncResult.stats) { syncResult.stats.numSkippedEntries++ }
    }

    /**
     * The deletion of single edit [editProtonId] of series [seriesProtonId], which this account was invited to, as Proton
     * web sends it (GuestExclusions, 2.2.10; getAttendeeDeleteSingleEditPayload): the series read from Proton, its calendar
     * card with the occurrence that started at [instance] excluded (GuestExclusions.attendeeCard), signed with this
     * account's member address of the calendar, and PUT .../events/{editProtonId}/attendee_delete_single_edit. Proton
     * deletes the single edit itself and keeps the exclusion in the guest's copy of the series. [rowId] is the row the
     * failures count for. An answer about the connection or the session fails the run with its status and waits
     * (reportUploadNotTaken); an exception goes to the caller.
     *
     * Null when nothing goes up, as Proton web sends nothing of the kind: the calendar is not this account's own (an
     * invitation of a calendar's owner, shared with this account), the series is gone from Proton (the deletion pass sees
     * to it), Proton says this account organises it, it is no Proton-to-Proton invitation (web deletes those single edits
     * without an exclusion), no member of the calendar is this account's, or the series has no DTSTART to write the
     * exclusion in.
     *
     * One at a time per series ([guestEditLocks], the read and the PUT together; 2.2.10, the review of the guest's
     * deletions): the PUT replaces the guest's whole signed card of the series, which Proton stores as sent, so two
     * deletions of one series that both read the card before either PUT went stored the second one's exclusion alone, and
     * the series' occurrence of the first came back on the guest's Proton web and other devices. The phone's deleted rows
     * of one series take its row lock as well (guestEditDeletedLocked, the parent's in uploadModifiedRow); this lock also
     * holds where the series' row is not known. Non-suspend: its requests block on this IO thread.
     */
    private fun sendGuestEditDeletion(
        account: Account,
        uploadContext: CalendarUploadContext,
        editProtonId: String,
        seriesProtonId: String,
        instance: Long,
        rowId: Long,
        syncResult: SyncResult
    ): GuestEditAnswer? {
        if (!ownsCalendar(account, uploadContext.calInfo)) return null
        val calendarId = uploadContext.protonCalendarId
        synchronized(guestEditLocks.computeIfAbsent(account.name + "\n" + seriesProtonId) { Any() }) {
            val read = runBlocking { apiClient.getCalendarEvent(account.name, calendarId, seriesProtonId) }
            if (!read.isSuccessful) {
                val errorBody = try { read.errorBody()?.string() } catch (_: Exception) { null } ?: "no body"
                val error = ProtonApiError.parse(errorBody)
                if (error?.first == 2501) return null
                // Read as the deletion's own answer: a refusal counts the deletion's strikes, a passing failure waits.
                val verdict = GuestExclusions.editVerdict(read.code(), error?.first)
                SyncLog.w(TAG, "Could not read series $seriesProtonId to delete its single edit $editProtonId: HTTP ${read.code()}${ProtonApiError.describe(errorBody)} -> $verdict")
                if (verdict == GuestExclusions.EditVerdict.RETRY) {
                    reportUploadNotTaken(account, syncResult, rowId, read.code(), errorBody, "read a repeating event from Proton", null)
                }
                return GuestEditAnswer(verdict, error?.first, error?.second, read.code())
            }
            val series = read.body()?.event ?: return null
            if (series.isOrganizer != 0 || series.isProtonProtonInvite != 1) {
                SyncLog.i(TAG, "Single edit $editProtonId: its series is no Proton-to-Proton invitation of this account's, so Proton keeps no exclusion for it")
                return null
            }
            val email = ownMember(uploadContext.calInfo.members, keyManager.getAddressEmails(account.name))?.email ?: return null
            val card = GuestExclusions.attendeeCard(
                prodIdLine = "PRODID:${ICalUtils.PRODID}",
                uid = series.uid,
                sharedSigned = series.sharedEvents.firstOrNull { it.type == 2 }?.data,
                calendarSigned = series.calendarEvents.firstOrNull { it.type == 2 }?.data,
                instance = instance,
                now = ICalUtils.formatTimestamp(System.currentTimeMillis())
            ) ?: return null
            val body = com.google.gson.Gson().toJson(mapOf(
                "CalendarEventContent" to listOf(mapOf("Type" to 2, "Data" to card, "Signature" to keyManager.sign(account.name, email, card)))
            )).toRequestBody("application/json; charset=utf-8".toMediaType())
            val response = runBlocking { apiClient.attendeeDeleteSingleEdit(account.name, calendarId, editProtonId, body) }
            val errorBody = if (response.isSuccessful) null else try { response.errorBody()?.string() } catch (_: Exception) { null }
            val error = ProtonApiError.parse(errorBody)
            val code = if (response.isSuccessful) (response.body()?.get("Code") as? Number)?.toInt() else error?.first
            val verdict = GuestExclusions.editVerdict(response.code(), code)
            SyncLog.i(TAG, "Deletion of single edit $editProtonId of series $seriesProtonId (this account a guest): HTTP ${response.code()} code=${code ?: "none"} -> $verdict")
            if (verdict == GuestExclusions.EditVerdict.RETRY) {
                reportUploadNotTaken(account, syncResult, rowId, response.code(), errorBody ?: "no body", "delete an occurrence of an invitation on Proton", null)
            }
            return GuestEditAnswer(verdict, code, error?.second, response.code())
        }
    }

    /** One lock per account and series for [sendGuestEditDeletion]: the read of the guest's card and its PUT go together. */
    private val guestEditLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    /**
     * [guestEditDeleted] under its series' lock ([parentExdateLocks], keyed by the series' row: the tombstone's ORIGINAL_ID,
     * else the row its ORIGINAL_SYNC_ID's mapping names), the one the series' own upload and its cancelled occurrences take
     * (2.2.10, the review of the guest's deletions). The deleted rows go up three at a time, so two deleted single edits of
     * one series read the guest's card of the series at once, and the second PUT dropped the first one's exclusion; and the
     * series' EXDATE column and mapping that excludeOccurrence reads and writes were written meanwhile by the series' own
     * upload (an answer) or by its other occurrences. A series not on the phone takes no row lock; its deletions still go
     * one at a time ([sendGuestEditDeletion]).
     */
    private suspend fun guestEditDeletedLocked(
        account: Account,
        provider: ContentProviderClient,
        row: DirtyRow,
        mapping: CalendarEventSyncEntity,
        uploadContext: CalendarUploadContext,
        parentExdateLocks: java.util.concurrent.ConcurrentHashMap<Long, Mutex>,
        suppressAttendeeEmails: Boolean,
        syncResult: SyncResult
    ): Boolean {
        val seriesId = row.originalId
            ?: row.originalSyncId?.takeIf { it.isNotBlank() }?.let { calendarEventSyncDao.getByProtonId(account.name, it)?.androidEventId }
            ?: return guestEditDeleted(account, provider, row, mapping, uploadContext, suppressAttendeeEmails, syncResult)
        return parentExdateLocks.computeIfAbsent(seriesId) { Mutex() }.withLock {
            guestEditDeleted(account, provider, row, mapping, uploadContext, suppressAttendeeEmails, syncResult)
        }
    }

    /**
     * A single edit of a series this account was invited to, deleted on the phone ([row], its tombstone; [mapping], its
     * own): sent as Proton web deletes it ([sendGuestEditDeletion], GuestExclusions, 2.2.10) instead of the plain deletion,
     * which removed the edit and left the series' occurrence there, on Proton and on the phone. True when this settled the
     * tombstone or left it for the next sync; false when nothing of the kind goes up (see [sendGuestEditDeletion]): the
     * plain deletion follows, as Proton web sends it for those. Taken (or gone from Proton already), the tombstone and the
     * mapping go and the occurrence stays excluded on the phone as the guest's own exclusion ([excludeOccurrence]);
     * refused, the event comes back as for any refused deletion (restoreRefusedDelete); a refusal over HTTP that is tried
     * again fails the run with Proton's status, as a deleted row's does (reportDeletionNotTaken). Called under the series'
     * lock ([guestEditDeletedLocked]). Non-suspend.
     */
    private fun guestEditDeleted(
        account: Account,
        provider: ContentProviderClient,
        row: DirtyRow,
        mapping: CalendarEventSyncEntity,
        uploadContext: CalendarUploadContext,
        suppressAttendeeEmails: Boolean,
        syncResult: SyncResult
    ): Boolean {
        val seriesProtonId = row.originalSyncId?.takeIf { it.isNotBlank() } ?: return false
        val occurrence = readOccurrence(provider, row.androidEventId) ?: return false
        val answer = try {
            sendGuestEditDeletion(account, uploadContext, mapping.protonEventId, seriesProtonId, occurrence.instance, row.androidEventId, syncResult)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // As the plain deletion's request that threw: the tombstone stays for the next sync, the run names the cause.
            SyncLog.e(TAG, "Network error deleting single edit ${mapping.protonEventId}", e)
            synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ }
            SyncUtils.recordSwallowedFailure("calendar", account.name, "Could not send a deleted event to Proton", e)
            return true
        } ?: return false
        val strikeKey = deleteStrikeKey(row.androidEventId, mapping.protonEventId)
        when (answer.verdict) {
            GuestExclusions.EditVerdict.TAKEN, GuestExclusions.EditVerdict.GONE -> {
                forgetInviteRecords(mapping.protonEventId)
                clearDeleteRejectionStrikes(strikeKey)
                forgetEventDeletionRefusals(account.name, row.androidEventId)
                runBlocking { calendarEventSyncDao.deleteByProtonId(account.name, mapping.protonEventId) }
                removeTombstone(provider, account, row.androidEventId)
                excludeOccurrence(account, provider, row.androidCalId, seriesProtonId, occurrence, suppressAttendeeEmails)
                synchronized(syncResult.stats) { syncResult.stats.numDeletes++ }
            }
            GuestExclusions.EditVerdict.REFUSED ->
                runBlocking { restoreRefusedDelete(account, provider, mapping, row.androidEventId, deleteRefusalReason(), syncResult) }
            GuestExclusions.EditVerdict.REJECTED ->
                if (bumpDeleteRejectionStrike(strikeKey, mapping.protonEventId, SyncOpResult(answer.code, answer.error))) {
                    runBlocking {
                        restoreRefusedDelete(account, provider, mapping, row.androidEventId, answer.error ?: "Proton error code ${answer.code}", syncResult)
                    }
                } else {
                    synchronized(syncResult.stats) { syncResult.stats.numSkippedEntries++ }
                    if (answer.http !in 200..299) reportDeletionNotTaken(account, syncResult, row.androidEventId, answer.http, answer.code)
                }
            GuestExclusions.EditVerdict.RETRY -> {}
        }
        return true
    }

    /** A deleted single edit's occurrence: its start, ORIGINAL_ALL_DAY and its series' row (ORIGINAL_ID, when known). */
    private class DeletedOccurrence(val instance: Long, val allDay: Boolean, val seriesRowId: Long?)

    /** The occurrence row [id] (a tombstone too) stands for, or null when it cannot be read or names none. */
    private fun readOccurrence(provider: ContentProviderClient, id: Long): DeletedOccurrence? = try {
        provider.query(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id),
            arrayOf(CalendarContract.Events.ORIGINAL_INSTANCE_TIME, CalendarContract.Events.ORIGINAL_ALL_DAY, CalendarContract.Events.ORIGINAL_ID),
            null, null, null
        )?.use { c ->
            if (!c.moveToFirst() || c.isNull(0)) null
            else DeletedOccurrence(c.getLong(0), !c.isNull(1) && c.getInt(1) == 1, if (c.isNull(2)) null else c.getLong(2))
        }
    } catch (e: Exception) {
        null
    }

    /**
     * Keep [occurrence] of series [seriesProtonId] hidden on the phone after its single edit's row went
     * ([guestEditDeleted]): a cancelled row at its start, clean and marked as the guest's own exclusion
     * (GuestExclusions.MARK), and its value in the series' EXDATE column ([writeGuestColumn]). Without it the provider showed
     * the series' own occurrence there again at once. A failure is logged: the next download of the series writes the
     * exclusion the guest's copy on Proton holds now. Non-suspend.
     */
    private fun excludeOccurrence(
        account: Account,
        provider: ContentProviderClient,
        androidCalId: Long,
        seriesProtonId: String,
        occurrence: DeletedOccurrence,
        suppressAttendeeEmails: Boolean
    ) {
        try {
            val seriesId = occurrence.seriesRowId ?: runBlocking { calendarEventSyncDao.getByProtonId(account.name, seriesProtonId) }?.androidEventId ?: return
            val series = readSeriesExclusions(provider, seriesId)?.takeIf { !it.deleted } ?: return
            val column = series.column
            val zone = series.zone
            provider.insert(
                SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account),
                ContentValues().apply {
                    put(CalendarContract.Events.CALENDAR_ID, androidCalId)
                    put(CalendarContract.Events.ORIGINAL_SYNC_ID, seriesProtonId)
                    put(CalendarContract.Events.ORIGINAL_ID, seriesId)
                    put(CalendarContract.Events.ORIGINAL_INSTANCE_TIME, occurrence.instance)
                    put(CalendarContract.Events.ORIGINAL_ALL_DAY, if (occurrence.allDay) 1 else 0)
                    put(CalendarContract.Events.STATUS, CalendarContract.Events.STATUS_CANCELED)
                    put(CalendarContract.Events.DTSTART, occurrence.instance)
                    put(CalendarContract.Events.ALL_DAY, if (occurrence.allDay) 1 else 0)
                    put(CalendarContract.Events.EVENT_TIMEZONE, if (occurrence.allDay) "UTC" else zone)
                    put(CalendarContract.Events.DTEND, occurrence.instance + if (occurrence.allDay) SyncConstants.ONE_DAY_MS else SyncConstants.ONE_HOUR_MS)
                    put(CalendarContract.Events.DIRTY, 0)
                    put(GuestExclusions.MARK_COLUMN, GuestExclusions.MARK)
                }
            )
            if (occurrence.instance !in GuestExclusions.instantsOf(column, zone, series.allDay)) {
                writeGuestColumn(account, provider, seriesId, column, listOf(guestExdateValue(occurrence.instance, occurrence.allDay, zone)), suppressAttendeeEmails)
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not keep the deleted occurrence of series $seriesProtonId hidden until its next download: ${e.message}")
        }
    }

    /**
     * Collect ORIGINAL_INSTANCE_TIME from the cancelled exception events of a parent that make its EXDATE set
     * ([CancelledExdates]: the user's own deletions and the download's placeholders, live; since 2.2.10, B-119, never
     * Proton's own cancelled single edit, an event of its own there).
     * Returns a list of EXDATE strings (VALUE=DATE for all-day, TZID for timed).
     */
    private fun collectCancelledExdates(
        provider: ContentProviderClient,
        parentAndroidId: Long
    ): Pair<List<String>, String> {
        val exdates = mutableListOf<String>()
        val (selection, args) = CancelledExdates.selection(parentAndroidId)
        val cursor = provider.query(
            CalendarContract.Events.CONTENT_URI,
            arrayOf(
                CalendarContract.Events.ORIGINAL_INSTANCE_TIME, // 0
                CalendarContract.Events.ORIGINAL_ALL_DAY,       // 1
                CalendarContract.Events.EVENT_TIMEZONE           // 2
            ),
            selection, args,
            null
        ) ?: return Pair(exdates, "UTC")

        // Also read the parent's timezone for proper EXDATE formatting
        var parentTz = "UTC"
        try {
            val parentCursor = provider.query(
                ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, parentAndroidId),
                arrayOf(CalendarContract.Events.EVENT_TIMEZONE),
                null, null, null
            )
            parentCursor?.use { pc ->
                if (pc.moveToFirst()) parentTz = ICalUtils.normalizeTimezone(pc.getString(0) ?: "UTC")
            }
        } catch (_: Exception) { /* Intentional: parent timezone lookup failed — UTC default already set */ }

        cursor.use { c ->
            while (c.moveToNext()) {
                // No original instance time names no occurrence: read as 0 it went up as an EXDATE of 1970-01-01.
                if (c.isNull(0)) continue
                // The parent's zone: Proton requires localized datetimes.
                exdates.add(exdateValueFor(c.getLong(0), !c.isNull(1) && c.getInt(1) == 1, parentTz))
            }
        }
        SyncLog.d(TAG, "Collected ${exdates.size} cancelled EXDATEs for parent $parentAndroidId (tz=$parentTz): $exdates")
        return Pair(exdates, parentTz)
    }

    /**
     * Handle a per-operation rejection from the events/sync endpoint (HTTP 200 but op
     * Code != 1000/1001). These are server validation verdicts (2xxx codes) and usually
     * permanent, but a few resolve on their own (stale SharedKeyPacket after a passphrase
     * rotation, concurrent remote edits) — so keep the dirty flag for up to three
     * consecutive sync rounds before giving up. Without a cap a permanently-rejected
     * event re-uploads on every sync forever (battery + API load); with an immediate
     * clear a recoverable one is silently dropped. Mirrors the invite 3-strike pattern.
     *
     * One refusal is final at once: Proton does not let this account change the guest list, which is
     * the case on every calendar the user is only a member of ([isAttendeeListRefusal]). Proton's own
     * clients never send such an upload, because they offer no guests there; a calendar app on the
     * phone does. The same payload can never succeed, so it is not retried, and the user is told in
     * their own language what happened instead of reading Proton's English text. The event stays on
     * the phone: after a refused CREATE it exists nowhere else.
     *
     * [sharedBaseline] and [guestsMatchServer] let an UPDATE that changed nothing but this member's own
     * reminders or colour pass quietly: those were already saved on their own endpoint before the
     * shared update was refused, so there is nothing to report.
     *
     * [row]: what went up. An edit the user saved since is no part of the version Proton refused, so it keeps the event
     * pending when that is given up ([clearSentEdit], 2.2.10, round 11).
     *
     * @return true when the event was given up (the third rejection, or an attendee-list refusal).
     */
    private fun handleUploadOpRejection(
        provider: ContentProviderClient,
        account: Account,
        androidEventId: Long,
        row: LocalEventRow,
        opCode: Int,
        opError: String?,
        phase: String,
        syncResult: SyncResult,
        sharedBaseline: String? = null,
        guestsMatchServer: Boolean = false,
        personalSaved: Boolean = true
    ): Boolean {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val retryKey = "upload_reject_count_$androidEventId"
        if (isAttendeeListRefusal(opCode, opError)) {
            val calendarName = localCalendarNameForEvent(provider, androidEventId)
            val personalOnly = phase == "Update" && guestsMatchServer && sharedBaseline != null &&
                sharedBaseline == row.asRead.fingerprint
            if (personalOnly && !personalSaved && !ownPartGivenUp(androidEventId, phase)) {
                synchronized(syncResult.stats) { syncResult.stats.numSkippedEntries++ }
                return false
            }
            prefs.edit().remove(retryKey).apply()
            clearSentEdit(provider, account, androidEventId, row.asRead)
            // Given up: no longer an upload waiting, so its HTTP refusals go too (EventUploadRefusals, 2.2.10), and a "Keep
            // mine" answer that chose it (round 9).
            forgetEventUploadRefusals(account.name, androidEventId)
            retireKeepMine(account, androidEventId)
            synchronized(syncResult.stats) { syncResult.stats.numSkippedEntries++ }
            if (personalOnly) {
                SyncLog.i(TAG, "$phase of event $androidEventId on ${me.proton.sync.LogNames.calendar(calendarName, null)} " +
                    "changed only this member's reminders or colour${if (personalSaved) ", which are saved" else ""}; " +
                    "Proton does not let this account change the event itself (code=$opCode), so nothing else was sent")
                if (!personalSaved) reportUnsavedPersonalPart(account, row.title)
                return true
            }
            // Measured 2026-09-21: this is not limited to guest-list changes. A title-only edit to an
            // event that HAS guests, on a calendar shared to this account, is refused with 2011 just the
            // same. Only the organiser may change such an event; guest-free events on the same calendar
            // upload fine.
            SyncLog.w(TAG, "$phase refused (code=$opCode): only the organiser may change an event that has " +
                "guests on ${me.proton.sync.LogNames.calendar(calendarName, null)}. Keeping event $androidEventId on the " +
                "phone and not retrying it.")
            RejectedEventNotices.addUpload(account.name, rejectedEventTitle(row.title) to attendeeRefusalReason(phase))
            return true
        }
        val retryCount = prefs.getInt(retryKey, 0) + 1
        val gaveUp = retryCount >= 3
        if (gaveUp) {
            SyncLog.e(TAG, "$phase rejected by server (code=$opCode error='${ProtonApiError.clean(opError)}') for event " +
                "$androidEventId - attempt $retryCount/3, giving up (clearing dirty flag)")
            prefs.edit().remove(retryKey).apply()
            val settled = clearSentEdit(provider, account, androidEventId, row.asRead)
            forgetEventUploadRefusals(account.name, androidEventId)
            retireKeepMine(account, androidEventId)
            // Record for the aggregated "couldn't sync" notification, with the server's raw
            // reason (falls back to the bare op-code when the API returns no error string).
            // Not for an event the user changed while this attempt ran (2.2.10, round 11): it stays pending as it is
            // now, and that version gets its attempts from the start.
            val reason = opError?.takeIf { it.isNotBlank() } ?: "Proton error code $opCode"
            if (settled) RejectedEventNotices.addUpload(account.name, rejectedEventTitle(row.title) to reason)
        } else {
            SyncLog.e(TAG, "$phase rejected by server (code=$opCode error='${ProtonApiError.clean(opError)}') for event " +
                "$androidEventId - attempt $retryCount/3, keeping dirty flag for retry")
            prefs.edit().putInt(retryKey, retryCount).apply()
        }
        synchronized(syncResult.stats) { syncResult.stats.numSkippedEntries++ }
        return gaveUp
    }

    /**
     * This member's reminders or colour of event row [rowId], the only thing its edit changed, could not be saved: whether the
     * edit is given up, as it is the third time. Until then it stays for the next sync. [phase] names the upload in the log.
     * Counted with the rejections of the event's uploads ([handleUploadOpRejection]). Non-suspend.
     */
    private fun ownPartGivenUp(rowId: Long, phase: String): Boolean {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val key = "upload_reject_count_$rowId"
        val attempt = prefs.getInt(key, 0) + 1
        if (attempt < 3) {
            SyncLog.w(TAG, "$phase of event $rowId: this member's reminders or colour could not be saved (attempt $attempt/3), keeping it for the next sync")
            prefs.edit().putInt(key, attempt).apply()
            return false
        }
        SyncLog.w(TAG, "$phase of event $rowId: this member's reminders or colour could not be saved after $attempt attempts; giving up")
        prefs.edit().remove(key).apply()
        return true
    }

    /**
     * Tell the user this member's reminders or colour did not reach Proton although the sync went on:
     * they now differ between the phone and Proton (which, after an update without them, has the
     * calendar's defaults), and nothing else would say so. It used to be a log line only.
     */
    private fun reportUnsavedPersonalPart(account: Account, eventTitle: String) {
        SyncLog.w(TAG, "This member's reminders or colour were not saved to Proton; telling the user")
        RejectedEventNotices.addUpload(
            account.name,
            rejectedEventTitle(eventTitle) to context.getString(me.proton.sync.R.string.notification_events_rejected_personal)
        )
    }

    /** The title a rejection notification shows, with the translated "(no title)" for an untitled event. */
    private fun rejectedEventTitle(eventTitle: String): String =
        eventTitle.ifBlank { context.getString(me.proton.sync.R.string.notification_events_rejected_untitled) }

    /** Why an attendee-list refusal happened, in the user's language, for the rejection notification. */
    private fun attendeeRefusalReason(phase: String): String = context.getString(
        if (phase == "Create") me.proton.sync.R.string.notification_events_rejected_guests_create
        else me.proton.sync.R.string.notification_events_rejected_guests_update
    )

    /**
     * Retire an upload Proton has permanently refused, and report it the way the other give-ups
     * are reported. Returns true when it took ownership of the failure.
     *
     * Code 2026 ("insufficient permissions") and 2011 ("calendar does not allow editing") mean the
     * user cannot write to this calendar. No amount of retrying changes that, and left dirty the
     * row is re-sent on every sync, for ever, with the user seeing only a list of errors.
     *
     * The dirty flag is cleared so the app stops asking, and the event is deliberately LEFT ON THE
     * PHONE. Proton never accepted it, so it exists nowhere else, and deleting it to tidy up would
     * destroy the only copy of something the user wrote. A later edit dirties the row again and
     * costs exactly one more attempt, which is the right price for finding out whether the
     * permission has since been granted.
     *
     * It counts as a SKIPPED entry rather than an IO exception, and goes through the same
     * RejectedEventNotices channel as the three-strike give-up, so the user gets the notification that
     * names the event and the server's reason. Counting it as an IO error would report a
     * permanent, user-unfixable refusal as though it were a transient server glitch, and the next
     * clean sync would then quietly restore "Everything's synced" over the top of it.
     *
     * [row]: what went up; an edit saved since costs that one attempt too ([clearSentEdit], 2.2.10, round 11).
     */
    private fun retireRefusedUpload(
        provider: ContentProviderClient,
        account: Account,
        httpCode: Int,
        errorBody: String,
        androidEventId: Long,
        row: LocalEventRow,
        syncResult: SyncResult,
        phase: String
    ): Boolean {
        if (httpCode != 400) return false
        if (!hasErrorCode(errorBody, 2026) && !hasErrorCode(errorBody, 2011)) return false
        val calendarName = localCalendarNameForEvent(provider, androidEventId)
        SyncLog.w(
            TAG,
            "Proton refuses writes to ${me.proton.sync.LogNames.calendar(calendarName, null)}, so event " +
                "$androidEventId cannot be saved. Keeping it on the phone and no longer retrying " +
                "it on every sync."
        )
        clearSentEdit(provider, account, androidEventId, row.asRead)
        // Given up at once: no longer an upload waiting, so its earlier refusals go too (EventUploadRefusals, 2.2.10), and a
        // "Keep mine" answer that chose it (round 9).
        forgetEventUploadRefusals(account.name, androidEventId)
        retireKeepMine(account, androidEventId)
        val reason = refusedUploadReason(errorBody, calendarName, attendeeRefusalReason(phase))
        RejectedEventNotices.addUpload(account.name, rejectedEventTitle(row.title) to reason)
        synchronized(syncResult.stats) { syncResult.stats.numSkippedEntries++ }
        return true
    }

    /** The display name the user sees for an event's calendar, for messages that must name it. */
    private fun localCalendarNameForEvent(
        provider: ContentProviderClient,
        androidEventId: Long
    ): String? = try {
        provider.query(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, androidEventId),
            arrayOf(CalendarContract.Events.CALENDAR_DISPLAY_NAME), null, null, null
        )?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (e: Exception) {
        SyncLog.w(TAG, "Could not read the calendar name for event $androidEventId", e)
        null
    }

    /**
     * Reset the [handleUploadOpRejection] strike counter after a successful upload, and since 2.2.10 the failures the
     * upload met before (EventUploadRefusals), which take the event out of the lasting notice at this upload's end.
     */
    private fun clearUploadRejectionCounter(accountName: String, androidEventId: Long) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val retryKey = "upload_reject_count_$androidEventId"
        if (prefs.contains(retryKey)) prefs.edit().remove(retryKey).apply()
        forgetEventUploadRefusals(accountName, androidEventId)
    }

    // ------------------------------------------------------------------------
    // uploadModifiedEvent support.
    //
    // These are deliberately NON-SUSPEND. uploadModifiedEvent is a suspend function that sits at
    // the Kotlin coroutine state-machine ceiling — the compiler must spill every local that is
    // live across each suspension point, and inlining this much work alongside them broke JVM
    // codegen outright ("Couldn't transform method node"). Keeping these as plain functions moves
    // the bytecode out of the state machine entirely and collapses ~40 locals into a few holders.
    // Do not inline them back, and prefer adding to them over adding to uploadModifiedEvent.
    // ------------------------------------------------------------------------

    /** One CalendarContract attendee row, as read for upload. */
    private data class AttendeeInfo(
        val email: String,
        val name: String?,
        val status: Int,
        val relationship: Int,
        val type: Int
    ) {
        /** Never the guest's address or name, only whether they are there (2.2.10, B-117). */
        override fun toString(): String =
            "AttendeeInfo(email=${SecretFields.shown(email)}, name=${SecretFields.shown(name)}, status=$status, " +
                "relationship=$relationship, type=$type)"
    }

    /**
     * Raw CalendarContract state for one event, read once at the top of an upload.
     *
     * RDATE and EXRULE stay in the cursor projection (unchanged) but are not carried here, and
     * neither is the DTEND string for the pre-DURATION end time: nothing downstream ever read them.
     */
    private class LocalEventRow(
        val title: String,
        val description: String,
        val location: String,
        val dtStartMillis: Long,
        val dtEndMillis: Long,
        val allDay: Int,
        val timezone: String,
        /**
         * The UID the upload sends; a new occurrence's is its series' stored one once that is read ([seriesUid], B-033), an
         * update's the one the update sends ([attendeeIcsUnder]).
         */
        var uid2445: String,
        val rrule: String?,
        val exdate: String?,
        val durationStr: String?,
        /** Not uploaded (Proton does not author RDATE); only tells a series from a one-off event. */
        val rdate: String? = null,
        val eventStatus: Int,
        val availability: Int,
        val organizer: String,
        val eventColor: Int?,
        val originalId: Long?,
        val originalInstanceTime: Long?,
        val originalAllDay: Int?,
        /**
         * The event as this read gave it, its shared columns alone until the upload has read its reminders and guests too
         * ([readAttendeesToSend]): what the mapping records as sent, and what the phone's event is compared with before its
         * DIRTY flag goes ([clearSentEdit]; 2.2.10, round 11).
         */
        var asRead: EventAsRead
    )

    /** The iCal fragments and API-field values derived from a [LocalEventRow]. */
    private class EventIcalParts(
        val nowStamp: String,
        val prodId: String,
        val timeBlock: String,
        val rruleStr: String,
        val exdateStr: String,
        val statusStr: String,
        val transpStr: String,
        /**
         * The RECURRENCE-ID line, "" for no single edit; for one neither its row nor its mapping's record names, Proton's own
         * once the update has read the event ([settleRecurrenceId], 2.2.10, round 9).
         */
        var recurrenceIdStr: String,
        val effectiveDtEndMillis: Long,
        val apiNotifications: List<EventNotification>?,
        val apiColor: String?,
        /** The upload deletes occurrences the local row does not exclude yet (cancelled exceptions). */
        val hasExtraExdates: Boolean = false,
        /** Those occurrences' EXDATE values: the extra ones the row's EXDATE column does not hold yet. */
        val newExdates: List<String> = emptyList(),
        /**
         * The local values DTSTART and DTEND were written with, for a timed row in a zone (UploadTimes.plan), so an
         * invitation states exactly what Proton got; null for all-day and UTC rows.
         */
        val startText: String? = null,
        val endText: String? = null,
        /** The rules an invitation's VTIMEZONE describes (UploadTimes.Plan.inviteRules), null for the phone's own. */
        val inviteZoneRules: java.time.zone.ZoneRules? = null,
        /** This member's own part as the row has it, its reminder rows and colour (PersonalBaseline, 2.2.10). */
        val personalState: PersonalBaseline.State = PersonalBaseline.State("", null)
    )

    /**
     * The event a create's invitations describe: what was uploaded with its key, the shared event id Proton
     * answered with, and the series it belongs to. One object, because as twenty parameters it gave sendCreateInvites more than
     * 100 JVM locals.
     */
    private class CreateInviteEvent(
        val uid2445: String,
        val title: String,
        val description: String,
        val location: String,
        val dtStartMillis: Long,
        val effectiveDtEndMillis: Long,
        val timezone: String,
        val allDay: Int,
        val availability: Int,
        val effectiveOrganizer: String,
        val sharedEventId: String?,
        val responseSessionKey: String?,
        val createSequence: Int,
        val recurrenceIdStr: String,
        val rruleStr: String,
        val exdateStr: String,
        val originalId: Long?,
        /** EventIcalParts.inviteZoneRules: what the invitation's VTIMEZONE describes, null for the phone's rules. */
        val inviteZoneRules: java.time.zone.ZoneRules? = null,
        /** EventIcalParts.startText and endText: the local times Proton got, so the invitation states the same. */
        val dtStartText: String? = null,
        val dtEndText: String? = null,
        /** The invitation's organiser name (inviteOrganizerName); null for the account's name. */
        val organizerName: String? = null,
        /** What a new occurrence took from its series (EventCarryOver.forInvitation, B-011): a video meeting's lines. */
        val extraLines: String = ""
    )

    /**
     * Outcome of the organizer decision ([resolveOrganizer]): [organizerStr] is the ORGANIZER line with its CRLF,
     * or "" for none; [effectiveOrganizer] the organiser's address, also when no line is written (invitations and
     * the user's own rows need it). The rest is what [settleOrganizer] decides again with.
     */
    private class OrganizerDecision(
        val organizerStr: String,
        val effectiveOrganizer: String,
        val calendarMemberEmail: String?,
        val phoneOrganizer: String,
        val userOwned: Boolean,
        val hasGuests: Boolean,
        val userAddressEmails: Set<String>,
        /** Whether the user organises the event (their own rows were then left out of the guests). */
        val organizerIsUser: Boolean
    )

    /** ATTENDEE iCal lines plus the matching cleartext Attendees[] array. */
    private class AttendeeIcsParts(
        val icsLines: String,
        val apiAttendees: List<SyncAttendee>
    )

    /**
     * Read the event row we are about to upload. Returns null when the row cannot be read at all.
     * The DTSTART range gate stays at the call site so its dirty-flag side effect stays visible.
     *
     * An event a calendar app saved since this run's last pass in a shape the provider's clean-up leaves without a length
     * (a series with an end time and no length, DTEND and no DURATION; a one-off event or a single edit with a length and no
     * end time) is first given its length as Android keeps it for its kind ([convertSeriesLengths] for this row; 2.2.10, the
     * other side of B-016): the upload's writes back to the row (_SYNC_ID, UID, DIRTY = 0, a full re-sync's stamp), which
     * the provider tidies as a sync adapter's, then leave it its length. The end it goes up with is the same either way
     * (UploadTimes.endMillis), and the row read here says what the row now holds, its DTEND and its DURATION alike. Through
     * 2.2.9 such an event showed with no length on the phone once its upload was done, and as the row then no longer held
     * what its new baseline was taken from, it looked changed.
     */
    private fun readEventRow(
        provider: ContentProviderClient,
        androidEventId: Long
    ): LocalEventRow? {
        val cursor = provider.query(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, androidEventId),
            arrayOf(
                CalendarContract.Events.TITLE,          // 0
                CalendarContract.Events.DESCRIPTION,    // 1
                CalendarContract.Events.EVENT_LOCATION, // 2
                CalendarContract.Events.DTSTART,        // 3
                CalendarContract.Events.DTEND,          // 4
                CalendarContract.Events.ALL_DAY,        // 5
                CalendarContract.Events.EVENT_TIMEZONE,  // 6
                CalendarContract.Events.UID_2445,       // 7
                CalendarContract.Events.RRULE,          // 8
                CalendarContract.Events.EXDATE,         // 9
                CalendarContract.Events.DURATION,       // 10
                CalendarContract.Events.STATUS,         // 11
                CalendarContract.Events.AVAILABILITY,   // 12
                CalendarContract.Events.ORGANIZER,      // 13
                CalendarContract.Events.RDATE,          // 14
                CalendarContract.Events.EXRULE,         // 15
                CalendarContract.Events.EVENT_COLOR,     // 16
                CalendarContract.Events.ORIGINAL_ID,     // 17
                CalendarContract.Events.ORIGINAL_INSTANCE_TIME, // 18
                CalendarContract.Events.ORIGINAL_ALL_DAY, // 19
                CalendarContract.Events.ACCOUNT_NAME,    // 20
                CalendarContract.Events.ACCOUNT_TYPE     // 21
            ),
            null, null, null
        ) ?: run {
            SyncLog.e(TAG, "Could not query event $androidEventId")
            return null
        }

        if (!cursor.moveToFirst()) {
            cursor.close()
            SyncLog.e(TAG, "Event $androidEventId not found")
            return null
        }

        // Proton's field length limits, which its clients apply before escaping
        val title = ICalUtils.truncateText(cursor.getString(0) ?: "", SyncConstants.MAX_SUMMARY_LENGTH)
        val description = ICalUtils.truncateText(cursor.getString(1) ?: "", SyncConstants.MAX_DESCRIPTION_LENGTH)
        val location = ICalUtils.truncateText(cursor.getString(2) ?: "", SyncConstants.MAX_LOCATION_LENGTH)
        val dtStartMillis = cursor.getLong(3)
        var dtEndMillis = cursor.getLong(4)
        val allDay = cursor.getInt(5)
        val rawTimezone = cursor.getString(6) ?: "UTC"
        val timezone = ICalUtils.normalizeTimezone(rawTimezone)
        // An event made on the phone has no UID yet, so it gets one in Proton's own form for calendar events,
        // `<random>@proton.me`, as Proton's clients make them (generateProtonCalendarUID in WebClients). This is for
        // compatibility: Proton's web app treats an event whose UID matches neither that form nor the
        // `proton-calendar-` prefix as imported (getIsProtonUID), and then does not let the user edit its participants.
        // A UID longer than Proton keeps loses its start, as Proton's own clients cut it (EventUid, B-033, 2.2.10; the first
        // 191 characters through 2.2.9). Only a UID that never reached Proton is that long: an event on Proton has the
        // stored one here, and its update sends that (resolveUpdateBaseline).
        var uid2445 = EventUid.supported(cursor.getString(7) ?: "${java.util.UUID.randomUUID()}@proton.me")
        // Clamp RRULE to Proton's limits (COUNT ≤ 499, UNTIL no later than 2037-12-31T00:00). Stock
        // calendar apps can carry e.g. an Outlook-style "forever" UNTIL=45000831 into
        // CalendarContract; unclamped, that upload is rejected server-side on every sync.
        val rawRrule = cursor.getString(8)
        val rrule = ICalUtils.clampRrule(rawRrule, cursor.getLong(3))
        if (rrule != rawRrule) {
            SyncLog.w(TAG, "Event $androidEventId RRULE exceeds Proton limits - clamped '$rawRrule' → '$rrule'")
        }
        val exdate = cursor.getString(9)
        var durationStr = cursor.getString(10)
        val rdate = cursor.getString(14)
        val eventStatus = cursor.getInt(11)
        val availability = cursor.getInt(12)
        val organizer = cursor.getString(13) ?: ""
        val eventColor = if (!cursor.isNull(16)) cursor.getInt(16) else null
        val originalId = if (!cursor.isNull(17)) cursor.getLong(17) else null
        val originalInstanceTime = if (!cursor.isNull(18)) cursor.getLong(18) else null
        val originalAllDay = if (!cursor.isNull(19)) cursor.getInt(19) else null
        var shared = EventConflictGuard.SHARED_COLUMNS.map { cursor.getString(cursor.getColumnIndexOrThrow(it)) }
        // The calendar's account, which the sync adapter's write below names; only this app's own.
        val owner = if (cursor.getType(20) == Cursor.FIELD_TYPE_STRING && cursor.getType(21) == Cursor.FIELD_TYPE_STRING &&
            cursor.getString(21) == ProtonSyncApp.ACCOUNT_TYPE
        ) {
            Account(cursor.getString(20), ProtonSyncApp.ACCOUNT_TYPE)
        } else null
        val lengthAtRisk = SeriesLengths.lengthAtRisk(rawRrule, rdate, if (cursor.isNull(4)) null else cursor.getString(4), durationStr)
        cursor.close()

        // An event saved since this run's last pass in a shape the provider's clean-up leaves without a length keeps it
        // through the upload's writes back (see above); the row read here then holds both columns as the row does: a
        // series DURATION and no DTEND (which getLong reads as 0), another row DTEND and no DURATION. Only those two from the
        // conversion's own read of the row: an edit saved between the two reads then shows as one (EventAsRead).
        if (lengthAtRisk && owner != null) {
            convertSeriesLengths(owner, provider, listOf(androidEventId), "before its upload").firstOrNull()?.let {
                durationStr = it.after[EventConflictGuard.COLUMN_DURATION]
                dtEndMillis = it.after[EventConflictGuard.COLUMN_DTEND]?.toLongOrNull() ?: 0L
                shared = shared.mapIndexed { i, value ->
                    if (i == EventConflictGuard.COLUMN_DTEND || i == EventConflictGuard.COLUMN_DURATION) it.after[i] else value
                }
            }
        }

        // Single-occurrence exceptions: per RFC 5545/5546, the override VEVENT MUST share
        // the parent series' UID and use RECURRENCE-ID to identify which occurrence is
        // overridden. Android stores the exception as a separate row with its own
        // (often empty/random) UID_2445 and ORIGINAL_ID pointing to the parent. If we
        // ship the exception row's local UID, Google/Outlook treat it as a brand-new
        // event instead of merging it into the existing series — duplicate visible.
        // Override uid2445 with the parent's UID upfront so every downstream consumer
        // (Proton iCal payloads, X-PM-TOKEN, iTIP invitation, cache) sees the right value.
        if (originalId != null) {
            val parentCursor = provider.query(
                ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, originalId),
                arrayOf(CalendarContract.Events.UID_2445),
                null, null, null
            )
            val parentUid = parentCursor?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
            if (!parentUid.isNullOrEmpty()) {
                // Cut as the series' own upload cuts it (B-033); a series on Proton gives its stored UID instead (seriesUid).
                uid2445 = EventUid.supported(parentUid)
                SyncLog.d(TAG, "Exception event $androidEventId: inheriting parent UID '$uid2445' for iTIP series matching")
            }
        }

        val tzLogSuffix = if (timezone != rawTimezone) " (normalized from $rawTimezone)" else ""
        SyncLog.d(TAG, "Upload event $androidEventId: allDay=$allDay tz=$timezone$tzLogSuffix " +
            "rrule=${rrule ?: "(none)"} duration=${durationStr ?: "(none)"} " +
            "exdate=${exdate ?: "(none)"}")
        if (timezone == "UTC" && rawTimezone.contains('/') && !rawTimezone.startsWith("Etc/", ignoreCase = true)) {
            // A geographic zone that ends as UTC loses its summer time on Proton: worth seeing in a shared log.
            SyncLog.w(TAG, "Upload event $androidEventId: zone '$rawTimezone' is not one Proton accepts and has no " +
                "known equivalent, so it goes up as UTC")
        }

        return LocalEventRow(
            title = title,
            description = description,
            location = location,
            dtStartMillis = dtStartMillis,
            dtEndMillis = dtEndMillis,
            allDay = allDay,
            timezone = timezone,
            uid2445 = uid2445,
            rrule = rrule,
            exdate = exdate,
            durationStr = durationStr,
            rdate = rdate,
            eventStatus = eventStatus,
            availability = availability,
            organizer = organizer,
            eventColor = eventColor,
            originalId = originalId,
            originalInstanceTime = originalInstanceTime,
            originalAllDay = originalAllDay,
            asRead = EventAsRead(shared)
        )
    }

    /**
     * Reminders for one event. METHOD travels alongside MINUTES so the user's choice between
     * device-alert and email reminders round-trips through Proton's Notifications API.
     * Pair.first = minutes-before-event, Pair.second = CalendarContract.Reminders.METHOD_*
     *
     * Null when they could not be read, as for the guests ([readAttendeesOrNull]; 2.2.10, round 11): the upload then waits.
     * Through round 10 such a read gave none, which the upload sent as "no reminders" and the mapping recorded.
     */
    private fun readReminders(
        provider: ContentProviderClient,
        androidEventId: Long
    ): List<Pair<Int, Int>>? {
        val reminders = mutableListOf<Pair<Int, Int>>()
        try {
            val reminderCursor = provider.query(
                CalendarContract.Reminders.CONTENT_URI,
                arrayOf(CalendarContract.Reminders.MINUTES, CalendarContract.Reminders.METHOD),
                "${CalendarContract.Reminders.EVENT_ID} = ?",
                arrayOf(androidEventId.toString()),
                null
            ) ?: return null
            reminderCursor.use { rc ->
                while (rc.moveToNext()) {
                    reminders.add(rc.getInt(0) to rc.getInt(1))
                }
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Failed to read reminders for event $androidEventId: ${e.message}")
            return null
        }
        return reminders
    }

    /** Attendee rows for one event, minus the legacy non-email aliases Proton rejects with 2001. */
    private fun readAttendees(
        provider: ContentProviderClient,
        androidEventId: Long
    ): MutableList<AttendeeInfo> = readAttendeesOrNull(provider, androidEventId) ?: mutableListOf()

    /**
     * The event's attendee rows, or null when they could not be read. The upload needs to tell the two apart: it
     * sends the whole guest list, so an empty list from a failed read took every guest (and the organiser) off Proton.
     */
    private fun readAttendeesOrNull(
        provider: ContentProviderClient,
        androidEventId: Long
    ): MutableList<AttendeeInfo>? = readGuestRows(provider, androidEventId)?.let { attendeesOf(androidEventId, it) }

    /** The attendees among an event's attendee rows ([rows], [readGuestRows]): those with an address Proton takes. */
    private fun attendeesOf(androidEventId: Long, rows: List<EventAsRead.Guest>): MutableList<AttendeeInfo> {
        val attendees = mutableListOf<AttendeeInfo>()
        for (row in rows) {
            // Defensive: legacy events created before the v1.3.103 OWNER_ACCOUNT fix
            // can carry an attendee row whose email is the user's alias (e.g.
            // "Alice") because Samsung/Google Calendar copied it from the
            // calendar's OWNER_ACCOUNT when the user marked themselves a participant.
            // Proton's send endpoint rejects non-email package addresses with code=2001
            // ("Invalid package address"). Skip these rows so the rest of the
            // attendees still get their invites; the user can re-add themselves
            // properly if needed.
            if (!row.email.contains('@')) {
                SyncLog.w(TAG, "Skipping non-email attendee on event $androidEventId (${row.email.length} characters, no '@'; likely legacy OWNER_ACCOUNT alias)")
                continue
            }
            attendees.add(AttendeeInfo(row.email, row.name, row.status, row.relationship, row.type))
        }
        return attendees
    }

    /**
     * Every attendee row of the event that has an address, as the phone holds it, or null when they could not be read (no
     * cursor too, since 2.2.10, round 11: that counted as an event without guests).
     */
    private fun readGuestRows(provider: ContentProviderClient, androidEventId: Long): List<EventAsRead.Guest>? {
        val rows = ArrayList<EventAsRead.Guest>()
        try {
            val attendeeCursor = provider.query(
                CalendarContract.Attendees.CONTENT_URI,
                arrayOf(
                    CalendarContract.Attendees.ATTENDEE_EMAIL,
                    CalendarContract.Attendees.ATTENDEE_NAME,
                    CalendarContract.Attendees.ATTENDEE_STATUS,
                    CalendarContract.Attendees.ATTENDEE_RELATIONSHIP,
                    CalendarContract.Attendees.ATTENDEE_TYPE
                ),
                "${CalendarContract.Attendees.EVENT_ID} = ?",
                arrayOf(androidEventId.toString()),
                null
            ) ?: return null
            attendeeCursor.use { ac ->
                while (ac.moveToNext()) {
                    val email = ac.getString(0) ?: continue
                    rows.add(EventAsRead.Guest(
                        email = email,
                        name = ac.getString(1),
                        status = ac.getInt(2),
                        relationship = ac.getInt(3),
                        type = ac.getInt(4)
                    ))
                }
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Failed to read attendees for event $androidEventId: ${e.message}")
            return null
        }
        return rows
    }

    /**
     * Which of the row's times the user has left alone since the last sync wrote them ([SyncedTimes.edits]):
     * nothing is known for an event without a mapping (a create). From the read the card is built from (2.2.10, round 11).
     */
    private fun timeEditsOf(row: LocalEventRow, mapping: CalendarEventSyncEntity?): TimeEdits {
        if (mapping == null) return TimeEdits.UNKNOWN
        return SyncedTimes.edits(row.asRead.shared, mapping.sharedFingerprint, mapping.cachedTimes)
    }

    /**
     * The attendees of event [androidEventId] for its upload, or null when they could not be read. With them the read of the
     * event is whole (EventAsRead, 2.2.10, round 11): [row]'s keeps its [reminders] with its colour, and every attendee row
     * before any is left out of what goes up. Non-suspend, off uploadModifiedEvent.
     */
    private fun readAttendeesToSend(
        provider: ContentProviderClient,
        androidEventId: Long,
        row: LocalEventRow,
        reminders: List<Pair<Int, Int>>
    ): MutableList<AttendeeInfo>? {
        val rows = readGuestRows(provider, androidEventId) ?: return null
        row.asRead = EventAsRead(row.asRead.shared, rows, PersonalBaseline.state(reminders, row.eventColor))
        runNotes?.sending(androidEventId, row.asRead)
        return attendeesOf(androidEventId, rows)
    }

    /**
     * The event of row [rowId] as the phone has it now, the parts [read] has of it (EventAsRead, 2.2.10, round 11), for
     * [clearSentEdit]; null when the row cannot be read, and without the parts that cannot be. Non-suspend.
     */
    private fun eventNow(provider: ContentProviderClient, rowId: Long, read: EventAsRead): EventAsRead? {
        val shared = EventConflictGuard.readSharedValues(provider, rowId) ?: return null
        return EventAsRead(
            shared,
            guests = if (read.guests == null) null else readGuestRows(provider, rowId),
            personal = if (read.personal == null) null else readPersonalState(provider, rowId)?.state
        )
    }

    /**
     * Derive every iCal fragment and API-field value the upload needs from the local row.
     *
     * Pure string building — no I/O, no suspension. The one piece of real judgement here is the
     * Notifications tri-state, documented inline below; get that wrong and reminders silently
     * revert to the calendar defaults.
     */
    private fun buildIcalParts(
        row: LocalEventRow,
        reminders: List<Pair<Int, Int>>,
        calendarSettings: CalendarSettingsData?,
        extraExdates: List<String>?,
        extraExdateTz: String?,
        /**
         * The event's mapping, null for a new event: the server's DTSTART and DTEND lines (Proton's own text for an untouched
         * time), this member's part as the last sync left it (PersonalBaseline), and the RECURRENCE-ID recorded for a single
         * edit, which stands for the one its row cannot give (2.2.10, round 9). One argument since round 9, so the upload's
         * suspend function that passes it does not grow.
         */
        mapping: CalendarEventSyncEntity? = null,
        /** Which of the row's times the user left alone since the last sync (SyncedTimes.edits). */
        timeEdits: TimeEdits = TimeEdits.UNKNOWN
    ): EventIcalParts {
        val cr = "\r\n"
        val allDay = row.allDay
        val timezone = row.timezone
        // The server's DTSTART and DTEND lines, or null: Proton's own text for an untouched time.
        val cachedDtStartLine = mapping?.cachedDtStartLine
        val cachedDtEndLine = mapping?.cachedDtEndLine
        // This member's part as the last sync left it, null when not known.
        val personalBaseline = mapping?.personalBaseline

        val nowStamp = ICalUtils.formatTimestamp(System.currentTimeMillis())

        // Build RRULE/EXDATE strings for type-2
        val rruleStr = if (!row.rrule.isNullOrEmpty()) "RRULE:${row.rrule}${cr}" else ""

        // For recurring events, Android stores DURATION instead of DTEND.
        // Proton doesn't support DURATION, so DTEND is DTSTART + DURATION. For a series of RDATEs alone too since
        // 2.2.10 (B-016), read exactly, a zero length included (UploadTimes.endMillis).
        val effectiveDtEndMillis = UploadTimes.endMillis(
            row.dtStartMillis, row.dtEndMillis, row.durationStr, series = rruleStr.isNotEmpty() || !row.rdate.isNullOrEmpty()
        )

        // A timed row in a zone: a time the user did not touch goes back as Proton's own text, whatever rules
        // the stored instant was computed with, and a time they typed as the phone's rules give it, the rules
        // their calendar app read it with (UploadTimes.plan). Reformatting every stored instant moved events
        // whose instants came from other rules (the online ones, an older tz data, an older version's).
        val timePlan = if (allDay != 1 && timezone != "UTC") {
            UploadTimes.plan(
                rules = zoneRules,
                timezone = timezone,
                startMillis = row.dtStartMillis,
                endMillis = effectiveDtEndMillis,
                standalone = row.rrule.isNullOrEmpty() && row.rdate.isNullOrEmpty(),
                cachedDtStartLine = cachedDtStartLine,
                cachedDtEndLine = cachedDtEndLine,
                edits = timeEdits
            )
        } else null

        val dtStartStr = if (allDay == 1) {
            ICalUtils.formatDate(row.dtStartMillis)
        } else if (timePlan != null) {
            timePlan.startText
        } else {
            ICalUtils.formatTimestamp(row.dtStartMillis)
        }
        // Merge CalendarContract EXDATE with extra EXDATEs from cancelled exceptions
        val allExdates = mutableSetOf<String>() // Set for dedup
        if (!row.exdate.isNullOrEmpty()) allExdates.addAll(row.exdate.split(",").map { it.trim() })
        if (!extraExdates.isNullOrEmpty()) allExdates.addAll(extraExdates)
        val exdateStr = if (allExdates.isNotEmpty()) {
            // Use proper iCal parameter syntax: EXDATE;TZID=...:value (semicolon, not colon)
            val tzParam = if (!extraExdateTz.isNullOrEmpty() && extraExdateTz != "UTC") {
                ";TZID=$extraExdateTz"
            } else if (timezone != "UTC" && allDay != 1) {
                ";TZID=$timezone"
            } else ""
            // Sort chronologically and join
            allExdates.sorted().joinToString(",", prefix = "EXDATE${tzParam}:", postfix = cr)
        } else ""

        val effectiveDtEndStr = if (allDay == 1) {
            ICalUtils.formatDate(effectiveDtEndMillis)
        } else if (timePlan != null) {
            timePlan.endText
        } else {
            ICalUtils.formatTimestamp(effectiveDtEndMillis)
        }

        // Always use DTSTART + DTEND (never DURATION — Proton rejects it)
        // Proton strips redundant DTEND (same as DTSTART for timed, <=1 day for all-day)
        val stripDtEnd = if (allDay == 1) {
            effectiveDtEndMillis - row.dtStartMillis <= SyncConstants.ONE_DAY_MS
        } else {
            effectiveDtEndMillis == row.dtStartMillis
        }
        val timeBlock = if (allDay == 1) {
            "DTSTART;VALUE=DATE:$dtStartStr${cr}" +
                if (!stripDtEnd) "DTEND;VALUE=DATE:$effectiveDtEndStr${cr}" else ""
        } else if (timezone != "UTC") {
            "DTSTART;TZID=$timezone:$dtStartStr${cr}" +
                if (!stripDtEnd) "DTEND;TZID=$timezone:$effectiveDtEndStr${cr}" else ""
        } else {
            "DTSTART:$dtStartStr${cr}" +
                if (!stripDtEnd) "DTEND:$effectiveDtEndStr${cr}" else ""
        }

        // Build Notifications API field (VALARM goes as API field, not in ICS).
        // Map Android reminder method to Proton's Type enum: METHOD_EMAIL → 0 (EMAIL),
        // anything else (METHOD_ALERT, METHOD_DEFAULT, METHOD_ALARM, METHOD_SMS) → 1 (DEVICE).
        val localNotifications = reminders.map { (minutes, method) ->
            val type = if (method == CalendarContract.Reminders.METHOD_EMAIL) 0 else 1
            EventNotification(type = type, trigger = minutesBeforeToTrigger(minutes))
        }

        // Three distinct states, and Proton tells them apart:
        //   null          -> "this event has no reminders of its own, use the calendar defaults"
        //   []            -> "this event explicitly has NO reminders"
        //   [ ... ]       -> these exact reminders
        //
        // Sending null whenever the list is empty (the pre-v1.6.25 behaviour) meant deleting every
        // reminder on an event silently put it back on the calendar defaults, so the reminders
        // reappeared. And sending the explicit list when it merely equals the defaults would pin an
        // event that was inheriting them, so a later change to the calendar's defaults would stop
        // reaching it. Match on the defaults instead. Since 2.2.10 rows that are still the defaults the
        // last sync wrote go as the defaults whatever they are now (PersonalBaseline.keepsInheriting): after
        // a change of the calendar's defaults, the old ones the row still has no longer matched the new
        // ones, and the next edit of the event pinned them on it.
        val eventDefaults = defaultNotificationsFor(calendarSettings, allDay == 1)
        val personalState = PersonalBaseline.state(reminders, row.eventColor)
        val inherits = PersonalBaseline.keepsInheriting(personalBaseline, personalState)
        val apiNotifications: List<EventNotification>? = when {
            inherits || sameNotifications(localNotifications, eventDefaults) -> null
            else -> localNotifications
        }
        if (inherits && !sameNotifications(localNotifications, eventDefaults)) {
            SyncLog.i(TAG, "Event reminders are still the calendar's defaults as last synced; they go up as the defaults, which have changed since")
        }

        // Build Color API field (not in ICS). Proton accepts exactly the 20 accent colors
        // from its fixed palette and rejects any other hex value, which used to bounce the
        // whole event upload when third-party calendar apps (Business Calendar, Google
        // Calendar) assign per-event colors. Mirror Proton's own web importer
        // (getClosestProtonColor in WebClients colors.ts) and snap to the nearest
        // accepted color instead (v1.6.23).
        val apiColor = if (row.eventColor != null) {
            val requested = "#${String.format("%06X", row.eventColor and 0xFFFFFF)}"
            val snapped = ProtonColors.nearestAccentHex(row.eventColor)
            if (!snapped.equals(requested, ignoreCase = true)) {
                SyncLog.i(TAG, "Event color $requested is not in Proton's 20-color palette - using nearest accepted $snapped")
            }
            snapped
        } else null

        // Build STATUS string from CalendarContract status
        // Note: STATUS_TENTATIVE=0 which is also the default for NULL columns,
        // and Proton rejects TENTATIVE. Map both TENTATIVE and NULL to CONFIRMED.
        val statusStr = when (row.eventStatus) {
            CalendarContract.Events.STATUS_CANCELED -> "STATUS:CANCELLED${cr}"
            CalendarContract.Events.STATUS_CONFIRMED -> "STATUS:CONFIRMED${cr}"
            else -> "STATUS:CONFIRMED${cr}"
        }

        // Build TRANSP string from CalendarContract availability
        val transpStr = when (row.availability) {
            CalendarContract.Events.AVAILABILITY_FREE -> "TRANSP:TRANSPARENT${cr}"
            else -> "TRANSP:OPAQUE${cr}"
        }

        // Build RECURRENCE-ID for exception events (single-occurrence modifications)
        // Android stores exceptions as separate events with ORIGINAL_ID pointing to the parent. A single edit the download
        // could not link to its series has none, so the line its mapping recorded stands for it (2.2.10, round 9): without
        // it the update's signed card and its emails named the whole series, and the mapping writes lost the record. A record
        // that does not say it either (an older version's) leaves it to the read the update is built on (settleRecurrenceId).
        val recurrenceIdStr = if (row.originalId != null && row.originalInstanceTime != null) {
            ICalUtils.recurrenceIdLine(row.originalInstanceTime, row.originalAllDay == 1, timezone)
        } else ICalUtils.cachedRecurrenceIdLine(mapping?.cachedRecurrenceId)

        // Occurrences deleted on the phone that the row's EXDATE column does not exclude yet.
        val newExdates = extraExdates.orEmpty().filter { ex -> row.exdate.isNullOrEmpty() || row.exdate.split(",").none { it.trim() == ex } }

        return EventIcalParts(
            nowStamp = nowStamp,
            prodId = "PRODID:${ICalUtils.PRODID}${cr}",
            timeBlock = timeBlock,
            rruleStr = rruleStr,
            exdateStr = exdateStr,
            statusStr = statusStr,
            transpStr = transpStr,
            recurrenceIdStr = recurrenceIdStr,
            effectiveDtEndMillis = effectiveDtEndMillis,
            apiNotifications = apiNotifications,
            apiColor = apiColor,
            hasExtraExdates = newExdates.isNotEmpty(),
            newExdates = newExdates,
            startText = timePlan?.startText,
            endText = timePlan?.endText,
            inviteZoneRules = timePlan?.inviteRules,
            personalState = personalState
        )
    }

    /**
     * Decide who organises the event, which of its attendee rows go up as guests, and the ORGANIZER line
     * ([OrganizerLines.decide] has the rules and the reasons: Proton's web client refuses an "All events" save of
     * a series whose stored organiser has no CN or differs from the one it rebuilds, B-102).
     *
     * The phone's organiser comes from CalendarContract.Events.ORGANIZER, which holds one of:
     *   1. Someone else's address: an imported event, an invitation, the owner of a shared calendar. Kept as it is.
     *   2. One of the user's own addresses: the download writes Proton's organiser there, or the calendar's
     *      address when Proton's copy has none (CalendarMapper), and calendar apps write the calendar's
     *      OWNER_ACCOUNT, which this app sets to the calendar member's address. Taken as the calendar member's
     *      address when that is known.
     *   3. A name without '@', or nothing: rows from older versions. The calendar member's address too.
     * Proton's own line ([protonLine]: "" when its copy has none or the event is new, null when not known) wins
     * over the phone's: an organiser is never changed here, not even from one of the user's addresses to another.
     *
     * When the user organises the event, their own rows ([ownGuestEmails]: their addresses and the organiser) are
     * removed from [attendees], in place: neither Proton client lists the organiser as a guest, calendar apps and
     * the provider keep one (AOSP fabricates a row for OWNER_ACCOUNT), and the invitation leaves them out too. Also
     * a row Proton already lists, which versions before 2.2.7 sent with their edits: device-tested on 2026-12-08, Proton
     * takes the token off its list without RemovedAttendeeAddresses, keeps the guests' answers, and the guests' copies
     * then count the organiser out too. Someone else's event keeps its rows as Proton has them.
     */
    private fun resolveOrganizer(
        account: Account,
        androidEventId: Long,
        row: LocalEventRow,
        calInfo: CalendarInfo?,
        attendees: MutableList<AttendeeInfo>,
        protonLine: String?
    ): OrganizerDecision {
        val organizer = row.organizer
        // Primary source: KeyManager's address-key map, populated by
        // unlockAddressKeys[WithMailboxPassword]. Contains every Proton address the user owns on
        // this account (primary, alias, custom-domain), all lowercased. Defensive fallback when the
        // map is empty (race during fast successive ops).
        val userAddressEmails: Set<String> = keyManager.getAddressEmails(account.name)
            .ifEmpty {
                buildSet {
                    add(account.name.lowercase())
                    if (!account.name.contains('@')) add("${account.name}@proton.me".lowercase())
                }
            }
        val calendarMemberEmail = memberForUser(calInfo?.members, userAddressEmails)?.email
        val isUserOwned = organizer.lowercase() in userAddressEmails
        val (phoneOrganizer, organizerSource) = when {
            organizer.isEmpty() -> (calendarMemberEmail ?: account.name) to "synthesized-empty"
            isUserOwned -> (calendarMemberEmail ?: organizer) to "canonical-user-owned"
            organizer.contains('@') -> organizer to "preserved-third-party"
            else -> (calendarMemberEmail ?: organizer) to "synthesized-name-only"
        }
        val userOwned = organizerSource != "preserved-third-party"
        val isOwnAddress: (String) -> Boolean = { normalizeGuestEmail(it) in userAddressEmails }
        val protonAddress = protonLine?.let { OrganizerLines.addressOf(it) }
        val organizerIsUser = protonAddress?.let(isOwnAddress) ?: userOwned
        // Debug builds only: the own-rows-fixture verb (SyncPreferences.debugOwnRowsFixtureKey).
        val ownRowsFixture = if (me.proton.sync.BuildConfig.DEBUG) {
            PreferenceManager.getDefaultSharedPreferences(context).getString(SyncPreferences.debugOwnRowsFixtureKey(account.name), null)
        } else null
        val ownRows = if (organizerIsUser && ownRowsFixture != "send") {
            val own = ownGuestEmails(account, protonAddress ?: phoneOrganizer)
            val before = attendees.size
            attendees.removeAll { normalizeGuestEmail(it.email) in own }
            before - attendees.size
        } else {
            if (organizerIsUser) SyncLog.w(TAG, "Event $androidEventId: own-rows fixture 'send': the user's own rows go up as before 2.2.7")
            0
        }
        val decision = OrganizerLines.decide(phoneOrganizer, userOwned, attendees.isNotEmpty(), protonLine, isOwnAddress)
        // Through addressOrShape: a stored organizer can be a bare name (synthesized-name-only above), which the
        // log's address mask cannot see.
        SyncLog.i(TAG, "Event $androidEventId organizer: stored=${LogRedaction.addressOrShape(organizer)} " +
            "(source=$organizerSource) -> ${if (decision.line.isEmpty()) "no ORGANIZER line" else
                "ORGANIZER of ${LogRedaction.addressOrShape(decision.organizer)}"} " +
            "(Proton's copy: ${when { protonLine == null -> "not known"; protonAddress == null -> "none"
                else -> if (protonLine == decision.line) "kept as stored" else "rewritten" }}, " +
            "guests=${attendees.size}${if (ownRows > 0) ", own rows left out=$ownRows" else ""}, " +
            "knownAddrs=${userAddressEmails.size})")

        return OrganizerDecision(
            organizerStr = if (decision.line.isEmpty()) "" else "${decision.line}\r\n",
            effectiveOrganizer = decision.organizer,
            calendarMemberEmail = calendarMemberEmail,
            phoneOrganizer = phoneOrganizer,
            userOwned = userOwned,
            hasGuests = attendees.isNotEmpty(),
            userAddressEmails = userAddressEmails,
            organizerIsUser = organizerIsUser
        )
    }

    /**
     * Proton's ORGANIZER line for [resolveOrganizer]: the mapping's for an existing event (null when it is not known
     * yet); for a new single edit of a series its parent's, which Proton's clients copy into a single edit as it is;
     * "" for a new event, which Proton has nothing of. Non-suspend: the parent's mapping is read with runBlocking.
     */
    private fun protonOrganizerLine(account: Account, row: LocalEventRow, existingMapping: CalendarEventSyncEntity?): String? {
        if (existingMapping != null) return existingMapping.cachedOrganizerLine
        val parentId = row.originalId ?: return ""
        return runBlocking { calendarEventSyncDao.getByAndroidId(account.name, parentId) }?.cachedOrganizerLine
    }

    /**
     * The invitation's organiser name: the CN Proton stores for the organiser when it is a name (a display name
     * Proton web wrote), so guests see the organiser as Proton shows them; else the account's own name, which
     * CalendarInviteSender uses as the CN when it is not an address.
     */
    private fun inviteOrganizerName(organizerLine: String?, account: Account): String =
        organizerLine?.trim()?.takeIf { it.isNotEmpty() }?.let { OrganizerLines.cnOf(it) }
            ?.takeIf { it.isNotBlank() && !it.contains('@') } ?: account.name

    /**
     * The same decision with Proton's line as an update's GET found it: for a mapping that did not know it yet
     * (rows synced before the line was cached), or whenever the update read the event anyway, since the cached line
     * may be older. The guest rows stay as [resolveOrganizer] left them.
     */
    private fun settleOrganizer(decision: OrganizerDecision, protonLine: String?, androidEventId: Long): OrganizerDecision {
        if (protonLine == null) return decision
        val isOwnAddress: (String) -> Boolean = { normalizeGuestEmail(it) in decision.userAddressEmails }
        val settled = OrganizerLines.decide(decision.phoneOrganizer, decision.userOwned, decision.hasGuests, protonLine, isOwnAddress)
        val organizerStr = if (settled.line.isEmpty()) "" else "${settled.line}\r\n"
        if (organizerStr == decision.organizerStr && settled.organizer == decision.effectiveOrganizer) return decision
        SyncLog.i(TAG, "Event $androidEventId organizer, with Proton's copy read: " +
            "${if (settled.line.isEmpty()) "no ORGANIZER line" else "ORGANIZER of ${LogRedaction.addressOrShape(settled.organizer)}"} " +
            "(${if (protonLine == settled.line) "kept as stored" else "Proton's line rewritten"})")
        return OrganizerDecision(
            organizerStr = organizerStr,
            effectiveOrganizer = settled.organizer,
            calendarMemberEmail = decision.calendarMemberEmail,
            phoneOrganizer = decision.phoneOrganizer,
            userOwned = decision.userOwned,
            hasGuests = decision.hasGuests,
            userAddressEmails = decision.userAddressEmails,
            organizerIsUser = decision.organizerIsUser
        )
    }

    /**
     * Proton's `x-pm-token` for one attendee: SHA-1 of the event UID concatenated with the
     * canonical (lowercased, trimmed) address. This token, not the email, is how Proton identifies
     * an attendee, so every call site must canonicalise identically — hence one helper taking
     * (uid, email) separately rather than a pre-joined string, which makes the concatenation order
     * impossible to get wrong.
     *
     * Verifiable against production: Proton returns each attendee's token in cleartext as
     * `CalendarEventDetail.effectiveAttendees[].token`.
     */
    private fun protonAttendeeToken(uid: String, email: String): String =
        java.security.MessageDigest.getInstance("SHA-1")
            .digest("$uid${email.lowercase().trim()}".toByteArray())
            .joinToString("") { "%02x".format(it) }

    /**
     * Build the AttendeesEventContent type-3 ICS lines and the matching clear-text Attendees array.
     * The layout Proton's own clients write: ATTENDEE goes in a separate encrypted AttendeesEventContent,
     * with an x-pm-token parameter; the clear-text Attendees array carries Token + Status for each.
     *
     * Every line has a CN: the row's name (unless it holds an '@'), else the address, as Proton web writes it. Web takes the CN as the
     * guest's address when it checks the note a Proton guest answered with, and without one it never applies
     * that guest's answer (B-102).
     *
     * On the user's own event the role is one Proton's clients know: OPT-PARTICIPANT for an optional guest, else
     * REQ-PARTICIPANT, as the invitation says it too ([resolveOrganizer] has already left the organiser's and the
     * user's rows out, so no CHAIR). On someone else's event ([keepRoles]: an imported invitation) the rows keep
     * the roles they came down with: CHAIR for the organiser's row, NON-PARTICIPANT for TYPE_NONE.
     */
    private fun buildAttendeeIcs(uid: String, attendees: List<AttendeeInfo>, keepRoles: Boolean = false): AttendeeIcsParts {
        val cr = "\r\n"
        val attendeeIcsLines = StringBuilder()
        val apiAttendees = mutableListOf<SyncAttendee>()
        for (att in attendees) {
            val role = when {
                keepRoles && att.relationship == CalendarContract.Attendees.RELATIONSHIP_ORGANIZER -> "CHAIR"
                att.type == CalendarContract.Attendees.TYPE_OPTIONAL -> "OPT-PARTICIPANT"
                keepRoles && att.type == CalendarContract.Attendees.TYPE_NONE -> "NON-PARTICIPANT"
                else -> "REQ-PARTICIPANT"
            }
            // A name with '@' is an address a contacts app mangled ("bob@example com", manifest 14e): the address.
            val cnParam = ";CN=${CalendarInviteSender.icsParamValue(att.name?.takeIf { it.isNotBlank() && !it.contains('@') } ?: att.email)}"
            val tokenHash = protonAttendeeToken(uid, att.email)
            attendeeIcsLines.append("ATTENDEE;ROLE=$role;RSVP=TRUE${cnParam};X-PM-TOKEN=$tokenHash:mailto:${att.email}${cr}")
            // Map Android status to Proton status
            val protonStatus = when (att.status) {
                CalendarContract.Attendees.ATTENDEE_STATUS_ACCEPTED -> 3
                CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED -> 2
                CalendarContract.Attendees.ATTENDEE_STATUS_TENTATIVE -> 1
                else -> 0  // NEEDS_ACTION
            }
            apiAttendees.add(SyncAttendee(
                token = tokenHash,
                status = protonStatus
            ))
        }
        return AttendeeIcsParts(icsLines = attendeeIcsLines.toString(), apiAttendees = apiAttendees)
    }

    /** Proton's cleartext answers for an event, keyed by lower-cased token. */
    private class ServerAttendees(
        val statusByToken: Map<String, Int>,
        val count: Int,
        val truncated: Boolean,
        val sharedEventId: String? = null
    )

    private fun serverAttendeesOf(account: Account, calendarId: String, event: CalendarEventDetail): ServerAttendees? {
        val (list, complete) = allAttendeesOf(account, calendarId, event) ?: return null
        return ServerAttendees(
            statusByToken = list.associate { it.token.lowercase() to it.status },
            count = list.size,
            truncated = !complete,
            sharedEventId = event.sharedEventId
        )
    }

    /**
     * An event's complete guest list: the page that came with it, then the rest page by page
     * ([collectAttendeePages]) when Proton says there is more. It used to stop at the first page, so on
     * a large event a guest past it lost their answer to the phone's copy, and an RSVP of ours past it
     * was never sent. Null when the event lists none; a page that cannot be read leaves the list
     * incomplete (second = false), as before. Blocking like [fetchServerAttendees]: the upload
     * functions are at the coroutine codegen ceiling, and this adds no suspension point to them.
     */
    private fun allAttendeesOf(account: Account, calendarId: String, event: CalendarEventDetail): Pair<List<EventAttendee>, Boolean>? {
        val first = event.effectiveAttendees ?: return null
        val more = event.attendeesInfo?.moreAttendees == 1
        if (!more) return first to true
        val all = collectAttendeePages(first, true, { page ->
            try {
                val response = runBlocking { apiClient.getCalendarEventAttendees(account.name, calendarId, event.id, page) }
                val body = response.body()
                if (response.isSuccessful && body != null) {
                    body.attendees.orEmpty() to (body.moreAttendees == 1)
                } else {
                    SyncLog.w(TAG, "Could not read page $page of the guests of event ${event.id} (HTTP ${response.code()}${response.protonErrorSuffix()})")
                    null
                }
            } catch (e: Exception) {
                SyncLog.w(TAG, "Could not read page $page of the guests of event ${event.id} (${e.message})")
                null
            }
        })
        SyncLog.d(TAG, "Event ${event.id}: ${first.size} guest(s) on the first page, ${all.first.size} in all" +
            if (all.second) "" else " (incomplete)")
        return all
    }

    /**
     * Read the guests' answers Proton holds for an event. Null on any failure: the caller then keeps
     * the phone's copy, which is what every upload did before, so a failed read can never stop an
     * upload or start a retry loop. Blocking on purpose: the upload functions are suspend functions at
     * the coroutine codegen ceiling, and a call here adds no suspension point to them.
     */
    private fun fetchServerAttendees(account: Account, calendarId: String, eventId: String): ServerAttendees? = try {
        val response = runBlocking { apiClient.getCalendarEvent(account.name, calendarId, eventId) }
        if (response.isSuccessful) {
            response.body()?.event?.let { serverAttendeesOf(account, calendarId, it) }
        } else {
            SyncLog.w(TAG, "Could not read guests' answers for event $eventId (HTTP ${response.code()}${response.protonErrorSuffix()}); using the phone's copy")
            null
        }
    } catch (e: Exception) {
        SyncLog.w(TAG, "Could not read guests' answers for event $eventId (${e.message}); using the phone's copy")
        null
    }

    /**
     * The user's own addresses ([ownAddresses]) and the organiser: rows whose answer is made on this phone,
     * never reset. No calendar member in it: another member's address is a guest like any other, to be
     * invited, updated and asked again.
     */
    private fun ownGuestEmails(account: Account, organizer: String): Set<String> =
        (ownAddresses(keyManager.getAddressEmails(account.name), account.name) + organizer)
            .map { normalizeGuestEmail(it) }
            .toSet()

    private fun toLocalGuests(attendees: List<AttendeeInfo>, uids: List<String>, own: Set<String>): List<LocalGuest> =
        buildLocalGuests(attendees.map { it.email }, attendees.map { it.status }, own, uids)

    /**
     * Record the guests of an event this account organises, as the download just wrote them from Proton
     * ([downloadedGuestRecord]), so the first phone edit of an event created in Proton can tell a guest
     * the phone added from one Proton already invited. Only while an invitation switch is on (the record
     * is unused otherwise), only on calendars this account owns. [onlyIfAbsent]: an unchanged event
     * keeps a record it already has. Non-suspend, never throws.
     */
    private fun recordGuestBaseline(
        provider: ContentProviderClient,
        account: Account,
        calInfo: CalendarInfo,
        event: CalendarEventDetail,
        androidEventId: Long,
        onlyIfAbsent: Boolean
    ) {
        try {
            if (event.isOrganizer != 1 || !ownsCalendar(account, calInfo)) return
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            if (!prefs.getBoolean(SyncPreferences.sendCalendarInvitesKey(account.name), false) &&
                !prefs.getBoolean(SyncPreferences.sendCalendarUpdatesKey(account.name), false) &&
                !prefs.getBoolean(SyncPreferences.sendCalendarCancellationsKey(account.name), false)
            ) return
            val key = SyncPreferences.eventAttendeesKey(event.id)
            if (onlyIfAbsent && prefs.contains(key)) return
            val record = downloadedGuestRecord(
                hasGuests = !event.effectiveAttendees.isNullOrEmpty(),
                readGuests = { readAttendees(provider, androidEventId).map { it.email } },
                current = prefs.getStringSet(key, null)?.map { normalizeGuestEmail(it) }?.toSet(),
                appOwnsRecord = prefs.contains("invite_sent_${event.id}"),
                pending = prefs.getStringSet("invite_pending_${event.id}", null).orEmpty()
            ) ?: return
            // The phone's guests by now, not Proton's, when an app changed the event since the download read or wrote it: one
            // added there would count as invited, and never get an invitation (2.2.10, round 11).
            if (editedByAnApp(provider, androidEventId)) return
            prefs.edit().putStringSet(key, record).apply()
            SyncLog.d(TAG, "Recorded ${record.size} guest(s) of event ${event.id} as Proton lists them")
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not record the guests of event ${event.id}: ${e.message}")
        }
    }

    /**
     * This account owns the calendar (Proton's OWNER / SUPER_OWNER bits on its OWN member, [isCalendarOwner]),
     * not merely a share of it. False when no member is this account's.
     */
    private fun ownsCalendar(account: Account, calInfo: CalendarInfo?): Boolean =
        isCalendarOwner(calInfo?.members, keyManager.getAddressEmails(account.name))

    /**
     * Plan an organiser's UPDATE of an event with guests: who is emailed, and what each guest's answer
     * is on Proton and in the invitation (see GuestStatuses.kt for the rules).
     *
     * Guests' answers are read from Proton when the event has guests. The upload's own GET is reused
     * when it ran; otherwise a separate read is made, so the upload's cached SEQUENCE baseline is left
     * exactly as it was. Without that read every phone edit sent the phone's copy of the answers back
     * to Proton, and the phone's copy is stale by design: an answer never marks an event as changed.
     */
    private fun planUpdateGuests(
        account: Account,
        provider: ContentProviderClient,
        androidEventId: Long,
        protonCalendarId: String,
        protonEventId: String,
        row: LocalEventRow,
        parts: EventIcalParts,
        attendees: List<AttendeeInfo>,
        existingMapping: CalendarEventSyncEntity,
        existingEvent: CalendarEventDetail?,
        updateUid: String,
        organizerInfo: OrganizerDecision,
        suppressAttendeeEmails: Boolean,
        serverDtStart: String?,
        serverDtEnd: String?,
        serverRrule: String?,
        currentDtStart: String?,
        currentDtEnd: String?,
        currentRrule: String?
    ): GuestStatusPlan {
        val own = ownGuestEmails(account, organizerInfo.effectiveOrganizer)
        val guests = toLocalGuests(attendees, listOf(row.uid2445, updateUid), own)
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val hasGuests = guests.any { !it.own }
        val previous = prefs.getStringSet(SyncPreferences.eventAttendeesKey(protonEventId), null)
            ?.map { normalizeGuestEmail(it) }?.toSet()
        // Proton first: who it already lists decides who is new, and what each answer is. Also when the
        // phone removed every guest, so Proton can be told whom it no longer has.
        val server = when {
            !hasGuests && (previous.orEmpty() - own).isEmpty() -> null
            existingEvent != null -> serverAttendeesOf(account, protonCalendarId, existingEvent)
            else -> fetchServerAttendees(account, protonCalendarId, protonEventId)
        }
        // A record without any email sent is Proton's own list, recorded by the download (recordGuestBaseline).
        val previousFromProton = previous != null && !prefs.contains("invite_sent_$protonEventId")
        val onServer = server?.let { s ->
            val listed = guestsListedByProton(guests, s.statusByToken.keys)
            // On an event created in Proton, a guest Proton does not list counts as added on the phone.
            // That only holds when the list is complete, and when the tokens are understood at all:
            // guests matching none of them means the tokens, not the guests, are unknown here.
            if (previous == null && (s.truncated || (listed.isEmpty() && s.count > 0))) null else listed
        }
        val currentEmails = guests.map { it.email }.toSet()
        val recordedOnServer = if (server == null || server.truncated || previous == null) null else
            emailsListedByProton(
                previous - currentEmails, listOf(row.uid2445, updateUid), server.statusByToken.keys,
                taken = guests.flatMap { g -> listOf(row.uid2445, updateUid).map { attendeeToken(it, g.email) } }.toSet()
            )
        val pendingKey = "invite_pending_$protonEventId"
        val pending = prefs.getStringSet(pendingKey, null).orEmpty().map { normalizeGuestEmail(it) }.toSet()
        val breaking = isBreakingChange(serverDtStart, serverDtEnd, serverRrule, currentDtStart, currentDtEnd, currentRrule)
        val recipients = if (suppressAttendeeEmails) InviteRecipients.NONE else {
            val baseline = existingMapping.sharedFingerprint
            val owed = owedEmails(prefs, protonEventId, existingMapping.updateSent, existingEvent)
            planInviteRecipients(
                previous = previous,
                current = currentEmails,
                own = own,
                prevSent = prefs.getStringSet("invite_sent_$protonEventId", null).orEmpty().map { normalizeGuestEmail(it) }.toSet(),
                prevFailed = prefs.getStringSet("invite_failed_$protonEventId", null).orEmpty().map { normalizeGuestEmail(it) }.toSet(),
                sendInvites = prefs.getBoolean(SyncPreferences.sendCalendarInvitesKey(account.name), false),
                sendUpdates = prefs.getBoolean(SyncPreferences.sendCalendarUpdatesKey(account.name), false),
                sendCancellations = prefs.getBoolean(SyncPreferences.sendCalendarCancellationsKey(account.name), false),
                // Occurrences deleted on the phone reach the local row only after this upload; one whose guests get its own
                // cancellation in this run (a single edit's, exdatesToldApart) is no change to mail about by itself (2.2.10).
                // An update carrying out "Keep mine" puts the phone's version over a newer one of Proton's. Where that moves the
                // event, or brings back a day excluded there, its guests may have been mailed the other version: they hear of the
                // one that now stands, also where the phone's own change was the guest list alone (review finding R13-CAL-4: it
                // moved the event back on Proton with no email to anyone). Where it changes nothing of that they do not: Proton's
                // change may be the same guest added there, and each would get an update about nothing.
                sharedChanged = CancelledSingleEdits.exdatesTold(parts.newExdates, exdatesToldApart[androidEventId]) ||
                    ownSharedChange(provider, androidEventId, row.asRead, baseline) ||
                    (EventConflictGuard.isLocalWins(context, account.name, protonEventId) && undoesProtonsChange(
                        serverDtStart, serverDtEnd, serverRrule, currentDtStart, currentDtEnd, currentRrule,
                        cleartextCards(existingEvent?.sharedEvents), parts.exdateStr
                    )),
                onServer = onServer,
                pending = pending,
                recordedOnServer = recordedOnServer,
                previousFromProton = previousFromProton,
                owedUpdates = owed.updatees,
                owedCancellations = owed.removed
            )
        }
        // Remember who is about to be invited before the upload puts them on Proton: if this run dies
        // between the upload and the email, the next one must still see them as new, not as guests
        // Proton's own client invited. sendUpdateInviteEmails forgets them once it has a result.
        if (recipients.invitees.isNotEmpty()) {
            prefs.edit().putStringSet(pendingKey, pending + recipients.invitees).apply()
        }
        val reaskPending = prefs.getStringSet("invite_reask_$protonEventId", null).orEmpty().map { normalizeGuestEmail(it) }.toSet()
        // The user's own tokens: their rows are left out of the guests (resolveOrganizer), while Proton may still list one.
        val userTokens = own.flatMap { attendeeTokenCandidates(it, listOf(row.uid2445, updateUid)) }.toSet()
        val plan = planGuestStatuses(
            guests, server?.statusByToken, server?.count ?: 0, recipients, breaking, reaskPending,
            addedToProton = guestsNewToProton(
                guests, server?.statusByToken?.keys, server?.truncated == false,
                recordedMatched = !recordedOnServer.isNullOrEmpty(), userTokens = userTokens
            ),
            removedFromProton = recordedOnServer.orEmpty() - own,
            sharedEventId = server?.sharedEventId ?: existingEvent?.sharedEventId,
            userTokens = userTokens
        )
        if (hasGuests || plan.removedFromProton.isNotEmpty()) logGuestPlan("Update", androidEventId, plan, server, breaking)
        return plan
    }

    /**
     * The guests of event [protonEventId] an earlier update still owes an email ([rememberOwedEmails]): one Proton acknowledged
     * in a run that ended before its emails ([updateSent], the updates without an answer, null), or one of those that Proton's
     * copy ([copy], which an update after one always reads) turns out to be. Nobody when none of them got there: the update
     * going up now tells its own change, and there is none to tell once the user has undone it. Non-suspend.
     */
    private fun owedEmails(prefs: android.content.SharedPreferences, protonEventId: String, updateSent: String?, copy: CalendarEventDetail?): InviteRecipients {
        if (updateSent != null && (copy == null || !SentUpdate.isCopyOf(updateSent, copy))) return InviteRecipients.NONE
        fun owed(key: String) = prefs.getStringSet(key, null).orEmpty().map { normalizeGuestEmail(it) }.toSet()
        return InviteRecipients(
            invitees = emptySet(), updatees = owed("invite_owed_$protonEventId"), removed = owed("invite_removed_$protonEventId")
        )
    }

    /**
     * Who the update of event [protonEventId] about to go up is to mail ([recipients]) besides its new guests, who are kept as
     * pending: the existing guests it tells of a change and the ones it removes (2.2.10, round 11). No email goes out before
     * Proton acknowledged the update, so should its answer not arrive, the update that goes up at the next sync tells them
     * (planInviteRecipients: owedUpdates, owedCancellations), once, and also when that one has nothing of its own to tell.
     * Kept once the update is ready and its digest recorded ([buildUpdateSyncOp], [noteUpdateSent]; review finding R11-REV-7):
     * without one [owedEmails] takes them for guests of an update Proton acknowledged, and one that could not be prepared had
     * the next update tell them of a change that never went. [forgetOwedEmails] drops them. Each update's plan replaces the one
     * before, whose guests it has read ([owedEmails]). Non-suspend.
     */
    private fun rememberOwedEmails(protonEventId: String, recipients: InviteRecipients) {
        if (recipients.updatees.isEmpty() && recipients.removed.isEmpty()) return forgetOwedEmails(protonEventId)
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putStringSet("invite_owed_$protonEventId", recipients.updatees.ifEmpty { null })
            .putStringSet("invite_removed_$protonEventId", recipients.removed.ifEmpty { null })
            .apply()
    }

    /**
     * Nobody is owed an email about event [protonEventId] any more ([rememberOwedEmails]): Proton acknowledged the update, whose
     * emails go out now, and never twice, whatever becomes of that run; it refused the update for good; or its copy, changed
     * by somebody else since, came down ([forgetOwedOfOtherVersion]). Non-suspend.
     */
    private fun forgetOwedEmails(protonEventId: String) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        if (!prefs.contains("invite_owed_$protonEventId") && !prefs.contains("invite_removed_$protonEventId")) return
        prefs.edit().remove("invite_owed_$protonEventId").remove("invite_removed_$protonEventId").apply()
    }

    /**
     * The download has written Proton's version of [event] into the phone's row ([existing]: its mapping before, null for a new
     * one): what an update without an answer still owed its guests goes where that version ends it (SentUpdate.endsOwed,
     * 2.2.10, round 11). Non-suspend.
     */
    private fun forgetOwedOfOtherVersion(event: CalendarEventDetail, existing: CalendarEventSyncEntity?) {
        if (SentUpdate.endsOwed(mapped = existing != null, existing?.updateSent, event)) forgetOwedEmails(event.id)
    }

    /**
     * Whether event row [id]'s update has a shared change of its own to mail its guests about, besides the new EXDATEs
     * (planUpdateGuests; [baseline], its mapping's): the row as the update sends it ([read]; until round 11 as it was by
     * then, so guests were mailed about an edit saved since that did not go up) against its baseline. For the update of a
     * series whose deleted single edits' dates are told apart in this run ([exdatesToldApart], uploadSeriesOfEdits,
     * 2.2.10): none while its row waits for no upload of its own (a clean row has no change of its own, whatever its
     * baseline, which a mapping last written before 1.6.25 lacks: review finding F5 of the merge of B-119, whose series'
     * update mailed beside the edit's cancellation), and the dates told apart that its EXDATE column holds are none either
     * (a calendar app that deletes a single edit's row writes its date there: finding F2 of that review,
     * CancelledSingleEdits.ownChange). Non-suspend.
     */
    private fun ownSharedChange(provider: ContentProviderClient, id: Long, read: EventAsRead, baseline: String?): Boolean {
        val toldApart = exdatesToldApart[id] ?: return baseline == null || baseline != read.fingerprint
        if (!isRowDirty(provider, id)) return false
        if (baseline == null) return true
        val zone = ICalUtils.normalizeTimezone(read.shared.getOrNull(EventConflictGuard.COLUMN_EVENT_TIMEZONE) ?: "UTC")
        return CancelledSingleEdits.ownChange(read.shared, baseline, toldApart, zone)
    }

    /**
     * Plan the first upload of a single-occurrence edit of a series with guests (a CREATE with
     * RECURRENCE-ID). For the guests this is a change to a meeting they already answered: they keep
     * their answer to the series, read from the parent on Proton, unless the occurrence moved, when
     * the invitation asks them again. Before, every such edit asked everybody again.
     */
    private fun planOverrideGuests(
        account: Account,
        provider: ContentProviderClient,
        protonCalendarId: String,
        androidEventId: Long,
        row: LocalEventRow,
        attendees: List<AttendeeInfo>,
        organizerInfo: OrganizerDecision,
        parts: EventIcalParts,
        suppressAttendeeEmails: Boolean
    ): GuestStatusPlan {
        val own = ownGuestEmails(account, organizerInfo.effectiveOrganizer)
        val guests = toLocalGuests(attendees, listOf(row.uid2445), own)
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val emailed = !suppressAttendeeEmails && prefs.getBoolean(SyncPreferences.sendCalendarInvitesKey(account.name), false)
        val recipients = if (emailed) {
            InviteRecipients(emptySet(), guests.filter { !it.own }.map { it.email }.toSet(), emptySet())
        } else InviteRecipients.NONE
        val parentId = row.originalId
        val parentMapping = parentId?.let { runBlocking { calendarEventSyncDao.getByAndroidId(account.name, it) } }
        val server = parentMapping?.let { fetchServerAttendees(account, protonCalendarId, it.protonEventId) }
        val moved = isOccurrenceMoved(
            row.dtStartMillis, parts.effectiveDtEndMillis, row.originalInstanceTime,
            parentId?.let { parentDurationMillis(provider, it) }
        )
        val plan = planGuestStatuses(
            guests, server?.statusByToken, server?.count ?: 0, recipients, breaking = moved,
            userTokens = own.flatMap { attendeeTokenCandidates(it, listOf(row.uid2445)) }.toSet()
        )
        if (guests.any { !it.own }) logGuestPlan("Occurrence edit", androidEventId, plan, server, moved)
        return plan
    }

    /** How long one occurrence of the series [parentId] lasts, or null when the row cannot tell. */
    private fun parentDurationMillis(provider: ContentProviderClient, parentId: Long): Long? = try {
        provider.query(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, parentId),
            arrayOf(CalendarContract.Events.DTSTART, CalendarContract.Events.DTEND, CalendarContract.Events.DURATION),
            null, null, null
        )?.use { c ->
            if (!c.moveToFirst()) return@use null
            val duration = if (c.isNull(2)) null else c.getString(2)
            when {
                !duration.isNullOrBlank() -> parseIcalDurationMillis(duration)
                !c.isNull(1) && !c.isNull(0) -> c.getLong(1) - c.getLong(0)
                else -> null
            }
        }
    } catch (e: Exception) {
        SyncLog.w(TAG, "Could not read the duration of series $parentId: ${e.message}")
        null
    }

    /** One line naming each guest's answer and where it came from: addresses (each a code in the log, LogRedaction), never the title. */
    private fun logGuestPlan(phase: String, androidEventId: Long, plan: GuestStatusPlan, server: ServerAttendees?, breaking: Boolean) {
        val answers = plan.guests.indices.filter { !plan.guests[it].own }.joinToString(", ") { i ->
            val email = plan.guests[i].email
            val source = when {
                email in plan.recipients.invitees -> "new"
                email in plan.askedAgain -> "asked again"
                plan.fromServer[i] -> "Proton"
                else -> "phone"
            }
            "$email=${protonStatusToPartstat(plan.statuses[i])} ($source)"
        }
        val r = plan.recipients
        SyncLog.i(TAG, "$phase of event $androidEventId, guests: $answers; timeChanged=$breaking, askAgain=${plan.reset}, " +
            "protonRead=${server != null}${if (server?.truncated == true) " (incomplete)" else ""}; " +
            "invite=${r.invitees}, update=${r.updatees}, cancel=${r.removed}" +
            (if (plan.addedToProton.isNotEmpty()) ", addToProton=${plan.addedToProton}" else "") +
            (if (plan.removedFromProton.isNotEmpty()) ", removeFromProton=${plan.removedFromProton}" else ""))
    }

    /** The upload's Attendees array with the planned answers (index-aligned, see [buildAttendeeIcs]). */
    private fun applyGuestPlan(apiAttendees: List<SyncAttendee>, plan: GuestStatusPlan): List<SyncAttendee> =
        if (apiAttendees.size != plan.statuses.size) apiAttendees
        else apiAttendees.mapIndexed { i, a -> a.copy(status = plan.statuses[i]) }

    /**
     * After Proton accepted the upload, give the phone's guest rows the answers Proton now holds, so
     * the calendar app shows them and a later upload starts from them. Written as the sync adapter, so
     * the event is not marked changed again; the user's own rows are left alone. Never throws: the
     * upload has already succeeded.
     */
    private fun mirrorGuestStatusesLocally(
        provider: ContentProviderClient,
        account: Account,
        androidEventId: Long,
        plan: GuestStatusPlan
    ) {
        if (plan.guests.none { !it.own }) return
        try {
            var changed = 0
            provider.query(
                CalendarContract.Attendees.CONTENT_URI,
                arrayOf(
                    CalendarContract.Attendees.ATTENDEE_EMAIL,
                    CalendarContract.Attendees.ATTENDEE_STATUS,
                    CalendarContract.Attendees._ID
                ),
                "${CalendarContract.Attendees.EVENT_ID} = ?",
                arrayOf(androidEventId.toString()),
                null
            )?.use { c ->
                while (c.moveToNext()) {
                    val email = c.getString(0) ?: continue
                    val target = plan.statusFor(email)?.let { protonToAndroidStatus(it) } ?: continue
                    if (c.getInt(1) == target) continue
                    provider.update(
                        ContentUris.withAppendedId(
                            SyncUtils.asCallerSyncAdapter(CalendarContract.Attendees.CONTENT_URI, account),
                            c.getLong(2)
                        ),
                        ContentValues().apply { put(CalendarContract.Attendees.ATTENDEE_STATUS, target) },
                        null, null
                    )
                    changed++
                }
            }
            if (changed > 0) SyncLog.i(TAG, "Event $androidEventId: $changed guest answer(s) on the phone now match Proton")
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not update guests' answers on the phone for event $androidEventId: ${e.message}")
        }
    }

    /**
     * The event's key as an invitation carries it (X-PM-SESSION-KEY, base64 of the raw key), from its
     * key packet, so a Proton guest answering from the email gets a copy of this event they can open.
     * Update emails used to go without it and without the shared event ID. Null when it cannot be read.
     */
    private fun invitationSessionKey(account: Account, sharedKeyPacket: String?): String? = try {
        sharedKeyPacket?.let { packet ->
            keyManager.recoverSessionKey(android.util.Base64.decode(packet, android.util.Base64.DEFAULT), account.name)
                ?.bytes?.let { android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP) }
        }
    } catch (e: Exception) {
        SyncLog.w(TAG, "Could not read the event key for the invitation: ${e.message}")
        null
    }

    /**
     * The event's key wrapped for each Proton guest this update adds ([GuestStatusPlan.addedToProton]),
     * so Proton gives them their own copy, as it does for a create. Proton's clients wrap the existing
     * key; the event keeps its key packet. An update used to send none, so a Proton guest added on the
     * phone got an invitation but no copy of the event. A guest whose key cannot be looked up is left
     * out, as an outside address. Null when there is nobody to add. Non-suspend, never throws.
     */
    private fun protonGuestKeyPackets(
        account: Account,
        plan: GuestStatusPlan,
        sessionKey: KeyManager.EventSessionKey
    ): List<ProtonAttendeeKeyPacket>? {
        if (plan.addedToProton.isEmpty()) return null
        return try {
            val keys = lookupProtonRecipientKeys(account, plan.addedToProton.sorted())
            if (keys.isEmpty()) return null
            val packets = keyManager.wrapSessionKeyForRecipients(sessionKey, keys.map { it.second })
            SyncLog.i(TAG, "Generated AddressKeyPackets for ${keys.size} added Proton guest(s) (update)")
            keys.mapIndexed { i, (email, _) ->
                ProtonAttendeeKeyPacket(email, android.util.Base64.encodeToString(packets[i], android.util.Base64.NO_WRAP))
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Failed to generate AddressKeyPackets for the added guests: ${e.message}")
            null
        }
    }

    /**
     * Each of [emails] that gets a copy of the event, with the key its AddressKeyPacket is wrapped to, in order; other
     * addresses, and any whose lookup fails, are left out. Since 2.2.10 (review finding INV-6) the key Proton's web
     * wraps it to (GuestKeyLookup.forSharedEvent, from keys/all): the same key as the guest's invitation, a post-quantum
     * guest's v6 one, and for a Proton address with end-to-end encryption off for mail the key of the web's second
     * question (InternalOnly=1). Up to 2.2.9 the older route's first key. Non-suspend: one or two blocking requests
     * each, every guest's on its own (GuestKeyLookup.forSharedEvents, review finding CG-1), so a lookup that stops
     * leaves out that guest alone, as up to 2.2.9, not every guest of the event. Never throws an exception.
     */
    private fun lookupProtonRecipientKeys(account: Account, emails: List<String>): List<Pair<String, String>> =
        GuestKeyLookup(apiClient, keyManager, account.name, TAG).forSharedEvents(emails)

    /** The invitation's guest lines, each with what it says about that guest's answer. */
    private fun inviteAttendeesFor(
        attendees: List<AttendeeInfo>,
        uid: String,
        plan: GuestStatusPlan?
    ): List<CalendarInviteSender.AttendeeInfo> = attendees.map { att ->
        CalendarInviteSender.AttendeeInfo(
            att.email, att.name, protonAttendeeToken(uid, att.email),
            plan?.invitePartstat(att.email) ?: "NEEDS-ACTION",
            role = if (att.type == CalendarContract.Attendees.TYPE_OPTIONAL) "OPT-PARTICIPANT" else "REQ-PARTICIPANT"
        )
    }

    /**
     * The event an update's emails describe ([sendUpdateInviteEmails]), with what the update carried over of Proton's own
     * properties ([extraLines], B-011, 2.2.10). Its own function since 2.2.10, so the sender's JVM locals stay well under
     * the limit. Non-suspend.
     */
    private fun updateInviteEvent(
        account: Account,
        row: LocalEventRow,
        parts: EventIcalParts,
        organizerInfo: OrganizerDecision,
        attendees: List<AttendeeInfo>,
        newSequence: Int,
        plan: GuestStatusPlan,
        sharedKeyPacket: String?,
        extraLines: String
    ): CalendarInviteSender.EventInfo = CalendarInviteSender.EventInfo(
        uid = row.uid2445, summary = row.title, description = row.description,
        location = row.location, dtStart = row.dtStartMillis, dtEnd = parts.effectiveDtEndMillis,
        timezone = row.timezone, allDay = row.allDay == 1, organizer = organizerInfo.effectiveOrganizer,
        attendees = inviteAttendeesFor(attendees, row.uid2445, plan),
        sharedEventId = plan.sharedEventId, sessionKey = invitationSessionKey(account, sharedKeyPacket),
        sequence = newSequence, userAddresses = keyManager.getAddressEmails(account.name),
        // No CREATED: the mapping knows when Proton last changed the event, not when it was made.
        created = 0,
        lastModified = System.currentTimeMillis(), availability = row.availability,
        rruleLine = parts.rruleStr.ifEmpty { null },
        exdateLines = parts.exdateStr.ifEmpty { null },
        recurrenceIdLine = parts.recurrenceIdStr.ifEmpty { null },
        organizerName = inviteOrganizerName(organizerInfo.organizerStr, account),
        zoneRules = parts.inviteZoneRules,
        dtStartText = parts.startText,
        dtEndText = parts.endText,
        extraLines = extraLines
    )

    /**
     * The emails after an organiser's successful UPDATE: cancellations to removed guests, invitations
     * to new ones, updates to existing ones, as [plan] decided. Returns true when a send failed, for
     * the invite retry counter. Non-suspend, like every helper of the upload functions.
     */
    private fun sendUpdateInviteEmails(
        account: Account,
        androidEventId: Long,
        protonEventId: String,
        row: LocalEventRow,
        parts: EventIcalParts,
        organizerInfo: OrganizerDecision,
        attendees: List<AttendeeInfo>,
        newSequence: Int,
        suppressAttendeeEmails: Boolean,
        plan: GuestStatusPlan,
        sharedKeyPacket: String?,
        /** The event's own properties the invitation carries besides its fields (EventCarryOver.forInvitation, B-011). */
        extraLines: String
    ): Boolean {
        if (suppressAttendeeEmails) return false
        return try {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            val sendInvites = prefs.getBoolean(SyncPreferences.sendCalendarInvitesKey(account.name), false)
            val sendUpdates = prefs.getBoolean(SyncPreferences.sendCalendarUpdatesKey(account.name), false)
            val sendCancellations = prefs.getBoolean(SyncPreferences.sendCalendarCancellationsKey(account.name), false)
            if (!sendInvites && !sendUpdates && !sendCancellations) return false

            val prevAttendeesKey = SyncPreferences.eventAttendeesKey(protonEventId)
            val currentAttendeeEmails = attendees.map { it.email.lowercase().trim() }.toSet()
            val sentKey = "invite_sent_$protonEventId"
            val failedKey = "invite_failed_$protonEventId"
            val prevSent = prefs.getStringSet(sentKey, emptySet()) ?: emptySet()
            val recipients = plan.recipients

            val inviteSender = CalendarInviteSender(
                apiClient, account.name, keyManager,
                includeTitleInSubject = prefs.getBoolean(
                    SyncPreferences.inviteSubjectIncludeTitleKey(account.name), false
                )
            )
            val eventInfo = updateInviteEvent(
                account, row, parts, organizerInfo, attendees, newSequence, plan, sharedKeyPacket, extraLines
            )

            // A queued cancellation to someone who is a guest again would take the event away from them.
            if (sendCancellations) {
                PendingCancellationStore.update(prefs, account.name) {
                    PendingCancellations.purgeReinvited(it, row.uid2445, eventInfo.recurrenceIdLine, currentAttendeeEmails)
                }
            }

            // 1. CANCEL to removed guests (only when cancellations are on; see planInviteRecipients): the
            // event naming only them, without STATUS:CANCELLED, which would cancel it for everybody.
            if (recipients.removed.isNotEmpty()) {
                val removedAttendees = recipients.removed.map { email ->
                    CalendarInviteSender.AttendeeInfo(email, null, protonAttendeeToken(row.uid2445, email))
                }
                sendOrQueueCancellations(account, prefs, eventInfo, removedAttendees, wholeEvent = false, "event $protonEventId")
            }

            // Guests Proton's own client invited count as reached, so a failed update to them is later
            // retried as an update, never as a fresh invitation that would reset their answer.
            // Asked-again guests whose email fails stay asked-again until an email reaches them.
            val reaskKey = "invite_reask_$protonEventId"
            val reaskPending = prefs.getStringSet(reaskKey, emptySet()) ?: emptySet()

            // 2. Invitations to new guests and updates to existing ones, each with its own wording
            if (recipients.invitees.isNotEmpty() || recipients.updatees.isNotEmpty()) {
                // Safe: runs on Dispatchers.IO via SyncUtils.runUninterruptible, not UI thread
                val result = runBlocking {
                    inviteSender.sendInvitationsAndUpdates(eventInfo, recipients.invitees, recipients.updatees)
                }
                val newSent = (prevSent - recipients.removed) + recipients.alreadyReached + result.sent
                val newFailed = result.failed
                val newReask = ((reaskPending - result.sent) + (plan.askedAgain intersect result.failed))
                    .filter { it in currentAttendeeEmails && (plan.statusFor(it) ?: PROTON_STATUS_NEEDS_ACTION) == PROTON_STATUS_NEEDS_ACTION }
                    .toSet()
                prefs.edit()
                    .putStringSet(sentKey, newSent)
                    .putStringSet(failedKey, newFailed)
                    .putStringSet(prevAttendeesKey, currentAttendeeEmails)
                    .putStringSet(reaskKey, newReask)
                    .remove("invite_pending_$protonEventId")
                    .apply()
                newFailed.isNotEmpty()
            } else {
                prefs.edit()
                    .putStringSet(sentKey, prevSent + recipients.alreadyReached)
                    .putStringSet(prevAttendeesKey, currentAttendeeEmails)
                    .remove("invite_pending_$protonEventId")
                    .apply()
                false
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Failed to send invite/cancel for event $androidEventId: ${e.message}")
            true
        }
    }

    // UploadOutcome lives in SyncOpVerdicts.kt.

    /**
     * Read an event from CalendarContract and upload it to Proton as a create or update.
     *
     * Either way the upload carries up to four iCal parts:
     *   - shared, type 2 (signed cleartext): UID, DTSTAMP, times, RRULE, EXDATE, ORGANIZER, SEQUENCE
     *   - shared, type 3 (encrypted): SUMMARY, DESCRIPTION, LOCATION
     *   - calendar, type 2 (signed cleartext): STATUS, TRANSP, EXDATE; a create leaves it out
     *     when it holds only the defaults
     *   - attendees, type 3 (encrypted): the ATTENDEE lines, when the event has guests
     *
     * A create ([uploadCreateEvent], [buildCreatePayload]) encrypts the shared type-3 part with the
     * calendar key and splits the PGP message into KeyPacket (PKESK) and DataPacket (SEIPD), both
     * base64-encoded for the API; the attendees part reuses that session key. An update
     * ([uploadUpdateEvent], [buildUpdateSyncOp]) re-encrypts under the event's existing session key
     * and sends no SharedKeyPacket.
     */
    private suspend fun uploadModifiedEvent(
        account: Account,
        provider: ContentProviderClient,
        androidEventId: Long,
        androidCalId: Long,
        syncResult: SyncResult,
        uploadContext: CalendarUploadContext,
        suppressAttendeeEmails: Boolean,
        extraExdates: List<String>? = null,
        extraExdateTz: String? = null
    ): UploadOutcome {
        val row = readEventRow(provider, androidEventId) ?: return UploadOutcome.DONE

        // A start Proton's calendar has no date for (before 1970 or after 2037) never goes up: the event is given up and named.
        if (!ProtonDates.hasStart(row.dtStartMillis)) {
            giveUpForItsDate(provider, account, androidEventId, row, syncResult)
            return UploadOutcome.DONE
        }

        val reminders = readReminders(provider, androidEventId) ?: return UploadOutcome.RETRY
        // The read is whole with it, and kept for the run's end too (CalendarRunNotes.sending, round 11).
        val attendees = readAttendeesToSend(provider, androidEventId, row, reminders) ?: return UploadOutcome.RETRY

        // 2-4. Calendar metadata, member id, and keys come from the upload context
        // prepared once per calendar in uploadDirtyEvents — saves 3 round-trips per event.
        val protonCalendarId = uploadContext.protonCalendarId
        val calInfo: CalendarInfo? = uploadContext.calInfo
        val memberId = uploadContext.memberId

        // Drop phantom attendee rows before they can reach Proton.
        //
        // AOSP's CalendarProvider2 fabricates an Attendees row for the calendar's OWNER_ACCOUNT
        // whenever an event was INSERTed with SELF_ATTENDEE_STATUS, which we did for guest-less
        // events until v1.6.25. Nobody invited those people. Uploading one either silently adds a
        // participant to a Proton event that had none, or gets the ENTIRE update rejected with
        // code 2011 "Not allowed to update attendee list" on a calendar the user does not organise.
        //
        // v1.6.25 stopped creating them, and an existing one is cleared the next time its event
        // updates from the server. But an event that never changes server-side keeps its phantom
        // indefinitely, so the upload has to defend itself rather than rely on that cleanup.
        //
        // BOTH conditions are required, deliberately. HAS_ATTENDEE_DATA=0 is written by us from
        // Proton's CLEARTEXT Attendees[] array, so it is Proton itself saying "this event has no
        // guests"; and every row must be one of the user's own addresses. A real guest list fails
        // the first test, and an event where the user invited a third party fails the second, so
        // neither is ever suppressed. Must run before resolveOrganizer(), which decides whether to
        // emit ORGANIZER at all from the attendee count.
        //
        // The decision lives in isPhantomOnlyAttendeeList() rather than here: uploadModifiedEvent
        // is a suspend function already at the Kotlin coroutine state-machine ceiling, and
        // inlining this block broke JVM codegen outright ("Couldn't transform method node").
        if (attendees.isNotEmpty() &&
            isPhantomOnlyAttendeeList(provider, account, androidEventId, attendees.map { it.email })
        ) {
            attendees.clear()
        }

        // Create or update? The mapping is the only thing that decides. Everything create-specific (SEQUENCE
        // inheritance, the type-2/type-3 iCal, and the calendar-key encryption) lives in uploadCreateEvent: an
        // update re-encrypts under the event's existing session key and never used any of it. Read before the
        // parts, whose time text is the server's own for a time the user did not touch (UploadTimes.plan).
        val existingMapping = calendarEventSyncDao.getByAndroidId(account.name, androidEventId)
        // A new occurrence's series, whose row it was made from (B-113).
        val seriesMapping = if (existingMapping == null) row.originalId?.let { calendarEventSyncDao.getByAndroidId(account.name, it) } else null
        // Not yet, when what goes up would replace Proton's data with the wrong values (B-113, B-012).
        uploadHold(account, uploadContext, existingMapping, seriesMapping, androidEventId, syncResult)?.let { return it }
        seriesUid(row, seriesMapping)
        val parts = buildIcalParts(
            row, reminders, uploadContext.calendarSettings, extraExdates, extraExdateTz,
            existingMapping, timeEditsOf(row, existingMapping)
        )
        // Also removes the user's own rows from attendees when the user organises the event (resolveOrganizer).
        val organizerInfo = resolveOrganizer(
            account, androidEventId, row, calInfo, attendees, protonOrganizerLine(account, row, existingMapping)
        )
        val attendeeIcs = buildAttendeeIcs(row.uid2445, attendees, keepRoles = !organizerInfo.organizerIsUser)

        val protonEventId = existingMapping?.protonEventId

        if (existingMapping != null && protonEventId != null) {
            return uploadUpdateEvent(
                account, provider, androidEventId, syncResult, uploadContext, suppressAttendeeEmails,
                row, parts, organizerInfo, attendeeIcs, attendees,
                existingMapping, protonEventId
            )
        }

        return uploadCreateEvent(
            account, provider, androidEventId, syncResult, uploadContext, suppressAttendeeEmails,
            row, parts, organizerInfo, attendeeIcs, attendees
        )
    }

    /**
     * Event row [androidEventId] ([row], as the upload read it), a new event or an edit, starts on a date Proton's calendar does not
     * have (ProtonDates) and is given up: it stays on this phone as it is, and no later sync tries it again until it is edited.
     * Named in the rejected-events notice like every other give-up (2.2.10, round 12), once, as its DIRTY flag goes with it:
     * through round 11 a log line was all there was, so a yearly birthday entered with its birth year 1958 never reached Proton
     * and nobody was told. Not named while the user has changed it since this upload read it ([clearSentEdit]): that version
     * goes up with the next sync, or is given up and named then. Nor where nothing of its own waits: an occurrence of it deleted
     * on the phone asks for this upload too (uploadCancelledOccurrenceParent), of a series given up and named before. A line of
     * its own for each event, whatever the others are called: two birthdays of one title are two events to correct (review
     * finding R12-REV-6), with the reason and what to do about it. Logs the row's id only. Non-suspend, off uploadModifiedEvent.
     */
    private fun giveUpForItsDate(
        provider: ContentProviderClient,
        account: Account,
        androidEventId: Long,
        row: LocalEventRow,
        syncResult: SyncResult
    ) {
        SyncLog.w(TAG, "Event $androidEventId starts before 1970 or after 2037, which Proton's calendar does not have; it is not sent, and this phone keeps it as it is")
        val waited = isRowDirty(provider, androidEventId)
        val settled = clearSentEdit(provider, account, androidEventId, row.asRead)
        // Given up: no longer an upload waiting, so its earlier failures go too, as for the other give-ups.
        clearUploadRejectionCounter(account.name, androidEventId)
        retireKeepMine(account, androidEventId)
        if (waited && settled) RejectedEventNotices.addUpload(
            account.name,
            rejectedEventTitle(row.title) to context.getString(me.proton.sync.R.string.notification_events_rejected_date)
        )
        synchronized(syncResult.stats) { syncResult.stats.numSkippedEntries++ }
    }

    /**
     * Whether a row's create or update waits for a later sync, with the outcome then ([UploadOutcome.RETRY]: the row keeps
     * its dirty flag), or null to go on. Three waits, all since 2.2.10:
     *  - its create went to Proton before without an answer, and Proton could not be asked for it this run ([linkSentCreates],
     *    which counted why): sent again it could be there twice.
     *  - the one-time repair reset the event and no download has re-applied it yet ([RepairHold], B-113): what the row holds
     *    may be blank or stale, and sending it would replace Proton's title, description and location. Not after a "Keep
     *    mine" answer, which chose the phone's version, nor for an answer to an invitation, which sends nothing of the
     *    event. A new occurrence waits while its series ([seriesMapping]) is reset: it was made from the series' row, and
     *    the re-apply gives it the series' restored fields. Counted as skipped, failing no run: every download looks at such
     *    an event (applyRepairPendingOnSkip), and one that failed reports why.
     *  - the calendar's default reminders could not be read ([DefaultReminders], B-012): whether the row's reminders are
     *    the inherited defaults or its own cannot be told, and either guess changes the user's Proton data. Fails the run
     *    once per calendar with the reason.
     * A deletion never comes here. Non-suspend, kept out of uploadModifiedEvent for the coroutine size limits.
     */
    private fun uploadHold(
        account: Account,
        uploadContext: CalendarUploadContext,
        mapping: CalendarEventSyncEntity?,
        seriesMapping: CalendarEventSyncEntity?,
        androidEventId: Long,
        syncResult: SyncResult
    ): UploadOutcome? {
        if (mapping == null && runNotes?.awaitsCreate(androidEventId) == true) return UploadOutcome.RETRY
        val resetWait = if (mapping != null) {
            RepairHold.waitsForDownload(
                mapping.lastModified,
                keepMine = EventConflictGuard.isLocalWins(context, account.name, mapping.protonEventId),
                answerOnly = mapping.cachedIsOrganizer == 0
            )
        } else RepairHold.occurrenceWaits(seriesMapping?.lastModified)
        if (resetWait) {
            SyncLog.i(TAG, "Event $androidEventId (protonId=${(mapping ?: seriesMapping)?.protonEventId}) waits: the repair reset " +
                (if (mapping != null) "it" else "its series") + " and no download has applied Proton's copy since, so it is not sent yet")
            synchronized(syncResult.stats) { syncResult.stats.numSkippedEntries++ }
            return UploadOutcome.RETRY
        }
        val settings = uploadContext.settingsRead
        if (DefaultReminders.holdsUpload(settings)) {
            if (uploadContext.settingsHoldCounted.compareAndSet(false, true)) {
                synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ }
                SyncUtils.recordSwallowedFailure(
                    "calendar", account.name, DefaultReminders.uploadHeldReason(settings.httpCode), settings.cause
                )
            }
            SyncLog.i(TAG, "Event $androidEventId waits: the default reminders of its calendar " +
                "(${uploadContext.protonCalendarId.take(8)}) could not be read")
            return UploadOutcome.RETRY
        }
        return null
    }

    /**
     * A new occurrence of a series on Proton ([seriesMapping], null for anything else) goes up under the UID Proton stores
     * for the series (EventUid.ofOccurrence, B-033, 2.2.10), not the one the series row gives, cut as for a new event: an
     * event already on Proton keeps its stored UID. Before the parts and the guests' tokens, which carry it. Non-suspend,
     * kept out of uploadModifiedEvent for the coroutine size limits.
     */
    private fun seriesUid(row: LocalEventRow, seriesMapping: CalendarEventSyncEntity?) {
        if (seriesMapping == null || row.originalId == null) return
        val uid = EventUid.ofOccurrence(row.uid2445, seriesMapping.cachedUid)
        if (uid != row.uid2445) {
            SyncLog.d(TAG, "New occurrence of series ${seriesMapping.protonEventId}: going up under the series' stored UID")
            row.uid2445 = uid
        }
    }

    /**
     * The guests' parts of an update ([built], made from the row's UID before the update read Proton's), under the UID the
     * update sends ([updateUid]: Proton's stored one, the mapping's cached UID or the event's as its GET answers it), and
     * the row's UID set to it, which the update's emails and its queued cancellations carry (B-033, 2.2.10, the review of
     * the long UIDs). An event uploaded by 2.2.9 or earlier whose UID write-back failed keeps its long UID on the row: then
     * cut to its first 191 characters, which Proton stores, it is cut to its last 191 now, so the guests' X-PM-TOKENs, the
     * ATTENDEE lines and the update emails no longer matched the UID the update's parts carry. The guests' mail clients took
     * the update for another event, and Proton could not match a guest's answer by token. Called once the guests are
     * planned, whose matching of Proton's tokens tries the row's UID too (planUpdateGuests). Unchanged when they agree, as
     * for every event whose row holds Proton's UID. Non-suspend.
     */
    private fun attendeeIcsUnder(
        androidEventId: Long,
        updateUid: String,
        row: LocalEventRow,
        attendees: List<AttendeeInfo>,
        organizerInfo: OrganizerDecision,
        built: AttendeeIcsParts
    ): AttendeeIcsParts {
        if (row.uid2445 == updateUid) return built
        SyncLog.d(TAG, "Event $androidEventId: the guests' tokens and the update's emails go under Proton's stored UID")
        row.uid2445 = updateUid
        return buildAttendeeIcs(updateUid, attendees, keepRoles = !organizerInfo.organizerIsUser)
    }

    /**
     * The UPDATE half of [uploadModifiedEvent]: the Proton event already exists, so the shared
     * content is re-encrypted under that event's existing session key rather than a fresh one,
     * and no SharedKeyPacket is sent.
     *
     * Split out of uploadModifiedEvent so each half gets its own coroutine state machine. The
     * combined function exceeded what the Kotlin JVM back-end can transform ("Couldn't transform
     * method node") — see the note above the uploadModifiedEvent support helpers.
     */
    private suspend fun uploadUpdateEvent(
        account: Account,
        provider: ContentProviderClient,
        androidEventId: Long,
        syncResult: SyncResult,
        uploadContext: CalendarUploadContext,
        suppressAttendeeEmails: Boolean,
        row: LocalEventRow,
        parts: EventIcalParts,
        organizerFromRow: OrganizerDecision,
        attendeeIcs: AttendeeIcsParts,
        attendees: List<AttendeeInfo>,
        existingMapping: CalendarEventSyncEntity,
        protonEventId: String
    ): UploadOutcome {
        val protonCalendarId = uploadContext.protonCalendarId
        val calInfo: CalendarInfo? = uploadContext.calInfo
        val memberId = uploadContext.memberId
        val uid2445 = row.uid2445
        val rrule = row.rrule
        val originalId = row.originalId
        val timeBlock = parts.timeBlock
        val apiNotifications = parts.apiNotifications
        val apiColor = parts.apiColor

        // ---- UPDATE path: re-encrypt with the existing session key ----
        SyncLog.i(TAG, "Uploading updated event $androidEventId (protonId=$protonEventId) to Proton")

        val baseline = resolveUpdateBaseline(
            account = account,
            provider = provider,
            row = row,
            protonCalendarId = protonCalendarId,
            existingMapping = existingMapping,
            parts = parts,
            syncResult = syncResult,
            androidEventId = androidEventId
        ) ?: return UploadOutcome.RETRY
        val existingSharedKeyPacket = baseline.existingSharedKeyPacket
        val existingEvent = baseline.existingEvent
        val isOrganizerOnServer = baseline.isOrganizerOnServer
        val authoritativeUid = baseline.authoritativeUid
        val serverDtStart = baseline.serverDtStart
        val serverDtEnd = baseline.serverDtEnd
        val serverRrule = baseline.serverRrule
        // The GET's line whenever the update read the event (baseline.existingEvent), else the cached one stands.
        val organizerInfo = settleOrganizer(
            organizerFromRow, baseline.serverOrganizerLine.takeIf { baseline.existingEvent != null }, androidEventId
        )

        // If no SharedKeyPacket, this is an event we were invited to (not organizer).
        // Only update our attendee participation status and, since 2.2.10, our own reminders and colour, not the event content.
        if (existingSharedKeyPacket == null || isOrganizerOnServer == 0) {
            return uploadAttendeeRsvp(
                account = account,
                provider = provider,
                androidEventId = androidEventId,
                calInfo = calInfo,
                protonCalendarId = protonCalendarId,
                protonEventId = protonEventId,
                existingEvent = existingEvent,
                parts = parts,
                mapping = existingMapping,
                row = row,
                serverSeconds = baseline.serverSeconds,
                syncResult = syncResult
            )
        }
        settleRecurrenceId(parts, baseline.serverRecurrenceId, androidEventId)

        // Use the authoritative UID from the API response — Proton rejects updates with a
        // different UID (error 2008). The top-level UID field is reliable for all events,
        // including third-party imports (Google etc.) where the iCal cleartext may omit it.
        val serverUid = authoritativeUid
        val updateUid = serverUid ?: uid2445
        if (serverUid != null && serverUid != uid2445) {
            SyncLog.d(TAG, "Using server UID '$serverUid' instead of local UID '$uid2445' for event $androidEventId")
        }

        // Recover the session key from the PKESK packet. A v6 key packet (RFC 9580) gives an AEAD key, which the update
        // writes SEIPDv2 under (KeyManager.EventSessionKey, 2.2.10, B-113); before, such an edit ended below for good.
        val keyPacketBytesForUpdate = android.util.Base64.decode(existingSharedKeyPacket, android.util.Base64.DEFAULT)
        val sessionKey = keyManager.recoverSessionKey(keyPacketBytesForUpdate, account.name)
            ?: run {
                SyncLog.e(TAG, "Could not recover session key from SharedKeyPacket for $protonEventId; keeping the edit for the next sync")
                // The edit is the user's, and it is the only copy: clearing the dirty flag here threw it
                // away and reported success. A session key that will not open is usually a key ring the
                // account has since rotated, which heals on its own once the ring is re-read, so the row
                // stays dirty and the framework retries. One that never opens failed every sync for ever
                // through 2.2.9; it counts a strike now, when it is the only upload of the run that failed
                // on the phone (EventUploadRefusals, 2.2.10): a rotated ring fails every such edit at once.
                SyncUtils.invalidateKeyCache(account.name)
                reportLocalUploadFailure(
                    account, syncResult, androidEventId,
                    "Could not open the key for an event that was edited on this phone, so the change has not been sent yet", null
                )
                return UploadOutcome.RETRY
            }

        // Smart SEQUENCE: only increment when the DTSTART, DTEND or RRULE text changed; a title or description
        // change keeps it. Broader than Proton web's rule (withVeventSequence: a moved instant, a flipped all-day
        // flag, or a rule neither equal after normalisation nor a subset), since a respelled rule or a dropped
        // one-day all-day DTEND counts here too, but never below it, so a receiver never takes an update for an
        // old one. Whether guests are asked again is decided apart from this (isBreakingChange).
        // serverDtStart / serverDtEnd / serverRrule come from the cache or the GET above.
        // Proton's own SEQUENCE when the GET read one above the mapping's, which "Keep mine" leaves from before the
        // collision (UpdateCache, 2.2.10).
        val storedSequence = UpdateCache.sequenceBase(existingMapping.sequence, baseline.serverSequence)
        // Compare structural properties — build current values for comparison
        val (currentDtStartLine, currentDtEndLine, currentRrule) = ICalUtils.structuralLines(timeBlock, rrule)
        val newSequence = decideUpdateSequence(
            account = account,
            androidEventId = androidEventId,
            originalId = originalId,
            storedSequence = storedSequence,
            serverDtStart = serverDtStart,
            serverDtEnd = serverDtEnd,
            serverRrule = serverRrule,
            currentDtStartLine = currentDtStartLine,
            currentDtEndLine = currentDtEndLine,
            currentRrule = currentRrule
        )

        // Each guest's answer, and who is emailed about this change, decided once: the same plan feeds
        // the Attendees array below and the invitation after the upload, so Proton and the guests are
        // told the same thing. See planUpdateGuests.
        val guestPlan = planUpdateGuests(
            account, provider, androidEventId, protonCalendarId, protonEventId, row, parts, attendees,
            existingMapping, existingEvent, updateUid, organizerInfo, suppressAttendeeEmails,
            serverDtStart, serverDtEnd, serverRrule, currentDtStartLine, currentDtEndLine, currentRrule
        )
        // The guests' tokens and the update's emails carry the UID the update sends, not the row's (B-033, 2.2.10).
        val updateAttendeeIcs = attendeeIcsUnder(androidEventId, updateUid, row, attendees, organizerInfo, attendeeIcs)

        val updateSyncOp = buildUpdateSyncOp(
            account = account,
            provider = provider,
            androidEventId = androidEventId,
            syncResult = syncResult,
            row = row,
            parts = parts,
            organizerInfo = organizerInfo,
            attendeeIcs = updateAttendeeIcs,
            attendees = attendees,
            protonEventId = protonEventId,
            updateUid = updateUid,
            newSequence = newSequence,
            sessionKey = sessionKey,
            guestPlan = guestPlan,
            memberId = memberId,
            carryOver = baseline.carryOver
        ) ?: return UploadOutcome.RETRY

        val updateResult = runCatching {
            apiClient.syncCalendarEvents(
                accountName = account.name,
                calendarId = protonCalendarId,
                body = CalendarEventSyncRequest(
                    memberId = memberId,
                    events = listOf(updateSyncOp)
                )
            )
        }
        // Personal part AFTER the update, whatever its outcome, so a member who cannot modify the
        // shared event still gets their own reminders and colour saved.
        //
        // It used to go first, and the update then undid it: an update operation that carries no
        // Notifications resets this member's reminders to "inherit the calendar defaults". Seen on
        // hardware: the personal endpoint answered "server now has notifications=2" for reminders
        // at 0 and 5 minutes, and after the update and a full re-download the event had the
        // calendar's defaults instead (15 minutes as a notification plus 15 as an email). So every
        // reminder change made on the phone to an existing event was replaced on Proton by the
        // defaults, while the phone kept showing the user's own reminders.
        val personalSaved = pushPersonalPart(account, protonCalendarId, protonEventId, apiNotifications, apiColor)
        // Recorded at once, whatever the update's outcome, a refused or failed one included (the second round's review, F3).
        settlePushedPersonalPart(account, existingMapping, parts, personalSaved)
        val updateResponse = updateResult.getOrThrow()

        if (updateResponse.isSuccessful) {
            settleUpdateOpResponse(
                updateResponse = updateResponse,
                provider = provider,
                account = account,
                androidEventId = androidEventId,
                row = row,
                syncResult = syncResult,
                parts = parts,
                existingMapping = existingMapping,
                guestPlan = guestPlan,
                personalSaved = personalSaved,
                apiNotifications = apiNotifications,
                apiColor = apiColor,
                protonEventId = protonEventId,
                newSequence = newSequence
            )?.let { return it }
            // Refresh the cache with what we just sent so the next upload can skip
            // the GET. SharedKeyPacket is invariant for the event lifetime; structural
            // fields and UID get updated to the values we just signed.
            calendarEventSyncDao.upsert(
                buildUpdatedMapping(
                    existingMapping = existingMapping,
                    parts = parts,
                    personalSaved = personalSaved,
                    serverLastEditTime = serverStamp(updateResponse.body()),
                    newSequence = newSequence,
                    existingSharedKeyPacket = existingSharedKeyPacket,
                    updateUid = updateUid,
                    currentDtStartLine = currentDtStartLine,
                    currentDtEndLine = currentDtEndLine,
                    currentRrule = currentRrule,
                    read = row.asRead,
                    organizerLine = organizerInfo.organizerStr.trim(),
                    sharedEventId = guestPlan.sharedEventId,
                    serverModifyTime = serverModifyTime(updateResponse.body()),
                    carryOver = baseline.carryOver
                )
            )

            finishUpdateSuccess(
                provider = provider,
                account = account,
                androidEventId = androidEventId,
                protonEventId = protonEventId,
                row = row,
                parts = parts,
                organizerInfo = organizerInfo,
                attendees = attendees,
                existingMapping = existingMapping,
                newSequence = newSequence,
                suppressAttendeeEmails = suppressAttendeeEmails,
                guestPlan = guestPlan,
                existingSharedKeyPacket = existingSharedKeyPacket,
                carryOver = baseline.carryOver
            )
            synchronized(syncResult.stats) { syncResult.stats.numUpdates++ }
        } else {
            return handleUpdateHttpFailure(
                updateResponse = updateResponse,
                provider = provider,
                account = account,
                androidEventId = androidEventId,
                protonEventId = protonEventId,
                row = row,
                syncResult = syncResult
            )
        }
        return UploadOutcome.DONE
    }

    /**
     * The RECURRENCE-ID line of an update of a single edit that neither its row nor its mapping's record names (an edit the
     * download could not link to its series, whose record is an older version's: the bare local time every version before
     * 1.11.5 kept of a timed edit in a zone, or nothing, from before 1.6.13): Proton's own ([serverLine]), from the read the
     * update is built on, which such a mapping always makes (UpdateCache.usable; 2.2.10, review finding R9CAL-REV-2). Set in
     * [parts] before anything is built from them, so the signed card, the emails and the mapping carry it. Without it the
     * update made the single edit an event of the series' UID, and a guest's calendar put it in the place of the whole
     * series. Logs the row's id only. Non-suspend.
     */
    private fun settleRecurrenceId(parts: EventIcalParts, serverLine: String?, androidEventId: Long) {
        if (parts.recurrenceIdStr.isNotEmpty()) return
        parts.recurrenceIdStr = ICalUtils.cachedRecurrenceIdLine(serverLine)
        if (parts.recurrenceIdStr.isNotEmpty()) {
            SyncLog.i(TAG, "Event $androidEventId is a single edit neither its row nor its record names; its update carries the RECURRENCE-ID read from Proton")
        }
    }

    /**
     * Null means the GET failed: the log and the counter are already done ([updateReadFailed]), and the caller must RETRY.
     * So since round 11 for an event Proton has a newer version of than the phone, whose edit is dealt with ([meetsNewerCopy]).
     * [androidEventId]: the row the update is for ([row]), whose failures a refused GET counts (EventUploadRefusals, 2.2.10).
     */
    private suspend fun resolveUpdateBaseline(
        account: Account,
        provider: ContentProviderClient,
        row: LocalEventRow,
        protonCalendarId: String,
        existingMapping: CalendarEventSyncEntity,
        /** What the update is about to send, whose RECURRENCE-ID the event's record may not give ([settleRecurrenceId]). */
        parts: EventIcalParts,
        syncResult: SyncResult,
        androidEventId: Long
    ): UpdateBaseline? {
        // Fast path: if we cached the server fields on a previous sync or upload, skip
        // GET /calendar/events/{id} for organizer-owned events (~230 ms saved per event).
        // The RSVP-only branch below still requires the GET because it walks the server's
        // attendee list to find our token, which we don't cache.
        val protonEventId = existingMapping.protonEventId
        val cachedSharedKeyPacket = existingMapping.cachedSharedKeyPacket
        // Also only with Proton's ORGANIZER line known: rows synced before it was cached read it once here. The same for
        // what the parts carry over (EventCarryOver, B-011): rows synced before 2.2.10 read the event once here. And never
        // after "Keep mine", which leaves the mapping as Proton's copy was before the collision (UpdateCache, 2.2.10). Nor for
        // an event whose newest version this run did not bring to the phone (CalendarRunNotes, round 11), or an earlier one
        // could not (marked to be downloaded again), nor while an earlier update's answer is missing (SentUpdate).
        val canUseCache = UpdateCache.usable(
            cachedIsOrganizer = existingMapping.cachedIsOrganizer,
            sharedKeyPacketKnown = cachedSharedKeyPacket != null,
            organizerLineKnown = existingMapping.cachedOrganizerLine != null,
            carryOverKnown = EventCarryOver.of(existingMapping) != null,
            keepMine = EventConflictGuard.isLocalWins(context, account.name, protonEventId),
            recurrenceIdKnown = parts.recurrenceIdStr.isNotEmpty() || existingMapping.cachedRecurrenceId.isNullOrBlank(),
            current = existingMapping.syncTag != EventRetimePlanner.RETIME_TAG && existingMapping.updateSent == null &&
                runNotes?.isCurrent(existingMapping.protonCalendarId, protonEventId) != false
        )

        val existingSharedKeyPacket: String?
        val existingEvent: CalendarEventDetail?
        val isOrganizerOnServer: Int
        val authoritativeUid: String?
        val serverDtStart: String?
        val serverDtEnd: String?
        val serverRrule: String?
        val serverOrganizerLine: String?
        var serverSeconds: Long? = null

        if (canUseCache) {
            SyncLog.d(TAG, "Using cached event fields for $protonEventId, skipping GET")
            existingSharedKeyPacket = cachedSharedKeyPacket
            existingEvent = null
            isOrganizerOnServer = 1
            authoritativeUid = existingMapping.cachedUid
            serverDtStart = existingMapping.cachedDtStartLine
            serverDtEnd = existingMapping.cachedDtEndLine
            serverRrule = existingMapping.cachedRrule
            serverOrganizerLine = existingMapping.cachedOrganizerLine
        } else {
            val eventDetailResponse = apiClient.getCalendarEvent(account.name, protonCalendarId, protonEventId)
            if (!eventDetailResponse.isSuccessful) {
                updateReadFailed(account, syncResult, androidEventId, protonEventId, eventDetailResponse)
                return null
            }
            existingEvent = eventDetailResponse.body()?.event
            serverSeconds = eventDetailResponse.headers().getDate("Date")?.let { it.time / 1000 }
            if (meetsNewerCopy(account, provider, existingMapping, existingEvent, androidEventId, row, parts, syncResult)) return null
            // The same reader the cache writer uses, so the GET branch and the cached branch cannot
            // drift apart. A null event gives nulls, exactly as the hand-rolled joins did: their
            // ?: "" left one empty line, which matched no property.
            val cache = existingEvent?.let { extractEventCacheFields(it) }
            existingSharedKeyPacket = cache?.sharedKeyPacket
            isOrganizerOnServer = cache?.isOrganizer ?: 0
            authoritativeUid = cache?.uid
            serverDtStart = cache?.dtStartLine
            serverDtEnd = cache?.dtEndLine
            serverRrule = cache?.rrule
            serverOrganizerLine = cache?.organizerLine
        }

        return UpdateBaseline(
            existingSharedKeyPacket = existingSharedKeyPacket,
            existingEvent = existingEvent,
            isOrganizerOnServer = isOrganizerOnServer,
            authoritativeUid = authoritativeUid,
            serverDtStart = serverDtStart,
            serverDtEnd = serverDtEnd,
            serverRrule = serverRrule,
            serverOrganizerLine = serverOrganizerLine,
            // Only for an event this account organises: an invitation's answer sends nothing of the event itself.
            carryOver = if (canUseCache) EventCarryOver.of(existingMapping)
            else existingEvent?.takeIf { isOrganizerOnServer == 1 }?.let { serverCarryOver(account, it) },
            serverSequence = existingEvent?.let { extractEventCacheFields(it).sequence },
            serverRecurrenceId = existingEvent?.let { extractEventCacheFields(it).recurrenceId },
            serverSeconds = serverSeconds
        )
    }

    /**
     * Whether the update of event row [rowId] ([row], as the upload read it) goes no further because Proton's copy, as the
     * update has just read it ([event]), was changed after the version the phone's edit was made to ([mapping];
     * UpdateCache.newerOnProton, 2.2.10, round 11): sent, the edit would replace that change without a question. The run's
     * download did not bring it: its request failed, the event did not decrypt or could not be written, it lies outside a
     * Custom range, or it changed since. The edit is dealt with here and now (UpdateCache.meets; review finding R11-REV-3):
     *  - shared fields or guests changed on the phone: both versions are held and the user is asked, as the download's own
     *    check does it ([classifyLocalCollision]);
     *  - only this member's reminders or colour: they go up without the event ([sendOwnPartAlone]), and so they do where
     *    deleted occurrences wait besides;
     *  - occurrences deleted on the phone, whose series' row holds no other edit: they wait for the next sync, whose download
     *    brings Proton's version, and which this run asks for itself (CalendarRunNotes.awaitsDownload). Where the
     *    phone cannot take that version, an upload that failed, counted and told as any other ([reportUploadFailure]).
     * And the mapping is marked to be downloaded again (EventRetimePlanner.RETIME_TAG), which brings an event outside the range
     * down too (OutOfWindowRefresh), also after a "Keep Proton's", and the calendar's cursor dropped: not where the phone
     * cannot take that version (CalendarRunNotes.givenUp), as the next download would end as the last one did.
     * Not after "Keep mine", which chose the phone's version, nor for an invitation, whose answer replaces nothing of the event,
     * nor when that newer copy is an earlier update of this phone's whose answer did not arrive (SentUpdate).
     * Non-suspend: its request and the app's own records block on this IO thread.
     */
    private fun meetsNewerCopy(
        account: Account,
        provider: ContentProviderClient,
        mapping: CalendarEventSyncEntity,
        event: CalendarEventDetail?,
        rowId: Long,
        row: LocalEventRow,
        parts: EventIcalParts,
        syncResult: SyncResult
    ): Boolean {
        if (event == null || event.isOrganizer == 0 || event.sharedKeyPacket == null) return false
        if (!UpdateCache.newerOnProton(event.changeTime, mapping.lastModified)) return false
        if (EventConflictGuard.isLocalWins(context, account.name, event.id)) return false
        if (SentUpdate.isCopyOf(mapping.updateSent, event)) return false
        val givenUp = runNotes?.givenUp(mapping.protonCalendarId, event.id, marked = mapping.syncTag == EventRetimePlanner.RETIME_TAG) == true
        if (!givenUp) runBlocking {
            calendarEventSyncDao.setSyncTag(account.name, listOf(event.id), EventRetimePlanner.RETIME_TAG)
            resetCalendarCursor(account, mapping.protonCalendarId)
        }
        val newer = "Proton has a newer version of it (${event.changeTime} after ${mapping.lastModified}) that " +
            if (givenUp) "this phone cannot take" else "this sync did not bring to the phone"
        // A row without an edit of its own goes up for its deleted occurrences alone (uploadCancelledOccurrenceParent).
        val edited = isRowDirty(provider, rowId)
        val ownPartOnly = !edited || changedPersonallyOnly(provider, account, event, mapping, rowId)
        if (edited && ownPartOnly) sendOwnPartAlone(provider, account, mapping, event, rowId, row, parts, newer)
        when (UpdateCache.meets(ownPartOnly, occurrences = !edited || parts.hasExtraExdates, givenUp)) {
            UpdateCache.NewerCopy.ASK -> {
                EventConflictGuard.hold(context, account.name, event.id)
                SyncLog.w(TAG, "Collision on event ${event.id} (row $rowId): it was changed on this phone, and $newer. " +
                    "Holding BOTH versions and asking the user; this event is skipped by download and upload until answered.")
                notifyEventConflict(account, mapping.protonCalendarId, event, rowId, provider)
                // Its answer is the user's own, as for one the download held before this upload took its rows.
                heldForAnswer(account) { listOf(rowId) + waitingOccurrences(provider, rowId).orEmpty() }
            }
            UpdateCache.NewerCopy.WAIT -> {
                SyncLog.i(TAG, "Deleted occurrences of event $rowId (protonId=${event.id}) wait: $newer; the next one excludes them from it")
                synchronized(syncResult.stats) { syncResult.stats.numSkippedEntries++ }
                runNotes?.awaitsDownload()
            }
            UpdateCache.NewerCopy.STUCK -> {
                SyncLog.w(TAG, "Deleted occurrences of event $rowId (protonId=${event.id}) cannot be sent: $newer")
                reportUploadFailure(account, syncResult, rowId, UpdateCache.STUCK_REASON, noticeReason = null)
            }
            UpdateCache.NewerCopy.OWN_PART -> Unit
        }
        return true
    }

    /**
     * This member's reminders and colour of event row [rowId], the only thing its edit changed, sent without the event, which
     * Proton has a newer version of ([newer] says which, for the log; [meetsNewerCopy], 2.2.10, review finding R11-REV-3), and
     * the edit settled. As an invitation's upload sends them (InviteePersonalPart.plan): what the phone changed since the last
     * sync, the rest as Proton has it now ([event]), for a row without a record of that sync (last synced before 2.2.10) the
     * phone's, as an ordinary update sends them. Where Proton does not take them the row waits for the next sync, twice
     * ([ownPartGivenUp]); then the user is told, as after an update whose personal part did not go. Non-suspend.
     */
    private fun sendOwnPartAlone(
        provider: ContentProviderClient,
        account: Account,
        mapping: CalendarEventSyncEntity,
        event: CalendarEventDetail,
        rowId: Long,
        row: LocalEventRow,
        parts: EventIcalParts,
        newer: String
    ) {
        val push = if (mapping.personalBaseline == null) {
            InviteePersonalPart.Push(parts.apiNotifications, parts.apiColor, remindersFromPhone = true, colorFromPhone = true)
        } else InviteePersonalPart.plan(
            mapping.personalBaseline, parts.personalState, parts.apiNotifications, parts.apiColor,
            protonKnown = true, event.notifications, event.color
        )
        SyncLog.i(TAG, "Event $rowId (protonId=${event.id}): $newer; " + if (push == null) "nothing of it is left to send from this phone"
            else "this phone changed only this member's reminders or colour, which go up without the event")
        if (push != null) {
            val saved = runBlocking { pushPersonalPart(account, mapping.protonCalendarId, event.id, push.notifications, push.color) }
            val settled = saved || ownPartGivenUp(rowId, "Update")
            settleInviteePersonalPart(account, mapping, parts, push, saved, row.title, settled)
            if (!settled) return
        }
        clearUploadRejectionCounter(account.name, rowId)
        clearSentEdit(provider, account, rowId, row.asRead)
    }

    /**
     * The read of the event an update is built on ([resolveUpdateBaseline]) that Proton answered with a failure: the edit
     * waits, its row keeping the dirty flag. Through 2.2.9 the run failed with no reason recorded (an unexpected error), at
     * every sync for as long as Proton refused the read. Since 2.2.10 the status is the reason, as for the update itself,
     * and a refusal counts a strike of the upload (EventUploadRefusals, [reportUploadNotTaken]), but for an event
     * [protonEventId] Proton deleted that the deletion rules keep on this phone ([skipEditOfDeletedEvent]). Reads the
     * error body once. Non-suspend.
     */
    private fun updateReadFailed(
        account: Account,
        syncResult: SyncResult,
        androidEventId: Long,
        protonEventId: String,
        response: retrofit2.Response<*>
    ) {
        val errorBody = try { response.errorBody()?.string() } catch (_: Exception) { null } ?: "no body"
        SyncLog.e(TAG, "Failed to fetch event detail for update: HTTP ${response.code()}${ProtonApiError.describe(errorBody)}")
        reportUploadNotTaken(
            account, syncResult, androidEventId, response.code(), errorBody, "read an event edited on this phone from Proton", protonEventId
        )
    }

    /**
     * What [event], as Proton answered a GET with it, carries over through an update (EventCarryOver, B-011, 2.2.10): its
     * shared parts, the encrypted one decrypted with the keys the upload context unlocked. Null when a part did not
     * decrypt: the update then goes up without them, as before 2.2.10, rather than not at all. Logs names only. Non-suspend.
     */
    private fun serverCarryOver(account: Account, event: CalendarEventDetail): EventCarryOver.Lines? {
        val parts = try {
            calendarDecryptor.decryptSharedParts(account.name, event)
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not read what event ${event.id} keeps on Proton: ${e.message}")
            null
        } ?: run {
            SyncLog.w(TAG, "Event ${event.id}: a shared part did not decrypt, so nothing of Proton's own can be carried over")
            return null
        }
        return EventCarryOver.ofParts(parts)
    }

    /**
     * Everything an update sends: the two shared iCals, the calendar-level one, their signatures, the type-3
     * re-encryption under the event's existing session key, and the operation itself.
     *
     * Null means the upload is over for this run and the caller must return RETRY: the type-3 failure inside has already
     * counted its failure, and the row keeps its dirty flag (2.2.10; through 2.2.9 the flag was cleared and the caller
     * returned GAVE_UP, which dropped the edit).
     *
     * Not suspend, deliberately, so this bytecode leaves the caller's coroutine state machine. It must only be
     * called from an IO thread: the added-guest key lookup blocks on the network through runBlocking.
     */
    private fun buildUpdateSyncOp(
        account: Account,
        provider: ContentProviderClient,
        androidEventId: Long,
        syncResult: SyncResult,
        row: LocalEventRow,
        parts: EventIcalParts,
        organizerInfo: OrganizerDecision,
        attendeeIcs: AttendeeIcsParts,
        attendees: List<AttendeeInfo>,
        protonEventId: String,
        updateUid: String,
        newSequence: Int,
        sessionKey: KeyManager.EventSessionKey,
        guestPlan: GuestStatusPlan,
        memberId: String?,
        /** What Proton's stored parts hold that this update carries over (EventCarryOver, B-011); null: not known, none sent. */
        carryOver: EventCarryOver.Lines?
    ): CalendarEventSyncOperation? {
        val cr = "\r\n"
        val title = row.title
        val description = row.description
        val location = row.location
        val nowStamp = parts.nowStamp
        val prodId = parts.prodId
        val timeBlock = parts.timeBlock
        val rruleStr = parts.rruleStr
        val exdateStr = parts.exdateStr
        val statusStr = parts.statusStr
        val transpStr = parts.transpStr
        val recurrenceIdStr = parts.recurrenceIdStr
        val organizerStr = organizerInfo.organizerStr
        val calendarMemberEmail = organizerInfo.calendarMemberEmail
        val attendeeIcsLines = attendeeIcs.icsLines
        val apiAttendees = attendeeIcs.apiAttendees

        // SharedEventContent type-2: signed structural data for update
        val updateType2ICal = ICalUtils.sharedStructuralPart(
            prodIdLine = prodId,
            uid = updateUid,
            dtStamp = nowStamp,
            recurrenceIdLine = recurrenceIdStr,
            timeBlock = timeBlock,
            rruleLine = rruleStr,
            exdateLine = exdateStr,
            organizerLine = organizerStr,
            sequence = newSequence,
            extraLines = EventCarryOver.render(carryOver?.signed)
        )

        SyncLog.d(TAG, "Update type-2 for event $androidEventId: seq=$newSequence hasRrule=${rruleStr.isNotEmpty()} hasExdate=${exdateStr.isNotEmpty()}")

        // SharedEventContent type-3: encrypted sensitive data for update, with what Proton's part held that the phone has
        // no field for (CREATED, a video meeting's link: EventCarryOver, B-011, 2.2.10)
        val updateType3ICal = ICalUtils.sharedEncryptedPart(
            prodId, updateUid, nowStamp, null, title, description, location, EventCarryOver.render(carryOver?.encrypted)
        )
        SyncLog.d(TAG, "Update type-3 for event $androidEventId: hasDesc=${description.isNotEmpty()} hasLoc=${location.isNotEmpty()}")
        if (carryOver == null) {
            SyncLog.d(TAG, "Update of event $androidEventId: what Proton's parts hold besides the phone's fields is not known; none carried over")
        } else if (!carryOver.isEmpty) {
            SyncLog.d(TAG, "Update of event $androidEventId carries Proton's ${EventCarryOver.names(carryOver).joinToString(", ")} over")
        }

        // CalendarEventContent type-2: calendar-level signed data (STATUS, TRANSP, EXDATE)
        val updateCalICal = "BEGIN:VCALENDAR${cr}${prodId}VERSION:2.0${cr}BEGIN:VEVENT${cr}" +
            "UID:$updateUid${cr}" +
            "DTSTAMP:$nowStamp${cr}" +
            exdateStr +
            statusStr +
            transpStr +
            "END:VEVENT${cr}END:VCALENDAR"

        // Sign all three parts with the calendar owner's address key — Proton verifies
        // signatures against the calendar-owner address key, not the account default
        // (multi-address accounts otherwise fail with code=2001).
        val updateType2Sig = keyManager.sign(account.name, calendarMemberEmail, updateType2ICal)
        val updateType3Sig = keyManager.sign(account.name, calendarMemberEmail, updateType3ICal)
        val updateCalSig = keyManager.sign(account.name, calendarMemberEmail, updateCalICal)

        // Encrypt type-3 with the recovered session key → raw SEIPD packet bytes
        val seipdBytes = try {
            keyManager.encryptWithSessionKey(updateType3ICal, sessionKey)
        } catch (e: Exception) {
            SyncLog.e(TAG, "Failed to encrypt update type-3 with session key: ${e.message}", e)
            // The edit stays pending (2.2.10): through 2.2.9 the dirty flag was cleared here, so the user's edit never
            // reached Proton and the next change there replaced it, with a log line only (EventUploadRefusals: a failure
            // on the phone, counted by B-017's rule).
            reportLocalUploadFailure(account, syncResult, androidEventId, "Could not prepare an event edited on this phone for Proton", e)
            return null
        }
        val updateDataPacketB64 = android.util.Base64.encodeToString(seipdBytes, android.util.Base64.NO_WRAP)

        // Build AttendeesEventContent for update (encrypt with reused session key).
        //
        // Deliberately NOT ICalUtils.attendeesEncryptedPart, which the create's two sites share: this one
        // passes the SERVER's UID and they pass the row's own, and nothing would catch a later edit that
        // swapped them, because both are non-blank strings of the same shape. Proton would then answer 2008
        // to every update, in silence. So the envelope is written twice on purpose: keep the two in step.
        var updateAttendeesContent: List<EventPart>? = null
        var updateApiAttendees: List<SyncAttendee>? = null
        if (attendees.isNotEmpty()) {
            val attendeesICal = "BEGIN:VCALENDAR${cr}${prodId}VERSION:2.0${cr}BEGIN:VEVENT${cr}" +
                "UID:$updateUid${cr}" +
                "DTSTAMP:$nowStamp${cr}" +
                attendeeIcsLines +
                "END:VEVENT${cr}END:VCALENDAR"
            val attendeesSig = keyManager.sign(account.name, calendarMemberEmail, attendeesICal)
            val attendeesSeipdBytes = try {
                keyManager.encryptWithSessionKey(attendeesICal, sessionKey)
            } catch (e: Exception) {
                SyncLog.w(TAG, "Failed to encrypt attendees for update: ${e.message}")
                null
            }
            if (attendeesSeipdBytes != null) {
                val attendeesDataB64 = android.util.Base64.encodeToString(attendeesSeipdBytes, android.util.Base64.NO_WRAP)
                updateAttendeesContent = listOf(
                    EventPart(type = 3, data = attendeesDataB64, signature = attendeesSig, memberId = null, author = null)
                )
            }
            updateApiAttendees = applyGuestPlan(apiAttendees, guestPlan)
        }

        val sharedParts = listOf(
            EventPart(type = 2, data = updateType2ICal, signature = updateType2Sig, memberId = null, author = null),
            EventPart(type = 3, data = updateDataPacketB64, signature = updateType3Sig, memberId = null, author = null)
        )
        // And who it is to tell of a change or of their removal, should its answer not arrive (round 11).
        if (noteUpdateSent(account, protonEventId, sharedParts)) rememberOwedEmails(protonEventId, guestPlan.recipients)

        // The update sync operation: NO SharedKeyPacket, NO CalendarKeyPacket
        return CalendarEventSyncOperation(
            id = protonEventId,
            event = CalendarEventSyncData(
                sharedKeyPacket = null,
                sharedEventContent = sharedParts,
                calendarKeyPacket = null,
                calendarEventContent = listOf(
                    EventPart(type = 2, data = updateCalICal, signature = updateCalSig, memberId = null, author = null)
                ),
                attendeesEventContent = updateAttendeesContent,
                attendees = updateApiAttendees,
                addedProtonAttendees = protonGuestKeyPackets(account, guestPlan, sessionKey),
                removedAttendeeAddresses = guestPlan.removedAttendeeAddresses
                // Notifications and Color are deliberately NOT sent here: they are this
                // member's personal part and go via the dedicated endpoint below, so they
                // survive even when this update is rejected for touching the attendee list.
            )
        )
    }

    /**
     * The update about to go up for event [protonEventId], which carries [sharedParts], kept with the event's mapping before
     * the request (SentUpdate, 2.2.10, round 11): should its answer not arrive, the next sync knows Proton's copy for this
     * phone's own. Its answer takes the record off ([buildUpdatedMapping]). A record that cannot be written only leaves the
     * next sync asking, as before. Whether it was written. Non-suspend, off uploadUpdateEvent.
     */
    private fun noteUpdateSent(account: Account, protonEventId: String, sharedParts: List<EventPart>): Boolean = try {
        val digest = SentUpdate.digestOf(sharedParts)
        digest != null && runBlocking {
            val before = calendarEventSyncDao.getByProtonId(account.name, protonEventId)?.updateSent
            calendarEventSyncDao.setUpdateSent(account.name, protonEventId, SentUpdate.adding(before, digest)) > 0
        }
    } catch (e: Exception) {
        SyncLog.w(TAG, "Could not record the update of event $protonEventId before it went (${e.javaClass.simpleName})")
        false
    }

    /**
     * The SEQUENCE this update will carry: one more when the DTSTART, DTEND or RRULE text changed, and never below
     * the parent's. Not Proton web's rule (see the caller); it only has to rise whenever web's would.
     */
    private suspend fun decideUpdateSequence(
        account: Account,
        androidEventId: Long,
        originalId: Long?,
        storedSequence: Int,
        serverDtStart: String?,
        serverDtEnd: String?,
        serverRrule: String?,
        currentDtStartLine: String?,
        currentDtEndLine: String?,
        currentRrule: String?
    ): Int {
        val structuralChanged = serverDtStart != currentDtStartLine ||
            serverDtEnd != currentDtEndLine ||
            (serverRrule ?: "") != (currentRrule ?: "")
        var newSequence = if (structuralChanged) storedSequence + 1 else storedSequence
        // For single-edits (RECURRENCE-ID), SEQUENCE must be >= parent's SEQUENCE
        if (originalId != null) {
            val parentMapping = calendarEventSyncDao.getByAndroidId(account.name, originalId)
            if (parentMapping != null && newSequence < parentMapping.sequence) {
                newSequence = parentMapping.sequence
            }
        }
        if (structuralChanged) {
            SyncLog.d(TAG, "Structural change detected for event $androidEventId, incrementing SEQUENCE $storedSequence → $newSequence")
        }

        return newSequence
    }

    /**
     * The verdict on the operation Proton actually applied.
     *
     * Non-null means the caller must return it: a rejection is GAVE_UP after three strikes and RETRY before
     * that. NULL MEANS ACCEPTED, carry on, which is the opposite of the create half's payload helper, where
     * null means stop. Do not copy `?: return` onto this call.
     */
    private fun settleUpdateOpResponse(
        updateResponse: retrofit2.Response<Map<String, Any>>,
        provider: ContentProviderClient,
        account: Account,
        androidEventId: Long,
        row: LocalEventRow,
        syncResult: SyncResult,
        parts: EventIcalParts,
        existingMapping: CalendarEventSyncEntity,
        guestPlan: GuestStatusPlan,
        personalSaved: Boolean,
        apiNotifications: List<EventNotification>?,
        apiColor: String?,
        protonEventId: String,
        newSequence: Int
    ): UploadOutcome? {
        val op = firstSyncOpResult(updateResponse.body())
        if (op.code != null && op.code != 1000 && op.code != 1001) {
            // An event Proton deleted that the deletion rules keep on this phone: its edit waits, no rejection counted and
            // never given up (review finding RV-CAL-GONE-EDIT of the round-2 merge).
            if (skipEditOfDeletedEvent(account, syncResult, androidEventId, protonEventId, null, op.code)) return UploadOutcome.RETRY
            val gaveUp = handleUploadOpRejection(
                provider, account, androidEventId, row, op.code, op.error, "Update", syncResult,
                // Deleted occurrences are a shared change the local row does not show yet.
                if (parts.hasExtraExdates) null else existingMapping.sharedFingerprint,
                guestPlan.matchesServer, personalSaved
            )
            // The personal part went its own way and is recorded (settlePushedPersonalPart, B-035); a row given up without it
            // keeps the mark of what the phone holds (the second round's review, F3).
            if (gaveUp) recordClearedReminders(account, existingMapping, apiNotifications, personalSaved, settled = true)
            // Nobody is told of a change Proton refused for good, unless an earlier update without an answer may have brought
            // one there, whose guests have heard nothing yet (rememberOwedEmails).
            if (gaveUp && existingMapping.updateSent == null) forgetOwedEmails(protonEventId)
            return if (gaveUp) UploadOutcome.GAVE_UP else UploadOutcome.RETRY
        }
        clearUploadRejectionCounter(account.name, androidEventId)
        // Only when there was something to save: with no reminders and no colour of this member's own, the
        // call carried nulls and its failure changed nothing.
        if (!personalSaved && (apiNotifications != null || apiColor != null)) reportUnsavedPersonalPart(account, row.title)
        SyncLog.i(TAG, "Successfully updated event $androidEventId on Proton (protonId=$protonEventId, opCode=${op.code}, seq=$newSequence)")

        return null
    }

    /**
     * [serverLastEditTime] with a line in the log. If the "carried no LastEditTime" line ever starts
     * appearing, the response shape changed: each upload then leaves its mapping at the last time of
     * Proton's it knew ([uploadStamp]), and the next sync reads the event once more.
     *
     * The parsing itself lives in UploadSettleDecisions.kt so it can be tested.
     */
    private fun serverStamp(responseBody: Map<String, Any>?): Long? {
        val stamp = serverLastEditTime(responseBody)
        if (stamp == null) {
            SyncLog.w(TAG, "events/sync response carried no LastEditTime; the mapping keeps the last time known of Proton's, and the next sync reads the event again")
        } else {
            SyncLog.d(TAG, "Stamped the mapping with the server's change time ($stamp)")
        }
        return stamp
    }

    /** The mapping row a successful update leaves behind, cache fields and all. */
    private fun buildUpdatedMapping(
        existingMapping: CalendarEventSyncEntity,
        /**
         * What went up: the RECURRENCE-ID line, and of this member's own part after the update
         * ([EventIcalParts.apiNotifications], its personalState).
         */
        parts: EventIcalParts,
        /** Whether Proton took that personal part. */
        personalSaved: Boolean,
        serverLastEditTime: Long?,
        newSequence: Int,
        existingSharedKeyPacket: String?,
        updateUid: String,
        currentDtStartLine: String?,
        currentDtEndLine: String?,
        currentRrule: String?,
        /**
         * The event as the update was built from: what both sides now have, never the row as it is by now, which may hold an
         * edit saved meanwhile (EventAsRead, 2.2.10, round 11).
         */
        read: EventAsRead,
        organizerLine: String,
        sharedEventId: String?,
        serverModifyTime: Long?,
        carryOver: EventCarryOver.Lines?
    ): CalendarEventSyncEntity {
        return existingMapping.copy(
            // The server's clock, never this phone's (uploadStamp, 2.2.10).
            lastModified = uploadStamp(serverLastEditTime, existingMapping.lastModified),
            sequence = newSequence,
            cachedSharedKeyPacket = existingSharedKeyPacket,
            cachedDtStartLine = currentDtStartLine,
            cachedDtEndLine = currentDtEndLine,
            cachedRrule = currentRrule,
            cachedUid = updateUid,
            cachedIsOrganizer = 1,
            // Keep the override marker current on edits (the line is "" for non-overrides ->
            // null), so the master-selection fallback stays correct. One nothing gave a line for
            // (an unlinked single edit an older version recorded as a bare local time, whose copy
            // on Proton names no occurrence either) stays as recorded (2.2.10, round 9): through
            // round 9 it was erased, and the event was taken for one that is no single edit.
            cachedRecurrenceId = parts.recurrenceIdStr.takeIf { it.isNotEmpty() } ?: existingMapping.cachedRecurrenceId,
            // Re-baseline the collision fingerprint: this upload is a new moment where
            // both sides agree. Leaving the old value would describe the state BEFORE
            // the edit we just sent, so the next time this event went dirty for a
            // personal-part change the comparison would differ and raise a collision
            // prompt for a change that collides with nothing.
            sharedFingerprint = read.fingerprint,
            // The times the cached lines above are the text for (UploadTimes).
            cachedTimes = read.times,
            // The ORGANIZER line just signed ("" for none), which is now Proton's.
            cachedOrganizerLine = organizerLine,
            cachedSharedEventId = sharedEventId ?: existingMapping.cachedSharedEventId,
            cachedModifyTime = serverModifyTime ?: existingMapping.cachedModifyTime,
            // What this update sent besides the phone's fields, which is now all Proton's parts hold of the kind (B-011).
            cachedSignedExtras = carryOver?.signed.orEmpty(),
            cachedEncryptedExtras = carryOver?.encrypted.orEmpty(),
            // The guests this update sent, now Proton's too: the next guest edit's baseline (GuestBaseline, 2.2.10).
            guestFingerprint = read.guestFingerprint(guestOwnAddresses(existingMapping.accountName)),
            // The row is settled: the mark follows what Proton took, or what the phone holds when it took nothing, as the
            // update reset Proton's reminders (ClearedReminders, B-035; the second round's review, F3).
            remindersCleared = ClearedReminders.afterUpload(
                existingMapping.remindersCleared, parts.apiNotifications, personalSaved, settled = true
            ),
            // What Proton took of this member's part; not saved when it took nothing after the update's reset, so the phone's
            // part counts as a change of its own until it goes up (PersonalBaseline.UNSAVED).
            personalBaseline = PersonalBaseline.afterPush(
                existingMapping.personalBaseline, parts.personalState, parts.apiNotifications, personalSaved, organiser = true
            ),
            // Proton acknowledged this one, so no earlier update's answer matters any more (SentUpdate, round 11).
            updateSent = null
        )
    }

    /**
     * We are an attendee, not the organizer: only our own participation status goes up, and since 2.2.10 our own reminders
     * and colour ([parts]: apiNotifications, apiColor) through the personal part, never the event content
     * (InviteePersonalPart). Until 2.2.10 an invitation's upload sent the answer alone and returned before the personal
     * part, so a reminder or colour set on the phone for an event the user was invited to never reached Proton. The answer
     * goes first, then the personal part, as Proton's Android calendar does (UpdateParticipationStatusUseCase), and Proton's
     * web saves an attendee's reminders and colour through the same endpoint (getUpdatePersonalEventPayload). Only when the
     * user changed them on this phone since the last sync, as Proton's clients send it with an answer only when they change
     * it: the phone's copy may be older than Proton's (InviteePersonalPart.plan, the second round's review, F1).
     * An answer that did not go fails the run since 2.2.10 ([rsvpNotTaken]; an exception, [uploadThrew]), where it waited
     * for the next sync with a log line only and the run reported success.
     */
    private suspend fun uploadAttendeeRsvp(
        account: Account,
        provider: ContentProviderClient,
        androidEventId: Long,
        calInfo: CalendarInfo?,
        protonCalendarId: String,
        protonEventId: String,
        existingEvent: CalendarEventDetail?,
        parts: EventIcalParts,
        mapping: CalendarEventSyncEntity,
        /** What the upload read of the event: its answer is the one that goes up, and what the phone's is compared with after. */
        row: LocalEventRow,
        /** Proton's clock at the read of [existingEvent] (UpdateBaseline.serverSeconds), for the answer's time ([answerTime]). */
        serverSeconds: Long?,
        syncResult: SyncResult
    ): UploadOutcome {
    SyncLog.i(TAG, "Event $protonEventId: we are attendee (not organizer), updating participation status")
    var rsvpRetryable = false
    try {
        // Read our local attendee status from CalendarContract, matching every address that is this
        // account (ownAddresses) and never another member's: on a calendar shared with this account an
        // invitation may be its owner's, and that answer is theirs. Our own member's address breaks ties.
        val userAddrs = keyManager.getAddressEmails(account.name).map { it.lowercase() }.toSet()
        val calMemberEmail = ownMember(calInfo?.members, userAddrs)?.email?.lowercase()
        val allMyEmails = ownAddresses(userAddrs, account.name)
                val ownRsvp = resolveOwnRsvp(
                    rows = row.asRead.guests.orEmpty(),
                    allMyEmails = allMyEmails,
                    calMemberEmail = calMemberEmail
                )
        val localStatus = ownRsvp.status

        // Map Android status to Proton status
        // Android: NONE=0, ACCEPTED=1, DECLINED=2, INVITED=3, TENTATIVE=4
        // Proton:  NEEDS_ACTION=0, TENTATIVE=1, DECLINED=2, ACCEPTED=3
        val protonStatus = when (localStatus) {
            CalendarContract.Attendees.ATTENDEE_STATUS_ACCEPTED -> 3  // Android 1 → Proton 3
            CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED -> 2  // Android 2 → Proton 2
            CalendarContract.Attendees.ATTENDEE_STATUS_TENTATIVE -> 1 // Android 4 → Proton 1
            CalendarContract.Attendees.ATTENDEE_STATUS_INVITED -> 0   // Android 3 → Proton 0 (needs-action)
            else -> 0
        }

        // Find our attendee ID from the Proton event, by token: UID + our address (ownAttendeeId). With two of
        // our addresses invited, the answer belongs to the one whose row the phone has it on, then to our own
        // member's: never to whichever address happens to come first in the set.
        val protonAttendees = existingEvent?.let { allAttendeesOf(account, protonCalendarId, it)?.first } ?: emptyList()
        val matchedAttendeeId = ownAttendeeId(
            protonAttendees, existingEvent?.uid ?: "",
            (listOfNotNull(ownRsvp.email, calMemberEmail) + allMyEmails).distinct()
        )

        val stored = protonAttendees.firstOrNull { it.id == matchedAttendeeId }
        if (matchedAttendeeId == null) {
            SyncLog.w(TAG, "Could not find our attendee ID in event $protonEventId")
        } else if (!answerGoes(protonStatus, stored?.status)) {
            SyncLog.i(TAG, "Event $protonEventId: the phone has no answer that Proton lacks (status $protonStatus, Proton's ${stored?.status}); none sent")
        } else {
            val phoneSeconds = System.currentTimeMillis() / 1000
            val answeredAt = answerTime(serverSeconds, phoneSeconds, stored?.updateTime)
            val statusPayload = com.google.gson.Gson().toJson(mapOf(
                "Status" to protonStatus,
                "UpdateTime" to answeredAt
            )).toRequestBody("application/json; charset=utf-8".toMediaType())

            val statusResp = apiClient.updateAttendeeStatus(
                account.name, protonCalendarId, protonEventId, matchedAttendeeId, statusPayload
            )
            if (statusResp.isSuccessful) {
                val statusLabel = when (protonStatus) { 3 -> "ACCEPTED"; 2 -> "DECLINED"; 1 -> "TENTATIVE"; else -> "NEEDS-ACTION" }
                // The phone's clock only where it is off: the answer does not go by it (answerTime, round 11).
                SyncLog.i(TAG, "Updated attendance to $statusLabel for event $protonEventId" +
                    if (kotlin.math.abs(answeredAt - phoneSeconds) < 60) "" else ", given at $answeredAt (the phone's clock says $phoneSeconds)")
            } else {
                val err = statusResp.errorBody()?.string() ?: "no body"
                // 429/408/5xx are transient — a cleared dirty flag here would
                // silently drop the user's RSVP (the organizer never learns of it).
                rsvpRetryable = rsvpNotTaken(account, syncResult, statusResp.code(), err)
            }
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        rsvpRetryable = true
        SyncLog.w(TAG, "Failed to update attendee status for $protonEventId: ${e.message} - will retry next sync")
        uploadThrew(account, syncResult, androidEventId, "Could not send an answer to an invitation to Proton: ${e.message}", e)
    }
    // Our own reminders and colour, whatever the answer did, when the user changed them on this phone: the personal part is
    // this member's on any event of its calendar, an invitation addressed to someone else included (InviteePersonalPart).
    val push = inviteePersonalPush(mapping, parts, existingEvent, protonEventId)
    if (push != null) {
        val personalSaved = pushPersonalPart(account, protonCalendarId, protonEventId, push.notifications, push.color)
        settleInviteePersonalPart(account, mapping, parts, push, personalSaved, row.title, settled = !rsvpRetryable)
    }
    if (!rsvpRetryable) {
        clearSentEdit(provider, account, androidEventId, row.asRead, EventAsRead.Sends.ANSWER)
        retireKeepMine(account, androidEventId)
    }
    return if (rsvpRetryable) UploadOutcome.RETRY else UploadOutcome.DONE
    }

    /**
     * The personal part an invitation's upload sends ([uploadAttendeeRsvp], InviteePersonalPart.plan, 2.2.10), or null for
     * none: only for a change of this member's reminders or colour made on the phone since the last sync, with what it did
     * not change as Proton holds it now ([existingEvent], the GET the answer reads its attendee from). Logs ids only.
     * Non-suspend.
     */
    private fun inviteePersonalPush(
        mapping: CalendarEventSyncEntity,
        parts: EventIcalParts,
        existingEvent: CalendarEventDetail?,
        protonEventId: String
    ): InviteePersonalPart.Push? {
        val push = InviteePersonalPart.plan(
            mapping.personalBaseline, parts.personalState, parts.apiNotifications, parts.apiColor,
            protonKnown = existingEvent != null, existingEvent?.notifications, existingEvent?.color,
            takenOver = !existingEvent?.sharedKeyPacket.isNullOrBlank()
        )
        if (push == null) {
            SyncLog.d(TAG, "Event $protonEventId: " + when {
                existingEvent == null -> "Proton's copy was not read, so this member's reminders and colour do not go"
                existingEvent.sharedKeyPacket.isNullOrBlank() -> "no Proton app has taken this invitation over yet, so only the answer goes: Proton takes no reminders and colour for it before"
                mapping.personalBaseline == null -> "this member's reminders and colour as last synced are not known yet, so only the answer goes"
                else -> "this member's reminders and colour were not changed on this phone, so only the answer goes"
            })
        } else {
            SyncLog.i(TAG, "Event $protonEventId: this member's " + listOfNotNull(
                "reminders".takeIf { push.remindersFromPhone }, "colour".takeIf { push.colorFromPhone }
            ).joinToString(" and ") + " changed on this phone go up after the answer, the rest as Proton has it")
        }
        return push
    }

    /**
     * After an invitation's upload sent this member's own part ([push], [uploadAttendeeRsvp], 2.2.10): the mark of cleared
     * reminders follows the reminders the phone changed (ClearedReminders, B-035), the record what Proton took
     * (PersonalBaseline), and a personal part Proton did not take is reported once the row is settled ([settled]: the answer
     * is not tried again), as an organiser's update reports it (InviteePersonalPart.reportsUnsaved). It goes again with the
     * row's next upload, as the phone's change still differs from the record. Non-suspend.
     */
    private fun settleInviteePersonalPart(
        account: Account,
        mapping: CalendarEventSyncEntity,
        parts: EventIcalParts,
        push: InviteePersonalPart.Push,
        saved: Boolean,
        title: String,
        settled: Boolean
    ) {
        if (push.remindersFromPhone) recordClearedReminders(account, mapping, push.notifications, saved, settled)
        recordPersonalBaseline(
            account, mapping,
            PersonalBaseline.afterPush(
                mapping.personalBaseline, parts.personalState, push.notifications, saved, organiser = false, remindersFromPhone = push.remindersFromPhone
            )
        )
        if (InviteePersonalPart.reportsUnsaved(saved, settled)) reportUnsavedPersonalPart(account, title)
    }

    /**
     * Right after an organiser's update sent this member's personal part ([uploadUpdateEvent], 2.2.10), whatever the update
     * did: the record follows what Proton took (PersonalBaseline.afterPush: not saved when it took nothing, so the download
     * never writes Proton's old or reset part over the phone's, and the backfill never fills it), and the mark of cleared
     * reminders too, while the row may still be tried again (ClearedReminders, B-035). The paths that settle the row then
     * record the mark from what the phone holds when Proton took nothing (buildUpdatedMapping, [settleUpdateOpResponse]).
     * Here and not in each outcome's own path, so an update that came back non-2xx or threw records it too, and the suspend
     * function gains one call instead of three arguments on each path (those made D8 spill some 900 more code units there).
     * Non-suspend.
     */
    private fun settlePushedPersonalPart(account: Account, mapping: CalendarEventSyncEntity, parts: EventIcalParts, saved: Boolean) {
        recordClearedReminders(account, mapping, parts.apiNotifications, saved, settled = false)
        recordPersonalBaseline(
            account, mapping,
            PersonalBaseline.afterPush(mapping.personalBaseline, parts.personalState, parts.apiNotifications, saved, organiser = true)
        )
    }

    /**
     * The mark of reminders this member cleared after a personal part went up on its own (ClearedReminders, B-035): [sent]
     * is what it carried, [saved] whether Proton took it, [settled] whether the row is no longer tried again. Written only
     * when it changes; an update that went through writes it with its mapping instead (buildUpdatedMapping). Non-suspend,
     * never throws.
     */
    private fun recordClearedReminders(
        account: Account,
        mapping: CalendarEventSyncEntity,
        sent: List<EventNotification>?,
        saved: Boolean,
        settled: Boolean
    ) {
        val cleared = ClearedReminders.afterUpload(mapping.remindersCleared, sent, saved, settled)
        if (cleared == mapping.remindersCleared) return
        try {
            runBlocking { calendarEventSyncDao.setRemindersCleared(account.name, mapping.protonEventId, cleared) }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not record the reminders sent for event ${mapping.protonEventId}: ${e.message}")
        }
    }

    /**
     * This member's part of the event as the phone and Proton now agree on it ([baseline], PersonalBaseline, 2.2.10), when it
     * differs from the mapping's. Non-suspend, never throws.
     */
    private fun recordPersonalBaseline(account: Account, mapping: CalendarEventSyncEntity, baseline: String?) {
        if (baseline == mapping.personalBaseline) return
        try {
            runBlocking { calendarEventSyncDao.setPersonalBaseline(account.name, mapping.protonEventId, baseline) }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not record this member's reminders and colour for event ${mapping.protonEventId}: ${e.message}")
        }
    }

    /**
     * An answer to an invitation that Proton answered with the failure [httpCode] and [errorBody]: whether it stays pending
     * for the next sync. An answer about the connection or the session does (ContactUploadRefusals.isTransient), and since
     * 2.2.10 so do a 401 (its refresh failed) and a human verification (422 with Code 9001), which through 2.2.9 counted as
     * "permanent": the dirty flag went, the organiser never learnt the answer, and a later status poll could write Proton's
     * back over it. Such an answer also fails the run with its status as the reason, as every other upload's does, where it
     * only waited with a log line. Any other 4xx is still given up at once, as before (the owner decides whether it should
     * wait too: a guest Proton no longer lists may get such an answer). Non-suspend.
     */
    private fun rsvpNotTaken(account: Account, syncResult: SyncResult, httpCode: Int, errorBody: String): Boolean {
        val retryable = me.proton.sync.contacts.ContactUploadRefusals.isTransient(httpCode, ProtonApiError.parse(errorBody)?.first)
        SyncLog.w(TAG, "Failed to update attendance: HTTP $httpCode${ProtonApiError.describe(errorBody)}" +
            if (retryable) " (transient - will retry next sync)" else " (permanent - giving up)")
        if (retryable) {
            synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ }
            SyncUtils.recordSwallowedFailure(
                "calendar", account.name, uploadSwallowedFailure("send an answer to an invitation to Proton", httpCode, errorBody)
            )
        }
        return retryable
    }

    /** Our answer as the phone has it ([resolveOwnRsvp]): the status, and the address of the row it is on. */
    private class OwnRsvp(val status: Int, val email: String?)

    /**
     * Our own answer as the upload read it from the phone ([rows], the event's attendee rows): the most decisive status
     * across our addresses, our own member's ([ownMember]) first. From the upload's one read of the event since 2.2.10
     * (round 11, EventAsRead), which the phone's answer is compared with once it went up.
     */
    private fun resolveOwnRsvp(
        rows: List<EventAsRead.Guest>,
        allMyEmails: Set<String>,
        calMemberEmail: String?
    ): OwnRsvp {
    // Of all our attendee statuses prefer the calendar member email's,
    // then pick the one with the most decisive status (ACCEPTED > DECLINED > TENTATIVE > INVITED > NONE)
    var localStatus = CalendarContract.Attendees.ATTENDEE_STATUS_NONE
    var matchedEmail: String? = null
    val allAttendeeEmails = mutableListOf<String>()
    val myStatuses = mutableMapOf<String, Int>()
    for (row in rows) {
        val email = row.email.lowercase().trim()
        val status = row.status
        allAttendeeEmails.add("${LogRedaction.addressOrShape(email)}(status=$status)")
        if (email in allMyEmails) {
            // Keep the most DECISIVE answer for an address, not whichever row the
            // cursor happened to return last. An event we were invited to reliably
            // carries TWO rows for our own address: the one we insert from Proton's
            // attendee list, plus the one AOSP's CalendarProvider2 fabricates for
            // OWNER_ACCOUNT because the INSERT carries SELF_ATTENDEE_STATUS. With
            // last-write-wins, that stale INVITED twin silently overwrote the
            // ACCEPTED/DECLINED the user had just chosen, and the RSVP uploaded as
            // NEEDS-ACTION every time.
            val prev = myStatuses[email]
            if (prev == null || rsvpDecisiveness(status) < rsvpDecisiveness(prev)) {
                myStatuses[email] = status
            }
        }
    }
    // Priority: pick the attendee with the most decisive RSVP response
    // (ACCEPTED > DECLINED > TENTATIVE > INVITED > NONE)
    // Business Calendar updates the account-name attendee row, while
    // the calendar-member-email row may stay at INVITED from Proton sync.
    if (myStatuses.isNotEmpty()) {
        val priorityOrder = listOf(
            CalendarContract.Attendees.ATTENDEE_STATUS_ACCEPTED,
            CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED,
            CalendarContract.Attendees.ATTENDEE_STATUS_TENTATIVE
        )
        val best = myStatuses.entries.sortedBy { (email, s) ->
            val idx = priorityOrder.indexOf(s)
            // Decisive status first, then prefer calendar member email as tiebreaker
            if (idx >= 0) idx else priorityOrder.size + (if (email == calMemberEmail) 0 else 1)
        }.first()
        matchedEmail = best.key
        localStatus = best.value
    }
    SyncLog.d(TAG, "RSVP: our emails=$allMyEmails, attendees=$allAttendeeEmails, matched=$matchedEmail, localStatus=$localStatus")

        return OwnRsvp(localStatus, matchedEmail)
    }

    /**
     * After the mapping is stored: release the conflict hold, mirror the guests' answers, send the mail,
     * clear the dirty flag and count the invite strike.
     */
    private fun finishUpdateSuccess(
        provider: ContentProviderClient,
        account: Account,
        androidEventId: Long,
        protonEventId: String,
        row: LocalEventRow,
        parts: EventIcalParts,
        organizerInfo: OrganizerDecision,
        attendees: List<AttendeeInfo>,
        existingMapping: CalendarEventSyncEntity,
        newSequence: Int,
        suppressAttendeeEmails: Boolean,
        guestPlan: GuestStatusPlan,
        existingSharedKeyPacket: String?,
        /** What the update carried over (EventCarryOver, B-011), which its invitations carry too. */
        carryOver: EventCarryOver.Lines?
    ) {
        // The local version is now on the server, so a "keep mine" decision has been
        // carried out and the download may resume applying server changes to this event.
        EventConflictGuard.clearLocalWins(context, account.name, protonEventId)
        // For a series whose cancelled occurrences' dates went up with it, written into its row next (uploadCancelledOccurrenceParent).
        if (parts.hasExtraExdates) runNotes?.sent(androidEventId, row.asRead)
        mirrorGuestStatusesLocally(provider, account, androidEventId, guestPlan)

        // Invitations to new guests, updates to existing ones, cancellations to removed ones: about what went up. The owed ones
        // of an update without an answer are among them, and owed no longer once they are being told.
        forgetOwedEmails(protonEventId)
        val updateHasFailedInvites = sendUpdateInviteEmails(
            account, androidEventId, protonEventId, row, parts, organizerInfo, attendees,
            newSequence, suppressAttendeeEmails, guestPlan, existingSharedKeyPacket, EventCarryOver.forInvitation(carryOver)
        )

        // The upload succeeded, so the dirty flag goes, unless the user changed the event since the upload read it: while
        // it was built, sent or answered, or while the mail went out. Invite retries are tracked separately.
        clearSentEdit(provider, account, androidEventId, row.asRead)
        recordInviteRetryStrike(
            androidEventId = androidEventId,
            protonEventId = protonEventId,
            hasFailedInvites = updateHasFailedInvites
        )
    }

    /**
     * The update came back non-2xx: retire the upload if Proton refuses this calendar for good, otherwise retry. The personal
     * part that went before it is recorded already (settlePushedPersonalPart, 2.2.10). A refusal of the update itself counts
     * a strike since 2.2.10 ([reportUploadNotTaken]): it failed every sync for as long as it lasted before; not for an
     * event [protonEventId] Proton deleted that the deletion rules keep on this phone ([skipEditOfDeletedEvent]).
     */
    private fun handleUpdateHttpFailure(
        updateResponse: retrofit2.Response<Map<String, Any>>,
        provider: ContentProviderClient,
        account: Account,
        androidEventId: Long,
        protonEventId: String,
        row: LocalEventRow,
        syncResult: SyncResult
    ): UploadOutcome {
        val errorBody = updateResponse.errorBody()?.string() ?: "no body"
        SyncLog.e(TAG, "Failed to update event on Proton: HTTP ${updateResponse.code()}${ProtonApiError.describe(errorBody)}")
        // The UPDATE half needs exactly what the CREATE half needs. v1.10.53 first shipped the
        // refusal handling and the recorded reason on CREATE only, so EDITING an event on a
        // calendar Proton refuses still retried for ever and still ended the run with
        // "no reason recorded" - the very sibling-path omission that fix was written to correct.
        if (!retireRefusedUpload(provider, account, updateResponse.code(), errorBody, androidEventId, row, syncResult, "Update")) {
            reportUploadNotTaken(account, syncResult, androidEventId, updateResponse.code(), errorBody, "update an event on Proton", protonEventId)
            return UploadOutcome.RETRY
        }
        return UploadOutcome.GAVE_UP
    }

    /**
     * An upload of [androidEventId] Proton answered with the failure [httpCode] and [errorBody] ([verb] says what it did,
     * for the reason; a create, an update, or the read an update is built on), which a give-up did not take
     * (retireRefusedUpload). The row keeps its dirty flag either way, so the event goes up again at the next sync. An
     * answer about the connection or the session fails every run it comes in, as before. A refusal of the upload itself
     * (EventUploadRefusals.isRefusal) failed every run too through 2.2.9, for as long as it lasted; since 2.2.10 it counts a
     * strike ([reportUploadFailure]), with Proton's own error as the notice's line. The reason carries Proton's status,
     * which picks the text shown. An edit of an event Proton deleted ([protonEventId], an update's; null for a create) that
     * the deletion rules keep on this phone is no refusal ([skipEditOfDeletedEvent]). Non-suspend, off the suspend functions
     * that call it, for the ART limits.
     */
    private fun reportUploadNotTaken(
        account: Account,
        syncResult: SyncResult,
        androidEventId: Long,
        httpCode: Int,
        errorBody: String,
        verb: String,
        protonEventId: String?
    ) {
        val error = ProtonApiError.parse(errorBody)
        if (protonEventId != null && skipEditOfDeletedEvent(account, syncResult, androidEventId, protonEventId, httpCode, error?.first)) return
        val reason = uploadSwallowedFailure(verb, httpCode, errorBody)
        if (!EventUploadRefusals.isRefusal(httpCode, error?.first)) {
            synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ }
            SyncUtils.recordSwallowedFailure("calendar", account.name, reason)
            return
        }
        reportUploadFailure(account, syncResult, androidEventId, reason, EventUploadRefusals.noticeReason(httpCode, error?.first, error?.second))
    }

    /**
     * An upload of [androidEventId] that threw [e] (uploadModifiedRow, uploadCancelledOccurrenceParent, an invitation's
     * answer in uploadAttendeeRsvp): [reason] names it for the run. The row keeps its dirty flag either way. One the
     * connection or the device did not carry (ContactUploadRefusals.isPassingThrow: a network cause, an I/O error, a
     * provider that died) fails every run it comes in and counts nothing, the network's as before; anything else is a
     * failure the phone did not expect, counted once every upload of the run is done ([reportLocalUploadFailure]). Through
     * 2.2.9 every such exception failed every sync for as long as it lasted, with no limit (2.2.10, the review of the
     * refused uploads). Non-suspend.
     */
    private fun uploadThrew(account: Account, syncResult: SyncResult, androidEventId: Long, reason: String, e: Exception) {
        if (me.proton.sync.contacts.ContactUploadRefusals.isPassingThrow(e)) {
            synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ }
            SyncUtils.recordSwallowedFailure("calendar", account.name, reason, e)
        } else {
            reportLocalUploadFailure(account, syncResult, androidEventId, reason, e)
        }
    }

    /**
     * An upload of [androidEventId] that failed on this phone for a reason it did not expect (2.2.10, the review of the
     * refused uploads): an exception that is not the connection's or the device's ([uploadThrew]), a key packet that does
     * not open, content that does not encrypt; [reason] names it for the run, [cause] is what went wrong. The row keeps its
     * dirty flag. Kept with the run's others ([localUploadFailures]) and counted once every upload is done, by B-017's rule
     * ([settleLocalUploadFailures]). Before the upload run, for a new event whose create had no answer ([linkSentCreates]), it
     * counts at once ([reportUploadFailure]): it stands for no fault of the uploads, and uncounted it failed every sync for as
     * long as it lasted (review finding R12-REV-4). Non-suspend.
     */
    private fun reportLocalUploadFailure(account: Account, syncResult: SyncResult, androidEventId: Long, reason: String, cause: Throwable?) {
        val run = localUploadFailures[account.name]
        if (run != null) {
            run.add(EventUploadRefusals.LocalFailure(androidEventId, reason, cause))
            return
        }
        reportUploadFailure(account, syncResult, androidEventId, reason, noticeReason = null, cause = cause)
    }

    /**
     * Once every upload of the run is done: its failures on this phone ([reportLocalUploadFailure]) count by B-017's rule
     * (EventUploadRefusals.countsStrike, 2.2.10). One such upload counts like a refused one ([reportUploadFailure]): an
     * upload that never prepares fails three syncs, then the lasting notice names the event. Two or more fail the run
     * without a strike, every time: one fault of the app or of the keys that breaks every upload would otherwise give
     * every pending event up to the notice after three runs, while every later sync reported success. Each row keeps its
     * dirty flag either way. Logged by ids only. Non-suspend.
     */
    private fun settleLocalUploadFailures(account: Account, syncResult: SyncResult) {
        val failures = localUploadFailures.remove(account.name)?.all().orEmpty()
        if (failures.isEmpty()) return
        if (EventUploadRefusals.countsStrike(failures)) {
            val only = failures.single()
            reportUploadFailure(account, syncResult, only.androidEventId, only.reason, null, only.cause)
            return
        }
        SyncLog.w(
            TAG,
            "The uploads of ${failures.size} events failed on this phone this run (${failures.joinToString(",") { it.androidEventId.toString() }}); " +
                "they stay pending, and the sync fails without counting them toward the notice"
        )
        synchronized(syncResult.stats) { syncResult.stats.numIoExceptions += failures.size }
        SyncUtils.recordSwallowedFailure("calendar", account.name, failures.first().reason, failures.first().cause)
    }

    /**
     * One more failure of the upload of [androidEventId] for a reason of the event's own (EventUploadRefusals, 2.2.10):
     * Proton refused it ([reportUploadNotTaken]), or it could not be prepared on the phone ([cause], what went wrong), the
     * only upload of its run that failed so ([settleLocalUploadFailures]). The row keeps its dirty flag, so the phone keeps
     * the event as it is and sends it again at every sync. The run fails with [reason] on the first three failures only;
     * from the third on the lasting notice names the event with [noticeReason] (settleEventUploadRefusals), and later
     * failures are only logged, by id. Non-suspend.
     */
    private fun reportUploadFailure(
        account: Account,
        syncResult: SyncResult,
        androidEventId: Long,
        reason: String,
        noticeReason: String?,
        cause: Throwable? = null
    ) {
        val refusals = EventUploadRefusals.recordRefusal(
            PreferenceManager.getDefaultSharedPreferences(context), account.name, androidEventId, noticeReason
        )
        if (EventUploadRefusals.failsRun(refusals)) {
            synchronized(syncResult.stats) { syncResult.stats.numIoExceptions++ }
            SyncUtils.recordSwallowedFailure("calendar", account.name, reason, cause)
        } else {
            synchronized(syncResult.stats) { syncResult.stats.numSkippedEntries++ }
            SyncLog.w(
                TAG,
                "The upload of event $androidEventId did not reach Proton $refusals times; it stays pending, and no longer " +
                    "fails the sync after ${EventUploadRefusals.MAX_REPORTED_REFUSALS} (the notice names it)"
            )
        }
    }

    /**
     * An edit of event [protonEventId] (row [androidEventId]) that Proton answered not found ([httpCode] with Code
     * [protonCode]; no [httpCode]: an operation's own code inside a 200; EventUploadRefusals.isGone) while the deletion rules
     * keep the event on this phone (RemoteDeletionGuard.unappliedIds: the question about a large deletion waits for it, the
     * user kept it, or its confirmed removal is not carried out yet; 2.2.10, review finding RV-CAL-GONE-EDIT of the round-2
     * merge). No refusal of the edit: the first 2.2.10 round counted one, so while the question waited every sync failed
     * with the read's or the update's status, and from the third the lasting notice said the change could not be saved to
     * Proton, of an event Proton no longer has; after Keep on phone each later edit did the same, and a removal that failed
     * put the event in both notices. Skipped as an edit of a contact Proton deleted is (ContactsSyncAdapter
     * .skipEditOfDeletedContact): no strike, no failed run, its earlier counts go, the row keeps its dirty flag, and the
     * deletion is the deletion rules' (the question, Keep on phone, B-018's removals). Returns whether it skipped. Non-suspend.
     */
    private fun skipEditOfDeletedEvent(
        account: Account,
        syncResult: SyncResult,
        androidEventId: Long,
        protonEventId: String,
        httpCode: Int?,
        protonCode: Int?
    ): Boolean {
        if (!EventUploadRefusals.isGone(httpCode, protonCode)) return false
        if (protonEventId !in RemoteDeletionGuard.unappliedIds(context, RemoteDeletionGuard.TYPE_CALENDAR, account.name)) return false
        SyncLog.i(
            TAG,
            "Proton no longer has event $protonEventId (" + (httpCode?.let { "HTTP $it, " } ?: "") + "code ${protonCode ?: "none"}): " +
                "the edit of event $androidEventId is not sent, and waits for the deletion on Proton to be applied or answered"
        )
        clearUploadRejectionCounter(account.name, androidEventId)
        synchronized(syncResult.stats) { syncResult.stats.numSkippedEntries++ }
        return true
    }

    /** Forget the failures of the upload of [androidEventId]: it reached Proton, or a give-up took it (EventUploadRefusals). */
    private fun forgetEventUploadRefusals(accountName: String, androidEventId: Long) {
        EventUploadRefusals.forget(PreferenceManager.getDefaultSharedPreferences(context), accountName, androidEventId)
    }

    /**
     * After every upload of the run (EventUploadRefusals, 2.2.10): the failures of uploads no longer waiting go (a row of
     * this run's [dirtyRows] that is not a deletion, or the parent of one, is waiting; any other was settled otherwise or is
     * gone, and its count must not go on to a row a cleared calendar storage gives the same id), then the lasting notice
     * of the uploads that failed for good is settled from what is left: posted when one joined since an upload last
     * settled it, brought up to date while still shown when one left, and withdrawn once none is left (the deletions'
     * rule, ContactDeletionFailures.noticeOf). Each event is named as the rejected-events notice names it
     * ([rejectedEventTitle] of the row's title), with Proton's own error where it gave one. What it names is kept at the
     * end, so an upload that stopped between a third failure and this step leaves the next one to post it. Titles appear in
     * the notification only, never in the log. Non-suspend, off the upload for the ART limits.
     */
    private fun settleEventUploadRefusals(accountName: String, provider: ContentProviderClient, dirtyRows: List<DirtyRow>) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val pending = EventUploadRefusals.pendingOf(dirtyRows)
        EventUploadRefusals.retain(prefs, accountName) { it in pending }
        val now = EventUploadRefusals.refusedForGood(prefs, accountName)
        val notice = EventUploadRefusals.notice(EventUploadRefusals.noticedIds(prefs, accountName), now) {
            SyncNotificationHelper.isEventUploadsRefusedShown(context, accountName)
        }
        if (notice == me.proton.sync.contacts.ContactDeletionFailures.Notice.CANCEL) {
            SyncNotificationHelper.cancelEventUploadsRefused(context, accountName)
        } else if (notice == me.proton.sync.contacts.ContactDeletionFailures.Notice.POST) {
            val lines = EventUploadRefusals.reasonsOf(prefs, accountName)
            SyncNotificationHelper.notifyEventUploadsRefused(
                context, accountName, now.sorted().map { rejectedEventTitle(localEventTitle(provider, it)) to lines[it] }.distinct()
            )
        }
        EventUploadRefusals.rememberNoticed(prefs, accountName, now)
    }

    /**
     * What the create of row [androidEventId] sent ([row], as read), noted for a new series that went up with the dates of
     * occurrences deleted before its first upload ([parts]), whose write-back records it with them
     * (uploadCancelledOccurrenceParent), as an update notes it (finishUpdateSuccess; review finding R13-CAL-2: its record
     * lacked them until the series went up or came down again). Non-suspend, off the create's suspend function.
     */
    private fun noteCreatedSeries(androidEventId: Long, row: LocalEventRow, parts: EventIcalParts) {
        if (parts.hasExtraExdates) runNotes?.sent(androidEventId, row.asRead)
    }

    /** What a create takes from the series a new occurrence belongs to: its SEQUENCE, and its share of the series' parts. */
    private class OccurrenceParent(val sequence: Int, val carryOver: EventCarryOver.Lines?)

    /**
     * The series of a new occurrence ([originalId], null for a new event): its stored SEQUENCE, which the occurrence must
     * not go below, and what the series' parts hold that the phone has no field for (EventCarryOver.forOccurrence, B-011,
     * 2.2.10), so an occurrence moved on the phone keeps the series' video meeting as one edited on Proton web does. The
     * series' parts are read from Proton when its mapping does not know them yet (synced before 2.2.10); a read that fails
     * leaves them out, as before 2.2.10, rather than holding the occurrence.
     */
    private suspend fun occurrenceParentOf(
        account: Account,
        protonCalendarId: String,
        androidEventId: Long,
        originalId: Long?
    ): OccurrenceParent {
        if (originalId == null) return OccurrenceParent(0, null)
        val parentMapping = calendarEventSyncDao.getByAndroidId(account.name, originalId)
        val parentSeq = parentMapping?.sequence ?: 0
        SyncLog.d(TAG, "Create event $androidEventId is exception of parent androidId=$originalId; using SEQUENCE=$parentSeq (parent mapping ${if (parentMapping == null) "MISSING - falling back to 0" else "found"})")
        if (parentMapping == null) return OccurrenceParent(parentSeq, null)
        val parentLines = EventCarryOver.of(parentMapping) ?: try {
            val response = apiClient.getCalendarEvent(account.name, protonCalendarId, parentMapping.protonEventId)
            if (response.isSuccessful) {
                response.body()?.event?.let { serverCarryOver(account, it) }
            } else {
                // Reading the error body for its Code and Error also closes it.
                SyncLog.w(TAG, "Could not read series ${parentMapping.protonEventId} for its occurrence $androidEventId: HTTP ${response.code()}${response.protonErrorSuffix()}")
                null
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not read series ${parentMapping.protonEventId} for its occurrence $androidEventId: ${e.message}")
            null
        }
        return OccurrenceParent(parentSeq, parentLines?.let { EventCarryOver.forOccurrence(it) })
    }

    /**
     * The new events that went to Proton without an answer (SentCreate, 2.2.10, round 12), before this run downloads or uploads
     * anything: Proton is asked for the events of each one's UID ([eventsOfUid]), and the row is linked to the one its create
     * made ([linkCreated]). One Proton does not have goes up again, or, where nothing of it waits to go up any more (given up
     * since for its date, [giveUpForItsDate], or an occurrence whose cancellation went with its series), loses its record:
     * with it, every sync asked for it (review finding R12-REV-5). One that could not be asked for waits ([uploadHold],
     * [dropUnsyncedTombstone]), and what may be Proton's copy of it does not come down ([leftForItsCreate]); after the first
     * such one no other is asked for, as with Proton out of reach each would wait for an answer in turn. One whose look throws
     * (an answer without the parts an event has, a record of the app's own that cannot be written) waits the same way, and
     * its failure counts as its upload's ([uploadThrew]). Let out of here, the exception ended the sync before anything of any
     * calendar came down or went up, and every later one, as the event keeps its record (review finding R12-REV-4).
     * [calendars]: this run's list. Logs ids and counts. Non-suspend: its requests and the app's own records block on this IO
     * thread.
     */
    private fun linkSentCreates(account: Account, provider: ContentProviderClient, calendars: List<CalendarInfo>, syncResult: SyncResult) {
        val rows = SentCreate.unanswered(provider, account, TAG)
        if (rows.isEmpty()) return
        val listed = calendars.mapTo(HashSet()) { it.id }
        val calendarOf = runBlocking { calendarSyncDao.getAllByAccount(account.name) }.associate { it.androidCalendarId to it.protonCalendarId }
        var answered = true
        var waiting = 0
        for (row in rows) try {
            val mapping = runBlocking { calendarEventSyncDao.getByAndroidId(account.name, row.id) }
            // Nothing is left to ask where its calendar is gone from Proton, or the row is in another one now.
            val record = row.record?.takeIf { it.calendarId in listed && it.calendarId == (calendarOf[row.calendarRow] ?: it.calendarId) }
            if (mapping != null) {
                writeSyncIdBack(provider, account, row.id, mapping.protonEventId)
            } else if (record == null) {
                SentCreate.forget(provider, account, row.id, TAG)
            } else {
                val events = if (answered) eventsOfUid(account, row.id, record, syncResult) else null
                answered = events != null
                if (events == null) {
                    waiting++
                    runNotes?.awaitCreate(row.id, record)
                } else if (!linkCreated(account, provider, row.id, record, events, others = rows.filter { it.id != row.id }.mapNotNull { it.record })) {
                    if (CalendarRunNotes.holdsEdit(provider, row.id) == false) SentCreate.forget(provider, account, row.id, TAG)
                    else SyncLog.i(TAG, "New event ${row.id} was sent to Proton without an answer and did not get there; it goes up again")
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncLog.e(TAG, "Whether Proton has new event ${row.id} could not be told; it waits for the next sync", e)
            waiting++
            row.record?.let { runNotes?.awaitCreate(row.id, it) }
            uploadThrew(account, syncResult, row.id, "Could not upload an event to Proton: ${e.message}", e)
        }
        if (waiting > 0) SyncLog.w(TAG, "$waiting new event(s) sent to Proton without an answer wait: Proton could not be asked whether it has them")
    }

    /**
     * Proton's events of the UID of [record], the create of row [rowId], in its calendar: whole, page by page, as Proton web asks
     * for them (getAllEventsByUID). None where Proton refuses the question: another create of that UID is then taken, or refused
     * as one it has. Null when it could not be asked, which fails the run with the reason, as the create's own failure does
     * ([reportUploadNotTaken], [uploadThrew]). Non-suspend.
     */
    private fun eventsOfUid(account: Account, rowId: Long, record: SentCreate.Record, syncResult: SyncResult): List<CalendarEventDetail>? = try {
        val events = ArrayList<CalendarEventDetail>()
        var page = 0
        var answered = true
        do {
            val response = runBlocking {
                apiClient.getCalendarEventsByUid(account.name, record.calendarId, record.uid, page, SentCreate.PAGE_SIZE)
            }
            val received = if (response.isSuccessful) response.body()?.events.orEmpty() else {
                val errorBody = response.errorBody()?.string() ?: "no body"
                SyncLog.w(TAG, "Proton did not say whether it has new event $rowId: HTTP ${response.code()}${ProtonApiError.describe(errorBody)}")
                if (!EventUploadRefusals.isRefusal(response.code(), ProtonApiError.parse(errorBody)?.first)) {
                    answered = false
                    reportUploadNotTaken(account, syncResult, rowId, response.code(), errorBody, "save an event to Proton", null)
                }
                emptyList()
            }
            events += received
        } while (EventListPaging.hasMore(response.body()?.more, SentCreate.PAGE_SIZE, received.size, page++))
        if (answered) events else null
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        SyncLog.w(TAG, "Proton could not be asked whether it has new event $rowId (${e.javaClass.simpleName})")
        uploadThrew(account, syncResult, rowId, "Could not upload an event to Proton: ${e.message}", e)
        null
    }

    /**
     * Row [rowId] linked to the event its create ([record]) made on Proton, one of [events] (SentCreate.find), if there is one
     * that no other row of the phone has, nor made ([others], the other creates without an answer): its mapping, the
     * invitations it still owes when Proton's copy is the create's own, and its Proton id, with which the record goes. The row
     * keeps its DIRTY flag, and goes up as an update of that event. One that is not the create's own (changed since, by
     * somebody who told the guests, or another event of that UID) is linked as one the user is asked about
     * (SentCreate.mappingOf). [ownOnly]: only a copy that is the create's own. Whether it was linked. Logs ids only. Non-suspend.
     */
    private fun linkCreated(
        account: Account,
        provider: ContentProviderClient,
        rowId: Long,
        record: SentCreate.Record,
        events: List<CalendarEventDetail>,
        others: List<SentCreate.Record> = emptyList(),
        ownOnly: Boolean = false
    ): Boolean {
        val event = SentCreate.find(record, events, { extractEventCacheFields(it).recurrenceId }, others) { e ->
            runBlocking { calendarEventSyncDao.getByProtonId(account.name, e.id) }?.androidEventId.let { it != null && it != rowId }
        } ?: return false
        val own = SentUpdate.isCopyOf(record.digests, event)
        if (ownOnly && !own) return false
        if (own) rememberInvitations(event.id, record)
        runBlocking { calendarEventSyncDao.upsert(SentCreate.mappingOf(account.name, rowId, record, event)) }
        writeSyncIdBack(provider, account, rowId, event.id)
        SyncLog.i(TAG, "New event $rowId is on Proton already (${event.id}), though the answer to its create did not arrive: linked to it, nothing is created again" +
            if (own) "" else "; it is not there as this phone sent it, so the user is asked which version to keep")
        return true
    }

    /**
     * What the app keeps of the invitations of event [protonEventId] from the moment Proton has it, before any email went out
     * (SentCreate.invitations): the create's emails replace it by what came of them ([sendCreateInvites]), or the event's next
     * update sends them, to each guest once (planUpdateGuests). Non-suspend.
     */
    private fun rememberInvitations(protonEventId: String, record: SentCreate.Record) {
        val owed = SentCreate.invitations(record)
        val edit = PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putStringSet(SyncPreferences.eventAttendeesKey(protonEventId), owed.list)
        if (owed.failed.isNotEmpty()) {
            edit.putStringSet("invite_sent_$protonEventId", owed.sent)
                .putStringSet("invite_failed_$protonEventId", owed.failed)
                .putStringSet("invite_reask_$protonEventId", owed.again)
        }
        edit.apply()
    }

    /**
     * Whether [event], which the phone has no record of, may be one of the phone's own new events whose create had no answer and
     * which Proton could not be asked for this run ([linkSentCreates]): it would come down as a second one beside it. Left on
     * Proton then, and its calendar's cursor stays, so the next sync looks at it again. Non-suspend.
     */
    private fun leftForItsCreate(account: Account, calInfo: CalendarInfo, event: CalendarEventDetail): Boolean {
        if (runNotes?.mayBeAwaited(calInfo.id, event.uid) { extractEventCacheFields(event).recurrenceId } != true) return false
        removalRetryCalendars.add(removalRetryKey(account.name, calInfo.id))
        SyncLog.i(TAG, "Event ${event.id} may be a new event of this phone's, whose create had no answer; it does not come down before that is known")
        return true
    }

    /**
     * The create about to go up for row [rowId] ([payload], with [attendees] as its guests), kept with the row before its request
     * (SentCreate, 2.2.10, round 12): should its answer not arrive, the next sync knows the event on Proton for this row's and
     * whom to invite. The answer takes it off: with the event's id ([writeSyncIdBack]), or refused ([createNotTaken]).
     * [organizer]: the event's organiser, who is not mailed. Returns it. Non-suspend, off uploadCreateEvent.
     */
    private fun noteCreateSent(
        account: Account,
        provider: ContentProviderClient,
        rowId: Long,
        calendarId: String,
        row: LocalEventRow,
        parts: EventIcalParts,
        organizer: String,
        attendees: List<AttendeeInfo>,
        payload: CreatePayload,
        suppressAttendeeEmails: Boolean
    ): SentCreate.Record {
        val organiser = organizer.lowercase()
        val guests = attendees.map { it.email.lowercase().trim() }.toSet() - organiser
        // As sendCreateInvites decides it.
        val mails = !suppressAttendeeEmails &&
            PreferenceManager.getDefaultSharedPreferences(context).getBoolean(SyncPreferences.sendCalendarInvitesKey(account.name), false)
        val record = SentCreate.Record(
            calendarId = calendarId,
            uid = row.uid2445,
            recurrenceId = parts.recurrenceIdStr.trim(),
            digests = SentUpdate.adding(
                SentCreate.sentBefore(provider, rowId, calendarId, row.uid2445),
                SentUpdate.digestOf(payload.syncOp.event?.sharedEventContent).orEmpty()
            ),
            fingerprint = row.asRead.fingerprint,
            guestFingerprint = row.asRead.guestFingerprint(guestOwnAddresses(account.name)),
            guests = guests + organiser,
            invited = if (mails) guests else emptySet(),
            asksAgain = !payload.overridePlan?.askedAgain.isNullOrEmpty()
        )
        SentCreate.keep(provider, account, rowId, record, TAG)
        return record
    }

    /**
     * The create of row [rowId]'s event ([request]) sent, once (SendOnce, 2.2.10, round 12): OkHttp's own repeat after a connection that
     * broke could create the event a second time. Where it throws, Proton may have the event: what is kept of the create ([sent])
     * stays, and the next sync asks for it ([linkSentCreates]). Unless nothing went out (DefaultCalendarChoices.nothingSent: no
     * address, no connection, no route, no secure one), now nor before: with the network gone every new event of a run ends so.
     * Its own suspend function, so that its catch stays out of uploadCreateEvent's state machine (the ART limits).
     */
    private suspend fun sendCreate(
        account: Account,
        provider: ContentProviderClient,
        rowId: Long,
        sent: SentCreate.Record,
        request: CalendarEventSyncRequest
    ): retrofit2.Response<Map<String, Any>> = try {
        apiClient.createCalendarEvent(account.name, sent.calendarId, request, SendOnce)
    } catch (e: Exception) {
        if (SentUpdate.countOf(sent.digests) == 1 && DefaultCalendarChoices.nothingSent(e)) {
            SentCreate.forget(provider, account, rowId, TAG)
        } else {
            SyncLog.w(TAG, "Whether Proton took new event $rowId is not known (${e.javaClass.simpleName}); the next sync looks for it there first")
        }
        throw e
    }

    /**
     * What becomes of the create of row [rowId] ([sent]) that Proton answered with status [httpCode] and its Code [protonCode]
     * instead of the event: after a server error it may have it all the same, which the next sync asks (SentCreate.keptAfter);
     * otherwise it does not, and what was kept of it goes. Unless that UID is taken in the calendar (SentCreate.ALREADY_EXISTS): when
     * by this very event, as a create that was slow to get there has it, the row is linked to that one, for the next sync to
     * send it as an update. Whether the row waits for that, so that the answer is no failure of the event. Non-suspend.
     */
    private fun createNotTaken(
        account: Account,
        provider: ContentProviderClient,
        rowId: Long,
        sent: SentCreate.Record,
        httpCode: Int,
        protonCode: Int?,
        syncResult: SyncResult
    ): Boolean {
        if (SentCreate.keptAfter(httpCode)) return false
        if (protonCode == SentCreate.ALREADY_EXISTS) {
            val events = eventsOfUid(account, rowId, sent, syncResult) ?: return true
            if (linkCreated(account, provider, rowId, sent, events, ownOnly = true)) {
                runNotes?.awaitsDownload()
                return true
            }
        }
        SentCreate.forget(provider, account, rowId, TAG)
        return false
    }

    /**
     * The CREATE half of [uploadModifiedEvent]: no Proton event exists yet, so the type-3 content
     * is encrypted to a fresh session key wrapped for the calendar key (and, when there are Proton
     * attendees, re-wrapped for their address keys too) and the server assigns the event id.
     *
     * Split out of uploadModifiedEvent so each half gets its own coroutine state machine.
     */
    private suspend fun uploadCreateEvent(
        account: Account,
        provider: ContentProviderClient,
        androidEventId: Long,
        syncResult: SyncResult,
        uploadContext: CalendarUploadContext,
        suppressAttendeeEmails: Boolean,
        row: LocalEventRow,
        parts: EventIcalParts,
        organizerInfo: OrganizerDecision,
        attendeeIcs: AttendeeIcsParts,
        attendees: List<AttendeeInfo>,
    ): UploadOutcome {
        val protonCalendarId = uploadContext.protonCalendarId
        val memberId = uploadContext.memberId
        val dtStartMillis = row.dtStartMillis
        val allDay = row.allDay
        val timezone = row.timezone
        val uid2445 = row.uid2445
        val rrule = row.rrule
        val durationStr = row.durationStr
        val availability = row.availability
        val originalId = row.originalId
        val timeBlock = parts.timeBlock
        val rruleStr = parts.rruleStr
        val exdateStr = parts.exdateStr
        val recurrenceIdStr = parts.recurrenceIdStr
        val effectiveDtEndMillis = parts.effectiveDtEndMillis
        val effectiveOrganizer = organizerInfo.effectiveOrganizer

        // SharedEventContent type-2: signed cleartext structural data.
        // SEQUENCE on creates is normally 0, but for exception events (RECURRENCE-ID, i.e.
        // a single-occurrence override of a recurring parent) RFC 5546 / Proton iTIP
        // require the exception's SEQUENCE to be ≥ the parent's. Without this the iTIP
        // processors at attendees' inboxes (Gmail, Outlook) silently discard the
        // exception as "old version" when the parent has already been edited at least
        // once. uploadUpdateEvent enforces the same rule for edits — but the *first* upload
        // of a freshly-created exception goes through this path, so we mirror it here.
        // The series also gives the occurrence what its parts hold that the phone has no field for (B-011).
        val occurrenceParent = occurrenceParentOf(account, protonCalendarId, androidEventId, originalId)
        val createSequence = occurrenceParent.sequence
        val payload = buildCreatePayload(
            account = account,
            provider = provider,
            androidEventId = androidEventId,
            syncResult = syncResult,
            uploadContext = uploadContext,
            suppressAttendeeEmails = suppressAttendeeEmails,
            row = row,
            parts = parts,
            organizerInfo = organizerInfo,
            attendeeIcs = attendeeIcs,
            attendees = attendees,
            createSequence = createSequence,
            inherited = occurrenceParent.carryOver
        ) ?: return UploadOutcome.RETRY
        val syncOp = payload.syncOp
        val overridePlan = payload.overridePlan
        val finalSharedKeyPacketB64 = payload.finalSharedKeyPacketB64
        val finalSessionKey = payload.finalSessionKey
        val sent = noteCreateSent(account, provider, androidEventId, protonCalendarId, row, parts, effectiveOrganizer, attendees, payload, suppressAttendeeEmails)

        // 10. Send to API
        val response = sendCreate(account, provider, androidEventId, sent, CalendarEventSyncRequest(memberId = memberId, events = listOf(syncOp)))

        @Suppress("UNCHECKED_CAST")
        if (response.isSuccessful) {
            val responseBody = response.body()
            val responses = responseBody?.get("Responses") as? List<Map<String, Any>>

            // Check per-operation response code (API returns HTTP 200 but individual ops can fail)
            val op = firstSyncOpResult(responseBody)
            if (op.code != null && op.code != 1000 && op.code != 1001) {
                if (createNotTaken(account, provider, androidEventId, sent, response.code(), op.code, syncResult)) return UploadOutcome.RETRY
                // A single-occurrence edit is a change to an existing meeting, not a new event: it gets the
                // update's explanation when Proton refuses it.
                val gaveUp = handleUploadOpRejection(
                    provider, account, androidEventId, row, op.code, op.error,
                    if (originalId != null) "Occurrence edit" else "Create", syncResult
                )
                return if (gaveUp) UploadOutcome.DONE else UploadOutcome.RETRY
            }

            clearUploadRejectionCounter(account.name, androidEventId)
            SyncLog.i(TAG, "Successfully uploaded event $androidEventId to Proton (opCode=${op.code})")
            if (overridePlan != null) mirrorGuestStatusesLocally(provider, account, androidEventId, overridePlan)

            // The event Proton made of it
            val responseEvent = responses?.firstOrNull()?.let { resp ->
                (resp["Response"] as? Map<String, Any>)?.get("Event") as? Map<String, Any>
            }
            val createdProtonEventId = responseEvent?.get("ID") as? String
            if (createdProtonEventId != null) {
                // Whom to invite first: should this run end before its emails are out, the event's next update sends them.
                rememberInvitations(createdProtonEventId, sent)
                calendarEventSyncDao.upsert(
                    buildCreatedMapping(
                        serverLastEditTime = serverStamp(responseBody),
                        read = row.asRead,
                        account = account,
                        androidEventId = androidEventId,
                        protonCalendarId = protonCalendarId,
                        newEventId = createdProtonEventId,
                        createSequence = createSequence,
                        finalSharedKeyPacketB64 = finalSharedKeyPacketB64,
                        timeBlock = timeBlock,
                        rrule = rrule,
                        uid2445 = uid2445,
                        recurrenceIdStr = recurrenceIdStr,
                        organizerLine = organizerInfo.organizerStr.trim(),
                        responses = responses,
                        carryOver = EventCarryOver.afterCreate(parts.nowStamp, occurrenceParent.carryOver),
                        parts = parts
                    )
                )
                writeSyncIdBack(
                    provider = provider,
                    account = account,
                    androidEventId = androidEventId,
                    newEventId = createdProtonEventId
                )
                noteCreatedSeries(androidEventId, row, parts)
            }

            // SharedEventID and session key for P2P sharing
            val sharedEventId = responseEvent?.get("SharedEventID") as? String
            // The key of the key packet this create sent, not sharedSessionKey: with Proton attendees
            // the content was re-encrypted under a new key. Proton Mail wraps this key into the
            // attendee's own copy when they answer from the invitation, so the first key gave them a
            // copy that nothing could decrypt.
            val responseSessionKey = finalSessionKey?.let {
                android.util.Base64.encodeToString(it.bytes, android.util.Base64.NO_WRAP)
            }

            // Send invitation emails and track results
            val hasFailedInvites = sendCreateInvites(
                account = account,
                androidEventId = androidEventId,
                createdProtonEventId = createdProtonEventId,
                attendees = attendees,
                suppressAttendeeEmails = suppressAttendeeEmails,
                overridePlan = overridePlan,
                event = CreateInviteEvent(
                    uid2445 = uid2445,
                    title = row.title,
                    description = row.description,
                    location = row.location,
                    dtStartMillis = dtStartMillis,
                    effectiveDtEndMillis = effectiveDtEndMillis,
                    timezone = timezone,
                    allDay = allDay,
                    availability = availability,
                    effectiveOrganizer = effectiveOrganizer,
                    sharedEventId = sharedEventId,
                    responseSessionKey = responseSessionKey,
                    createSequence = createSequence,
                    recurrenceIdStr = recurrenceIdStr,
                    rruleStr = rruleStr,
                    exdateStr = exdateStr,
                    originalId = originalId,
                    inviteZoneRules = parts.inviteZoneRules,
                    dtStartText = parts.startText,
                    dtEndText = parts.endText,
                    organizerName = inviteOrganizerName(organizerInfo.organizerStr, account),
                    extraLines = EventCarryOver.forInvitation(occurrenceParent.carryOver)
                )
            )

            writeUidBack(
                provider = provider,
                account = account,
                androidEventId = androidEventId,
                uid2445 = uid2445
            )

            // The upload succeeded, so the dirty flag goes, unless the user changed the event since the upload read it.
            // Invite retries are tracked separately.
            clearSentEdit(provider, account, androidEventId, row.asRead)
            recordInviteRetryStrike(
                androidEventId = androidEventId,
                protonEventId = createdProtonEventId,
                hasFailedInvites = hasFailedInvites
            )
            synchronized(syncResult.stats) { syncResult.stats.numUpdates++ }
        } else {
            val errorBody = response.errorBody()?.string() ?: "no body"
            SyncLog.e(TAG, "Failed to upload event to Proton: HTTP ${response.code()}${ProtonApiError.describe(errorBody)}")
            SyncLog.e(TAG, "Failed event $androidEventId: rrule=${rrule ?: "(none)"} duration=${durationStr ?: "(none)"}")
            if (createNotTaken(account, provider, androidEventId, sent, response.code(), ProtonApiError.parse(errorBody)?.first, syncResult)) {
                return UploadOutcome.RETRY
            }
            // Name the reason. Without this the run ends "Calendar sync FAILED: no reason
            // recorded" and the notification says "an unexpected error occurred", while the cause
            // sits two lines above in the log. The fetch paths were given this and the upload path
            // was not; a field report arrived showing exactly that.
            if (!retireRefusedUpload(
                    provider, account, response.code(), errorBody, androidEventId, row, syncResult,
                    if (originalId != null) "Occurrence edit" else "Create"
                )) {
                // A refusal of the create itself counts a strike since 2.2.10 (EventUploadRefusals).
                reportUploadNotTaken(account, syncResult, androidEventId, response.code(), errorBody, "save an event to Proton", null)
                return UploadOutcome.RETRY
            }
        }
        return UploadOutcome.DONE
    }

    /**
     * Everything a create sends, built and encrypted: the two iCals, the calendar-key encryption, the shared
     * session key, the Proton-attendee rewrap and the sync operation itself.
     *
     * Null means the upload is over for this run and the caller must return RETRY: the two crypto failures inside have
     * already counted their failure, and the row keeps its dirty flag (2.2.10; through 2.2.9 they cleared it, and the new
     * event never reached Proton).
     *
     * Not suspend, deliberately, so this bytecode leaves the caller's coroutine state machine. It must only
     * ever be called from an IO thread: three things inside block on network or database through runBlocking.
     */
    private fun buildCreatePayload(
        account: Account,
        provider: ContentProviderClient,
        androidEventId: Long,
        syncResult: SyncResult,
        uploadContext: CalendarUploadContext,
        suppressAttendeeEmails: Boolean,
        row: LocalEventRow,
        parts: EventIcalParts,
        organizerInfo: OrganizerDecision,
        attendeeIcs: AttendeeIcsParts,
        attendees: List<AttendeeInfo>,
        createSequence: Int,
        /** A new occurrence's share of its series' parts (EventCarryOver.forOccurrence, B-011); null for a new event. */
        inherited: EventCarryOver.Lines?
    ): CreatePayload? {
        val protonCalendarId = uploadContext.protonCalendarId
        val memberId = uploadContext.memberId
        val cr = "\r\n"
        val title = row.title
        val description = row.description
        val location = row.location
        val uid2445 = row.uid2445
        val originalId = row.originalId
        val nowStamp = parts.nowStamp
        val prodId = parts.prodId
        val timeBlock = parts.timeBlock
        val rruleStr = parts.rruleStr
        val exdateStr = parts.exdateStr
        val statusStr = parts.statusStr
        val transpStr = parts.transpStr
        val recurrenceIdStr = parts.recurrenceIdStr
        val apiNotifications = parts.apiNotifications
        val apiColor = parts.apiColor
        val organizerStr = organizerInfo.organizerStr
        val effectiveOrganizer = organizerInfo.effectiveOrganizer
        val calendarMemberEmail = organizerInfo.calendarMemberEmail
        val attendeeIcsLines = attendeeIcs.icsLines
        val apiAttendees = attendeeIcs.apiAttendees

        val type2ICal = ICalUtils.sharedStructuralPart(
            prodIdLine = prodId,
            uid = uid2445,
            dtStamp = nowStamp,
            recurrenceIdLine = recurrenceIdStr,
            timeBlock = timeBlock,
            rruleLine = rruleStr,
            exdateLine = exdateStr,
            organizerLine = organizerStr,
            sequence = createSequence,
            extraLines = EventCarryOver.render(inherited?.signed)
        )

        // SharedEventContent type-3: encrypted sensitive data (SUMMARY, DESCRIPTION, LOCATION, CREATED), and for a new
        // occurrence what its series holds besides (a video meeting's link: B-011)
        val type3ICal = ICalUtils.sharedEncryptedPart(
            prodId, uid2445, nowStamp, nowStamp, title, description, location, EventCarryOver.render(inherited?.encrypted)
        )
        if (inherited != null && !inherited.isEmpty) {
            SyncLog.d(TAG, "Create of occurrence $androidEventId takes its series' ${EventCarryOver.names(inherited).joinToString(", ")}")
        }

        // 8. Encrypt type-3 with calendar key and split into KeyPacket + DataPacket.
        //
        // This is create-only and must stay that way. It used to run before the create/update fork,
        // where an update paid for a full public-key encryption it then discarded — and worse, a
        // failure here cleared the dirty flag, silently throwing away the user's edit for
        // ciphertext the update path never touches. Updates re-encrypt under the event's existing
        // session key instead, so they must never reach this block.
        // A failure of either step keeps the new event pending (2.2.10): through 2.2.9 the dirty flag was cleared "to avoid
        // infinite retry on crypto errors", so the event stayed on this phone alone and nothing but the log said so. It now
        // counts a strike when it is the only upload of the run that failed on the phone (B-017's rule: a calendar key that
        // does not encrypt fails every new event at once), and the lasting notice names it from the third
        // (EventUploadRefusals).
        val armoredEncrypted = try {
            keyManager.encryptWithCalendarKey(account.name, protonCalendarId, type3ICal)
        } catch (e: Exception) {
            SyncLog.e(TAG, "Failed to encrypt event with calendar key: ${e.message}", e)
            reportLocalUploadFailure(account, syncResult, androidEventId, "Could not prepare an event created on this phone for Proton", e)
            return null
        }

        val (keyPacketBytes, dataPacketBytes) = try {
            keyManager.splitPgpMessage(armoredEncrypted)
        } catch (e: Exception) {
            SyncLog.e(TAG, "Failed to split PGP message: ${e.message}", e)
            reportLocalUploadFailure(account, syncResult, androidEventId, "Could not prepare an event created on this phone for Proton", e)
            return null
        }

        val sharedKeyPacketB64 = android.util.Base64.encodeToString(keyPacketBytes, android.util.Base64.NO_WRAP)
        val dataPacketB64 = android.util.Base64.encodeToString(dataPacketBytes, android.util.Base64.NO_WRAP)

        // Recover the shared session key for reuse by AttendeesEventContent on creates
        val sharedSessionKey = keyManager.recoverSessionKey(keyPacketBytes, account.name)

        // For creates: use type2ICal (already built above with RRULE/DURATION/EXDATE)
        SyncLog.d(TAG, "Create type-2 for event $androidEventId: seq=$createSequence hasRrule=${rruleStr.isNotEmpty()} hasExdate=${exdateStr.isNotEmpty()}")
        SyncLog.d(TAG, "Create type-3 for event $androidEventId: hasDesc=${description.isNotEmpty()} hasLoc=${location.isNotEmpty()}")

        // CalendarEventContent type-2: calendar-level signed data (STATUS, TRANSP, EXDATE)
        // CalendarEventContent optimization: skip if only UID+DTSTAMP (all defaults)
        val hasCalendarData = exdateStr.isNotEmpty() ||
            statusStr != "STATUS:CONFIRMED${cr}" ||
            transpStr != "TRANSP:OPAQUE${cr}"
        val calendarICal = if (hasCalendarData) {
            "BEGIN:VCALENDAR${cr}${prodId}VERSION:2.0${cr}BEGIN:VEVENT${cr}" +
                "UID:$uid2445${cr}" +
                "DTSTAMP:$nowStamp${cr}" +
                exdateStr +
                statusStr +
                transpStr +
                "END:VEVENT${cr}END:VCALENDAR"
        } else null

        // A single-occurrence edit of a series with guests: they keep their answer to the series unless
        // this occurrence moved. Null for a new event, whose guests have not answered anything yet.
        val overridePlan = if (originalId != null && attendees.isNotEmpty()) {
            planOverrideGuests(
                account, provider, protonCalendarId, androidEventId, row, attendees,
                organizerInfo, parts, suppressAttendeeEmails
            )
        } else null

        // Build AttendeesEventContent type-3 ICS (encrypted with shared session key)
        var attendeesEventContentList: List<EventPart>? = null
        var apiAttendeesList: List<SyncAttendee>? = null
        if (attendees.isNotEmpty()) {
            val attendeesICal = ICalUtils.attendeesEncryptedPart(
                prodIdLine = prodId, uid = uid2445, dtStamp = nowStamp, attendeeLines = attendeeIcsLines
            )
            val attendeesSig = keyManager.sign(account.name, calendarMemberEmail, attendeesICal)
            // Reuse the SHARED session key (not a new one): Proton's clients encrypt all shared content,
            // the attendees part included, under the same session key. Previously used
            // encryptWithCalendarKey which generated a separate key, making attendee data
            // potentially undecryptable.
            if (sharedSessionKey != null) {
                val attendeesSeipdBytes = try {
                    keyManager.encryptWithSessionKey(attendeesICal, sharedSessionKey)
                } catch (e: Exception) {
                    SyncLog.w(TAG, "Failed to encrypt attendees with shared session key: ${e.message}")
                    null
                }
                if (attendeesSeipdBytes != null) {
                    val attendeesDataB64 = android.util.Base64.encodeToString(attendeesSeipdBytes, android.util.Base64.NO_WRAP)
                    attendeesEventContentList = listOf(
                        EventPart(type = 3, data = attendeesDataB64, signature = attendeesSig, memberId = null, author = null)
                    )
                }
            }
            apiAttendeesList = if (overridePlan != null) applyGuestPlan(apiAttendees, overridePlan) else apiAttendees
        }

        // Sign each part with the calendar owner's address key (Proton verifies against
        // the calendar-owner key on multi-address accounts; default-key signatures fail 2001).
        val signedICalSig = keyManager.sign(account.name, calendarMemberEmail, type2ICal)
        val type3Sig = keyManager.sign(account.name, calendarMemberEmail, type3ICal) // sign the plaintext before encryption
        val calendarICalSig = calendarICal?.let { keyManager.sign(account.name, calendarMemberEmail, it) }

        val rewrap = rewrapForProtonAttendees(
            account = account,
            attendees = attendees,
            protonCalendarId = protonCalendarId,
            memberId = memberId,
            prodId = prodId,
            uid2445 = uid2445,
            nowStamp = nowStamp,
            type3ICal = type3ICal,
            attendeeIcsLines = attendeeIcsLines,
            effectiveOrganizer = effectiveOrganizer,
            calendarMemberEmail = calendarMemberEmail,
            sharedKeyPacketB64 = sharedKeyPacketB64,
            dataPacketB64 = dataPacketB64,
            sharedSessionKey = sharedSessionKey,
            attendeesEventContent = attendeesEventContentList
        )
        val addedProtonAttendees = rewrap.addedProtonAttendees
        val finalSharedKeyPacketB64 = rewrap.finalSharedKeyPacketB64
        val finalDataPacketB64 = rewrap.finalDataPacketB64
        val finalSessionKey = rewrap.finalSessionKey
        attendeesEventContentList = rewrap.attendeesEventContent

        val syncOp = CalendarEventSyncOperation(
            id = null, // null for creates, server assigns the ID
            overwrite = 0,
            event = CalendarEventSyncData(
                sharedKeyPacket = finalSharedKeyPacketB64,
                sharedEventContent = listOf(
                    EventPart(type = 2, data = type2ICal, signature = signedICalSig, memberId = null, author = null),
                    EventPart(type = 3, data = finalDataPacketB64, signature = type3Sig, memberId = null, author = null)
                ),
                calendarEventContent = if (calendarICal != null && calendarICalSig != null) listOf(
                    EventPart(type = 2, data = calendarICal, signature = calendarICalSig, memberId = null, author = null)
                ) else null,
                attendeesEventContent = attendeesEventContentList,
                attendees = apiAttendeesList,
                notifications = apiNotifications,
                color = apiColor,
                addedProtonAttendees = addedProtonAttendees
            )
        )

        return CreatePayload(
            syncOp = syncOp,
            overridePlan = overridePlan,
            finalSharedKeyPacketB64 = finalSharedKeyPacketB64,
            finalSessionKey = finalSessionKey
        )
    }

    /**
     * Re-encrypts the shared content to the calendar key plus every Proton attendee's key, so the server
     * creates a shared event. That makes a NEW session key, so the key packet, the content, the attendee part
     * and the invitation's key are rebuilt under it and switched over together; switching the key packet on
     * its own would send one the other parts cannot be opened with.
     *
     * Nothing here throws: the try whose catch travels with it returns the values unchanged, which is the
     * identity only because the five are assigned in one place, at the end, together.
     */
    private fun rewrapForProtonAttendees(
        account: Account,
        attendees: List<AttendeeInfo>,
        protonCalendarId: String,
        memberId: String?,
        prodId: String,
        uid2445: String,
        nowStamp: String,
        type3ICal: String,
        attendeeIcsLines: String,
        effectiveOrganizer: String,
        calendarMemberEmail: String?,
        sharedKeyPacketB64: String,
        dataPacketB64: String,
        sharedSessionKey: KeyManager.EventSessionKey?,
        attendeesEventContent: List<EventPart>?
    ): AttendeeRewrap {
        // A parameter cannot be reassigned, so the moved lines keep working through an alias.
        var attendeesEventContentList = attendeesEventContent
        // For Proton attendees: generate AddressKeyPackets so the server creates shared events.
        // Encrypt SharedEventContent to calendar key + each Proton attendee's public key.
        var addedProtonAttendees: List<ProtonAttendeeKeyPacket>? = null
        var finalSharedKeyPacketB64 = sharedKeyPacketB64
        var finalDataPacketB64 = dataPacketB64
        // The session key the invitation carries (X-PM-SESSION-KEY). It has to open the key packet
        // this create sends, so it only ever changes together with finalSharedKeyPacketB64.
        var finalSessionKey = sharedSessionKey
        if (attendees.isNotEmpty()) {
            try {
                val userAddrs = keyManager.getAddressEmails(account.name).map { it.lowercase() }.toSet()
                val protonAttendeeEmails = lookupProtonRecipientKeys(
                    account,
                    attendees.map { it.email }
                        .filter { it.lowercase() !in userAddrs && it.lowercase() != effectiveOrganizer.lowercase() }
                )

                if (protonAttendeeEmails.isNotEmpty()) {
                    // Re-encrypt SharedEventContent to calendar key + all Proton attendees. This makes a
                    // NEW session key, so everything built under the first one is rebuilt under it first
                    // and then switched over at once: the key packet, the content, the attendee part and
                    // the invitation's key. Switching the key packet early left the attendee part (when
                    // the new key could not be recovered, or a later step threw) and the invitation
                    // under the old key, which the sent key packet no longer opens.
                    val attendeePubKeys = protonAttendeeEmails.map { it.second }
                    val result = keyManager.encryptWithCalendarKeyAndRecipients(
                        account.name, protonCalendarId, type3ICal, attendeePubKeys
                    )
                    val newSharedKey = keyManager.recoverSessionKey(result.first, account.name)
                        ?: throw IllegalStateException("the re-encrypted key packet does not open")
                    val attendeesICal2 = ICalUtils.attendeesEncryptedPart(
                        prodIdLine = prodId, uid = uid2445, dtStamp = nowStamp, attendeeLines = attendeeIcsLines
                    )
                    val attendeesSig2 = keyManager.sign(account.name, calendarMemberEmail, attendeesICal2)
                    val seipdBytes = keyManager.encryptWithSessionKey(attendeesICal2, newSharedKey)
                    val dataB64 = android.util.Base64.encodeToString(seipdBytes, android.util.Base64.NO_WRAP)
                    val keyPackets = protonAttendeeEmails.mapIndexed { i, (email, _) ->
                        ProtonAttendeeKeyPacket(
                            email = email,
                            addressKeyPacket = android.util.Base64.encodeToString(result.second[i], android.util.Base64.NO_WRAP)
                        )
                    }

                    // Use the new calendarPKESK + SEIPD (shared session key with attendees)
                    finalSharedKeyPacketB64 = android.util.Base64.encodeToString(result.first, android.util.Base64.NO_WRAP)
                    finalDataPacketB64 = android.util.Base64.encodeToString(result.third, android.util.Base64.NO_WRAP)
                    finalSessionKey = newSharedKey
                    attendeesEventContentList = listOf(
                        EventPart(type = 3, data = dataB64, signature = attendeesSig2, memberId = null, author = null)
                    )
                    addedProtonAttendees = keyPackets
                    SyncLog.i(TAG, "Generated AddressKeyPackets for ${keyPackets.size} Proton attendees")
                }
            } catch (e: Exception) {
                SyncLog.w(TAG, "Failed to generate AddressKeyPackets: ${e.message}")
            }
        }

        return AttendeeRewrap(
            addedProtonAttendees = addedProtonAttendees,
            finalSharedKeyPacketB64 = finalSharedKeyPacketB64,
            finalDataPacketB64 = finalDataPacketB64,
            finalSessionKey = finalSessionKey,
            attendeesEventContent = attendeesEventContentList
        )
    }

    /**
     * Sends the invitations a create owes its guests, and reports whether any of them failed.
     *
     * The attendee-set store runs first and outside the try on purpose: the update path needs it to tell
     * "created locally with no attendees" from "synced from remote", so it must happen even when e-mails
     * are suppressed. It is also the one statement here that can throw, exactly as it can today.
     */
    private fun sendCreateInvites(
        account: Account,
        androidEventId: Long,
        createdProtonEventId: String?,
        attendees: List<AttendeeInfo>,
        suppressAttendeeEmails: Boolean,
        overridePlan: GuestStatusPlan?,
        event: CreateInviteEvent
    ): Boolean {
        var hasFailedInvites = false
        // Always store attendee set after CREATE so UPDATE path can distinguish
        // "locally created with no attendees" from "synced from remote"
        if (createdProtonEventId != null) {
            val prefs0 = PreferenceManager.getDefaultSharedPreferences(context)
            val allEmails0 = attendees.map { it.email.lowercase().trim() }.toSet()
            prefs0.edit().putStringSet(
                SyncPreferences.eventAttendeesKey(createdProtonEventId),
                allEmails0 + setOf(event.effectiveOrganizer.lowercase())
            ).apply()
        }
        if (attendees.isNotEmpty() && createdProtonEventId != null && !suppressAttendeeEmails) {
            try {
                val prefs = PreferenceManager.getDefaultSharedPreferences(context)

                // Check if invite sending is enabled for this account
                if (!prefs.getBoolean(SyncPreferences.sendCalendarInvitesKey(account.name), false)) {
                    // Still track attendees so we don't send duplicates if enabled later
                    val allEmails = attendees.map { it.email.lowercase().trim() }.toSet()
                    prefs.edit().putStringSet(SyncPreferences.eventAttendeesKey(createdProtonEventId), allEmails).apply()
                } else {

                val inviteSender = CalendarInviteSender(
                    apiClient, account.name, keyManager,
                    includeTitleInSubject = prefs.getBoolean(
                        SyncPreferences.inviteSubjectIncludeTitleKey(account.name), false
                    )
                )

                // Check for previously failed invites (retry)
                val failedKey = "invite_failed_$createdProtonEventId"
                val prevFailed = prefs.getStringSet(failedKey, emptySet()) ?: emptySet()
                val sentKey = "invite_sent_$createdProtonEventId"
                val prevSent = prefs.getStringSet(sentKey, emptySet()) ?: emptySet()

                // Determine who needs an invite: not yet sent + previously failed
                val allAttendeeEmails = attendees.map { it.email.lowercase().trim() }.toSet() - setOf(event.effectiveOrganizer.lowercase())
                val needsInvite = allAttendeeEmails - prevSent + prevFailed

                if (needsInvite.isNotEmpty()) {
                    val inviteAttendees = inviteAttendeesFor(attendees, event.uid2445, overridePlan)
                    val userAddrs = keyManager.getAddressEmails(account.name)
                    val createNowMs = System.currentTimeMillis()
                    val eventInfo = CalendarInviteSender.EventInfo(
                        uid = event.uid2445, summary = event.title, description = event.description,
                        location = event.location, dtStart = event.dtStartMillis, dtEnd = event.effectiveDtEndMillis,
                        timezone = event.timezone, allDay = event.allDay == 1, organizer = event.effectiveOrganizer,
                        attendees = inviteAttendees, sharedEventId = event.sharedEventId,
                        sessionKey = event.responseSessionKey,
                        // For single-occurrence overrides (createSequence inherited from
                        // the parent), the iTIP invitation SEQUENCE must match what we
                        // wrote into the Proton iCal. Per RFC 5546 §3.2.2.2 receivers
                        // discard a REQUEST whose SEQUENCE is older than the one already
                        // stored for the same (UID, RECURRENCE-ID); shipping 0 here
                        // makes Google ignore the override and keep the original time.
                        sequence = event.createSequence,
                        userAddresses = userAddrs,
                        created = createNowMs, lastModified = createNowMs,
                        availability = event.availability,
                        rruleLine = event.rruleStr.ifEmpty { null },
                        exdateLines = event.exdateStr.ifEmpty { null },
                        recurrenceIdLine = event.recurrenceIdStr.ifEmpty { null },
                        organizerName = event.organizerName ?: account.name,
                        zoneRules = event.inviteZoneRules,
                        dtStartText = event.dtStartText,
                        dtEndText = event.dtEndText,
                        extraLines = event.extraLines
                    )
                    val result = // Safe: runs on Dispatchers.IO via SyncUtils.runUninterruptible, not UI thread
                        runBlocking {
                        // Single-occurrence overrides (originalId != null → RECURRENCE-ID present)
                        // are technically a CREATE on the Proton side but a modification of an
                        // already-invited series from the recipient's view. Use "Updated invitation"
                        // so Outlook/Gmail/Proton merge it into the existing series instead of
                        // showing a duplicate "Invitation".
                        val isExceptionUpdate = event.originalId != null
                        inviteSender.sendInvitations(eventInfo, onlyTo = needsInvite, isUpdate = isExceptionUpdate)
                    }
                    // Track results
                    // The guests of a single-occurrence edit have the series already: a failed email
                    // here is retried as an update later, never as a fresh invitation.
                    val newSent = prevSent + result.sent + (if (event.originalId != null) allAttendeeEmails else emptySet())
                    val newFailed = result.failed  // only keep current failures
                    prefs.edit()
                        .putStringSet(sentKey, newSent)
                        .putStringSet(failedKey, newFailed)
                        // A moved occurrence whose email failed must still ask again when it is retried.
                        .putStringSet("invite_reask_$createdProtonEventId", (overridePlan?.askedAgain ?: emptySet()) intersect newFailed)
                        .putStringSet(SyncPreferences.eventAttendeesKey(createdProtonEventId), allAttendeeEmails + setOf(event.effectiveOrganizer.lowercase()))
                        .apply()
                    hasFailedInvites = newFailed.isNotEmpty()
                } else {
                    // All invites already sent
                    prefs.edit()
                        .putStringSet(SyncPreferences.eventAttendeesKey(createdProtonEventId), allAttendeeEmails + setOf(event.effectiveOrganizer.lowercase()))
                        .apply()
                }

                } // end else (invites enabled)
            } catch (e: Exception) {
                SyncLog.w(TAG, "Failed to send invitations for event $androidEventId: ${e.message}")
                hasFailedInvites = true
            }
        }

        return hasFailedInvites
    }

    /** The mapping row a successful create leaves behind, cache fields and all. */
    private fun buildCreatedMapping(
        serverLastEditTime: Long?,
        /** The event as the create was built from, as for an update ([buildUpdatedMapping]). */
        read: EventAsRead,
        account: Account,
        androidEventId: Long,
        protonCalendarId: String,
        newEventId: String,
        createSequence: Int,
        finalSharedKeyPacketB64: String,
        timeBlock: String,
        rrule: String?,
        uid2445: String,
        recurrenceIdStr: String,
        organizerLine: String,
        responses: List<Map<String, Any>>?,
        /** What Proton's parts now hold besides the phone's fields (EventCarryOver.afterCreate, B-011). */
        carryOver: EventCarryOver.Lines,
        /**
         * What the create carried of this member's own part, which Proton took with it: its reminders (apiNotifications, null
         * for the calendar's defaults) and the row's reminders and colour (personalState).
         */
        parts: EventIcalParts
    ): CalendarEventSyncEntity {
        // Populate the cache up-front so the next upload of this event skips
        // GET /calendar/events/{id}. SharedKeyPacket is what we just sent;
        // structural fields and UID are what we just signed; we are organizer.
        val (createDtStartLine, createDtEndLine, createRrule) = ICalUtils.structuralLines(timeBlock, rrule)
        return CalendarEventSyncEntity(
            accountName = account.name,
            protonCalendarId = protonCalendarId,
            protonEventId = newEventId,
            androidEventId = androidEventId,
            // The server's clock, never this phone's (uploadStamp, 2.2.10).
            lastModified = uploadStamp(serverLastEditTime, recorded = null),
            // Persist the SEQUENCE we actually uploaded so the next update
            // can apply the smart-increment rule from a correct baseline.
            // Without this, exception events created against an edited parent
            // would re-compare against 0 on their first edit and break the
            // ≥-parent invariant the second time around.
            sequence = createSequence,
            // Cache the PKESK we actually sent (finalSharedKeyPacketB64), not
            // the calendar-key-only one we computed first. With Proton attendees
            // we rewrap to a fresh session key in encryptWithCalendarKeyAndRecipients;
            // caching the original PKESK leaks SK1 into the update path while the
            // server stores SK2 → updated SEIPDs can't be decrypted.
            cachedSharedKeyPacket = finalSharedKeyPacketB64,
            cachedDtStartLine = createDtStartLine,
            cachedDtEndLine = createDtEndLine,
            cachedRrule = createRrule,
            cachedUid = uid2445,
            cachedIsOrganizer = 1,
            // Mark locally-created overrides consistently with the download path.
            // recurrenceIdStr (built above) is "" for non-overrides -> store null.
            cachedRecurrenceId = recurrenceIdStr.takeIf { it.isNotEmpty() },
            // Baseline for "did a shared field change" (collisions, and whether guests
            // are emailed): without it the first edit after a create always looked
            // like one, and emailed every guest for a reminder change.
            sharedFingerprint = read.fingerprint,
            // The times the lines above are the text for (UploadTimes).
            cachedTimes = read.times,
            // The ORGANIZER line just signed ("" for none), and the shared event id Proton gave the event.
            cachedOrganizerLine = organizerLine,
            cachedSharedEventId = responses?.firstOrNull()?.let { resp ->
                @Suppress("UNCHECKED_CAST")
                ((resp["Response"] as? Map<String, Any>)?.get("Event") as? Map<String, Any>)?.get("SharedEventID") as? String
            },
            cachedModifyTime = serverModifyTime(mapOf("Responses" to (responses ?: emptyList<Map<String, Any>>()))),
            // So the next update keeps the CREATED this create wrote, and an occurrence what it took from its series.
            cachedSignedExtras = carryOver.signed,
            cachedEncryptedExtras = carryOver.encrypted,
            // The guests this create sent, the next guest edit's baseline (GuestBaseline, 2.2.10).
            guestFingerprint = read.guestFingerprint(guestOwnAddresses(account.name)),
            // An event created without reminders in a calendar with defaults: they must not come back (B-035).
            remindersCleared = ClearedReminders.afterUpload(before = false, sent = parts.apiNotifications, saved = true, settled = true),
            // This member's part as the create sent it, the record of a later change of it (PersonalBaseline, 2.2.10).
            personalBaseline = PersonalBaseline.afterPush(null, parts.personalState, parts.apiNotifications, saved = true, organiser = true)
        )
    }

    /**
     * Event row [rowId]'s DIRTY flag cleared once its upload is settled, Proton having taken it or refused it for good, or
     * there being nothing to send, unless the phone's event is no longer the one the upload read ([read], what went up by
     * [sends]; EventAsRead.changedSince, 2.2.10, round 11). An edit saved meanwhile is not on Proton, so it keeps the flag
     * and goes up with the next sync. An upload takes from half a second to many: Proton's copy and the guests' keys read,
     * the update sent, then an email per guest. Through round 10 the event was compared with itself as read after Proton's
     * answer, so an edit saved before that lost its flag with the version that went up. Returns whether the flag is gone.
     * Logs the row's id and which parts, never a value. Non-suspend, so the upload's suspend functions do not grow for it.
     */
    private fun clearSentEdit(
        provider: ContentProviderClient,
        account: Account,
        rowId: Long,
        read: EventAsRead,
        sends: EventAsRead.Sends = EventAsRead.Sends.EVENT
    ): Boolean {
        val changed = read.settle(
            sends, guestOwnAddresses(account.name),
            now = { eventNow(provider, rowId, read) },
            clear = { SyncUtils.clearCalendarEventDirtyFlag(provider, account, rowId, TAG) },
            markDirty = { SyncUtils.markCalendarEventDirty(provider, account, rowId, TAG) }
        )
        if (changed.isEmpty()) {
            runNotes?.settled(rowId)
            return true
        }
        runNotes?.edited(rowId)
        SyncLog.i(TAG, "Event $rowId was changed on the phone while its upload ran (${changed.joinToString(", ") { it.label }}); it stays pending for the next sync")
        return false
    }

    /**
     * The DIRTY flag of row [rowId] cleared, an occurrence cancelled on this phone, or a single edit of Proton's, whose
     * deletion is settled, only while it is still a cancelled row (2.2.10, round 11): one a calendar app gave back while
     * that went up is an edit of its own, which goes up with the next sync. Through the Events directory, as an Events/<id>
     * URI refuses a selection. A failure is logged, and the row stays pending. [shown]: Proton refused the deletion for good, so
     * the single edit is confirmed again. The download that follows writes Proton's copy over it, but its STATUS only where that
     * has one, which this app's own edits have not: the occurrence stayed hidden on this phone, although the notice says that it
     * comes back. Non-suspend.
     */
    private fun clearCancelledRow(provider: ContentProviderClient, account: Account, rowId: Long, shown: Boolean = false) {
        try {
            val cleared = provider.update(
                SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account),
                ContentValues().apply {
                    put(CalendarContract.Events.DIRTY, 0)
                    if (shown) put(CalendarContract.Events.STATUS, CalendarContract.Events.STATUS_CONFIRMED)
                },
                "${CalendarContract.Events._ID} = ? AND ${CalendarContract.Events.STATUS} = ?",
                arrayOf(rowId.toString(), CalendarContract.Events.STATUS_CANCELED.toString())
            )
            if (cleared > 0) {
                runNotes?.settled(rowId)
            } else {
                runNotes?.edited(rowId)
                SyncLog.i(TAG, "Row $rowId is no cancelled occurrence any more; it stays as it is for the next sync")
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not clear dirty flag for cancelled occurrence $rowId", e)
        }
    }

    /** The three-strike invite retry bookkeeping after a create whose invitations did not all get out. */
    private fun recordInviteRetryStrike(
        androidEventId: Long,
        protonEventId: String?,
        hasFailedInvites: Boolean
    ) {
        if (hasFailedInvites && protonEventId != null) {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            val retryKey = "invite_retry_count_$protonEventId"
            val retryCount = prefs.getInt(retryKey, 0) + 1
            if (retryCount >= 3) {
                SyncLog.w(TAG, "Invite retry limit reached for event $androidEventId, giving up")
                prefs.edit().remove(retryKey).apply()
            } else {
                SyncLog.i(TAG, "Invite send failed ($retryCount/3) for event $androidEventId")
                prefs.edit().putInt(retryKey, retryCount).apply()
            }
        }
    }

    private fun writeUidBack(
        provider: ContentProviderClient,
        account: Account,
        androidEventId: Long,
        uid2445: String
    ) {
        // Write UID back to CalendarContract so future updates use the same UID
        try {
            val uidValues = ContentValues().apply { put(CalendarContract.Events.UID_2445, uid2445) }
            provider.update(
                ContentUris.withAppendedId(
                    SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account),
                    androidEventId
                ),
                uidValues, null, null
            )
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not write UID back to CalendarContract for event $androidEventId", e)
        }
    }

    private fun writeSyncIdBack(
        provider: ContentProviderClient,
        account: Account,
        androidEventId: Long,
        newEventId: String
    ) {
        // Write _SYNC_ID back to CalendarContract so other apps (Business Calendar)
        // can identify this as a synced event with a server-side counterpart.
        // With it goes what the row kept of a create without an answer (SentCreate, 2.2.10).
        try {
            val syncIdValues = ContentValues().apply {
                put(CalendarContract.Events._SYNC_ID, newEventId)
                putNull(SentCreate.COLUMN)
            }
            provider.update(
                ContentUris.withAppendedId(
                    SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account),
                    androidEventId
                ),
                syncIdValues, null, null
            )
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not write _SYNC_ID for event $androidEventId: ${e.message}")
        }
    }

    /**
     * Parse a downloaded event's iCal; an external calendar's unparseable event falls back to the API
     * metadata. The ParserException is never logged or rethrown as it is: its message quotes event
     * content, and the caller's catch prints whole stack traces when debug logging is on. See ICalShape.kt.
     */
    private fun parseEventICal(
        event: CalendarEventDetail,
        iCalString: String,
        isExternalCalendar: Boolean
    ): ParsedICal {
        try {
            return ParsedICal(CalendarBuilder().build(StringReader(iCalString)), iCalString)
        } catch (e: net.fortuna.ical4j.data.ParserException) {
            val failure = iCalParseFailure(iCalString, e)
            SyncLog.d(TAG, "Parse failed for event ${event.id}: $failure")
            if (!isExternalCalendar) throw UnparseableEventException(failure)
        }
        val fallback = buildExternalEventICal(event)
        try {
            return ParsedICal(CalendarBuilder().build(StringReader(fallback)), fallback, rebuilt = true)
        } catch (e: net.fortuna.ical4j.data.ParserException) {
            throw UnparseableEventException("API metadata fallback: ${iCalParseFailure(fallback, e)}")
        }
    }

    /**
     * What [parseEventICal] built, and the exact text it built it from, which the times are read from. [rebuilt]: that text
     * is the API metadata fallback, not the event's own, so it proves nothing gone on Proton (ClearedFields, B-036, 2.2.10).
     */
    private class ParsedICal(val calendar: net.fortuna.ical4j.model.Calendar, val text: String, val rebuilt: Boolean = false)

    /**
     * Build an iCal string for an external/subscribed calendar event from available data.
     * External events may not have encrypted CalendarEvents with SUMMARY, so we extract
     * whatever we can from cleartext SharedEvents + API metadata.
     */
    private fun buildExternalEventICal(event: CalendarEventDetail): String {
        val cr = "\r\n"
        val sb = StringBuilder()
        sb.append("BEGIN:VCALENDAR${cr}VERSION:2.0${cr}BEGIN:VEVENT${cr}")

        // UID from API
        sb.append("UID:${event.uid}${cr}")

        // DTSTAMP
        sb.append("DTSTAMP:${ICalUtils.formatTimestamp(System.currentTimeMillis())}${cr}")

        // Collect all cleartext properties from event parts
        val cleartextProperties = mutableListOf<String>()
        var foundSummary = false

        // Extract cleartext data from all event part types
        val allParts = mutableListOf<EventPart>()
        allParts.addAll(event.sharedEvents)
        allParts.addAll(event.calendarEvents)
        event.personalEvents?.let { allParts.addAll(it) }

        for (part in allParts) {
            if (part.type == 0) {
                // Type 0 = cleartext — parse iCal properties directly
                val data = part.data.trim()
                if (data.isNotEmpty()) {
                    // Extract individual properties from the cleartext iCal fragment
                    val lines = data.lines()
                    for (line in lines) {
                        val trimmed = line.trim()
                        if (trimmed.isEmpty()) continue
                        if (trimmed.startsWith("BEGIN:") || trimmed.startsWith("END:") ||
                            trimmed.startsWith("VERSION:")) continue
                        cleartextProperties.add(trimmed)
                        if (trimmed.startsWith("SUMMARY")) foundSummary = true
                    }
                }
            }
        }

        // Add all extracted cleartext properties
        for (prop in cleartextProperties) {
            sb.append("${prop}${cr}")
        }

        // If no DTSTART was found in cleartext, use API metadata
        if (cleartextProperties.none { it.startsWith("DTSTART") }) {
            if (event.fullDay == 1) {
                sb.append("DTSTART;VALUE=DATE:${ICalUtils.formatDate(event.startTime * 1000)}${cr}")
                sb.append("DTEND;VALUE=DATE:${ICalUtils.formatDate(event.endTime * 1000)}${cr}")
            } else {
                sb.append("DTSTART:${ICalUtils.formatTimestamp(event.startTime * 1000)}${cr}")
                sb.append("DTEND:${ICalUtils.formatTimestamp(event.endTime * 1000)}${cr}")
            }
        }

        // If no SUMMARY found, use a placeholder. A row already on the phone keeps its title over it (2.2.10, B-036,
        // ClearedFields.rebuilt): it says only that no clear part holds the event's title.
        if (!foundSummary) {
            sb.append("SUMMARY:${ClearedFields.EXTERNAL_TITLE}${cr}")
        }

        sb.append("END:VEVENT${cr}END:VCALENDAR")
        return sb.toString()
    }

}

/**
 * Member.Permissions bitmask, from Proton's own CALENDAR_PERMISSIONS enum
 * (WebClients/packages/shared/lib/calendar/constants.ts):
 *
 *   SUPER_OWNER 1, OWNER 2, ADMIN 4, READ_MEMBER_LIST 8, WRITE 16, READ 32, AVAILABILITY 64
 *
 * WRITE is 16. Bit 4 is ADMIN. This code once tested bit 4 for WRITE, and that was simply wrong; a
 * device run against a real view-only share is what exposed it, because the three calendars on
 * that account read 127 (owner), 112 = WRITE|READ|AVAILABILITY (share the user CAN edit) and
 * 96 = READ|AVAILABILITY (view-only share). Testing bit 4 asks "is this member an admin?", so
 * it wrongly locked the editable share to read-only, and let owned calendars through only
 * because 127 happens to carry bit 4 too.
 */
    internal const val MEMBER_PERMISSION_WRITE = 16

/**
 * Whether a member with these permissions may write to the calendar.
 *
 * Null means the member list was empty. Zero means the same thing in practice: Permissions is a
 * non-null Int, so an absent field deserialises to 0, and a calendar that is listed to you always
 * carries at least AVAILABILITY. Neither is evidence of read-only, and guessing read-only would
 * lock somebody out of their own calendar, which is worse than the retry loop this set out to
 * stop. Only a permission set that is genuinely present and lacks WRITE downgrades.
 */
internal fun writableByPermissions(memberPermissions: Int?): Boolean =
    memberPermissions == null || memberPermissions == 0 ||
        (memberPermissions and MEMBER_PERMISSION_WRITE) != 0
