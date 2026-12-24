package me.proton.sync.contacts

import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Event
import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.Organization
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.Relation
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal
import android.provider.ContactsContract.Data
import me.proton.sync.contacts.ContactFieldTypes.RowType

/**
 * What a contact's rows hold that no upload up to 2.2.9 sent, for its new copy after a start-over ([StartOverContacts],
 * 2.2.10, R13-CON-1). Proton has none of it, so it is not in the copy that came down, and went with the old rows:
 *  - the type of a number, an address or a relation those uploads had no word for ("Work mobile" went up without one, a
 *    mother as "contact"), a relation's label, and the capitals of any other label;
 *  - a postal address's post office box and neighbourhood;
 *  - every job, nickname and anniversary but the last, and with two jobs which title and role goes with which;
 *  - that the last job's department is one, where it has no company (they sent it as the company; 2.2.13);
 *  - what stands in place of an email address and is none ("ask@home"), which no version sends (PhoneFields.email).
 * On a phone that is only updated all of it stays in the contact's rows (LegacyPhoneCopies), and the contact's next edit
 * sends it. So it goes onto the new copy's rows ([of]), from where the next edit sends it the same way, and the contact is
 * there once. Not at once, as a change of the phone's: that sent contacts nobody had edited, and took each out of its groups
 * where those could not be read in that sync (tried and taken back, review of CON-B-2). Looked at again for 2.2.13, now that such
 * a sync waits for the groups (StartOverContacts.waitsForGroups), and left so: an upload replaces the whole contact, nobody
 * having touched it, and leaves out its pinned keys where the signature of their card fails (ContactsSyncAdapter
 * .keyFieldsToCarry); and a detail somebody deleted in Proton web meanwhile, which looks like one never sent, would go back there
 * unseen. The first try, both copies left on the phone for good, also kept every contact twice whose company, nickname or relation
 * somebody had changed in Proton web meanwhile (review of R13-CON-1).
 *
 * So each detail goes only where the copy says of it just what those uploads sent, or nothing: a number whose copy has another
 * type, a relation, an address or a last job that is another on Proton now, was changed there since, and Proton's stands, as in
 * every download. The default number and email address go along too, which Android keeps in these rows. Pure.
 */
internal object UnsentDetails {

    /**
     * What a contact's new copy gets of its old one: [changes], columns of the copy's own rows by the row's id, and [rows], old
     * rows it gets as well. [written]: all of these as the copy has them then, for its record of what the phone shows
     * (ShownFields.withRows, 2.2.13).
     */
    class Details(val changes: Map<Long, Map<String, String?>>, val rows: List<DataRow>, val written: List<DataRow> = rows) {

        /** The rows of the [copy] with them. */
        fun on(copy: List<DataRow>): List<DataRow> =
            copy.map { row -> changes[row.id]?.let { DataRow(row.id, row.mimeType, row.columns + it, row.version) } ?: row } + rows
    }

    /** The columns read of the rows, whatever their kind: a type and its label are the same two in each ([typeOf]). */
    val COLUMNS: List<String> = listOf(
        Phone.NUMBER, Phone.TYPE, Phone.LABEL,
        StructuredPostal.STREET, StructuredPostal.POBOX, StructuredPostal.NEIGHBORHOOD, StructuredPostal.CITY, StructuredPostal.REGION,
        StructuredPostal.POSTCODE, StructuredPostal.COUNTRY,
        Organization.COMPANY, Organization.DEPARTMENT, Organization.TITLE, Organization.JOB_DESCRIPTION, Data.IS_SUPER_PRIMARY,
    ).distinct()

    /** The kinds of row read. */
    val KINDS: List<String> = listOf(
        Phone.CONTENT_ITEM_TYPE, Email.CONTENT_ITEM_TYPE, StructuredPostal.CONTENT_ITEM_TYPE, Relation.CONTENT_ITEM_TYPE,
        Organization.CONTENT_ITEM_TYPE, Nickname.CONTENT_ITEM_TYPE, Event.CONTENT_ITEM_TYPE,
    )

    /**
     * What the [copy] of a contact gets of its [old] rows. [name]: the copy's display name as [letters] tells it, which the
     * Nickname name mode keeps in a nickname row, and which is no nickname then.
     */
    fun of(old: List<DataRow>, copy: List<DataRow>, name: String): Details {
        val changes = LinkedHashMap<Long, MutableMap<String, String?>>()
        val more = ArrayList<DataRow>()
        fun DataRow.gets(column: String, value: String?) {
            changes.getOrPut(id) { LinkedHashMap() }[column] = value
        }
        types(old, copy) { row, own -> row.gets(Phone.TYPE, "${own.type}"); row.gets(Phone.LABEL, own.label) }
        places(old, copy, more) { row, column, text -> row.gets(column, text) }
        jobs(old, copy, more) { row, column, text -> row.gets(column, text) }
        dates(old, copy, more) { row, date -> row.gets(Event.START_DATE, date) }
        val known = copy.filter { it.mimeType == Nickname.CONTENT_ITEM_TYPE }.mapTo(hashSetOf(name)) { letters(it[Nickname.NAME]) }
        val nicknames = old.filter { it.mimeType == Nickname.CONTENT_ITEM_TYPE && it[Nickname.NAME] != null }
        more += nicknames.dropLast(1).filter { letters(it[Nickname.NAME]).isNotEmpty() && known.add(letters(it[Nickname.NAME])) }
        more += old.filter { isNoAddress(it) && sameIn(copy, it) == null }
        // The one Android dials or writes to unasked: a flag of the row, which Proton knows nothing of.
        for (row in old) if (row[Data.IS_SUPER_PRIMARY] == "1" && (row.mimeType == Phone.CONTENT_ITEM_TYPE || row.mimeType == Email.CONTENT_ITEM_TYPE)) {
            sameIn(copy, row)?.takeIf { it[Data.IS_SUPER_PRIMARY] != "1" }?.gets(Data.IS_SUPER_PRIMARY, "1")
        }
        return Details(changes, more, Details(changes, emptyList()).on(copy).filter { it.id in changes } + more)
    }

    /**
     * Each old row whose type those uploads sent as another: [set] for the row of the copy that has that one. Uploads before
     * 1.4.27 sent no type of a number or an address at all, so a copy without any takes the phone's; one that has a type
     * somewhere was sent by a later version, and an "Other" in it is what Proton has.
     */
    private fun types(old: List<DataRow>, copy: List<DataRow>, set: (DataRow, RowType) -> Unit) {
        val taken = HashSet<Long>()
        val noneTyped = copy.none { row -> untyped(row.mimeType)?.let { none -> typeOf(row).let { it != null && it != none } } == true }
        for (row in old) {
            val own = typeOf(row)?.takeIf { it != untyped(row.mimeType) } ?: continue
            val same = copy.filter { it.id !in taken && it.mimeType == row.mimeType && heldIn(it) == heldIn(row) }
            val sent = sentUpTo229(row.mimeType, own)
            val shown = same.firstOrNull { typeOf(it) == own } ?: same.firstOrNull { typeOf(it) == sent }
                ?: same.firstOrNull { noneTyped && typeOf(it).let { type -> type != null && type == untyped(row.mimeType) } } ?: continue
            taken += shown.id
            if (typeOf(shown) != own) set(shown, own)
        }
    }

    /** The type a download gives a number or an address Proton has without one ("Other"); null for a relation, whose was always sent. */
    private fun untyped(mimeType: String): RowType? = when (mimeType) {
        Phone.CONTENT_ITEM_TYPE -> ContactFieldTypes.phone(emptyList())
        Email.CONTENT_ITEM_TYPE -> ContactFieldTypes.email(emptyList())
        StructuredPostal.CONTENT_ITEM_TYPE -> ContactFieldTypes.postal(emptyList())
        else -> null
    }

    /** The post office box and the neighbourhood of each address, for the copy's same address without; [more] gets one that is nothing else. */
    private fun places(old: List<DataRow>, copy: List<DataRow>, more: MutableList<DataRow>, set: (DataRow, String, String) -> Unit) {
        val taken = HashSet<Long>()
        for (row in old) {
            if (row.mimeType != StructuredPostal.CONTENT_ITEM_TYPE || BOX.all { row[it].isNullOrBlank() }) continue
            val place = sameIn(copy.filter { it.id !in taken }, row)
            if (place == null) {
                if (PLACE.all { row[it].isNullOrBlank() }) more += row
                continue
            }
            taken += place.id
            for (column in BOX) if (place[column].isNullOrBlank()) row[column]?.takeIf { it.isNotBlank() }?.let { set(place, column, it) }
        }
    }

    /**
     * Every job but the last whose employer the copy does not have. The last is the one those uploads took: a company or a
     * department that is there, an emptied one too, which a contacts app leaves as an empty text. The titles and roles of all
     * went up, and came down as the copy's first: one that goes along with its own employer is taken off the last one's, which
     * gets its own back.
     */
    private fun jobs(old: List<DataRow>, copy: List<DataRow>, more: MutableList<DataRow>, set: (DataRow, String, String?) -> Unit) {
        val jobs = old.filter { it.mimeType == Organization.CONTENT_ITEM_TYPE && (it[Organization.COMPANY] != null || it[Organization.DEPARTMENT] != null) }
        val theirs = copy.filter { it.mimeType == Organization.CONTENT_ITEM_TYPE }
        jobs.lastOrNull()?.let { departmentAlone(it, jobs, theirs) }?.let { row ->
            set(row, Organization.DEPARTMENT, row[Organization.COMPANY])
            set(row, Organization.COMPANY, null)
        }
        val unsent = jobs.dropLast(1).filter { job -> employer(job).isNotEmpty() && theirs.none { employer(it) == employer(job) } }
        if (unsent.isEmpty()) return
        more += unsent
        val last = theirs.firstOrNull { employer(it) == employer(jobs.last()) } ?: return
        for (column in listOf(Organization.TITLE, Organization.JOB_DESCRIPTION)) {
            val shown = letters(last[column])
            if (shown.isEmpty() || shown == letters(jobs.last()[column])) continue
            if (unsent.any { letters(it[column]) == shown }) set(last, column, jobs.last()[column])
        }
    }

    /**
     * The copy's job that shows as its company what [sent], the one of the old [jobs] those uploads took, has as a department without
     * a company (2.2.13, B-125): they sent it so (`ORG:Sales`, R8C-REV-12). Moved back, the contact's next edit sends the department
     * as one, as it does on a phone that is only updated. Null where the copy has a department itself, which somebody gave it on
     * Proton since, and where another of the old jobs has that text as its company.
     */
    private fun departmentAlone(sent: DataRow, jobs: List<DataRow>, theirs: List<DataRow>): DataRow? {
        val department = letters(sent[Organization.DEPARTMENT])
        if (department.isEmpty() || !sent[Organization.COMPANY].isNullOrBlank() || jobs.any { letters(it[Organization.COMPANY]) == department }) return null
        return theirs.firstOrNull { letters(it[Organization.COMPANY]) == department && it[Organization.DEPARTMENT].isNullOrBlank() }
    }

    /**
     * Of two or more birthdays or anniversaries, Proton has the last, as uploads up to 2.2.11 sent it. The copy's row gets the
     * first, and the others go after it. Not those a later upload sent, which came down as custom dates (PhoneFields.addDate).
     */
    private fun dates(old: List<DataRow>, copy: List<DataRow>, more: MutableList<DataRow>, set: (DataRow, String?) -> Unit) {
        for (type in listOf(Event.TYPE_BIRTHDAY, Event.TYPE_ANNIVERSARY)) {
            fun List<DataRow>.ofType() = filter { it.mimeType == Event.CONTENT_ITEM_TYPE && it[Event.TYPE] == "$type" && !it[Event.START_DATE].isNullOrBlank() }
            fun day(row: DataRow) = ContactDates.digits(row[Event.START_DATE].orEmpty())
            val shown = copy.ofType().singleOrNull() ?: continue
            val dates = old.ofType()
            val last = dates.lastOrNull()?.takeIf { day(it) == day(shown) } ?: continue
            val label = if (type == Event.TYPE_BIRTHDAY) PhoneFields.BIRTHDAY_LABEL else PhoneFields.ANNIVERSARY_LABEL
            val sent = copy.filter { it.mimeType == Event.CONTENT_ITEM_TYPE && it[Event.TYPE] == "${Event.TYPE_CUSTOM}" && it[Event.LABEL] == label }.map(::day)
            val others = dates.filter { day(it) != day(last) && day(it) !in sent }.distinctBy(::day)
            if (others.isEmpty()) continue
            set(shown, others.first()[Event.START_DATE])
            more += others.drop(1) + last
        }
    }

    private val BOX = listOf(StructuredPostal.POBOX, StructuredPostal.NEIGHBORHOOD)
    private val PLACE = listOf(StructuredPostal.STREET, StructuredPostal.CITY, StructuredPostal.REGION, StructuredPostal.POSTCODE, StructuredPostal.COUNTRY)

    /**
     * A text by its letters and digits in lower case: 2.2.9 left out the space where web folded a text
     * (ContactDecryptor.trimmedReading). One without either (an emoji) as it is.
     */
    fun letters(text: String?): String = text.orEmpty().let { StartOverContacts.words(it).joinToString("").ifEmpty { it.trim() } }

    /** Whether [row] is an email row whose text is no address an upload sends (PhoneFields.email). */
    fun isNoAddress(row: DataRow): Boolean = row.mimeType == Email.CONTENT_ITEM_TYPE && !row[Email.ADDRESS].isNullOrBlank() && PhoneFields.email(row) == null

    private fun employer(job: DataRow): String = listOf(Organization.COMPANY, Organization.DEPARTMENT).map { letters(job[it]) }
        .joinToString("")

    /** What [row] is a number, an address or a relation of, whatever its type; null for a row of another kind. */
    private fun heldIn(row: DataRow): String? = when (row.mimeType) {
        Phone.CONTENT_ITEM_TYPE -> StartOverContacts.number(row[Phone.NUMBER].orEmpty())
        Email.CONTENT_ITEM_TYPE -> row[Email.ADDRESS].orEmpty().trim().lowercase()
        StructuredPostal.CONTENT_ITEM_TYPE -> PLACE.joinToString("\n") { letters(row[it]) }
        Relation.CONTENT_ITEM_TYPE -> letters(row[Relation.NAME])
        else -> null
    }

    /** The row of [copy] that holds what [row] does ([heldIn]), one of the same type first. */
    private fun sameIn(copy: List<DataRow>, row: DataRow): DataRow? = copy.filter { it.mimeType == row.mimeType && heldIn(it) == heldIn(row) }
        .let { same -> same.firstOrNull { it[Phone.TYPE] == row[Phone.TYPE] } ?: same.firstOrNull() }

    /** The type of [row], with the label of a custom one; null for a row of a kind that has none here, and for no label. */
    private fun typeOf(row: DataRow): RowType? {
        if (heldIn(row) == null) return null
        // The same column in each of the four kinds, and so is the custom type's value.
        val type = row[Phone.TYPE]?.toIntOrNull() ?: return null
        return if (type == Phone.TYPE_CUSTOM) row[Phone.LABEL]?.trim()?.takeIf { it.isNotEmpty() }?.let { RowType(type, it) } else RowType(type)
    }

    /** What a download of this version makes of the TYPE an upload up to 2.2.9 sent for [own], in a row of the kind [mimeType]. */
    private fun sentUpTo229(mimeType: String, own: RowType): RowType = when (mimeType) {
        Phone.CONTENT_ITEM_TYPE -> ContactFieldTypes.phone(ContactFieldTypes.phoneTypesUpTo229(own.type, own.label))
        Email.CONTENT_ITEM_TYPE -> ContactFieldTypes.email(ContactFieldTypes.emailTypesUpTo229(own.type, own.label))
        StructuredPostal.CONTENT_ITEM_TYPE -> ContactFieldTypes.postal(ContactFieldTypes.postalTypesUpTo229(own.type, own.label))
        else -> ContactFieldTypes.relation(ContactFieldTypes.relationTypesUpTo229(own.type))
    }
}
