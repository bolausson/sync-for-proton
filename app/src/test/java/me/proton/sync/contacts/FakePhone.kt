package me.proton.sync.contacts

import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Event
import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Organization
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.Photo
import android.provider.ContactsContract.CommonDataKinds.Relation
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import ezvcard.Ezvcard
import ezvcard.VCard
import ezvcard.VCardVersion
import kotlinx.coroutines.runBlocking
import me.proton.sync.api.models.ContactCard
import me.proton.sync.crypto.ContactDecryptor
import me.proton.sync.db.entities.ContactSyncEntity

/** Proton's copy of one contact as its two cards' texts, read as the sync reads them. Made-up values only. */
internal class ProtonCopy(val signed: String, val encrypted: String) {

    private val parts = listOf(ContactCard.TYPE_SIGNED to signed, ContactCard.TYPE_ENCRYPTED_AND_SIGNED to encrypted)
    private val read = ContactDecryptor.legacyReadingOf(parts)

    private val merged get() = ContactDecryptor.readOf(parts, parts.map { null }).vCard

    /** As this version reads it, and with the text every download up to 2.2.9 cut, null where that reads the same. */
    val card: VCard get() = VCardText.read(merged)!!
    val trimmed: VCard? get() = read.trimmed?.let(VCardText::read)

    /** Its photos alone, as the one-time look reads them. */
    val photos: VCard? get() = read.photos?.let(VCardText::read)

    /** As those downloads read it, its photos aside: ez-vcard alone, which takes an address web keeps as a list for post office boxes. */
    val by229: VCard get() = Ezvcard.parse(read.trimmed ?: merged).first()

    private val all = (signed + "\r\n" + encrypted).replace(Regex("\r?\n "), "").lines()

    private fun nameOf(line: String) = line.substringBefore(":").substringBefore(";").substringAfter('.').uppercase()

    /** The lines of each of the properties [names] in turn, unfolded, in the card's order. */
    fun lines(vararg names: String): List<String> = names.flatMap { name -> all.filter { nameOf(it) == name } }

    /** Every property's line but the card's own and the identity (FN, UID), unfolded, as the app writes the parameters. */
    fun lines(): List<String> =
        after(card).all.filter { it.isNotEmpty() && nameOf(it) !in setOf("BEGIN", "END", "VERSION", "FN", "UID", "PRODID", "REV") }

    companion object {
        /** A contact with these encrypted [lines] beside its display name. */
        fun of(vararg lines: String, fn: String = "Sample Person"): ProtonCopy {
            fun card(content: List<String>) = (listOf("BEGIN:VCARD", "VERSION:4.0") + content + "END:VCARD").joinToString("\r\n")
            return ProtonCopy(card(listOf("FN:$fn", "UID:proton-web-1234")), card(lines.toList()))
        }

        /** What Proton holds after an upload of [vCard]: its text as the app writes and splits it. */
        fun after(vCard: VCard): ProtonCopy {
            vCard.version = VCardVersion.V4_0
            val texts = ContactDecryptor.cardTexts(VCardText.of(vCard))
            return ProtonCopy(texts.signed, texts.encrypted)
        }
    }
}

/**
 * One contact on the phone, and what the sync does with it, through the app's own pure steps: a download's rows
 * (PhoneFields.rowsOf), an edit's upload (PhoneFields.addTo, the adapter's two steps for the name ([protonsName]),
 * ProtonFieldForms.keepAll) with the step after Proton took it (PhoneCopy.settled), and what a version up to 2.2.9 left. Of the
 * provider only what it does to a name written without its parts ([stored]).
 */
internal class FakePhone(var mode: ContactNameMode = ContactNameMode.ANDROID) : LegacyPhoneCopies.AddressBook {

    val rows = mutableListOf<DataRow>()
    var mark: String? = null
    var record: ShownFields? = null
    var dirty = false

    /** The contact's sync record, of which the names it keeps of Proton's card are used here (null: not known). */
    var mapping = ContactSyncEntity("a@example.test", "c1", 1L)
    var recordedFn: String?
        get() = mapping.serverFn
        set(fn) { mapping = mapping.copy(serverFn = fn) }

    /** Whether a change of the name mode has not reached the contact yet (ContactNameReapply). */
    var modeOwed = false

    private var nextId = 1L

    /** The contact photo, set as a contacts app sets one, and its data row. */
    var photo: ByteArray? = null
        set(image) {
            field = image
            photoRow = image?.let { DataRow(PHOTO_ROW, Photo.CONTENT_ITEM_TYPE, emptyMap(), nextId++) }
        }
    var photoRow: DataRow? = null

    /** The rows an upload reads, the photo's among them. */
    private fun all(): List<DataRow> = rows + listOfNotNull(photoRow)

    fun add(mimeType: String, vararg columns: Pair<String, Any?>) {
        rows += DataRow(nextId++, mimeType, columns.associate { (column, value) -> column to value?.toString() })
        dirty = true
    }

    /** A row changed in a contacts app: the first of [mimeType] that [which] fits. */
    fun edit(mimeType: String, vararg columns: Pair<String, Any?>, which: (DataRow) -> Boolean = { true }) {
        val i = rows.indexOfFirst { it.mimeType == mimeType && which(it) }
        rows[i] = changed(rows[i], columns.toMap())
        dirty = true
    }

    fun delete(mimeType: String, which: (DataRow) -> Boolean = { true }) {
        check(rows.removeAll { it.mimeType == mimeType && which(it) })
        dirty = true
    }

    private fun changed(row: DataRow, columns: Map<String, Any?>): DataRow =
        DataRow(row.id, row.mimeType, row.columns + columns.mapValues { it.value?.toString() })

    /** The phone's [column] in every row of [mimeType]. */
    fun column(mimeType: String, column: String): List<String?> = rows.filter { it.mimeType == mimeType }.map { it[column] }

    private fun write(new: List<PhoneFields.NewRow>) {
        rows.clear()
        new.forEach { row -> rows += DataRow(nextId++, row.mimeType, stored(row.mimeType, row.columns).mapValues { it.value?.toString() }) }
        dirty = false
    }

    /**
     * What the provider stores of [columns]: for a display name written without a part, it makes the parts of that (AOSP's
     * NameSplitter; here the last word is the last name, and the rest the first).
     */
    private fun stored(mimeType: String, columns: Map<String, Any?>): Map<String, Any?> {
        val display = columns[StructuredName.DISPLAY_NAME]?.toString()
        if (mimeType != StructuredName.CONTENT_ITEM_TYPE || display.isNullOrBlank() || NAME_PARTS.any { !columns[it]?.toString().isNullOrEmpty() }) return columns
        val words = display.split(' ', '.', ',').filter { it.isNotEmpty() }
        val given = if (words.size > 1) words.dropLast(1).joinToString(" ") else words.firstOrNull()
        return columns + NAME_PARTS.associateWith { null } + mapOf(StructuredName.GIVEN_NAME to given, StructuredName.FAMILY_NAME to words.drop(1).lastOrNull())
    }

    /** This version's download of [proton]. */
    fun download(proton: ProtonCopy) {
        val card = proton.card
        write(PhoneFields.rowsOf(card, mode))
        photo = ContactsMapper.imageOf(ContactsMapper.primaryPhoto(card))
        mark = ContactsMapper.ROWS_VERSION
        val photoRows = photoRow?.let { mapOf(ShownFields.Kind.AVATAR to it) }.orEmpty()
        record = ShownFields.read(ShownFields.ofDownload(card, PhoneFields.borrowedNickname(card, mode), photo != null, false, photoRows).text())
        recordNames(card)
        modeOwed = false
    }

    /** The name alone written as a download of [proton] has it under the [mode] of now, whose copy did not change (PhoneCopyStore.writeName). */
    fun takeName(proton: ProtonCopy) {
        modeOwed = false
        val name = PhoneFields.nameRewrite(rows, proton.card, mode, record, mapping) ?: return
        check(rows.removeAll(name.gone) || name.gone.isEmpty())
        val before = rows.toList() + name.gone
        name.rows.forEach { row -> rows += DataRow(nextId++, row.mimeType, stored(row.mimeType, row.columns).mapValues { it.value?.toString() }) }
        check(name.isAllOf(before, rows))
        record = ShownFields.read(name.recordWith(record))
        recordNames(proton.card)
    }

    /** What the contact's sync record keeps of the names on [card], Proton's copy, as a download and an upload write it. */
    private fun recordNames(card: VCard, fn: String? = card.formattedName?.value) {
        mapping = mapping.copy(
            serverFn = fn, serverHasN = if (ContactsSyncAdapter.hasStructuredName(card)) 1 else 0,
            serverGiven = ContactsSyncAdapter.recordedNamePart(card, card.structuredName?.given),
            serverFamily = ContactsSyncAdapter.recordedNamePart(card, card.structuredName?.family),
        )
    }

    /** A sync that records Proton's card without writing the phone, a rule's judgement of a contact edited there say (ContactsSyncAdapter.recordWithoutWriting). */
    fun judged(proton: ProtonCopy) {
        mapping = with(ContactsSyncAdapter) { mapping.withNamesOf(proton.card) }
    }

    /**
     * The two steps an upload takes on the name of its card before Proton's copy is read, by the names on record
     * (ContactsSyncAdapter.stripInventedName, preserveServerDisplayName; those log, which no JVM test can, so
     * RecordedNamesTest holds this to their code).
     */
    private fun protonsName(card: VCard) {
        val fn = card.formattedName?.value?.trim()
        val recorded = mapping.serverFn?.trim()?.takeIf { it.isNotEmpty() }
        val n = card.structuredName
        val rebuilt = listOfNotNull(n?.given, n?.family).map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")
        if (mapping.serverHasN == 0 && recorded != null && fn != null && ContactsSyncAdapter.hasStructuredName(card) &&
            ContactsSyncAdapter.isAndroidsOwnDerivation(fn, recorded, rebuilt)
        ) {
            card.structuredName = null
            card.setFormattedName(mapping.serverFn)
        }
        val named = card.structuredName
        ContactsSyncAdapter.serverDisplayNameToRestore(
            mapping.serverHasN, mapping.serverFn, mapping.serverGiven, mapping.serverFamily, card.formattedName?.value, named?.given, named?.family,
            extraParts = if (named == null) emptyList() else named.prefixes + named.suffixes + named.additionalNames,
        )?.let { card.setFormattedName(it) }
    }

    /** 2.2.9's download of [proton]: the cut texts, no box, one SIP address, its own types, no mark. */
    fun downloadBy229(proton: ProtonCopy) {
        val card = proton.by229
        var sips = 0
        write(PhoneFields.rowsOf(card, mode).filter { it.mimeType != PhoneFields.SIP_ROW || sips++ == 0 })
        fun retyped(mimeType: String, column: String, label: String, types: List<ContactFieldTypes.RowType>) {
            rows.withIndex().filter { it.value.mimeType == mimeType }.zip(types).forEach { (row, type) ->
                rows[row.index] = changed(row.value, mapOf(column to type.type, label to type.label))
            }
        }
        retyped(Email.CONTENT_ITEM_TYPE, Email.TYPE, Email.LABEL, card.emails.map { ContactFieldTypes.emailUpTo229(it.parameters.types) })
        retyped(Phone.CONTENT_ITEM_TYPE, Phone.TYPE, Phone.LABEL, card.telephoneNumbers.map { ContactFieldTypes.phoneUpTo229(it.parameters.types) })
        retyped(StructuredPostal.CONTENT_ITEM_TYPE, StructuredPostal.TYPE, StructuredPostal.LABEL, card.addresses.map { ContactFieldTypes.postalUpTo229(it.parameters.types) })
        retyped(Relation.CONTENT_ITEM_TYPE, Relation.TYPE, Relation.LABEL, card.relations.map { ContactFieldTypes.relationUpTo229(it.parameters.types) })
        rows.replaceAll { row ->
            when {
                row.mimeType == StructuredPostal.CONTENT_ITEM_TYPE -> changed(row, mapOf(StructuredPostal.POBOX to null, StructuredPostal.NEIGHBORHOOD to null))
                row.mimeType == Event.CONTENT_ITEM_TYPE && row[Event.TYPE] == Event.TYPE_CUSTOM.toString() -> changed(row, mapOf(Event.TYPE to Event.TYPE_OTHER))
                else -> row
            }
        }
        photo = ContactsMapper.primaryPhoto(proton.card)?.data
        mark = null
        record = null
        recordNames(card)
        modeOwed = false
    }

    /**
     * The upload's card as built from the rows of [phone] (ContactsSyncAdapter.buildVCardFromAndroid, its name steps for a
     * contact with one), [NAMELESS] for one without a name.
     */
    fun card(phone: PhoneCopy = copy()): VCard = VCard().apply {
        rows.forEach { PhoneFields.addTo(this, it.mimeType, it, phone.current) }
        PhoneFields.takeNameFromNickname(this, phone)
        if (formattedName == null) setFormattedName(NAMELESS)
        // The phone's own copy of the photo, which its provider encodes anew: one byte more here.
        photo?.let { addPhoto(ezvcard.property.Photo(it + 0, ezvcard.parameter.ImageType.JPEG)) }
    }

    private fun copy() = PhoneCopy(all(), ContactsMapper.rowsCurrent(mark), record, ContactsMapper.lookKnewYearless(mark)).also {
        it.names = PhoneCopy.Names(mode == ContactNameMode.NICKNAME, modeOwed, mapping)
    }

    /** What ContactsMapper.isShowable asks Android of a photo. */
    private fun showable(photo: ezvcard.property.Photo): Boolean = ContactsMapper.imageOf(photo) != null

    /** What PhotoLikeness.samePicture sees: a phone's copy is the image and one byte more ([FakePhone]'s photos). */
    private fun samePicture(mine: ezvcard.property.Photo, proton: ezvcard.property.Photo): Boolean {
        val (copy, image) = ContactsMapper.imageOf(mine) to ContactsMapper.imageOf(proton)
        return copy != null && image != null && copy.take(image.size) == image.toList()
    }

    /** Whether the contact holds all that [proton] does (ProtonFieldForms.holdsAll, as ContactsSyncAdapter.phoneHoldsAll asks). */
    fun holdsAll(proton: ProtonCopy): Boolean {
        val phone = copy()
        return ProtonFieldForms.holdsAll(card(phone), proton.card, proton.trimmed, phone, recordedFn, phone.names.nicknameLayout, ::showable, ::samePicture)
    }

    /**
     * 2.2.9's upload of the rows as Proton got it (its buildVCardFromAndroid): the last organisation and the last nickname
     * only, the department as one unit, no post office box and no neighbourhood, a label in lower case, no type for those it
     * had no word for, dates as digits, the photo as the phone has it.
     */
    fun uploadBy229(): ProtonCopy = ProtonCopy.after(VCard().apply {
        fun DataRow.type(column: String) = this[column]?.toIntOrNull() ?: 0
        fun ezvcard.property.VCardProperty.typed(row: DataRow, column: String, custom: Int, label: String, types: Map<Int, List<String>>) {
            val type = row.type(column)
            parameters.types.addAll(if (type == custom) listOfNotNull(row[label]?.lowercase()) else types[type].orEmpty())
        }
        for (row in rows) when (row.mimeType) {
            StructuredName.CONTENT_ITEM_TYPE -> {
                structuredName = PhoneFields.name(row)
                row[StructuredName.DISPLAY_NAME]?.let { setFormattedName(it) }
            }
            Email.CONTENT_ITEM_TYPE -> row[Email.ADDRESS]?.takeIf { '@' in it && '.' in it }?.let { address ->
                addEmail(ezvcard.property.Email(address).apply {
                    typed(row, Email.TYPE, Email.TYPE_CUSTOM, Email.LABEL, mapOf(Email.TYPE_HOME to listOf("home"), Email.TYPE_WORK to listOf("work"), Email.TYPE_MOBILE to listOf("cell"), Email.TYPE_OTHER to listOf("other")))
                })
            }
            Phone.CONTENT_ITEM_TYPE -> row[Phone.NUMBER]?.let { number ->
                addTelephoneNumber(ezvcard.property.Telephone(number).apply {
                    typed(row, Phone.TYPE, Phone.TYPE_CUSTOM, Phone.LABEL, mapOf(
                        Phone.TYPE_HOME to listOf("home"), Phone.TYPE_WORK to listOf("work"), Phone.TYPE_MOBILE to listOf("cell"),
                        Phone.TYPE_FAX_HOME to listOf("home", "fax"), Phone.TYPE_FAX_WORK to listOf("work", "fax"), Phone.TYPE_PAGER to listOf("pager"),
                        Phone.TYPE_MAIN to listOf("main"), Phone.TYPE_OTHER to listOf("other"),
                    ))
                })
            }
            StructuredPostal.CONTENT_ITEM_TYPE -> addAddress(PhoneFields.address(row).apply {
                poBoxes.clear()
                extendedAddresses.clear()
                parameters.types.clear()
                typed(row, StructuredPostal.TYPE, StructuredPostal.TYPE_CUSTOM, StructuredPostal.LABEL, mapOf(StructuredPostal.TYPE_HOME to listOf("home"), StructuredPostal.TYPE_WORK to listOf("work"), StructuredPostal.TYPE_OTHER to listOf("other")))
            })
            Organization.CONTENT_ITEM_TYPE -> {
                val values = listOfNotNull(row[Organization.COMPANY], row[Organization.DEPARTMENT])
                if (values.isNotEmpty()) {
                    removeProperties(ezvcard.property.Organization::class.java)
                    addOrganization(ezvcard.property.Organization().apply { this.values.addAll(values) })
                }
                row[Organization.TITLE]?.let { addTitle(it) }
                row[Organization.JOB_DESCRIPTION]?.let { addRole(it) }
            }
            Nickname.CONTENT_ITEM_TYPE -> row[Nickname.NAME]?.let { name ->
                removeProperties(ezvcard.property.Nickname::class.java)
                addNickname(ezvcard.property.Nickname().apply { values.add(name) })
            }
            Relation.CONTENT_ITEM_TYPE -> row[Relation.NAME]?.let { name ->
                val type = when (row.type(Relation.TYPE)) {
                    Relation.TYPE_SPOUSE -> "spouse"
                    Relation.TYPE_CHILD -> "child"
                    Relation.TYPE_PARENT -> "parent"
                    Relation.TYPE_RELATIVE, Relation.TYPE_BROTHER, Relation.TYPE_SISTER -> "sibling"
                    Relation.TYPE_FRIEND -> "friend"
                    Relation.TYPE_ASSISTANT, Relation.TYPE_MANAGER -> "colleague"
                    else -> "contact"
                }
                addRelated(ezvcard.property.Related().apply { text = name; parameters.types.add(type) })
            }
            Event.CONTENT_ITEM_TYPE -> row[Event.START_DATE]?.let { date ->
                val digits = date.replace("-", "").takeIf { it.length == 8 } ?: date
                when (row.type(Event.TYPE)) {
                    Event.TYPE_BIRTHDAY -> birthday = ezvcard.property.Birthday(digits)
                    Event.TYPE_ANNIVERSARY -> anniversary = ezvcard.property.Anniversary(digits)
                    else -> addExtendedProperty(PhoneFields.DATE_PROPERTY, date).apply { row[Event.LABEL]?.let { setParameter(PhoneFields.DATE_LABEL, it) } }
                }
            }
            else -> PhoneFields.addTo(this, row.mimeType, row, current = false)
        }
        if (formattedName == null) setFormattedName(NAMELESS)
        protonsName(this)
        photo?.let { addPhoto(ezvcard.property.Photo(it + 0, ezvcard.parameter.ImageType.JPEG)) }
    }).also {
        mark = null
        record = null
        recordNames(it.card)
        dirty = false
    }

    /** The edit's upload to [proton], and what the phone keeps of it; [meanwhile] is what the user does while it runs. */
    fun upload(proton: ProtonCopy, meanwhile: FakePhone.() -> Unit = {}): ProtonCopy {
        val (after, phone) = send(proton)
        meanwhile()
        settle(phone)
        return after
    }

    /** The first half of [upload]: Proton's copy once it took the edit, and the phone's copy it was built from. */
    fun send(proton: ProtonCopy): Pair<ProtonCopy, PhoneCopy> {
        val phone = copy()
        val card = card(phone).also(::protonsName)
        ProtonFieldForms.keepAll(card, proton.card, proton.trimmed, phone, recordedFn, phone.names.nicknameLayout, ::showable, ::samePicture)
        sent = card
        return ProtonCopy.after(card) to phone
    }

    /** The card of the last upload, whose names its answer records. */
    private var sent = VCard()

    /** Its second half, once Proton's answer is here (PhoneCopyStore.settle). */
    fun settle(phone: PhoneCopy) {
        val settled = phone.settled(all())
        settled.completion?.let {
            write(it)
            mark = ContactsMapper.ROWS_VERSION
        }
        record = ShownFields.read(phone.after?.text())
        recordNames(sent, phone.ownFn)
        dirty = !settled.unchanged
        phone.server?.takeIf { LegacyPhoneCopies.plainPhoto(it) != null }?.let { showPhoto(1L, it, write = true) }
    }

    /** The other end of it, no answer (PhoneCopyStore.makeWhole): the edit waits, its rows and its record made whole all the same. */
    fun unanswered(phone: PhoneCopy) {
        val completion = phone.settled(all()).completion ?: return
        runBlocking {
            LegacyPhoneCopies.withNames(mapping, phone.server!!, phone.trimmed, { mapping = it }) {
                write(completion)
                mark = ContactsMapper.ROWS_VERSION
                if (phone.record == null) record = ShownFields.read(completion.shown.text())
                true
            }
        }
    }

    /** The first upload of a contact made on the phone. */
    fun create(): ProtonCopy {
        val phone = copy()
        val card = card(phone)
        mark = ContactsMapper.ROWS_VERSION
        record = ShownFields.read(ShownFields.ofCreate(card, PhoneCopy.digestOf(all()), phone.photoRows, phone.borrowed).text())
        recordNames(card)
        dirty = false
        return ProtonCopy.after(card)
    }

    private fun write(completion: LegacyPhoneCopies.Completion) {
        for (update in completion.updates) {
            val i = rows.indexOfFirst { it.id == update.id }
            check(update.expected.all { (column, text) -> rows[i][column] == text })
            rows[i] = changed(rows[i], stored(rows[i].mimeType, update.values))
        }
        completion.inserts.forEach { row -> rows += DataRow(nextId++, row.mimeType, row.columns.mapValues { it.value?.toString() }) }
    }

    /** What the one-time look of the re-sign pass makes of the contact and its record, [proton] being Proton's copy of it (ContactCardResignPass.completeCopy). */
    fun look(proton: ProtonCopy): LegacyPhoneCopies.Completion? {
        val photos = proton.photos?.takeIf { LegacyPhoneCopies.plainPhoto(it) != null }
        if (!LegacyPhoneCopies.asksPhone(proton.card, proton.trimmed, photos)) return null
        val completion = runBlocking { LegacyPhoneCopies.repairWithNames(this@FakePhone, mapping, proton.card, proton.trimmed) { mapping = it } }
        photos?.let { showPhoto(1L, it, write = true) }
        return completion
    }

    override fun showPhoto(rawContactId: Long, card: VCard, write: Boolean): Boolean {
        val before = record ?: ShownFields.NONE
        val proton = (if (dirty) null else LegacyPhoneCopies.unshownPhoto(card, all(), before)) ?: return false
        if (!write) return true
        photo = ContactsMapper.imageOf(proton)
        record = ShownFields.read(before.withPhoto(card, proton, photoRow!!).text())
        return true
    }

    override fun isShort(rawContactId: Long): Boolean = !dirty && !ContactsMapper.rowsCurrent(mark)

    override fun rows(rawContactId: Long): List<DataRow> = all()

    override fun complete(rawContactId: Long, completion: LegacyPhoneCopies.Completion): Boolean {
        write(completion)
        mark = ContactsMapper.ROWS_VERSION
        record = ShownFields.read((record?.orElse(completion.shown) ?: completion.shown).text())
        return true
    }

    companion object {
        private const val PHOTO_ROW = 1_000_000L

        private val NAME_PARTS =
            listOf(StructuredName.PREFIX, StructuredName.GIVEN_NAME, StructuredName.MIDDLE_NAME, StructuredName.FAMILY_NAME, StructuredName.SUFFIX)

        /** The display name of an upload whose contact has none on the phone (the app takes the first email address, or "Unknown"). */
        const val NAMELESS = "Sample Person"

        /** An edit that changes nothing but the note. */
        fun FakePhone.addNote() = add(Note.CONTENT_ITEM_TYPE, Note.NOTE to "Fixture edit")

        fun FakePhone.job(company: String?, title: String?) =
            add(Organization.CONTENT_ITEM_TYPE, Organization.COMPANY to company, Organization.TITLE to title)

        fun FakePhone.name(given: String, family: String) = add(
            StructuredName.CONTENT_ITEM_TYPE, StructuredName.GIVEN_NAME to given, StructuredName.FAMILY_NAME to family,
            StructuredName.DISPLAY_NAME to "$given $family"
        )
    }
}
