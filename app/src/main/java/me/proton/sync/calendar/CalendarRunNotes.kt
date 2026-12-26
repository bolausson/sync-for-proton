package me.proton.sync.calendar

import android.accounts.Account
import android.content.ContentProviderClient
import android.content.ContentProviderOperation
import android.provider.CalendarContract
import me.proton.sync.SyncUtils
import java.util.concurrent.ConcurrentHashMap

/**
 * What one calendar sync keeps for its own later steps (2.2.10, round 11): the edits the user makes on the phone while it
 * runs, and which events its download found to be the ones the phone has.
 *
 * A sync takes seconds, minutes on a large calendar, and the user may edit an event at any point of it. Through round 10 such
 * an edit was lost, silently, wherever the sync worked on that event from a look it had taken before:
 *  - its upload ran: EventAsRead;
 *  - its download was on the way: the calendar's edited rows were read once, before its events were applied, so an event
 *    edited after that was written over by Proton's version, its DIRTY flag cleared. The write looks at the row again now, in
 *    the same batch ([noEditOf]), and leaves an edited one alone ([edited]; [RowEditedMeanwhile]): neither its mapping nor
 *    its calendar's cursor moves, so the next sync finds the event changed on both sides and asks, or merges, as for any;
 *  - Proton had a newer version of it that this sync did not bring to the phone (its download failed, or the user's edit
 *    came first, as above): the upload sent the edit over Proton's change without a question, since it builds on what the
 *    mapping remembers of Proton's copy. An update goes up on that only for an event this run found current ([isCurrent]);
 *    for any other it reads Proton's copy first (UpdateCache), and one that meets a newer version there is settled in this run
 *    (UpdateCache.meets), also where the phone cannot take that version ([givenUp]).
 * And the sync that is to send such an edit was never asked for when Android had started this one for an earlier edit:
 * Android asks for its upload sync with the same extras each time, and drops a request that equals the sync running
 * (SyncManager.scheduleSyncOperationH: "Duplicate sync is already running"). So a run that leaves an edit asks for that sync
 * itself ([leavesEdit], SyncScheduling.requestSyncForEditDuringRun). So does a run, whatever started it, that leaves a change
 * only another one's download lets go up ([awaitsDownload], SyncScheduling.requestFollowUpSync).
 *
 * The adapter holds one at a time (CalendarSyncAdapter.runNotes), from the start of a run to its end. Its calendars download
 * in parallel, its events upload three at a time. Pure but for [noEditOf] and [pendingRows].
 */
internal class CalendarRunNotes(
    /** When the run began, before its keys were looked at. */
    val startedMs: Long = 0L
) {

    /**
     * What only the user can put right, the first of it (KeyAttention, 2.2.12): the account shows it as it shows a failure, while for Android the run
     * went well. As a failed one it would have made Android wait up to an hour with every change of the account's other calendars, and try again for good.
     */
    @Volatile
    var attention: String? = null
        private set

    private val setAside: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The user has to look at [reason]; with a [calendarId], that calendar is left alone in this run ([isSetAside]). */
    @Synchronized
    fun needsAttention(reason: String, calendarId: String? = null) {
        if (attention == null) attention = reason
        if (calendarId != null) setAside += calendarId
    }

    /** The events mapped before this run's download, for the share of a calendar that vanished (BulkDeletionGuard.shareOf). */
    @Volatile
    var mappedBefore: Set<String>? = null

    /** A calendar's key was refused: the account's keys are read again at the next sync. */
    @Volatile
    var keysInDoubt = false

    private val keysReadAgain = java.util.concurrent.atomic.AtomicBoolean()

    /** Whether this run may read the account's keys again for a refused calendar key: once, however many calendars are. */
    fun mayReadKeysAgain(): Boolean = keysReadAgain.compareAndSet(false, true)

    /** Whether calendar [calendarId] is left alone for a reason only the user can end ([needsAttention]). */
    fun isSetAside(calendarId: String): Boolean = calendarId in setAside

    /** What this run's download learnt of one calendar. */
    private class Look(
        /** The events its listing covered: null for every event of the calendar, else those of a Custom range's window. */
        val covered: Set<String>?,
        /** Proton's whole list of the calendar's events, null when this run has none. */
        val onProton: Set<String>?,
        /** The events it fetched, or tried to, whose version is not on the phone yet. */
        val open: MutableSet<String>,
        /** The events whose newest version the download gave up on ([gaveUp]). */
        val givenUp: MutableSet<String>,
        /** The calendar took its unchanged-skip ([unchanged]): what is known of it is from its last complete download. */
        val skipped: Boolean
    ) {
        /** The unchanged events the phone refused a write of ([unsettled]). */
        val unsettled: MutableSet<String> = ConcurrentHashMap.newKeySet()
    }

    private val looks = ConcurrentHashMap<String, Look>()

    /** The rows edited on the phone while this run worked on them: it neither sent nor overwrote that edit. */
    private val edited: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    /** The rows with unsent changes the upload found when it started, each with whether it was deleted; null before it looked. */
    @Volatile
    private var uploadFound: Map<Long, Boolean>? = null

    /** The rows the download wrote Proton's version into and marked clean, whose mapping is about to be recorded ([written]). */
    private val written: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    /** Whether a change waits for the next sync's download ([awaitsDownload]). */
    @Volatile
    var downloadAwaited = false
        private set

    /** By row, what the upload read of the event it took up last ([sending]). */
    private val readForUpload = ConcurrentHashMap<Long, EventAsRead>()

    /** The rows whose upload this run settled, their mark gone ([settled]). */
    private val settledRows: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    /** By series row, what an update that also carried dates of its cancelled occurrences was built from ([sent]). */
    private val sentSeries = ConcurrentHashMap<Long, EventAsRead>()

    /** By row, the new events sent to Proton without an answer that this run could not ask Proton for ([awaitCreate]). */
    private val awaitedCreates = ConcurrentHashMap<Long, SentCreate.Record>()

    /**
     * Calendar [calendarId] was listed: [covered] and [onProton] as [Look] has them, [fetched] the events whose newest
     * version this run fetched or could not fetch, each of them current only once it is [taken].
     */
    fun listed(calendarId: String, covered: Set<String>?, onProton: Set<String>?, fetched: Collection<String>) {
        looks[calendarId] = Look(covered?.let { it + fetched }, onProton, open = concurrent(fetched), givenUp = concurrent(), skipped = false)
    }

    /**
     * Calendar [calendarId] took its unchanged-skip, every event of it as its last complete download left it, but for the
     * ones that download gave up on ([givenUp], EventDownloadFailures). Not [whole]: of a large calendar in a Custom range that
     * download went through the range's events alone, and which those were is not known, so none counts as current.
     */
    fun unchanged(calendarId: String, givenUp: Set<String>, whole: Boolean) {
        looks[calendarId] = Look(if (whole) null else givenUp, onProton = null, open = concurrent(givenUp), givenUp = concurrent(givenUp), skipped = true)
    }

    private fun concurrent(ids: Collection<String> = emptySet()): MutableSet<String> =
        ConcurrentHashMap.newKeySet<String>().apply { addAll(ids) }

    /**
     * The download gives event [eventId] of calendar [calendarId] up: its newest version could not be fetched or written at
     * more syncs than one event fails (EventDownloadFailures), or no key of the account opens it.
     */
    fun gaveUp(calendarId: String, eventId: String) {
        looks[calendarId]?.givenUp?.add(eventId)
    }

    /** Event [eventId] of calendar [calendarId] is on the phone as Proton has it: written, or not changed since. */
    fun taken(calendarId: String, eventId: String) {
        looks[calendarId]?.open?.remove(eventId)
    }

    /**
     * The phone refused what an unchanged event [eventId] of calendar [calendarId] still needed (new default reminders, a colour, the
     * record of its guests): the next run looks at it again (2.3.4). Its text is Proton's all the same ([isCurrent]).
     */
    fun unsettled(calendarId: String, eventId: String) {
        looks[calendarId]?.unsettled?.add(eventId)
    }

    /** Whether [unsettled] was said of event [eventId] of calendar [calendarId] in this run. */
    fun isUnsettled(calendarId: String, eventId: String): Boolean = looks[calendarId]?.unsettled?.contains(eventId) == true

    /**
     * The events of the calendar this run fetched, or tried to, that are not on the phone as Proton has them, the ones it gave up
     * on included, for the next run to fetch (CalendarChanges, 2.3.4, B-146); null when it listed none of the calendar.
     */
    fun notBrought(calendarId: String): Set<String>? = looks[calendarId]?.takeIf { !it.skipped }?.let { it.open + it.givenUp + it.unsettled }

    /**
     * Whether the phone's record of event [eventId] is Proton's version as far as this run knows: it came down, or its
     * calendar's listing covered it and it had not changed. Not one whose newer version did not get here, nor any of a
     * calendar this run could not list, nor one outside a Custom range, which no listing covers. One Proton no longer has
     * is the deletion rules' business: nothing newer of it is there to be lost.
     */
    fun isCurrent(calendarId: String, eventId: String): Boolean {
        val look = looks[calendarId] ?: return false
        if (eventId in look.open) return false
        return look.covered == null || eventId in look.covered || (look.onProton != null && eventId !in look.onProton)
    }

    /**
     * Whether the phone cannot take event [eventId]'s newest version ([gaveUp]), so that another download ends as the last one
     * did: the upload that meets that version drops no cursor for one, and does not wait for it (UpdateCache.meets; review
     * finding R11-REV-3: it did at every sync, and each downloaded the whole calendar). In a calendar that took its
     * unchanged-skip an event [marked] to be downloaded again (EventRetimePlanner.RETIME_TAG) is one too: every mark but the one
     * of an event that did not decrypt drops the calendar's cursor. False for an event no download looked at.
     */
    fun givenUp(calendarId: String, eventId: String, marked: Boolean): Boolean {
        val look = looks[calendarId] ?: return false
        return eventId in look.givenUp || (look.skipped && marked)
    }

    /**
     * What this run's whole list of calendar [calendarId] says of event [eventId]: whether Proton has it. Null when the run has no
     * such list: the calendar took its unchanged-skip, could not be listed, or was listed by a Custom range's window alone.
     */
    fun onProton(calendarId: String, eventId: String): Boolean? = looks[calendarId]?.onProton?.let { eventId in it }

    /** A change made on the phone waits for a version of its event that the next sync's download brings (UpdateCache.NewerCopy.WAIT). */
    fun awaitsDownload() {
        downloadAwaited = true
    }

    /** Row [rowId] turned out edited on the phone since this run last looked at it; the edit waits for the next sync. */
    fun edited(rowId: Long) {
        edited += rowId
    }

    /** Whether row [rowId] was edited on the phone while this run worked on it ([edited]). */
    fun editedMeanwhile(rowId: Long): Boolean = rowId in edited

    /** The upload starts, with [rows] changed on the phone, by row, and whether each is deleted. */
    fun uploading(rows: Map<Long, Boolean>) {
        uploadFound = HashMap(rows)
    }

    /** The upload takes row [rowId], whose event it has just read ([read]). */
    fun sending(rowId: Long, read: EventAsRead) {
        readForUpload[rowId] = read
    }

    /**
     * The upload of row [rowId] is settled, its mark gone: a mark it has at the end of the run is of an edit made since, while
     * the run still worked on other events and their emails ([leavesEdit]; review finding R11-REV-5).
     */
    fun settled(rowId: Long) {
        settledRows += rowId
        readForUpload.remove(rowId)
    }

    /**
     * Whether one of the rows [pending] when the run is over (changed on the phone, by row, and whether it is deleted) holds
     * an edit it has not dealt with: made while it worked on that row ([edited]), after its upload had looked, or once that row's
     * own upload was settled ([settled]), a deletion since then, or, for one it tried to send ([sending]) and that did not go
     * through (Proton refused it), anything it holds now that it did not then ([changed] reads the event again). Everything
     * else that is pending then was left so on purpose: a question waiting for its answer, an edit Proton refused; or it waits for
     * another sync's download, which the run asks for by a rule of its own ([downloadAwaited]).
     */
    fun leavesEdit(pending: Map<Long, Boolean>, changed: (Long, EventAsRead) -> Boolean): Boolean {
        val found = uploadFound
        return pending.any { (id, deleted) ->
            id in edited || id in settledRows || (found != null && (found[id] == null || (deleted && found[id] == false)))
        } || pending.keys.any { id -> readForUpload[id]?.let { changed(id, it) } == true }
    }

    /** The download wrote Proton's version into row [rowId] and marked it clean: an edit found on it from now on is newer. */
    fun written(rowId: Long) {
        written += rowId
    }

    /** Whether [written] kept row [rowId], once. */
    fun takeWritten(rowId: Long): Boolean = written.remove(rowId)

    /**
     * The update of series row [rowId], or its create (review finding R13-CAL-2), went up from [read] with dates of its
     * cancelled occurrences besides ([takeSent]).
     */
    fun sent(rowId: Long, read: EventAsRead) {
        sentSeries[rowId] = read
    }

    /** What [sent] kept for series row [rowId], once. */
    fun takeSent(rowId: Long): EventAsRead? = sentSeries.remove(rowId)

    /**
     * Whether Proton has the new event of row [rowId], sent before without an answer ([record], SentCreate; round 12), could not
     * be asked: this run neither sends it again ([awaitsCreate]) nor brings down what may be it ([mayBeAwaited]).
     */
    fun awaitCreate(rowId: Long, record: SentCreate.Record) {
        awaitedCreates[rowId] = record
    }

    /** Whether row [rowId] is one of those ([awaitCreate]). */
    fun awaitsCreate(rowId: Long): Boolean = awaitedCreates.containsKey(rowId)

    /**
     * Whether an event of Proton's the phone has no record of, in calendar [calendarId] and with [uid], may be the one of such a
     * row ([awaitCreate]); [recurrenceId] reads its RECURRENCE-ID line, only for one of the same UID.
     */
    fun mayBeAwaited(calendarId: String, uid: String, recurrenceId: () -> String?): Boolean =
        awaitedCreates.values.any { it.calendarId == calendarId && it.uid == uid && SentCreate.isOf(it, uid, recurrenceId()) }

    companion object {
        private const val PENDING = "(${CalendarContract.Events.DIRTY} = 1 OR ${CalendarContract.Events.DELETED} = 1)"

        /**
         * The first operation of the download's batch over row [rowId], which it takes for one without unsent changes: that
         * the phone holds none. It fails the whole batch when it does, so nothing is written over an edit saved after the
         * calendar's rows were read: the calendar provider runs a batch in one transaction (AOSP's SQLiteContentProvider
         * .applyBatch, "beginTransactionWithListener" to "endTransaction", no operation yielding unless it says so), and a
         * provider that would not still runs its operations in order, this one first. As the sync adapter of [account]: the
         * provider tells by a batch's first operation whether its changes are to be synced to the network, and would ask for
         * an upload sync after every event the download writes. Positive evidence only, so a row that is gone, or a flag
         * never set, passes as it did.
         */
        fun noEditOf(account: Account, rowId: Long): ContentProviderOperation =
            ContentProviderOperation.newAssertQuery(SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account))
                .withSelection("${CalendarContract.Events._ID} = ? AND $PENDING", arrayOf(rowId.toString()))
                .withExpectedCount(0)
                .build()

        /** Whether row [rowId] is changed or deleted on the phone, unsent; null when it cannot be read. */
        fun holdsEdit(provider: ContentProviderClient, rowId: Long): Boolean? = try {
            provider.query(
                CalendarContract.Events.CONTENT_URI, arrayOf(CalendarContract.Events._ID),
                "${CalendarContract.Events._ID} = ? AND $PENDING", arrayOf(rowId.toString()), null
            )?.use { it.count > 0 }
        } catch (e: Exception) {
            null
        }

        /**
         * The rows of the account's calendars changed on the phone, by row, and whether each is deleted, for [leavesEdit].
         * Throws when they cannot be read.
         */
        fun pendingRows(provider: ContentProviderClient, account: Account): Map<Long, Boolean> {
            val calIds = FullResyncCalendar.calendarIds(provider, account)
            val rows = HashMap<Long, Boolean>()
            if (calIds.isEmpty()) return rows
            val cursor = provider.query(
                CalendarContract.Events.CONTENT_URI, arrayOf(CalendarContract.Events._ID, CalendarContract.Events.DELETED),
                "$PENDING AND ${CalendarContract.Events.CALENDAR_ID} IN (${calIds.joinToString(",") { "?" }})",
                calIds.map { it.toString() }.toTypedArray(), null
            ) ?: throw IllegalStateException("no cursor for the changed rows")
            cursor.use { c -> while (c.moveToNext()) rows[c.getLong(0)] = !c.isNull(1) && c.getInt(1) != 0 }
            return rows
        }
    }
}

/**
 * The download found row [rowId] edited (or deleted) on the phone as it came to write Proton's version of its event over it
 * (2.2.10, round 11): nothing was written ([CalendarRunNotes]). No failure of the event: CalendarSyncAdapter.noteEventFailure
 * leaves it to the next sync.
 */
internal class RowEditedMeanwhile(val rowId: Long) : Exception("row $rowId was edited on the phone")
