package me.proton.sync.backup

import android.accounts.Account
import android.accounts.AccountManager
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.CalendarContract.Attendees
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Reminders
import android.provider.ContactsContract.CommonDataKinds.GroupMembership
import android.provider.ContactsContract.CommonDataKinds.Im
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.DisplayPhoto
import android.provider.ContactsContract.Groups
import android.provider.ContactsContract.RawContacts
import androidx.preference.PreferenceManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.proton.sync.ProtonSyncApp
import me.proton.sync.RemoteDeletionGuard
import me.proton.sync.SyncConstants
import me.proton.sync.SyncLog
import me.proton.sync.calendar.CalendarRowClaims
import me.proton.sync.calendar.ICalUtils
import me.proton.sync.calendar.NewEventHoldStore
import me.proton.sync.contacts.ContactUploadRefusals
import me.proton.sync.contacts.ContactsMapper
import me.proton.sync.contacts.DataRow
import me.proton.sync.contacts.PhoneFields
import me.proton.sync.contacts.ShownFields
import me.proton.sync.contacts.filter.ContactFilterStore
import java.io.IOException
import java.io.OutputStream

/**
 * A copy of the app's contacts and events on this phone as files other apps and Proton can import (2.2.10). For the
 * screen shown when Android has lost the key that opens the app's data, or does not answer for it (the owner, 2026-12-21):
 * the user can save one before anything is set up again.
 *
 * It reads Android's contacts and calendar storage for the rows of the app's accounts, and writes to neither. The app's
 * database, sessions and keys and the network are not there then and are never asked. [unsynced] also reads the app's
 * lists of what stays on the phone alone, which no row says: they are in its plain settings, and those are there.
 *
 * The contacts are written as an upload writes them, in the phone's own form and with what an upload leaves out
 * (PhoneCopyContacts), the events from their raw columns (PhoneCopyEvents). Item by item (PhoneCopyChunks), so a large
 * address book with its photos never sits in memory, and one that cannot be written costs only itself.
 *
 * [writeContacts] and [writeEvents] throw when Android's storage cannot be read at all (no permission, no answer) or the
 * file not written: nothing was saved then, or not all of it, and the file is no copy. Neither closes its stream. The log
 * gets ids and counts.
 */
internal class PhoneCopyWriter(private val context: Context) {

    /** How many contacts or events are in the file, and how many could not be put there. */
    class Written(val written: Int, val failed: Int)

    /**
     * What Proton does not have as it is on this phone (PhoneCopyUnsynced): how many contacts and events were changed, made
     * or deleted here and wait to be sent, each null where nobody can tell, and whether others are [onlyHere], on this phone
     * alone, where no sync sends them. [noContacts], [noEvents]: a copy of them would hold nothing.
     */
    class Unsynced(val contacts: Int?, val events: Int?, val onlyHere: Boolean, val noContacts: Boolean = false, val noEvents: Boolean = false)

    /** Writes every contact of the app's address books to [out], as one file of vCards, their photos of the size [photos]. */
    suspend fun writeContacts(out: OutputStream, photos: PhoneCopySize.Photos = PhoneCopySize.Photos.AS_THEY_ARE): Written =
        withContext(Dispatchers.IO) { logged("contacts", contactsTo(out, photos) { ensureActive() }) }

    /** Writes every event of the calendars of the app's accounts to [out], as one iCalendar file. */
    suspend fun writeEvents(out: OutputStream): Written =
        withContext(Dispatchers.IO) { logged("events", eventsTo(out) { ensureActive() }) }

    /**
     * What is not on Proton yet (PhoneCopyUnsynced), the contacts and the events each for itself: without the permission for
     * one of them, or an answer from its storage, the other still says what it has. Where the sync of a kind that cannot be
     * read is switched off everywhere, nothing of it goes to Proton, and it counts as none: somebody who syncs contacts alone
     * has often declined the calendar. Throws nothing.
     */
    suspend fun unsynced(): Unsynced = withContext(Dispatchers.IO) {
        val contacts = counted("contacts", ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK, SyncConstants.AUTHORITY_CONTACTS, ::unsyncedContacts)
        val events = counted("events", ProtonSyncApp.ACCOUNT_TYPE, SyncConstants.AUTHORITY_CALENDAR, ::unsyncedEvents)
        val onlyHere = contacts?.onlyHere == true || events?.onlyHere == true
        SyncLog.i(
            TAG,
            "Not on Proton yet: ${contacts?.unsent ?: "?"} contact(s), ${events?.unsent ?: "?"} event(s)" +
                (if (onlyHere) "; others, or something of them, are only on this phone and stay there" else "")
        )
        Unsynced(contacts?.unsent, events?.unsent, onlyHere, noContacts = contacts?.items == 0, noEvents = events?.items == 0)
    }

    /** What [count] counts, or null when it could not and an account of [type] syncs [authority]. */
    private fun counted(what: String, type: String, authority: String, count: () -> PhoneCopyUnsynced.Count): PhoneCopyUnsynced.Count? = try {
        count()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val accounts = AccountManager.get(context).getAccountsByType(type)
        // No account: an Android just started may not know them yet.
        val off = accounts.isNotEmpty() && accounts.none { ContentResolver.getSyncAutomatically(it, authority) }
        SyncLog.w(TAG, "Cannot tell which $what are not on Proton yet: ${e.javaClass.simpleName}" + if (off) "; their sync is switched off, so none wait" else "")
        if (off) PhoneCopyUnsynced.NOTHING else null
    }

    private fun logged(what: String, count: Written): Written {
        val line = "Copy of the phone's $what: ${count.written} written, ${count.failed} could not be"
        if (count.failed > 0) SyncLog.w(TAG, line) else SyncLog.i(TAG, line)
        return count
    }

    /** What went wrong with single rows of one copy: the first few by their id, or a broken storage would fill the log. */
    private class Trouble {
        private var left = 20

        fun with(what: String, row: Long, reason: String) {
            if (left-- > 0) SyncLog.w(TAG, "Phone copy: $what $row $reason")
        }
    }

    // ---- Contacts ---------------------------------------------------------------------------------------------------

    private fun contactsTo(out: OutputStream, photos: PhoneCopySize.Photos, alive: () -> Unit): Written {
        val contacts = rows(RawContacts.CONTENT_URI, PhoneCopyContacts.COLUMNS, "$OURS AND ${RawContacts.DELETED} = 0", RawContacts._ID) {
            PhoneCopyContacts.Contact(it)
        }
        val groups = groups()
        val trouble = Trouble()
        val file = out.bufferedWriter()
        val count = PhoneCopyChunks.write(
            contacts, { it.id }, file, ::dataRows,
            text = { contact, rows ->
                val card = VCardRepair.write(PhoneCopyContacts.card(contact, rows, groups) { image(it, photos, trouble) })
                card.text ?: throw card.refusal ?: IllegalStateException("no text")
            },
            failed = { id, e -> trouble.with("contact", id, notWritten(e)) }, alive,
        )
        file.flush()
        return Written(count.written, count.failed)
    }

    private fun notWritten(e: Exception?) = "cannot be written (${e?.javaClass?.simpleName ?: "its rows are gone"})"

    /** The groups' names by row. Without them the contacts are still worth a file. */
    private fun groups(): Map<Long, String> = try {
        rows(Groups.CONTENT_URI, PhoneCopyContacts.GROUP_COLUMNS, OURS) { row ->
            row[Groups._ID]?.toLongOrNull()?.let { id -> PhoneCopyContacts.groupName(row)?.let { id to it } }
        }.filterNotNull().toMap()
    } catch (e: Exception) {
        SyncLog.w(TAG, "Phone copy: the contact groups cannot be read (${e.javaClass.simpleName}); the contacts go without them")
        emptyMap()
    }

    /** The data rows of the raw contacts [ids], each one's in the order they were written; none for a contact without any. */
    private fun dataRows(ids: List<Long>): Map<Long, List<DataRow>> {
        val columns = arrayOf(Data._ID, Data.RAW_CONTACT_ID, Data.MIMETYPE) + PhoneCopyContacts.DATA_COLUMNS
        val found = rows(Data.CONTENT_URI, columns, "${Data.RAW_CONTACT_ID} IN (${ids.joinToString(",")})", Data._ID) { row ->
            row[Data.RAW_CONTACT_ID]?.toLongOrNull() to DataRow(
                row[Data._ID]?.toLongOrNull() ?: 0L, row[Data.MIMETYPE].orEmpty(), PhoneCopyContacts.DATA_COLUMNS.associateWith { row[it] }
            )
        }.groupBy({ it.first }, { it.second })
        return ids.associateWith { found[it].orEmpty() }
    }

    /** The image of photo row [row] as [photos] has it: smaller, or none for Samsung's portrait. */
    private fun image(row: DataRow, photos: PhoneCopySize.Photos, trouble: Trouble): ByteArray? {
        val longest = photos.longestSide ?: return image(row, trouble)
        // The contact photo shows the same person, and Proton web only that one.
        if (row.photoKind == ShownFields.Kind.PORTRAIT) return null
        val full = image(row, trouble) ?: return null
        val small = ContactsMapper.scaledJpeg(full, longest)
        return if (small != null && small.size < full.size) small else full
    }

    /** The image of photo row [row]: the photo as it was set, else the small one kept in the row. Null when neither is there. */
    private fun image(row: DataRow, trouble: Trouble): ByteArray? {
        val file = PhoneCopyContacts.imageFile(row)
        val full = if (file == null) null else try {
            context.contentResolver.openAssetFileDescriptor(ContentUris.withAppendedId(DisplayPhoto.CONTENT_URI, file), "r")
                ?.use { it.createInputStream().use { image -> image.readBytes() } }
        } catch (e: Exception) {
            trouble.with("photo", row.id, "cannot be read at its full size (${e.javaClass.simpleName})")
            null
        }
        if (full != null && full.isNotEmpty()) return full
        return try {
            context.contentResolver.query(ContentUris.withAppendedId(Data.CONTENT_URI, row.id), arrayOf(Data.DATA15), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getBlob(0) else null }
        } catch (e: Exception) {
            trouble.with("photo", row.id, "cannot be read (${e.javaClass.simpleName}); its contact goes without")
            null
        }
    }

    private fun unsyncedContacts(): PhoneCopyUnsynced.Count {
        val contacts = rows(RawContacts.CONTENT_URI, PhoneCopyUnsynced.CONTACT_COLUMNS, OURS) { PhoneCopyUnsynced.Contact(it) }
        val manager = AccountManager.get(context)
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val books = manager.getAccountsByType(ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK)
        // An Android just started may not know the app's accounts yet: without them nobody knows what their lists hold.
        if (books.isEmpty() && contacts.isNotEmpty()) throw IOException("Android does not say whose contacts these are")
        val accounts = books.map { manager.getUserData(it, SyncConstants.EXTRA_PARENT_ACCOUNT_NAME) ?: it.name }
        return PhoneCopyUnsynced.contacts(
            contacts,
            refused = accounts.flatMapTo(HashSet()) { ContactUploadRefusals.refusedIds(prefs, it) },
            byRule = accounts.flatMapTo(HashSet()) { ContactFilterStore.keptLocalIds(context, it) },
            gone = accounts.flatMapTo(HashSet()) { RemoteDeletionGuard.unappliedIds(prefs, RemoteDeletionGuard.TYPE_CONTACTS, it) },
            own = contactsWithMore(contacts.mapTo(HashSet()) { it.id }),
            off = books.filter { !ContentResolver.getSyncAutomatically(it, SyncConstants.AUTHORITY_CONTACTS) }.mapTo(HashSet()) { it.name },
        )
    }

    /**
     * Which of [ours], the app's contacts, hold something no upload sends: a messenger entry, or a group made here that Proton does not have.
     * Told by their ids: the data rows' own account columns are gone for an app that targets Android 17 (SyncUtils.dataOf).
     */
    @Suppress("DEPRECATION")
    private fun contactsWithMore(ours: Set<Long>): Set<Long> {
        val messengers = rows(Data.CONTENT_URI, PhoneCopyUnsynced.MESSENGER_COLUMNS, "${Data.MIMETYPE} = '${Im.CONTENT_ITEM_TYPE}'") {
            if (PhoneCopyUnsynced.isMessenger(it)) it[Data.RAW_CONTACT_ID]?.toLongOrNull() else null
        }
        val groups = rows(Groups.CONTENT_URI, PhoneCopyUnsynced.GROUP_COLUMNS, OURS) {
            if (PhoneCopyUnsynced.isGroupOfThisPhone(it)) it[Groups._ID]?.toLongOrNull() else null
        }.filterNotNull()
        val members = if (groups.isEmpty()) emptyList() else {
            val inThem = "${Data.MIMETYPE} = '${GroupMembership.CONTENT_ITEM_TYPE}' AND ${GroupMembership.GROUP_ROW_ID} IN (${groups.joinToString(",")})"
            rows(Data.CONTENT_URI, arrayOf(Data.RAW_CONTACT_ID), inThem) { it[Data.RAW_CONTACT_ID]?.toLongOrNull() }
        }
        return (messengers + members).filterNotNull().filterTo(HashSet()) { it in ours }
    }

    // ---- Events -----------------------------------------------------------------------------------------------------

    private fun eventsTo(out: OutputStream, alive: () -> Unit): Written {
        val calendars = rows(Calendars.CONTENT_URI, PhoneCopyEvents.CALENDAR_COLUMNS, OURS) { PhoneCopyEvents.Calendar(it) }.associateBy { it.id }
        val plan = PhoneCopyEvents.plan(
            rows(Events.CONTENT_URI, PhoneCopyEvents.COLUMNS, "${inCalendars(calendars.keys)} AND ${Events.DELETED} = 0", Events._ID) {
                PhoneCopyEvents.Row(it)
            }
        )
        val trouble = Trouble()
        for (id in plan.failed) trouble.with("event", id, "cannot be written (its times or its rule cannot be read)")
        val stamp = ICalUtils.formatTimestamp(System.currentTimeMillis())
        val file = out.bufferedWriter()
        file.append(plan.head)
        val count = PhoneCopyChunks.write(
            plan.events, { it.row.id }, file, ::details,
            text = { event, details -> PhoneCopyEvents.text(event, details, calendars[event.row.calendarId], stamp) },
            failed = { id, e -> trouble.with("event", id, notWritten(e)) }, alive,
        )
        file.append(PhoneCopyEvents.END)
        file.flush()
        return Written(count.written, count.failed + plan.failed.size)
    }

    private fun details(ids: List<Long>): Map<Long, PhoneCopyEvents.Details> {
        val these = "IN (${ids.joinToString(",")})"
        val reminders = rows(Reminders.CONTENT_URI, PhoneCopyEvents.REMINDER_COLUMNS, "${Reminders.EVENT_ID} $these") { PhoneCopyEvents.Reminder(it) }
            .groupBy { it.eventId }
        val guests = rows(Attendees.CONTENT_URI, PhoneCopyEvents.GUEST_COLUMNS, "${Attendees.EVENT_ID} $these") { PhoneCopyEvents.Guest(it) }
            .groupBy { it.eventId }
        return rows(Events.CONTENT_URI, PhoneCopyEvents.TEXT_COLUMNS, "${Events._ID} $these") { row ->
            val id = row[Events._ID]?.toLongOrNull() ?: 0L
            id to PhoneCopyEvents.Details(row, reminders[id].orEmpty(), guests[id].orEmpty())
        }.toMap()
    }

    private fun unsyncedEvents(): PhoneCopyUnsynced.Count {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val removed = HashSet<Long>()
        val calendars = rows(Calendars.CONTENT_URI, arrayOf(Calendars._ID, Calendars.ACCOUNT_NAME, Calendars.CAL_SYNC1), OURS) {
            val id = it[Calendars._ID]?.toLongOrNull() ?: 0L
            if (CalendarRowClaims.keptFor(it[Calendars.CAL_SYNC1]) != null) removed += id
            id to it[Calendars.ACCOUNT_NAME]
        }.toMap()
        val accounts = calendars.values.filterNotNull().distinct()
        val off = accounts.filter { !ContentResolver.getSyncAutomatically(Account(it, ProtonSyncApp.ACCOUNT_TYPE), SyncConstants.AUTHORITY_CALENDAR) }
        return PhoneCopyUnsynced.events(
            rows(Events.CONTENT_URI, PhoneCopyUnsynced.EVENT_COLUMNS, inCalendars(calendars.keys)) { PhoneCopyUnsynced.Event(it) },
            held = accounts.flatMap { NewEventHoldStore.snapshot(prefs, it) },
            gone = accounts.flatMapTo(HashSet()) {
                RemoteDeletionGuard.pendingIds(prefs, RemoteDeletionGuard.TYPE_CALENDAR, it) + RemoteDeletionGuard.keptIds(prefs, RemoteDeletionGuard.TYPE_CALENDAR, it)
            },
            leaving = accounts.flatMapTo(HashSet()) { RemoteDeletionGuard.confirmedIds(prefs, RemoteDeletionGuard.TYPE_CALENDAR, it) },
            removed = removed,
            off = calendars.filterValues { it in off }.keys,
        )
    }

    private fun inCalendars(ids: Collection<Long>): String = "${Events.CALENDAR_ID} IN (${ids.joinToString(",")})"

    // ---- Reading ----------------------------------------------------------------------------------------------------

    /**
     * What [read] makes of each of the [columns] of [uri]'s rows that [selection] picks, in the order of [order]. A BLOB
     * where text belongs reads as none: only a program that claims to be a sync adapter can store one, and getString
     * throws on it. Throws when Android's storage gives no answer.
     */
    private fun <T> rows(uri: Uri, columns: Array<String>, selection: String, order: String? = null, read: (PhoneFields.Row) -> T): List<T> {
        val cursor = context.contentResolver.query(uri, columns, selection, null, order)
            ?: throw IOException("Android's storage gave no answer for ${uri.authority}")
        return cursor.use { c ->
            val at = columns.associateWith { c.getColumnIndexOrThrow(it) }
            val row = PhoneFields.Row { column ->
                val i = at.getValue(column)
                if (c.getType(i) == Cursor.FIELD_TYPE_BLOB) null else c.getString(i)
            }
            buildList { while (c.moveToNext()) add(read(row)) }
        }
    }

    private companion object {
        const val TAG = "PhoneCopy"

        /** The rows of the app's own accounts: the column has one name in every table read by it. */
        const val OURS = "${RawContacts.ACCOUNT_TYPE} IN ('${ProtonSyncApp.ACCOUNT_TYPE_ADDRESS_BOOK}', '${ProtonSyncApp.ACCOUNT_TYPE}')"
    }
}
