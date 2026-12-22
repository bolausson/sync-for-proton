package me.proton.sync.backup

import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.GroupMembership
import android.provider.ContactsContract.CommonDataKinds.Im
import android.provider.ContactsContract.CommonDataKinds.Photo
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.Groups
import android.provider.ContactsContract.RawContacts
import ezvcard.VCard
import ezvcard.VCardDataType
import ezvcard.VCardVersion
import ezvcard.parameter.ImageType
import ezvcard.property.Birthday
import ezvcard.property.Impp
import ezvcard.property.RawProperty
import ezvcard.property.StructuredName
import ezvcard.property.Uid
import me.proton.sync.calendar.ICalUtils
import me.proton.sync.contacts.ContactDates
import me.proton.sync.contacts.ContactFieldTypes
import me.proton.sync.contacts.ContactsMapper
import me.proton.sync.contacts.DataRow
import me.proton.sync.contacts.PhoneFields
import me.proton.sync.contacts.ShownFields
import java.time.DateTimeException
import java.time.MonthDay

/**
 * A contact of the phone as the vCard the phone's copy gets (PhoneCopyWriter, 2.2.10): its rows read as an upload reads
 * them (PhoneFields.addTo), but with all the phone shows, where an upload leaves out what Proton does not take: the photo
 * at its full size, an instant messenger, an address that is none. The app's own database, which an upload compares with
 * to send Proton's form of a field, is not there when a copy is made, so this is the phone's form. Pure, so that it is
 * tested without a phone.
 *
 * vCard 3.0, not the 4.0 of Proton's exports and the app's backups: the phone's own contacts app has to take the file too,
 * and Android's is known to read 2.1 and 3.0 and to refuse a newer file whole (AOSP Contacts, ImportVCardActivity;
 * REG-T08b in docs/TEST_PLAN.md is the check on a phone). Proton web takes 3.0 as well as 4.0 (WebClients
 * contacts/helpers/import.ts; not 2.1). What 3.0 has no word for goes in under its 4.0 name, where every reader that knows
 * it finds it ([asVersion3]).
 */
internal object PhoneCopyContacts {

    /** What a contact is read by, beside its data rows ([Contact]). */
    val COLUMNS = arrayOf(RawContacts._ID, RawContacts.DISPLAY_NAME_PRIMARY, RawContacts.SYNC1, RawContacts.SYNC2, RawContacts.SYNC3)

    /** The columns of a data row: those a field uses, and the photo's file (Photo.PHOTO_FILE_ID, Samsung's DATA2). */
    val DATA_COLUMNS = arrayOf(
        Data.DATA1, Data.DATA2, Data.DATA3, Data.DATA4, Data.DATA5, Data.DATA6, Data.DATA7, Data.DATA8, Data.DATA9, Data.DATA10,
        Data.DATA14,
    )

    /** What [groupName] reads a group by. */
    val GROUP_COLUMNS = arrayOf(
        Groups._ID, Groups.TITLE, Groups.DELETED, Groups.SYSTEM_ID, Groups.GROUP_IS_READ_ONLY, Groups.AUTO_ADD, Groups.FAVORITES
    )

    /** A raw contact of the app's address books. */
    class Contact(columns: PhoneFields.Row) {
        val id: Long = columns[RawContacts._ID]?.toLongOrNull() ?: 0L

        /** The name the phone shows for it, whatever it is made of (a number, a company), when it has no other. */
        val shownName: String? = columns[RawContacts.DISPLAY_NAME_PRIMARY]?.takeIf { it.isNotBlank() }

        /** The UID a contact made on this phone goes to Proton with (ContactsSyncAdapter.pendingCreateUid); no other has one here. */
        val uid: String? = columns[RawContacts.SYNC1]?.takeIf { it.isNotBlank() }

        /** Whether its rows are as this version's download writes them, which says what an "Other" date's label means. */
        val rowsCurrent: Boolean = ContactsMapper.rowsCurrent(columns[RawContacts.SYNC2])

        /** What the sync keeps of its fields, for the name it may have put into the nickname (ContactNameMode.NICKNAME). */
        val record: ShownFields? = ShownFields.read(columns[RawContacts.SYNC3])
    }

    /**
     * The name of group [row], or null for one deleted on the phone and for those Android or a contacts app keeps for
     * itself, as the sync leaves them alone (ContactGroupRows). As the phone shows it: a new name Proton has not got yet
     * goes into the copy, where an upload names the group as Proton has it.
     */
    fun groupName(row: PhoneFields.Row): String? {
        fun isSet(column: String) = (row[column]?.toLongOrNull() ?: 0L) != 0L
        if (isSet(Groups.DELETED) || isSet(Groups.GROUP_IS_READ_ONLY) || isSet(Groups.AUTO_ADD) || isSet(Groups.FAVORITES)) return null
        if (!row[Groups.SYSTEM_ID].isNullOrBlank()) return null
        return row[Groups.TITLE]?.takeIf { it.isNotBlank() }
    }

    /**
     * [contact] with its data [rows] in their order, the names of its groups from [groups] (by row id) and the images
     * [image] gives for a photo row, null for one that cannot be read.
     */
    fun card(contact: Contact, rows: List<DataRow>, groups: Map<Long, String>, image: (DataRow) -> ByteArray?): VCard {
        val card = VCard(VCardVersion.V3_0)
        contact.uid?.let { card.uid = Uid(it) }
        val categories = LinkedHashSet<String>()
        // The contact photo first, as an upload has it, for Proton web shows the first; a download writes its row anew, which
        // puts it behind the portrait.
        for (row in rows.filter { it.photoKind != null }.sortedBy { it.photoKind == ShownFields.Kind.PORTRAIT }) {
            image(row)?.takeIf { it.isNotEmpty() }?.let { card.addPhoto(photo(it, row)) }
        }
        for (raw in rows.filter { it.photoKind == null }) {
            val row = readable(raw)
            when {
                row.mimeType == GroupMembership.CONTENT_ITEM_TYPE ->
                    row[GroupMembership.GROUP_ROW_ID]?.toLongOrNull()?.let { groups[it] }?.let { categories.add(it) }
                row.mimeType == MESSENGER -> messenger(row)?.let { card.addImpp(it) }
                // Proton refuses a contact with an address that is none, so it goes along as text no reader takes for one.
                row.mimeType == Email.CONTENT_ITEM_TYPE && PhoneFields.email(row) == null ->
                    row[Email.ADDRESS]?.takeIf { it.isNotBlank() }?.let { address ->
                        val types = ContactFieldTypes.emailTypes(row[Email.TYPE]?.toIntOrNull() ?: 0, row[Email.LABEL])
                        card.addExtendedProperty(NO_ADDRESS, address).apply { parameters.types.addAll(types) }
                    }
                else -> PhoneFields.addTo(card, row.mimeType, row, contact.rowsCurrent)
            }
        }
        if (categories.isNotEmpty()) card.setCategories(*categories.toTypedArray())
        nameOf(card, contact)
        asVersion3(card)
        return card
    }

    /**
     * [card] with what vCard 3.0 does not have, and ez-vcard would leave out of it, under its 4.0 name: an anniversary, a
     * relation, a birthday that is no full date. The first two say what they are, or Proton web keeps the date as text and
     * a name with its escapes doubled. A birthday without a year is a date of 1604 marked as one, as Apple's exports have
     * it: Proton web drops the "--06-01" Android itself writes, and this app reads the mark back
     * (ContactsMapper.parseDateProperty). A name of its parts, which 3.0 always has, is empty for a contact without one.
     */
    private fun asVersion3(card: VCard) {
        if (card.structuredName == null) card.structuredName = StructuredName()
        card.birthday?.text?.let { text ->
            card.removeProperty(card.birthday)
            val day = try { MonthDay.parse(ContactDates.toExtended(text) ?: text) } catch (_: DateTimeException) { null }
            if (day == null) card.addExtendedProperty("BDAY", text)
            else card.birthday = Birthday(day.atYear(NO_YEAR)).apply { setParameter("X-APPLE-OMIT-YEAR", "$NO_YEAR") }
        }
        card.anniversary?.let { date ->
            card.removeProperty(date)
            val day = date.date
            card.addProperty(if (day != null) RawProperty("ANNIVERSARY", "$day", VCardDataType.DATE) else text("ANNIVERSARY", date.text))
        }
        for (relation in card.relations.toList()) {
            card.removeProperty(relation)
            card.addProperty(text("RELATED", relation.text).apply { parameters.types.addAll(relation.parameters.types) })
        }
        // A link has no escapes in 3.0; ez-vcard puts them into one with a comma, and Proton web takes them for part of it.
        for (link in card.urls.toList()) {
            card.removeProperty(link)
            card.addExtendedProperty("URL", link.value)
        }
    }

    /** Text under a name vCard 3.0 does not have; ez-vcard writes such a value as it is given. */
    private fun text(name: String, value: String) = RawProperty(name, ICalUtils.escapeText(value), VCardDataType.TEXT)

    /** Apple's year for a birthday without one, a leap year. */
    private const val NO_YEAR = 1604

    /**
     * The display name every vCard needs: the phone's, and for a contact without one what the phone shows in its place.
     * A nickname that only holds the display name (ContactNameMode.NICKNAME) is none of the contact's.
     */
    private fun nameOf(card: VCard, contact: Contact) {
        val nickname = card.nickname
        if (card.structuredName == null && nickname != null && contact.record?.isBorrowed(nickname.values.first()) == true) {
            if (card.formattedName == null) card.setFormattedName(nickname.values.first())
            card.removeProperty(nickname)
        }
        if (!card.formattedName?.value.isNullOrBlank()) return
        val shown = contact.shownName ?: card.emails.firstOrNull()?.value ?: card.telephoneNumbers.firstOrNull()?.text
        card.setFormattedName(shown ?: "Unknown")
    }

    /** The file of photo row [row] in the phone's photo store, null for a photo as small as its thumbnail. */
    fun imageFile(row: DataRow): Long? =
        row[if (row.mimeType == Photo.CONTENT_ITEM_TYPE) Photo.PHOTO_FILE_ID else Data.DATA2]?.toLongOrNull()?.takeIf { it > 0 }

    /** Samsung's portrait beside the contact photo goes along marked, as an upload sends it (readSamsungPortraitForUpload). */
    private fun photo(image: ByteArray, row: DataRow) = ezvcard.property.Photo(image, typeOf(image)).apply {
        if (row.photoKind == ShownFields.Kind.PORTRAIT) {
            parameters.put(ContactsMapper.PORTRAIT_PARAM_NAME, ContactsMapper.PORTRAIT_PARAM_VALUE)
        }
    }

    /** What kind of image it is, by its first bytes: the phone keeps a photo with a transparent background as PNG. */
    private fun typeOf(image: ByteArray): ImageType {
        val start = String(image, 0, minOf(12, image.size), Charsets.ISO_8859_1)
        return when {
            start.drop(1).startsWith("PNG") -> ImageType.PNG
            start.startsWith("GIF8") -> ImageType.GIF
            start.startsWith("RIFF") && start.endsWith("WEBP") -> ImageType.get("webp", "image/webp", "webp")
            else -> ImageType.JPEG
        }
    }

    /** An instant messenger row: no upload sends one, so the phone's is the only one there is. */
    @Suppress("DEPRECATION")
    private fun messenger(row: DataRow): Impp? {
        val name = row[Im.DATA]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val scheme = when (row[Im.PROTOCOL]?.toIntOrNull()) {
            Im.PROTOCOL_AIM -> "aim"
            Im.PROTOCOL_MSN -> "msnim"
            Im.PROTOCOL_YAHOO -> "ymsgr"
            Im.PROTOCOL_SKYPE -> "skype"
            Im.PROTOCOL_QQ -> "qq"
            Im.PROTOCOL_GOOGLE_TALK, Im.PROTOCOL_JABBER -> "xmpp"
            Im.PROTOCOL_ICQ -> "icq"
            Im.PROTOCOL_NETMEETING -> "netmeeting"
            else -> row[Im.CUSTOM_PROTOCOL].orEmpty().lowercase().filter { it in 'a'..'z' }.ifEmpty { "im" }
        }
        return Impp(scheme, name)
    }

    /** [row] without the control characters no contacts app shows, which no reader of the file expects. */
    private fun readable(row: DataRow): DataRow {
        fun isShown(c: Char) = c >= ' ' && c != '\u007F' || c == '\n' || c == '\r' || c == '\t'
        if (row.columns.values.all { text -> text == null || text.all(::isShown) }) return row
        return DataRow(row.id, row.mimeType, row.columns.mapValues { (_, text) -> text?.filter(::isShown) }, row.version)
    }

    @Suppress("DEPRECATION")
    private const val MESSENGER = Im.CONTENT_ITEM_TYPE

    /** The property of an email row that holds no address. */
    private const val NO_ADDRESS = "X-EMAIL"
}
