package me.proton.sync.contacts

import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Event
import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Organization
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.Relation
import android.provider.ContactsContract.CommonDataKinds.SipAddress
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import android.provider.ContactsContract.CommonDataKinds.Website
import ezvcard.VCard
import ezvcard.property.DateOrTimeProperty
import ezvcard.property.RawProperty
import me.proton.sync.contacts.ContactFieldTypes.RowType
import me.proton.sync.db.entities.ContactSyncEntity

/**
 * A contact's fields as columns of the phone's data rows, and back (2.2.10, the eighth review of 2.2.10). The one place
 * that says which column holds what, so that the download (ContactsMapper), the upload (ContactsSyncAdapter
 * .buildVCardFromAndroid) and the rows a version before 2.2.10 left short (LegacyPhoneCopies) cannot read a row in two
 * ways. [rowsOf] is all a download writes of a contact but its photos and groups, each `columnsOf` what it writes of one
 * field, with the type column and label from [ContactFieldTypes]; [addTo] puts what a row holds on an upload's card, and
 * the functions named for a kind make the field of it: null where the row holds nothing to send. Pure.
 */
internal object PhoneFields {

    /** A data row a download writes, of the kind [mimeType]. */
    class NewRow(val mimeType: String, val columns: Map<String, Any?>)

    /** A data row as an upload reads it: a column's text by the column's name, null when it is empty. */
    fun interface Row {
        operator fun get(column: String): String?
    }

    /** The vCard property that holds a SIP address, one each. */
    const val SIP_PROPERTY = "X-SIP"

    /**
     * The vCard property that holds a date that is neither a birthday nor an anniversary, and the parameter with its
     * label.
     */
    const val DATE_PROPERTY = "X-ABDATE"
    const val DATE_LABEL = "X-ABLABEL"

    /**
     * The labels a second birthday and a second anniversary go up under ([addDate]). In English whatever the phone's language:
     * they are kept on Proton, and one that changed with it would be another date to every comparison.
     */
    const val BIRTHDAY_LABEL = "Birthday"
    const val ANNIVERSARY_LABEL = "Anniversary"

    @Suppress("DEPRECATION")
    const val SIP_ROW = SipAddress.CONTENT_ITEM_TYPE

    private fun Row.text(column: String): String? = this[column]?.takeIf { it.isNotBlank() }

    /** A type column, as Cursor.getInt reads an empty one. */
    private fun Row.type(column: String): Int = this[column]?.toIntOrNull() ?: 0

    // ---- What a download writes ---------------------------------------------------------------------------------------

    /**
     * The data rows a download writes of [card], Proton's copy, but for its photos and its groups (ContactsMapper), the
     * display name of a contact without a structured one where [mode] puts it. A TEL without a number writes none: there is
     * nothing to dial, and the upload leaves such a row out anyway. Of the job titles, roles and organisations the first of
     * each, in one row, and the first value of the first nickname: an upload keeps Proton's others (ShownFields).
     */
    fun rowsOf(card: VCard, mode: ContactNameMode): List<NewRow> {
        val rows = nameRows(card, mode).toMutableList()
        fun add(mimeType: String, columns: Map<String, Any?>) {
            rows += NewRow(mimeType, columns)
        }
        card.emails.forEach { add(Email.CONTENT_ITEM_TYPE, columnsOf(it)) }
        card.telephoneNumbers.filterNot { ContactsMapper.phoneNumberOf(it).isNullOrBlank() }.forEach { add(Phone.CONTENT_ITEM_TYPE, columnsOf(it)) }
        card.addresses.forEach { add(StructuredPostal.CONTENT_ITEM_TYPE, columnsOf(it)) }
        val job = card.organization?.let { columnsOf(it) }.orEmpty() +
            card.titles.firstOrNull()?.let { columnsOf(it) }.orEmpty() + card.roles.firstOrNull()?.let { columnsOf(it) }.orEmpty()
        if (job.values.any { it != null }) add(Organization.CONTENT_ITEM_TYPE, job)
        card.notes.forEach { add(Note.CONTENT_ITEM_TYPE, columnsOf(it)) }
        for ((type, date) in listOf(Event.TYPE_BIRTHDAY to card.birthday, Event.TYPE_ANNIVERSARY to card.anniversary)) {
            ContactsMapper.parseDateProperty(date)?.let { add(Event.CONTENT_ITEM_TYPE, mapOf(Event.START_DATE to it, Event.TYPE to type)) }
        }
        card.nickname?.takeIf { it.values.isNotEmpty() }?.let { add(Nickname.CONTENT_ITEM_TYPE, columnsOf(it)) }
        card.urls.forEach { add(Website.CONTENT_ITEM_TYPE, columnsOf(it) + (Website.TYPE to Website.TYPE_OTHER)) }
        card.relations.filter { (it.text ?: it.uri) != null }.forEach { add(Relation.CONTENT_ITEM_TYPE, columnsOf(it)) }
        // Every one since 2.2.10: the upload writes one per row, and the download wrote the first only, so a second
        // went at the phone's next edit.
        card.getExtendedProperties(SIP_PROPERTY).forEach { add(SIP_ROW, sipColumns(it.value)) }
        card.getExtendedProperties(DATE_PROPERTY).forEach { add(Event.CONTENT_ITEM_TYPE, dateColumns(it.value, it.getParameter(DATE_LABEL))) }
        return rows
    }

    /** The row or rows that hold [card]'s name, its phonetic parts from the X-PHONETIC properties. */
    private fun nameRows(card: VCard, mode: ContactNameMode): List<NewRow> {
        val display = card.formattedName?.value
        val phonetic = PHONETIC.mapNotNull { (column, property) -> card.getExtendedProperty(property)?.value?.let { column to it } }
        // One of empty parts, as Proton web's editor writes it, is none (2.2.11, B-125): Android split the display name anyway.
        val name = card.structuredName?.takeIf { ContactsSyncAdapter.hasStructuredName(card) || card.formattedName == null }
        if (name != null) {
            val shown = if (display != null) mapOf(StructuredName.DISPLAY_NAME to display) else emptyMap()
            return listOf(NewRow(StructuredName.CONTENT_ITEM_TYPE, columnsOf(name) + shown + phonetic))
        }
        if (card.formattedName == null) return emptyList()
        // Proton has a display name and no structured name, which is every contact it auto-creates from a mail exchange.
        // Handing the provider a display name on its own makes it invent the other half by splitting on the dot, and then
        // rebuild the display name from the pieces, so "app@example.com" ends up shown as "app@example com". Filling one
        // component deliberately leaves the provider nothing to invent.
        val borrowed = borrowedNickname(card, mode)
        val given = when (mode) {
            ContactNameMode.GIVEN -> mapOf(StructuredName.GIVEN_NAME to display)
            ContactNameMode.FAMILY -> mapOf(StructuredName.FAMILY_NAME to display)
            // A contact whose nickname row is not free falls back to putting the display name in the first name, which
            // still leaves the provider nothing to split.
            ContactNameMode.NICKNAME -> if (borrowed == null) mapOf(StructuredName.GIVEN_NAME to display) else emptyMap()
            ContactNameMode.ANDROID -> emptyMap()
        }
        val row = NewRow(StructuredName.CONTENT_ITEM_TYPE, mapOf(StructuredName.DISPLAY_NAME to display) + given + phonetic)
        if (borrowed == null) return listOf(row)
        // The name row is skipped, so the provider has nothing to split, and the nickname becomes the contact's
        // display-name source. Phonetic components would drag a structured name back in, so they only ride along when
        // there is one.
        return listOf(NewRow(Nickname.CONTENT_ITEM_TYPE, mapOf(Nickname.NAME to borrowed))) + if (phonetic.isEmpty()) emptyList() else listOf(row)
    }

    /**
     * What takes the place of a contact's name on the phone: the rows [gone], and [rows] for them. [borrowed]: the display name among
     * these as a nickname ([borrowedNickname]).
     */
    class NameRewrite(val gone: List<DataRow>, val rows: List<NewRow>, val borrowed: String?) {
        /**
         * The contact's [record] once this is written: it says which nickname row holds the display name. Also for one 2.2.9 left without a
         * record: beside a nickname a contact rule kept from Proton nothing else tells the two apart, and the contact's next edit renamed it
         * on Proton to that nickname.
         */
        fun recordWith(record: ShownFields?): String? =
            if (record == null && borrowed == null) null else (record ?: ShownFields.NONE).withBorrowed(borrowed).text()

        /**
         * Whether [now] are the rows [before] with nothing changed but this: any other difference is the user's edit. What it wrote
         * itself is not looked at, as the provider completes a name it stores.
         */
        fun isAllOf(before: List<DataRow>, now: List<DataRow>): Boolean {
            val ids = gone.mapTo(HashSet()) { it.id }
            fun others(rows: List<DataRow>) = PhoneCopy.digestOf(rows.filterNot { row ->
                row.id in ids || row.mimeType == StructuredName.CONTENT_ITEM_TYPE ||
                    borrowed != null && row.mimeType == Nickname.CONTENT_ITEM_TYPE && row[Nickname.NAME] == borrowed
            })
            return others(before) == others(now)
        }
    }

    /**
     * The name alone of a contact on the phone written as a download of [card], Proton's copy, writes it under the name mode [mode]
     * (2.2.13, B-125), for a contact whose copy on Proton did not change: after a change of that mode, or once the name repair took a
     * first and last name off there. Written anew as a whole it lost what versions up to 2.2.9 never sent of it, a post office box
     * or a second job. Of its [rows] the name goes, and the nickname row that holds the display name by the contact's [record], or
     * without one by the name of [mapping], its sync record; never a nickname Proton has or the user typed.
     *
     * Null where there is nothing to write: Proton gives no name, or the name on the phone is one the user typed that never went up,
     * as a contact rule keeps it from Proton (R13-CON-3): Proton has no first and last name, and the one here is not its display
     * name, whole or as Android splits it. Pure.
     */
    fun nameRewrite(rows: List<DataRow>, card: VCard, mode: ContactNameMode, record: ShownFields?, mapping: ContactSyncEntity): NameRewrite? {
        val new = nameRows(card, mode).ifEmpty { return null }
        val names = (card.formattedNames.map { it.value } + mapping.serverFn).mapNotNullTo(HashSet()) { it?.trim() }
        fun holdsName(row: DataRow): Boolean {
            val text = row.takeIf { it.mimeType == Nickname.CONTENT_ITEM_TYPE }?.text(Nickname.NAME) ?: return false
            return card.nicknames.none { text in it.values } && (record?.isBorrowed(text) ?: (text.trim() in names))
        }
        val named = rows.filter { it.mimeType == StructuredName.CONTENT_ITEM_TYPE }
        if (mapping.serverHasN == 0) {
            val typed = named.any { row ->
                val shown = row.text(StructuredName.DISPLAY_NAME)?.trim()
                val parts = listOfNotNull(row.text(StructuredName.GIVEN_NAME), row.text(StructuredName.FAMILY_NAME)).joinToString(" ") { it.trim() }
                shown != null && shown !in names && names.none { ContactsSyncAdapter.isAndroidsOwnDerivation(shown, it, parts) }
            }
            if (typed || named.isEmpty() && record?.nameInNickname == true && rows.none(::holdsName)) return null
        }
        return NameRewrite(named + rows.filter(::holdsName), new, borrowedNickname(card, mode))
    }

    /**
     * The display name a download writes into the nickname row under the Nickname name [mode]: that of a contact Proton has
     * neither a structured name nor a nickname for. Null for every other contact, and under any other mode. A contact that
     * already has a nickname on Proton keeps it; borrowing that slot would overwrite something the user actually entered.
     */
    fun borrowedNickname(card: VCard, mode: ContactNameMode): String? =
        if (mode == ContactNameMode.NICKNAME && !ContactsSyncAdapter.hasStructuredName(card) && card.nickname?.values.isNullOrEmpty()) card.formattedName?.value else null

    /**
     * The same read back, for an upload's [card] built from the rows of [phone]: the display name of a contact without a name
     * row, which its nickname row holds then, made the card's display name again, and no nickname of it. Without that such a
     * contact had no name for the upload, which renamed it on Proton to its email address, or to "Unknown".
     *
     * By the layout its rows have, not by the name mode of today alone (2.2.10, R8E-NAME-MODE-LOSS): once the user chose another
     * mode, the rows keep the layout until its re-apply writes the contact, and an edit waiting on the phone goes up before
     * that. So the nickname is the name under the Nickname mode; where the record of what the phone shows says so
     * (ShownFields.nameInNickname); and without such a record, for rows of 2.2.9, where the mode's change has not reached the
     * contact yet, or the nickname is the display name Proton had for it without a structured one. A nickname row the user
     * added beside it is a nickname. [PhoneCopy.borrowed] keeps the name, for the record this upload leaves.
     */
    fun takeNameFromNickname(card: VCard, phone: PhoneCopy) {
        if (card.structuredName != null || !card.formattedName?.value.isNullOrBlank()) return
        val held = card.nicknames.filter { !it.values.firstOrNull().isNullOrBlank() }
        val nickname = held.firstOrNull { phone.record?.isBorrowed(it.values.first()) == true } ?: held.firstOrNull() ?: return
        val name = nickname.values.first()
        val names = phone.names
        fun wasProtonsName() = names.mapping?.serverHasN == 0 && name.trim() == names.mapping.serverFn?.trim()
        if (!names.nicknameMode && !(phone.record?.nameInNickname ?: (names.modeOwed || wasProtonsName()))) return
        card.setFormattedName(name)
        card.removeProperty(nickname)
        phone.borrowed = name
    }

    private val PHONETIC = listOf(
        StructuredName.PHONETIC_GIVEN_NAME to "X-PHONETIC-FIRST-NAME",
        StructuredName.PHONETIC_MIDDLE_NAME to "X-PHONETIC-MIDDLE-NAME",
        StructuredName.PHONETIC_FAMILY_NAME to "X-PHONETIC-LAST-NAME",
    )

    fun columnsOf(email: ezvcard.property.Email): Map<String, Any?> =
        mapOf(Email.ADDRESS to email.value) + typed(Email.TYPE, Email.LABEL, ContactFieldTypes.email(email.parameters.types))

    /** A phone number's, from its text or its tel: URI (ContactsMapper.phoneNumberOf). */
    fun columnsOf(phone: ezvcard.property.Telephone): Map<String, Any?> =
        mapOf(Phone.NUMBER to ContactsMapper.phoneNumberOf(phone)) + typed(Phone.TYPE, Phone.LABEL, ContactFieldTypes.phone(phone.parameters.types))

    /**
     * A postal address's, of each part the first value. Since 2.2.10 its post office box (R7C-PO-BOX: it never showed on
     * the phone, ContactsMapper.ROWS_VERSION), and its extended address ("Apt 4") as the neighbourhood, where DAVx5 puts it
     * too: one typed there in a contacts app never reached Proton. Further street lines have no column, and an upload keeps
     * Proton's (ProtonFieldForms.keep).
     */
    fun columnsOf(address: ezvcard.property.Address): Map<String, Any?> = mapOf(
        StructuredPostal.POBOX to address.poBox,
        StructuredPostal.NEIGHBORHOOD to address.extendedAddress,
        StructuredPostal.STREET to address.streetAddress,
        StructuredPostal.CITY to address.locality,
        StructuredPostal.REGION to address.region,
        StructuredPostal.POSTCODE to address.postalCode,
        StructuredPostal.COUNTRY to address.country,
    ) + typed(StructuredPostal.TYPE, StructuredPostal.LABEL, ContactFieldTypes.postal(address.parameters.types))

    /**
     * An organisation's: the company, none for an ORG of units only (`ORG:;Sales`), and its units joined by ';' as the
     * department ([WebOrganization] for one web keeps as a list).
     */
    fun columnsOf(org: ezvcard.property.Organization): Map<String, Any?> = WebOrganization.partsOf(org).let { parts ->
        mapOf(
            Organization.COMPANY to parts.firstOrNull()?.takeIf { it.isNotEmpty() },
            Organization.DEPARTMENT to parts.drop(1).takeIf { it.isNotEmpty() }?.joinToString(";"),
        )
    }

    fun columnsOf(title: ezvcard.property.Title): Map<String, Any?> = mapOf(Organization.TITLE to title.value)

    fun columnsOf(role: ezvcard.property.Role): Map<String, Any?> = mapOf(Organization.JOB_DESCRIPTION to role.value)

    fun columnsOf(note: ezvcard.property.Note): Map<String, Any?> = mapOf(Note.NOTE to note.value)

    fun columnsOf(url: ezvcard.property.Url): Map<String, Any?> = mapOf(Website.URL to url.value)

    /** A nickname's: its first value, which is all a nickname row holds. */
    fun columnsOf(nickname: ezvcard.property.Nickname): Map<String, Any?> = mapOf(Nickname.NAME to nickname.values.firstOrNull())

    /** A relation's: its name, held as text or as a URI, an upload reads a custom type's label back (R7C-RELATED-FORM). */
    fun columnsOf(related: ezvcard.property.Related): Map<String, Any?> =
        mapOf(Relation.NAME to (related.text ?: related.uri)) + typed(Relation.TYPE, Relation.LABEL, ContactFieldTypes.relation(related.parameters.types))

    /** A structured name's parts; the display name goes into the same row beside them (ContactsMapper). */
    fun columnsOf(name: ezvcard.property.StructuredName): Map<String, Any?> = mapOf(
        StructuredName.GIVEN_NAME to name.given,
        StructuredName.FAMILY_NAME to name.family,
        StructuredName.MIDDLE_NAME to name.additionalNames.joinToString(" "),
        StructuredName.PREFIX to name.prefixes.joinToString(" "),
        StructuredName.SUFFIX to name.suffixes.joinToString(" "),
    )

    @Suppress("DEPRECATION")
    fun sipColumns(address: String?): Map<String, Any?> =
        mapOf(SipAddress.SIP_ADDRESS to address, SipAddress.TYPE to SipAddress.TYPE_OTHER)

    /**
     * A custom date's ([DATE_PROPERTY]): its label shows only on a row of the custom type. Written with the type "Other"
     * through 2.2.9, one typed on the phone showed as "Other" after the next download.
     */
    fun dateColumns(date: String?, label: String?): Map<String, Any?> = mapOf(
        Event.START_DATE to date,
        Event.TYPE to if (label.isNullOrBlank()) Event.TYPE_OTHER else Event.TYPE_CUSTOM,
        Event.LABEL to label,
    )

    private fun typed(type: String, label: String, row: RowType): Map<String, Any?> = mapOf(type to row.type, label to row.label)

    // ---- What an upload sends -----------------------------------------------------------------------------------------

    /**
     * What [row], of the kind [mimeType], holds of a contact, put on its upload's [card]; nothing for a photo, a group and
     * any other kind (ContactsSyncAdapter.buildVCardFromAndroid). Each row's field is added, not set (2.2.10): a phone with
     * two organisation or nickname rows uploaded the last only. [current]: the contact's rows are as this version's download
     * writes them (ContactsMapper.rowsCurrent).
     */
    fun addTo(card: VCard, mimeType: String, row: Row, current: Boolean) {
        when (mimeType) {
            StructuredName.CONTENT_ITEM_TYPE -> {
                card.structuredName = name(row)
                row[StructuredName.DISPLAY_NAME]?.let { card.setFormattedName(it) }
                for ((column, property) in PHONETIC) row[column]?.let { card.addExtendedProperty(property, it) }
            }
            Email.CONTENT_ITEM_TYPE -> email(row)?.let { card.addEmail(it) }
            Phone.CONTENT_ITEM_TYPE -> phone(row)?.let { card.addTelephoneNumber(it) }
            Note.CONTENT_ITEM_TYPE -> note(row)?.let { card.addNote(it) }
            StructuredPostal.CONTENT_ITEM_TYPE -> card.addAddress(address(row))
            Organization.CONTENT_ITEM_TYPE -> {
                organization(row)?.let { card.addOrganization(it) }
                title(row)?.let { card.addTitle(it) }
                role(row)?.let { card.addRole(it) }
            }
            Website.CONTENT_ITEM_TYPE -> url(row)?.let { card.addUrl(it) }
            Nickname.CONTENT_ITEM_TYPE -> nickname(row)?.let { card.addNickname(it) }
            Relation.CONTENT_ITEM_TYPE -> relation(row)?.let { card.addRelated(it) }
            SIP_ROW -> sip(row)?.let { card.addExtendedProperty(SIP_PROPERTY, it) }
            Event.CONTENT_ITEM_TYPE -> addDate(card, row, current)
        }
    }

    /**
     * A date row's: the birthday or the anniversary, as a date where it names a full day (ContactDates.day), else as text;
     * any other as X-ABDATE, as the row spells it, with the label of a custom one, as for a number or an address. AOSP's
     * contacts app leaves the old label in the row of a date the user made an "Other" one, which so never reached Proton
     * (R8E-DATE-LABEL-OTHER). In rows of an older version ([current] false) the label of an "Other" date counts too: a
     * download up to 2.2.9 wrote every labelled date so ([dateColumns]).
     *
     * A vCard has one birthday and one anniversary, so of several on the phone the first is it, and the others go up as
     * X-ABDATE under that name (2.2.12; until then the last one only, and the others never left the phone). Which of them is
     * Proton's stays so ([keepDatesInPlace]). They come down as custom dates of that name.
     */
    private fun addDate(card: VCard, row: Row, current: Boolean) {
        val date = row[Event.START_DATE] ?: return
        when (row.type(Event.TYPE)) {
            Event.TYPE_BIRTHDAY -> if (hasDate(card.birthday)) addSecond(card, card.birthday, birthday(date), BIRTHDAY_LABEL) else card.birthday = birthday(date)
            Event.TYPE_ANNIVERSARY ->
                if (hasDate(card.anniversary)) addSecond(card, card.anniversary, anniversary(date), ANNIVERSARY_LABEL) else card.anniversary = anniversary(date)
            else -> {
                val label = row.text(Event.LABEL)?.takeIf { !current || row.type(Event.TYPE) == Event.TYPE_CUSTOM }
                if ((label == BIRTHDAY_LABEL || label == ANNIVERSARY_LABEL) && hasLabelled(card, dayOf(date), label)) return
                card.addExtendedProperty(DATE_PROPERTY, date).apply { if (label != null) setParameter(DATE_LABEL, label) }
            }
        }
    }

    private fun birthday(date: String) =
        ContactDates.day(date)?.let { ezvcard.property.Birthday(it) } ?: ezvcard.property.Birthday(ContactDates.digits(date))

    private fun anniversary(date: String) =
        ContactDates.day(date)?.let { ezvcard.property.Anniversary(it) } ?: ezvcard.property.Anniversary(ContactDates.digits(date))

    private fun hasDate(date: DateOrTimeProperty?): Boolean = !ContactsMapper.parseDateProperty(date).isNullOrBlank()

    /** The day [date] names, however it is spelled, as the phone gets one ([ContactsMapper.parseDateProperty]). */
    fun dayOf(date: String?): String = ContactsMapper.parseDateProperty(birthday(date.orEmpty())).orEmpty()

    private fun labelled(card: VCard, label: String): List<RawProperty> =
        card.getExtendedProperties(DATE_PROPERTY).filter { it.getParameter(DATE_LABEL) == label }

    private fun hasLabelled(card: VCard, day: String, label: String): Boolean = labelled(card, label).any { dayOf(it.value) == day }

    /** [date] on [card] as X-ABDATE named [label], unless it is the [first] once more, or there already. */
    private fun addSecond(card: VCard, first: DateOrTimeProperty?, date: DateOrTimeProperty, label: String) {
        val day = ContactsMapper.parseDateProperty(date).orEmpty()
        if (day.isBlank() || day == ContactsMapper.parseDateProperty(first) || hasLabelled(card, day, label)) return
        card.addExtendedProperty(DATE_PROPERTY, day).setParameter(DATE_LABEL, label)
    }

    /**
     * Of several birthdays or anniversaries on [card], an upload's, the one [proton] has as such stays it, whatever their
     * order on the phone, so that adding one there moves none in Proton web (2.2.12, [addDate]). Where Proton's was changed on
     * the phone, it is one Proton does not have under the name of a second one. Only a date the phone has as a birthday (or as an
     * anniversary) among its [rows] takes that place: one the user named "Birthday" is a date of its own. Where Proton's was deleted on the
     * phone, the first of the others becomes the contact's, or Proton would have none.
     */
    fun keepDatesInPlace(card: VCard, proton: VCard, rows: List<DataRow>, current: Boolean, lookedOnly: Boolean = false) {
        fun days(type: Int) = rows.filter { it.mimeType == Event.CONTENT_ITEM_TYPE && it.type(Event.TYPE) == type }.mapTo(HashSet()) { dayOf(it[Event.START_DATE]) }
        keepInPlace(card, proton, card.birthday, proton.birthday, BIRTHDAY_LABEL, days(Event.TYPE_BIRTHDAY), current, lookedOnly) { card.birthday = birthday(it) }
        keepInPlace(card, proton, card.anniversary, proton.anniversary, ANNIVERSARY_LABEL, days(Event.TYPE_ANNIVERSARY), current, lookedOnly) { card.anniversary = anniversary(it) }
    }

    private fun keepInPlace(
        card: VCard, proton: VCard, mine: DateOrTimeProperty?, theirs: DateOrTimeProperty?, label: String, typed: Set<String>, current: Boolean, lookedOnly: Boolean, put: (String) -> Unit
    ) {
        val wanted = ContactsMapper.parseDateProperty(theirs)
        if (mine == null && wanted != null) {
            // Not one the phone never got (ProtonFieldForms.carryNotDownloaded), which is no deletion.
            if (ProtonFieldForms.neverDownloaded(theirs, current, lookedOnly)) return
            // Proton's was deleted on the phone, and a second one stays: one that is a day and nothing more.
            fun plain(text: String?) = text.orEmpty().filter { it.isLetterOrDigit() }
            val next = labelled(card, label).firstOrNull { plain(it.value).isNotEmpty() && plain(it.value) == plain(dayOf(it.value)) } ?: return
            card.removeProperty(next)
            return put(dayOf(next.value))
        }
        val first = ContactsMapper.parseDateProperty(mine)?.takeIf { it.isNotBlank() } ?: return
        if (first == wanted) return
        val seconds = labelled(proton, label).mapTo(HashSet()) { dayOf(it.value) }
        val others = labelled(card, label).filter { dayOf(it.value) in typed && dayOf(it.value) !in seconds }
        val own = others.firstOrNull { dayOf(it.value) == wanted } ?: others.firstOrNull().takeIf { first in seconds } ?: return
        card.removeProperty(own)
        if (!hasLabelled(card, first, label)) card.addExtendedProperty(DATE_PROPERTY, first).setParameter(DATE_LABEL, label)
        put(dayOf(own.value))
    }

    /** An email row's address: null for one that is none, which Proton refuses. */
    fun email(row: Row): ezvcard.property.Email? {
        val address = row[Email.ADDRESS]?.takeIf { it.contains("@") && it.contains(".") } ?: return null
        return ezvcard.property.Email(address).apply {
            parameters.types.addAll(ContactFieldTypes.emailTypes(row.type(Email.TYPE), row[Email.LABEL]))
        }
    }

    /** A phone row's number: null for a row without one (B-100, ContactsSyncAdapter.unreadNumbersToCarry). */
    fun phone(row: Row): ezvcard.property.Telephone? {
        val number = row.text(Phone.NUMBER) ?: return null
        return ezvcard.property.Telephone(number).apply {
            parameters.types.addAll(ContactFieldTypes.phoneTypes(row.type(Phone.TYPE), row[Phone.LABEL]))
        }
    }

    /**
     * An address row's address, one without any part too: what a download up to 2.2.9 wrote of an address that has a post
     * office box only.
     */
    fun address(row: Row): ezvcard.property.Address = ezvcard.property.Address().apply {
        poBox = row[StructuredPostal.POBOX]
        extendedAddress = row[StructuredPostal.NEIGHBORHOOD]
        streetAddress = row[StructuredPostal.STREET]
        locality = row[StructuredPostal.CITY]
        region = row[StructuredPostal.REGION]
        postalCode = row[StructuredPostal.POSTCODE]
        country = row[StructuredPostal.COUNTRY]
        parameters.types.addAll(ContactFieldTypes.postalTypes(row.type(StructuredPostal.TYPE), row[StructuredPostal.LABEL]))
    }

    /**
     * An organisation row's company and department: the department split back into the units the download joined with ';',
     * and an empty company kept before them, where the department alone went up as the company until 2.2.10 (R8C-REV-12).
     * Null for a row that holds a job title or a role only. A field emptied in a contacts app can be left as an empty text,
     * which is none here and in [title], [role] and [nickname].
     */
    fun organization(row: Row): ezvcard.property.Organization? {
        val company = row.text(Organization.COMPANY)
        val department = row.text(Organization.DEPARTMENT)
        if (company == null && department == null) return null
        return ezvcard.property.Organization().apply {
            values.add(company.orEmpty())
            if (department != null) values.addAll(department.split(';'))
        }
    }

    fun title(row: Row): ezvcard.property.Title? = row.text(Organization.TITLE)?.let { ezvcard.property.Title(it) }

    fun role(row: Row): ezvcard.property.Role? = row.text(Organization.JOB_DESCRIPTION)?.let { ezvcard.property.Role(it) }

    fun note(row: Row): ezvcard.property.Note? = row[Note.NOTE]?.let { ezvcard.property.Note(it) }

    fun url(row: Row): ezvcard.property.Url? = row[Website.URL]?.let { ezvcard.property.Url(it) }

    fun nickname(row: Row): ezvcard.property.Nickname? =
        row.text(Nickname.NAME)?.let { ezvcard.property.Nickname().apply { values.add(it) } }

    /** A SIP address row's address. */
    @Suppress("DEPRECATION")
    fun sip(row: Row): String? = row.text(SipAddress.SIP_ADDRESS)

    /** A relation row's, its name as text; one the phone left takes Proton's form back (ProtonFieldForms.keep). */
    fun relation(row: Row): ezvcard.property.Related? {
        val name = row[Relation.NAME] ?: return null
        return ezvcard.property.Related().apply {
            text = name
            parameters.types.addAll(ContactFieldTypes.relationTypes(row.type(Relation.TYPE), row[Relation.LABEL]))
        }
    }

    /** A name row's parts, each list with one value, empty for none. */
    fun name(row: Row): ezvcard.property.StructuredName = ezvcard.property.StructuredName().apply {
        given = row[StructuredName.GIVEN_NAME]
        family = row[StructuredName.FAMILY_NAME]
        additionalNames.add(row[StructuredName.MIDDLE_NAME].orEmpty())
        prefixes.add(row[StructuredName.PREFIX].orEmpty())
        suffixes.add(row[StructuredName.SUFFIX].orEmpty())
    }
}
