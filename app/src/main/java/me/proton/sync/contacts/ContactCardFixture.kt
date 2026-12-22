package me.proton.sync.contacts

import android.accounts.Account
import android.content.ContentProviderOperation
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Event
import android.provider.ContactsContract.CommonDataKinds.GroupMembership
import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Organization
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.Photo
import android.provider.ContactsContract.CommonDataKinds.Relation
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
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
import me.proton.sync.crypto.ContactCardResign
import me.proton.sync.crypto.ContactCardSignature
import me.proton.sync.crypto.ContactDecryptor
import me.proton.sync.crypto.KeyManager
import me.proton.sync.crypto.VCardLines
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
    private val SHOWN = setOf(
        "FN", "N", "EMAIL", "TEL", "ADR", "NOTE", "CATEGORIES", "X-PM-ENCRYPT", "TITLE", "ROLE", "ORG", "NICKNAME", "RELATED",
        "PHOTO", "X-SIP", "X-ABDATE", "URL", "BDAY", "ANNIVERSARY", "X-ABLABEL", "X-SOCIALPROFILE", "KIND"
    )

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
                    "phone-clear-po-box" -> clearPoBox(context, ab)
                    "phone-clear-job" -> clearJob(context, ab)
                    "phone-label" -> setLabels(context, ab, shape)
                    "phone-old-rows" -> oldRows(context, ab)
                    "phone-cut" -> cutOnPhone(context, account, ab, deps, dao, dirty = shape == "dirty")
                    "phone-old-record" -> oldRecord(context, account, ab, dao)
                    "phone-only" -> onlyOnPhone(context, ab)
                    "refetch" -> refetch(context, account, ab, dao)
                    "record-ahead" -> recordAhead(context, account, ab, deps, dao)
                    "lose-answer" -> loseAnswer(context, account, ab, dao)
                    "name-mode" -> setNameMode(context, account, shape)
                    "conflict" -> pressConflict(context, account, shape, deps, ab, dao)
                    "show" -> show(context, account, ab, deps, dao)
                    "clear" -> clear(context, account, ab, deps, dao)
                    "start-over" -> StartOverContactsFixture.run(context, account, ab, deps)
                    // 2.2.10's device checks of groups, deletions, removals and the name mode (B-111, B-014, B-018, B-113).
                    else -> if (ContactGroupFixture.handles(mode)) ContactGroupFixture.run(context, account, ab, mode, shape, deps, dao)
                    else SyncLog.w(TAG, "contact_fixture: unknown mode '$mode'")
                }
            }
        }
        if (!started) SyncLog.w(TAG, "contact_fixture ignored: a contacts sync of '${account.name}' is running; try again after it")
    }

    private fun unlock(account: Account, deps: BackupDependenciesEntryPoint) =
        SyncUtils.ensureKeysUnlocked(account, deps.sessionManager()::signedInSession, deps.keyManager(), deps.apiClient(), TAG)

    private suspend fun createOnProton(account: Account, shape: String?, deps: BackupDependenciesEntryPoint) {
        val lines = when (shape) {
            // A number as vCard 4 files other apps export write it
            "tel-uri" -> listOf("FN:$PREFIX tel", "TEL;VALUE=uri;TYPE=cell:tel:+1-555-0100")
            // As Proton web stores a contact with two names: FN sorted and numbered by PREF, no N
            "multi-fn" -> listOf("FN;PREF=1:$PREFIX preferred", "FN;PREF=2:$PREFIX other", "EMAIL;PREF=1:fixture-fn@example.com")
            // Two addresses, for a group that holds one of them (proton-group-members first; B-125)
            "two-addresses" -> listOf("FN:$PREFIX two", "item1.EMAIL;PREF=1:fixture-two-a@example.com", "item2.EMAIL;PREF=2:fixture-two-b@example.com")
            // As web stores an address with an encryption setting: the setting tied to it by the group
            "email-pin" -> listOf("FN:$PREFIX pin", "item1.EMAIL;PREF=1:fixture-pin@example.com", "item1.X-PM-ENCRYPT:true")
            // B-100: a note folded after a space, so a line of the encrypted card ends in one (signed as through 2.2.7 below)
            // (2.2.10: with an address, so that proton-group-members takes it: the re-sign must leave its groups on Proton alone)
            "resign-legacy", "resign-foreign" -> listOf(
                "FN:$PREFIX ${shape.removePrefix("resign-")}", "EMAIL;PREF=1:fixture-${shape}@example.com",
                "NOTE:Fixture note folded after a space ", " continued after the fold"
            )
            // B-120: the same setting, which the signed card's signature below does not cover
            "pin-foreign" -> listOf("FN:$PREFIX pin foreign", "item1.EMAIL;PREF=1:fixture-pin-foreign@example.com", "item1.X-PM-ENCRYPT:true")
            // B-120 (the second review): the same setting in a signed card signed as through 2.2.7 (below), its name ending
            // in a no-break space, which Proton's web keeps in the text it checks and those versions trimmed before signing
            "pin-legacy" -> listOf("FN:$PREFIX pin legacy\u00A0", "item1.EMAIL;PREF=1:fixture-pin-legacy@example.com", "item1.X-PM-ENCRYPT:true")
            // 2.2.10 (R7C-LISTED-FIELDS): two job titles, roles and organisations (the first of two units) and a nickname of
            // two values beside another, as web and an export from another service store them; the phone holds the first
            // of each, and a phone edit deleted the others through 2.2.9
            "listed" -> listOf(
                "FN:$PREFIX listed", "TITLE:Fixture title one", "TITLE:Fixture title two", "ROLE:Fixture role one",
                "ROLE:Fixture role two", "ORG:Fixture Company One;Unit A;Unit B", "ORG:Fixture Company Two",
                "NICKNAME:Fixture One,Fixture Two", "NICKNAME:Fixture Three",
            )
            // 2.2.10 (R7C-RELATED-FORM): relations as web keeps them (a name as a URI, TYPE=spouse, no VALUE), of a type no
            // phone type holds, as text, and a URI without a type; through 2.2.9 a phone edit sent each as text, the second
            // as "contact"
            "related" -> listOf(
                "FN:$PREFIX related", "RELATED;TYPE=spouse:Fixture Spouse", "RELATED;TYPE=co-worker:Fixture Coworker",
                "RELATED;VALUE=text;TYPE=friend:Fixture Friend", "RELATED:urn:uuid:${UUID.randomUUID()}",
            )
            // 2.2.10 (R7C-PO-BOX): an address with a post office box, an extended address and a second street line, of
            // which the phone shows the first two since 2.2.10 (no download up to 2.2.9 wrote them)
            "po-box" -> listOf("FN:$PREFIX po box", "ADR;TYPE=home:PO Box 7;Building B;Fixture Street 1,Second line;Sampletown;;12345;Sampleland")
            // 2.2.10 (R8C-REV-3, R8C-REV-9): labels of a number, an address and an email address, a second SIP address
            // and a date with a label, none of which a download up to 2.2.9 showed
            "labels" -> listOf(
                "FN:$PREFIX labels", "TEL;TYPE=Reception:+12025550110", "item1.EMAIL;TYPE=School:fixture-labels@example.com",
                "ADR;TYPE=Workshop:;;Fixture Street 2;Sampletown;;12345;Sampleland", "X-SIP:fixture-one@example.com",
                "X-SIP:fixture-two@example.com", "X-ABDATE;X-ABLABEL=Graduation:2001-06-30",
            )
            // 2.2.10: what a phone edit of something else leaves as it is: a name of several parts, a number and a website
            // with more than the phone holds, a label another program ties to the number by its group, the birthday as web
            // writes it (sent as text, web shows bare digits), and that program's own field
            "forms" -> listOf(
                "FN:$PREFIX forms", "N:forms;$PREFIX;Middle,Second;;Jr.,M.D.", "item3.TEL;TYPE=cell,voice:+12025550120", "item3.X-ABLABEL:Front desk",
                "URL;TYPE=work:https://example.com/fixture", "BDAY:19900215", "ANNIVERSARY:20100601",
                "X-SOCIALPROFILE;TYPE=example:https://example.com/fixture-profile",
            )
            // 2.2.10 (R8C-REV-5): three photos, of which the phone shows the first; the last is a link
            "photos" -> listOf(
                "FN:$PREFIX photos", "PHOTO;PREF=1:${jpegUri(android.graphics.Color.RED)}", "PHOTO;PREF=2:${jpegUri(android.graphics.Color.BLUE)}",
                "PHOTO;PREF=3:https://example.com/fixture.jpg",
            )
            // 2.2.11: one larger and finer than a phone keeps (PhotoLikeness), then phone-old-rows makes its record an older version's
            "big-photo" -> listOf("FN:$PREFIX big photo", "PHOTO;PREF=1:${bigPhotoUri()}")
            "photo-link" -> listOf("FN:$PREFIX photo link", "PHOTO:https://example.com/fixture.jpg")
            // 2.2.10: what web makes of an iCloud file (WebAddress, ContactsMapper.isPlainImage): each address one list, the
            // second as another save in web leaves it, the third with two semicolons in its street, the photo its Base64 text
            // alone, and a company's KIND
            "imported" -> listOf(
                "FN:$PREFIX imported", "KIND:org", "ITEM1.ADR;TYPE=\"HOME,pref\";PREF=1:,,Fixture Street 1\\nRear House,Sampletown,Region,12345,Sampleland",
                "ITEM1.X-ABADR:de", "ITEM2.ADR;TYPE=WORK;PREF=2:,,Fixture Way 2, Floor 3,Sampletown,,12345,Sampleland,,,,,,",
                "ITEM3.ADR;PREF=3:,,Fixture Lane 3; Rear; Left,Sampletown,,12345,Sampleland",
                "PHOTO;ENCODING=b;TYPE=JPEG;VALUE=binary;PREF=1:${jpegUri(android.graphics.Color.GREEN).substringAfter(",")}",
            )
            else -> {
                SyncLog.w(TAG, "contact_fixture proton: the shape is tel-uri, multi-fn, two-addresses, email-pin, resign-legacy, resign-foreign, pin-foreign, pin-legacy, listed, related, po-box, labels, forms, photos, big-photo, photo-link or imported")
                return
            }
        }
        val text = (listOf("BEGIN:VCARD", "VERSION:4.0", "UID:urn:uuid:${UUID.randomUUID()}") + lines + "END:VCARD").joinToString("\r\n")
        unlock(account, deps)
        val cards = when (shape) {
            "resign-legacy", "resign-foreign", "pin-foreign", "pin-legacy" -> unvouchedCards(account.name, text, shape, deps.keyManager())
            else -> deps.contactDecryptor().encryptContactCards(account.name, text)
        }
        val response = deps.apiClient().createContacts(account.name, CreateContactRequest(contacts = listOf(CreateContactBody(cards = cards))))
        val inner = ((response.body()?.get("Responses") as? List<*>)?.firstOrNull() as? Map<*, *>)?.get("Response") as? Map<*, *>
        SyncLog.i(TAG, "contact_fixture proton $shape: HTTP ${response.code()}, Code ${(inner?.get("Code") as? Number)?.toInt()}, id ${(inner?.get("Contact") as? Map<*, *>)?.get("ID")}")
    }

    /** A detailed picture of 1600 by 1200 pixels as web keeps a photo: waves of colour, a dark disc, a bright bar, fine lines. */
    private fun bigPhotoUri(): String {
        val bitmap = android.graphics.Bitmap.createBitmap(1600, 1200, android.graphics.Bitmap.Config.ARGB_8888)
        val pixels = IntArray(1600 * 1200) { i ->
            val x = i % 1600
            val y = i / 1600
            fun wave(a: Double, b: Double) = (128 + 90 * kotlin.math.sin(x / a + y / b)).toInt()
            when {
                (x - 640) * (x - 640) + (y - 600) * (y - 600) < 90_000 -> android.graphics.Color.rgb(40, 30, 60)
                x > 1280 && y > 360 -> android.graphics.Color.rgb(240, 230, if (y % 6 < 2) 20 else 120)
                else -> android.graphics.Color.rgb(wave(140.0, 420.0), wave(500.0, 130.0), wave(90.0, 900.0))
            }
        }
        bitmap.setPixels(pixels, 0, 1600, 0, 0, 1600, 1200)
        val out = java.io.ByteArrayOutputStream()
        bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, out)
        bitmap.recycle()
        return "data:image/jpeg;base64," + android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP)
    }

    /** A small one-colour image as web keeps a photo: a data URI. */
    private fun jpegUri(color: Int): String {
        val bitmap = android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        val out = java.io.ByteArrayOutputStream()
        bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, out)
        bitmap.recycle()
        return "data:image/jpeg;base64," + android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP)
    }

    /**
     * Cards of [text] whose signatures do not cover all they hold, split as the app's card code splits a contact
     * (ContactDecryptor.cardTexts): resign-legacy signs the encrypted card as versions up to 2.2.7 signed it, over its text
     * with each line's end trimmed (ContactCardResign.legacySignedText, B-100); resign-foreign the same, with a line put
     * into the encrypted text after signing, as content a server put in would be; pin-foreign signs the signed card over
     * its text without the encryption setting, as a server adding one would leave it (B-120); pin-legacy signs the signed
     * card as those versions signed it, over its text with each line's end trimmed, which Proton's web does not verify for
     * a line ending in a no-break space while the user's own key signed its setting (the second B-120 review). Every other
     * signature as the app makes it.
     */
    private fun unvouchedCards(accountName: String, text: String, shape: String, km: KeyManager): List<ContactCard> {
        val texts = ContactDecryptor.cardTexts(text)
        val signedCovers = when (shape) {
            "pin-foreign" -> texts.signedSignatureText.lines().filterNot { "X-PM-ENCRYPT" in it.uppercase() }.joinToString("\n")
            "pin-legacy" -> ContactCardResign.legacySignedText(texts.signed)
            else -> texts.signedSignatureText
        }
        val encryptedCovers = if (shape.startsWith("pin-")) texts.encryptedSignatureText else ContactCardResign.legacySignedText(texts.encrypted)
        val encrypted = if (shape != "resign-foreign") texts.encrypted
            else texts.encrypted.replace("\nEND:VCARD", "\nTITLE:Fixture line no signature covers\nEND:VCARD")
        return listOf(
            ContactCard(ContactCard.TYPE_SIGNED, texts.signed, km.signWithUserKey(accountName, signedCovers)),
            ContactCard(ContactCard.TYPE_ENCRYPTED_AND_SIGNED, km.encrypt(accountName, encrypted), km.signWithUserKey(accountName, encryptedCovers)),
        )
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
        if (shape !in setOf("note-space", "email", "jobs", "group", "group-noemail")) {
            SyncLog.w(TAG, "contact_fixture phone: the shape is note-space, email, jobs, group or group-noemail"); return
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
            // 2.2.10 (R8C-REV-4): two jobs, as a .vcf file with two of them is imported
            "jobs" -> for (n in listOf("One", "Two")) {
                ops += newRow(Organization.CONTENT_ITEM_TYPE).withValue(Organization.COMPANY, "Fixture Company $n")
                    .withValue(Organization.TITLE, "Fixture title $n").withValue(Organization.TYPE, Organization.TYPE_WORK).build()
            }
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

    /** The raw contact ids of the phone's fixture contacts, for ContactGroupFixture. */
    fun phoneFixtureIds(context: Context, ab: Account): List<Long> = phoneFixtures(context, ab).map { it.first }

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

    /**
     * [text] for the show report with every whitespace character but the plain space spelled out (\u00A0, say), so a
     * name's no-break space can be seen in the log (2.2.10: one at a name's end was lost on its way to Proton).
     */
    internal fun visible(text: String): String =
        text.map { if (it.isWhitespace() && it != ' ') "\\u%04X".format(it.code) else it.toString() }.joinToString("")

    /**
     * A card's [line] for the show report, unfolded, its whitespace [visible]; a photo by its parameters, its length and a
     * digest, which tells one photo from another and an unchanged one from the phone's own copy of it.
     */
    internal fun reportLine(line: VCardLines.Line): String {
        val text = line.unfolded
        if (line.name.substringAfter('.').uppercase() != "PHOTO") return visible(text)
        // ez-vcard escapes the comma of a data URI, web does not.
        val value = text.substringAfter(":").replace("\\,", ",")
        return "${text.substringBefore(":")}:${value.take(24)}... ${value.length} characters, digest ${ShownFields.digestOf(listOf(value))}"
    }

    /** The note phone-edit writes on each phone fixture. */
    const val EDIT_NOTE = "Fixture edit"

    /**
     * What phone-edit does with a phone fixture's note rows [notes] (row id and text, in the provider's order), so that a
     * run edits the contact's note rather than add one (2.2.10: each run added a Note row, and two runs left two NOTE
     * lines on Proton): [NoteEdit.update] the note an earlier run wrote, else the contact's first note, null to insert one
     * when it has none; [NoteEdit.remove] the further notes earlier runs added (each holding [EDIT_NOTE]).
     */
    internal fun noteEditPlan(notes: List<Pair<Long, String?>>): NoteEdit {
        val target = notes.indexOfFirst { it.second == EDIT_NOTE }.takeIf { it >= 0 } ?: if (notes.isEmpty()) -1 else 0
        val remove = notes.filterIndexed { i, note -> i != target && note.second == EDIT_NOTE }.map { it.first }
        return NoteEdit(update = notes.getOrNull(target)?.first, remove = remove)
    }

    /** [noteEditPlan]'s answer: the row to write [EDIT_NOTE] into (null: insert one), and the rows to remove. */
    internal class NoteEdit(val update: Long?, val remove: List<Long>)

    /**
     * An edit on the phone of each phone fixture, as a contacts app makes one (the raw contact is marked as edited): its
     * note set to [EDIT_NOTE], or one added when it has none ([noteEditPlan]). Uploads at the next sync.
     */
    private fun editOnPhone(context: Context, ab: Account) {
        val resolver = context.contentResolver
        for ((id, name) in phoneFixtures(context, ab)) {
            val notes = resolver.query(
                Data.CONTENT_URI, arrayOf(Data._ID, Note.NOTE),
                "${Data.RAW_CONTACT_ID} = ? AND ${Data.MIMETYPE} = ?", arrayOf(id.toString(), Note.CONTENT_ITEM_TYPE), "${Data._ID} ASC"
            )?.use { c -> buildList { while (c.moveToNext()) add(c.getLong(0) to c.getString(1)) } }.orEmpty()
            val plan = noteEditPlan(notes)
            val note = ContentValues().apply { put(Note.NOTE, EDIT_NOTE) }
            if (plan.update != null) {
                resolver.update(ContentUris.withAppendedId(Data.CONTENT_URI, plan.update), note, null, null)
            } else {
                resolver.insert(Data.CONTENT_URI, note.apply { put(Data.RAW_CONTACT_ID, id); put(Data.MIMETYPE, Note.CONTENT_ITEM_TYPE) })
            }
            plan.remove.forEach { resolver.delete(ContentUris.withAppendedId(Data.CONTENT_URI, it), null, null) }
            SyncLog.i(
                TAG,
                "contact_fixture phone-edit: '$name' (raw $id), its note ${if (plan.update != null) "set" else "added"}" +
                    (if (plan.remove.isNotEmpty()) ", ${plan.remove.size} note(s) of earlier runs removed" else "") + "; uploads at the next sync"
            )
        }
    }

    /**
     * The "tel" fixture as a download through 2.2.7 left it: its number rows empty, no marks ([withoutMarks]), the
     * contact clean.
     */
    private fun emptyNumbers(context: Context, ab: Account) {
        val id = fixtureEndingWith(context, ab, "tel") ?: run { SyncLog.w(TAG, "contact_fixture phone-empty-number: no '$PREFIX tel' on the phone"); return }
        val ops = arrayListOf(
            ContentProviderOperation.newUpdate(SyncUtils.asCallerSyncAdapter(Data.CONTENT_URI, ab))
                .withSelection("${Data.RAW_CONTACT_ID} = ? AND ${Data.MIMETYPE} = ?", arrayOf(id.toString(), Phone.CONTENT_ITEM_TYPE))
                .withValue(Phone.NUMBER, null).build(),
            ContentProviderOperation.newUpdate(SyncUtils.asCallerSyncAdapter(ContentUris.withAppendedId(RawContacts.CONTENT_URI, id), ab))
                .withValues(withoutMarks().apply { put(RawContacts.DIRTY, 0) }).build(),
        )
        val result = context.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
        SyncLog.i(TAG, "contact_fixture phone-empty-number: ${result[0].count} number(s) emptied on raw $id, dirty=${dirtyOf(context, id)}; sync only at dirty=0")
    }

    /**
     * The notes of the phone fixtures whose Proton copy reads otherwise as a download up to 2.2.9 read it, written as
     * such a download wrote them (2.2.10, R7C-CUT-REPAIR: "resign legacy"'s note, folded after a space, reached the
     * phone without that space), and the raw contact without the marks no such download wrote ([withoutMarks]): as the
     * sync adapter with the contact clean, as 2.2.9 left it, or with [dirty] the notes as a contacts app writes them,
     * the contact edited. Reads Proton's copy of each (ContactDecryptor.readCards, ReadCards.trimmedVCard); sends
     * nothing.
     */
    private suspend fun cutOnPhone(
        context: Context, account: Account, ab: Account, deps: BackupDependenciesEntryPoint, dao: ContactSyncDao, dirty: Boolean,
    ) {
        unlock(account, deps)
        val resolver = context.contentResolver
        val uri = if (dirty) Data.CONTENT_URI else SyncUtils.asCallerSyncAdapter(Data.CONTENT_URI, ab)
        var found = 0
        for ((id, name) in phoneFixtures(context, ab)) {
            val protonId = dao.getByAndroidId(account.name, id)?.protonContactId ?: continue
            val cards = deps.apiClient().getContact(account.name, protonId).body()?.contact?.cards ?: continue
            val old = deps.contactDecryptor().readCards(account.name, protonId, cards).trimmedVCard() ?: continue
            found++
            val notes = ezvcard.Ezvcard.parse(old).first()?.notes.orEmpty().map { it.value }
            val rows = resolver.query(
                Data.CONTENT_URI, arrayOf(Data._ID), "${Data.RAW_CONTACT_ID} = ? AND ${Data.MIMETYPE} = ?",
                arrayOf(id.toString(), Note.CONTENT_ITEM_TYPE), "${Data._ID} ASC"
            )?.use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }.orEmpty()
            var written = 0
            for ((row, text) in rows.zip(notes)) {
                written += resolver.update(uri, ContentValues().apply { put(Note.NOTE, text) }, "${Data._ID} = ?", arrayOf(row.toString()))
            }
            resolver.update(
                SyncUtils.asCallerSyncAdapter(ContentUris.withAppendedId(RawContacts.CONTENT_URI, id), ab),
                withoutMarks().apply { if (!dirty) put(RawContacts.DIRTY, 0) }, null, null
            )
            SyncLog.i(TAG, "contact_fixture phone-cut: '$name' (raw $id), $written note(s) as a download up to 2.2.9 wrote them, no rows mark, dirty=${dirtyOf(context, id)}")
        }
        if (found == 0) SyncLog.w(TAG, "contact_fixture phone-cut: no phone fixture whose Proton copy reads otherwise as versions up to 2.2.9 read it (proton resign-legacy has one)")
    }

    /**
     * The marks of a raw contact taken off, as no version up to 2.2.9 wrote any (ContactsMapper.ROWS_VERSION,
     * ShownFields).
     */
    private fun withoutMarks() = ContentValues().apply {
        putNull(RawContacts.SYNC2)
        putNull(RawContacts.SYNC3)
    }

    /**
     * The job and the nickname of the "listed" fixture deleted on the phone, or the second job of the "jobs" one, as a
     * contacts app deletes a row (2.2.10, R8C-REV-1, R8C-REV-4).
     */
    private fun clearJob(context: Context, ab: Account) {
        val resolver = context.contentResolver
        fun deleted(id: Long, where: String, vararg args: String) =
            resolver.delete(Data.CONTENT_URI, "${Data.RAW_CONTACT_ID} = ? AND $where", arrayOf(id.toString(), *args))
        val listed = fixtureEndingWith(context, ab, "listed")
        val jobs = fixtureEndingWith(context, ab, "jobs")
        if (listed == null && jobs == null) { SyncLog.w(TAG, "contact_fixture phone-clear-job: no '$PREFIX listed' or '$PREFIX jobs' on the phone"); return }
        listed?.let {
            val n = deleted(it, "${Data.MIMETYPE} IN (?, ?)", Organization.CONTENT_ITEM_TYPE, Nickname.CONTENT_ITEM_TYPE)
            SyncLog.i(TAG, "contact_fixture phone-clear-job: 'listed' (raw $it), its $n job and nickname row(s) deleted; uploads at the next sync")
        }
        jobs?.let {
            val n = deleted(it, "${Data.MIMETYPE} = ? AND ${Organization.COMPANY} = ?", Organization.CONTENT_ITEM_TYPE, "Fixture Company Two")
            SyncLog.i(TAG, "contact_fixture phone-clear-job: 'jobs' (raw $it), its second job deleted ($n row); uploads at the next sync")
        }
    }

    /**
     * A custom label on the first relation and the first number of each phone fixture that has one, as a contacts app
     * writes it (2.2.10, R8C-REV-2): with a comma for [shape] comma, one that names a type of Android's own for
     * manager, else with double quotes, which ez-vcard refused to write. For other the first number and the first date with
     * a label made "Other" ones instead, as AOSP's contacts app does it, which leaves the date's label in its row
     * (R8E-DATE-LABEL-OTHER).
     */
    private fun setLabels(context: Context, ab: Account, shape: String?) {
        val resolver = context.contentResolver
        for ((id, name) in phoneFixtures(context, ab)) {
            var written = 0
            for (mime in listOf(if (shape == "other") Event.CONTENT_ITEM_TYPE else Relation.CONTENT_ITEM_TYPE, Phone.CONTENT_ITEM_TYPE)) {
                val row = resolver.query(
                    Data.CONTENT_URI, arrayOf(Data._ID),
                    "${Data.RAW_CONTACT_ID} = ? AND ${Data.MIMETYPE} = ?" + if (mime == Event.CONTENT_ITEM_TYPE) " AND ${Data.DATA2} = '${Event.TYPE_CUSTOM}'" else "",
                    arrayOf(id.toString(), mime), "${Data._ID} ASC"
                )?.use { if (it.moveToFirst()) it.getLong(0) else null } ?: continue
                // Each keeps the type in DATA2 and the label in DATA3.
                val values = ContentValues().apply {
                    if (shape == "other") {
                        put(Data.DATA2, if (mime == Event.CONTENT_ITEM_TYPE) Event.TYPE_OTHER else Phone.TYPE_OTHER)
                        if (mime != Event.CONTENT_ITEM_TYPE) putNull(Data.DATA3)
                    } else if (shape == "manager" && mime == Relation.CONTENT_ITEM_TYPE) {
                        put(Data.DATA2, Relation.TYPE_MANAGER)
                        putNull(Data.DATA3)
                    } else {
                        put(Data.DATA2, Relation.TYPE_CUSTOM)
                        put(Data.DATA3, if (shape == "comma") "Nanny, weekdays" else "Best \"friend\"")
                    }
                }
                written += resolver.update(ContentUris.withAppendedId(Data.CONTENT_URI, row), values, null, null)
            }
            if (written > 0) SyncLog.i(
                TAG,
                "contact_fixture phone-label: '$name' (raw $id), $written ${if (shape == "other") "type(s) made Other" else "label(s) set"}, " +
                    "dirty=${dirtyOf(context, id)}; uploads at the next sync"
            )
        }
    }

    /**
     * The account's name mode set as its row in the settings sets it (ContactNameMode.set): [shape] is one of android, nickname,
     * given and family. The next sync re-applies it to every contact Proton has no first or last name for, so for a test
     * account; it asks for no sync, as the settings do not (2.2.10, R8E-NAME-MODE-LOSS).
     */
    private fun setNameMode(context: Context, account: Account, shape: String?) {
        val mode = ContactNameMode.entries.firstOrNull { it.name.equals(shape, ignoreCase = true) }
            ?: run { SyncLog.w(TAG, "contact_fixture name-mode: the mode is android, nickname, given or family"); return }
        ContactNameMode.set(context, account.name, mode)
        SyncLog.i(TAG, "contact_fixture name-mode: $mode, to be re-applied by the next sync=${ContactNameMode.needsReapply(context, account.name)}")
    }

    /** The "po box" fixture's post office box cleared on the phone, as a contacts app clears it (the contact marked as edited). */
    private fun clearPoBox(context: Context, ab: Account) {
        val id = fixtureEndingWith(context, ab, "po box") ?: run { SyncLog.w(TAG, "contact_fixture phone-clear-po-box: no '$PREFIX po box' on the phone"); return }
        val cleared = context.contentResolver.update(
            Data.CONTENT_URI, ContentValues().apply { putNull(StructuredPostal.POBOX) },
            "${Data.RAW_CONTACT_ID} = ? AND ${Data.MIMETYPE} = ?", arrayOf(id.toString(), StructuredPostal.CONTENT_ITEM_TYPE)
        )
        SyncLog.i(TAG, "contact_fixture phone-clear-po-box: $cleared address(es) of raw $id, dirty=${dirtyOf(context, id)}; uploads at the next sync")
    }

    /**
     * The "po box", "labels" and "imported" fixtures as a download up to 2.2.9 left them (2.2.10, R7C-PO-BOX, R8C-REV-3): no
     * post office box and no extended address, "Other" for a custom label, the first SIP address only, the addresses of
     * "imported" empty, but for a piece of the third as its street (WebAddress.upTo229), and no photo on it, and none of the
     * marks ([withoutMarks]), the contact clean.
     */
    private fun oldRows(context: Context, ab: Account) {
        val imported = fixtureEndingWith(context, ab, "imported")
        val ids = listOfNotNull(fixtureEndingWith(context, ab, "po box"), fixtureEndingWith(context, ab, "labels"), imported, fixtureEndingWith(context, ab, "big photo"))
        if (ids.isEmpty()) { SyncLog.w(TAG, "contact_fixture phone-old-rows: no '$PREFIX po box', '$PREFIX labels' or '$PREFIX imported' on the phone"); return }
        val resolver = context.contentResolver
        val data = SyncUtils.asCallerSyncAdapter(Data.CONTENT_URI, ab)
        for (id in ids) {
            var changed = 0
            if (id == imported) {
                val rowsOf = "${Data.RAW_CONTACT_ID} = ? AND ${Data.MIMETYPE} = ?"
                val empty = ContentValues().apply {
                    for (part in listOf(StructuredPostal.STREET, StructuredPostal.CITY, StructuredPostal.REGION, StructuredPostal.POSTCODE, StructuredPostal.COUNTRY)) putNull(part)
                }
                changed += resolver.update(data, empty, rowsOf, arrayOf(id.toString(), StructuredPostal.CONTENT_ITEM_TYPE))
                resolver.update(
                    data, ContentValues().apply { put(StructuredPostal.STREET, " Left") }, "$rowsOf AND ${StructuredPostal.TYPE} = '${StructuredPostal.TYPE_OTHER}'",
                    arrayOf(id.toString(), StructuredPostal.CONTENT_ITEM_TYPE)
                )
                changed += resolver.delete(data, rowsOf, arrayOf(id.toString(), Photo.CONTENT_ITEM_TYPE))
            }
            changed += resolver.update(
                data, ContentValues().apply { putNull(StructuredPostal.POBOX); putNull(StructuredPostal.NEIGHBORHOOD) },
                "${Data.RAW_CONTACT_ID} = ? AND ${Data.MIMETYPE} = ? AND " +
                    "(${StructuredPostal.POBOX} IS NOT NULL OR ${StructuredPostal.NEIGHBORHOOD} IS NOT NULL)",
                arrayOf(id.toString(), StructuredPostal.CONTENT_ITEM_TYPE)
            )
            // Each keeps its type in DATA2 and its label in DATA3, and has its own number for "Other".
            for ((mime, other) in listOf(
                Phone.CONTENT_ITEM_TYPE to Phone.TYPE_OTHER, Email.CONTENT_ITEM_TYPE to Email.TYPE_OTHER,
                StructuredPostal.CONTENT_ITEM_TYPE to StructuredPostal.TYPE_OTHER, Event.CONTENT_ITEM_TYPE to Event.TYPE_OTHER,
            )) {
                val values = ContentValues().apply {
                    put(Data.DATA2, other)
                    // A date's label was written, but not shown.
                    if (mime != Event.CONTENT_ITEM_TYPE) putNull(Data.DATA3)
                }
                changed += resolver.update(data, values, "${Data.RAW_CONTACT_ID} = ? AND ${Data.MIMETYPE} = ? AND ${Data.DATA2} = '0'", arrayOf(id.toString(), mime))
            }
            val sips = resolver.query(
                Data.CONTENT_URI, arrayOf(Data._ID), "${Data.RAW_CONTACT_ID} = ? AND ${Data.MIMETYPE} = ?", arrayOf(id.toString(), PhoneFields.SIP_ROW), "${Data._ID} ASC"
            )?.use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }.orEmpty()
            sips.drop(1).forEach { changed += resolver.delete(data, "${Data._ID} = ?", arrayOf(it.toString())) }
            resolver.update(
                SyncUtils.asCallerSyncAdapter(ContentUris.withAppendedId(RawContacts.CONTENT_URI, id), ab),
                withoutMarks().apply { put(RawContacts.DIRTY, 0) }, null, null
            )
            SyncLog.i(TAG, "contact_fixture phone-old-rows: $changed row(s) of raw $id as a download up to 2.2.9 left them, no rows mark, dirty=${dirtyOf(context, id)}")
        }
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

    /**
     * What only the phone has of its clean fixtures, as an upload of 2.2.9 left a contact (2.2.10, round 8's last finding): a
     * nickname, which that version did not send of several, and an address with a post office box, which it never sent;
     * written as the sync adapter, the contact clean and without the rows mark ([withoutMarks]). A download of the contact
     * deletes them; one looked at again for its record alone (record-ahead) keeps them.
     */
    private fun onlyOnPhone(context: Context, ab: Account) {
        val data = SyncUtils.asCallerSyncAdapter(Data.CONTENT_URI, ab)
        for ((id, name) in phoneFixtures(context, ab, cleanOnly = true)) {
            fun row(mimeType: String) = ContentProviderOperation.newInsert(data).withValue(Data.RAW_CONTACT_ID, id).withValue(Data.MIMETYPE, mimeType)
            context.contentResolver.applyBatch(ContactsContract.AUTHORITY, arrayListOf(
                row(Nickname.CONTENT_ITEM_TYPE).withValue(Nickname.NAME, "Fixture only here").build(),
                row(StructuredPostal.CONTENT_ITEM_TYPE).withValue(StructuredPostal.POBOX, "PO Box 9")
                    .withValue(StructuredPostal.STREET, "Fixture Street 9").withValue(StructuredPostal.TYPE, StructuredPostal.TYPE_HOME).build(),
                ContentProviderOperation.newUpdate(SyncUtils.asCallerSyncAdapter(ContentUris.withAppendedId(RawContacts.CONTENT_URI, id), ab))
                    .withValues(withoutMarks().apply { put(RawContacts.DIRTY, 0) }).build(),
            ))
            SyncLog.i(TAG, "contact_fixture phone-only: '$name' (raw $id) has a nickname and an address Proton has not, no rows mark, dirty=${dirtyOf(context, id)}")
        }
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

    /** How far ahead of Proton's modify time [recordAhead] sets a record: the Note 10+'s distance from Proton's clock, the other way round. */
    const val RECORD_AHEAD_S = 360L

    /**
     * The next update of each of the phone's fixtures loses its answer once Proton took it (SentCards.debugLosing, 2.2.10),
     * as a connection cut in that moment does, once for each and until the app's process ends: the sync that sends it fails,
     * and the one after it must find Proton's copy to be the one sent, and ask nothing.
     */
    private suspend fun loseAnswer(context: Context, account: Account, ab: Account, dao: ContactSyncDao) {
        val ids = phoneFixtures(context, ab).mapNotNull { (id, _) -> dao.getByAndroidId(account.name, id)?.protonContactId }.toSet()
        SentCards.debugLosing = ids.takeIf { it.isNotEmpty() }
        SyncLog.i(TAG, "contact_fixture lose-answer: the next update of each of ${ids.size} contact(s) loses its answer once Proton took it: $ids")
    }

    /**
     * The sync records of the phone's clean fixtures [RECORD_AHEAD_S] ahead of Proton's modify times (2.2.10), as an upload
     * of 2.2.9 left them on a phone whose clock runs that far ahead of Proton's: the next sync looks at each once more
     * (ContactRecordTimes.aheadOfProton), writes it where Proton has something the phone lacks, and records Proton's own time
     * (ContactsSyncAdapter.lookAgain). Reads Proton's contact list; sends nothing.
     */
    private suspend fun recordAhead(context: Context, account: Account, ab: Account, deps: BackupDependenciesEntryPoint, dao: ContactSyncDao) {
        val onProton = protonFixtures(deps.apiClient(), account.name).associateBy { it.id }
        for ((id, name) in phoneFixtures(context, ab, cleanOnly = true)) {
            val mapping = dao.getByAndroidId(account.name, id) ?: continue
            val header = onProton[mapping.protonContactId] ?: continue
            dao.upsert(mapping.copy(lastModified = header.modifyTime + RECORD_AHEAD_S))
            SyncLog.i(TAG, "contact_fixture record-ahead: '$name': ${recordLine(header.modifyTime, header.modifyTime + RECORD_AHEAD_S)}")
        }
    }

    /**
     * A button of the fixtures' collision prompts on screen, pressed through the prompt's own receiver as a tap does (2.2.10):
     * [choice] local ("Keep mine"), remote ("Use Proton's") or skip. The next sync applies the answer; requests none.
     */
    private suspend fun pressConflict(
        context: Context, account: Account, choice: String?, deps: BackupDependenciesEntryPoint, ab: Account, dao: ContactSyncDao
    ) {
        val action = when (choice) {
            "local" -> ConflictResolutionReceiver.ACTION_USE_LOCAL
            "remote" -> ConflictResolutionReceiver.ACTION_USE_REMOTE
            "skip" -> ConflictResolutionReceiver.ACTION_SKIP
            else -> { SyncLog.w(TAG, "contact_fixture conflict: the choice is local, remote or skip"); return }
        }
        val prompts = ContactConflictPrompts.shownIds(context, account.name)
        val asked = protonFixtures(deps.apiClient(), account.name).filter { ContactConflictPrompts.idOf(it.id) in prompts }
        if (asked.isEmpty()) SyncLog.w(TAG, "contact_fixture conflict: no collision prompt of a fixture on Proton is on screen (${prompts.size} of the account's are)")
        // The prompt carries what the phone's version held when it was posted; here, what it holds now.
        val copies = context.contentResolver.acquireContentProviderClient(ContactsContract.AUTHORITY)?.use { client ->
            val phone = PhoneCopyStore(client, ab)
            asked.associate { it.id to dao.getByProtonId(account.name, it.id)?.androidRawContactId?.let { id -> PhoneCopy.digestOf(phone.rows(id)) } }
        }.orEmpty()
        for (header in asked) {
            ConflictResolutionReceiver().onReceive(context, Intent(context, ConflictResolutionReceiver::class.java).apply {
                putExtra(ConflictResolutionReceiver.EXTRA_CONTACT_ID, header.id)
                putExtra(ConflictResolutionReceiver.EXTRA_ACCOUNT_NAME, account.name)
                putExtra(ConflictResolutionReceiver.EXTRA_ACTION, action)
                putExtra(ConflictResolutionReceiver.EXTRA_NOTIFICATION_ID, ContactConflictPrompts.idOf(header.id))
                putExtra(ConflictResolutionReceiver.EXTRA_NOTIFICATION_TAG, ContactConflictPrompts.tagOf(account.name))
                putExtra(ConflictResolutionReceiver.EXTRA_MODIFY_TIME, header.modifyTime)
                putExtra(ConflictResolutionReceiver.EXTRA_PHONE_COPY, copies[header.id])
            })
            SyncLog.i(TAG, "contact_fixture conflict $choice: '${header.name}'")
        }
    }

    /** How the phone's sync record of a contact ([recorded], null without one) stands to Proton's [modifyTime], for the show report. */
    internal fun recordLine(modifyTime: Long, recorded: Long?): String = "modify time $modifyTime, the phone's sync record " + when {
        recorded == null -> "none"
        recorded == modifyTime -> "the same"
        recorded < modifyTime -> "${modifyTime - recorded} s behind it"
        else -> "${recorded - modifyTime} s ahead of it"
    }

    internal suspend fun protonFixtures(api: ProtonApiClient, accountName: String): List<ContactMeta> {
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

    private suspend fun show(context: Context, account: Account, ab: Account, deps: BackupDependenciesEntryPoint, dao: ContactSyncDao) {
        unlock(account, deps)
        val api = deps.apiClient()
        val km = deps.keyManager()
        val labels = api.getContactLabels(account.name).body()?.labels.orEmpty().associateBy { it.id }
        val onProton = protonFixtures(api, account.name)
        // Every collision prompt of the account, those about contacts that are gone included (ContactConflictPrompts).
        val prompts = ContactConflictPrompts.shownIds(context, account.name)
        SyncLog.i(TAG, "contact_fixture show: ${onProton.size} on Proton; ${prompts.size} collision prompt(s) of the account on screen; " +
            "the address book's Contacts settings: " + me.proton.sync.backup.AccountProvisioner.describeContactsSettings(context, ab))
        for (header in onProton) {
            val detail = api.getContact(account.name, header.id).body()?.contact ?: continue
            SyncLog.i(TAG, "  Proton '${header.name}' (${header.id})")
            // The record an upload or a download left, Proton's own time since 2.2.10 (ContactRecordTimes).
            val mapping = dao.getByProtonId(account.name, header.id)
            SyncLog.i(TAG, "    ${recordLine(header.modifyTime, mapping?.lastModified)}; " +
                (if (mapping?.sentCards != null) "an update sent without an answer yet; " else "") +
                // Label ids; "none" for no group, and "not known" for a record the next sync fills in (B-110, R10B-REV-1).
                "groups recorded: ${mapping?.serverLabels?.ifEmpty { "none" } ?: "not known"}; " +
                "collision prompt ${if (ContactConflictPrompts.idOf(header.id) in prompts) "on screen" else "none"}, " +
                "answer ${ConflictResolutionReceiver.getDecision(context, account.name, header.id) ?: "none"}")
            for (card in detail.cards) {
                val encrypted = card.type == ContactCard.TYPE_ENCRYPTED || card.type == ContactCard.TYPE_ENCRYPTED_AND_SIGNED
                val text = try {
                    if (encrypted) km.decrypt(account.name, card.data) else card.data
                } catch (e: Exception) {
                    SyncLog.w(TAG, "    card type ${card.type}: no key ring to read it (${e.javaClass.simpleName})"); continue
                }
                // As Proton web checks it, and the sync since 2.2.10 (B-120): the signed card without trailing spaces and
                // tabs, the encrypted one as decrypted (ContactCardSignature.coveredText), with the user keys only
                val covered = ContactCardSignature.coveredText(card.type, text)
                val verdict = card.signature?.let {
                    when (km.checkCardSignature(account.name, covered, it)) {
                        true -> "valid"
                        false -> "INVALID" + legacyNote(km, account.name, card.type, text, it)
                        null -> "not checked (no user key open, or its signature dated after this phone's clock)"
                    }
                } ?: "none"
                SyncLog.i(TAG, "    card type ${card.type}, signature $verdict")
                VCardLines.read(text).filter { it.name.substringAfter('.').uppercase() in SHOWN }.forEach { SyncLog.i(TAG, "      [${reportLine(it)}]") }
            }
            val groupIds = (header.labelIds.orEmpty() + detail.contactEmails.orEmpty().flatMap { it.labelIds.orEmpty() }).toSet()
            if (groupIds.isEmpty()) SyncLog.i(TAG, "    in no group")
            else SyncLog.i(TAG, "    groups of each address, in order: ${detail.contactEmails.orEmpty().map { e -> e.labelIds.orEmpty().map { labels[it]?.name } }}")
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
            SyncLog.i(TAG, "  phone '${visible(name)}' (raw $id, dirty=${dirtyOf(context, id)}): numbers ${of(Phone.CONTENT_ITEM_TYPE)}, addresses ${of(Email.CONTENT_ITEM_TYPE).size}, notes ${of(Note.CONTENT_ITEM_TYPE).map { visible(it) }}, groups $groups")
            SyncLog.i(TAG, "    ${phoneDetails(context, id)}")
        }
    }

    /**
     * The rows of phone fixture [rawId] the 2.2.10 checks of Proton's other fields read (R7C-LISTED-FIELDS,
     * R7C-RELATED-FORM, R7C-PO-BOX, the eighth review): each organisation row's company, department, title and job
     * description, the nicknames, each relation's name, type and label, each postal address's post office box, extended
     * address (the neighbourhood), street, city, type and label, the numbers', addresses' and dates' types and labels, the
     * SIP addresses, whether it has a photo, and the raw contact's marks: whether its rows are as this version's download
     * writes them (RawContacts.SYNC2), and what it showed of Proton's listed fields (SYNC3, ShownFields).
     */
    private fun phoneDetails(context: Context, rawId: Long): String {
        val lines = mutableListOf<String>()
        context.contentResolver.query(
            Data.CONTENT_URI,
            arrayOf(Data.MIMETYPE, Data.DATA1, Data.DATA2, Data.DATA3, Data.DATA4, Data.DATA5, Data.DATA6, Data.DATA7),
            "${Data.RAW_CONTACT_ID} = ?", arrayOf(rawId.toString()), "${Data._ID} ASC"
        )?.use { c ->
            while (c.moveToNext()) {
                /** The column DATA[n]. */
                fun col(n: Int) = c.getString(n)?.let { "'${visible(it)}'" } ?: "none"
                val typed = "type ${c.getString(2)} label ${col(3)}"
                when (c.getString(0)) {
                    StructuredPostal.CONTENT_ITEM_TYPE -> lines += "address po box ${col(5)} extended ${col(6)} street ${col(4)} city ${col(7)} $typed"
                    Organization.CONTENT_ITEM_TYPE -> lines += "organisation company ${col(1)} department ${col(5)} title ${col(4)} role ${col(6)}"
                    Nickname.CONTENT_ITEM_TYPE -> lines += "nickname ${col(1)}"
                    Relation.CONTENT_ITEM_TYPE -> lines += "relation ${col(1)} $typed"
                    Phone.CONTENT_ITEM_TYPE -> lines += "number ${col(1)} $typed"
                    Email.CONTENT_ITEM_TYPE -> lines += "email $typed"
                    Event.CONTENT_ITEM_TYPE -> lines += "date ${col(1)} $typed"
                    PhoneFields.SIP_ROW -> lines += "sip ${col(1)}"
                    Photo.CONTENT_ITEM_TYPE -> lines += "a photo"
                }
            }
        }
        val marks = context.contentResolver.query(
            ContentUris.withAppendedId(RawContacts.CONTENT_URI, rawId), arrayOf(RawContacts.SYNC2, RawContacts.SYNC3), null, null, null
        )?.use { if (it.moveToFirst()) it.getString(0) to it.getString(1) else null }
        lines += "rows mark ${marks?.first ?: "none"} (${if (ContactsMapper.rowsCurrent(marks?.first)) "as this version writes them" else "written up to 2.2.9"}), showed ${marks?.second ?: "no record"}"
        return lines.joinToString("; ")
    }

    /**
     * What becomes of a card whose signature failed, for the report: an encrypted card the one-time re-sign takes when it
     * verifies over the text versions up to 2.2.7 signed (ContactCardResign.verdict, B-100), and leaves alone when it
     * verifies over neither; a signed card that holds pinned keys or encryption settings has them carried by an upload when
     * it verifies over that text (ContactCardSignature.keyFieldsVerdict, the second B-120 review), left out otherwise.
     */
    private fun legacyNote(km: KeyManager, accountName: String, type: Int, text: String, signature: String): String = when (type) {
        ContactCard.TYPE_ENCRYPTED_AND_SIGNED -> when (ContactCardResign.verdict(signature, text) { km.checkCardSignature(accountName, it, signature) }) {
            ContactCardResign.Verdict.RESIGN -> " (verifies over the text versions up to 2.2.7 signed: the one-time re-sign takes it)"
            ContactCardResign.Verdict.NOT_CHECKED -> " (not checked over the text versions up to 2.2.7 signed)"
            else -> " (verifies over neither its text nor the one versions up to 2.2.7 signed: the re-sign leaves it alone)"
        }
        ContactCard.TYPE_SIGNED -> if (!ContactCardSignature.hasKeyFields(text)) "" else {
            when (km.checkCardSignature(accountName, ContactCardResign.legacySignedText(text), signature)) {
                true -> " (verifies over the text versions up to 2.2.7 signed: an upload carries its pinned keys and encryption settings)"
                false -> " (verifies over neither its text nor the one versions up to 2.2.7 signed: an upload leaves its pinned keys and encryption settings out)"
                null -> " (not checked over the text versions up to 2.2.7 signed)"
            }
        }
        else -> ""
    }

    private suspend fun clear(context: Context, account: Account, ab: Account, deps: BackupDependenciesEntryPoint, dao: ContactSyncDao) {
        val api = deps.apiClient()
        val ids = protonFixtures(api, account.name).map { it.id }
        if (ids.isNotEmpty()) {
            SyncLog.i(TAG, "contact_fixture clear: ${ids.size} deleted on Proton, HTTP ${api.deleteContacts(account.name, DeleteContactsRequest(ids)).code()}")
        }
        ids.forEach { dao.deleteByProtonId(account.name, it) }
        // Those on Proton, and below those the phone still holds though Proton no longer does (proton-delete).
        val gone = LinkedHashSet(ids)
        api.getContactLabels(account.name).body()?.labels.orEmpty().filter { it.name.startsWith(PREFIX) }.forEach {
            SyncLog.i(TAG, "contact_fixture clear: group deleted on Proton, HTTP ${api.deleteContactLabel(account.name, it.id).code()}")
        }
        val r = context.contentResolver
        for ((id, name) in phoneFixtures(context, ab)) {
            dao.getByAndroidId(account.name, id)?.let {
                dao.deleteByProtonId(account.name, it.protonContactId)
                gone += it.protonContactId
            }
            r.delete(SyncUtils.asCallerSyncAdapter(ContentUris.withAppendedId(RawContacts.CONTENT_URI, id), ab), null, null)
            SyncLog.i(TAG, "contact_fixture clear: '$name' removed from the phone")
        }
        // Every fixture group, renamed and legacy ones and their tombstones too (ContactGroupFixture).
        r.delete(
            SyncUtils.asCallerSyncAdapter(Groups.CONTENT_URI, ab),
            "${Groups.ACCOUNT_NAME} = ? AND ${Groups.ACCOUNT_TYPE} = ? AND ${Groups.TITLE} LIKE ?", arrayOf(ab.name, ab.type, "$PREFIX%")
        )
        ContactRemovalFailures.debugFailing = null
        // A collision prompt about one of them, and its answer, go with it, as when a sync removes a contact (2.2.10): cleared
        // here, they left the sync nothing to remove, and two prompts stayed on the Note 10+.
        ContactConflictPrompts.forgetContacts(context, account.name, gone)
        SyncLog.i(TAG, "contact_fixture clear: done")
    }
}
