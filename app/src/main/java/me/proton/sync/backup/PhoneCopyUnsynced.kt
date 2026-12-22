package me.proton.sync.backup

import android.provider.CalendarContract.Events
import android.provider.ContactsContract.CommonDataKinds.Im
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.Groups
import android.provider.ContactsContract.RawContacts
import me.proton.sync.calendar.GuestExclusions
import me.proton.sync.calendar.NewEventHoldRules
import me.proton.sync.calendar.NewEventHoldRules.State
import me.proton.sync.contacts.ContactsMapper
import me.proton.sync.contacts.PhoneFields

/**
 * What this phone has that Proton does not have so, as far as the phone's own rows tell (PhoneCopyWriter.unsynced, 2.2.10):
 * what waits to be sent, and what is only here and goes up with no sync ([Count]). The two are told apart because the
 * recovery screen says of the first that it is uploaded once the user has signed in again (recovery.OnlyOnPhone): never of
 * a contact the user's own rule keeps from Proton. The app's database, which knows it all exactly, is not there when this
 * is asked, so what a row does not tell counts as not sent: a number too high worries, one too low loses something. Pure,
 * so that it is tested without a phone.
 *
 * A row is dirty (DIRTY) from an edit or a deletion on the phone until the sync that sends it. What is dirty for another
 * reason, or clean and still nowhere but here:
 *  - a contact a download could not finish (ContactsMapper.PARTIAL_WRITE_MARKER in SYNC4), which Proton has;
 *  - a contact made here that Proton refused, or that a filter rule keeps from it: its row is clean and marked like any
 *    other (ROWS_VERSION goes into SYNC2 and the UID into SYNC1 before it is sent, and a contact from before 2.2.10 can
 *    have neither), so the app's own lists of them say it (ContactUploadRefusals, ContactFilterStore). It is only here;
 *    a refused one the user has edited since goes up again;
 *  - what a contact holds that no upload sends: an instant messenger entry, and its place in a group made here that Proton
 *    does not have (ContactGroupLinks.PhoneGroup.onlyOnPhone), as on a plan without contact groups. The contact is on
 *    Proton, that part of it is only here. What the phone's maker adds to a contact says nothing to the user, nor here;
 *  - what was deleted on Proton and stays here, by the user's word or until the question about it is answered
 *    (RemoteDeletionGuard), edited here since or not, as nothing sends such an edit; and all there is in a calendar removed
 *    on Proton that stays here (calendar.CalendarRowClaims.keptFor), which sends nothing any more: only here. An event the
 *    user has let go ("Delete from phone") goes at the next sync, and is neither;
 *  - the cancelled occurrences the download adds to a series for each of Proton's exclusions: clean, or marked as changed
 *    by Samsung's calendar storage, and then named by the series' EXDATE column, which no calendar app writes when it
 *    cancels an occurrence (GuestExclusions.ownOf); and a guest's own (GuestExclusions.MARK), which Proton takes from
 *    nobody;
 *  - a new event another app wrote into a calendar somebody shared: it waits for the user's answer or stays on the phone
 *    for good, dirty all the while (NewEventHoldRules): only here;
 *  - an event without a Proton id (_SYNC_ID), which every download writes and every upload writes back: never sent. A
 *    clean one is one Proton refused for good, and only here;
 *  - what was changed or made in an account whose contacts or calendar sync the user switched off, which leaves it on the
 *    phone (SyncedDataRemover): only here, as nothing of it goes up while that is so.
 * The rows a Local to Remote full re-sync marked and did not get to send count too: the user asked for them to be sent.
 *
 * Not told at all, as nothing on the phone says it: an edit of an event Proton had refused for good, and one of a contact
 * Proton has that a filter rule held back. So the screen never says that everything is on Proton (OnlyOnPhone).
 */
internal object PhoneCopyUnsynced {

    /**
     * Of the phone's contacts, or of its events: how many are [unsent], changed, made or deleted here and not sent yet,
     * whether any other is [onlyHere], on this phone alone, where no sync sends it, and how many [items] a copy of them has.
     */
    class Count(val unsent: Int, val onlyHere: Boolean, val items: Int)

    /** None of either, and none on the phone. */
    val NOTHING = Count(0, false, 0)

    val CONTACT_COLUMNS = arrayOf(RawContacts._ID, RawContacts.ACCOUNT_NAME, RawContacts.DIRTY, RawContacts.DELETED, RawContacts.SYNC4)

    class Contact(columns: PhoneFields.Row) {
        val id: Long = columns[RawContacts._ID]?.toLongOrNull() ?: 0L
        val account: String? = columns[RawContacts.ACCOUNT_NAME]
        val dirty: Boolean = columns.isSet(RawContacts.DIRTY)
        val deleted: Boolean = columns.isSet(RawContacts.DELETED)
        val unfinished: Boolean = columns[RawContacts.SYNC4] == ContactsMapper.PARTIAL_WRITE_MARKER
    }

    /**
     * What of [contacts], every raw contact of the app's address books, Proton does not have so. [refused]: those Proton
     * refused until the app gave up; [byRule]: those a filter rule keeps from it, edited since or not. One of either that
     * was deleted needs nothing sent. [gone]: Proton's ids of the contacts deleted there that stay here. No row says which
     * they are, so any contact on the phone may be one: one of them deleted here since makes this say too much, not too
     * little. [own]: those that hold something no upload sends ([isMessenger], [isGroupOfThisPhone]). [off]: the address
     * books, by their account's name, whose sync is switched off.
     */
    fun contacts(contacts: List<Contact>, refused: Set<Long>, byRule: Set<Long>, gone: Set<String>, own: Set<Long>, off: Set<String>): Count {
        var unsent = 0
        var onlyHere = contacts.any { !it.deleted && (gone.isNotEmpty() || it.id in own) }
        for (contact in contacts) {
            val kept = contact.id in byRule || contact.id in refused
            when {
                contact.unfinished -> Unit
                contact.account in off -> if (!contact.deleted && (contact.dirty || kept)) onlyHere = true
                contact.deleted -> if (contact.dirty && !kept) unsent++
                contact.dirty && contact.id !in byRule -> unsent++
                kept -> onlyHere = true
            }
        }
        return Count(unsent, onlyHere, items = contacts.count { !it.deleted })
    }

    /** What [isMessenger] and [isGroupOfThisPhone] read. */
    @Suppress("DEPRECATION")
    val MESSENGER_COLUMNS = arrayOf(Data.RAW_CONTACT_ID, Im.DATA)
    val GROUP_COLUMNS = PhoneCopyContacts.GROUP_COLUMNS + arrayOf(Groups.SOURCE_ID, Groups.DIRTY)

    /** Whether an instant messenger row holds a name. */
    @Suppress("DEPRECATION")
    fun isMessenger(row: PhoneFields.Row): Boolean = !row[Im.DATA].isNullOrBlank()

    /** Whether group [row] was made on this phone and Proton does not have it (ContactGroupLinks.PhoneGroup.onlyOnPhone). */
    fun isGroupOfThisPhone(row: PhoneFields.Row): Boolean =
        PhoneCopyContacts.groupName(row) != null && row[Groups.SOURCE_ID].isNullOrBlank() && row.isSet(Groups.DIRTY)

    val EVENT_COLUMNS = arrayOf(
        Events._ID, Events.CALENDAR_ID, Events.DIRTY, Events.DELETED, Events._SYNC_ID, Events.ORIGINAL_ID, Events.ORIGINAL_SYNC_ID,
        Events.ORIGINAL_INSTANCE_TIME, Events.STATUS, Events.UID_2445, Events.EXDATE, Events.EVENT_TIMEZONE, Events.ALL_DAY,
        GuestExclusions.MARK_COLUMN,
    )

    class Event(columns: PhoneFields.Row) {
        val id: Long = columns[Events._ID]?.toLongOrNull() ?: 0L
        val calendarId: Long = columns[Events.CALENDAR_ID]?.toLongOrNull() ?: 0L
        val dirty: Boolean = columns.isSet(Events.DIRTY)
        val deleted: Boolean = columns.isSet(Events.DELETED)
        val onProton: Boolean = !columns[Events._SYNC_ID].isNullOrBlank()
        val syncId: String? = columns[Events._SYNC_ID]
        val originalId: Long? = columns[Events.ORIGINAL_ID]?.toLongOrNull()
        val originalSyncId: String? = columns[Events.ORIGINAL_SYNC_ID]?.takeIf { it.isNotBlank() }
        val instance: Long? = columns[Events.ORIGINAL_INSTANCE_TIME]?.toLongOrNull()
        val cancelled: Boolean = columns[Events.STATUS]?.toIntOrNull() == Events.STATUS_CANCELED
        val cancelledDate: Boolean = cancelled && (originalId != null || originalSyncId != null)
        val keptHere: Boolean = columns[GuestExclusions.MARK_COLUMN] == GuestExclusions.MARK
        val uid: String? = columns[Events.UID_2445]
        private val exdate: String? = columns[Events.EXDATE]
        private val zone: String = columns[Events.EVENT_TIMEZONE] ?: "UTC"
        private val allDay: Boolean = columns.isSet(Events.ALL_DAY)

        /** The occurrences its EXDATE column names, read once however many cancelled ones ask. */
        val excluded: Set<Long> by lazy(LazyThreadSafetyMode.NONE) { GuestExclusions.instantsOf(exdate, zone, allDay) }
    }

    /**
     * What of [events], every row of the app's calendars, Proton does not have so. [held]: the new events the app keeps from
     * Proton itself (NewEventHoldStore). [gone]: the ids of the events deleted on Proton that stay here, [leaving] of those
     * the user has let go, which the next sync takes, and [removed] the calendars; [off]: the calendars whose account's
     * calendar sync is switched off. An occurrence cancelled here is a change of its series, which counts once however many
     * of its days went; one changed here is as its series is where that is gone.
     */
    fun events(
        events: List<Event>, held: List<NewEventHoldRules.Entry>, gone: Set<String>, leaving: Set<String>, removed: Set<Long>, off: Set<Long>,
    ): Count {
        val byId = events.associateBy { it.id }
        val bySyncId = events.filter { it.onProton }.associateBy { it.calendarId to it.syncId }
        val rows = events.associateWith { e ->
            NewEventHoldRules.Row(e.id, e.calendarId, e.deleted, e.syncId, e.originalId, e.originalSyncId, e.uid, null, false)
        }
        val holdOf = NewEventHoldRules.seriesIndex(rows.values.toList(), held, emptySet())
        val unsent = HashSet<Long>()
        var onlyHere = false
        for ((event, row) in rows) {
            val state = holdOf(row)?.state
            val isHere = !event.deleted && !event.cancelled
            when {
                event.syncId in leaving || event.originalSyncId in leaving -> Unit
                state == State.WAITING || state == State.KEPT || event.calendarId in removed -> if (isHere) onlyHere = true
                event.syncId in gone || event.originalSyncId in gone -> if (isHere) onlyHere = true
                event.calendarId in off -> if (isHere && (event.dirty || !event.onProton)) onlyHere = true
                event.deleted -> if (event.onProton) unsent += event.id
                event.cancelledDate -> {
                    val series = event.originalId?.let { byId[it] } ?: bySyncId[event.calendarId to event.originalSyncId]
                    fun isProtons() = !event.onProton && event.instance in series?.excluded.orEmpty()
                    if (event.dirty && !event.keptHere && !isProtons()) unsent += series?.id ?: event.id
                }
                event.dirty -> unsent += event.id
                !event.onProton -> if (isHere) onlyHere = true
            }
        }
        return Count(unsent.size, onlyHere, items = events.count { !it.deleted && !it.cancelled })
    }

    private fun PhoneFields.Row.isSet(column: String): Boolean = (this[column]?.toLongOrNull() ?: 0L) != 0L
}
