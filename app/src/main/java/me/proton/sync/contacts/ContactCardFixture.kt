package me.proton.sync.contacts

import android.accounts.Account
import android.content.ContentProviderOperation
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.GroupMembership
import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.Groups
import android.provider.ContactsContract.RawContacts
import kotlinx.coroutines.runBlocking
import me.proton.sync.SyncLog
import me.proton.sync.SyncUtils
import me.proton.sync.api.ProtonApiClient
import me.proton.sync.api.models.ContactCard
import me.proton.sync.api.models.ContactMeta
import me.proton.sync.api.models.CreateContactBody
import me.proton.sync.api.models.CreateContactRequest
import me.proton.sync.api.models.DeleteContactsRequest
import me.proton.sync.backup.BackupDependenciesEntryPoint
import me.proton.sync.calendar.ProtonColors
import me.proton.sync.crypto.ContactDecryptor
import me.proton.sync.db.daos.ContactSyncDao
import java.util.UUID

/**
 * Debug fixture contact_fixture (B-100), reached only from SyncSettingsActivity.handleDebugCommand, which refuses
 * everything in a release build. Throwaway contacts named [PREFIX] on Proton and on the phone, for B-100's device
 * checks without Proton web, and a read-only report of them. Every Proton call is limited to contacts whose name starts
 * with [PREFIX] and the group of that name, every phone write to the account's raw contacts whose display name does:
 * no other contact is read, logged or written. Made-up values only. Holds the account's contacts sync lock; request
 * the sync after its "contact_fixture" line.
 */
internal object ContactCardFixture {
    private const val TAG = "DebugCommand"
    const val PREFIX = "Sync fixture B-100"
    private val SHOWN = setOf("FN", "N", "EMAIL", "TEL", "NOTE", "CATEGORIES", "X-PM-ENCRYPT")

    fun run(
        context: Context, account: Account, ab: Account, mode: String, shape: String?,
        deps: BackupDependenciesEntryPoint, dao: ContactSyncDao
    ) {
        var started = false
        SyncUtils.withSyncLock("contacts", ab.name, TAG) {
            started = true
            runBlocking {
                when (mode) {
                    "proton" -> if (shape == "many") createManyOnProton(account, deps) else createOnProton(account, shape, deps)
                    "proton-delete" -> deleteOnProtonOnly(account, deps, dao)
                    "phone" -> createOnPhone(context, ab, shape)
                    "phone-add-email" -> addEmail(context, ab)
                    "phone-edit" -> editOnPhone(context, ab)
                    "phone-empty-number" -> emptyNumbers(context, ab)
                    "phone-old-record" -> oldRecord(context, account, ab, dao)
                    "refetch" -> refetch(context, account, ab, dao)
                    "show" -> show(context, account, ab, deps)
                    "clear" -> clear(context, account, ab, deps, dao)
                    else -> SyncLog.w(TAG, "contact_fixture: unknown mode '$mode'")
                }
            }
        }
        if (!started) SyncLog.w(TAG, "contact_fixture ignored: a contacts sync of '${account.name}' is running; try again after it")
    }

    private fun unlock(account: Account, deps: BackupDependenciesEntryPoint) =
        SyncUtils.ensureKeysUnlocked(account, deps.sessionManager().getSession(account), deps.keyManager(), deps.apiClient(), TAG)

    private suspend fun createOnProton(account: Account, shape: String?, deps: BackupDependenciesEntryPoint) {
        val lines = when (shape) {
            // A number as vCard 4 files other apps export write it
            "tel-uri" -> listOf("FN:$PREFIX tel", "TEL;VALUE=uri;TYPE=cell:tel:+1-555-0100")
            // As Proton web stores a contact with two names: FN sorted and numbered by PREF, no N
            "multi-fn" -> listOf("FN;PREF=1:$PREFIX preferred", "FN;PREF=2:$PREFIX other", "EMAIL;PREF=1:fixture-fn@example.com")
            // As web stores an address with an encryption setting: the setting tied to it by the group
            "email-pin" -> listOf("FN:$PREFIX pin", "item1.EMAIL;PREF=1:fixture-pin@example.com", "item1.X-PM-ENCRYPT:true")
            else -> { SyncLog.w(TAG, "contact_fixture proton: the shape is tel-uri, multi-fn or email-pin"); return }
        }
        val text = (listOf("BEGIN:VCARD", "VERSION:4.0", "UID:urn:uuid:${UUID.randomUUID()}") + lines + "END:VCARD").joinToString("\r\n")
        unlock(account, deps)
        val cards = deps.contactDecryptor().encryptContactCards(account.name, text)
        val response = deps.apiClient().createContacts(account.name, CreateContactRequest(contacts = listOf(CreateContactBody(cards = cards))))
        val inner = ((response.body()?.get("Responses") as? List<*>)?.firstOrNull() as? Map<*, *>)?.get("Response") as? Map<*, *>
        SyncLog.i(TAG, "contact_fixture proton $shape: HTTP ${response.code()}, Code ${(inner?.get("Code") as? Number)?.toInt()}, id ${(inner?.get("Contact") as? Map<*, *>)?.get("ID")}")
    }

    /** Ten plain contacts on Proton, for a deletion large enough to be held for the user's answer (RemoteDeletionGuard). */
    private suspend fun createManyOnProton(account: Account, deps: BackupDependenciesEntryPoint) {
        unlock(account, deps)
        val bodies = (1..10).map { n ->
            val text = listOf("BEGIN:VCARD", "VERSION:4.0", "UID:urn:uuid:${UUID.randomUUID()}", "FN:$PREFIX many $n", "END:VCARD")
                .joinToString("\r\n")
            CreateContactBody(cards = deps.contactDecryptor().encryptContactCards(account.name, text))
        }
        val response = deps.apiClient().createContacts(account.name, CreateContactRequest(contacts = bodies))
        SyncLog.i(TAG, "contact_fixture proton many: HTTP ${response.code()}, ${(response.body()?.get("Responses") as? List<*>)?.size} answer(s)")
    }

    /** The fixtures deleted on Proton only, the phone and the mappings left as they are: the next sync sees them gone. */
    private suspend fun deleteOnProtonOnly(account: Account, deps: BackupDependenciesEntryPoint, dao: ContactSyncDao) {
        val api = deps.apiClient()
        val ids = protonFixtures(api, account.name).map { it.id }
        if (ids.isEmpty()) { SyncLog.i(TAG, "contact_fixture proton-delete: none on Proton"); return }
        // Held for the user's answer only when large enough (RemoteDeletionGuard.isSuspicious): about 20 or fewer synced
        // contacts on the account, or every one gone.
        val mapped = dao.getAllByAccount(account.name).count { it.androidRawContactId != null }
        SyncLog.i(TAG, "contact_fixture proton-delete: $mapped contact(s) on the phone; the next sync " +
            if (me.proton.sync.RemoteDeletionGuard.isSuspicious(ids.size, mapped - ids.size, mapped)) "holds the deletion for the question"
            else "deletes them at once (too few for the question)")
        SyncLog.i(TAG, "contact_fixture proton-delete: ${ids.size} deleted on Proton only, HTTP ${api.deleteContacts(account.name, DeleteContactsRequest(ids)).code()}")
    }

    private fun newRow(mimeType: String) = ContentProviderOperation.newInsert(Data.CONTENT_URI)
        .withValueBackReference(Data.RAW_CONTACT_ID, 0).withValue(Data.MIMETYPE, mimeType)

    private fun createOnPhone(context: Context, ab: Account, shape: String?) {
        if (shape !in setOf("note-space", "email", "group", "group-noemail")) {
            SyncLog.w(TAG, "contact_fixture phone: the shape is note-space, email, group or group-noemail"); return
        }
        val ops = arrayListOf(
            ContentProviderOperation.newInsert(RawContacts.CONTENT_URI)
                .withValue(RawContacts.ACCOUNT_NAME, ab.name).withValue(RawContacts.ACCOUNT_TYPE, ab.type).build(),
            newRow(StructuredName.CONTENT_ITEM_TYPE).withValue(StructuredName.GIVEN_NAME, PREFIX)
                .withValue(StructuredName.FAMILY_NAME, shape).build(),
        )
        when (shape) {
            // Through 2.2.7 the encrypted card's signature failed Proton web's check for a long note folded at a space
            "note-space" -> ops += newRow(Note.CONTENT_ITEM_TYPE)
                .withValue(Note.NOTE, "Fixture note " + "word ".repeat(30) + "ending in a space ").build()
            "email" -> ops += newRow(Email.CONTENT_ITEM_TYPE).withValue(Email.ADDRESS, "fixture-one@example.com")
                .withValue(Email.TYPE, Email.TYPE_WORK).build()
            else -> {
                if (shape == "group") ops += newRow(Email.CONTENT_ITEM_TYPE).withValue(Email.ADDRESS, "fixture-group@example.com")
                    .withValue(Email.TYPE, Email.TYPE_WORK).build()
                ops += newRow(GroupMembership.CONTENT_ITEM_TYPE).withValue(GroupMembership.GROUP_ROW_ID, phoneGroup(context, ab)).build()
            }
        }
        val result = context.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
        SyncLog.i(TAG, "contact_fixture phone $shape: raw contact ${result[0].uri?.lastPathSegment}, uploads at the next sync")
    }

    private fun phoneGroup(context: Context, ab: Account): Long {
        val r = context.contentResolver
        r.query(
            Groups.CONTENT_URI, arrayOf(Groups._ID),
            "${Groups.ACCOUNT_NAME} = ? AND ${Groups.ACCOUNT_TYPE} = ? AND ${Groups.TITLE} = ? AND ${Groups.DELETED} = 0",
            arrayOf(ab.name, ab.type, PREFIX), null
        )?.use { if (it.moveToFirst()) return it.getLong(0) }
        val uri = r.insert(Groups.CONTENT_URI, ContentValues().apply {
            put(Groups.ACCOUNT_NAME, ab.name); put(Groups.ACCOUNT_TYPE, ab.type); put(Groups.TITLE, PREFIX)
        }) ?: error("the phone refused the fixture group")
        return ContentUris.parseId(uri)
    }

    private fun phoneFixtures(context: Context, ab: Account, cleanOnly: Boolean = false): List<Pair<Long, String>> =
        context.contentResolver.query(
            RawContacts.CONTENT_URI, arrayOf(RawContacts._ID, RawContacts.DISPLAY_NAME_PRIMARY),
            "${RawContacts.ACCOUNT_NAME} = ? AND ${RawContacts.ACCOUNT_TYPE} = ? AND ${RawContacts.DELETED} = 0 AND " +
                "${RawContacts.DISPLAY_NAME_PRIMARY} LIKE ?" + if (cleanOnly) " AND ${RawContacts.DIRTY} = 0" else "",
            arrayOf(ab.name, ab.type, "$PREFIX%"), null
        )?.use { c -> buildList { while (c.moveToNext()) add(c.getLong(0) to c.getString(1)) } }.orEmpty()

    private fun fixtureEndingWith(context: Context, ab: Account, suffix: String): Long? =
        phoneFixtures(context, ab).firstOrNull { it.second.endsWith(" $suffix") }?.first

    /** A second address on the phone's "email" and "pin" fixtures. */
    private fun addEmail(context: Context, ab: Account) {
        val targets = phoneFixtures(context, ab).filter { it.second.endsWith(" email") || it.second.endsWith(" pin") }
        if (targets.isEmpty()) { SyncLog.w(TAG, "contact_fixture phone-add-email: no '$PREFIX email' or '$PREFIX pin' on the phone"); return }
        for ((id, name) in targets) {
            context.contentResolver.insert(Data.CONTENT_URI, ContentValues().apply {
                put(Data.RAW_CONTACT_ID, id); put(Data.MIMETYPE, Email.CONTENT_ITEM_TYPE)
                put(Email.ADDRESS, "fixture-two@example.com"); put(Email.TYPE, Email.TYPE_HOME)
            })
            SyncLog.i(TAG, "contact_fixture phone-add-email: '$name' (raw $id), uploads at the next sync")
        }
    }

    private fun editOnPhone(context: Context, ab: Account) {
        for ((id, name) in phoneFixtures(context, ab)) {
            context.contentResolver.insert(Data.CONTENT_URI, ContentValues().apply {
                put(Data.RAW_CONTACT_ID, id); put(Data.MIMETYPE, Note.CONTENT_ITEM_TYPE); put(Note.NOTE, "Fixture edit")
            })
            SyncLog.i(TAG, "contact_fixture phone-edit: '$name' (raw $id), uploads at the next sync")
        }
    }

    /** The "tel" fixture as a download through 2.2.7 left it: its number rows empty, the contact clean. */
    private fun emptyNumbers(context: Context, ab: Account) {
        val id = fixtureEndingWith(context, ab, "tel") ?: run { SyncLog.w(TAG, "contact_fixture phone-empty-number: no '$PREFIX tel' on the phone"); return }
        val ops = arrayListOf(
            ContentProviderOperation.newUpdate(SyncUtils.asCallerSyncAdapter(Data.CONTENT_URI, ab))
                .withSelection("${Data.RAW_CONTACT_ID} = ? AND ${Data.MIMETYPE} = ?", arrayOf(id.toString(), Phone.CONTENT_ITEM_TYPE))
                .withValue(Phone.NUMBER, null).build(),
            ContentProviderOperation.newUpdate(SyncUtils.asCallerSyncAdapter(ContentUris.withAppendedId(RawContacts.CONTENT_URI, id), ab))
                .withValue(RawContacts.DIRTY, 0).build(),
        )
        val result = context.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
        SyncLog.i(TAG, "contact_fixture phone-empty-number: ${result[0].count} number(s) emptied on raw $id, dirty=${dirtyOf(context, id)}; sync only at dirty=0")
    }

    /**
     * The "preferred" multi-fn fixture as 2.2.7 left it after a download: the phone showing Proton's least preferred
     * name and the sync record naming it (the merge kept the last FN).
     */
    private suspend fun oldRecord(context: Context, account: Account, ab: Account, dao: ContactSyncDao) {
        val id = fixtureEndingWith(context, ab, "preferred") ?: run { SyncLog.w(TAG, "contact_fixture phone-old-record: no '$PREFIX preferred' on the phone"); return }
        val old = "$PREFIX other"
        val ops = arrayListOf(
            ContentProviderOperation.newUpdate(SyncUtils.asCallerSyncAdapter(Data.CONTENT_URI, ab))
                .withSelection("${Data.RAW_CONTACT_ID} = ? AND ${Data.MIMETYPE} = ?", arrayOf(id.toString(), StructuredName.CONTENT_ITEM_TYPE))
                .withValue(StructuredName.DISPLAY_NAME, old).build(),
            ContentProviderOperation.newUpdate(SyncUtils.asCallerSyncAdapter(ContentUris.withAppendedId(RawContacts.CONTENT_URI, id), ab))
                .withValue(RawContacts.DIRTY, 0).build(),
        )
        context.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
        val mapping = dao.getByAndroidId(account.name, id)
        if (mapping != null) dao.upsert(mapping.copy(serverFn = old))
        SyncLog.i(TAG, "contact_fixture phone-old-record: raw $id shows '$old', record ${if (mapping != null) "set" else "MISSING"}, dirty=${dirtyOf(context, id)}")
    }

    private fun dirtyOf(context: Context, rawId: Long): Int? =
        context.contentResolver.query(
            ContentUris.withAppendedId(RawContacts.CONTENT_URI, rawId), arrayOf(RawContacts.DIRTY), null, null, null
        )?.use { if (it.moveToFirst()) it.getInt(0) else null }

    private suspend fun refetch(context: Context, account: Account, ab: Account, dao: ContactSyncDao) {
        for ((id, name) in phoneFixtures(context, ab, cleanOnly = true)) {
            val mapping = dao.getByAndroidId(account.name, id) ?: continue
            dao.upsert(mapping.copy(lastModified = 0L))
            SyncLog.i(TAG, "contact_fixture refetch: '$name' downloads at the next sync")
        }
    }

    private suspend fun protonFixtures(api: ProtonApiClient, accountName: String): List<ContactMeta> {
        val found = mutableListOf<ContactMeta>()
        var page = 0
        while (true) {
            val contacts = api.getContacts(accountName, page = page, pageSize = 100).body()?.contacts ?: break
            found += contacts.filter { it.name.startsWith(PREFIX) }
            if (contacts.size < 100) break
            page++
        }
        return found
    }

    private suspend fun show(context: Context, account: Account, ab: Account, deps: BackupDependenciesEntryPoint) {
        unlock(account, deps)
        val api = deps.apiClient()
        val km = deps.keyManager()
        val labels = api.getContactLabels(account.name).body()?.labels.orEmpty().associateBy { it.id }
        val onProton = protonFixtures(api, account.name)
        SyncLog.i(TAG, "contact_fixture show: ${onProton.size} on Proton; the address book's Contacts settings: " +
            me.proton.sync.backup.AccountProvisioner.describeContactsSettings(context, ab))
        for (header in onProton) {
            val detail = api.getContact(account.name, header.id).body()?.contact ?: continue
            SyncLog.i(TAG, "  Proton '${header.name}' (${header.id})")
            for (card in detail.cards) {
                val encrypted = card.type == ContactCard.TYPE_ENCRYPTED || card.type == ContactCard.TYPE_ENCRYPTED_AND_SIGNED
                val text = try {
                    if (encrypted) km.decrypt(account.name, card.data) else card.data
                } catch (e: Exception) {
                    SyncLog.w(TAG, "    card type ${card.type}: no key ring to read it (${e.javaClass.simpleName})"); continue
                }
                // As Proton web checks it: the signed card without trailing spaces and tabs, the encrypted one as decrypted
                val covered = if (card.type == ContactCard.TYPE_SIGNED) ContactDecryptor.withoutTrailingSpaces(text) else text
                val verdict = card.signature?.let { if (km.verifySignature(account.name, covered, it)) "valid" else "INVALID" } ?: "none"
                SyncLog.i(TAG, "    card type ${card.type}, signature $verdict")
                text.lines().filter { it.substringBefore(":").substringBefore(";").substringAfter('.').uppercase() in SHOWN }
                    .forEach { SyncLog.i(TAG, "      [$it]") }
            }
            val groupIds = (header.labelIds.orEmpty() + detail.contactEmails.orEmpty().flatMap { it.labelIds.orEmpty() }).toSet()
            if (groupIds.isEmpty()) SyncLog.i(TAG, "    in no group")
            for (id in groupIds) {
                val label = labels[id]
                SyncLog.i(TAG, "    group '${label?.name}' colour ${label?.color}, one of Proton's: ${label?.color?.uppercase() in ProtonColors.ACCENT_HEX}")
            }
        }
        for ((id, name) in phoneFixtures(context, ab)) {
            val rows = context.contentResolver.query(
                Data.CONTENT_URI, arrayOf(Data.MIMETYPE, Data.DATA1), "${Data.RAW_CONTACT_ID} = ?", arrayOf(id.toString()), null
            )?.use { c -> buildList { while (c.moveToNext()) add(c.getString(0) to c.getString(1)) } }.orEmpty()
            fun of(mime: String) = rows.filter { it.first == mime }.map { it.second ?: "(empty)" }
            val groups = of(GroupMembership.CONTENT_ITEM_TYPE).map { rowId ->
                context.contentResolver.query(Groups.CONTENT_URI, arrayOf(Groups.TITLE), "${Groups._ID} = ?", arrayOf(rowId), null)
                    ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            }
            SyncLog.i(TAG, "  phone '$name' (raw $id, dirty=${dirtyOf(context, id)}): numbers ${of(Phone.CONTENT_ITEM_TYPE)}, addresses ${of(Email.CONTENT_ITEM_TYPE).size}, groups $groups")
        }
    }

    private suspend fun clear(context: Context, account: Account, ab: Account, deps: BackupDependenciesEntryPoint, dao: ContactSyncDao) {
        val api = deps.apiClient()
        val ids = protonFixtures(api, account.name).map { it.id }
        if (ids.isNotEmpty()) {
            SyncLog.i(TAG, "contact_fixture clear: ${ids.size} deleted on Proton, HTTP ${api.deleteContacts(account.name, DeleteContactsRequest(ids)).code()}")
        }
        ids.forEach { dao.deleteByProtonId(account.name, it) }
        api.getContactLabels(account.name).body()?.labels.orEmpty().filter { it.name == PREFIX }.forEach {
            SyncLog.i(TAG, "contact_fixture clear: group deleted on Proton, HTTP ${api.deleteContactLabel(account.name, it.id).code()}")
        }
        val r = context.contentResolver
        for ((id, name) in phoneFixtures(context, ab)) {
            dao.getByAndroidId(account.name, id)?.let { dao.deleteByProtonId(account.name, it.protonContactId) }
            r.delete(SyncUtils.asCallerSyncAdapter(ContentUris.withAppendedId(RawContacts.CONTENT_URI, id), ab), null, null)
            SyncLog.i(TAG, "contact_fixture clear: '$name' removed from the phone")
        }
        r.delete(
            SyncUtils.asCallerSyncAdapter(Groups.CONTENT_URI, ab),
            "${Groups.ACCOUNT_NAME} = ? AND ${Groups.ACCOUNT_TYPE} = ? AND ${Groups.TITLE} = ?", arrayOf(ab.name, ab.type, PREFIX)
        )
        SyncLog.i(TAG, "contact_fixture clear: done")
    }
}
