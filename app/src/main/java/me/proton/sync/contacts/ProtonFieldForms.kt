package me.proton.sync.contacts

import ezvcard.VCard
import ezvcard.parameter.VCardParameters
import ezvcard.property.Address
import ezvcard.property.DateOrTimeProperty
import ezvcard.property.Email
import ezvcard.property.Nickname
import ezvcard.property.Organization
import ezvcard.property.Photo
import ezvcard.property.RawProperty
import ezvcard.property.Related
import ezvcard.property.StructuredName
import ezvcard.property.Telephone
import ezvcard.property.TextProperty
import ezvcard.property.VCardProperty
import me.proton.sync.contacts.ContactFieldTypes.RowType
import java.time.Instant

/**
 * What an edit's upload keeps of Proton's own copy where the phone changed nothing (2.2.10; ContactsSyncAdapter
 * .keepProtonsForms). The upload is built from the phone's rows, and those hold less than Proton's fields do. Pure, so it
 * is tested without a device.
 *
 * - The form of each field the phone left ([keep]; found on a device: a Note 10+ and the contact-fixture contacts). The
 *   phone's type column is no inverse of Proton's TYPE (ContactFieldTypes): a field without a TYPE (Proton web's "Email",
 *   "Phone" and "Address", as in `item1.EMAIL;PREF=1:...`) is "Other" on the phone, and went back up as TYPE=other (web's
 *   "Other") with the contact's next phone edit, a note added say; a lone fax number came back as a work fax. So an upload
 *   gives such a field Proton's TYPE back when Proton's current copy holds the same value (an address compared without
 *   case, as alignAddressGroups compares it, a number by what it dials) and the phone's row still has the type a download
 *   makes of Proton's. A type changed on the phone goes up as the phone has it. With the TYPE every other parameter, and
 *   the group, by which some program's label belongs to a number (`item3.TEL`, `item3.X-ABLabel`). A postal address in the
 *   place Proton has it also keeps the parts the phone does not hold: a phone edit deleted Proton's further street lines,
 *   and the post office box and the extended address, which no download up to 2.2.9 wrote ([takeParts]). A relation
 *   (RELATED) keeps its value as a URI, a name each of its parts, a birthday the form Proton has it in: web shows one sent
 *   as text as bare digits. Each of Proton's fields gives its form to one of the phone's at most ([pairs]).
 * - Of the job titles, roles, organisations, nicknames and photos, of which the phone shows the first only, Proton's
 *   others ([carryListed], [carryPhotos]), told from those deleted on the phone by what it showed ([ShownFields]); and the
 *   photo it shows, while the phone left it, as Proton has it, not as the phone's smaller copy ([keepPhotos]).
 * - The text a download before 2.2.10 cut on its way to the phone ([restoreTrimmed]): until then the merge of a contact's
 *   cards trimmed each property's first line (ContactDecryptor.trimmedReading), so a value folded right after a space lost
 *   that space and one ending in whitespace lost it, and a phone that synced the contact still holds it so while Proton's
 *   copy has not changed: the next phone edit sent it to Proton.
 *
 * [LegacyPhoneCopies] gives the phone's own rows the same, where a download before 2.2.10 left them short of it.
 */
internal object ProtonFieldForms {

    /**
     * How much [keepAll] kept, for the log: texts given back, Proton's other display names, forms, listed fields and
     * photos, and what the phone never got or never sends.
     */
    class Kept(val texts: Int, val otherNames: Int, val forms: Int, val listed: Int, val notDownloaded: Int)

    /**
     * All an edit's upload [vCard], built from the phone's rows, keeps of Proton's current copy [serverCard], each step
     * seeing the phone's fields as the one before left them:
     *  - of several birthdays or anniversaries, Proton's as the contact's (PhoneFields.keepDatesInPlace), and a
     *    company web keeps as a list as this version reads it ([WebOrganization.readAsNow]);
     *  - the text a download before 2.2.10 cut, from [trimmed], Proton's copy as those read it (null where that reads the
     *    same), for rows such a download may have written ([restoreTrimmed]);
     *  - Proton's other display names, and the text of the one the phone shows (ContactsSyncAdapter.applyDisplayNameOrder,
     *    by [recordedFn], the display name the last download gave the phone, B-100);
     *  - the forms of what the phone did not change ([keep]);
     *  - no nickname where the nickname row holds the display name ([returnBorrowedNickname]; [nicknameMode]: the rows can
     *    be as the Nickname name mode writes them), unless the upload's card took it out already
     *    (PhoneFields.takeNameFromNickname);
     *  - the photos the phone did not change ([keepPhotos]; [samePicture]: whether the phone's photo shows Proton's, PhotoLikeness);
     *  - Proton's listed fields and photos the phone never showed ([carryListed], [carryPhotos]; [readable]: whether
     *    the phone can show a photo), what no download wrote ([carryNotDownloaded]), and the email addresses no upload
     *    sends ([carryOddEmails]). [phone], the copy the upload was built from, takes what the step after the upload
     *    needs (PhoneCopy.settled).
     */
    fun keepAll(
        vCard: VCard,
        serverCard: VCard,
        trimmed: VCard?,
        phone: PhoneCopy,
        recordedFn: String?,
        nicknameMode: Boolean,
        readable: (Photo) -> Boolean,
        samePicture: (Photo, Photo) -> Boolean,
    ): Kept {
        phone.server = serverCard
        phone.trimmed = trimmed
        PhoneFields.keepDatesInPlace(vCard, serverCard, phone.rows.orEmpty(), phone.current, phone.lookedOnly)
        val texts = if (trimmed == null || phone.current) 0 else restoreTrimmed(vCard, serverCard, trimmed)
        // After the cut texts, which name the whole list as the phone still has it.
        WebOrganization.readAsNow(vCard, serverCard, split = phone.record?.companySplit == true)
        restoreOlderReadings(vCard, serverCard)
        restoreShortenedName(vCard, serverCard, recordedFn)
        phone.ownFn = vCard.formattedName?.value
        val otherNames = ContactsSyncAdapter.applyDisplayNameOrder(vCard, serverCard.formattedNames, LegacyPhoneCopies.whole(recordedFn, serverCard, trimmed))
        val forms = keep(vCard, serverCard, phone.current) + keepPhotos(vCard, serverCard, phone, samePicture)
        // As the nickname row holds it once the step after the upload made it whole (R8E-BORROWED-DIGEST): by the cut name the
        // record no longer knew it at the next edit, which sent it as a nickname nobody entered.
        val borrowed = (phone.borrowed ?: returnBorrowedNickname(vCard, serverCard, phone.record, nicknameMode, recordedFn))?.let {
            if (trimmed == null || phone.current) it else LegacyPhoneCopies.wholeNickname(it, serverCard, trimmed)
        }
        val own = ShownFields.Own(vCard)
        val listed = carryListed(vCard, serverCard, phone.record) + carryPhotos(vCard, serverCard, phone.record, readable)
        phone.after = ShownFields.ofUpload(vCard, own, phone.record, borrowed, phone.photoRows)
        // Known as rows only the look marked until the date they lack is in them: the answer or the step after the upload can fail.
        if (phone.lookedOnly && LegacyPhoneCopies.yearlessDates(phone.rows.orEmpty(), serverCard) != null) {
            phone.after = phone.after?.withoutPortrait()
        }
        return Kept(
            texts, otherNames, forms, listed,
            carryNotDownloaded(vCard, serverCard, phone.current, phone.lookedOnly) + carryOddEmails(vCard, serverCard, phone.rows.orEmpty())
        )
    }

    /**
     * Whether the phone's copy of a contact holds all that Proton's current copy [serverCard] does: whether an edit's upload
     * of it now would take nothing off Proton (2.2.10, round 10). [vCard] is that upload as the phone's rows give it
     * (ContactsSyncAdapter.buildVCardFromAndroid) and [phone] the copy it is built from. It gets all an upload keeps of
     * Proton's ([keepAll], whose the other parameters are, and the numbers that reached the phone empty, B-100). What Proton
     * then has and it has not ([lost]) is something the phone lacks: changed or added there since. For a contact whose sync
     * record does not say which of Proton's versions the phone took (ContactsSyncAdapter.lookAgain). What only the phone has
     * tells nothing: versions up to 2.2.9 did not send all of it (LegacyPhoneCopies). Changes [vCard] and [phone].
     */
    fun holdsAll(
        vCard: VCard,
        serverCard: VCard,
        trimmed: VCard?,
        phone: PhoneCopy,
        recordedFn: String?,
        nicknameMode: Boolean,
        readable: (Photo) -> Boolean,
        samePicture: (Photo, Photo) -> Boolean,
    ): Boolean {
        undoAndroidsName(vCard, serverCard, recordedFn)
        keepAll(vCard, serverCard, trimmed, phone, recordedFn, nicknameMode, readable, samePicture)
        ContactsSyncAdapter.unreadNumbersToCarry(
            serverCard.telephoneNumbers, vCard.telephoneNumbers.mapNotNull { ContactsMapper.phoneNumberOf(it) }.toSet(), phone.emptyNumbers
        ).forEach { vCard.addTelephoneNumber(it) }
        return !lost(vCard, serverCard)
    }

    /**
     * [vCard]'s display name made Proton's where Android made the phone's of that one, by joining the first and last name or
     * by splitting it, which an upload tells by the contact's record and sends Proton's (ContactsSyncAdapter
     * .preserveServerDisplayName, stripInventedName). Only of the name Proton had when the two were last in step
     * ([recordedFn]): one it got since is a change made there.
     */
    private fun undoAndroidsName(vCard: VCard, serverCard: VCard, recordedFn: String?) {
        val shown = vCard.formattedName?.value?.trim() ?: return
        val proton = serverCard.formattedName?.value ?: return
        if (recordedFn?.trim() != proton.trim()) return
        val mine = vCard.structuredName
        val theirs = serverCard.structuredName?.takeIf { name -> nameOf(name).any { !it.isNullOrBlank() } }
        val androids = if (theirs == null) {
            ContactsSyncAdapter.isAndroidsOwnDerivation(shown, proton.trim(), listOfNotNull(mine?.given, mine?.family).joinToString(" ") { it.trim() }.trim())
        } else {
            ContactsSyncAdapter.serverDisplayNameToRestore(
                serverHasN = 1, serverFn = proton, serverGiven = theirs.given.orEmpty(), serverFamily = theirs.family.orEmpty(),
                localFn = shown, given = mine?.given, family = mine?.family,
                extraParts = mine?.let { it.prefixes + it.suffixes + it.additionalNames }.orEmpty(),
            ) != null
        }
        if (androids) vCard.setFormattedName(proton)
    }

    /**
     * Whether [upload], an edit's as it is sent, holds a field of Proton's copy [serverCard] no more: of the fields an upload
     * writes itself (the others it carries over whole), by what each holds, whitespace aside. Not by a field's type: versions
     * up to 2.2.9 sent many of the phone's types without one or as another (ContactFieldTypes), so a type that differs says
     * nothing of who changed it. Nor by the groups, which have a record of their own (ContactSyncEntity.serverLabels).
     */
    private fun lost(upload: VCard, serverCard: VCard): Boolean {
        fun <T> gone(proton: List<T>, mine: List<T>, held: (T) -> Any?): Boolean {
            val there = mine.mapTo(HashSet()) { held(it) }
            return proton.any { field -> held(field).let { it != null && it !in there } }
        }
        fun plain(text: String?): String? = text?.split(WHITESPACE)?.filter { it.isNotEmpty() }?.joinToString(" ")?.takeIf { it.isNotEmpty() }
        fun plain(texts: List<String?>): List<String>? = texts.mapNotNull { plain(it) }.takeIf { it.isNotEmpty() }
        fun name(card: VCard): List<String?>? = card.structuredName?.let { name -> nameOf(name).map { plain(it) } }?.takeIf { parts -> parts.any { it != null } }
        fun <T : DateOrTimeProperty> goneDate(proton: T?, mine: T?): Boolean =
            proton != null && (mine == null || ContactsMapper.parseDateProperty(mine) != ContactsMapper.parseDateProperty(proton))
        fun nameOf(property: RawProperty) = property.propertyName.orEmpty().uppercase()
        fun ours(card: VCard): List<RawProperty> = card.extendedProperties.filter { property ->
            nameOf(property).let { it == PhoneFields.SIP_PROPERTY || it == PhoneFields.DATE_PROPERTY || it.startsWith("X-PHONETIC-") }
        }
        return gone(serverCard.formattedNames, upload.formattedNames) { plain(it.value) } ||
            name(serverCard).let { it != null && it != name(upload) } ||
            gone(serverCard.emails, upload.emails) { it.value?.trim()?.lowercase() } ||
            gone(serverCard.telephoneNumbers, upload.telephoneNumbers) { dialled(ContactsMapper.phoneNumberOf(it)) } ||
            serverCard.addresses.any { theirs ->
                val wanted = parts(theirs).map { plain(it) }
                wanted.any { it != null } && upload.addresses.none { mine -> parts(mine).map { plain(it) }.zip(wanted).all { (has, part) -> part == null || has == part } }
            } ||
            // The company and its units as one: a department alone went up as the company through 2.2.9 (R8C-REV-12).
            gone(serverCard.organizations, upload.organizations) { org -> plain(org.values.flatMap { it.split(';') }) } ||
            gone(serverCard.titles, upload.titles) { plain(it.value) } ||
            gone(serverCard.roles, upload.roles) { plain(it.value) } ||
            gone(serverCard.nicknames.flatMap { it.values }, upload.nicknames.flatMap { it.values }) { plain(it) } ||
            gone(serverCard.notes, upload.notes) { plain(it.value) } ||
            gone(serverCard.urls, upload.urls) { plain(it.value) } ||
            gone(serverCard.relations, upload.relations) { plain(relatedValue(it)) } ||
            goneDate(serverCard.birthday, upload.birthday) || goneDate(serverCard.anniversary, upload.anniversary) ||
            gone(ours(serverCard), ours(upload)) { property -> plain(property.value)?.let { nameOf(property) to it } } ||
            gone(serverCard.photos, upload.photos) { ShownFields.digestOf(it) }
    }

    private val WHITESPACE = Regex("\\s+")

    /**
     * [vCard], an upload built from the phone's rows, given Proton's form of each field the phone did not change, from
     * Proton's current copy [serverCard] (see [ProtonFieldForms]): of its email addresses, phone numbers and postal
     * addresses, its websites, notes and relations, its name, its birthday and anniversary, and what goes up as an X-
     * property (SIP addresses, other dates, phonetic names). Nothing the phone holds of a field changes, nor the PREF the
     * upload numbers the first three kinds with, by the phone's order, nor an email address's group (alignAddressGroups).
     * [current]: the phone's rows are as a download of this version writes them (ContactsMapper.rowsCurrent); else one up
     * to 2.2.9 may have written them, so a row with the type such a download made of Proton's counts as unchanged too, and
     * an address without a post office box or an extended address keeps Proton's.
     *
     * Each of Proton's fields goes to one of the phone's at most ([pairs]; until the seventh review of 2.2.10,
     * R7C-FIELDFORMS-MATCH, each phone field took the first of Proton's that fitted, so of two addresses alike in every
     * part the phone holds, a home one with "Apt 4" and a work one with "Suite 200", both went up with "Apt 4"). The
     * number of fields whose form it changed.
     */
    fun keep(vCard: VCard, serverCard: VCard, current: Boolean): Int {
        var kept = 0
        val emails = typePasses<Email>(
            current, { it.value?.trim()?.lowercase() }, ContactFieldTypes::email, ContactFieldTypes::emailUpTo229, ::parametersOf
        )
        for ((mine, proton) in pairsBy(vCard.emails, serverCard.emails, emails)) if (takeParameters(mine, proton)) kept++
        val tels = typePasses<Telephone>(
            current, { dialled(ContactsMapper.phoneNumberOf(it)) }, ContactFieldTypes::phone, ContactFieldTypes::phoneUpTo229, ::formOf
        )
        for ((mine, proton) in pairsBy(vCard.telephoneNumbers, serverCard.telephoneNumbers, tels)) if (takeForm(mine, proton)) kept++
        for ((mine, proton) in pairsBy(vCard.addresses, serverCard.addresses, addressPasses(current))) {
            if (keepAddress(mine, proton, current)) kept++
        }
        // A relation goes up as Proton has it (R7C-RELATED-FORM): its every type (the phone holds one) and its value as
        // a URI where Proton holds one so (web's RELATED;TYPE=spouse:Name), where the upload writes the phone's name as
        // text.
        val relations = typePasses<Related>(
            current, ::relatedValue, ContactFieldTypes::relation, ContactFieldTypes::relationUpTo229, ::relatedForm
        )
        for ((mine, proton) in pairsBy(vCard.relations, serverCard.relations, relations)) {
            if (takeProperty(vCard.relations, mine, proton, ::relatedForm)) kept++
        }
        kept += pairs(vCard.notes, serverCard.notes, ::textOf, ::textOf, ::formOf).count { (mine, proton) -> takeForm(mine, proton) }
        kept += pairs(vCard.urls, serverCard.urls, ::textOf, ::textOf, ::formOf).count { (mine, proton) -> takeForm(mine, proton) }
        kept += pairs(vCard.extendedProperties, serverCard.extendedProperties, ::rawOf, ::rawOf, ::formOf).count { (mine, proton) ->
            mine.dataType = proton.dataType
            takeForm(mine, proton)
        }
        // The phone holds several middle names, prefixes and suffixes as one text each.
        val name = serverCard.structuredName
        if (name != null && vCard.structuredName?.let { sameName(it, name) && nameForm(it) != nameForm(name) } == true) {
            vCard.structuredName = copyOf(name)
            kept++
        }
        protonsDate(vCard.birthday, serverCard.birthday)?.let { vCard.birthday = it; kept++ }
        protonsDate(vCard.anniversary, serverCard.anniversary)?.let { vCard.anniversary = it; kept++ }
        return kept
    }

    /**
     * [keep] for the postal address [mine], in the place of Proton's [proton]: Proton's parts ([takeParts]), parameters and
     * group, but for its TYPE where the phone's type is none a download made of it, and for its LABEL, the address written
     * out, where a part of it is the phone's. One web keeps as a list goes up as Proton has it only while the phone left all of
     * it, its type too ([WebAddress]).
     */
    private fun keepAddress(mine: Address, proton: Address, current: Boolean): Boolean {
        val partsTaken = takeParts(mine, proton, current)
        val left = postalTypes(current).any { it(proton.parameters.types) == ContactFieldTypes.postal(mine.parameters.types) }
        val formTaken = takeForm(mine, proton, if (left) null else mine.parameters.types.toList())
        val whole = parts(mine) == parts(proton)
        if (!whole) mine.label = null
        if (!whole || !left) WebAddress.changed(mine)
        return partsTaken || formTaken
    }

    /**
     * Proton's birthday or anniversary [theirs] for the phone's [mine] where that is what a download makes of it
     * (ContactsMapper.parseDateProperty): in the form Proton has it, which can be one without a year (`BDAY:--0215`) or
     * with a time. Null where the phone's goes up: another date, and a full one Proton holds as text, as this app sent it
     * through 2.2.9 (ContactDates.day).
     */
    private fun <T : DateOrTimeProperty> protonsDate(mine: T?, theirs: T?): T? {
        if (mine == null || theirs == null || mine == theirs) return null
        if (ContactsMapper.parseDateProperty(mine) != ContactsMapper.parseDateProperty(theirs)) return null
        return if (mine.date != null && theirs.text != null) null else copyOf(theirs)
    }

    /**
     * One way [pairsBy] pairs the phone's fields with Proton's: by [phoneKey] and [protonKey], what the phone holds of such
     * a field (null pairs with none), [form] all that the pairing gives it ([pairs]).
     */
    private class Pass<T>(val phoneKey: (T) -> Any?, val protonKey: (T) -> Any?, val form: (T) -> Any?)

    /**
     * The phone's fields [phone] paired with Proton's [proton] by each of [passes] in turn, among those the passes
     * before it left.
     */
    private fun <T> pairsBy(phone: List<T>, proton: List<T>, passes: List<Pass<T>>): List<Pair<T, T>> {
        val paired = mutableListOf<Pair<T, T>>()
        for (pass in passes) {
            val mine = phone.filter { field -> paired.none { it.first === field } }
            val theirs = proton.filter { field -> paired.none { it.second === field } }
            paired += pairs(mine, theirs, pass.phoneKey, pass.protonKey, pass.form)
        }
        return paired
    }

    /**
     * What the rows' type can be of a field of Proton's the phone left, each by its TYPE values: for [current] rows
     * what a download of this version makes of them ([type]). Else what one up to 2.2.9 made of them ([upTo229]), and
     * first [type] where that is another, which only the phone's own user can have entered (null where it is not): of
     * two fields an older download gave one type, neither is told from the other by it.
     */
    private fun typesOnPhone(
        current: Boolean, type: (List<String>) -> RowType, upTo229: (List<String>) -> RowType
    ): List<(List<String>) -> RowType?> =
        if (current) listOf(type) else listOf({ types -> type(types).takeIf { it != upTo229(types) } }, upTo229)

    private fun postalTypes(current: Boolean) = typesOnPhone(current, ContactFieldTypes::postal, ContactFieldTypes::postalUpTo229)

    /** The passes for a field paired by its [value] and its type ([typesOnPhone]). */
    private fun <T : VCardProperty> typePasses(
        current: Boolean,
        value: (T) -> Any?,
        type: (List<String>) -> RowType,
        upTo229: (List<String>) -> RowType,
        form: (T) -> Any?,
    ): List<Pass<T>> = typesOnPhone(current, type, upTo229).map { onPhone ->
        Pass(
            { mine -> value(mine)?.let { it to type(mine.parameters.types) } },
            { proton -> value(proton)?.let { it to (onPhone(proton.parameters.types) ?: return@Pass null) } },
            form
        )
    }

    /**
     * The passes for a postal address, by where it is ([place]) and what tells two in one place apart, the surest first
     * (R8C-REV-8): its type with its first post office box and extended address, then with less of these and without its
     * type, as each can have been changed or cleared on the phone. In rows an older download may have written ([current]
     * false) a box and an extended address are the user's own, as those wrote none: none there tells nothing, and the type
     * tells more. And an address web keeps as a list is found in such rows where those downloads put it (WebAddress.upTo229):
     * mostly nowhere, in an empty row.
     */
    private fun addressPasses(current: Boolean): List<Pass<Address>> {
        val protonsPlace = { proton: Address -> place(if (current) proton else WebAddress.upTo229(proton)) }
        val box = { address: Address -> address.poBoxes.firstOrNull().orEmpty() }
        val extended = { address: Address -> address.extendedAddresses.firstOrNull().orEmpty() }
        val form = { address: Address -> Triple(parts(address), parametersOf(address) - VCardParameters.TYPE, address.group) }
        fun told(address: Address, by: List<(Address) -> String>, needed: Boolean) =
            by.map { it(address) }.takeIf { texts -> !needed || by.isEmpty() || texts.any { it.isNotEmpty() } }
        fun typed(vararg by: (Address) -> String, needed: Boolean = true) = postalTypes(current).map { onPhone ->
            Pass<Address>(
                { mine -> told(mine, by.asList(), needed)?.let { listOf(place(mine), it, ContactFieldTypes.postal(mine.parameters.types)) } },
                { proton -> onPhone(proton.parameters.types)?.let { listOf(protonsPlace(proton), told(proton, by.asList(), false), it) } },
                { parts(it) to formOf(it) }
            )
        }
        fun untyped(vararg by: (Address) -> String) = listOf(
            Pass<Address>({ mine -> told(mine, by.asList(), true)?.let { place(mine) to it } }, { protonsPlace(it) to told(it, by.asList(), false) }, form)
        )
        return if (current) {
            typed(box, extended, needed = false) + untyped(box, extended) + typed(extended) + typed(box) + untyped(extended) + untyped(box) +
                typed() + untyped()
        } else {
            typed(box, extended) + typed(extended) + typed(box) + typed() + untyped(box, extended) + untyped(extended) + untyped(box) + untyped()
        }
    }

    /** What the phone holds of a RELATED: its text, or its URI (ContactsMapper writes either as the relation's name). */
    private fun relatedValue(related: Related): String? = related.text ?: related.uri

    /** A RELATED's form: its value and whether it is text or a URI, its parameters (its types among them) and group. */
    private fun relatedForm(related: Related): List<Any?> = listOf(related.text, related.uri, related.parameters.toString(), related.group)

    private fun relatedOf(related: Related): List<String?> = listOf(relatedValue(related))

    /** [related]'s value made [text], in the form it has (text or a URI). */
    private fun putRelated(related: Related, text: List<String?>) {
        if (related.uri != null) related.uri = text.single() else related.text = text.single()
    }

    /**
     * [vCard], an upload built from the phone's rows, given Proton's text back where the phone holds what a download made
     * of it before 2.2.10 (the seventh review of 2.2.10, R7C-LEGACY-CUT-VALUES): [trimmed] is Proton's current copy
     * [serverCard] as those downloads read it (ContactDecryptor.trimmedReading), each property's first line trimmed. A
     * phone that synced the contact then holds a value folded right after a space without that space (ez-vcard folds
     * there; "meet at the" and "station" came down as "meet at thestation"), and one that ended in whitespace without it,
     * and Proton's copy did not change since, so no download wrote it anew: the next phone edit, a phone number added say,
     * sent the cut text to Proton. A field of the phone's that holds what [trimmed] has of one of Proton's, where that
     * differs from what [serverCard] has, takes [serverCard]'s, as a download now writes it to the phone: the display
     * names, the notes, the websites, the first job title, role, organisation and nickname (the download writes no other),
     * the postal addresses (the five parts the phone holds; [keep] then gives back the rest), the relations (2.2.10,
     * R7C-RELATED-FORM) and the structured name ([restoreName]). One of Proton's to one of the phone's at most ([pairs]). Emails
     * and phone numbers are left: they are matched without their whitespace ([keep]), and a contacts app may format a number
     * anew. The number of fields it gave back.
     */
    fun restoreTrimmed(vCard: VCard, serverCard: VCard, trimmed: VCard): Int =
        restore(vCard.formattedNames, serverCard.formattedNames, trimmed.formattedNames, ::textOf, ::putText) +
            restore(vCard.notes, serverCard.notes, trimmed.notes, ::textOf, ::putText) +
            restore(vCard.urls, serverCard.urls, trimmed.urls, ::textOf, ::putText) +
            restore(vCard.titles, serverCard.titles.take(1), trimmed.titles.take(1), ::textOf, ::putText) +
            restore(vCard.roles, serverCard.roles.take(1), trimmed.roles.take(1), ::textOf, ::putText) +
            restore(vCard.organizations, serverCard.organizations.take(1), trimmed.organizations.take(1), ::organizationUpTo2211, ::putOrganization) +
            restore(vCard.nicknames, serverCard.nicknames.take(1), trimmed.nicknames.take(1), ::nicknameOf, ::putNickname) +
            restore(vCard.addresses, serverCard.addresses, trimmed.addresses, { place(WebAddress.upTo229(it)) }, ::putPlace) +
            restore(vCard.relations, serverCard.relations, trimmed.relations, ::relatedOf, ::putRelated) +
            restoreName(vCard, serverCard, trimmed)

    /**
     * [restoreTrimmed] for the structured name: each of its parts on its own, as the contact's sync record has them
     * (LegacyPhoneCopies.recorded) and as the user can have changed another. A display name that is the cut first and last name
     * put together, as Android and a contacts app make one, follows them, unless it is Proton's own: left cut beside them, it
     * read as one the user typed and went over Proton's (2.2.10, found with R11-LOOK-CUT-RECORD).
     */
    private fun restoreName(vCard: VCard, serverCard: VCard, trimmed: VCard): Int {
        val name = vCard.structuredName ?: return 0
        val proton = nameOf(serverCard.structuredName ?: return 0)
        val cut = nameOf(trimmed.structuredName ?: return 0)
        val held = nameOf(name)
        val whole = held.mapIndexed { i, part -> if (part == cut[i]) proton[i] else part }
        if (whole == held) return 0
        val made = joined(name)
        putName(name, whole)
        vCard.formattedName?.takeIf { fn -> fn.value?.trim() == made && serverCard.formattedNames.none { it.value == fn.value } }?.value = joined(name)
        return 1
    }

    /** The display name Android makes of the first and last name of [name], as an upload knows one (ContactsSyncAdapter.serverDisplayNameToRestore). */
    private fun joined(name: StructuredName): String =
        listOf(name.given, name.family).map { it.orEmpty().trim() }.filter { it.isNotEmpty() }.joinToString(" ")

    /**
     * [vCard], an upload built from the phone's rows, given Proton's job titles, roles, organisations and nicknames from
     * Proton's current copy [serverCard] (2.2.10, the eighth review of 2.2.10, R7C-LISTED-FIELDS): the download writes the
     * first of each (ContactsMapper: one organisation row of Proton's first ORG, TITLE and ROLE, one nickname row of the
     * first value of Proton's first NICKNAME), Proton keeps several of each (web adds them as further "Title", "Role" and
     * "Organization" fields; an export from another service can hold two ORG and TITLE pairs, and one NICKNAME of several
     * values), and the upload writes these itself, so through 2.2.9 any phone edit deleted Proton's others. One of Proton's
     * to one of the phone's ([pairs]), by what the phone holds of it (a title's or a role's text, an organisation's company
     * with its units joined by ';', a nickname's first value): a field of the phone's that holds one of Proton's goes up as
     * Proton has it, every value, parameter and group (an organisation's units, a nickname's other values). Of Proton's the
     * phone holds none of, those it never showed ([record], [ShownFields]) go up after the phone's, as Proton has them, as
     * B-100 carries the other display names; one it showed was changed or deleted there and goes, but for a nickname's
     * values after its first, which the phone never shows. The number of Proton's fields it gave back or carried.
     */
    fun carryListed(vCard: VCard, serverCard: VCard, record: ShownFields?): Int =
        carry(ShownFields.Kind.TITLE, record, vCard.titles, serverCard.titles, ::textOf) { vCard.addTitle(it) } +
            carry(ShownFields.Kind.ROLE, record, vCard.roles, serverCard.roles, ::textOf) { vCard.addRole(it) } +
            carry(ShownFields.Kind.ORGANIZATION, record, vCard.organizations, serverCard.organizations, ::organizationOf) { vCard.addOrganization(it) } +
            carry(ShownFields.Kind.NICKNAME, record, vCard.nicknames, serverCard.nicknames, ::nicknameOf, ::unshownNicknames) { vCard.addNickname(it) }

    /**
     * [carryListed] for one [kind] of field: [phone], the upload's (a live list of [carryListed]'s vCard), [proton],
     * Proton's; [held] what the phone holds of one, [unshown] what it never shows of one it did show (null: nothing),
     * [add] puts a field on the upload.
     */
    private fun <T : VCardProperty> carry(
        kind: ShownFields.Kind,
        record: ShownFields?,
        phone: MutableList<T>,
        proton: List<T>,
        held: (T) -> List<String?>,
        unshown: (T) -> T? = { null },
        add: (T) -> Unit,
    ): Int {
        val paired = pairs(phone.toList(), proton, held, held, ::listedForm)
        var carried = 0
        for ((mine, theirs) in paired) if (takeProperty(phone, mine, theirs, ::listedForm)) carried++
        val missing = proton.withIndex().filter { (_, theirs) -> paired.none { it.second === theirs } }
        val neverShown = ShownFields.neverShown(record, kind, missing.map { ShownFields.Field(it.index, ShownFields.digestOf(valuesOf(it.value))) })
        for ((place, theirs) in missing) {
            add((if (place in neverShown) copyOf(theirs) else unshown(theirs)) ?: continue)
            carried++
        }
        return carried
    }

    /**
     * [carryListed] for the photos (R8C-REV-5): copies of Proton's photos the phone never showed go up after its own.
     * The phone has the contact photo and Samsung's portrait (ContactsMapper.primaryPhoto, portraitPhoto), those whose
     * image the card holds, and none that is a link (web shows such a one through Proton's image proxy; the phone shows
     * nothing). Web lets a contact have further photos, shows the first as the contact photo, and moves the next one up
     * when that is deleted (ContactFieldImage.tsx), as a photo deleted on the phone does here at the next download.
     * Through 2.2.9 any phone edit deleted every photo the phone did not have. [readable]: whether this phone can show
     * a photo, for a contact without a [record]. None whose image the upload holds already, as [carryListed] carries only
     * what it holds none of (2.2.10, R13-CON-5): Proton has the phone's own photo where an upload of it reached Proton and
     * its answer did not, or the app ended before the step after it, and the record still said the phone showed none; it
     * went up beside itself, and once deleted on the phone stayed on Proton. The number of photos carried.
     */
    fun carryPhotos(vCard: VCard, serverCard: VCard, record: ShownFields?, readable: (Photo) -> Boolean): Int {
        val own = vCard.photos.mapTo(HashSet()) { ShownFields.digestOf(it) }
        val others = ShownFields.photosNeverShown(
            record, serverCard.photos, ContactsMapper.primaryPhoto(serverCard), ContactsMapper.portraitPhoto(serverCard), readable
        ).filter { ShownFields.digestOf(it) !in own }
        others.forEach { vCard.addPhoto(copyOf(it)) }
        return others.size
    }

    /**
     * [vCard]'s contact photo and Samsung's portrait made Proton's own again where the phone's row of it did not change
     * since it showed that photo (ShownFields.unchangedPhoto). The phone keeps a smaller, newly encoded copy of a photo
     * (at most 720 pixels on most, no transparency), and through 2.2.9 any phone edit replaced Proton's picture with
     * it; with a thumbnail when the copy could not be read, or with none. Where no record names the row, as for a contact a version
     * before 2.2.10 wrote, the pictures decide ([samePicture], 2.2.11, B-125): until then the first edit after the update still did
     * that, once per contact. The number of photos given back.
     */
    fun keepPhotos(vCard: VCard, serverCard: VCard, phone: PhoneCopy, samePicture: (Photo, Photo) -> Boolean): Int {
        var kept = 0
        for (kind in listOf(ShownFields.Kind.AVATAR, ShownFields.Kind.PORTRAIT)) {
            val proton = ShownFields.photoOf(serverCard, kind) ?: continue
            val mine = ShownFields.photoOf(vCard, kind)
            val row = phone.photoRows[kind]
            val named = phone.record?.namesPhotoRow(kind) == true
            // One the provider stored only after the upload had looked for such (PhoneCopyStore.settleLatePhoto) is Proton's too.
            val late = kind == ShownFields.Kind.AVATAR && phone.record?.withStoredPhoto(row) != null
            val unchanged = named && phone.record?.unchangedPhoto(kind, row, proton) == true ||
                (!named || late) && mine != null && samePicture(mine, proton)
            if (!unchanged) continue
            if (mine == null) vCard.addPhoto(copyOf(proton)) else vCard.photos[vCard.photos.indexOfFirst { it === mine }] = copyOf(proton)
            kept++
        }
        // For want of a contact photo a download makes one of the portrait (ContactsMapper.primaryPhoto): none of the phone's, which
        // sent the picture a second time (2.2.11, B-125).
        val portrait = ShownFields.photoOf(serverCard, ShownFields.Kind.PORTRAIT)
        val copy = ShownFields.photoOf(vCard, ShownFields.Kind.AVATAR)
        if (portrait != null && copy != null && ShownFields.photoOf(serverCard, ShownFields.Kind.AVATAR) == null &&
            ShownFields.photoOf(vCard, ShownFields.Kind.PORTRAIT) != null && samePicture(copy, portrait)
        ) {
            vCard.removeProperty(copy)
            kept++
        }
        return kept
    }

    /**
     * Proton's job titles, roles, organisations and nicknames in [serverCard] that [phone], a card built from the
     * phone's rows, holds too.
     */
    fun listedOn(phone: VCard, serverCard: VCard): Map<ShownFields.Kind, List<VCardProperty>> = mapOf(
        ShownFields.Kind.TITLE to pairs(phone.titles, serverCard.titles, ::textOf, ::textOf, ::listedForm).map { it.second },
        ShownFields.Kind.ROLE to pairs(phone.roles, serverCard.roles, ::textOf, ::textOf, ::listedForm).map { it.second },
        ShownFields.Kind.ORGANIZATION to
            pairs(phone.organizations, serverCard.organizations, ::organizationOf, ::organizationOf, ::listedForm).map { it.second },
        ShownFields.Kind.NICKNAME to pairs(phone.nicknames, serverCard.nicknames, ::nicknameOf, ::nicknameOf, ::listedForm).map { it.second },
    )

    /**
     * What an upload holds none of because no download wrote it to the phone, put on [vCard] from Proton's copy
     * [serverCard]: Proton's SIP addresses after the first, for rows a download up to 2.2.9 may have written ([current]
     * false), which wrote that one only (R8C-REV-9); a birthday and an anniversary the phone has no date for
     * (ContactsMapper.parseDateProperty: a time or a year alone), and one [neverDownloaded]. A phone edit
     * deleted them on Proton. The number of properties put on the upload.
     */
    fun carryNotDownloaded(vCard: VCard, serverCard: VCard, current: Boolean, lookedOnly: Boolean = false): Int {
        val sips = if (current) emptyList() else {
            sipsNotDownloaded(serverCard, vCard.getExtendedProperties(PhoneFields.SIP_PROPERTY).mapNotNull { it.value })
        }
        sips.forEach { vCard.addProperty(copyOf(it)) }
        fun missing(date: DateOrTimeProperty?) =
            date != null && (ContactsMapper.parseDateProperty(date) == null || neverDownloaded(date, current, lookedOnly))
        var carried = sips.size
        if (vCard.birthday == null && missing(serverCard.birthday)) {
            vCard.birthday = copyOf(serverCard.birthday)
            carried++
        }
        if (vCard.anniversary == null && missing(serverCard.anniversary)) {
            vCard.anniversary = copyOf(serverCard.anniversary)
            carried++
        }
        return carried
    }

    /** Proton's SIP addresses after the first that are not among [onPhone]: a download up to 2.2.9 wrote the first only. */
    fun sipsNotDownloaded(serverCard: VCard, onPhone: List<String>): List<RawProperty> =
        serverCard.getExtendedProperties(PhoneFields.SIP_PROPERTY).drop(1).filter { !it.value.isNullOrBlank() && it.value !in onPhone }

    /**
     * Whether [date] is one a download before 2.2.1 did not write to the phone: a date-time in UTC (`BDAY:19900215T000000Z`), or one
     * without a year ([yearless]).
     */
    fun droppedBefore221(date: DateOrTimeProperty?): Boolean = date != null && date.text == null && date.date is Instant || yearless(date)

    /**
     * Whether [date] is a day without a year (`BDAY:--0215`), which no download up to 1.6.22 wrote to the phone: the next edit of a contact last
     * downloaded then read that as a birthday the user had deleted, and took it off Proton (2.2.14, B-125). Not one the phone cannot show at
     * all, a month alone, say.
     */
    fun yearless(date: DateOrTimeProperty?): Boolean =
        date != null && date.text == null && date.date == null && date.partialDate != null && ContactsMapper.parseDateProperty(date) != null

    /**
     * Whether Proton's [date], which the phone has no row for, is one it never got, so that its row missing is no deletion: by rows an older
     * version wrote ([current] false), or ones only the one-time look marked since ([lookedOnly], PhoneCopy.lookedOnly).
     */
    fun neverDownloaded(date: DateOrTimeProperty?, current: Boolean, lookedOnly: Boolean): Boolean =
        !current && droppedBefore221(date) || lookedOnly && yearless(date)

    /**
     * Takes the display name back out of [vCard]'s nicknames where the Nickname name mode put it into the nickname row
     * (ContactNameMode, R8C-REV-11): the upload builder does so while the contact has no name row
     * (PhoneFields.takeNameFromNickname), but the download writes one beside it for a phonetic name, and the user may type
     * one, and then the display name went to Proton as a nickname nobody entered, which also ended the mode for that contact.
     * By the [record] of what the download wrote; for a contact without one, where the rows can be as that [mode] writes them,
     * Proton has neither a nickname nor a structured name and the nickname is the display name the last download gave
     * ([recordedFn]). A nickname Proton has itself stays. The name taken out, null for none.
     */
    fun returnBorrowedNickname(vCard: VCard, serverCard: VCard, record: ShownFields?, mode: Boolean, recordedFn: String?): String? {
        val legacy = mode && !recordedFn.isNullOrBlank() && !ContactsSyncAdapter.hasStructuredName(serverCard) && serverCard.nicknames.isEmpty()
        val nickname = vCard.nicknames.firstOrNull { nickname ->
            val text = nickname.values.firstOrNull() ?: return@firstOrNull false
            (record?.isBorrowed(text) ?: (legacy && text.trim() == recordedFn?.trim())) && serverCard.nicknames.none { text in it.values }
        } ?: return null
        vCard.removeProperty(nickname)
        return nickname.values.first()
    }

    /**
     * An email address no upload sends, as it is none (PhoneFields.email: "admin@server" has no dot), put back on [vCard]
     * where Proton's copy [serverCard] holds it and the phone's [rows] still do: a phone edit deleted it on Proton, and the
     * next download on the phone. The number of them.
     */
    fun carryOddEmails(vCard: VCard, serverCard: VCard, rows: List<DataRow>): Int {
        val unsent = rows.filter { it.mimeType == EMAIL_ROW && PhoneFields.email(it) == null }.mapNotNull { it[EMAIL_ADDRESS] }.toMutableList()
        val odd = serverCard.emails.filter { unsent.remove(it.value) }
        odd.forEach { email -> vCard.addEmail(copyOf(email).apply { pref = vCard.emails.size + 1 }) }
        return odd.size
    }

    /** [mine], a field of [phone] (a live list of an upload), made a copy of Proton's [theirs] where their [form]s differ; whether it was. */
    private fun <T : VCardProperty> takeProperty(phone: MutableList<T>, mine: T, theirs: T, form: (T) -> List<Any?>): Boolean {
        if (form(mine) == form(theirs)) return false
        phone[phone.indexOfFirst { it === mine }] = copyOf(theirs)
        return true
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : VCardProperty> copyOf(property: T): T = property.copy() as T

    /** Every value of a title, a role, an organisation or a nickname. */
    fun valuesOf(property: VCardProperty): List<String?> = when (property) {
        is TextProperty -> listOf(property.value)
        is Organization -> property.values.toList()
        is Nickname -> property.values.toList()
        else -> throw IllegalArgumentException(property.javaClass.simpleName)
    }

    /** Such a field's whole form for [carry]: its values, parameters and group. */
    private fun listedForm(property: VCardProperty): List<Any?> = listOf(valuesOf(property), property.parameters.toString(), property.group)

    /** What the phone never shows of Proton's NICKNAME [nickname]: its values after the first, as a field of their own. */
    private fun unshownNicknames(nickname: Nickname): Nickname? {
        if (nickname.values.size < 2) return null
        return copyOf(nickname).apply {
            val rest = values.drop(1)
            values.clear()
            values.addAll(rest)
        }
    }

    /**
     * The phone's fields [phone] paired with Proton's [proton], one to one: those of the same key ([phoneKey],
     * [protonKey]: what the phone holds of such a field; a null key pairs with none) in order, where the phone holds as
     * many of a key as Proton does, or Proton's of that key all have the same [form], so that the pairing gives each of
     * the phone's what it stood for; none of a key otherwise (the phone holds fewer or more, one of two deleted on it or
     * added, say: which of Proton's each stands for cannot be told, and the phone's go up as they are).
     */
    private fun <P, Q> pairs(
        phone: List<P>,
        proton: List<Q>,
        phoneKey: (P) -> Any?,
        protonKey: (Q) -> Any?,
        form: (Q) -> Any?,
    ): List<Pair<P, Q>> {
        val theirs = proton.groupBy(protonKey)
        return phone.groupBy(phoneKey).flatMap { (key, mine) ->
            val candidates = if (key == null) emptyList() else theirs[key].orEmpty()
            if (mine.size == candidates.size || candidates.map(form).distinct().size == 1) mine.zip(candidates) else emptyList()
        }
    }

    /**
     * Each field of [phone] that holds what [trimmed] has of one of [proton] (the same fields of Proton's copy, in the same
     * order, read as before 2.2.10), given [proton]'s where that differs ([restoreTrimmed]): [held] is what the phone holds
     * of such a field, [put] writes it. The number of fields it gave back; none when the two readings do not line up.
     */
    private fun <T> restore(
        phone: List<T>,
        proton: List<T>,
        trimmed: List<T>,
        held: (T) -> List<String?>,
        put: (T, List<String?>) -> Unit,
    ): Int {
        if (proton.size != trimmed.size) return 0
        var restored = 0
        for ((mine, i) in pairs(phone, proton.indices.toList(), held, { held(trimmed[it]) }, { held(proton[it]) })) {
            val theirs = held(proton[i])
            if (held(mine) == theirs) continue
            put(mine, theirs)
            restored++
        }
        return restored
    }

    private fun textOf(property: TextProperty): List<String?> = listOf(property.value)

    private fun putText(property: TextProperty, text: List<String?>) {
        property.value = text.single()
    }

    /**
     * What the phone holds of an organisation: the company, and the units joined by ';', either empty for none
     * (PhoneFields).
     */
    private fun organizationOf(org: Organization): List<String?> =
        WebOrganization.partsOf(org).let { parts -> listOf(parts.firstOrNull().orEmpty(), parts.drop(1).joinToString(";")) }

    /** A company as versions up to 2.2.11 showed it, a list of web's as one text ([WebOrganization]). */
    private fun organizationUpTo2211(org: Organization): List<String?> =
        listOf(org.values.firstOrNull().orEmpty(), org.values.drop(1).joinToString(";"))

    private fun putOrganization(org: Organization, text: List<String?>) {
        org.values.clear()
        org.values.add(text[0])
        text[1]?.takeIf { it.isNotEmpty() }?.let { org.values.addAll(it.split(';')) }
    }

    /** What the phone holds of a nickname: its first value (ContactsMapper). */
    private fun nicknameOf(nickname: Nickname): List<String?> = listOf(nickname.values.firstOrNull())

    private fun putNickname(nickname: Nickname, text: List<String?>) {
        nickname.values.clear()
        text.single()?.let { nickname.values.add(it) }
    }

    /**
     * What the phone holds of a structured name: the family and given names, and the middle names, prefixes and suffixes,
     * each joined by a space (PhoneFields).
     */
    private fun nameOf(name: StructuredName): List<String?> = listOf(
        name.family.orEmpty(), name.given.orEmpty(), name.additionalNames.joinToString(" "),
        name.prefixes.joinToString(" "), name.suffixes.joinToString(" "),
    )

    /**
     * Texts of fields with a group that a version before 2.2.11 read otherwise, on phones still, made Proton's where the phone left them
     * (review of B-125): one web writes with a backslash as it stands, which those lost (VCardText), and an address web keeps as a
     * list with a semicolon in its box or building, of which they showed a piece (WebAddress). Taken for a change, each went to Proton so.
     */
    private fun restoreOlderReadings(vCard: VCard, serverCard: VCard) {
        fun bare(text: String?) = text?.replace("\\", "")
        fun <T : VCardProperty> texts(mine: List<T>, proton: List<T>, get: (T) -> String?, set: (T, String?) -> Unit) {
            val exact = proton.mapTo(HashSet()) { get(it) }
            val left = proton.filter { theirs -> !theirs.group.isNullOrEmpty() && '\\' in get(theirs).orEmpty() && mine.none { get(it) == get(theirs) } }.toMutableList()
            for (field in mine) {
                if (get(field) in exact) continue
                val theirs = left.firstOrNull { bare(get(it)) == bare(get(field)) && get(field).orEmpty().length < get(it).orEmpty().length } ?: continue
                left.remove(theirs)
                set(field, get(theirs))
            }
        }
        texts(vCard.notes, serverCard.notes, { it.value }) { field, text -> field.value = text }
        texts(vCard.titles, serverCard.titles, { it.value }) { field, text -> field.value = text }
        texts(vCard.roles, serverCard.roles, { it.value }) { field, text -> field.value = text }
        texts(vCard.urls, serverCard.urls, { it.value }) { field, text -> field.value = text }
        fun firsts(address: Address) = parts(address).map { it.firstOrNull().orEmpty() }
        for (theirs in serverCard.addresses.filter { WebAddress.readOtherwiseBefore(it) }) {
            val older = firsts(WebAddress.upTo229(theirs))
            if (older.all { it.isBlank() } || vCard.addresses.any { firsts(it) == firsts(theirs) }) continue
            val field = vCard.addresses.singleOrNull { firsts(it) == older } ?: continue
            listOf(
                field.poBoxes to theirs.poBoxes, field.extendedAddresses to theirs.extendedAddresses, field.streetAddresses to theirs.streetAddresses,
                field.localities to theirs.localities, field.regions to theirs.regions, field.postalCodes to theirs.postalCodes, field.countries to theirs.countries,
            ).forEach { (part, text) -> val copy = text.toList(); part.clear(); part.addAll(copy) }
        }
    }

    /**
     * Whether the phone's name [mine] is Proton's [proton], part by part, or what a version before 2.2.11 made of it
     * (ListedName.cutOf). The latter for good, as nothing makes such rows whole: of a name Proton has with a plain comma, taking
     * off on the phone just what follows it changes nothing on Proton.
     */
    private fun sameName(mine: StructuredName, proton: StructuredName): Boolean {
        val whole = nameOf(proton)
        return nameOf(mine) == whole || ListedName.cutOf(proton)?.let { (family, given) -> nameOf(mine) == listOf(family, given) + whole.drop(2) } == true
    }

    /**
     * [vCard]'s display name made Proton's where a contacts app made it of the first and last name, or of all parts, while a title, a middle
     * name or a suffix is there too, all of them as Proton has them (2.2.11, B-125). ContactsSyncAdapter.serverDisplayNameToRestore
     * leaves such a contact alone, as without Proton's copy it cannot tell such a part from one the user typed.
     */
    private fun restoreShortenedName(vCard: VCard, serverCard: VCard, recordedFn: String?) {
        val mine = vCard.structuredName ?: return
        val proton = serverCard.structuredName ?: return
        val shown = vCard.formattedName?.value?.trim().orEmpty()
        // The first and last name, or all the parts, as Android joins them (with a comma before a suffix).
        fun joined(vararg texts: String?) = ContactsSyncAdapter.foldPreservingCase(texts.filterNot { it.isNullOrBlank() }.joinToString(" "))
        val whole = joined(*mine.prefixes.toTypedArray(), mine.given, *mine.additionalNames.toTypedArray(), mine.family, *mine.suffixes.toTypedArray())
        if (shown.isEmpty() || ContactsSyncAdapter.foldPreservingCase(shown) !in setOf(joined(mine.given, mine.family), whole)) return
        if (!sameName(mine, proton)) return
        // The one the phone took: a name Proton has instead by now is a change made there, not the phone's shortening.
        serverCard.formattedNames.firstOrNull { !it.value.isNullOrBlank() && it.value.trim() == recordedFn?.trim() }?.let { vCard.setFormattedName(it.value) }
    }

    /** A structured name's whole form: each of its parts, its parameters and its group. */
    private fun nameForm(name: StructuredName): List<Any?> =
        listOf(name.family.orEmpty(), name.given.orEmpty(), formOf(name)) +
            listOf(name.additionalNames, name.prefixes, name.suffixes).map { parts -> parts.filter { it.isNotEmpty() } }

    private fun putName(name: StructuredName, text: List<String?>) {
        name.family = text[0]?.takeIf { it.isNotEmpty() }
        name.given = text[1]?.takeIf { it.isNotEmpty() }
        for ((parts, part) in listOf(name.additionalNames to text[2], name.prefixes to text[3], name.suffixes to text[4])) {
            parts.clear()
            parts.add(part.orEmpty())
        }
    }

    /** An X- property as the phone holds it: its name, its value and, of a date, its label, a blank one as none. */
    private fun rawOf(property: RawProperty): List<String?> =
        listOf(property.propertyName?.uppercase(), property.value, property.getParameter(PhoneFields.DATE_LABEL)?.takeIf { it.isNotBlank() })

    /** A field's parameters, but for its PREF: the upload numbers those itself. */
    private fun parametersOf(property: VCardProperty): Map<String, List<String>> =
        property.parameters.associate { (name, values) -> name to values.toList() } - VCardParameters.PREF

    /** What [takeForm] gives a field: its parameters ([parametersOf]) and its group. */
    private fun formOf(property: VCardProperty): Pair<Any, String?> = parametersOf(property) to property.group

    /**
     * What a [number] dials: its letters, digits and the signs a dialler sends (+, *, #, the pause and the wait), without
     * the spaces, dashes, dots, slashes and brackets that format it, which a contacts app may change when it saves the
     * contact. Null for none.
     */
    private fun dialled(number: String?): String? =
        number?.filter { it.isLetterOrDigit() || it in "+*#,;" }?.uppercase()?.takeIf { it.isNotEmpty() }

    /**
     * The parameters of the phone's field [mine], its TYPE among them, made those of Proton's [proton], but for the PREF of
     * one the upload numbers; [types]: the TYPE it keeps, of one whose type the phone changed. Whether that changed them.
     */
    private fun takeParameters(mine: VCardProperty, proton: VCardProperty, types: List<String>? = null): Boolean {
        val before = parametersOf(mine)
        val parameters = VCardParameters(proton.parameters)
        mine.parameters.pref?.let { parameters.pref = it }
        if (types != null) {
            parameters.types.clear()
            parameters.types.addAll(types)
        }
        mine.parameters = parameters
        return parametersOf(mine) != before
    }

    /** [takeParameters], and Proton's group with them. */
    private fun takeForm(mine: VCardProperty, proton: VCardProperty, types: List<String>? = null): Boolean {
        val regrouped = mine.group != proton.group
        mine.group = proton.group
        return takeParameters(mine, proton, types) || regrouped
    }

    /**
     * Where an [address] is, as the phone holds it: the first street line, the city, the region, the postal code and the
     * country the download writes, none as empty. Two addresses alike in it are in the same place for [keep]. Not the post
     * office box and the extended address, which the download writes since 2.2.10: one cleared or changed on the phone
     * leaves the address in its place, with the parts the phone has no column for ([takeParts]); [addressPasses] reads them
     * to tell two in one place apart.
     */
    private fun place(address: Address): List<String?> = listOf(
        address.streetAddress.orEmpty(), address.locality.orEmpty(), address.region.orEmpty(),
        address.postalCode.orEmpty(), address.country.orEmpty(),
    )

    /** [address]'s [place] made [text], as the download writes it to the phone (an empty part none). */
    private fun putPlace(address: Address, text: List<String?>) {
        fun part(i: Int) = text[i]?.takeIf { it.isNotEmpty() }
        address.streetAddress = part(0)
        address.locality = part(1)
        address.region = part(2)
        address.postalCode = part(3)
        address.country = part(4)
    }

    /** Every part of an [address], each list as it is. */
    private fun parts(address: Address): List<List<String>> = listOf(
        address.poBoxes, address.extendedAddresses, address.streetAddresses, address.localities, address.regions,
        address.postalCodes, address.countries,
    ).map { it.toList() }

    /**
     * [phone]'s parts made Proton's [proton] ones, each list as Proton has it (the two in the same [place]); whether that
     * changed it. The post office box and the extended address only where the phone holds Proton's first, or holds none
     * while a download up to 2.2.9 may have written its row, which wrote neither ([current] false); one the phone holds
     * otherwise is the phone's, one cleared on the phone going up cleared (2.2.10, R7C-PO-BOX).
     */
    private fun takeParts(phone: Address, proton: Address, current: Boolean): Boolean {
        fun protons(mine: List<String>, theirs: List<String>): Boolean {
            val held = mine.firstOrNull().orEmpty()
            return held == theirs.firstOrNull().orEmpty() || (!current && held.isEmpty())
        }
        var changed = false
        for ((mine, theirs) in listOfNotNull(
            (phone.poBoxes to proton.poBoxes).takeIf { (mine, theirs) -> protons(mine, theirs) },
            (phone.extendedAddresses to proton.extendedAddresses).takeIf { (mine, theirs) -> protons(mine, theirs) },
            phone.streetAddresses to proton.streetAddresses,
            phone.localities to proton.localities,
            phone.regions to proton.regions,
            phone.postalCodes to proton.postalCodes,
            phone.countries to proton.countries,
        )) {
            if (mine == theirs) continue
            val copy = theirs.toList()
            mine.clear()
            mine.addAll(copy)
            changed = true
        }
        return changed
    }

    private const val EMAIL_ROW = android.provider.ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE
    private const val EMAIL_ADDRESS = android.provider.ContactsContract.CommonDataKinds.Email.ADDRESS
}
