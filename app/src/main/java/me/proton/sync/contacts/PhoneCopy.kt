package me.proton.sync.contacts

import android.accounts.Account
import android.content.ContentProviderClient
import android.content.ContentProviderOperation
import android.content.ContentUris
import android.content.ContentValues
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
import android.provider.ContactsContract.CommonDataKinds.Website
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.RawContacts
import ezvcard.VCard
import me.proton.sync.SyncLog
import me.proton.sync.SyncUtils
import me.proton.sync.db.entities.ContactSyncEntity
import java.security.MessageDigest

/**
 * A data row of a contact on the phone: its [id], its kind [mimeType], its [columns] as text, by their names, and its
 * [version] (Data.DATA_VERSION), which rises whenever it changes.
 */
internal class DataRow(val id: Long, val mimeType: String, val columns: Map<String, String?>, val version: Long = 0L) : PhoneFields.Row {
    override fun get(column: String): String? = columns[column]

    /** The kind of photo it holds, null for another row. */
    val photoKind: ShownFields.Kind? get() = when (mimeType) {
        Photo.CONTENT_ITEM_TYPE -> ShownFields.Kind.AVATAR
        ContactsMapper.SAMSUNG_PROFILE_CARD_MIMETYPE -> ShownFields.Kind.PORTRAIT
        else -> null
    }

    /**
     * All it holds, without its id: a contacts app that saves a contact can write its rows anew. Of a photo, which is not
     * read here, its version.
     */
    val content: List<String?> get() = listOf(mimeType) + columns.values + if (photoKind != null) listOf("$version") else emptyList()
}

/**
 * A contact's copy on the phone as its upload finds it (2.2.10), and what the upload leaves here for the step after Proton
 * took it ([PhoneCopyStore.settle]). Read before the card is built from the rows, so that an edit made while the upload
 * runs shows as a difference and is never taken for sent.
 */
internal class PhoneCopy(
    /** The contact's data rows ([PhoneCopyStore.rows]); null when they could not be read. */
    val rows: List<DataRow>?,
    /** Whether they are as this version's download writes them (ContactsMapper.rowsCurrent). */
    val current: Boolean,
    /** Which of Proton's listed fields and photos the phone showed; null for a contact without a record. */
    val record: ShownFields?,
    /** Whether the mark is of 2.2.14 or later (ContactsMapper.lookKnewYearless). */
    val lookKnewYearless: Boolean = true,
) {
    /**
     * Whether its rows are an older version's that only the one-time look marked as whole (LegacyPhoneCopies.repair), and no download or upload
     * wrote since. The look of 2.2.10 to 2.2.13 did not know that a date without a year can be missing from such rows (2.2.14, B-125).
     */
    val lookedOnly: Boolean get() = current && !lookKnewYearless && record != null && !record.saysPortrait

    /** Its phone rows without a number (B-100, ContactsSyncAdapter.unreadNumbersToCarry). */
    val emptyNumbers: Int get() = rows.orEmpty().count { LegacyPhoneCopies.isEmptyNumber(it) }

    /** What its rows hold ([digestOf]), by which an edit made since is told ([PhoneCopyStore.changedSince]). */
    val digest: String? get() = digestOf(rows)

    /** The row of its contact photo, and of Samsung's portrait, the first of each. */
    val photoRows: Map<ShownFields.Kind, DataRow>
        get() = rows.orEmpty().asReversed().mapNotNull { row -> row.photoKind?.let { it to row } }.toMap()

    /**
     * What says where the contact's display name is on the phone (PhoneFields.takeNameFromNickname): whether the Nickname name
     * mode is on ([nicknameMode], ContactNameMode), whether a change of the mode has not reached the contact yet ([modeOwed],
     * ContactNameReapply), so that its rows are as the mode before it wrote them, and its sync record ([mapping]), with the
     * names Proton's card had; null for a contact Proton has not.
     */
    class Names(val nicknameMode: Boolean = false, val modeOwed: Boolean = false, val mapping: ContactSyncEntity? = null) {
        /** Whether its rows can be as the Nickname name mode writes them. */
        val nicknameLayout: Boolean get() = nicknameMode || modeOwed
    }

    var names = Names()

    /** The display name the upload's card took out of the contact's nickname row, as that row holds it; null for none. */
    var borrowed: String? = null

    /** Proton's copy the upload is built on, as read now, and as downloads up to 2.2.9 read it (null for the same). */
    var server: VCard? = null
    var trimmed: VCard? = null

    /**
     * The display name the phone holds, with Proton's text where a version before 2.2.10 cut it: recorded once Proton took
     * the upload, whose first name can be another of Proton's (B-100).
     */
    var ownFn: String? = null

    /** Which of the listed fields and photos the phone shows once Proton took the upload. */
    var after: ShownFields? = null

    /** The label ids of the groups the upload names (ContactsSyncAdapter.labelsAfterUpload). */
    var sentLabels: Set<String> = emptySet()

    /** Each address of Proton's copy the upload is built on, with the ids of the groups Proton has it in (ContactsSyncAdapter.tieGroups). */
    var addressLabels: List<Pair<String, Set<String>>> = emptyList()

    /**
     * Whether the contact had no row left when the upload's card was built from them (ContactsSyncAdapter
     * .buildVCardFromAndroid), as one deleted on the phone since the upload took its list has none (ContactsSyncAdapter
     * .nothingToSend).
     */
    var noRows: Boolean = false

    /**
     * What to do with the contact once Proton took its upload: whether its edit is cleared ([unchanged]: no other was made
     * while the upload ran), and what makes its rows whole (LegacyPhoneCopies), null where they need nothing.
     */
    class Settled(val unchanged: Boolean, val completion: LegacyPhoneCopies.Completion?)

    /**
     * [Settled] by the contact's rows as they are [now], null when they cannot be read, empty for a contact deleted
     * meanwhile.
     */
    fun settled(now: List<DataRow>?): Settled = Settled(
        unchanged = now == null || rows == null || digestOf(now) == digestOf(rows),
        completion = server?.takeIf { !now.isNullOrEmpty() }?.let {
            if (!current) LegacyPhoneCopies.completion(now.orEmpty(), it, trimmed) else if (lookedOnly) LegacyPhoneCopies.yearlessDates(now.orEmpty(), it) else null
        },
    )

    /** A contact's version (RawContacts.VERSION, null where it cannot be read), and its rows as they were at that version or a later one. */
    class Look(val version: Long?, val rows: List<DataRow>?)

    companion object {
        /** A digest of what [rows] hold, in any order; null for none read. */
        fun digestOf(rows: List<DataRow>?): String? = rows?.let { all ->
            val text = all.map { row -> row.content.joinToString("\u0000") { it ?: "\u0001" } }.sorted().joinToString("\u0002")
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).take(8).joinToString("") { "%02x".format(it) }
        }

        /** [digestOf] without the photos, which a download stores after its other rows (ContactsMapper.writePhotos). */
        fun digestWithoutPhotos(rows: List<DataRow>?): String? = digestOf(rows?.filter { it.photoKind == null })

        /**
         * Whether [now] are the rows [before] with nothing changed but the groups the sync itself put the contact into ([add]) and took
         * it out of ([remove]): any other difference is the user's edit (2.2.13, B-125).
         */
        fun isGroupChange(before: List<DataRow>, now: List<DataRow>, add: Collection<Long>, remove: Collection<Long>): Boolean {
            fun others(rows: List<DataRow>) = digestOf(rows.filter { it.mimeType != GroupMembership.CONTENT_ITEM_TYPE })
            fun groups(rows: List<DataRow>) = rows.filter { it.mimeType == GroupMembership.CONTENT_ITEM_TYPE }.mapNotNullTo(HashSet()) { it[GroupMembership.GROUP_ROW_ID]?.toLongOrNull() }
            return others(now) == others(before) && groups(now) == groups(before) - remove.toSet() + add
        }

        /**
         * Clears a contact's edit flag ([clear]) once the sync wrote into it, unless its rows are not what that left ([isLeft]): then
         * null, and the flag stays for the user's edit. What was read last is returned otherwise. An edit saved between the [look] and
         * the clearing changes the contact's version, so nothing is cleared, and the look is taken again (2.2.13, B-125: that edit
         * lost its flag, so it stayed on the phone until the contact's next one). Without a version to go by, and where only that
         * moves on, three times over, while the rows stay the same (a photo the provider still works on), the flag goes as before.
         */
        fun clearUnlessEdited(look: () -> Look, isLeft: (List<DataRow>) -> Boolean, clear: (Long?) -> Boolean): Look? {
            var left = CLEAR_TRIES
            while (true) {
                val looked = look()
                if (looked.rows != null && !isLeft(looked.rows)) return null
                val last = looked.version == null || --left == 0
                if (clear(if (last) null else looked.version) || last) return looked
            }
        }

        private const val CLEAR_TRIES = 3
    }
}

/**
 * The contacts of the address book [account] on the phone, as an upload, the end of a download and the one-time look of the
 * re-sign pass read and mark them, all written as the sync adapter.
 */
internal class PhoneCopyStore(private val provider: ContentProviderClient, private val account: Account) : LegacyPhoneCopies.AddressBook {

    /**
     * Raw contact [rawContactId] before its card is built. What cannot be read counts as written by a version before
     * 2.2.10.
     */
    fun read(rawContactId: Long): PhoneCopy {
        val marks = marks(rawContactId)
        return PhoneCopy(rows(rawContactId), ContactsMapper.rowsCurrent(marks?.rows), ShownFields.read(marks?.shown), ContactsMapper.lookKnewYearless(marks?.rows))
    }

    /**
     * The data rows of raw contact [rawContactId] an upload is built from, in the order they were written; null when
     * unreadable.
     */
    override fun rows(rawContactId: Long): List<DataRow>? = try {
        provider.query(
            Data.CONTENT_URI, arrayOf(Data._ID, Data.MIMETYPE, Data.DATA_VERSION) + COLUMNS,
            "${Data.RAW_CONTACT_ID} = ? AND ${Data.MIMETYPE} IN (${KINDS.joinToString(",") { "?" }})",
            arrayOf(rawContactId.toString()) + KINDS, "${Data._ID} ASC"
        )?.use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(DataRow(c.getLong(0), c.getString(1), COLUMNS.withIndex().associate { (i, column) -> column to c.getString(i + 3) }, c.getLong(2)))
                }
            }
        }
    } catch (e: Exception) {
        null
    }

    /**
     * The raw contacts of the account with a phone row without a number ([LegacyPhoneCopies.isEmptyNumber]) and no edit
     * waiting.
     */
    fun withEmptyNumbers(): Set<Long> = try {
        provider.query(
            Data.CONTENT_URI, arrayOf(Data.RAW_CONTACT_ID),
            "${Data.MIMETYPE} = ? AND ${Phone.NUMBER} IS NULL AND ${RawContacts.ACCOUNT_NAME} = ? AND ${RawContacts.ACCOUNT_TYPE} = ? AND " +
                "${RawContacts.DIRTY} = 0",
            arrayOf(Phone.CONTENT_ITEM_TYPE, account.name, account.type), null
        )?.use { c -> buildSet { while (c.moveToNext()) add(c.getLong(0)) } }.orEmpty()
    } catch (e: Exception) {
        SyncLog.w(TAG, "Could not look for phone rows without a number (${e.javaClass.simpleName})")
        emptySet()
    }

    /**
     * What a contact's raw contact says of its rows: RawContacts.SYNC2 and SYNC3, whether an edit or a deletion waits
     * (not [clean]), and whether it is a deletion ([deleted]).
     */
    private class Marks(val rows: String?, val shown: String?, val clean: Boolean, val deleted: Boolean)

    /**
     * [Marks] of raw contact [rawContactId], null when it is not the account's (2.2.10, UPD-2). A sync record can name such a
     * one: once Contacts Storage was cleared, another account's contacts get the ids first, and until a full re-sync nothing
     * else checks the rows of a contact Proton did not change.
     */
    private fun marks(rawContactId: Long): Marks? = try {
        provider.query(
            RawContacts.CONTENT_URI,
            arrayOf(RawContacts.SYNC2, RawContacts.SYNC3, RawContacts.DIRTY, RawContacts.DELETED),
            "${RawContacts._ID} = ? AND ${RawContacts.ACCOUNT_NAME} = ? AND ${RawContacts.ACCOUNT_TYPE} = ?",
            arrayOf(rawContactId.toString(), account.name, account.type), null
        )?.use { c ->
            if (!c.moveToFirst()) return@use null
            val deleted = c.getInt(3) != 0
            Marks(c.getString(0), c.getString(1), clean = c.getInt(2) == 0 && !deleted, deleted)
        }
    } catch (e: Exception) {
        null
    }

    /** Whether raw contact [rawContactId] is deleted on the phone by now, its deletion not sent yet. */
    fun isDeleted(rawContactId: Long): Boolean = marks(rawContactId)?.deleted == true

    override fun isShort(rawContactId: Long): Boolean =
        !marksUpdates && marks(rawContactId)?.let { it.clean && !ContactsMapper.rowsCurrent(it.rows) } == true

    override fun complete(rawContactId: Long, completion: LegacyPhoneCopies.Completion): Boolean = try {
        // What a record it has already says (a photo's row, showPhoto) stays.
        val shown = ShownFields.read(marks(rawContactId)?.shown)?.orElse(completion.shown) ?: completion.shown
        write(rawContactId, listOf(ContactsMapper.stillClean(rawContactId, account)), completion, marked(shown))
        clearOwnMark(rawContactId, completion)
        true
    } catch (e: Exception) {
        SyncLog.w(TAG, "Could not make the copy of raw contact $rawContactId from before 2.2.10 whole (${e.javaClass.simpleName}); its uploads keep Proton's text and form")
        false
    }

    /**
     * The photo goes in as a download's batch takes it (ContactsMapper.photoRow: at most 128 KB, a larger one 512 pixels wide),
     * and as one row the provider makes the contact's full photo of it too. The next call puts that row on record, by which an
     * edit's upload sends Proton's own photo and not this copy. An app that ends between the two leaves the copy without a
     * record: an edit then sends it before Proton's own, which stays, as the phone never showed that one by the record. The edit
     * flag Samsung's provider sets for an added row goes, but for a contact the user edited meanwhile ([settleDownload]).
     */
    override fun showPhoto(rawContactId: Long, card: VCard, write: Boolean): Boolean {
        try {
            val marks = marks(rawContactId)?.takeIf { it.clean } ?: return false
            val before = rows(rawContactId) ?: return false
            val record = ShownFields.read(marks.shown) ?: ShownFields.NONE
            val photo = LegacyPhoneCopies.unshownPhoto(card, before, record) ?: return false
            val row = ContactsMapper.photoRow(photo) ?: return false
            if (!write) return true
            val completion = LegacyPhoneCopies.Completion(
                before, updates = emptyList(), inserts = listOf(row), short = true, shown = record
            )
            val clean = ContentValues().apply { put(RawContacts.DIRTY, 0) }
            write(rawContactId, listOf(ContactsMapper.stillClean(rawContactId, account)), completion, clean)
            // No row where the provider could not read the image.
            val added = rows(rawContactId)?.firstOrNull { it.photoKind == ShownFields.Kind.AVATAR }
            if (added != null) showing(rawContactId, record.withPhoto(card, photo, added).text())
            settleDownload(rawContactId, PhoneCopy.digestWithoutPhotos(before), photoStored = true)
            return added != null
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not put Proton's photo onto raw contact $rawContactId (${e.javaClass.simpleName})")
            return false
        }
    }

    /**
     * The edit flag of raw contact [rawContactId], clean until [completion] was written into it, cleared where the provider set
     * it for that. Samsung's sets it for a row added, also when the sync adapter adds it. For rows only updated no provider is
     * known to, but one that did would have the look turn most of the address book into uploads (UPD-3; ContactDateRewrite
     * guards its updates for the same reason): so the flag is read back, cleared where the rows hold what was written and
     * nothing else ([LegacyPhoneCopies.Completion.isAllOf]), and no further copy is made whole until the app starts again. Their
     * uploads keep Proton's text and form meanwhile.
     */
    private fun clearOwnMark(rawContactId: Long, completion: LegacyPhoneCopies.Completion) {
        if (completion.inserts.isEmpty()) {
            if (completion.updates.isEmpty() || marks(rawContactId)?.clean != false || !completion.isAllOf(rows(rawContactId))) return
            marksUpdates = true
            SyncLog.w(TAG, "This phone marks a contact as edited for what the sync itself updated (raw contact $rawContactId); cleared, and no further contact copy is made whole in this run of the app")
        }
        SyncUtils.clearContactDirtyFlag(provider, account, rawContactId, TAG, onlyIfNotDeleted = true)
    }

    /**
     * Raw contact [rawContactId] once Proton took its upload, [phone] as [read] before it: its edit cleared, unless it was
     * edited again while the upload ran, its record of what the phone shows ([PhoneCopy.after]), and rows a version before
     * 2.2.10 left short made whole (LegacyPhoneCopies.completion) with the mark that says so, all in one step (R8C-REV-7:
     * a post office box typed into such rows and cleared before a download had marked them came back from Proton). One
     * deleted on the phone meanwhile is left alone, so its deletion still goes out. False when the contact was edited
     * meanwhile: that edit goes up with the next sync, where through 2.2.9 it was cleared with the one sent, and stayed on
     * the phone only. Then the photo the phone never showed ([showPhoto]): the one-time look, which comes once, leaves a contact
     * whose edit waits to this.
     */
    fun settle(rawContactId: Long, phone: PhoneCopy): Boolean {
        val settled = phone.settled(rows(rawContactId))
        val values = ContentValues().apply {
            phone.after?.let { put(RawContacts.SYNC3, it.text()) }
            if (settled.unchanged) put(RawContacts.DIRTY, 0)
        }
        fun written(completion: LegacyPhoneCopies.Completion?): Boolean = try {
            val marked = ContentValues(values).apply { if (completion != null) put(RawContacts.SYNC2, ContactsMapper.ROWS_VERSION) }
            write(rawContactId, emptyList(), completion, marked)
            true
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not write the marks of raw contact $rawContactId after its upload (${e.javaClass.simpleName})")
            false
        }
        // Where its rows cannot be made whole, the rest of the step without that; the rows then keep Proton's as before.
        val whole = written(settled.completion)
        val done = whole || (settled.completion != null && written(null))
        // On its own where neither went through, and where the provider marks the contact as edited for what was written.
        if (settled.unchanged && !done) SyncUtils.clearContactDirtyFlag(provider, account, rawContactId, TAG, onlyIfNotDeleted = true)
        if (settled.unchanged && whole && settled.completion != null) clearOwnMark(rawContactId, settled.completion)
        if (settled.unchanged && done) phone.server?.takeIf { LegacyPhoneCopies.plainPhoto(it) != null }?.let { showPhoto(rawContactId, it, write = true) }
        return settled.unchanged
    }

    /**
     * [settle] for a new contact Proton created from raw contact [rawContactId]: its marks went onto it before it was
     * sent ([ContactsSyncAdapter]), with the digest of the rows sent (ShownFields.sentRows), so the edit is all there
     * is to clear (R8C-REV-14: nothing is written after that, which Samsung's provider could take for another edit).
     */
    fun settleCreate(rawContactId: Long): Boolean {
        if (changedSince(rawContactId, ShownFields.read(marks(rawContactId)?.shown)?.sentRows)) return false
        SyncUtils.clearContactDirtyFlag(provider, account, rawContactId, TAG, onlyIfNotDeleted = true)
        return true
    }

    /**
     * Whether raw contact [rawContactId]'s rows hold something else than [copy] says (PhoneCopy.digestOf): edited on the phone
     * since that was read. What cannot be read counts as unchanged.
     */
    fun changedSince(rawContactId: Long, copy: String?): Boolean {
        val now = if (copy == null) null else PhoneCopy.digestOf(rows(rawContactId))
        return now != null && now != copy
    }

    /**
     * Writes [shown], the record of what the phone shows of Proton's copy (ShownFields.text), into raw contact [rawContactId]
     * alone: where Proton took an update whose answer never came (SentCards), which [settle] could not write it after. Its
     * edit still waits. Where it cannot be written, a field deleted since may come back from Proton with the next upload.
     */
    fun showing(rawContactId: Long, shown: String) {
        try {
            write(rawContactId, emptyList(), null, ContentValues().apply { put(RawContacts.SYNC3, shown) })
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not write what raw contact $rawContactId shows of Proton's copy (${e.javaClass.simpleName})")
        }
    }

    /**
     * Raw contact [rawContactId] after an update of its edit that Proton gave no answer to, [phone] as [read] before that
     * (2.2.10, R10B-REV-5): the edit waits, but what a version before 2.2.10 left short in the rows is made whole and marked, as
     * [settle] does once the answer is here. Proton may have taken the edit, and the next upload is then built on a copy that
     * holds it: read as an older download's rows, a value typed in that edit and taken back since, a post office box, a label,
     * a second SIP address, was one those versions never wrote, and Proton's came back on both sides. With the rows the names its
     * sync record [mapping] keeps, stored by [store] (LegacyPhoneCopies.withNames, R11-NO-ANSWER-NAMES): with these left cut, the
     * next upload sent Proton a first and last name nobody had entered, or the cut name over its own. What the rows hold then
     * (PhoneCopy.digestOf); null when nothing was written, and for a contact edited since [phone] was read.
     */
    suspend fun makeWhole(rawContactId: Long, phone: PhoneCopy, mapping: ContactSyncEntity, store: suspend (ContactSyncEntity) -> Unit): String? {
        val server = phone.server ?: return null
        val settled = phone.settled(rows(rawContactId))
        val completion = settled.completion ?: return null
        val written = LegacyPhoneCopies.withNames(mapping, server, phone.trimmed, store) {
            try {
                // What the phone shows of Proton's listed fields is the record's to say where the contact has one.
                write(rawContactId, emptyList(), completion, marked(completion.shown).apply { if (phone.record != null) remove(RawContacts.SYNC3) })
                true
            } catch (e: Exception) {
                SyncLog.w(TAG, "Could not make the copy of raw contact $rawContactId from before 2.2.10 whole (${e.javaClass.simpleName}); its uploads keep Proton's text and form")
                false
            }
        }
        return if (written && settled.unchanged) PhoneCopy.digestOf(rows(rawContactId)) else null
    }

    /**
     * The data row of raw contact [rawContactId] that holds Samsung's portrait as a download put it there, unchanged since; null for
     * one the user set, for none, and where the record does not say. A download of a copy without a portrait takes that row off
     * ([removePortrait]; 2.2.11, B-125): left there, a portrait deleted in Proton web came back with the phone's next edit.
     */
    fun protonsPortrait(rawContactId: Long): DataRow? {
        val copy = read(rawContactId)
        return copy.photoRows[ShownFields.Kind.PORTRAIT]?.takeIf { copy.record?.isRow(ShownFields.Kind.PORTRAIT, it) == true }
    }

    /** Takes [row], Samsung's portrait ([protonsPortrait]), off raw contact [rawContactId], only while it is as it was read. */
    fun removePortrait(rawContactId: Long, row: DataRow) {
        try {
            provider.delete(
                SyncUtils.asCallerSyncAdapter(Data.CONTENT_URI, account),
                "${Data._ID} = ? AND ${Data.RAW_CONTACT_ID} = ? AND ${Data.MIMETYPE} = ? AND ${Data.DATA_VERSION} = ?",
                arrayOf(row.id.toString(), rawContactId.toString(), ContactsMapper.SAMSUNG_PROFILE_CARD_MIMETYPE, row.version.toString())
            )
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not take a portrait deleted on Proton off raw contact $rawContactId (${e.javaClass.simpleName})")
        }
    }

    /** What a download's batch left in raw contact [rawContactId], read right after it, for [settleDownload]; null when it cannot be read. */
    fun written(rawContactId: Long): String? = PhoneCopy.digestWithoutPhotos(rows(rawContactId))

    /**
     * How a download left a contact ([settleDownload]): [edited] on the phone before it was done, or not, with what the rows
     * hold then ([copy], PhoneCopy.digestOf; null for an edited one, and where they cannot be read), or what they hold but for
     * the photos (PhoneCopy.digestWithoutPhotos), where the provider had not stored one yet ([photoStored] false).
     */
    class Downloaded(val edited: Boolean, val copy: String?, val photoStored: Boolean = true) {
        /**
         * Whether the contact's rows [now] still are what its download left, so that a mark on it since is the provider's: a
         * photo stored late is none of the user's (R10B-REV-3). False where that is not known.
         */
        fun isLeft(now: List<DataRow>?): Boolean =
            copy != null && copy == if (photoStored) PhoneCopy.digestOf(now) else PhoneCopy.digestWithoutPhotos(now)
    }

    /** Whether raw contact [rawContactId] still holds what its download [left] (Downloaded.isLeft). */
    fun holds(rawContactId: Long, left: Downloaded): Boolean = left.isLeft(rows(rawContactId))

    /**
     * Raw contact [rawContactId], whose photo the provider had not stored yet when its download was done ([left]), as the run
     * looks for edits to send (2.2.10, with R10B-REV-3): once the photo came, the record names its row as it is now
     * (ShownFields.withStoredPhoto), and the mark the provider set for it goes, unless the user edited the contact besides.
     * Otherwise the contact went up, in the first sync of an address book as in any other, and the phone's smaller copy
     * replaced Proton's photo, as through 2.2.9.
     */
    fun settleLatePhoto(rawContactId: Long, left: Downloaded) {
        val now = rows(rawContactId)
        val shown = ShownFields.read(marks(rawContactId)?.shown)?.withStoredPhoto(now?.firstOrNull { it.photoKind == ShownFields.Kind.AVATAR }) ?: return
        val untouched = left.isLeft(now)
        try {
            write(rawContactId, emptyList(), null, ContentValues().apply { put(RawContacts.SYNC3, shown.text()); if (untouched) put(RawContacts.DIRTY, 0) })
            if (untouched) SyncLog.i(TAG, "The photo of raw contact $rawContactId was stored after its download was done; no edit, so nothing goes up for it")
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not settle raw contact $rawContactId, whose photo was stored after its download was done (${e.javaClass.simpleName}); it goes up once")
        }
    }

    /**
     * Raw contact [rawContactId] once a download wrote it and stored its photos and its record: its edit flag cleared, which
     * the provider sets for a photo it stores, and Samsung's for the rows too. Not where they hold something else than the
     * batch left ([written]; the photos aside, whose own rows their storing changes; R10-REV-3): the user saved an edit
     * while the photo was stored, some 70 ms and up to two seconds, and through 2.2.9 its flag went with the provider's, so
     * it never reached Proton, and Proton's next change replaced it. It goes up like any edit. One deleted meanwhile keeps
     * its flag too, for its deletion to go out. [photoStored]: the provider had stored the photo by then
     * (ContactsMapper.writePhotos).
     */
    fun settleDownload(rawContactId: Long, written: String?, photoStored: Boolean): Downloaded {
        return settleWrite(rawContactId, photoStored) { now -> written == null || PhoneCopy.digestWithoutPhotos(now) == written }
    }

    /**
     * [settleDownload] for raw contact [rawContactId] once the sync changed its groups alone, putting it into [add] and taking it out
     * of [remove]. [before]: its rows as read ahead of that, which was written only while no edit waited. Told from these and not
     * from the rows read after it (2.2.13, B-125): an edit saved in the milliseconds in between was taken for the sync's own then.
     */
    fun settleGroups(rawContactId: Long, before: List<DataRow>?, add: Collection<Long>, remove: Collection<Long>): Downloaded =
        settleWrite(rawContactId, photoStored = true) { now -> before == null || PhoneCopy.isGroupChange(before, now, add, remove) }

    /**
     * The name of raw contact [rawContactId] alone written as a download of [card] under the name mode [mode] writes it
     * (PhoneFields.nameRewrite, 2.2.13), and its record of where the display name is with it, in one step and only while no edit
     * waits: throws an OperationApplicationException otherwise, with nothing written. The rest of its rows stays as it is. What is
     * returned ends it as [settleDownload] ends a download, for once the sync record is written; null where there was nothing to
     * write. An edit made meanwhile is told by the rows from before, but for one of the name itself, by those read right after.
     */
    fun writeName(rawContactId: Long, card: VCard, mode: ContactNameMode, mapping: ContactSyncEntity): (() -> Downloaded)? {
        val phone = read(rawContactId)
        val before = phone.rows ?: throw android.os.RemoteException("the rows of raw contact $rawContactId could not be read")
        val name = PhoneFields.nameRewrite(before, card, mode, phone.record, mapping) ?: return null
        val dataUri = SyncUtils.asCallerSyncAdapter(Data.CONTENT_URI, account)
        val ops = arrayListOf(ContactsMapper.stillClean(rawContactId, account))
        for (row in name.gone) {
            ops += ContentProviderOperation.newDelete(dataUri)
                .withSelection("${Data._ID} = ? AND ${Data.RAW_CONTACT_ID} = ?", arrayOf(row.id.toString(), rawContactId.toString())).build()
        }
        val inserts = LegacyPhoneCopies.Completion(before, updates = emptyList(), inserts = name.rows, short = true, shown = ShownFields.NONE)
        val shown = ContentValues().apply { put(RawContacts.SYNC3, name.recordWith(phone.record)) }
        write(rawContactId, ops, inserts, shown)
        val after = rows(rawContactId)
        val untouched = after == null || name.isAllOf(before, after)
        return { settleWrite(rawContactId, photoStored = true) { now -> untouched && (after == null || PhoneCopy.digestOf(now) == PhoneCopy.digestOf(after)) } }
    }

    private fun settleWrite(rawContactId: Long, photoStored: Boolean, isLeft: (List<DataRow>) -> Boolean): Downloaded {
        val left = PhoneCopy.clearUnlessEdited({ PhoneCopy.Look(version(rawContactId), rows(rawContactId)) }, isLeft) { version ->
            SyncUtils.clearContactDirtyFlag(provider, account, rawContactId, TAG, onlyIfNotDeleted = true, version = version)
        } ?: return Downloaded(edited = true, copy = null, photoStored)
        return Downloaded(edited = false, copy = if (photoStored) PhoneCopy.digestOf(left.rows) else PhoneCopy.digestWithoutPhotos(left.rows), photoStored)
    }

    /** RawContacts.VERSION of raw contact [rawContactId], which every change of it raises; null when it cannot be read. */
    private fun version(rawContactId: Long): Long? = try {
        provider.query(ContentUris.withAppendedId(RawContacts.CONTENT_URI, rawContactId), arrayOf(RawContacts.VERSION), null, null, null)
            ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null }
    } catch (e: Exception) {
        null
    }

    /** The marks of rows as this version's download writes them, showing [shown] of Proton's copy. */
    private fun marked(shown: ShownFields) = ContentValues().apply {
        put(RawContacts.SYNC2, ContactsMapper.ROWS_VERSION)
        put(RawContacts.SYNC3, shown.text())
    }

    /**
     * [completion] and [values] into raw contact [rawContactId], in one transaction after [before]: each column only
     * while it still holds what was read, the raw contact only while it is not deleted, and only the account's (UPD-2: the
     * provider ties an update of data rows to the caller's account, not one of the raw contact, nor an insert). Throws when
     * any of it but the raw contact's does not hold, with nothing written.
     */
    private fun write(rawContactId: Long, before: List<ContentProviderOperation>, completion: LegacyPhoneCopies.Completion?, values: ContentValues) {
        val ops = ArrayList(before)
        val dataUri = SyncUtils.asCallerSyncAdapter(Data.CONTENT_URI, account)
        for (update in completion?.updates.orEmpty()) {
            val held = update.expected.entries.joinToString("") { (column, text) -> " AND $column" + if (text == null) " IS NULL" else " = ?" }
            val op = ContentProviderOperation.newUpdate(dataUri)
                .withSelection("${Data._ID} = ?$held", (listOf(update.id.toString()) + update.expected.values.filterNotNull()).toTypedArray())
                .withExpectedCount(1)
            for ((column, value) in update.values) op.withValue(column, value)
            ops.add(op.build())
        }
        for (insert in completion?.inserts.orEmpty()) {
            val op = ContentProviderOperation.newInsert(dataUri)
                .withValue(Data.RAW_CONTACT_ID, rawContactId).withValue(Data.MIMETYPE, insert.mimeType)
            for ((column, value) in insert.columns) op.withValue(column, value)
            ops.add(op.build())
        }
        ops.add(
            ContentProviderOperation.newUpdate(SyncUtils.asCallerSyncAdapter(ContentUris.withAppendedId(RawContacts.CONTENT_URI, rawContactId), account))
                .withSelection(
                    "${RawContacts.DELETED} = 0 AND ${RawContacts.ACCOUNT_NAME} = ? AND ${RawContacts.ACCOUNT_TYPE} = ?", arrayOf(account.name, account.type)
                )
                .withValues(values).build()
        )
        provider.applyBatch(ops)
    }

    private companion object {
        const val TAG = "ContactsSync"

        /** Whether this phone's provider was seen to mark a contact as edited for what the sync adapter updated ([clearOwnMark]). */
        @Volatile
        var marksUpdates = false

        /** The columns a row is read by: those a field uses, and the photo's file id or the portrait's hash (DATA14). */
        val COLUMNS = arrayOf(
            Data.DATA1, Data.DATA2, Data.DATA3, Data.DATA4, Data.DATA5, Data.DATA6, Data.DATA7, Data.DATA8, Data.DATA9, Data.DATA10,
            Data.DATA14,
        )

        /** The kinds of row an upload is built from (ContactsSyncAdapter.buildVCardFromAndroid). */
        val KINDS = arrayOf(
            StructuredName.CONTENT_ITEM_TYPE, Email.CONTENT_ITEM_TYPE, Phone.CONTENT_ITEM_TYPE,
            StructuredPostal.CONTENT_ITEM_TYPE, Organization.CONTENT_ITEM_TYPE, Note.CONTENT_ITEM_TYPE, Photo.CONTENT_ITEM_TYPE,
            Event.CONTENT_ITEM_TYPE, Nickname.CONTENT_ITEM_TYPE, Website.CONTENT_ITEM_TYPE, Relation.CONTENT_ITEM_TYPE,
            PhoneFields.SIP_ROW, GroupMembership.CONTENT_ITEM_TYPE, ContactsMapper.SAMSUNG_PROFILE_CARD_MIMETYPE,
        )
    }
}
