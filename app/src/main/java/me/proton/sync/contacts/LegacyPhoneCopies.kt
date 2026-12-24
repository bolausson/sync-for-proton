package me.proton.sync.contacts

import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Event
import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Organization
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.Relation
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import android.provider.ContactsContract.CommonDataKinds.Website
import ezvcard.VCard
import ezvcard.property.DateOrTimeProperty
import ezvcard.property.FormattedName
import ezvcard.property.Photo
import ezvcard.property.VCardProperty
import me.proton.sync.db.entities.ContactSyncEntity

/**
 * The contacts whose phone copy a download before 2.2.10 left short of Proton's, made whole in place (2.2.10, the eighth
 * review of 2.2.10, R7C-CUT-REPAIR, R7C-PO-BOX, R8C-REV-3). What those downloads left out:
 *  - text they cut: every merge of a contact's cards trimmed each property's first line (ContactDecryptor.trimmedReading),
 *    so a value folded right after a space lost that space ("meet at thestation") and one ending in whitespace lost it;
 *  - a postal address's post office box and extended address, all of one Proton web keeps as a list, whose row they left empty
 *    or gave a piece of it (WebAddress.upTo229), a SIP address after the first, a birthday Proton holds as a date-time in UTC
 *    (before 2.2.1), a number held as a tel: URI (before 2.2.8, B-100);
 *  - the label of a custom type, and the types vCard names less exactly than the phone (ContactFieldTypes), which showed
 *    as "Other";
 *  - the photo of a vCard 3 file ([unshownPhoto]).
 * A phone that synced the contact shows it so as long as Proton's copy does not change.
 *
 * Only what is short is written: [completion] reads the phone's rows as an upload does, gives each field Proton's form as
 * an edit's upload gets it (ProtonFieldForms.restoreTrimmed and keep, on Proton's copy as read now and as those downloads
 * read it), and answers what that changes, column by column, with the rows to add. Never by a download of the contact:
 * that replaces every row with Proton's copy, and a contact with no edit waiting can hold what Proton never got. Versions
 * up to 2.2.9 sent no post office box typed on the phone, only the last of two organisations, and a custom relation as
 * "contact"; and a filter rule for uploads may have kept an edit back. Such rows match nothing of Proton's, and stay.
 *
 * Two callers, both with Proton's copy at hand, so nothing is fetched for it: the one-time look of the B-100 re-sign pass
 * (ContactCardResignPass), which reads every contact's cards once per account, for each contact on the phone without an
 * edit waiting; and an edit's upload once Proton took it (PhoneCopyStore.settle), for the contact it sent. Written in one
 * step, each column only while it still holds what was read, with the marks that say the rows are now as this version's
 * download writes them (ContactsMapper.ROWS_VERSION, ShownFields). A contact that cannot be written stays as it is, and
 * its uploads keep Proton's text and form as before. Logged by ids and counts. Pure, but for the interface.
 *
 * The look marks every contact it compared, one it found whole too (2.2.10, R8E-LOOK-UNMARKED, UPD-1). Unmarked rows can be
 * an older download's, so a phone edit of them that leaves a field as such a download made it, a label taken off a number
 * or the second of two SIP addresses deleted, reads as what that download left out, and Proton's comes back on both sides.
 * True of rows nobody compared; for one the look found whole it undid the user's first such edit, weeks later perhaps.
 */
internal object LegacyPhoneCopies {

    /** What is written into row [id]: [values], while each of these columns still holds what [expected] says. */
    class Update(val id: Long, val expected: Map<String, String?>, val values: Map<String, Any?>)

    /**
     * What makes a contact's rows whole ([completion]), [rows]. [short]: the phone shows less than Proton has, by more than
     * whitespace at the end of a text. [shown]: which of Proton's listed fields the rows hold
     * (ShownFields.ofLegacyRows).
     */
    class Completion(
        private val rows: List<DataRow>,
        val updates: List<Update>,
        val inserts: List<PhoneFields.NewRow>,
        val short: Boolean,
        val shown: ShownFields,
    ) {
        val changes: Int get() = updates.sumOf { it.values.size } + inserts.size

        /**
         * Whether [now], the contact's rows after the [updates] were written, hold those and are otherwise as they were: a
         * contact marked as edited then was marked for them, by the provider, and not by an edit of the user's (UPD-3). Of an
         * updated row its updated columns alone tell: the provider fills others from them, the written-out address say.
         */
        fun isAllOf(now: List<DataRow>?): Boolean {
            if (now == null || now.size != rows.size) return false
            val updated = updates.associateBy { it.id }
            val held = now.associateBy { it.id }
            return rows.all { row ->
                val after = held[row.id]
                val update = updated[row.id]
                if (after == null || update == null) after?.content == row.content
                else update.values.all { (column, value) -> after[column].orEmpty() == value?.toString().orEmpty() }
            }
        }
    }

    /**
     * The phone's address book as the look of the re-sign pass uses it ([PhoneCopyStore]), so that a test can stand in
     * for it.
     */
    interface AddressBook {
        /**
         * Whether raw contact [rawContactId]'s rows may be short: it is the account's, no edit or deletion waits, and no mark
         * says they are whole.
         */
        fun isShort(rawContactId: Long): Boolean

        /** The data rows of raw contact [rawContactId]; null when they cannot be read. */
        fun rows(rawContactId: Long): List<DataRow>?

        /**
         * Writes [completion] and the marks into raw contact [rawContactId], all or nothing, only while neither an edit
         * nor a deletion waits. False when nothing was written.
         */
        fun complete(rawContactId: Long, completion: Completion): Boolean

        /**
         * Puts Proton's contact photo of [card] onto raw contact [rawContactId] where the phone never showed it and shows no
         * other ([unshownPhoto]), only while neither an edit nor a deletion waits; with [write] false only says whether it would.
         * Whether it did, or would.
         */
        fun showPhoto(rawContactId: Long, card: VCard, write: Boolean): Boolean
    }

    /**
     * Whether a phone copy of [server], Proton's copy, can be short of it, [trimmed] being that copy as downloads up to
     * 2.2.9 read it (null where that reads the same). From Proton's copy alone, so that the look asks the phone about few
     * contacts. True as well for several of a listed kind, of which the phone may hold more than the first (ShownFields).
     */
    fun mayBeShort(server: VCard, trimmed: VCard?): Boolean {
        fun retyped(fields: List<VCardProperty>, now: (List<String>) -> Any, before: (List<String>) -> Any) =
            fields.any { now(it.parameters.types) != before(it.parameters.types) }
        return trimmed != null ||
            server.addresses.any { !it.poBox.isNullOrBlank() || !it.extendedAddress.isNullOrBlank() || WebAddress.isList(it) } ||
            ProtonFieldForms.sipsNotDownloaded(server, emptyList()).isNotEmpty() ||
            server.telephoneNumbers.any { it.text == null } ||
            ProtonFieldForms.droppedBefore221(server.birthday) || ProtonFieldForms.droppedBefore221(server.anniversary) ||
            server.getExtendedProperties(PhoneFields.DATE_PROPERTY).any { !it.getParameter(PhoneFields.DATE_LABEL).isNullOrBlank() } ||
            retyped(server.emails, ContactFieldTypes::email, ContactFieldTypes::emailUpTo229) ||
            retyped(server.telephoneNumbers, ContactFieldTypes::phone, ContactFieldTypes::phoneUpTo229) ||
            retyped(server.addresses, ContactFieldTypes::postal, ContactFieldTypes::postalUpTo229) ||
            retyped(server.relations, ContactFieldTypes::relation, ContactFieldTypes::relationUpTo229) ||
            listOf(server.titles, server.roles, server.organizations, server.nicknames).any { it.size > 1 }
    }

    /**
     * Whether the look has the phone asked about a contact at all: its copy of [server] can be short ([mayBeShort]), or Proton has
     * a photo no version up to 2.2.9 showed, [photos] being the card with it ([plainPhoto]; null for none), which can be all it lacks.
     */
    fun asksPhone(server: VCard, trimmed: VCard?, photos: VCard?): Boolean = photos != null || mayBeShort(server, trimmed)

    /**
     * [card]'s contact photo where Proton keeps it as a vCard 3 file had it, which no version up to 2.2.9 read
     * (ContactsMapper.isPlainImage); null for any other.
     */
    fun plainPhoto(card: VCard): Photo? = ShownFields.photoOf(card, ShownFields.Kind.AVATAR)?.takeIf(ContactsMapper::isPlainImage)

    /**
     * [plainPhoto] for a contact whose [rows] hold no photo, and whose [record] does not say that the phone showed it: null too
     * for one the user deleted there, or set another photo for.
     */
    fun unshownPhoto(card: VCard, rows: List<DataRow>, record: ShownFields): Photo? =
        plainPhoto(card)?.takeIf { photo -> rows.none { it.photoKind == ShownFields.Kind.AVATAR } && record.neverShowed(photo) }

    /**
     * Makes raw contact [rawContactId]'s rows on the phone whole against Proton's copy ([completion]) and marks them, or with
     * [write] false only says what that would write; [Completion.short] says whether the phone showed less. Null when nothing
     * was, or is to be, written: Proton's copy gives an older download nothing to leave out ([mayBeShort]), an edit or a
     * deletion waits, a download of this version wrote the rows, or the provider refused.
     */
    fun repair(phone: AddressBook, rawContactId: Long, server: VCard, trimmed: VCard?, write: Boolean = true): Completion? {
        if (!mayBeShort(server, trimmed) || !phone.isShort(rawContactId)) return null
        val completion = completion(phone.rows(rawContactId)?.takeIf { it.isNotEmpty() } ?: return null, server, trimmed)
        return completion.takeIf { !write || phone.complete(rawContactId, it) }
    }

    /** [repair] for the contact of the sync record [mapping], with the names that record keeps ([withNames]). */
    suspend fun repairWithNames(
        phone: AddressBook, mapping: ContactSyncEntity, server: VCard, trimmed: VCard?, store: suspend (ContactSyncEntity) -> Unit
    ): Completion? {
        val rawContactId = mapping.androidRawContactId ?: return null
        val completion = repair(phone, rawContactId, server, trimmed, write = false) ?: return null
        return completion.takeIf { withNames(mapping, server, trimmed, store) { phone.complete(rawContactId, completion) } }
    }

    /**
     * Makes a contact's rows whole by [write], and before them the names its sync record [mapping] keeps ([recorded], stored by
     * [store]; 2.2.10, UPD-4). The other way round, the app ending between the two left the record with the cut name for good,
     * as the mark keeps the look and every upload off those rows, and the next phone edit sent a first and last name Android had
     * made of the display name. Now such an end leaves the rows without the mark, and the look, which goes on where it stood,
     * makes them whole. The names go back where the rows could not be written. Whether the rows were.
     */
    suspend fun withNames(
        mapping: ContactSyncEntity, server: VCard, trimmed: VCard?, store: suspend (ContactSyncEntity) -> Unit, write: () -> Boolean
    ): Boolean {
        val recorded = recorded(mapping, server, trimmed)
        if (recorded != mapping) store(recorded)
        if (write()) return true
        if (recorded != mapping) store(mapping)
        return false
    }

    /**
     * The sync record [mapping] of a contact whose rows are whole: a name of Proton's card it has as versions up to 2.2.9 read
     * that ([trimmed]) is as this version reads it ([server]), as after a download. By these names an upload tells one Android
     * made from one the user typed (ContactsSyncAdapter.stripInventedName, preserveServerDisplayName), and by a cut one it sent
     * that over Proton's, or a first and last name Android had made of the whole one. Not only where a row of the name changes
     * (R11-LOOK-CUT-RECORD): of a contact the phone shows by its first and last name, the record alone has Proton's longer
     * display name.
     */
    fun recorded(mapping: ContactSyncEntity, server: VCard, trimmed: VCard?): ContactSyncEntity {
        if (trimmed == null) return mapping
        fun part(recorded: String?, of: (ezvcard.property.StructuredName) -> String?): String? {
            fun read(card: VCard) = ContactsSyncAdapter.recordedNamePart(card, card.structuredName?.let(of))
            return if (recorded == read(trimmed)) read(server) else recorded
        }
        return mapping.copy(
            serverFn = whole(mapping.serverFn, server, trimmed),
            serverGiven = part(mapping.serverGiven) { it.given },
            serverFamily = part(mapping.serverFamily) { it.family },
        )
    }

    /**
     * What makes [rows], a contact's data rows a version before 2.2.10 left, whole against Proton's copy: [server] as read
     * now, [trimmed] as downloads up to 2.2.9 read it (null where that reads the same). A row that holds what neither
     * reading gives is the phone's own and stays.
     */
    fun completion(rows: List<DataRow>, server: VCard, trimmed: VCard?): Completion {
        val card = VCard()
        val fields = rows.flatMap { fieldsOf(it, card) }
        val before = fields.map { it.columns() }
        if (trimmed != null) ProtonFieldForms.restoreTrimmed(card, server, trimmed)
        ProtonFieldForms.keep(card, server, current = false)
        val changes = LinkedHashMap<DataRow, Map<String, Any?>>()
        fun change(row: DataRow, columns: Map<String, Any?>) {
            if (columns.isNotEmpty()) changes[row] = changes[row].orEmpty() + columns
        }
        fields.forEachIndexed { i, field -> change(field.row, field.columns().filter { (column, value) -> value != before[i][column] }) }
        if (trimmed != null) nameChanges(rows, server, trimmed).forEach(::change)
        val empty = rows.filter(::isEmptyNumber)
        val unread = ContactsSyncAdapter.unreadNumbersToCarry(
            server.telephoneNumbers, rows.mapNotNull { row -> phoneNumber(row) }.toSet(), empty.size
        )
        empty.zip(unread).forEach { (row, tel) -> change(row, PhoneFields.columnsOf(tel)) }
        rows.filter(::hidesItsLabel).forEach { change(it, mapOf(Event.TYPE to Event.TYPE_CUSTOM)) }
        val inserts = missingRows(rows, server)
        return Completion(
            rows = rows,
            updates = changes.map { (row, columns) -> Update(row.id, columns.keys.associateWith { row[it] }, columns) },
            inserts = inserts,
            short = inserts.isNotEmpty() || changes.any { (row, columns) -> columns.any { (column, value) -> textOf(value) != textOf(row[column]) } },
            shown = ShownFields.ofLegacyRows(server, ProtonFieldForms.listedOn(card, server)),
        )
    }

    /** A column's value for telling whether the phone shows less: whitespace at its end is nothing anybody sees. */
    private fun textOf(value: Any?): String = value?.toString().orEmpty().trimEnd()

    /** A field [completion] made of [row], and the columns a download writes of it as it stands. */
    private class Field(val row: DataRow, val columns: () -> Map<String, Any?>)

    /**
     * The fields of [row], put on [card] as an upload puts them (ContactsSyncAdapter.buildVCardFromAndroid), its names
     * aside.
     */
    private fun fieldsOf(row: DataRow, card: VCard): List<Field> = when (row.mimeType) {
        Email.CONTENT_ITEM_TYPE -> listOfNotNull(PhoneFields.email(row)?.let { email ->
            card.addEmail(email)
            Field(row) { PhoneFields.columnsOf(email) - Email.ADDRESS }
        })
        // The number stays the phone's own: a contacts app may have formatted it.
        Phone.CONTENT_ITEM_TYPE -> listOfNotNull(PhoneFields.phone(row)?.let { phone ->
            card.addTelephoneNumber(phone)
            Field(row) { PhoneFields.columnsOf(phone) - Phone.NUMBER }
        })
        StructuredPostal.CONTENT_ITEM_TYPE -> {
            val address = PhoneFields.address(row)
            card.addAddress(address)
            listOf(Field(row) { PhoneFields.columnsOf(address) })
        }
        Organization.CONTENT_ITEM_TYPE -> listOfNotNull(
            PhoneFields.organization(row)?.let { org ->
                card.addOrganization(org)
                Field(row) { PhoneFields.columnsOf(org) }
            },
            PhoneFields.title(row)?.let { title ->
                card.addTitle(title)
                Field(row) { PhoneFields.columnsOf(title) }
            },
            PhoneFields.role(row)?.let { role ->
                card.addRole(role)
                Field(row) { PhoneFields.columnsOf(role) }
            },
        )
        Note.CONTENT_ITEM_TYPE -> listOfNotNull(PhoneFields.note(row)?.let { note ->
            card.addNote(note)
            Field(row) { PhoneFields.columnsOf(note) }
        })
        Website.CONTENT_ITEM_TYPE -> listOfNotNull(PhoneFields.url(row)?.let { url ->
            card.addUrl(url)
            Field(row) { PhoneFields.columnsOf(url) }
        })
        Nickname.CONTENT_ITEM_TYPE -> listOfNotNull(PhoneFields.nickname(row)?.let { nickname ->
            card.addNickname(nickname)
            Field(row) { PhoneFields.columnsOf(nickname) }
        })
        // One that takes Proton's form is replaced on the card, so it is found there by its place.
        Relation.CONTENT_ITEM_TYPE -> listOfNotNull(PhoneFields.relation(row)?.let { related ->
            val place = card.relations.size
            card.addRelated(related)
            Field(row) { PhoneFields.columnsOf(card.relations[place]) }
        })
        else -> emptyList()
    }

    /**
     * The columns that hold the contact's name, where a download up to 2.2.9 cut it. Of a contact Proton has a structured
     * name for: the parts and the display name, all together, so that the provider completes none of them from another. Of
     * one it has none for, the display name where the name mode put it (ContactNameMode): in the name row, with the first
     * or last name when that holds it too, else alone, so that the provider splits it as it does for a download; or in the
     * nickname row, when Proton has no nickname.
     */
    private fun nameChanges(rows: List<DataRow>, server: VCard, trimmed: VCard): Map<DataRow, Map<String, Any?>> {
        val out = LinkedHashMap<DataRow, Map<String, Any?>>()
        val structured = ContactsSyncAdapter.hasStructuredName(server)
        rows.firstOrNull { it.mimeType == Nickname.CONTENT_ITEM_TYPE }?.let { row ->
            val name = wholeNickname(row[Nickname.NAME], server, trimmed)
            if (name != row[Nickname.NAME]) out[row] = mapOf(Nickname.NAME to name)
        }
        val row = rows.firstOrNull { it.mimeType == StructuredName.CONTENT_ITEM_TYPE } ?: return out
        val held = row[StructuredName.DISPLAY_NAME]
        val card = VCard().apply { structuredName = PhoneFields.name(row); held?.let { setFormattedName(it) } }
        ProtonFieldForms.restoreTrimmed(card, server, trimmed)
        val display = card.formattedName?.value.let { if (it == null || it != held) it else respaced(it, server, trimmed) ?: it }
        val parts = PhoneFields.columnsOf(card.structuredName).mapValues { (column, part) ->
            if (!structured && held != null && row[column] == held && column in GIVEN_OR_FAMILY) display else part
        }
        val partsChanged = parts.any { (column, part) -> part?.toString().orEmpty() != row[column].orEmpty() }
        if (partsChanged || display != held) {
            out[row] = mapOf(StructuredName.DISPLAY_NAME to display) + if (partsChanged || structured) parts else emptyMap()
        }
        return out
    }

    /**
     * Proton's display name where [held], one a row shows, is the cut one as the provider puts it together anew, without its
     * punctuation: by the cut name on record an upload knew it for Android's (ContactsSyncAdapter.foldPreservingCase), by the
     * whole one it does not. Null for any other.
     */
    private fun respaced(held: String, server: VCard, trimmed: VCard): String? {
        fun words(name: String?) = ContactsSyncAdapter.foldPreservingCase(name.orEmpty())
        if (server.formattedNames.any { it.value == held }) return null
        return server.formattedNames.zip(trimmed.formattedNames)
            .firstOrNull { (now, cut) -> words(cut.value) == words(held) && words(now.value) != words(held) }?.first?.value
    }

    /**
     * The display name [name] a row or a sync record holds, with Proton's text where a download up to 2.2.9 cut it
     * ([ProtonFieldForms.restoreTrimmed]).
     */
    fun whole(name: String?, server: VCard, trimmed: VCard?): String? {
        if (trimmed == null) return name
        val card = VCard().apply { name?.let { addFormattedName(FormattedName(it)) } }
        ProtonFieldForms.restoreTrimmed(card, server, trimmed)
        return card.formattedName?.value
    }

    /** [whole] for the text of a nickname row: only that of a contact Proton has neither a structured name nor a nickname for is one. */
    fun wholeNickname(name: String?, server: VCard, trimmed: VCard): String? =
        if (!ContactsSyncAdapter.hasStructuredName(server) && server.nicknames.isEmpty()) whole(name, server, trimmed) else name

    /**
     * Whether [row] is a phone row without a number: what a download up to 2.2.7 wrote of one held as a tel: URI
     * (B-100).
     */
    fun isEmptyNumber(row: DataRow): Boolean = row.mimeType == Phone.CONTENT_ITEM_TYPE && row[Phone.NUMBER].isNullOrBlank()

    private fun phoneNumber(row: DataRow): String? = if (row.mimeType == Phone.CONTENT_ITEM_TYPE) PhoneFields.phone(row)?.text else null

    /**
     * Whether [row] is a date with a label the phone does not show: a download up to 2.2.9 wrote it with the type
     * "Other".
     */
    private fun hidesItsLabel(row: DataRow): Boolean = row.mimeType == Event.CONTENT_ITEM_TYPE &&
        row[Event.TYPE] == Event.TYPE_OTHER.toString() && !row[Event.LABEL].isNullOrBlank()

    /** The rows those downloads did not write: Proton's SIP addresses after the first, and a date-time in UTC or a date without a year (ProtonFieldForms.droppedBefore221). */
    private fun missingRows(rows: List<DataRow>, server: VCard): List<PhoneFields.NewRow> {
        val sips = rows.filter { it.mimeType == PhoneFields.SIP_ROW }.mapNotNull { PhoneFields.sip(it) }
        return ProtonFieldForms.sipsNotDownloaded(server, sips).map { PhoneFields.NewRow(PhoneFields.SIP_ROW, PhoneFields.sipColumns(it.value)) } +
            missingDates(rows, server, ProtonFieldForms::droppedBefore221)
    }

    /** Proton's birthday and anniversary as rows, each that is [missed] and of whose type [rows] hold none. */
    private fun missingDates(rows: List<DataRow>, server: VCard, missed: (DateOrTimeProperty?) -> Boolean): List<PhoneFields.NewRow> =
        listOf(Event.TYPE_BIRTHDAY to server.birthday, Event.TYPE_ANNIVERSARY to server.anniversary)
            .filter { (type, date) -> missed(date) && rows.none { it.mimeType == Event.CONTENT_ITEM_TYPE && it[Event.TYPE] == type.toString() } }
            .map { (type, date) -> PhoneFields.NewRow(Event.CONTENT_ITEM_TYPE, mapOf(Event.START_DATE to ContactsMapper.parseDateProperty(date), Event.TYPE to type)) }

    /**
     * What [rows] still lack that only the one-time look marked as whole (PhoneCopy.lookedOnly): Proton's dates without a year, which the look of
     * 2.2.10 to 2.2.13 did not miss. Written with the contact's next upload, which kept them on Proton; null for none. (2.2.14, B-125)
     */
    fun yearlessDates(rows: List<DataRow>, server: VCard): Completion? = missingDates(rows, server, ProtonFieldForms::yearless).ifEmpty { null }
        ?.let { Completion(rows, updates = emptyList(), inserts = it, short = true, shown = ShownFields.NONE) }

    private val GIVEN_OR_FAMILY = setOf(StructuredName.GIVEN_NAME, StructuredName.FAMILY_NAME)

    /**
     * The line of a contact made whole, or in [dryRun] one a look would make whole, by its ids and a count; [photo]: its photo
     * too.
     */
    fun line(contactId: String, rawContactId: Long, completion: Completion?, dryRun: Boolean = false, photo: Boolean = false): String =
        "Contact copy from before 2.2.10: contact=$contactId (raw contact $rawContactId) " +
            (if (dryRun) "shows less than Proton has; the look makes it whole, " else "made whole on the phone, ") +
            "${completion?.changes ?: 0} value(s)${if (photo) " and its photo" else ""} (R7C-CUT-REPAIR, R7C-PO-BOX)"

    /** The line of a look that made [count] contacts whole; their ids at debug level ([line]). */
    fun lookLine(accountName: String, count: Int): String =
        "Contact copies from before 2.2.10: $count contact(s) of $accountName showed less than Proton has (cut text, an " +
            "address, a label, a photo) and are whole on the phone now (R7C-CUT-REPAIR, R7C-PO-BOX)"
}
