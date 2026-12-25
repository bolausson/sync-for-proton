package me.proton.sync.calendar

import android.accounts.Account
import android.content.ContentProviderClient
import android.content.Context
import android.content.SharedPreferences
import android.provider.CalendarContract
import androidx.preference.PreferenceManager
import me.proton.sync.RemoteDeletionGuard
import me.proton.sync.SyncLog
import me.proton.sync.SyncPreferences
import me.proton.sync.api.models.CalendarEventDetail
import me.proton.sync.api.models.CalendarInfo
import me.proton.sync.db.daos.CalendarEventSyncDao
import me.proton.sync.db.daos.CalendarSyncDao
import me.proton.sync.db.entities.CalendarEventSyncEntity
import me.proton.sync.db.entities.CalendarSyncEntity
import net.fortuna.ical4j.model.component.VEvent
import java.io.IOException

/**
 * The first calendar syncs after the user started over (recovery.StartOver, 2.2.10): the sync database is empty, and the
 * phone's rows still carry the Proton ids they had (_SYNC_ID).
 *
 * First each of the phone's calendars is told by the events in it which of Proton's it is ([linkCalendars]). By their names
 * alone, which is what the sync goes by without mappings (CalendarRowClaims), a calendar renamed on Proton since would come
 * down once more beside its old one, and two of the same name could change places ("My calendar" is everyone's own, and
 * one shared with the user can be called that too): what was changed in one and not sent yet would go up into the other.
 *
 * Then, before a calendar's events are compared with Proton's, each of its rows gets its mapping back ([link]), with the
 * time stamp of a row the repair reset (RepairHold.RESET_STAMP), so that the sync goes on from there as in any other run:
 *  - A row as Proton had it: the download applies Proton's copy to it, in place. The download finds a plain event's row by
 *    its id anyway (findLocalEventBySyncId), but not a single edit of a series, which it would write a second time beside
 *    its row.
 *  - A row changed on this phone and not on Proton yet: without its mapping the download would write Proton's copy over the
 *    change, or the upload would send it as a second event. With it the change waits until the event was read from Proton
 *    once (RepairHold.waitsForDownload), wherever it lies, and [known] then says what of it is the user's: where Proton's
 *    copy is older than the last clean sync, less [MARGIN_MS], that copy is what the phone had, and the change goes up as it
 *    would have, with an email to the guests only for what they can see of it. Where it is newer, or that time is not
 *    known, the collision guard asks, unless the two are the same. It asks too for an event a question was open about, and
 *    for one whose downloads failed: the phone may not have had Proton's copy then.
 *  - A row deleted on this phone and not on Proton yet: its deletion goes up, the user's own, as it would have. So does an
 *    edited occurrence a calendar app cancelled: a copy of Proton's without STATUS is a confirmed one
 *    (CalendarMapper.sharedValueAsWritten, review finding R13-CAL-3), not Proton's own cancelled single edit. Not one whose
 *    deletion was under way at the loss, its series' update sent: the upload had cleared its _SYNC_ID ([readRows]).
 *  - A row whose event is gone from Proton is linked like any other, so the answers already given for it stand (kept on the
 *    phone, or confirmed to go), and the ordinary pass takes it with its question. One changed on the phone is asked about
 *    whatever their number: the user was told that the change is not on Proton yet. It never goes up as a new event, which
 *    would invite the guests of a meeting its organiser cancelled there. Only a deletion has nothing left to reach.
 *  - An edit Proton had refused for good is not told from an untouched row (the refusal cleared its mark, and nothing else
 *    on the row says so): Proton's copy takes its place. The user was told then that it is not on Proton.
 *
 * Until a calendar's rows have their mappings, no change of an event Proton knows leaves it ([hold]), and nothing takes an
 * answer for void because its event has none yet ([linking], [settled]). All of it only while the start-over's mark is there
 * (SyncPreferences.startOverEventsKey), which goes once every calendar of the account is done.
 */
internal object StartOverEvents {

    private const val TAG = "CalendarSync"

    /**
     * How long before its end the last clean sync is taken to have read Proton: a sync of a large account takes hours at
     * most, and the phone's clock may be off by some. An event changed on both sides within it is asked about.
     */
    const val MARGIN_MS = 24L * 60 * 60 * 1000

    /**
     * How many runs that could read only some of Proton's lists wait for the others ([linkCalendars]). A connection that
     * drops is back by then; a list Proton never gives must not hold every calendar of the account for good.
     */
    const val MAX_TRIES = 5

    private val lock = Any()

    /**
     * The mark: [lastSyncMs], when the last clean calendar sync before the start-over ended, 0 when that is not known,
     * [linked], the Android calendars whose rows have their mappings again, and [tries], the runs that waited for a list of
     * Proton's so far ([MAX_TRIES]).
     */
    class Mark(val lastSyncMs: Long, val linked: Set<Long>, val tries: Int = 0)

    fun encode(mark: Mark): String =
        "${mark.lastSyncMs};" + mark.linked.sorted().joinToString(",") + (if (mark.tries > 0) ";${mark.tries}" else "")

    /** The mark [text] holds, null for none. What cannot be read of it counts as not known, so that more is asked. */
    fun decode(text: String?): Mark? {
        if (text == null) return null
        val parts = text.split(';')
        return Mark(
            lastSyncMs = parts[0].toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
            linked = parts.getOrNull(1).orEmpty().split(',').mapNotNullTo(HashSet()) { it.toLongOrNull() },
            tries = parts.getOrNull(2)?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
        )
    }

    private fun markOf(context: Context, accountName: String): Mark? =
        decode(PreferenceManager.getDefaultSharedPreferences(context).getString(SyncPreferences.startOverEventsKey(accountName), null))

    /**
     * The mark a start-over leaves for [accountName], read from the settings as they are before it drops any. The last clean
     * sync counts only once the repair of blank events ran (SyncPreferences.blankEventRepairKey): until then a row may be
     * blank where Proton's event is not, and none of its changes goes up unasked. Nor does one later than [now] count: the
     * phone's clock was set back since, and nobody knows how far off it was then. A start-over cut short after it dropped
     * the last sync's time finds that in the mark it had left.
     */
    fun newMark(prefs: SharedPreferences, accountName: String, now: Long): String {
        val last = prefs.getLong(SyncPreferences.lastSyncKey(accountName, "calendar"), 0L).takeIf { it > 0L }
            ?: decode(prefs.getString(SyncPreferences.startOverEventsKey(accountName), null))?.lastSyncMs ?: 0L
        val repaired = prefs.getBoolean(SyncPreferences.blankEventRepairKey(accountName), false)
        return encode(Mark(if (repaired && last <= now) last else 0L, emptySet()))
    }

    /**
     * Which of the phone's calendars ([onPhone]: the Proton ids of its rows) is which of Proton's ([onProton]: the ids of its
     * events), told by the most ids they share, each calendar once: Proton's calendar id to the phone's. One that shares
     * none with any is left out. Pure.
     */
    fun matchCalendars(onPhone: Map<Long, Set<String>>, onProton: Map<String, Set<String>>): Map<String, Long> {
        val shared = onPhone.flatMap { (row, ids) ->
            onProton.map { (calendar, there) -> Triple(ids.count { it in there }, calendar, row) }.filter { it.first > 0 }
        }.sortedWith(compareByDescending<Triple<Int, String, Long>> { it.first }.thenBy { it.third }.thenBy { it.second })
        val found = LinkedHashMap<String, Long>()
        for ((_, calendar, row) in shared) if (calendar !in found && row !in found.values) found[calendar] = row
        return found
    }

    /**
     * Gives the phone's calendars of [account] the mappings they had, all in one write, before the run reads them: once,
     * while the mark is there and no calendar of the account has one. [calendars] is Proton's list, [idsOnProton] the ids of
     * the events in one of them. A calendar none of whose events is on the phone is left to its name, as without this.
     *
     * Throws when the phone's calendars cannot be read, or while one of Proton's cannot be listed that a calendar still
     * without its match may be: by its name it would come down once more beside its old one, or change places with another,
     * for good. Nothing is stored then, the sync fails, and the next one starts here again. After [MAX_TRIES] such runs, each
     * with some list read, it goes on without it; with none read at all (no network) it always waits.
     */
    suspend fun linkCalendars(
        context: Context,
        account: Account,
        provider: ContentProviderClient,
        dao: CalendarSyncDao,
        calendars: List<CalendarInfo>,
        idsOnProton: suspend (CalendarInfo) -> Set<String>?,
    ) {
        val mark = markOf(context, account.name) ?: return
        if (dao.getAllByAccount(account.name).isNotEmpty()) return
        val rows = readCalendars(provider, account)
        val onPhone = rows.keys.associateWith { id -> readRows(provider, id).mapTo(HashSet()) { it.protonId } }.filterValues { it.isNotEmpty() }
        if (onPhone.isEmpty()) return
        val onProton = HashMap<String, Set<String>>()
        for (calendar in calendars) idsOnProton(calendar)?.let { onProton[calendar.id] = it }
        val matched = matchCalendars(onPhone, onProton)
        val unread = calendars.size - onProton.size
        if (waitsForLists(unread, listed = onProton.size, unmatched = onPhone.size - matched.size, mark.tries)) {
            if (onProton.isNotEmpty()) store(context, account.name) { Mark(it.lastSyncMs, it.linked, it.tries + 1) }
            throw IOException("Could not read Proton's lists of the events in $unread of ${calendars.size} calendar(s)")
        }
        dao.upsertAll(
            matched.map { (protonId, androidId) ->
                val (name, color) = rows.getValue(androidId)
                CalendarSyncEntity(account.name, protonId, androidId, displayName = name, color = color)
            }
        )
        SyncLog.i(
            TAG,
            "After the start-over: ${matched.size} of the ${onPhone.size} calendar(s) with events on the phone told by them which " +
                "of Proton's they are; Proton lists ${calendars.size}, $unread of them could not be read"
        )
    }

    /**
     * Whether the calendars wait for a run that can read more of Proton's lists: some are [unread], and some of the phone's
     * calendars [unmatched], after [tries] runs that waited; [listed] could be read. Pure, for the tests.
     */
    fun waitsForLists(unread: Int, listed: Int, unmatched: Int, tries: Int): Boolean =
        unread > 0 && unmatched > 0 && (listed == 0 || tries < MAX_TRIES)

    /** The calendars of [account] on the phone: each one's name and colour by its id. */
    private fun readCalendars(provider: ContentProviderClient, account: Account): Map<Long, Pair<String, Int>> {
        val cursor = provider.query(
            CalendarContract.Calendars.CONTENT_URI,
            arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, CalendarContract.Calendars.CALENDAR_COLOR),
            "${CalendarContract.Calendars.ACCOUNT_NAME} = ? AND ${CalendarContract.Calendars.ACCOUNT_TYPE} = ?",
            arrayOf(account.name, account.type),
            null
        ) ?: throw IOException("Could not read the calendars on this phone")
        return cursor.use { c ->
            val rows = LinkedHashMap<Long, Pair<String, Int>>()
            while (c.moveToNext()) rows[c.getLong(0)] = c.getString(1).orEmpty() to c.getInt(2)
            rows
        }
    }

    /** One row of a calendar that carries a Proton id. */
    data class Row(val id: Long, val protonId: String, val dirty: Boolean, val deleted: Boolean) {
        val changed: Boolean get() = dirty || deleted
    }

    /**
     * One mapping to write: the row, its event, and [knownUntil] (in seconds), until when the phone is known to have had
     * Proton's copy of it, 0 when that is not known.
     */
    data class Link(val androidEventId: Long, val protonEventId: String, val knownUntil: Long)

    /** The mappings to write, and the events [gone] from Proton whose rows were changed on this phone. */
    data class Plan(val links: List<Link>, val gone: Set<String>)

    /**
     * The mappings of [rows], one calendar's. [onProton]: the ids Proton has in that calendar, needed (not null) as soon as
     * one row [Row.changed]; [ask]: the events whose changes always go to the collision guard. One row per event: of two,
     * the live one, and of two live ones the changed one; the other stays without, and the sync's own sweep deals with it.
     * Every live row gets one, also where Proton has the event no more; a deletion only where Proton has something to delete.
     */
    fun plan(rows: List<Row>, onProton: Set<String>?, lastSyncMs: Long, ask: Set<String>): Plan {
        val until = ((lastSyncMs - MARGIN_MS) / 1000).coerceAtLeast(0L)
        val gone = LinkedHashSet<String>()
        val links = rows.groupBy { it.protonId }.mapNotNull { (protonId, same) ->
            val row = same.sortedWith(compareBy({ it.deleted }, { !it.dirty }, { it.id })).first()
            if (row.changed && protonId !in requireNotNull(onProton) { "changed rows need Proton's ids" }) {
                if (row.deleted) return@mapNotNull null
                gone += protonId
            }
            Link(row.id, protonId, if (protonId in ask) 0L else until)
        }
        return Plan(links, gone)
    }

    /** What calendar_event_sync.sync_tag holds of a mapping [link] wrote until its event was read again: [Link.knownUntil]. */
    private const val TAG_PREFIX = "start-over:"

    fun tagOf(knownUntil: Long): String = TAG_PREFIX + knownUntil

    /** [Link.knownUntil] from a mapping's sync_tag, null for one [link] did not write. */
    fun knownUntilOf(tag: String?): Long? =
        tag?.takeIf { it.startsWith(TAG_PREFIX) }?.removePrefix(TAG_PREFIX)?.toLongOrNull()?.coerceAtLeast(0L)

    /** Whether the rows of [androidCalId] still wait for their mappings after a start-over ([link]). */
    fun awaitsLink(context: Context, accountName: String, androidCalId: Long): Boolean =
        markOf(context, accountName)?.let { androidCalId !in it.linked } == true

    /**
     * Gives the rows of [androidCalId], Proton's calendar [protonCalendarId], their mappings back, once, while the mark is
     * there. [idsOnProton] lists the calendar's events on Proton, asked only when a row was changed on this phone. A changed
     * one whose event is gone from Proton is held for the question about deletions there (RemoteDeletionGuard.addPending),
     * unless the user has answered it already. Throws when the rows, or that list, cannot be read: the calendar's sync fails
     * then, and the next one starts here again. What has a mapping already keeps it.
     */
    suspend fun link(
        context: Context,
        account: Account,
        provider: ContentProviderClient,
        dao: CalendarEventSyncDao,
        protonCalendarId: String,
        androidCalId: Long,
        idsOnProton: suspend () -> Set<String>?,
    ) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val mark = markOf(context, account.name) ?: return
        if (androidCalId in mark.linked) return
        val rows = readRows(provider, androidCalId)
        val onProton = if (rows.none { it.changed }) null else {
            idsOnProton() ?: throw IOException("Could not read Proton's list of a calendar's events")
        }
        val ask = EventConflictGuard.heldIds(context, account.name) +
            EventDownloadFailures.strikesOf(prefs, account.name, protonCalendarId).keys
        val known = dao.getAllByCalendar(account.name, protonCalendarId).mapTo(HashSet()) { it.protonEventId }
        val plan = plan(rows, onProton, mark.lastSyncMs, ask)
        RemoteDeletionGuard.addPending(context, RemoteDeletionGuard.TYPE_CALENDAR, account.name, plan.gone)
        val links = plan.links.filter { it.protonEventId !in known }
        dao.upsertAll(links.map {
            CalendarEventSyncEntity(
                accountName = account.name,
                protonCalendarId = protonCalendarId,
                protonEventId = it.protonEventId,
                androidEventId = it.androidEventId,
                lastModified = RepairHold.RESET_STAMP,
                syncTag = tagOf(it.knownUntil),
            )
        })
        SyncLog.i(
            TAG,
            "After the start-over, calendar ${protonCalendarId.take(8)}: ${links.size} of ${rows.size} event(s) on the phone linked " +
                "to Proton's again, ${rows.count { it.dirty && !it.deleted }} of the rows changed and ${rows.count { it.deleted }} deleted " +
                "on this phone; ${plan.gone.size} changed one(s) are gone from Proton and asked about"
        )
        done(context, account, provider, androidCalId)
    }

    /** An event's copy on Proton as the download parsed it: the event, its times, and what it proves gone there. */
    class Copy(val event: VEvent, val times: EventTimeColumns?, val proof: ClearedFields.Proof)

    /**
     * [mapping] with what its row was last synced with, for the download of [event] into a row changed on this phone since
     * ([dirty]): the shared fields and the guests of [copy], Proton's (EventConflictGuard, GuestBaseline). They are the
     * phone's own where Proton has not changed the event since the phone is known to have had it ([Link.knownUntil]), and
     * where the row holds exactly the same: the change is then only what differs, or the user's own reminder or colour. So
     * the upload mails the guests for what they can see of it alone, and the collision guard asks about no change nobody
     * made on Proton (CalendarSyncAdapter.stampsUnchangedReset). Else, and for every mapping [link] did not write,
     * [mapping] as it is: the guard asks. [addresses] and [member]: this account's own, which are no guests of its events.
     * Reads the row and, only then, the copy.
     */
    fun known(
        provider: ContentProviderClient,
        androidCalId: Long,
        calendarType: Int,
        event: CalendarEventDetail,
        mapping: CalendarEventSyncEntity?,
        dirty: Set<Long>,
        addresses: Set<String>,
        member: String?,
        copy: () -> Copy,
    ): CalendarEventSyncEntity? {
        val until = knownUntilOf(mapping?.syncTag) ?: return mapping
        val rowId = mapping?.androidEventId ?: return mapping
        if (mapping.lastModified != RepairHold.RESET_STAMP || rowId !in dirty) return mapping
        return try {
            val row = EventConflictGuard.readSharedValues(provider, rowId) ?: return mapping
            val guests = guestsOf(provider, rowId) ?: return mapping
            val protons = copy()
            // Part of Proton's copy could not be read: nothing says what the phone had.
            if (!protons.proof.whole) return mapping
            val proof = ClearedFields.forRow(protons.proof, readOnlyFeed = calendarType != 0, lastCopy = null) {
                !row.getOrNull(EventConflictGuard.COLUMN_RDATE).isNullOrBlank()
            }
            val shared = EventConflictGuard.fingerprintOf(
                CalendarMapper.sharedValuesAsWritten(protons.event, androidCalId, event.id, mapping.accountName, protons.times, row, proof)
            )
            val protonGuests = CalendarMapper.attendeeEmails(protons.event)
            val own = PendingPersonalPart.ownEmails(addresses, member, mapping.accountName)
            val same = shared == EventConflictGuard.fingerprintOf(row) && RepairHold.guests(protonGuests, own) == RepairHold.guests(guests, own)
            if (!isWhatThePhoneHad(event.changeTime, until, same)) return mapping
            mapping.copy(
                syncTag = null,
                sharedFingerprint = shared,
                guestFingerprint = if (!GuestBaseline.recorded(event.isOrganizer != 0, calendarType)) null
                else GuestBaseline.of(protonGuests, ownAddresses(addresses, mapping.accountName)),
            )
        } catch (e: Exception) {
            SyncLog.w(TAG, "Event ${event.id}: what this phone last had of it could not be told (${e.javaClass.simpleName})")
            mapping
        }
    }

    /**
     * Whether Proton's copy of an event, last changed at [changed] (seconds, 0 when Proton did not say), is the one the
     * phone's row was last synced with, which is known [until] a time: not changed since, or the [same] as the row in the
     * shared fields and the guests. Pure, for the tests.
     */
    fun isWhatThePhoneHad(changed: Long, until: Long, same: Boolean): Boolean = changed in 1..until || same

    /** The addresses of an event row's attendee rows, or null when they cannot be read. */
    private fun guestsOf(provider: ContentProviderClient, rowId: Long): List<String?>? = provider.query(
        CalendarContract.Attendees.CONTENT_URI, arrayOf(CalendarContract.Attendees.ATTENDEE_EMAIL),
        "${CalendarContract.Attendees.EVENT_ID} = ?", arrayOf(rowId.toString()), null
    )?.use { c -> ArrayList<String?>(c.count).apply { while (c.moveToNext()) add(c.getString(0)) } }

    /** The rows of [androidCalId] that carry a Proton id: single edits of a series too. */
    private fun readRows(provider: ContentProviderClient, androidCalId: Long): List<Row> {
        val cursor = provider.query(
            CalendarContract.Events.CONTENT_URI,
            arrayOf(
                CalendarContract.Events._ID, CalendarContract.Events._SYNC_ID,
                CalendarContract.Events.DIRTY, CalendarContract.Events.DELETED,
            ),
            "${CalendarContract.Events.CALENDAR_ID} = ? AND ${CalendarContract.Events._SYNC_ID} IS NOT NULL",
            arrayOf(androidCalId.toString()),
            null
        ) ?: throw IOException("Could not read a calendar's events on this phone")
        return cursor.use { c ->
            val rows = ArrayList<Row>(c.count)
            while (c.moveToNext()) {
                val protonId = c.getString(1)
                if (!protonId.isNullOrEmpty()) rows.add(Row(c.getLong(0), protonId, dirty = c.getInt(2) != 0, deleted = c.getInt(3) != 0))
            }
            rows
        }
    }

    /** [androidCalId] is linked; with the last calendar of the account the mark goes. The calendars of an account sync in parallel. */
    private fun done(context: Context, account: Account, provider: ContentProviderClient, androidCalId: Long) {
        val calendars = try {
            readCalendars(provider, account).keys
        } catch (e: Exception) {
            null
        }
        store(context, account.name) { mark ->
            val linked = mark.linked + androidCalId
            if (calendars != null && linked.containsAll(calendars)) null else Mark(mark.lastSyncMs, linked)
        }
    }

    /** The account's mark as [change] makes it, on disk; none where it gives none. Nothing where there is none. */
    private fun store(context: Context, accountName: String, change: (Mark) -> Mark?) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val key = SyncPreferences.startOverEventsKey(accountName)
        synchronized(lock) {
            val next = change(decode(prefs.getString(key, null)) ?: return)
            prefs.edit().apply { if (next == null) remove(key) else putString(key, encode(next)) }.commit()
        }
    }

    /**
     * Before the upload: takes the changed rows of Proton's events out of [rows] whose calendar [link] has not reached yet
     * (its sync failed before that, or the calendar is not synced at the moment). They stay changed on the phone and go up
     * after the calendar's next sync. Not a new event: it has no Proton id, and is new whatever the database knows.
     */
    fun hold(context: Context, accountName: String, rows: MutableList<DirtyRow>) {
        val mark = markOf(context, accountName) ?: return
        val before = rows.size
        rows.removeAll { waits(it, mark) }
        if (rows.size < before) {
            SyncLog.i(TAG, "Holding ${before - rows.size} changed event(s) out of this upload: their calendar was not read again yet after the start-over")
        }
    }

    /** Whether [row] waits for its calendar's [link]. Pure, for the tests. */
    internal fun waits(row: DirtyRow, mark: Mark): Boolean =
        row.androidCalId !in mark.linked && (!row.syncId.isNullOrEmpty() || !row.originalSyncId.isNullOrEmpty())

    /**
     * Whether calendars of [accountName] still wait for their [link]: an event without a mapping may only not have it back
     * yet, so nothing kept about it is swept for that (CalendarSyncAdapter.sweepRekeyedMarks).
     */
    fun linking(context: Context, accountName: String): Boolean = markOf(context, accountName) != null

    /**
     * Of the "Keep mine" answers the sync takes for settled ([settled], EventConflictGuard.settledLocalWins), those that are:
     * while calendars still wait for their [link], not one whose event has no mapping (it is not among [mapped]), or the
     * first sync would drop every answer given before the start-over and ask again.
     */
    fun settled(context: Context, accountName: String, settled: Set<String>, mapped: Set<String>): Set<String> =
        if (settled.isEmpty() || !linking(context, accountName)) settled else settled intersect mapped
}
