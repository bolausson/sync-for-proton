package me.proton.sync.contacts

import android.accounts.Account
import android.content.ContentProviderClient
import android.content.ContentProviderOperation
import android.content.ContentUris
import android.content.ContentValues
import android.provider.ContactsContract.CommonDataKinds.GroupMembership
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.Groups
import android.provider.ContactsContract.RawContacts
import me.proton.sync.SyncUtils

/**
 * The group rows of an address book account, read and written for ContactGroupLinks (B-111, 2.2.10). Not suspend: the
 * contacts provider is called directly, and ContactsSyncAdapter keeps these calls off its large suspend functions.
 *
 * Every write goes through the Groups directory with a selection, as the sync adapter of [Account]: Android adds the
 * account to the selection then, so no row of another account is ever touched, and the selection also re-checks what
 * the plan saw (the title, the link, DELETED), so a change the user makes while a sync runs is not overwritten; the
 * next sync looks at it. A sync adapter's delete removes the row (no tombstone) and Android deletes the group's
 * memberships with it; its update leaves Groups.DIRTY alone. The one membership write ([addMemberships]) goes through
 * the Data directory as the same sync adapter, for raw contacts read as the account's own.
 *
 * Groups Android or a contacts app keeps for itself are never read, so never linked, renamed or removed: a system
 * group (SYSTEM_ID), a read-only one, the auto-add and the favourites group.
 */
internal object ContactGroupRows {

    private val PROJECTION = arrayOf(
        Groups._ID, Groups.TITLE, Groups.SOURCE_ID, Groups.SYNC1, Groups.DELETED, Groups.DIRTY, Groups.GROUP_VISIBLE
    )

    private const val OWN_GROUPS = "${Groups.ACCOUNT_NAME} = ? AND ${Groups.ACCOUNT_TYPE} = ? AND " +
        "IFNULL(${Groups.SYSTEM_ID}, '') = '' AND IFNULL(${Groups.GROUP_IS_READ_ONLY}, 0) = 0 AND " +
        "IFNULL(${Groups.AUTO_ADD}, 0) = 0 AND IFNULL(${Groups.FAVORITES}, 0) = 0"

    /** Every group row of [account] this app may manage, deleted ones included; null when the provider cannot be read. */
    fun read(provider: ContentProviderClient, account: Account): List<ContactGroupLinks.PhoneGroup>? = try {
        provider.query(Groups.CONTENT_URI, PROJECTION, OWN_GROUPS, arrayOf(account.name, account.type), null)?.use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        ContactGroupLinks.PhoneGroup(
                            rowId = c.getLong(0),
                            title = c.getString(1),
                            sourceId = c.getString(2)?.takeIf { it.isNotEmpty() },
                            syncedName = c.getString(3),
                            deleted = c.getInt(4) != 0,
                            dirty = c.getInt(5) != 0,
                            visible = c.getInt(6) != 0,
                        )
                    )
                }
            }
        }
    } catch (e: Exception) {
        null
    }

    private fun groups(account: Account) = SyncUtils.asCallerSyncAdapter(Groups.CONTENT_URI, account)

    /** "TITLE = ?" for a title, "TITLE IS NULL" for none, with its arguments. */
    private fun titleIs(title: String?): Pair<String, Array<String>> =
        if (title == null) "${Groups.TITLE} IS NULL" to emptyArray() else "${Groups.TITLE} = ?" to arrayOf(title)

    /**
     * Link group [ContactGroupLinks.Record.rowId] to its label (SOURCE_ID, and the label's name as last synced in SYNC1),
     * and give it the label's name when [ContactGroupLinks.Record.retitle]; only while its title is still the one the plan
     * read. Returns whether the row was written.
     */
    fun record(provider: ContentProviderClient, account: Account, r: ContactGroupLinks.Record): Boolean {
        val values = ContentValues().apply {
            put(Groups.SOURCE_ID, r.labelId)
            put(Groups.SYNC1, r.name)
            if (r.retitle) put(Groups.TITLE, r.name)
        }
        val (title, titleArgs) = titleIs(r.expectTitle)
        return provider.update(
            groups(account), values,
            "${Groups._ID} = ? AND ${Groups.DELETED} = 0 AND $title",
            arrayOf(r.rowId.toString(), *titleArgs)
        ) > 0
    }

    /** A new group for [label], linked from the start; its row id, or null when the provider made none. */
    fun create(provider: ContentProviderClient, account: Account, label: ContactGroupLinks.Label): Long? {
        val values = ContentValues().apply {
            put(Groups.ACCOUNT_NAME, account.name)
            put(Groups.ACCOUNT_TYPE, account.type)
            put(Groups.TITLE, label.name)
            put(Groups.SOURCE_ID, label.id)
            put(Groups.SYNC1, label.name)
            put(Groups.GROUP_VISIBLE, 1)
            put(Groups.SHOULD_SYNC, 1)
        }
        return provider.insert(groups(account), values)?.let { ContentUris.parseId(it) }
    }

    /** Remove the tombstone [rowId] (a group deleted on the phone): nothing is left to send for it. */
    fun purge(provider: ContentProviderClient, account: Account, rowId: Long): Int =
        provider.delete(groups(account), "${Groups._ID} = ? AND ${Groups.DELETED} = 1", arrayOf(rowId.toString()))

    /** Remove live group [rowId], still linked to [labelId], whose label is gone from Proton. */
    fun removeLinked(provider: ContentProviderClient, account: Account, rowId: Long, labelId: String): Int =
        provider.delete(
            groups(account),
            "${Groups._ID} = ? AND ${Groups.DELETED} = 0 AND ${Groups.SOURCE_ID} = ?",
            arrayOf(rowId.toString(), labelId)
        )

    /** Remove live group [rowId] this app made, still unlinked and not changed on the phone (ContactGroupLinks.legacyStale). */
    fun removeLegacy(provider: ContentProviderClient, account: Account, rowId: Long): Int =
        provider.delete(
            groups(account),
            "${Groups._ID} = ? AND ${Groups.DELETED} = 0 AND ${Groups.SOURCE_ID} IS NULL AND ${Groups.DIRTY} = 0",
            arrayOf(rowId.toString())
        )

    /**
     * Link the first live, unlinked group of [account] named [title] that was made on the phone (DIRTY = 1: Android marks
     * a group anyone but the sync adapter makes) to the label [labelId] the upload just made for it, so the next sync
     * knows it by its id. Returns whether a row was linked. Never a group this app made (DIRTY = 0) for a label of that
     * name that Proton web deleted or renamed before 2.2.10 (ContactGroupLinks.legacyStale), which an older row id put
     * first (B-111 review, 2.2.10): linked, it stayed for good with members Proton keeps in another group.
     */
    fun linkMadeOnPhone(provider: ContentProviderClient, account: Account, title: String, labelId: String): Boolean {
        val rowId = provider.query(
            Groups.CONTENT_URI, arrayOf(Groups._ID),
            "$OWN_GROUPS AND ${Groups.DELETED} = 0 AND ${Groups.SOURCE_ID} IS NULL AND ${Groups.DIRTY} = 1 AND ${Groups.TITLE} = ?",
            arrayOf(account.name, account.type, title),
            "${Groups._ID} ASC"
        )?.use { c -> if (c.moveToFirst()) c.getLong(0) else null } ?: return false
        return record(provider, account, ContactGroupLinks.Record(rowId, labelId, title, retitle = false, expectTitle = title))
    }

    private const val MEMBERS = "${Data.MIMETYPE} = ? AND ${GroupMembership.GROUP_ROW_ID} = ? AND " +
        "${RawContacts.ACCOUNT_NAME} = ? AND ${RawContacts.ACCOUNT_TYPE} = ?"

    /** The raw contacts of [account] in group [rowId]; null when the provider cannot be read. */
    fun members(provider: ContentProviderClient, account: Account, rowId: Long): Set<Long>? = try {
        provider.query(
            Data.CONTENT_URI, arrayOf(Data.RAW_CONTACT_ID), MEMBERS,
            arrayOf(GroupMembership.CONTENT_ITEM_TYPE, rowId.toString(), account.name, account.type), null
        )?.use { c -> buildSet { while (c.moveToNext()) add(c.getLong(0)) } }
    } catch (e: Exception) {
        null
    }

    /**
     * The raw contacts of [account] holding an edit not sent to Proton yet (DIRTY = 1, not deleted); null when the
     * provider cannot be read, which leaves every group an older version left where it is this sync.
     */
    fun editedRows(provider: ContentProviderClient, account: Account): Set<Long>? = try {
        provider.query(
            RawContacts.CONTENT_URI, arrayOf(RawContacts._ID),
            "${RawContacts.ACCOUNT_NAME} = ? AND ${RawContacts.ACCOUNT_TYPE} = ? AND ${RawContacts.DIRTY} = 1 AND ${RawContacts.DELETED} = 0",
            arrayOf(account.name, account.type), null
        )?.use { c -> buildSet { while (c.moveToNext()) add(c.getLong(0)) } }
    } catch (e: Exception) {
        null
    }

    /** The groups raw contact [rawContactId] of [account] is in; null when the provider cannot be read. */
    fun groupsOf(provider: ContentProviderClient, account: Account, rawContactId: Long): Set<Long>? = try {
        provider.query(
            Data.CONTENT_URI, arrayOf(GroupMembership.GROUP_ROW_ID),
            "${Data.MIMETYPE} = ? AND ${Data.RAW_CONTACT_ID} = ? AND ${RawContacts.ACCOUNT_NAME} = ? AND ${RawContacts.ACCOUNT_TYPE} = ?",
            arrayOf(GroupMembership.CONTENT_ITEM_TYPE, rawContactId.toString(), account.name, account.type), null
        )?.use { c -> buildSet { while (c.moveToNext()) add(c.getLong(0)) } }
    } catch (e: Exception) {
        null
    }

    /** Each raw contact of [account] that is in a group, with its groups; null when the provider cannot be read. */
    fun allMemberships(provider: ContentProviderClient, account: Account): Map<Long, Set<Long>>? = try {
        provider.query(
            Data.CONTENT_URI, arrayOf(Data.RAW_CONTACT_ID, GroupMembership.GROUP_ROW_ID),
            "${Data.MIMETYPE} = ? AND ${RawContacts.ACCOUNT_NAME} = ? AND ${RawContacts.ACCOUNT_TYPE} = ?",
            arrayOf(GroupMembership.CONTENT_ITEM_TYPE, account.name, account.type), null
        )?.use { c -> HashMap<Long, HashSet<Long>>().also { all -> while (c.moveToNext()) all.getOrPut(c.getLong(0)) { HashSet() }.add(c.getLong(1)) } }
    } catch (e: Exception) {
        null
    }

    /** The row ids of all groups on the phone, of whatever account; null when the provider cannot be read. */
    fun allRowIds(provider: ContentProviderClient): Set<Long>? = try {
        provider.query(Groups.CONTENT_URI, arrayOf(Groups._ID), null, null, null)
            ?.use { c -> buildSet { while (c.moveToNext()) add(c.getLong(0)) } }
    } catch (e: Exception) {
        null
    }

    private fun memberships(account: Account) = SyncUtils.asCallerSyncAdapter(Data.CONTENT_URI, account)

    /**
     * Add raw contact [rawContactId] of [account] to the groups [groupRowIds] (ContactGroupLinks.groupsToAdd), as the
     * sync adapter and in one batch: Android leaves the raw contact's DIRTY flag as it is, so its unsent edit still goes
     * up, now with those groups. Only for raw contacts read as the account's own (a row of [editedRows]). Returns whether
     * they were written.
     */
    fun addMemberships(provider: ContentProviderClient, account: Account, rawContactId: Long, groupRowIds: List<Long>): Boolean =
        changeMemberships(provider, account, rawContactId, groupRowIds, remove = emptyList())

    /**
     * Puts raw contact [rawContactId] of [account] into the groups [add] and takes it out of [remove], as the sync adapter and in one
     * batch, so its DIRTY flag stays as it is; with [onlyClean] only while no edit of it waits. Whether it was written.
     */
    fun changeMemberships(
        provider: ContentProviderClient, account: Account, rawContactId: Long, add: List<Long>, remove: List<Long>, onlyClean: Boolean = false
    ): Boolean = try {
        val ops = ArrayList<ContentProviderOperation>()
        if (onlyClean) ops += ContactsMapper.stillClean(rawContactId, account)
        for (groupRowId in remove) {
            ops += ContentProviderOperation.newDelete(memberships(account))
                .withSelection(
                    "${Data.MIMETYPE} = ? AND ${Data.RAW_CONTACT_ID} = ? AND ${GroupMembership.GROUP_ROW_ID} = ?",
                    arrayOf(GroupMembership.CONTENT_ITEM_TYPE, rawContactId.toString(), groupRowId.toString())
                ).build()
        }
        for (groupRowId in add) ops += membership(account, rawContactId, groupRowId)
        ops.isEmpty() || provider.applyBatch(ops).size == ops.size
    } catch (e: Exception) {
        false
    }

    private fun membership(account: Account, rawContactId: Long, groupRowId: Long): ContentProviderOperation =
        ContentProviderOperation.newInsert(memberships(account))
            .withValue(Data.RAW_CONTACT_ID, rawContactId)
            .withValue(Data.MIMETYPE, GroupMembership.CONTENT_ITEM_TYPE)
            .withValue(GroupMembership.GROUP_ROW_ID, groupRowId)
            .build()

    /**
     * What an upload puts into CATEGORIES for the live group [rowId] (ContactGroupLinks.categoryName); null for a group
     * deleted on the phone, which uploads none: a membership left in it must not bring the group back to Proton (B-110). One that cannot be read throws, so that
     * the edit waits: sent without the group, the contact left it on Proton for good.
     */
    fun categoryName(provider: ContentProviderClient, rowId: Long): String? = try {
        provider.query(
            Groups.CONTENT_URI, arrayOf(Groups.TITLE, Groups.SOURCE_ID, Groups.SYNC1),
            "${Groups._ID} = ? AND ${Groups.DELETED} = 0",
            arrayOf(rowId.toString()), null
        ).let { it ?: throw IllegalStateException("no cursor") }
            .use { c -> if (c.moveToFirst()) ContactGroupLinks.categoryName(c.getString(0), c.getString(1), c.getString(2)) else null }
    } catch (e: Exception) {
        throw android.os.RemoteException("The name of contact group $rowId could not be read (${e.javaClass.simpleName})")
    }
}
