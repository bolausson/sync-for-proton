package me.proton.sync.contacts

import android.accounts.Account
import android.content.ContentProviderOperation
import android.content.ContentUris
import android.content.Context
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.Organization
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.Relation
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.RawContacts
import androidx.preference.PreferenceManager
import kotlinx.coroutines.delay
import me.proton.sync.SyncLog
import me.proton.sync.SyncPreferences
import me.proton.sync.SyncUtils
import me.proton.sync.api.models.CreateContactBody
import me.proton.sync.api.models.CreateContactRequest
import me.proton.sync.api.models.UpdateContactRequest
import me.proton.sync.backup.BackupDependenciesEntryPoint
import java.util.UUID

/**
 * Debug fixture contact_fixture start-over (2.2.10, R13-CON-1, R13-CON-2), reached only through [ContactCardFixture]: two
 * contacts as the first sync after a start-over finds them (StartOverContacts), without a key lost and a password typed again.
 * On the phone as 2.2.9 left them, clean and without a mapping; on Proton as 2.2.9 had sent them; and the account's mark:
 *  - "unsent", typed with everything that version never sent (UnsentDetails): the next sync leaves it there once, with all of it;
 *  - "made here", with the UID its upload gave it, renamed on Proton since and given another number: there once too, renamed.
 * The mark goes with that sync. Every other contact of the account has its mapping, and is not looked at. Made-up values only.
 */
internal object StartOverContactsFixture {
    private const val TAG = "DebugCommand"
    private val PREFIX = ContactCardFixture.PREFIX

    suspend fun run(context: Context, account: Account, ab: Account, deps: BackupDependenciesEntryPoint) {
        val unsent = onProton(
            account, deps, "urn:uuid:${UUID.randomUUID()}",
            "FN:$PREFIX unsent", "N:unsent;$PREFIX;;;", "TEL:+12025550130", "TEL;TYPE=beach house:+12025550131",
            "ADR;TYPE=home:;;Fixture Street 9;Sampletown;;;", "ORG:Fixture Company Two", "TITLE:Fixture title one", "TITLE:Fixture title two",
            "NICKNAME:Fixture Nick Two", "RELATED;TYPE=contact;VALUE=text:Fixture Relative",
        )
        onPhone(
            context, ab, "unsent", uid = null,
            row(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to "+12025550130", Phone.TYPE to Phone.TYPE_WORK_MOBILE, Data.IS_PRIMARY to 1, Data.IS_SUPER_PRIMARY to 1),
            row(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to "+12025550131", Phone.TYPE to Phone.TYPE_CUSTOM, Phone.LABEL to "Beach House"),
            row(
                StructuredPostal.CONTENT_ITEM_TYPE, StructuredPostal.STREET to "Fixture Street 9", StructuredPostal.CITY to "Sampletown",
                StructuredPostal.POBOX to "PO Box 9", StructuredPostal.NEIGHBORHOOD to "Apt 4", StructuredPostal.TYPE to StructuredPostal.TYPE_HOME
            ),
            row(Organization.CONTENT_ITEM_TYPE, Organization.COMPANY to "Fixture Company One", Organization.TITLE to "Fixture title one"),
            row(Organization.CONTENT_ITEM_TYPE, Organization.COMPANY to "Fixture Company Two", Organization.TITLE to "Fixture title two"),
            row(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "Fixture Nick One"),
            row(Nickname.CONTENT_ITEM_TYPE, Nickname.NAME to "Fixture Nick Two"),
            row(Relation.CONTENT_ITEM_TYPE, Relation.NAME to "Fixture Relative", Relation.TYPE to Relation.TYPE_MOTHER),
        )
        val uid = "urn:uuid:${UUID.randomUUID()}"
        val made = onProton(account, deps, uid, "FN:$PREFIX made here", "TEL;TYPE=cell:+12025550140")
        onPhone(context, ab, "made here", uid, row(Phone.CONTENT_ITEM_TYPE, Phone.NUMBER to "+12025550140", Phone.TYPE to Phone.TYPE_MOBILE))
        if (unsent == null || made == null) return
        // Past the seconds that count as the create itself (ContactsSyncAdapter.adoptPendingCreates).
        delay(8_000)
        val changed = card(uid, "FN:$PREFIX renamed since", "TEL;TYPE=cell:+12025550141")
        val code = deps.apiClient().updateContact(account.name, made, UpdateContactRequest(deps.contactDecryptor().encryptContactCards(account.name, changed))).code()
        PreferenceManager.getDefaultSharedPreferences(context).edit().putBoolean(SyncPreferences.startOverContactsKey(account.name), true).apply()
        SyncLog.i(TAG, "contact_fixture start-over: '$PREFIX unsent' ($unsent) and '$PREFIX made here' ($made, changed since: HTTP $code) as after a start-over; the next contacts sync judges them")
    }

    private fun card(uid: String, vararg lines: String): String =
        (listOf("BEGIN:VCARD", "VERSION:4.0", "UID:$uid") + lines + "END:VCARD").joinToString("\r\n")

    /** A contact with these [lines] made on Proton; its id, null when Proton refused it. */
    private suspend fun onProton(account: Account, deps: BackupDependenciesEntryPoint, uid: String, vararg lines: String): String? {
        SyncUtils.ensureKeysUnlocked(account, deps.sessionManager()::signedInSession, deps.keyManager(), deps.apiClient(), TAG)
        val cards = deps.contactDecryptor().encryptContactCards(account.name, card(uid, *lines))
        val response = deps.apiClient().createContacts(account.name, CreateContactRequest(contacts = listOf(CreateContactBody(cards = cards))))
        val inner = ((response.body()?.get("Responses") as? List<*>)?.firstOrNull() as? Map<*, *>)?.get("Response") as? Map<*, *>
        val id = (inner?.get("Contact") as? Map<*, *>)?.get("ID") as? String
        if (id == null) SyncLog.w(TAG, "contact_fixture start-over: HTTP ${response.code()}, Code ${(inner?.get("Code") as? Number)?.toInt()}; nothing made")
        return id
    }

    private fun row(mimeType: String, vararg columns: Pair<String, Any?>): Map<String, Any?> = mapOf(Data.MIMETYPE to mimeType, *columns)

    /** The contact on the phone, written as the sync adapter and left clean: Samsung's provider marks an added row as an edit. */
    private fun onPhone(context: Context, ab: Account, name: String, uid: String?, vararg rows: Map<String, Any?>) {
        val raw = SyncUtils.asCallerSyncAdapter(RawContacts.CONTENT_URI, ab)
        val ops = arrayListOf(
            ContentProviderOperation.newInsert(raw).withValue(RawContacts.ACCOUNT_NAME, ab.name).withValue(RawContacts.ACCOUNT_TYPE, ab.type)
                .withValue(RawContacts.SYNC1, uid).build()
        )
        for (columns in listOf(row(StructuredName.CONTENT_ITEM_TYPE, StructuredName.GIVEN_NAME to PREFIX, StructuredName.FAMILY_NAME to name)) + rows) {
            ops += ContentProviderOperation.newInsert(SyncUtils.asCallerSyncAdapter(Data.CONTENT_URI, ab)).withValueBackReference(Data.RAW_CONTACT_ID, 0)
                .apply { columns.forEach { (column, value) -> withValue(column, value) } }.build()
        }
        val id = ContentUris.parseId(context.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)[0].uri!!)
        context.contentResolver.update(ContentUris.withAppendedId(raw, id), android.content.ContentValues().apply { put(RawContacts.DIRTY, 0) }, null, null)
        SyncLog.i(TAG, "contact_fixture start-over: '$PREFIX $name' is raw contact $id")
    }
}
