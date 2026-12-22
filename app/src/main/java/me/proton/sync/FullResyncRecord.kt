package me.proton.sync

import android.content.SharedPreferences
import me.proton.sync.calendar.LocalEventOrigin
import java.security.SecureRandom

/**
 * What a full re-sync prepared, stored per account and sync type until the job is done (B-092, 2.2.10: the approved B-092
 * design, 2026-12-19).
 *
 * Through 2.2.9 a full re-sync's rules (Local to Remote sends no invitation, update or cancellation emails; Remote to
 * Local clears the marks the phone's provider puts on freshly downloaded entries instead of uploading them) travelled
 * only with the force flag of the one sync request its preparation posted. When that run failed or was lost (a human
 * verification, an expired session, no network, the app's process ended), the first ordinary sync finished the job
 * without them, and Android's late retry of the forced request applied them to changes made afterwards. 2.2.4 tried a
 * stored marker twice and removed it: it turned a whole later run into the forced one and never expired.
 *
 * Since 2.2.10 the preparation writes this record (with commit(), before it changes anything), and every sync of the
 * type that follows, whoever started it, applies the re-sync's rules entry by entry to what is still exactly as prepared
 * ([FullResyncRules]); anything created or changed after the press syncs as in any sync. The record ends after the first
 * clean run of its type that started once the preparation had finished ([endAfterCleanRun], by id, so a run under an
 * older record never ends a newer one), a Local to Remote one only once no row it prepared that the run's upload took is
 * still waiting to go up as its own (a row held for the user's answer does not keep it), after [LIFETIME_MS] at the
 * latest ([lookup]; [CLOCK_SLACK_MS] more at most when
 * the clock was set back), when a newer re-sync of the type replaces it ([open]), or with the account: its key is in
 * SyncPreferences.ACCOUNT_SCOPED_PREFIXES, so a removed account drops it and a rename moves it, and it is never exported
 * (BackupSettings lists no such key).
 *
 * Pure but for the preferences it is handed, so it is tested with FakePrefs; callers log what it reports.
 */
internal object FullResyncRecord {

    const val TYPE_CONTACTS = "contacts"
    const val TYPE_CALENDAR = "calendar"

    /** Seven days (the owner, 2026-12-19): a re-sync not finished by then ends, and later syncs are ordinary ones. */
    const val LIFETIME_MS = 7L * 24 * 60 * 60 * 1000

    /**
     * How far the clock may be set back after the preparation with the record still applying ([live]; 2.2.10, finding F3
     * of the B-092 review): an automatic time correction of a clock that ran fast takes it back to before the press, and
     * without this the record read as expired at its very first sync, which dropped the whole protection (Remote to Local
     * uploaded the downloaded rows the phone marked, Local to Remote mailed the guests). A step back of more than a day
     * still ends it, so a record never applies for more than [LIFETIME_MS] and this much.
     */
    const val CLOCK_SLACK_MS = 24L * 60 * 60 * 1000

    private const val VERSION = "1"
    private val ID = Regex("[0-9a-f]{16}")
    private val FINGERPRINT = Regex("[0-9a-f]{16}")

    /** One linked contact group as the contacts preparation saw it: "<row id>:d" for a deleted one, else "<row id>:<title hash>". */
    private val GROUP_STATE = Regex("[0-9]{1,19}:(d|[0-9a-f]{8})")

    private val lock = Any()
    private val random = SecureRandom()

    /**
     * One re-sync of one type. [direction] is SyncPreferences.FORCED_RESYNC_REMOTE_TO_LOCAL or FORCED_RESYNC_LOCAL_TO_REMOTE;
     * [id] a random one, which the Local to Remote stamps name; [readyAt] null while the preparation runs (a preparation
     * the process lost half way leaves it so: the record then applies until it expires or is replaced); [groups] the
     * contacts Remote to Local preparation's view of the linked phone groups (FullResyncContacts.groupState).
     */
    data class Record(
        val direction: String,
        val id: String,
        val createdAt: Long,
        val readyAt: Long?,
        val expiresAt: Long,
        val groups: Set<String> = emptySet(),
    ) {
        val remoteToLocal: Boolean get() = direction == SyncPreferences.FORCED_RESYNC_REMOTE_TO_LOCAL
        val localToRemote: Boolean get() = direction == SyncPreferences.FORCED_RESYNC_LOCAL_TO_REMOTE

        /** The direction as log lines name it. */
        val directionLabel: String get() = if (remoteToLocal) "Remote to Local" else "Local to Remote"

        /**
         * The linked groups only as a count (2.2.10, B-117): each state carries a short hash of the group's title
         * (FullResyncContacts.groupState), from which a word list guesses a short title back.
         */
        override fun toString(): String =
            "Record(direction=$direction, id=$id, createdAt=$createdAt, readyAt=$readyAt, expiresAt=$expiresAt, " +
                "groups=${groups.size})"
    }

    /** What [open] did: the record written, and the one of the same account and type it replaced, if any. */
    data class Opened(val record: Record, val replaced: Record?)

    /** What [lookup] found: the open record, or none; [expired] is one it removed because its time was up. */
    data class Lookup(val record: Record?, val expired: Record? = null)

    fun newId(): String {
        val bytes = ByteArray(8)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun encode(r: Record): String = listOf(
        VERSION, r.direction, r.id, r.createdAt.toString(), r.readyAt?.toString().orEmpty(), r.expiresAt.toString(),
        r.groups.sorted().joinToString(","),
    ).joinToString("|")

    /** The record [text] holds, or null for none and for anything this version did not write (ignored, never trusted). */
    fun decode(text: String?): Record? {
        if (text == null) return null
        val p = text.split('|')
        if (p.size != 7 || p[0] != VERSION) return null
        val direction = p[1].takeIf {
            it == SyncPreferences.FORCED_RESYNC_REMOTE_TO_LOCAL || it == SyncPreferences.FORCED_RESYNC_LOCAL_TO_REMOTE
        } ?: return null
        val id = p[2].takeIf { ID.matches(it) } ?: return null
        val createdAt = p[3].toLongOrNull() ?: return null
        val readyAt = if (p[4].isEmpty()) null else (p[4].toLongOrNull() ?: return null)
        val expiresAt = p[5].toLongOrNull()?.takeIf { it >= createdAt } ?: return null
        val groups = if (p[6].isEmpty()) emptySet() else p[6].split(',').toSet()
        if (!groups.all { GROUP_STATE.matches(it) }) return null
        return Record(direction, id, createdAt, readyAt, expiresAt, groups)
    }

    /**
     * Whether [r] still applies at [now]: before its expiry, and never for longer than [LIFETIME_MS] and [CLOCK_SLACK_MS]
     * from [now], so a clock set back after the preparation cannot stretch it by more than a day. Unlike a sync pause
     * (SyncUtils.pauseActive), which may end early, a record ended early is the unsafe side, so a small step back keeps it.
     */
    fun live(r: Record, now: Long): Boolean = now < r.expiresAt && r.expiresAt - now <= LIFETIME_MS + CLOCK_SLACK_MS

    /**
     * A new record for [accountName]'s [type], replacing any older one of that type (whose remaining entries then sync as
     * in any sync). Written with commit() under the record's lock, before the preparation changes anything, so a process
     * that dies during the preparation leaves it stored; a write that does not reach the disk puts the old value back and
     * throws, and the preparation stops with its "re-sync failed" message before it changes anything.
     */
    fun open(
        prefs: SharedPreferences,
        accountName: String,
        type: String,
        direction: String,
        now: Long,
        groups: Set<String> = emptySet(),
        id: String = newId(),
    ): Opened = synchronized(lock) {
        val key = SyncPreferences.fullResyncKey(type, accountName)
        val before = prefs.getString(key, null)
        val record = Record(direction, id, now, null, now + LIFETIME_MS, groups)
        if (!prefs.edit().putString(key, encode(record)).commit()) {
            prefs.edit().apply { if (before == null) remove(key) else putString(key, before) }.commit()
            throw IllegalStateException("the full re-sync's record could not be stored")
        }
        Opened(record, decode(before))
    }

    /** The preparation of record [id] has finished: stamped with [now]. False when a newer re-sync replaced it meanwhile. */
    fun markReady(prefs: SharedPreferences, accountName: String, type: String, id: String, now: Long): Boolean =
        synchronized(lock) {
            val key = SyncPreferences.fullResyncKey(type, accountName)
            val r = decode(prefs.getString(key, null))?.takeIf { it.id == id } ?: return false
            prefs.edit().putString(key, encode(r.copy(readyAt = now))).commit()
            true
        }

    /**
     * The open record of [accountName]'s [type] at [now], read where a run decides. One whose time is up is removed here
     * and applies to nothing ([Lookup.expired], for the caller's log line); a value this version cannot read is removed too.
     */
    fun lookup(prefs: SharedPreferences, accountName: String, type: String, now: Long): Lookup = synchronized(lock) {
        val key = SyncPreferences.fullResyncKey(type, accountName)
        val text = prefs.getString(key, null) ?: return Lookup(null)
        val r = decode(text)
        if (r == null) {
            prefs.edit().remove(key).commit()
            return Lookup(null)
        }
        if (!live(r, now)) {
            prefs.edit().remove(key).commit()
            return Lookup(null, expired = r)
        }
        Lookup(r)
    }

    /** The stored record as it is, expired or not, for the debug verb's read-only report. */
    fun peek(prefs: SharedPreferences, accountName: String, type: String): Record? =
        decode(prefs.getString(SyncPreferences.fullResyncKey(type, accountName), null))

    /**
     * What [endAfterCleanRun] did with the record a clean run started under ([record]): ended it, or kept it ([ended] false)
     * because rows its preparation stamped that the run's upload could not send still wait to go up as its own ([left] of
     * them; null when they could not be read).
     */
    data class AfterRun(val record: Record, val ended: Boolean, val left: Int? = 0)

    /**
     * After a clean run of [accountName]'s [type] that started at [runStartedMs] and saw record [seenAtStart] when it
     * started: that record ends when it is still the one stored (by id: a run under an older record never ends a newer
     * one) and its preparation had finished before the run started (a run that started before may apply it, but its
     * download may have missed what the preparation removed after it read). A Local to Remote record also waits for the
     * rows it prepared that the run's upload took and could not send ([preparedLeft]: how many of them still wait to go up
     * as its own, the calendar's FullResyncCalendar.preparedLeft; null when they cannot be read): while one is left, or they
     * cannot be read, it stays (2.2.10, review finding R2-RECORD-END of the round-2 merge). A clean run is no proof they
     * went up: an upload Proton keeps refusing fails only its first three runs (EventUploadRefusals), and an operation
     * rejected inside a 200 fails none before its third rejection gives it up. Ended at such a run, the record left the row
     * to go up later as an ordinary edit, with its emails. Such a row keeps the record, and its no-emails status, until it
     * goes up or the record expires (the owner's choice). A row the upload held back for the user's answer does not keep
     * it (FullResyncRules.preparedLeft; review finding RV-1): the answer is the user's own, and a new event it releases
     * goes up with its invitations (NewEventHoldActions takes its stamps off). [preparedLeft] runs outside the record's
     * lock, since it reads the phone; a record replaced meanwhile is not ended. Returns what it did, or null when the run
     * may end nothing.
     */
    fun endAfterCleanRun(
        prefs: SharedPreferences,
        accountName: String,
        type: String,
        seenAtStart: String?,
        runStartedMs: Long,
        preparedLeft: (Record) -> Int? = { 0 },
    ): AfterRun? {
        if (seenAtStart == null) return null
        val key = SyncPreferences.fullResyncKey(type, accountName)
        val r = synchronized(lock) {
            decode(prefs.getString(key, null))
                ?.takeIf { it.id == seenAtStart && it.readyAt != null && it.readyAt <= runStartedMs }
        } ?: return null
        if (r.localToRemote) {
            val left = preparedLeft(r)
            if (left != 0) return AfterRun(r, ended = false, left = left)
        }
        synchronized(lock) {
            if (decode(prefs.getString(key, null))?.id != seenAtStart) return null
            prefs.edit().remove(key).commit()
            return AfterRun(r, ended = true)
        }
    }

    /**
     * Record [id] removed, when it is still the one stored: a preparation that failed before it changed anything leaves
     * no rules behind. Returns whether it went.
     */
    fun discard(prefs: SharedPreferences, accountName: String, type: String, id: String): Boolean = synchronized(lock) {
        val key = SyncPreferences.fullResyncKey(type, accountName)
        if (decode(prefs.getString(key, null))?.id != id) return false
        prefs.edit().remove(key).commit()
        true
    }

    /** The debug verb's clear: whatever is stored for [accountName]'s [type] goes. Returns the record that went, if any. */
    fun clear(prefs: SharedPreferences, accountName: String, type: String): Record? = synchronized(lock) {
        val key = SyncPreferences.fullResyncKey(type, accountName)
        val r = decode(prefs.getString(key, null))
        prefs.edit().remove(key).commit()
        r
    }

    /**
     * The debug verb's fixture for the expiry test: every time of the stored record moved [hours] into the past, as if the
     * preparation had run that long ago. Returns the moved record, or null when none is stored.
     */
    fun age(prefs: SharedPreferences, accountName: String, type: String, hours: Long): Record? = synchronized(lock) {
        val key = SyncPreferences.fullResyncKey(type, accountName)
        val r = decode(prefs.getString(key, null)) ?: return null
        val by = hours * 60 * 60 * 1000
        val moved = r.copy(createdAt = r.createdAt - by, readyAt = r.readyAt?.minus(by), expiresAt = r.expiresAt - by)
        prefs.edit().putString(key, encode(moved)).commit()
        moved
    }

    // ---- The Local to Remote stamps ----

    /**
     * The stamp a Local to Remote preparation writes into each event row (Events.SYNC_DATA10, a sync-adapter column this
     * app used for nothing else, which calendar apps cannot write and which survives their edits): the record's id and
     * the row's fingerprint (calendar.ResyncFingerprint) as prepared.
     */
    fun stamp(recordId: String, fingerprint: String): String = "$recordId:$fingerprint"

    /** The record id and fingerprint [text] holds, or null for no stamp and for anything this version did not write. */
    fun stampOf(text: String?): Pair<String, String>? {
        if (text == null) return null
        val p = text.split(':')
        if (p.size != 2 || !ID.matches(p[0]) || !FINGERPRINT.matches(p[1])) return null
        return p[0] to p[1]
    }
}

/**
 * The full re-sync's rules entry by entry (B-092, 2.2.10): which entries a run treats as the re-sync's, from the record
 * open at that point ([FullResyncRecord]) and what each entry is now. Pure, so every decision is tested without a device.
 */
internal object FullResyncRules {

    /**
     * Local to Remote: whether one dirty event goes up as the re-sync's, with no emails for it: only while [record] is an
     * open Local to Remote record, its [stamp] names that record, and its fingerprint now ([fingerprint],
     * calendar.ResyncFingerprint) is the one stamped, so the row is still exactly as prepared (or as the download rewrote
     * it, which stamps it again). A row created, edited or deleted after the press, a row an older record stamped, any row
     * once the record has ended or expired, and any row under a Remote to Local record go up as in any sync, emails
     * included. An unreadable fingerprint is a change.
     */
    fun uploadsAsResync(record: FullResyncRecord.Record?, stamp: String?, fingerprint: String?): Boolean {
        if (record == null || !record.localToRemote || fingerprint == null) return false
        val (id, stamped) = FullResyncRecord.stampOf(stamp) ?: return false
        return id == record.id && stamped == fingerprint
    }

    /**
     * One row of an upload for [resyncUploads]: [asResync] is [uploadsAsResync] for it; [cancelled] a cancelled occurrence
     * (an exception row with STATUS_CANCELED, which goes up as its parent's EXDATE set); [deleted] a tombstone.
     */
    data class UploadRow(
        val id: Long,
        val originalId: Long?,
        val cancelled: Boolean,
        val deleted: Boolean,
        val asResync: Boolean,
    )

    /**
     * The rows of an upload that go up as the re-sync's. A series and its cancelled occurrences go up together, as one
     * update of the series carrying every cancelled date (CalendarSyncAdapter.uploadModifiedRow, collectCancelledExdates),
     * and whichever of them runs first decides that update's emails; so they go up as the re-sync's only when all of their
     * rows in this upload do. An occurrence cancelled after the press then gets its update email, also when a prepared
     * occurrence of the same series is uploaded first. A changed single occurrence and a deletion go up on their own.
     * Proton's own cancelled single edit stays counted with its series (2.2.10, B-119 and its review): one a calendar app
     * cancelled on this phone goes up with its series' update before the edit is deleted (calendar.CancelledSingleEdits),
     * asked for by its row, and one as Proton has it is settled with nothing sent, its date no part of the set
     * (calendar.CancelledExdates).
     */
    fun resyncUploads(rows: List<UploadRow>): Set<Long> {
        fun series(r: UploadRow): Long? = seriesOf(r.id, r.originalId, r.cancelled, r.deleted)
        val ordinary = rows.filter { !it.asResync }.mapNotNullTo(HashSet()) { series(it) }
        return rows.filter { r -> r.asResync && series(r)?.let { it !in ordinary } != false }.mapTo(HashSet()) { it.id }
    }

    /**
     * The series whose one update carries row [id] ([resyncUploads], [stillResync]): the row itself for a series or a
     * single event ([originalId] null), its series for a cancelled occurrence ([cancelled]); null for a deletion
     * ([deleted]) and a changed single occurrence, which go up on their own.
     */
    fun seriesOf(id: Long, originalId: Long?, cancelled: Boolean, deleted: Boolean): Long? = when {
        deleted -> null
        originalId == null -> id
        cancelled -> originalId
        else -> null
    }

    /** One row as it is right before an upload ([stillResync]): its stamp and its fingerprint now (null when unreadable). */
    data class RowNow(val id: Long, val stamp: String?, val fingerprint: String?)

    /**
     * Right before one row goes up (2.2.10, finding F1 of the B-092 review): whether it still goes up as the re-sync's.
     * [resyncUploads] decides for every row when the upload starts, and an upload of a big calendar, three rows at a time,
     * takes minutes, while each row is read again only when its turn comes: a prepared event the user changed in between
     * went up with the change and no emails, and its guests never heard of it. So the row goes up as the re-sync's only
     * when the start decided so ([decided]) and every row its upload carries is still as stamped now ([now]: row [rowId]
     * itself and, for an update of a series, the series and its pending cancelled occurrences, CalendarSyncAdapter's
     * EXDATE set). A row gone meanwhile, an occurrence cancelled meanwhile (no stamp) and any change make it ordinary.
     */
    fun stillResync(record: FullResyncRecord.Record?, decided: Boolean, rowId: Long, now: List<RowNow>): Boolean =
        decided && now.any { it.id == rowId } && now.all { uploadsAsResync(record, it.stamp, it.fingerprint) }

    /**
     * Of the rows still waiting to go up after a clean run ([now]: the account's dirty and deleted event rows, each with its
     * stamp and its fingerprint now), how many the Local to Remote [record] prepared that the run's upload took and could
     * not send ([took]: the rows it took, null when it read none, which counts every row), and that would still go up as
     * its own ([uploadsAsResync]); while one is left the run does not end the record (FullResyncRecord.endAfterCleanRun;
     * 2.2.10, review findings R2-RECORD-END and RV-1 of the round-2 merge). A row changed, created or deleted since the
     * press goes up as in any sync whether the record is open or not, so it keeps nothing. Nor does a row the upload held
     * back for the user's answer (a collision, a new event in a shared calendar, waiting or kept, an event Proton deleted
     * that the deletion rules keep on the phone): the answer is the user's own, given after the press, and a kept new event
     * never goes up at all, so such a row kept the record, and its no-emails status, for up to seven days. Under a record
     * of the other direction, none.
     */
    fun preparedLeft(record: FullResyncRecord.Record, now: List<RowNow>, took: Set<Long>?): Int =
        if (!record.localToRemote) 0
        else now.count { (took == null || it.id in took) && uploadsAsResync(record, it.stamp, it.fingerprint) }

    /**
     * One dirty event a Remote to Local settle looks at. [protonId]: it carries Proton's id (_SYNC_ID or ORIGINAL_SYNC_ID),
     * which every row the download writes does and a row made on the phone never has; [mutators] the provider's MUTATORS
     * (LocalEventOrigin); [mapped] whether the event has a mapping, [baseline] that mapping's shared fingerprint (what the
     * download wrote, EventConflictGuard) and [current] the row's own now (null when unreadable).
     */
    data class DownloadedRow(
        val id: Long,
        val deleted: Boolean,
        val protonId: Boolean,
        val mutators: String?,
        val mapped: Boolean,
        val baseline: String?,
        val current: String?,
    ) {
        /** The writers only as recorded or not (2.2.10, B-117): a line names an app only with Verbose logging (LogNames). */
        override fun toString(): String =
            "DownloadedRow(id=$id, deleted=$deleted, protonId=$protonId, mutators=${SecretFields.shown(mutators)}, " +
                "mapped=$mapped, baseline=$baseline, current=$current)"
    }

    /**
     * Remote to Local, calendar: whether a dirty row's mark is cleared instead of uploading it, because only the phone's
     * provider marked it after the download wrote it. Only a live row carrying a Proton id that shows no change by the user:
     * no app but this one ([ownPackage]) in MUTATORS (the provider empties it when the download writes a row clean, and
     * stamps the package of any app that edits the event, its reminders or its guests), and, when it has a mapping, its
     * shared fields as the download recorded them. Where the provider gives no MUTATORS ([mutatorsReadable] false), only a
     * row that became dirty during this run ([dirtyAtStart], null when not known: nothing is settled), as the forced run
     * did through 2.2.9. A tombstone, a row made on the phone, a row another app wrote, one whose shared fields changed and
     * a mapped one without a baseline are kept: they go up as in any sync.
     */
    fun settlesDownloadedEvent(
        row: DownloadedRow,
        ownPackage: String,
        mutatorsReadable: Boolean,
        dirtyAtStart: Set<Long>?,
    ): Boolean {
        if (row.deleted || !row.protonId) return false
        val untouched = if (mutatorsReadable) {
            LocalEventOrigin.entries(row.mutators).all { it == ownPackage }
        } else {
            dirtyAtStart != null && row.id !in dirtyAtStart
        }
        if (!untouched) return false
        return !row.mapped || (row.baseline != null && row.current != null && row.baseline == row.current)
    }

    /**
     * Remote to Local, contacts: the dirty contacts ([dirtyNow]) whose mark is cleared instead of uploading them: only
     * those this run's download wrote ([written]) that were not dirty when the run started ([dirtyAtStart]). Contacts
     * carry no MUTATORS, so nothing else is known to be untouched: a contact created on the phone during the run (which the
     * next sync's orphan sweep deleted once its mark was cleared, up to 2.2.9), an edit to a contact an earlier run wrote,
     * and a contact made on the phone keep their marks and go up as in any sync. So does one of these the user edited since
     * its download, which only its rows tell (contacts.FullResyncContacts.settle, R10-REV-2).
     */
    fun settledContacts(dirtyNow: Collection<Long>, written: Set<Long>, dirtyAtStart: Set<Long>): List<Long> =
        dirtyNow.filter { it in written && it !in dirtyAtStart }

    /**
     * Whether a run that Android starts again counts as a full re-sync's (SyncScheduling.staleManualRun, and the soft error
     * of a verification or a refused session, SyncUtils.savePostSyncResult): it carries the force flag ([forceFlag]) and
     * a record of its type is open ([recordOpen]). A late retry of a re-sync whose job is done follows the rules of any
     * retry, and fails like any run.
     */
    fun countsAsForced(forceFlag: Boolean, recordOpen: Boolean): Boolean = forceFlag && recordOpen
}
