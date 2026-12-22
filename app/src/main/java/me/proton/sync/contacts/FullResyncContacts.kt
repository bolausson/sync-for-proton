package me.proton.sync.contacts

import android.accounts.Account
import android.content.ContentProviderClient
import android.content.ContentValues
import android.provider.ContactsContract
import me.proton.sync.FullResyncRecord
import me.proton.sync.FullResyncRules
import me.proton.sync.FullResyncRuns
import me.proton.sync.SyncLog
import me.proton.sync.SyncUtils
import java.security.MessageDigest

/**
 * The contacts sync's side of a full re-sync's record (FullResyncRecord, B-092, 2.2.10): what a run applies entry by entry,
 * whoever started it. Non-suspend, so the contacts sync's suspend functions do not grow for it (the ART limits).
 *  - Remote to Local, contacts: before the upload, the contacts this run's download wrote that the phone marked as changed
 *    afterwards and that still hold what it wrote are settled (FullResyncRules.settledContacts); every other dirty contact,
 *    one the user edited since included, goes up as in any sync.
 *  - Remote to Local, groups: a group deleted or renamed on the phone before the press comes back as Proton has it, as
 *    the forced run did since B-111 (ContactGroupLinks.plan's takesProtons); a group deleted or renamed after the press is
 *    the user's change and goes to Proton.
 *  - Local to Remote: no rule of its own (every contact was marked and goes up as in any sync); its record only keeps
 *    Android's retries of the forced request running until the job is done.
 */
internal object FullResyncContacts {

    /** Contacts looked at and settled in one step: few, so that an edit made between the two has only milliseconds. */
    private const val CHUNK = 20

    /**
     * What a Remote to Local preparation keeps of linked group [g] (ContactGroupLinks: SOURCE_ID set): "<row id>:d" for a
     * deleted one, else "<row id>:<8 hex characters of SHA-256 of its title>" (no title is kept in preferences); null for
     * a group not linked to a Proton group, which the re-sync's rule never concerns.
     */
    fun groupState(g: ContactGroupLinks.PhoneGroup): String? {
        if (g.sourceId == null) return null
        if (g.deleted) return "${g.rowId}:d"
        val digest = MessageDigest.getInstance("SHA-256").digest(g.title.orEmpty().toByteArray())
        return "${g.rowId}:" + digest.take(4).joinToString("") { "%02x".format(it) }
    }

    /** The states of the linked groups of [groups], as a Remote to Local preparation stores them in its record. */
    fun groupSnapshot(groups: List<ContactGroupLinks.PhoneGroup>): Set<String> = groups.mapNotNullTo(HashSet()) { groupState(it) }

    /**
     * The group rows of [groups] that take Proton's side under [record]: only an open Remote to Local one, and only the
     * linked groups still as its preparation saw them, deleted or with the same title. A deletion or a rename made before
     * the press is undone from Proton, as the user asked; one made after it is theirs and goes to Proton, as in any sync.
     * With B-111 alone (2.2.10's first round) the forced run took Proton's side for every group, later changes too, and
     * any other run for none, so an interrupted re-sync sent a group deleted before the press to Proton as a deletion.
     */
    fun groupsTakingProtons(groups: List<ContactGroupLinks.PhoneGroup>, record: FullResyncRecord.Record?): Set<Long> {
        if (record == null || !record.remoteToLocal || record.groups.isEmpty()) return emptySet()
        return groups.filter { g -> groupState(g)?.let { it in record.groups } == true }.mapTo(HashSet()) { it.rowId }
    }

    /**
     * The Remote to Local settle of one run under [record], before its upload: the contacts of [account] dirty now that this
     * run's download wrote ([written], raw contact ids), that were not dirty when it started ([dirtyAtStart]) and that still
     * hold what it wrote ([untouched], asked right before; R10-REV-2) have their marks cleared as the sync adapter
     * (FullResyncRules.settledContacts). One line under [tag]. A read or a write that fails is logged and leaves the marks:
     * those contacts then go up once as in any sync, which loses nothing.
     */
    fun settle(
        provider: ContentProviderClient,
        account: Account,
        record: FullResyncRecord.Record,
        written: Set<Long>,
        dirtyAtStart: Set<Long>,
        tag: String,
        untouched: (Long) -> Boolean,
    ): Int {
        val rawContacts = SyncUtils.asCallerSyncAdapter(ContactsContract.RawContacts.CONTENT_URI, account)
        var cleared = 0
        val dirtyNow = ArrayList<Long>()
        try {
            provider.query(
                rawContacts,
                arrayOf(ContactsContract.RawContacts._ID),
                // Live rows: a deletion made on the phone keeps its mark, so the upload deletes the contact on Proton.
                "${ContactsContract.RawContacts.ACCOUNT_NAME} = ? AND ${ContactsContract.RawContacts.ACCOUNT_TYPE} = ? AND " +
                    "${ContactsContract.RawContacts.DIRTY} = 1 AND ${ContactsContract.RawContacts.DELETED} = 0",
                arrayOf(account.name, account.type),
                null
            )?.use { c -> while (c.moveToNext()) dirtyNow.add(c.getLong(0)) }
            val settled = FullResyncRules.settledContacts(dirtyNow, written, dirtyAtStart)
            for (some in settled.chunked(CHUNK)) {
                val chunk = some.filter(untouched)
                if (chunk.isEmpty()) continue
                cleared += provider.update(
                    rawContacts,
                    ContentValues().apply { put(ContactsContract.RawContacts.DIRTY, 0) },
                    "${ContactsContract.RawContacts._ID} IN (${chunk.joinToString(",") { "?" }}) AND " +
                        "${ContactsContract.RawContacts.DIRTY} = 1 AND ${ContactsContract.RawContacts.DELETED} = 0",
                    chunk.map { it.toString() }.toTypedArray()
                )
            }
        } catch (e: Exception) {
            SyncLog.w(tag, "Full re-sync record ${record.id} (contacts): the marks of the downloaded contacts could not all be settled (${e.javaClass.simpleName}); the rest go up as in any sync")
        }
        SyncLog.i(
            tag,
            "Full re-sync record ${record.id} (contacts, Remote to Local, prepared ${FullResyncRuns.minutesAgo(record.createdAt)} " +
                "min ago): $cleared contact(s) this sync downloaded and the phone marked as changed settled instead of " +
                "uploaded; ${dirtyNow.size - cleared} other changed contact(s) go up as in any sync"
        )
        return cleared
    }
}
