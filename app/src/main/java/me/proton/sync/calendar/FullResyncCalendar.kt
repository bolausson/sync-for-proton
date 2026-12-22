package me.proton.sync.calendar

import android.accounts.Account
import android.content.ContentProviderClient
import android.content.ContentProviderResult
import android.content.ContentValues
import android.database.Cursor
import android.provider.CalendarContract
import me.proton.sync.FullResyncRecord
import me.proton.sync.FullResyncRules
import me.proton.sync.FullResyncRuns
import me.proton.sync.SecretFields
import me.proton.sync.SyncLog
import me.proton.sync.SyncUtils

/**
 * The calendar sync's side of a full re-sync's record (FullResyncRecord, B-092, 2.2.10): what a run reads and writes to
 * apply it entry by entry, whoever started the run. Non-suspend, so the upload's suspend functions do not grow for it
 * (the ART limits); CalendarSyncAdapter.settleResyncDownloads reads the mappings this needs.
 *  - Remote to Local: before the upload, a dirty row the download wrote is settled (its mark cleared) when it shows no
 *    change by the user (FullResyncRules.settlesDownloadedEvent); every other dirty row goes up as in any sync.
 *  - Local to Remote: the rows still as prepared go up as the re-sync's, with no emails (FullResyncRules.resyncUploads,
 *    asked again right before each row goes up: [stillResync]); the others with the ordinary rules and their emails. The
 *    cancelled-date rows the download inserts for a series still as prepared are stamped for it ([stampInserted]). The
 *    record stays after a clean run while a row it prepared that the run's upload took still waits to go up
 *    ([preparedLeft], [uploadTook]: never a row held for the user's answer, a series' collision included); an answer that
 *    releases a new event held in a shared calendar takes the stamps off its rows ([stillPrepared],
 *    ResyncFingerprint.unstampOps), and so does "Keep mine" on a collision prompt ([keepMineRows], [release]). Answers given
 *    while the preparation runs, before its stamps or its DIRTY mark, are carried out by the preparation itself right after
 *    each of the two ([release], [unmark]).
 */
internal object FullResyncCalendar {

    private const val CHUNK = 400

    /**
     * The reason a run records when it could not read the rows an open record has to judge: no keyword of it picks a text
     * (SyncNotificationHelper.friendlyMessageRes), so the failure reads as an unexpected error, and the next sync tries again.
     */
    const val UNREADABLE_REASON = "The phone's events could not be read to finish a full re-sync, so nothing was uploaded"

    /** The same for one row read again right before it goes up ([stillResync]): that row waits, the others go up. */
    const val UNREADABLE_ROW_REASON = "An event could not be read to finish a full re-sync, so it was not uploaded this time"

    /** One dirty live row a Remote to Local settle reads: its writers (MUTATORS), whether it carries a Proton id, its shared values. */
    data class Candidate(val id: Long, val protonId: Boolean, val mutators: String?, val shared: List<String?>) {
        /**
         * Never the shared values, which are the event's title, notes and place among the rest, and the writers only as
         * recorded or not (2.2.10, B-117; a line names an app only with Verbose logging, LogNames.app).
         */
        override fun toString(): String =
            "Candidate(id=$id, protonId=$protonId, mutators=${SecretFields.shown(mutators)}, shared=${shared.size})"
    }

    /** The dirty live rows of the account's calendars, and whether the provider gave MUTATORS. */
    class Candidates(val rows: List<Candidate>, val mutatorsReadable: Boolean)

    /** The account's calendars on the phone, as the sync adapter sees them. Throws when they cannot be read. */
    fun calendarIds(provider: ContentProviderClient, account: Account): List<Long> {
        val ids = ArrayList<Long>()
        val cursor = provider.query(
            SyncUtils.asCallerSyncAdapter(CalendarContract.Calendars.CONTENT_URI, account),
            arrayOf(CalendarContract.Calendars._ID),
            "${CalendarContract.Calendars.ACCOUNT_NAME} = ? AND ${CalendarContract.Calendars.ACCOUNT_TYPE} = ?",
            arrayOf(account.name, account.type),
            null
        ) ?: throw IllegalStateException("no cursor for the calendars")
        cursor.use { c -> while (c.moveToNext()) ids.add(c.getLong(0)) }
        return ids
    }

    private fun inCalendars(calIds: List<Long>) = "${CalendarContract.Events.CALENDAR_ID} IN (${calIds.joinToString(",") { "?" }})"

    /**
     * The dirty live rows of the account's calendars when a run starts, for a provider that gives no MUTATORS: a Remote to
     * Local settle then clears only rows that became dirty during the run. Null when they cannot be read (nothing is then
     * settled that way).
     */
    fun dirtyAtStart(provider: ContentProviderClient, account: Account): Set<Long>? = try {
        val calIds = calendarIds(provider, account)
        val ids = HashSet<Long>()
        if (calIds.isNotEmpty()) {
            provider.query(
                CalendarContract.Events.CONTENT_URI,
                arrayOf(CalendarContract.Events._ID),
                "${inCalendars(calIds)} AND ${CalendarContract.Events.DIRTY} = 1 AND ${CalendarContract.Events.DELETED} = 0",
                calIds.map { it.toString() }.toTypedArray(),
                null
            )?.use { c -> while (c.moveToNext()) ids.add(c.getLong(0)) } ?: throw IllegalStateException("no cursor")
        }
        ids
    } catch (e: Exception) {
        null
    }

    /**
     * The dirty live rows of the account's calendars with their writers and shared values: read with MUTATORS, and once
     * more without it should the provider refuse the column (FullResyncRules then settles only rows that became dirty
     * during the run). Throws when the rows cannot be read at all.
     */
    fun candidates(provider: ContentProviderClient, account: Account): Candidates {
        val calIds = calendarIds(provider, account)
        if (calIds.isEmpty()) return Candidates(emptyList(), true)
        val base = arrayOf(
            CalendarContract.Events._ID, CalendarContract.Events._SYNC_ID, CalendarContract.Events.ORIGINAL_SYNC_ID,
        ) + EventConflictGuard.SHARED_COLUMNS
        val selection = "${inCalendars(calIds)} AND ${CalendarContract.Events.DIRTY} = 1 AND ${CalendarContract.Events.DELETED} = 0"
        val args = calIds.map { it.toString() }.toTypedArray()
        val withWriters = base + CalendarContract.Events.MUTATORS
        // Twice with the column before without it, as the dirty-row query does (CalendarSyncAdapter.queryDirtyEvents): a
        // failure that passes must not make a whole run settle as if the provider kept no writers.
        val (cursor, readable) = try {
            provider.query(CalendarContract.Events.CONTENT_URI, withWriters, selection, args, null) to true
        } catch (first: Exception) {
            try {
                provider.query(CalendarContract.Events.CONTENT_URI, withWriters, selection, args, null) to true
            } catch (e: Exception) {
                provider.query(CalendarContract.Events.CONTENT_URI, base, selection, args, null) to false
            }
        }
        val rows = ArrayList<Candidate>()
        (cursor ?: throw IllegalStateException("no cursor for the dirty rows")).use { c ->
            fun text(i: Int): String? = if (i >= 0 && c.getType(i) == Cursor.FIELD_TYPE_STRING) c.getString(i) else null
            val mutatorsAt = c.getColumnIndex(CalendarContract.Events.MUTATORS)
            val shared = EventConflictGuard.SHARED_COLUMNS.map { c.getColumnIndex(it) }
            while (c.moveToNext()) {
                rows.add(
                    Candidate(
                        id = c.getLong(0),
                        protonId = !text(1).isNullOrEmpty() || !text(2).isNullOrEmpty(),
                        mutators = text(mutatorsAt),
                        // As EventConflictGuard.readSharedValues reads them for the baseline; a BLOB makes the row unreadable.
                        shared = shared.map { i ->
                            when {
                                i < 0 || c.getType(i) == Cursor.FIELD_TYPE_NULL -> null
                                c.getType(i) == Cursor.FIELD_TYPE_BLOB -> ResyncFingerprint.BLOB_VALUE
                                else -> c.getString(i)
                            }
                        },
                    )
                )
            }
        }
        return Candidates(rows, readable)
    }

    /**
     * The Remote to Local settle of one run under [record]: each of [read]'s rows judged by FullResyncRules
     * .settlesDownloadedEvent with [baselines] (the shared fingerprint each mapped row's download recorded, null for a
     * mapping without one; a row not in it has no mapping), and the settled ones cleared as the sync adapter, re-checking
     * at the write that no other app wrote them meanwhile. One line under [tag] with the counts and what MUTATORS held.
     * Returns how many were cleared.
     */
    fun settle(
        provider: ContentProviderClient,
        account: Account,
        record: FullResyncRecord.Record,
        read: Candidates,
        baselines: Map<Long, String?>,
        ownPackage: String,
        dirtyAtStart: Set<Long>?,
        tag: String,
    ): Int {
        val settled = ArrayList<Long>()
        var keptChanged = 0
        val writers = HashMap<String, Int>()
        for (row in read.rows) {
            if (!row.protonId) continue
            val decision = FullResyncRules.DownloadedRow(
                id = row.id,
                deleted = false,
                protonId = true,
                mutators = row.mutators,
                mapped = row.id in baselines,
                baseline = baselines[row.id],
                current = if (row.shared.contains(ResyncFingerprint.BLOB_VALUE)) null else EventConflictGuard.fingerprintOf(row.shared),
            )
            // The apps by name only with Verbose logging (LogNames; 2.2.10, found with B-117).
            writers.merge(LocalEventOrigin.writersKey(row.mutators, ownPackage), 1, Int::plus)
            if (FullResyncRules.settlesDownloadedEvent(decision, ownPackage, read.mutatorsReadable, dirtyAtStart)) settled.add(row.id)
            else keptChanged++
        }
        val cleared = clear(provider, account, settled, ownPackage, read.mutatorsReadable)
        val phoneMade = read.rows.count { !it.protonId }
        SyncLog.i(
            tag,
            "Full re-sync record ${record.id} (calendar, Remote to Local, prepared ${FullResyncRuns.minutesAgo(record.createdAt)} " +
                "min ago): $cleared of ${settled.size} downloaded event(s) the phone marked as changed settled instead of " +
                "uploaded; $keptChanged downloaded event(s) changed since kept for the upload; $phoneMade made on the phone " +
                "go up as in any sync; " +
                (if (read.mutatorsReadable) "writers of the marked downloaded rows: " +
                    writers.entries.sortedByDescending { it.value }.take(4).joinToString(", ") { "${it.key} ${it.value}" }
                else "MUTATORS not given by this phone's calendar: only rows marked during this sync were settled")
        )
        return cleared
    }

    /**
     * DIRTY = 0 on rows [ids], as the sync adapter, only while they are still dirty and live and, where the provider gives
     * MUTATORS, still written by no app but this one ([ownPackage]): an edit made between the read and this write keeps
     * its mark. Should the provider refuse that column in a selection, the write goes again without it.
     */
    private fun clear(provider: ContentProviderClient, account: Account, ids: List<Long>, ownPackage: String, mutatorsReadable: Boolean): Int {
        var cleared = 0
        val uri = SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account)
        val values = ContentValues().apply { put(CalendarContract.Events.DIRTY, 0) }
        for (chunk in ids.chunked(CHUNK)) {
            val base = "${CalendarContract.Events._ID} IN (${chunk.joinToString(",") { "?" }}) AND " +
                "${CalendarContract.Events.DIRTY} = 1 AND ${CalendarContract.Events.DELETED} = 0"
            val args = chunk.map { it.toString() }
            cleared += if (mutatorsReadable) {
                try {
                    provider.update(
                        uri, values,
                        "$base AND (${CalendarContract.Events.MUTATORS} IS NULL OR ${CalendarContract.Events.MUTATORS} = '' OR " +
                            "${CalendarContract.Events.MUTATORS} = ?)",
                        (args + ownPackage).toTypedArray()
                    )
                } catch (e: Exception) {
                    provider.update(uri, values, base, args.toTypedArray())
                }
            } else {
                provider.update(uri, values, base, args.toTypedArray())
            }
        }
        return cleared
    }

    /**
     * Local to Remote: the rows of this upload ([rows]) that go up as the re-sync's under [record]: each read with its stamp,
     * shared values and guests (ResyncFingerprint), judged by FullResyncRules.uploadsAsResync, and a series together with
     * its cancelled occurrences (FullResyncRules.resyncUploads). Throws when the rows cannot be read: the upload then waits
     * for the next sync rather than send the prepared rows under rules nobody can scope.
     */
    fun resyncUploads(provider: ContentProviderClient, record: FullResyncRecord.Record, rows: List<DirtyRow>): Set<Long> {
        if (rows.isEmpty()) return emptySet()
        val q = ResyncFingerprint.queryOf(provider)
        val states = ResyncFingerprint.readStatesOf(q, rows.map { it.androidEventId }).associateBy { it.id }
        val prints = ResyncFingerprint.fingerprints(q, states.values.filter { FullResyncRecord.stampOf(it.stamp)?.first == record.id })
        return FullResyncRules.resyncUploads(
            rows.map { r ->
                val s = states[r.androidEventId]
                FullResyncRules.UploadRow(
                    id = r.androidEventId,
                    originalId = r.originalId,
                    cancelled = r.originalId != null && s?.status == CalendarContract.Events.STATUS_CANCELED,
                    deleted = r.deleted == 1,
                    asResync = s != null && FullResyncRules.uploadsAsResync(record, s.stamp, prints[r.androidEventId]),
                )
            }
        )
    }

    /**
     * Right before [row] goes up (2.2.10, finding F1 of the B-092 review): whether it still goes up as the re-sync's under
     * [record], as [resyncUploads] decided when the upload started (FullResyncRules.stillResync). Read again now: the row
     * itself and, when it goes up as a series' update or as part of one, the rows of that series the update carries
     * ([seriesRowsQuery]). Throws when they cannot be read.
     */
    fun stillResync(provider: ContentProviderClient, record: FullResyncRecord.Record, row: DirtyRow): Boolean {
        val q = ResyncFingerprint.queryOf(provider)
        val own = ResyncFingerprint.readStatesOf(q, listOf(row.androidEventId)).firstOrNull() ?: return false
        val series = FullResyncRules.seriesOf(
            own.id, row.originalId,
            cancelled = row.originalId != null && own.status == CalendarContract.Events.STATUS_CANCELED,
            deleted = own.deleted,
        )
        val states = if (series == null) listOf(own) else {
            val (selection, args) = seriesRowsQuery(series)
            (listOf(own) + ResyncFingerprint.readStates(q, selection, args)).distinctBy { it.id }
        }
        val prints = ResyncFingerprint.fingerprints(q, states)
        return FullResyncRules.stillResync(
            record, decided = true, rowId = row.androidEventId,
            now = states.map { FullResyncRules.RowNow(it.id, it.stamp, prints[it.id]) },
        )
    }

    /**
     * The rows of a run's upload that may keep an open Local to Remote record after a clean run ([preparedLeft]; 2.2.10,
     * review finding RV-1 of the round-2 merge): [rows], the dirty and deleted rows the upload took (readDirtyRows holds
     * back those a collision or a new event in a shared calendar waits on), less those of an event Proton deleted that the
     * deletion rules keep on this phone ([deletionHeld]: the Proton ids the question about a large deletion waits for, the
     * kept ones and the confirmed removals not carried out yet; by the row's own id, or its series' for an occurrence),
     * whose edit is skipped until that is settled (CalendarSyncAdapter.skipEditOfDeletedEvent). Each of those waits for the
     * user's answer, which does not keep the record. A set the run's parallel uploads take rows out of
     * (CalendarSyncAdapter.heldForAnswer; 2.2.10, review finding F1 of round 7): readDirtyRows holds back a series whose
     * collision prompt waits, but its cancelled occurrences and its cancelled or deleted single edits ask for its update,
     * and wait for the same answer only once their turn comes. Counted, they kept the record, and its no-emails status, for
     * up to seven days, so a "Keep mine" given meanwhile sent the series' update to its guests with no email.
     */
    fun uploadTook(rows: List<DirtyRow>, deletionHeld: Set<String>): MutableSet<Long> =
        rows.filter { r -> r.syncId !in deletionHeld && r.originalSyncId !in deletionHeld }
            .mapTo(java.util.concurrent.ConcurrentHashMap.newKeySet()) { it.androidEventId }

    /**
     * After a clean run (2.2.10, review findings R2-RECORD-END and RV-1 of the round-2 merge): how many rows the Local to
     * Remote record [record] prepared that the run's upload took ([took], [uploadTook]; null when it read none, which
     * counts them all) still wait to go up as its own (FullResyncRules.preparedLeft): the dirty and deleted rows of the
     * account's calendars, as the upload reads them (CalendarSyncAdapter.queryDirtyEvents), that are still as stamped for
     * it. A clean run leaves such a row behind when Proton keeps refusing it (an HTTP refusal fails only its first three
     * runs, EventUploadRefusals; an operation rejected inside a 200 fails none, and is given up at its third), or when the
     * upload had nothing to send it with (no context for its calendar). While one is left the record stays
     * (FullResyncRecord.endAfterCleanRun), until it goes up or the record expires. A row held back for the user's answer
     * (a collision, its series' included, a new event in a shared calendar, an event Proton deleted that the deletion rules
     * keep) is not one the upload took, and keeps nothing. Zero for any other record, and when the upload took nothing,
     * with no read. Throws when the rows cannot be read.
     */
    fun preparedLeft(provider: ContentProviderClient, account: Account, record: FullResyncRecord.Record, took: Set<Long>?): Int {
        if (!record.localToRemote || took?.isEmpty() == true) return 0
        val calIds = calendarIds(provider, account)
        if (calIds.isEmpty()) return 0
        val q = ResyncFingerprint.queryOf(provider)
        val stamped = ResyncFingerprint.readStates(
            q,
            "(${CalendarContract.Events.DIRTY} = 1 OR ${CalendarContract.Events.DELETED} = 1) AND ${inCalendars(calIds)}",
            calIds.map { it.toString() }.toTypedArray()
        ).filter { FullResyncRecord.stampOf(it.stamp)?.first == record.id && (took == null || it.id in took) }
        val prints = ResyncFingerprint.fingerprints(q, stamped)
        return FullResyncRules.preparedLeft(record, stamped.map { FullResyncRules.RowNow(it.id, it.stamp, prints[it.id]) }, took)
    }

    /**
     * Of rows [ids], those still as the Local to Remote [record] stamped them (FullResyncRules.uploadsAsResync), which would
     * go up as its own, with no emails: for an answer that releases a new event held in a shared calendar
     * (NewEventHoldActions: Move, Publish; 2.2.10, review finding RV-1 of the round-2 merge), which takes their stamps off
     * (ResyncFingerprint.unstampOps), so the event goes up as any new event, with its invitations; and for "Keep mine" on a
     * collision prompt and the answers given while the record's preparation ran ([release], [unmark]). A sync adapter's write
     * stamped each of them and nothing changed it since, so another such write, which the provider tidies the same way
     * (scrubEventData), leaves its times as they are. Empty for any other record, with no read. Throws when the rows cannot
     * be read.
     */
    fun stillPrepared(provider: ContentProviderClient, record: FullResyncRecord.Record, ids: Collection<Long>): List<Long> {
        if (!record.localToRemote || ids.isEmpty()) return emptyList()
        val q = ResyncFingerprint.queryOf(provider)
        val stamped = ResyncFingerprint.readStatesOf(q, ids).filter { FullResyncRecord.stampOf(it.stamp)?.first == record.id }
        val prints = ResyncFingerprint.fingerprints(q, stamped)
        return stamped.filter { FullResyncRules.uploadsAsResync(record, it.stamp, prints[it.id]) }.map { it.id }
    }

    /**
     * The rows of series [seriesId] whose state decides the emails of its update right before it goes up ([stillResync]):
     * the series row and its cancelled occurrences (the update's EXDATE set, CalendarSyncAdapter.collectCancelledExdates),
     * those still pending only, dirty and live, as the start of the upload judged only the rows the upload carries
     * (FullResyncRules.resyncUploads): one sent and cleared earlier is on Proton already. Since 2.2.10 (B-119) only the
     * cancelled occurrences that set takes ([CancelledExdates]): Proton's own cancelled single edit is no part of the
     * update, so a change of it no longer decides the update's emails; one a calendar app cancelled on this phone joins it
     * once its _SYNC_ID is cleared for its series' update (CancelledSingleEdits). Selection and arguments.
     */
    fun seriesRowsQuery(seriesId: Long): Pair<String, Array<String>> =
        "${CalendarContract.Events.DIRTY} = 1 AND ${CalendarContract.Events.DELETED} = 0 AND " +
            "(${CalendarContract.Events._ID} = ? OR " +
            "(${CalendarContract.Events.ORIGINAL_ID} = ? AND ${CalendarContract.Events.STATUS} = ? AND " +
            "${CancelledExdates.NO_PROTON_EVENT_SQL}))" to
            arrayOf(seriesId.toString(), seriesId.toString(), CalendarContract.Events.STATUS_CANCELED.toString())

    /**
     * The rows "Keep mine" on the collision prompt about event row [androidEventId] sends (EventConflictReceiver; 2.2.10,
     * round 9): the row itself and, for a series, the rows its update carries ([seriesRowsQuery]: the series' row while it
     * waits to go up, its pending cancelled occurrences), which decide that update's emails right before it goes up
     * ([stillResync]). Throws when they cannot be read.
     */
    fun keepMineRows(provider: ContentProviderClient, androidEventId: Long): Set<Long> {
        val (selection, args) = seriesRowsQuery(androidEventId)
        val ids = LinkedHashSet<Long>().apply { add(androidEventId) }
        provider.query(CalendarContract.Events.CONTENT_URI, arrayOf(CalendarContract.Events._ID), selection, args, null)
            ?.use { c -> while (c.moveToNext()) ids.add(c.getLong(0)) }
            ?: throw IllegalStateException("no cursor for the event's rows")
        return ids
    }

    /**
     * Rows [ids], which an answer of the user's sends, freed of the Local to Remote [record]: the stamps of those still as it
     * stamped them ([stillPrepared]) come off in one batch, as the sync adapter of [account] (ResyncFingerprint.unstampOps).
     * The answer is the user's own, given after the press, so the event goes up as in any sync, with its emails, also while
     * the record stays open for another reason (a row Proton keeps refusing, failed runs). Kept, the stamps sent it as the
     * re-sync's, with no email. For "Keep mine" ([keepMineRows]; 2.2.10, round 9), and for the preparation itself, right after
     * its stamps, for the rows answered about while it ran (FullResyncHold.takeReleased, review finding R9CAL-REV-5). Returns
     * how many came off; none for any other record, with no read. Throws when the rows cannot be read or written.
     */
    fun release(provider: ContentProviderClient, account: Account, record: FullResyncRecord.Record, ids: Collection<Long>): Int {
        val released = stillPrepared(provider, record, ids)
        if (released.isNotEmpty()) provider.applyBatch(ResyncFingerprint.unstampOps(account, released))
        return released.size
    }

    /**
     * Rows [ids], whose pending edit the user dropped ("Keep Proton's" on a collision prompt) while the Local to Remote
     * preparation of [record] ran, right after that preparation marked every event (FullResyncHold.takeDropped; 2.2.10, with
     * review finding R9CAL-REV-5): DIRTY = 0 again, as the sync adapter of [account], so the next download writes Proton's
     * version, as the answer said. Marked, the dropped edit was a collision again and the user was asked a second time. Only
     * rows still as stamped ([stillPrepared]: an edit made since the answer keeps its mark) and live. Returns how many. Throws
     * when the rows cannot be read or written.
     */
    fun unmark(provider: ContentProviderClient, account: Account, record: FullResyncRecord.Record, ids: Collection<Long>): Int {
        var cleared = 0
        for (chunk in stillPrepared(provider, record, ids).chunked(CHUNK)) {
            cleared += provider.update(
                SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account),
                ContentValues().apply { put(CalendarContract.Events.DIRTY, 0) },
                "${CalendarContract.Events._ID} IN (${chunk.joinToString(",") { "?" }}) AND ${CalendarContract.Events.DELETED} = 0",
                chunk.map { it.toString() }.toTypedArray()
            )
        }
        return cleared
    }

    /**
     * The row ids an insert batch's answers name, from the last segment of each answer's uri (as ContentUris.parseId reads
     * it, [lastSegments]); an answer without a row id is left out.
     */
    fun insertedIds(lastSegments: List<String?>): List<Long> =
        lastSegments.mapNotNull { segment -> segment?.toLongOrNull()?.takeIf { it > 0 } }

    /** What [stampInserted] did: how many rows took the stamp, and how many of them the phone had marked as changed. */
    data class Stamped(val stamped: Int, val dirty: Int)

    /**
     * The cancelled-date rows the download has just inserted ([inserted], that batch's answers) for a series still as the
     * Local to Remote full re-sync [recordId] prepared it, stamped for that re-sync (2.2.10, finding F2 of the B-092
     * review); only those rows, which hold Proton's own dates, never another cancelled row of the series. With how many of
     * them the phone marked as changed, which measures whether a provider marks the rows the sync adapter inserts. Throws
     * when a read or a write fails.
     */
    fun stampInserted(provider: ContentProviderClient, account: Account, inserted: Array<ContentProviderResult>, recordId: String): Stamped {
        val ids = insertedIds(inserted.map { it.uri?.lastPathSegment })
        if (ids.isEmpty()) return Stamped(0, 0)
        val stamped = ResyncFingerprint.stampRows(provider, account, ids, recordId)
        var dirty = 0
        provider.query(
            CalendarContract.Events.CONTENT_URI,
            arrayOf(CalendarContract.Events._ID),
            "${CalendarContract.Events._ID} IN (${ids.joinToString(",") { "?" }}) AND ${CalendarContract.Events.DIRTY} = 1",
            ids.map { it.toString() }.toTypedArray(),
            null
        )?.use { c -> dirty = c.count }
        return Stamped(stamped, dirty)
    }
}
