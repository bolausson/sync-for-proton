package me.proton.sync.contacts

import android.accounts.Account
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.provider.ContactsContract.CommonDataKinds.GroupMembership
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.Groups
import me.proton.sync.SyncLog
import me.proton.sync.SyncUtils
import me.proton.sync.api.ProtonApiClient
import me.proton.sync.api.models.CreateContactBody
import me.proton.sync.api.models.CreateContactRequest
import me.proton.sync.api.models.CreateLabelRequest
import me.proton.sync.api.models.DeleteContactsRequest
import me.proton.sync.api.models.LabelContactEmailsRequest
import me.proton.sync.api.models.UpdateLabelRequest
import me.proton.sync.backup.BackupDependenciesEntryPoint
import me.proton.sync.calendar.ProtonColors
import me.proton.sync.db.daos.ContactSyncDao
import java.util.UUID

/**
 * The contact_fixture modes of 2.2.10's device checks (B-111, B-014, B-018, B-113), reached through
 * [ContactCardFixture.run] and so only from SyncSettingsActivity.handleDebugCommand, which refuses everything in a
 * release build. Like the rest of that fixture, every Proton call is limited to contact groups and contacts whose name
 * starts with [ContactCardFixture.PREFIX], and every phone write to the address book's groups of that name: no other
 * group or contact is read, logged or written. Made-up values only; logs ids, and the fixture's own names.
 */
internal object ContactGroupFixture {
    private const val TAG = "DebugCommand"
    private val PREFIX = ContactCardFixture.PREFIX

    /** Whether [mode] is one of these; ContactCardFixture routes them here. */
    fun handles(mode: String): Boolean = mode in MODES

    private val MODES = setOf(
        "proton-group", "proton-group-members", "proton-group-rename", "proton-group-delete",
        "phone-group-rename", "phone-group-delete", "phone-group-legacy", "phone-group-legacy-tombstone",
        "removal-fault", "delete-probe", "phone-delete", "name-owed", "groups",
    )

    suspend fun run(
        context: Context, account: Account, ab: Account, mode: String, shape: String?,
        deps: BackupDependenciesEntryPoint, dao: ContactSyncDao
    ) {
        val api = deps.apiClient()
        when (mode) {
            "proton-group" -> protonGroup(api, account)
            "proton-group-members" -> protonMembers(api, account, shape)
            "proton-group-rename" -> protonRename(api, account)
            "proton-group-delete" -> protonDelete(api, account)
            "phone-group-rename" -> phoneRename(context, ab)
            "phone-group-delete" -> phoneDelete(context, ab)
            "phone-group-legacy" -> phoneLegacy(context, ab, shape)
            "phone-group-legacy-tombstone" -> phoneLegacyTombstone(context, ab, shape)
            "removal-fault" -> removalFault(context, ab, shape)
            "delete-probe" -> deleteProbe(account, deps)
            "phone-delete" -> phoneContactsDelete(context, ab)
            "name-owed" -> nameOwed(context, account, ab, dao)
            "groups" -> show(context, account, ab, api)
        }
    }

    private suspend fun fixtureLabels(api: ProtonApiClient, account: Account) =
        api.getContactLabels(account.name).body()?.labels.orEmpty().filter { it.name.startsWith(PREFIX) }

    /** The fixture group made on Proton only, as Proton web makes a group: the phone gets it at the next sync. */
    private suspend fun protonGroup(api: ProtonApiClient, account: Account) {
        val response = api.createContactLabel(account.name, CreateLabelRequest(name = PREFIX, color = ProtonColors.ACCENT_HEX.first()))
        val id = (response.body()?.get("Label") as? Map<*, *>)?.get("ID")
        SyncLog.i(TAG, "contact_fixture proton-group: HTTP ${response.code()}, id $id")
    }

    /**
     * Every fixture contact put into the fixture group on Proton only ([shape] off: taken out of it; first: its first address alone), by its addresses, as Proton
     * web does it: a group given there right after an upload (R10B-REV-1).
     */
    private suspend fun protonMembers(api: ProtonApiClient, account: Account, shape: String?) {
        val off = shape == "off"
        val label = fixtureLabels(api, account).firstOrNull { it.name == PREFIX }
        val addresses = ContactCardFixture.protonFixtures(api, account.name).flatMap { contact ->
            api.getContact(account.name, contact.id).body()?.contact?.contactEmails.orEmpty().map { it.id }.let { if (shape == "first") it.take(1) else it }
        }
        if (label == null || addresses.isEmpty()) {
            SyncLog.w(TAG, "contact_fixture proton-group-members: group on Proton ${label?.id ?: "none"}, ${addresses.size} address(es) of fixture contacts")
            return
        }
        val request = LabelContactEmailsRequest(label.id, addresses)
        val response = if (off) api.unlabelContactEmails(account.name, request) else api.labelContactEmails(account.name, request)
        val done = if (off) "taken out of" else "put into"
        SyncLog.i(TAG, "contact_fixture proton-group-members: ${addresses.size} address(es) $done ${label.id}, HTTP ${response.code()}")
    }

    /** Each fixture group renamed on Proton only, with its own colour, as Proton web's group editor does. */
    private suspend fun protonRename(api: ProtonApiClient, account: Account) {
        val labels = fixtureLabels(api, account)
        if (labels.isEmpty()) { SyncLog.w(TAG, "contact_fixture proton-group-rename: no '$PREFIX' group on Proton"); return }
        for (label in labels) {
            val name = if (label.name == "$PREFIX renamed") PREFIX else "$PREFIX renamed"
            val code = api.updateContactLabel(account.name, label.id, UpdateLabelRequest(name = name, color = label.color ?: ProtonColors.ACCENT_HEX.first())).code()
            SyncLog.i(TAG, "contact_fixture proton-group-rename: ${label.id} '${label.name}' to '$name', HTTP $code")
        }
    }

    /** Each fixture group deleted on Proton only: the next sync removes it from the phone (B-111). */
    private suspend fun protonDelete(api: ProtonApiClient, account: Account) {
        val labels = fixtureLabels(api, account)
        if (labels.isEmpty()) { SyncLog.w(TAG, "contact_fixture proton-group-delete: no '$PREFIX' group on Proton"); return }
        for (label in labels) SyncLog.i(TAG, "contact_fixture proton-group-delete: ${label.id}, HTTP ${api.deleteContactLabel(account.name, label.id).code()}")
    }

    private fun phoneGroups(context: Context, ab: Account, deleted: Int): List<Pair<Long, String>> =
        context.contentResolver.query(
            Groups.CONTENT_URI, arrayOf(Groups._ID, Groups.TITLE),
            "${Groups.ACCOUNT_NAME} = ? AND ${Groups.ACCOUNT_TYPE} = ? AND ${Groups.DELETED} = ? AND ${Groups.TITLE} LIKE ?",
            arrayOf(ab.name, ab.type, deleted.toString(), "$PREFIX%"), null
        )?.use { c -> buildList { while (c.moveToNext()) add(c.getLong(0) to c.getString(1)) } }.orEmpty()

    /** Each fixture group renamed on the phone as a contacts app does (not as the sync adapter: Android marks it dirty). */
    private fun phoneRename(context: Context, ab: Account) {
        val groups = phoneGroups(context, ab, deleted = 0)
        if (groups.isEmpty()) { SyncLog.w(TAG, "contact_fixture phone-group-rename: no '$PREFIX' group on the phone"); return }
        for ((id, title) in groups) {
            val name = if (title == "$PREFIX phone renamed") PREFIX else "$PREFIX phone renamed"
            val n = context.contentResolver.update(
                ContentUris.withAppendedId(Groups.CONTENT_URI, id), ContentValues().apply { put(Groups.TITLE, name) }, null, null
            )
            SyncLog.i(TAG, "contact_fixture phone-group-rename: row $id '$title' to '$name', $n row(s)")
        }
    }

    /** Each fixture group deleted on the phone as a contacts app does: a tombstone the next sync sends to Proton. */
    private fun phoneDelete(context: Context, ab: Account) {
        val groups = phoneGroups(context, ab, deleted = 0)
        if (groups.isEmpty()) { SyncLog.w(TAG, "contact_fixture phone-group-delete: no '$PREFIX' group on the phone"); return }
        for ((id, title) in groups) {
            val n = context.contentResolver.delete(ContentUris.withAppendedId(Groups.CONTENT_URI, id), null, null)
            SyncLog.i(TAG, "contact_fixture phone-group-delete: row $id '$title', $n row(s)")
        }
    }

    /**
     * A group as 2.2.9 made one for a label (as the sync adapter, visible, no link), named "<prefix> legacy", with no
     * such group on Proton: what a group deleted in Proton web before 2.2.10 left behind. The next sync removes it. With
     * the shape members, the memberships of the live fixture group "<prefix>" move into it, as a group Proton web renamed
     * from "<prefix> legacy" before 2.2.10 left its members (B-111 review, 2.2.10): the next sync brings them back into
     * "<prefix>" (fetched again, or, with an unsent edit, given that group on the phone), and makes no "legacy" label.
     */
    private fun phoneLegacy(context: Context, ab: Account, shape: String?) {
        val uri = context.contentResolver.insert(SyncUtils.asCallerSyncAdapter(Groups.CONTENT_URI, ab), ContentValues().apply {
            put(Groups.ACCOUNT_NAME, ab.name); put(Groups.ACCOUNT_TYPE, ab.type); put(Groups.TITLE, "$PREFIX legacy")
            put(Groups.GROUP_VISIBLE, 1); put(Groups.SHOULD_SYNC, 1)
        })
        val row = uri?.let { ContentUris.parseId(it) }
        val moved = if (shape == "members" && row != null) {
            phoneGroups(context, ab, deleted = 0).filter { it.second == PREFIX }.sumOf { moveMembers(context, ab, it.first, row) }
        } else 0
        SyncLog.i(TAG, "contact_fixture phone-group-legacy: row $row, $moved membership(s) moved into it")
    }

    /**
     * Each live fixture group "<prefix>" as 2.2.9 left a group deleted on the phone whose label stayed on Proton (B-111
     * review, 2.2.10): a deleted row of its name, not linked, as a contacts app's deletion leaves one. Without a shape the
     * live group is unlinked as well and its memberships move into the deleted row, as 2.2.9's downloads wrote them there
     * (findOrCreateGroup matched it by name); with alone the live group goes instead (as the sync adapter, its
     * memberships with it), as when the user deleted it and 2.2.9 held the deletion back. The next sync deletes nothing on
     * Proton, removes the deleted row and brings the fixture contacts into a group linked to the label.
     */
    private fun phoneLegacyTombstone(context: Context, ab: Account, shape: String?) {
        val groups = phoneGroups(context, ab, deleted = 0).filter { it.second == PREFIX }
        if (groups.isEmpty()) { SyncLog.w(TAG, "contact_fixture phone-group-legacy-tombstone: no '$PREFIX' group on the phone"); return }
        val r = context.contentResolver
        val groupsUri = SyncUtils.asCallerSyncAdapter(Groups.CONTENT_URI, ab)
        for ((id, title) in groups) {
            val tomb = r.insert(groupsUri, ContentValues().apply {
                put(Groups.ACCOUNT_NAME, ab.name); put(Groups.ACCOUNT_TYPE, ab.type); put(Groups.TITLE, title)
                put(Groups.GROUP_VISIBLE, 1); put(Groups.SHOULD_SYNC, 1)
            })?.let { ContentUris.parseId(it) } ?: continue
            r.delete(ContentUris.withAppendedId(Groups.CONTENT_URI, tomb), null, null)
            if (shape == "alone") {
                val n = r.delete(groupsUri, "${Groups._ID} = ?", arrayOf(id.toString()))
                SyncLog.i(TAG, "contact_fixture phone-group-legacy-tombstone: deleted row $tomb '$title'; live row $id removed ($n)")
                continue
            }
            r.update(groupsUri, ContentValues().apply { putNull(Groups.SOURCE_ID); putNull(Groups.SYNC1) }, "${Groups._ID} = ?", arrayOf(id.toString()))
            SyncLog.i(
                TAG,
                "contact_fixture phone-group-legacy-tombstone: deleted row $tomb '$title' holding " +
                    "${moveMembers(context, ab, id, tomb)} membership(s); live row $id unlinked"
            )
        }
    }

    /** The memberships of group [from] moved to group [to], as the sync adapter (the contacts stay clean). */
    private fun moveMembers(context: Context, ab: Account, from: Long, to: Long): Int =
        context.contentResolver.update(
            SyncUtils.asCallerSyncAdapter(Data.CONTENT_URI, ab),
            ContentValues().apply { put(GroupMembership.GROUP_ROW_ID, to) },
            "${Data.MIMETYPE} = ? AND ${GroupMembership.GROUP_ROW_ID} = ?",
            arrayOf(GroupMembership.CONTENT_ITEM_TYPE, from.toString())
        )

    /**
     * on: removing the phone's fixture contacts (their raw contacts as now) fails, as a provider error would, until off
     * or the app's process ends (ContactRemovalFailures.debugFailing, B-018). Pair with proton-delete.
     */
    private fun removalFault(context: Context, ab: Account, shape: String?) {
        val ids = context.contentResolver.query(
            android.provider.ContactsContract.RawContacts.CONTENT_URI, arrayOf(android.provider.ContactsContract.RawContacts._ID),
            "${android.provider.ContactsContract.RawContacts.ACCOUNT_NAME} = ? AND ${android.provider.ContactsContract.RawContacts.ACCOUNT_TYPE} = ? AND " +
                "${android.provider.ContactsContract.RawContacts.DELETED} = 0 AND ${android.provider.ContactsContract.RawContacts.DISPLAY_NAME_PRIMARY} LIKE ?",
            arrayOf(ab.name, ab.type, "$PREFIX%"), null
        )?.use { c -> buildSet { while (c.moveToNext()) add(c.getLong(0)) } }.orEmpty()
        ContactRemovalFailures.debugFailing = if (shape == "on") ids else null
        SyncLog.i(TAG, "contact_fixture removal-fault ${if (shape == "on") "on for raw contacts $ids" else "off"}")
    }

    /**
     * B-014: a fixture contact made on Proton, then deleted twice, each answer read as the sync reads it
     * (ContactDeletionFailures.answerOf): the first should be deleted, the second tells what Proton answers for a contact
     * that is gone already. Logs the status, the contact's Code and the verdict.
     */
    private suspend fun deleteProbe(account: Account, deps: BackupDependenciesEntryPoint) {
        SyncUtils.ensureKeysUnlocked(account, deps.sessionManager()::signedInSession, deps.keyManager(), deps.apiClient(), TAG)
        val text = listOf("BEGIN:VCARD", "VERSION:4.0", "UID:urn:uuid:${UUID.randomUUID()}", "FN:$PREFIX probe", "END:VCARD").joinToString("\r\n")
        val cards = deps.contactDecryptor().encryptContactCards(account.name, text)
        val created = deps.apiClient().createContacts(account.name, CreateContactRequest(contacts = listOf(CreateContactBody(cards = cards))))
        val inner = ((created.body()?.get("Responses") as? List<*>)?.firstOrNull() as? Map<*, *>)?.get("Response") as? Map<*, *>
        val id = (inner?.get("Contact") as? Map<*, *>)?.get("ID") as? String
        if (id == null) { SyncLog.w(TAG, "contact_fixture delete-probe: no contact made (HTTP ${created.code()})"); return }
        for (attempt in 1..2) {
            val response = deps.apiClient().deleteContacts(account.name, DeleteContactsRequest(listOf(id)))
            val top = (response.body()?.get("Code") as? Number)?.toInt()
            val answer = if (response.isSuccessful) ContactDeletionFailures.answerOf(response.body(), id) else null
            SyncLog.i(
                TAG,
                "contact_fixture delete-probe $attempt: HTTP ${response.code()}, Code $top, contact Code ${answer?.code}, " +
                    "verdict ${answer?.verdict ?: "HTTP failure"}"
            )
        }
    }

    /**
     * B-014: the phone's fixture contacts deleted as a contacts app deletes them (a tombstone, not as the sync adapter):
     * the next sync sends each deletion and reads Proton's answer for that contact.
     */
    private fun phoneContactsDelete(context: Context, ab: Account) {
        val ids = ContactCardFixture.phoneFixtureIds(context, ab)
        if (ids.isEmpty()) { SyncLog.w(TAG, "contact_fixture phone-delete: no '$PREFIX' contact on the phone"); return }
        for (id in ids) {
            val n = context.contentResolver.delete(
                ContentUris.withAppendedId(android.provider.ContactsContract.RawContacts.CONTENT_URI, id), null, null
            )
            SyncLog.i(TAG, "contact_fixture phone-delete: raw $id, $n row(s); the next sync sends the deletion")
        }
    }

    /**
     * B-113: the phone's fixture contacts marked as not reached by an earlier re-apply of the name mode
     * (ContactNameReapply), as a pass whose key was missing leaves them: the next sync fetches and rewrites them, and
     * the mark goes. groups reports what is still marked.
     */
    private suspend fun nameOwed(context: Context, account: Account, ab: Account, dao: ContactSyncDao) {
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        val ids = ContactCardFixture.phoneFixtureIds(context, ab).mapNotNull { dao.getByAndroidId(account.name, it)?.protonContactId }
        ContactNameReapply.store(prefs, account.name, ContactNameReapply.owed(prefs, account.name) + ids)
        SyncLog.i(TAG, "contact_fixture name-owed: ${ids.size} fixture contact(s) marked; ${ContactNameReapply.owed(prefs, account.name).size} marked in all")
    }

    /** Read-only: the fixture groups on Proton and on the phone, with each phone group's link, and the marks above. */
    private suspend fun show(context: Context, account: Account, ab: Account, api: ProtonApiClient) {
        for (label in fixtureLabels(api, account)) SyncLog.i(TAG, "contact_fixture groups: Proton ${label.id} '${label.name}' colour ${label.color}")
        context.contentResolver.query(
            Groups.CONTENT_URI, arrayOf(Groups._ID, Groups.TITLE, Groups.SOURCE_ID, Groups.SYNC1, Groups.DELETED, Groups.DIRTY),
            "${Groups.ACCOUNT_NAME} = ? AND ${Groups.ACCOUNT_TYPE} = ? AND ${Groups.TITLE} LIKE ?",
            arrayOf(ab.name, ab.type, "$PREFIX%"), null
        )?.use { c ->
            while (c.moveToNext()) {
                SyncLog.i(
                    TAG,
                    "contact_fixture groups: phone row ${c.getLong(0)} '${c.getString(1)}' linked to ${c.getString(2)} " +
                        "as '${c.getString(3)}', deleted=${c.getInt(4)}, dirty=${c.getInt(5)}"
                )
            }
        }
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
        SyncLog.i(
            TAG,
            "contact_fixture groups: removal fault ${ContactRemovalFailures.debugFailing ?: "off"}; name mode owed for " +
                "${ContactNameReapply.owed(prefs, account.name).size} contact(s)"
        )
    }
}
