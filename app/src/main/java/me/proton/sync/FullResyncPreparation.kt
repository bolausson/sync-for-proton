package me.proton.sync

import android.accounts.Account
import android.content.Context
import android.provider.ContactsContract
import androidx.preference.PreferenceManager
import me.proton.sync.contacts.ContactGroupRows
import me.proton.sync.contacts.FullResyncContacts

/**
 * The records a full re-sync's preparation writes (FullResyncRecord, B-092, 2.2.10), for the settings screen's two
 * directions and for a backup restored over an account already on the phone, which wipes and downloads it the same way
 * (ImportManager; the owner, 2026-12-19). Each type's record is written before the preparation changes anything of that
 * type, marked ready just before its forced request (or the restore's first sync) is asked for, and removed again when
 * the preparation fails before it changed anything of that type. One whose type was changed when the preparation failed
 * stays, marked ready, so the next clean sync of it, which finishes the job, also ends it. Lines go to "UserAction".
 */
internal object FullResyncPreparation {

    private const val TAG = "UserAction"

    /** One preparation's records, by type, the types it has started to change, and those already marked ready. */
    class Prepared(val accountName: String, val direction: String) {
        val records = LinkedHashMap<String, FullResyncRecord.Record>()
        val changed = HashSet<String>()
        val ready = HashSet<String>()

        /** The record of [type], which [open] wrote. */
        fun recordOf(type: String): FullResyncRecord.Record = records.getValue(type)

        /** Called just before the preparation's first change of [type]: from then on a failure keeps its record. */
        fun changing(type: String) {
            changed += type
        }
    }

    /**
     * What a full re-sync of [requested] ("contacts", "calendar" or "all") covers: the types whose sync is switched on,
     * each only where Android lets the app read and write it ([contactsAllowed], [calendarAllowed]). Null when nothing is left.
     * Without the contacts permission the preparation stopped at the phone's contact groups, so a re-sync of everything never got
     * to the calendar (review finding U1-2); 2.2.9 reloaded it. Without the calendar's it took the contacts off the phone and
     * stopped before it asked for them again (CAL-UPG-4).
     */
    fun sectionOf(requested: String, contactsOn: Boolean, calendarOn: Boolean, contactsAllowed: Boolean, calendarAllowed: Boolean): String? {
        val contacts = (requested == "contacts" || requested == "all") && contactsOn && contactsAllowed
        val calendar = (requested == "calendar" || requested == "all") && calendarOn && calendarAllowed
        return if (contacts && calendar) "all" else if (contacts) "contacts" else if (calendar) "calendar" else null
    }

    /** The record types a preparation of [section] ("contacts", "calendar" or "all") covers. */
    fun typesOf(section: String): List<String> = buildList {
        if (section == "contacts" || section == "all") add(FullResyncRecord.TYPE_CONTACTS)
        if (section == "calendar" || section == "all") add(FullResyncRecord.TYPE_CALENDAR)
    }

    /**
     * The records of [section]'s types for [account] in [prepared]'s direction, written into [prepared], each replacing an
     * older one of its type. A Remote to Local contacts record keeps the states of the linked phone groups of
     * [addressBook] (FullResyncContacts.groupSnapshot), read here, before anything changes. Throws when a record cannot
     * be stored, or when those groups cannot be read and [groupsRequired]: the records written so far go first
     * ([failed]), and the caller stops with its failure message. A restore ([groupsRequired] false) goes on without them,
     * logged: a phone whose contacts cannot be read (no permission) syncs no contacts either.
     */
    fun open(
        context: Context,
        prepared: Prepared,
        account: Account,
        addressBook: Account,
        section: String,
        groupsRequired: Boolean = true,
    ) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val direction = prepared.direction
        try {
            for (type in typesOf(section)) {
                val groups = if (type == FullResyncRecord.TYPE_CONTACTS && direction == SyncPreferences.FORCED_RESYNC_REMOTE_TO_LOCAL) {
                    groupSnapshot(context, addressBook) ?: if (groupsRequired) {
                        throw IllegalStateException("the phone's contact groups could not be read")
                    } else {
                        SyncLog.w(TAG, "The contact groups of '${account.name}' could not be read: its record keeps none, so groups sync as in any sync")
                        emptySet()
                    }
                } else emptySet()
                val opened = FullResyncRecord.open(prefs, account.name, type, direction, System.currentTimeMillis(), groups)
                prepared.records[type] = opened.record
                SyncLog.i(
                    TAG,
                    "Full re-sync record ${opened.record.id} ($type, ${opened.record.directionLabel}) opened for '${account.name}'" +
                        (if (groups.isNotEmpty()) " with ${groups.size} linked contact group(s)" else "") +
                        (opened.replaced?.let { "; it replaces record ${it.id} (${it.directionLabel}), whose remaining entries sync as in any sync" } ?: "")
                )
            }
        } catch (e: Exception) {
            failed(context, prepared)
            prepared.records.clear()
            throw e
        }
    }

    /** The linked phone groups' states (FullResyncContacts.groupSnapshot), or null when they cannot be read. */
    private fun groupSnapshot(context: Context, addressBook: Account): Set<String>? = try {
        context.contentResolver.acquireContentProviderClient(ContactsContract.AUTHORITY)?.use {
            ContactGroupRows.read(it, addressBook)
        }?.let { FullResyncContacts.groupSnapshot(it) }
    } catch (e: Exception) {
        null
    }

    /** [type]'s preparation has finished: its record is ready, just before its request is asked for. */
    fun ready(context: Context, prepared: Prepared, type: String) {
        val record = prepared.records[type] ?: return
        prepared.ready += type
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        if (!FullResyncRecord.markReady(prefs, prepared.accountName, type, record.id, System.currentTimeMillis())) {
            SyncLog.w(TAG, "Full re-sync record ${record.id} ($type) of '${prepared.accountName}' was replaced during its preparation")
        }
    }

    /** Every type's preparation has finished ([ready]). */
    fun readyAll(context: Context, prepared: Prepared) {
        for (type in prepared.records.keys) ready(context, prepared, type)
    }

    /**
     * The preparation failed. A type it changed nothing of loses its record (its stamps, if any, name no open record and
     * are inert); a type it had begun to change keeps it, marked ready, so the first clean sync of it finishes the job
     * under it and ends it (a calendar Local to Remote one once no row it prepared that the sync's upload took is still
     * waiting, FullResyncCalendar.preparedLeft; one that cannot be read keeps it); a type already ready (its request was
     * asked for) is left as it is. Nothing when no record was opened.
     */
    fun failed(context: Context, prepared: Prepared) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        for ((type, record) in prepared.records) {
            when (onFailure(prepared, type)) {
                OnFailure.LEAVE -> Unit
                OnFailure.READY -> {
                    ready(context, prepared, type)
                    SyncLog.w(TAG, "Full re-sync record ${record.id} ($type) of '${prepared.accountName}' stays after the failed preparation: the next sync finishes the job under it")
                }
                OnFailure.DISCARD -> if (FullResyncRecord.discard(prefs, prepared.accountName, type, record.id)) {
                    SyncLog.i(TAG, "Full re-sync record ${record.id} ($type) of '${prepared.accountName}' removed: its preparation failed before it changed anything")
                }
            }
        }
    }

    /** What a failed preparation does with [type]'s record ([failed]). */
    enum class OnFailure { LEAVE, READY, DISCARD }

    /**
     * [failed]'s rule for [type] of [prepared]: one already ready is left as it is (its request was asked for, and a later
     * ready time would keep a run that started meanwhile from ending it), one whose rows were changed is marked ready, and
     * one nothing was changed of is discarded.
     */
    fun onFailure(prepared: Prepared, type: String): OnFailure = when (type) {
        in prepared.ready -> OnFailure.LEAVE
        in prepared.changed -> OnFailure.READY
        else -> OnFailure.DISCARD
    }
}
