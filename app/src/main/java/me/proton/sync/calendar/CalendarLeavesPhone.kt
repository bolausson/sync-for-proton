package me.proton.sync.calendar

import android.accounts.Account
import android.content.ContentProviderClient
import android.database.Cursor
import android.provider.CalendarContract.Events
import me.proton.sync.SyncUtils
import me.proton.sync.calendar.PhoneOnlyRows.Mapped
import me.proton.sync.calendar.PhoneOnlyRows.Row
import me.proton.sync.db.daos.CalendarEventSyncDao
import me.proton.sync.db.daos.CalendarSyncDao
import me.proton.sync.db.entities.CalendarSyncEntity

/**
 * A Proton calendar leaves this phone: the one step for a calendar removed on Proton, once nothing of it is left to ask about
 * (CalendarSyncAdapter.removeCalendarsGoneFromServer), and since 2.3.2 (B-038, G10) for a holiday or subscribed calendar while
 * "Include external calendars" is off (CalendarSyncAdapter.calendarsOfThisPhone), which stayed on the phone before, frozen as
 * the last sync with the switch on had left it.
 *
 * What goes is the phone's mere copy of what Proton has; what is the user's own stays with its mapping (PhoneOnlyRows.usersOwn),
 * and the calendar row with it, marked as this calendar's, so only the calendar itself takes it back. So do the rows of
 * another calendar of the account that shares the row (two calendars merged by name in an old version). Run again at every
 * sync, the step takes what has stopped being the user's meanwhile.
 *
 * Nothing reaches Proton, now or later, and a step cut short anywhere is finished by the next run or undone by a download, should
 * the calendar be switched on again first:
 *  1. The calendar's mapping without its change counter and the marks of a complete run ([Records.beginLeaving]), written anew
 *     where a Local to Remote re-sync had dropped it: it is what the next run finds the calendar by, and a download that finds
 *     no counter reads the whole calendar.
 *  2. The event mappings, before the rows: one whose row is gone is what the deletion pass sends to Proton as a deletion.
 *  3. The rows. One an app has changed since it was read stays ([Phone.deleteEvents]).
 *  4. The row's mark, then the calendar's mapping: it never names a row that is gone.
 *  5. The calendar row, only if it holds nothing by a count made right then ([Phone.removeCalendarIfEmpty]). Not done, the
 *     mark has the end of the next sync do it (CalendarSyncAdapter.settleKeptCalendarRows).
 *
 * The provider and the database behind interfaces, so every step and every place it can be cut short is tested without a phone.
 */
internal class CalendarLeavesPhone(private val phone: Phone, private val records: Records) {

    interface Phone {
        /** The event rows of calendar row [androidCalId]. Throws when they cannot be read. */
        fun rows(androidCalId: Long): List<Row>

        /** The account's calendar rows that hold one of the event rows [eventIds]. Throws when they cannot be read. */
        fun calendarsHolding(eventIds: Collection<Long>): Set<Long>

        /** Deletes event rows as the sync adapter, for good, but none that was read clean and is marked as changed by now. */
        fun deleteEvents(rows: Collection<Row>)

        /** Marks the calendar row: only [protonCalendarId] may take it back. */
        fun mark(androidCalId: Long, protonCalendarId: String)

        /** Deletes the calendar row if nothing is left in it, counted now. Whether it went. */
        suspend fun removeCalendarIfEmpty(androidCalId: Long, protonCalendarId: String): Boolean
    }

    interface Records {
        suspend fun events(protonCalendarId: String): List<Mapped>

        /** The mappings of the account's other calendars that name one of the event rows [eventIds]. */
        suspend fun eventsOfOthers(protonCalendarId: String, eventIds: Collection<Long>): List<Mapped>

        /** Whether another calendar of the account maps calendar row [androidCalId]. */
        suspend fun othersUse(protonCalendarId: String, androidCalId: Long): Boolean

        /** The calendar's mapping, on [androidCalId], as of one no run has completed yet; the restore of a calendar starts so too. */
        suspend fun beginLeaving(protonCalendarId: String, androidCalId: Long)
        suspend fun forgetEvents(protonEventIds: Collection<String>)

        /** The calendar's own mapping, and what was chosen for the calendar on this phone. */
        suspend fun forgetCalendar(protonCalendarId: String)
    }

    /** [goes]: the event rows to delete; [stays]: how many live rows are left; [staying]: the calendar's own events among them. */
    data class Plan(val goes: List<Row>, val stays: Int, val staying: Set<String>)

    /** What was done: [events] rows to delete, [stays] live rows left, [removed] whether a calendar row went. */
    data class Outcome(val events: Int, val stays: Int, val removed: Boolean)

    /**
     * Takes calendar [protonCalendarId] off the phone. [androidCalId]: the row its mapping names, null without one: its row is
     * then found by where its events sit, as after a Local to Remote re-sync, or while events of the user's stay. [spoken],
     * [answered] and [feed]: PhoneOnlyRows.usersOwn. Null when nothing is left to do. Everything is read before anything is written; a failure throws.
     */
    suspend fun take(
        protonCalendarId: String, androidCalId: Long?, spoken: Set<String>, answered: Set<String> = emptySet(), feed: Boolean = false
    ): Outcome? {
        val events = records.events(protonCalendarId)
        if (androidCalId == null && events.isEmpty()) return null
        val calendars = androidCalId?.let { setOf(it) } ?: phone.calendarsHolding(events.mapNotNull { it.androidEventId })
        class Work(val calendar: Long, val plan: Plan, val shared: Boolean)
        val read = HashSet<Long>()
        val work = calendars.map { calendar ->
            val rows = phone.rows(calendar)
            rows.mapTo(read) { it.id }
            val others = records.eventsOfOthers(protonCalendarId, rows.map { it.id })
            val shared = others.isNotEmpty() || records.othersUse(protonCalendarId, calendar)
            Work(calendar, plan(rows, events, others, spoken, shared, answered, feed), shared)
        }
        val staying = work.flatMapTo(HashSet()) { it.plan.staying }
        // One spoken of whose row is not where it was looked for keeps its mapping: the question about it is settled elsewhere.
        val leave = events.filter { it.protonEventId !in staying && !(it.protonEventId in spoken && it.androidEventId !in read) }.map { it.protonEventId }
        if (androidCalId == null && leave.isEmpty() && work.all { it.plan.goes.isEmpty() }) return null
        work.firstOrNull()?.let { records.beginLeaving(protonCalendarId, it.calendar) }
        records.forgetEvents(leave)
        for (w in work) {
            phone.deleteEvents(w.plan.goes)
            if (!w.shared) phone.mark(w.calendar, protonCalendarId)
        }
        records.forgetCalendar(protonCalendarId)
        val removed = work.filter { !it.shared }.map { phone.removeCalendarIfEmpty(it.calendar, protonCalendarId) }
        return Outcome(work.sumOf { it.plan.goes.size }, work.sumOf { it.plan.stays }, removed.any { it })
    }

    /**
     * The app's phone, over the account's sync-adapter URIs. [mark] and [removeIfEmpty]: the sync's own handling of a calendar
     * row kept on the phone.
     */
    class ProviderPhone(
        private val provider: ContentProviderClient,
        private val account: Account,
        private val ownPackage: String,
        private val mark: (androidCalId: Long, protonCalendarId: String) -> Unit,
        private val removeIfEmpty: suspend (androidCalId: Long, protonCalendarId: String) -> Boolean,
    ) : Phone {
        override fun rows(androidCalId: Long): List<Row> = readRows(provider, account, androidCalId, ownPackage)

        override fun calendarsHolding(eventIds: Collection<Long>): Set<Long> {
            val out = LinkedHashSet<Long>()
            for (chunk in eventIds.distinct().chunked(CHUNK)) {
                provider.query(
                    uriOf(account), arrayOf(Events.CALENDAR_ID),
                    "${Events._ID} IN (${marks(chunk.size)})", chunk.map { it.toString() }.toTypedArray(), null
                )?.use { c -> while (c.moveToNext()) out.add(c.getLong(0)) } ?: throw IllegalStateException("no cursor")
            }
            return out
        }

        override fun deleteEvents(rows: Collection<Row>) {
            deleteRows(provider, account, rows)
        }

        override fun mark(androidCalId: Long, protonCalendarId: String) = mark.invoke(androidCalId, protonCalendarId)
        override suspend fun removeCalendarIfEmpty(androidCalId: Long, protonCalendarId: String) = removeIfEmpty(androidCalId, protonCalendarId)
    }

    /** The app's records. [forgetRuns]: the marks a complete run left (the change counter's own is the mapping's); [forgetChoices]: what was chosen. */
    class RoomRecords(
        private val calendars: CalendarSyncDao,
        private val events: CalendarEventSyncDao,
        private val accountName: String,
        private val forgetRuns: (protonCalendarId: String) -> Unit,
        private val forgetChoices: (protonCalendarId: String) -> Unit,
    ) : Records {
        override suspend fun events(protonCalendarId: String): List<Mapped> =
            events.getAllByCalendar(accountName, protonCalendarId).map { Mapped(it.protonEventId, it.androidEventId, it.sharedFingerprint) }

        override suspend fun eventsOfOthers(protonCalendarId: String, eventIds: Collection<Long>): List<Mapped> =
            eventIds.chunked(CHUNK).flatMap { events.getByAndroidIds(accountName, it) }
                .filter { it.protonCalendarId != protonCalendarId }.map { Mapped(it.protonEventId, it.androidEventId) }

        override suspend fun othersUse(protonCalendarId: String, androidCalId: Long): Boolean =
            calendars.getAllByAccount(accountName).any { it.androidCalendarId == androidCalId && it.protonCalendarId != protonCalendarId }

        override suspend fun beginLeaving(protonCalendarId: String, androidCalId: Long) {
            forgetRuns(protonCalendarId)
            val mapping = calendars.getByProtonId(accountName, protonCalendarId) ?: CalendarSyncEntity(accountName, protonCalendarId)
            calendars.upsert(mapping.copy(androidCalendarId = androidCalId, lastModelEventId = null))
        }

        override suspend fun forgetEvents(protonEventIds: Collection<String>) {
            for (chunk in protonEventIds.chunked(CHUNK)) events.deleteByProtonIds(accountName, chunk)
        }

        override suspend fun forgetCalendar(protonCalendarId: String) {
            calendars.deleteByProtonId(accountName, protonCalendarId)
            forgetChoices(protonCalendarId)
        }
    }

    companion object {
        /** Proton's types of the calendars "Include external calendars" is about; any other is not known to be one. */
        private val EXTERNAL_TYPES = setOf(1, 2) // subscribed, holidays

        /** Whether a calendar of Proton's [type] is a subscribed or holiday one, which the switch takes off the phone. */
        fun isExternal(type: Int): Boolean = type in EXTERNAL_TYPES

        /**
         * Whether a calendar the bulk-deletion restore downloads again keeps its own mapping, whose counter and marks it cleared
         * ([Records.beginLeaving]): while anything of the user's stays in its row, [rowsStay] of the rows or an event with its
         * mapping ([eventsStay]). By its name alone the calendar may be given another row, and the deletion pass, not finding
         * those events in that one, deletes them on Proton. With nothing left there, the row may be gone itself, and the
         * calendar looks for one as before. Pure.
         */
        fun restoredKeepsMapping(rowsStay: Int, eventsStay: Int): Boolean = rowsStay > 0 || eventsStay > 0

        /** Ids per statement (SQLite's variable limit). */
        private const val CHUNK = 400

        private fun marks(n: Int) = List(n) { "?" }.joinToString(",")
        private fun uriOf(account: Account) = SyncUtils.asCallerSyncAdapter(Events.CONTENT_URI, account)

        /**
         * Which of [rows] go with the calendar whose mappings are [mapped]: all but the user's own (PhoneOnlyRows.usersOwn with
         * [spoken]) and those of another calendar ([others]); in a row [shared] with one only those known as this calendar's by
         * its mappings. A tombstone left over counts for nothing that stays. Pure.
         */
        fun plan(
            rows: List<Row>, mapped: List<Mapped>, others: List<Mapped>, spoken: Set<String>, shared: Boolean = false,
            answered: Set<String> = emptySet(), feed: Boolean = false
        ): Plan {
            val otherRows = others.mapNotNullTo(HashSet()) { it.androidEventId }
            val otherIds = others.mapTo(HashSet()) { it.protonEventId }
            val own = PhoneOnlyRows.usersOwn(rows, mapped + others, spoken, answered, feed)
            val mappedRows = mapped.mapNotNullTo(HashSet()) { it.androidEventId }
            val mappedIds = mapped.mapTo(HashSet()) { it.protonEventId }
            val (stay, go) = rows.partition {
                it.id in own || it.id in otherRows || it.syncId in otherIds || it.originalSyncId in otherIds ||
                    shared && it.syncId !in mappedIds && it.originalSyncId !in mappedIds && !(it.syncId.isNullOrBlank() && it.id in mappedRows)
            }
            val stayRows = stay.mapTo(HashSet()) { it.id }
            return Plan(go, stay.count { !it.deleted }, mapped.filter { it.androidEventId in stayRows }.mapTo(HashSet()) { it.protonEventId })
        }

        /**
         * The rows of calendar [androidCalId] as PhoneOnlyRows.usersOwn reads them. Where the provider refuses MUTATORS (asked for
         * twice), every row marked as changed counts as changed by an app. Throws when they cannot be read.
         */
        fun readRows(provider: ContentProviderClient, account: Account, androidCalId: Long, ownPackage: String): List<Row> {
            val shared = EventConflictGuard.SHARED_COLUMNS
            val n = shared.size
            val columns = shared + arrayOf(
                Events._ID, Events._SYNC_ID, Events.ORIGINAL_SYNC_ID, Events.DELETED, Events.DIRTY, GuestExclusions.MARK_COLUMN
            )
            fun query(columns: Array<String>) = provider.query(uriOf(account), columns, "${Events.CALENDAR_ID} = ?", arrayOf(androidCalId.toString()), null)
            val withWriters = columns + Events.MUTATORS
            var writersRead = true
            val cursor = try {
                query(withWriters)
            } catch (first: Exception) {
                try {
                    query(withWriters)
                } catch (e: Exception) {
                    writersRead = false
                    query(columns)
                }
            } ?: throw IllegalStateException("no cursor")
            return cursor.use { c ->
                fun text(i: Int) = if (c.getType(i) == Cursor.FIELD_TYPE_STRING) c.getString(i) else null
                val out = ArrayList<Row>(c.count)
                while (c.moveToNext()) {
                    val dirty = !c.isNull(n + 4) && c.getInt(n + 4) != 0
                    out += Row(
                        id = c.getLong(n), syncId = text(n + 1), originalSyncId = text(n + 2),
                        deleted = !c.isNull(n + 3) && c.getInt(n + 3) != 0,
                        changedByApp = dirty && (!writersRead || LocalEventOrigin.entries(text(n + 6)).any { it != ownPackage }),
                        fingerprint = EventConflictGuard.fingerprintOf(List(n) { i -> if (c.isNull(i)) null else c.getString(i) }),
                        dirty = dirty, mark = text(n + 5),
                    )
                }
                out
            }
        }

        /**
         * Deletes [rows] as the sync adapter, for good: nothing is left for an upload. Those read clean only while they still
         * are, so a change made since keeps its row. Returns how many went.
         */
        fun deleteRows(provider: ContentProviderClient, account: Account, rows: Collection<Row>): Int {
            var gone = 0
            for ((dirty, group) in rows.groupBy { it.dirty }) for (chunk in group.chunked(CHUNK)) {
                gone += provider.delete(
                    uriOf(account), "${Events._ID} IN (${marks(chunk.size)})" + if (dirty) "" else " AND ${Events.DIRTY} = 0",
                    chunk.map { it.id.toString() }.toTypedArray()
                )
            }
            return gone
        }
    }
}
