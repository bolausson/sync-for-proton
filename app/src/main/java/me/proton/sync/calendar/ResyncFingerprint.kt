package me.proton.sync.calendar

import android.accounts.Account
import android.content.ContentProviderClient
import android.content.ContentProviderOperation
import android.content.ContentResolver
import android.content.ContentUris
import android.database.Cursor
import android.net.Uri
import android.provider.CalendarContract
import me.proton.sync.FullResyncRecord
import me.proton.sync.SecretFields
import me.proton.sync.SyncUtils
import java.security.MessageDigest

/**
 * A Local to Remote full re-sync's fingerprint of an event row, and the stamps it is kept in (B-092, 2.2.10).
 *
 * The preparation stamps every event row of the account's calendars, live rows and tombstones, with its record's id and
 * the row's fingerprint (FullResyncRecord.stamp) in Events.SYNC_DATA10: a sync-adapter column this app used for nothing
 * else, which calendar apps cannot write and which survives their edits. An upload then sends a row as the re-sync's (no
 * emails) only while its fingerprint is still the stamped one (FullResyncRules.uploadsAsResync). The fingerprint covers
 * what decides an email: the shared columns (EventConflictGuard.SHARED_COLUMNS, as normalised there), DELETED and the
 * guest list (address, type and relationship, in any order); not the guests' answers, the reminders or the colour,
 * which send nobody anything.
 *
 * [of], [columns] and [read] are pure and tested; the rest reads and writes the phone's calendar through a [Query].
 */
internal object ResyncFingerprint {

    /** The column the stamps live in. */
    const val STAMP_COLUMN: String = CalendarContract.Events.SYNC_DATA10

    /** Rows per read and per batch of stamp writes, as the app's other bulk passes chunk their ids. */
    private const val CHUNK = 400

    /** A text no column holds, for a value stored as a BLOB (only a caller claiming to be a sync adapter can store one). */
    const val BLOB_VALUE = "<blob>"

    /** ASCII unit separator, as EventConflictGuard joins its fields: it cannot occur in calendar text. */
    private val SEPARATOR: Char = 31.toChar()

    /** What a state read selects: _ID, DELETED, the stamp, then the shared columns in their order. */
    val STATE_COLUMNS: Array<String> = arrayOf(
        CalendarContract.Events._ID, CalendarContract.Events.DELETED, STAMP_COLUMN,
    ) + EventConflictGuard.SHARED_COLUMNS

    private val STATUS_INDEX = EventConflictGuard.SHARED_COLUMNS.indexOf(CalendarContract.Events.STATUS)

    /** One guest row: the address, Attendees.ATTENDEE_TYPE and ATTENDEE_RELATIONSHIP (0 when not a number). */
    data class Guest(val email: String?, val type: Int, val relationship: Int) {
        /** Never the guest's address, only whether there is one (2.2.10, B-117). */
        override fun toString(): String = "Guest(email=${SecretFields.shown(email)}, type=$type, relationship=$relationship)"
    }

    /** One row as read: its [stamp] (null when none), its shared values in EventConflictGuard.SHARED_COLUMNS order, DELETED. */
    data class RowState(val id: Long, val stamp: String?, val shared: List<String?>, val deleted: Boolean) {
        /** Events.STATUS as stored, or null. */
        val status: Int? get() = shared.getOrNull(STATUS_INDEX)?.toIntOrNull()

        /** The shared values only as a count (2.2.10, B-117): they are the event's title, notes and place among the rest. */
        override fun toString(): String = "RowState(id=$id, stamp=$stamp, shared=${shared.size}, deleted=$deleted)"
    }

    /**
     * The fingerprint of one row: 16 hex characters of SHA-256 over its shared values (as EventConflictGuard.fingerprintOf
     * normalises them: null and empty read the same, each trimmed), DELETED, and its guests sorted (address trimmed and in
     * lower case, type, relationship), so the order the provider lists them in changes nothing.
     */
    fun of(shared: List<String?>, deleted: Boolean, guests: Collection<Guest>): String {
        val text = StringBuilder(EventConflictGuard.fingerprintOf(shared))
            .append(SEPARATOR).append(if (deleted) '1' else '0')
        val sorted = guests.map { g ->
            "${g.email?.trim()?.lowercase().orEmpty()}$SEPARATOR${g.type}$SEPARATOR${g.relationship}"
        }.sorted()
        for (g in sorted) text.append(SEPARATOR).append(SEPARATOR).append(g)
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toString().toByteArray())
        return digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    /** Where each column of a state read is, -1 when the projection lacks it. */
    class Columns(val id: Int, val deleted: Int, val stamp: Int, val shared: IntArray)

    /** The columns of [names], a cursor's columnNames. _ID and DELETED are always selected. */
    fun columns(names: Array<String>): Columns {
        val c = Columns(
            id = names.indexOf(CalendarContract.Events._ID),
            deleted = names.indexOf(CalendarContract.Events.DELETED),
            stamp = names.indexOf(STAMP_COLUMN),
            shared = IntArray(EventConflictGuard.SHARED_COLUMNS.size) { names.indexOf(EventConflictGuard.SHARED_COLUMNS[it]) },
        )
        require(c.id >= 0 && c.deleted >= 0) { "the state read lost a required column" }
        return c
    }

    /**
     * The row at the cursor's position, by column name and type, as DirtyRowReader reads the dirty rows: the stamp only
     * when it is text, so a BLOB (which getString cannot read) or a number counts as no stamp; a shared value as getString
     * gives it (as EventConflictGuard.readSharedValues does), null for SQL NULL, and a fixed text for a BLOB, so a row no
     * reader can take apart never stops the run.
     */
    fun read(c: Columns, type: (Int) -> Int, text: (Int) -> String?, number: (Int) -> Long): RowState {
        fun value(i: Int): String? = when {
            i < 0 -> null
            else -> when (type(i)) {
                Cursor.FIELD_TYPE_NULL -> null
                Cursor.FIELD_TYPE_BLOB -> BLOB_VALUE
                else -> text(i)
            }
        }
        return RowState(
            id = number(c.id),
            stamp = if (c.stamp >= 0 && type(c.stamp) == Cursor.FIELD_TYPE_STRING) text(c.stamp) else null,
            shared = c.shared.map { value(it) },
            deleted = number(c.deleted) != 0L,
        )
    }

    /** A query on the phone's calendar: a ContentResolver's or a ContentProviderClient's. Null when it gave no cursor. */
    fun interface Query {
        fun run(uri: Uri, projection: Array<String>, selection: String, args: Array<String>): Cursor?
    }

    fun queryOf(provider: ContentProviderClient) = Query { uri, p, s, a -> provider.query(uri, p, s, a, null) }

    fun queryOf(resolver: ContentResolver) = Query { uri, p, s, a -> resolver.query(uri, p, s, a, null) }

    /** The rows [selection] picks, read with [STATE_COLUMNS]. Throws when the provider gives no cursor or fails. */
    fun readStates(q: Query, selection: String, args: Array<String>): List<RowState> {
        val out = ArrayList<RowState>()
        val cursor = q.run(CalendarContract.Events.CONTENT_URI, STATE_COLUMNS, selection, args)
            ?: throw IllegalStateException("no cursor for the event rows")
        cursor.use { c ->
            val cols = columns(c.columnNames)
            while (c.moveToNext()) out.add(read(cols, c::getType, c::getString, c::getLong))
        }
        return out
    }

    /** The states of rows [ids], CHUNK at a time. Throws as [readStates]. */
    fun readStatesOf(q: Query, ids: Collection<Long>): List<RowState> =
        ids.chunked(CHUNK).flatMap { chunk ->
            readStates(q, "${CalendarContract.Events._ID} IN (${chunk.joinToString(",") { "?" }})", chunk.map { it.toString() }.toTypedArray())
        }

    /** The guests of the rows [ids], by row. Throws when the provider gives no cursor or fails. */
    fun readGuests(q: Query, ids: Collection<Long>): Map<Long, List<Guest>> {
        val out = HashMap<Long, MutableList<Guest>>()
        for (chunk in ids.chunked(CHUNK)) {
            val cursor = q.run(
                CalendarContract.Attendees.CONTENT_URI,
                arrayOf(
                    CalendarContract.Attendees.EVENT_ID, CalendarContract.Attendees.ATTENDEE_EMAIL,
                    CalendarContract.Attendees.ATTENDEE_TYPE, CalendarContract.Attendees.ATTENDEE_RELATIONSHIP,
                ),
                "${CalendarContract.Attendees.EVENT_ID} IN (${chunk.joinToString(",") { "?" }})",
                chunk.map { it.toString() }.toTypedArray(),
            ) ?: throw IllegalStateException("no cursor for the guests")
            cursor.use { c ->
                while (c.moveToNext()) {
                    if (c.getType(0) != Cursor.FIELD_TYPE_INTEGER) continue
                    out.getOrPut(c.getLong(0)) { ArrayList() }.add(
                        Guest(
                            email = if (c.getType(1) == Cursor.FIELD_TYPE_STRING) c.getString(1) else null,
                            type = if (c.getType(2) == Cursor.FIELD_TYPE_INTEGER) c.getInt(2) else 0,
                            relationship = if (c.getType(3) == Cursor.FIELD_TYPE_INTEGER) c.getInt(3) else 0,
                        )
                    )
                }
            }
        }
        return out
    }

    /** The fingerprint of each of [states], their guests read once for all of them. Throws as [readGuests]. */
    fun fingerprints(q: Query, states: Collection<RowState>): Map<Long, String> {
        if (states.isEmpty()) return emptyMap()
        val guests = readGuests(q, states.map { it.id })
        return states.associate { it.id to of(it.shared, it.deleted, guests[it.id].orEmpty()) }
    }

    /**
     * The Local to Remote preparation's stamps: every event row of the calendars [calIds] (live rows and tombstones), with
     * [recordId] and its fingerprint, written as the sync adapter of [account] in batches, before the rows are marked
     * dirty. Returns how many rows took one. Throws when a read or a write fails: the preparation then stops before it
     * marks anything, and its record goes (FullResyncRecord.discard), so no row goes up under rules nobody can scope.
     */
    fun stampAll(resolver: ContentResolver, account: Account, calIds: List<Long>, recordId: String): Int {
        if (calIds.isEmpty()) return 0
        val q = queryOf(resolver)
        val states = readStates(
            q,
            "${CalendarContract.Events.CALENDAR_ID} IN (${calIds.joinToString(",") { "?" }})",
            calIds.map { it.toString() }.toTypedArray(),
        )
        var stamped = 0
        for (chunk in states.chunked(CHUNK)) {
            val ops = stampOps(account, chunk, fingerprints(q, chunk), recordId)
            if (ops.isEmpty()) continue
            stamped += resolver.applyBatch(CalendarContract.AUTHORITY, ops).sumOf { it.count ?: 0 }
        }
        return stamped
    }

    /** The sync adapter's writes of record [recordId]'s stamp into [states], each with its fingerprint in [prints]. */
    private fun stampOps(
        account: Account,
        states: Collection<RowState>,
        prints: Map<Long, String>,
        recordId: String,
    ): ArrayList<ContentProviderOperation> {
        val ops = ArrayList<ContentProviderOperation>(states.size)
        for (s in states) {
            val fp = prints[s.id] ?: continue
            ops.add(
                ContentProviderOperation.newUpdate(
                    SyncUtils.asCallerSyncAdapter(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, s.id), account)
                ).withValue(STAMP_COLUMN, FullResyncRecord.stamp(recordId, fp)).build()
            )
        }
        return ops
    }

    /**
     * The sync adapter's writes, as [account], that take the stamps off rows [ids] (STAMP_COLUMN set to NULL): for an answer
     * that releases a new event held in a shared calendar while a Local to Remote full re-sync is open (NewEventHoldActions:
     * Move, Publish; 2.2.10, review finding RV-1 of the round-2 merge), so the event goes up as any new event, with its
     * invitations, not as the re-sync's; and for "Keep mine" on a collision prompt (EventConflictReceiver, round 9), so the
     * phone's version goes up as in any sync, with its emails. Only for rows still as stamped
     * (FullResyncCalendar.stillPrepared, FullResyncCalendar.keepMineRows).
     */
    fun unstampOps(account: Account, ids: Collection<Long>): ArrayList<ContentProviderOperation> {
        val ops = ArrayList<ContentProviderOperation>(ids.size)
        for (id in ids) {
            ops.add(
                ContentProviderOperation.newUpdate(
                    SyncUtils.asCallerSyncAdapter(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id), account)
                ).withValue(STAMP_COLUMN, null).build()
            )
        }
        return ops
    }

    /**
     * Rows [ids] stamped with [recordId] and each one's fingerprint now, as the sync adapter of [account], CHUNK at a time:
     * rows this app wrote into a series still as the re-sync prepared it ([restamp], FullResyncCalendar.stampInserted;
     * B-092, 2.2.10). Returns how many took one. Throws when a read or a write fails.
     */
    fun stampRows(provider: ContentProviderClient, account: Account, ids: Collection<Long>, recordId: String): Int {
        val q = queryOf(provider)
        var stamped = 0
        for (chunk in ids.chunked(CHUNK)) {
            val states = readStatesOf(q, chunk)
            val ops = stampOps(account, states, fingerprints(q, states), recordId)
            if (ops.isEmpty()) continue
            stamped += provider.applyBatch(ops).sumOf { it.count ?: 0 }
        }
        return stamped
    }

    /**
     * Whether row [rowId]'s stamp names record [recordId] and still matches the row: read before this app writes into a
     * prepared row ([restamp]: the download writing Proton's newer version or a series' restored fields, an EXDATE update
     * writing its dates back). False when it does not, or cannot be read.
     */
    fun stillAsStamped(provider: ContentProviderClient, rowId: Long, recordId: String): Boolean = try {
        val q = queryOf(provider)
        val state = readStatesOf(q, listOf(rowId)).firstOrNull()
        val stamp = FullResyncRecord.stampOf(state?.stamp)
        state != null && stamp != null && stamp.first == recordId && fingerprints(q, listOf(state))[rowId] == stamp.second
    } catch (e: Exception) {
        false
    }

    /**
     * Row [rowId] stamped again with [recordId] and its fingerprint now, as the sync adapter of [account]: after this app
     * wrote into a row that was still as prepared (the download, Proton's newer version of a dirty row whose collision
     * check found only personal changes; since the B-092 review, also an EXDATE update writing its dates back into its
     * series and a series' restored fields given to a new occurrence), so the row still goes up as the re-sync's and mails
     * nobody. False when it could not be stamped: the row then goes up as in any sync, which sends nothing while it equals
     * Proton's copy.
     */
    fun restamp(provider: ContentProviderClient, account: Account, rowId: Long, recordId: String): Boolean = try {
        stampRows(provider, account, listOf(rowId), recordId) > 0
    } catch (e: Exception) {
        false
    }
}
