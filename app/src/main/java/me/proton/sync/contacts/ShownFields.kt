package me.proton.sync.contacts

import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.Organization
import ezvcard.VCard
import ezvcard.property.Photo
import ezvcard.property.VCardProperty
import java.security.MessageDigest

/**
 * Which of Proton's job titles, roles, organisations, nicknames and photos the phone showed when the two were last in
 * step (2.2.10, the eighth review of 2.2.10, R8C-REV-1, R8C-REV-4, R8C-REV-5). The phone shows some of them only (a
 * download writes the first of each, ContactsMapper), and an edit's upload sends Proton's others along
 * (ProtonFieldForms.carryListed, carryPhotos). A field of Proton's the upload holds none of was deleted or changed on
 * the phone if the phone showed it, and goes; one the phone never showed stays. Proton's copy alone does not tell the
 * two apart: once the first job title was deleted on the phone, Proton's first is one the phone never showed, and the
 * next edit deleted that too; and of two jobs typed on the phone both were shown, so one deleted there came back.
 *
 * Kept as text in RawContacts.SYNC3 of the contact ([text], [read]): written with the rows of a download ([ofDownload]),
 * with the edit cleared after an update ([ofUpload]), and before a new contact is sent. An edit in a contacts app leaves
 * it, and it goes with the raw contact. Of each kind: how many of Proton's fields, from the first, the phone showed (the
 * upload puts the phone's first), and a digest of each one it did not show. The digests decide where they can, whatever
 * became of the order: an edit made in Proton's web and one made on the phone meet in a question, and after "Keep mine"
 * the upload is built on a copy the phone has not seen. A field in no digest is new or changed on Proton since: taken by
 * its place for the one the phone showed there, or for one it never showed. A kind the record says nothing of, and a
 * contact without a record (written by a version before 2.2.10), are read as after a download: the first was shown.
 *
 * [photoRows]: the phone's row of the contact photo and of Samsung's portrait, with Proton's photo each shows, so that one
 * the phone left goes up as Proton has it ([unchangedPhoto]). [borrowed]: the digest of the display name the nickname row
 * holds, where the Nickname name mode puts it ([ContactNameMode]), "" for none, null when not known. [sentRows]: of a new
 * contact, the digest of the rows it was sent with (PhoneCopy.digestOf), which tells an edit made while Proton created it.
 * [companySplit]: the download made a company and its department of a company web keeps as one list (WebOrganization, 2.2.12),
 * which no version before did, so all of that list in the company field is the user's own text.
 * Digests only, never a value. Pure.
 */
internal class ShownFields private constructor(
    private val kinds: Map<Kind, Shown>,
    private val photoRows: Map<Kind, PhotoRow>,
    private val borrowed: String?,
    val sentRows: String? = null,
    val companySplit: Boolean = false,
) {

    /** The kinds of field, with the letter each has in the record. */
    enum class Kind(val letter: Char) { TITLE('t'), ROLE('r'), ORGANIZATION('o'), NICKNAME('n'), AVATAR('a'), PORTRAIT('p') }

    /** Of one kind: how many of Proton's fields from the first the phone showed, and the digests of those it did not. */
    private class Shown(val count: Int, val hidden: List<String>)

    /** One of Proton's fields of a kind: its [place] among them, and its [digest] ([digestOf]). */
    class Field(val place: Int, val digest: String)

    /**
     * A photo on the phone: its data row [id], that row's [version] (Data.DATA_VERSION, which rises whenever the row
     * changes), and the [digest] of Proton's photo it showed when the two were last in step.
     */
    private class PhotoRow(val id: Long, val version: Long, val digest: String)

    /**
     * The record as kept: its version, then each kind's letter, count and digests, the rows of the photos (the kind's
     * letter in upper case), and the other two digests.
     */
    fun text(): String = (
        listOf(VERSION) +
            kinds.entries.sortedBy { it.key }.map { (kind, shown) -> (listOf("${kind.letter}${shown.count}") + shown.hidden).joinToString(",") } +
            photoRows.entries.sortedBy { it.key }.map { (kind, row) -> "${kind.letter.uppercaseChar()}${row.id},${row.version},${row.digest}" } +
            listOfNotNull(borrowed?.let { "$BORROWED$it" }, sentRows?.let { "$SENT$it" }, "$COMPANY_SPLIT".takeIf { companySplit })
        ).joinToString(" ")

    override fun toString(): String = "ShownFields(${text()})"

    /**
     * Whether the phone's photo of [kind], its data row being [row] now, is still the one that shows Proton's [photo]: the
     * row did not change since, and neither did Proton's photo. False when the record does not say.
     */
    fun unchangedPhoto(kind: Kind, row: DataRow?, photo: Photo): Boolean {
        return isRow(kind, row) && photoRows[kind]?.digest == digestOf(photo)
    }

    /** Whether [row] is the phone's row of the photo of [kind] as the record names it, unchanged since. */
    fun isRow(kind: Kind, row: DataRow?): Boolean = photoRows[kind]?.let { row != null && row.id == it.id && row.version == it.version } == true

    /** Whether it says if Samsung's portrait is on the phone, as every download and upload of this app writes it; the one-time look does not. */
    val saysPortrait: Boolean get() = Kind.PORTRAIT in kinds

    /** The record without that word ([saysPortrait]): the contact still counts as one only the look marked (PhoneCopy.lookedOnly). */
    fun withoutPortrait(): ShownFields = ShownFields(kinds - Kind.PORTRAIT, photoRows, borrowed, sentRows, companySplit)

    /** Whether the record names the phone's row of its photo of [kind], which then says whether that changed ([unchangedPhoto]). */
    fun namesPhotoRow(kind: Kind): Boolean = kind in photoRows

    /**
     * This record once the provider has stored the contact photo it names, whose data row is [row] now: a download that gave up
     * waiting for that (ContactsMapper.awaitPhotoStored) recorded the row as it was before, and the storing, one update of the
     * row, raises its version by one. Null where anything else became of it: not stored yet, or a photo the user set since.
     */
    fun withStoredPhoto(row: DataRow?): ShownFields? {
        val shown = photoRows[Kind.AVATAR] ?: return null
        if (row == null || row.id != shown.id || row.version != shown.version + 1) return null
        return ShownFields(kinds, photoRows + (Kind.AVATAR to PhotoRow(row.id, row.version, shown.digest)), borrowed, sentRows, companySplit)
    }

    /**
     * This record once the phone shows [photo] of [card]'s, Proton's contact photo which it had not shown before
     * (LegacyPhoneCopies.unshownPhoto), in the data row [row]: an edit's upload then sends Proton's own, not the phone's smaller
     * copy of it.
     */
    fun withPhoto(card: VCard, photo: Photo, row: DataRow): ShownFields {
        // Samsung's portrait is on the phone unless the record says that it is not.
        val portrait = ContactsMapper.portraitPhoto(card).takeIf { kinds[Kind.PORTRAIT]?.count != 0 }
        val hidden = card.photos.filter { it !== photo && it !== portrait }.map { digestOf(it) }
        val shownIn = PhotoRow(row.id, row.version, digestOf(photo))
        return ShownFields(kinds + (Kind.AVATAR to Shown(1, hidden)), photoRows + (Kind.AVATAR to shownIn), borrowed, sentRows, companySplit)
    }

    /**
     * This record once the contact has [rows] too, which a start-over took from its old copy (UnsentDetails, 2.2.13, B-125): each of
     * Proton's job titles, roles, organisations and nicknames it did not show that is in them is one it shows. On record as never
     * shown, the title of a second job went up beside the one the user made of it, and one deleted on the phone came back.
     */
    fun withRows(rows: List<DataRow>): ShownFields {
        val card = VCard()
        rows.filter { it.mimeType == Organization.CONTENT_ITEM_TYPE || it.mimeType == Nickname.CONTENT_ITEM_TYPE }
            .forEach { PhoneFields.addTo(card, it.mimeType, it, current = true) }
        val held = listed(card).mapValues { it.value.toMutableList() }
        val now = kinds.mapValues { (kind, shown) ->
            // Those not shown, in Proton's order after the ones shown: of what the count then takes in, the others stay by their digests.
            val on = shown.hidden.map { held[kind]?.remove(it) == true }
            val more = on.lastIndexOf(true) + 1
            Shown(shown.count + more, shown.hidden.filterIndexed { i, _ -> !on[i] })
        }
        return ShownFields(now, photoRows, borrowed, sentRows, companySplit)
    }

    /** This record once the nickname row holds the display name [name], null for none (PhoneFields.nameRewrite, 2.2.13). */
    fun withBorrowed(name: String?): ShownFields =
        ShownFields(kinds, photoRows, name?.let { digestOf(listOf(it)) }.orEmpty(), sentRows, companySplit)

    /** Whether the phone never showed [photo] as its contact photo: true too when the record says nothing of photos. */
    fun neverShowed(photo: Photo): Boolean = kinds[Kind.AVATAR]?.let { it.count == 0 && digestOf(photo) in it.hidden } ?: true

    /** This record, with what [other] says of a kind it says nothing of itself. */
    fun orElse(other: ShownFields): ShownFields =
        ShownFields(
            other.kinds + kinds, other.photoRows + photoRows, borrowed ?: other.borrowed, sentRows ?: other.sentRows, companySplit || other.companySplit
        )

    /** Whether [nickname] is the display name the nickname row held then; null when the record does not say. */
    fun isBorrowed(nickname: String): Boolean? = borrowed?.let { it == digestOf(listOf(nickname)) }

    /**
     * Whether the nickname row held the contact's display name then, whatever it holds now (the name can have been changed
     * there since); null when the record does not say.
     */
    val nameInNickname: Boolean? get() = borrowed?.isNotEmpty()

    companion object {
        /** The record of a contact without one. */
        val NONE = ShownFields(emptyMap(), emptyMap(), null)

        private const val VERSION = "1"
        private const val BORROWED = 'b'
        private const val SENT = 's'
        private const val COMPANY_SPLIT = 'c'

        /** The record [text] keeps, or null when there is none, or none this version can read. */
        fun read(text: String?): ShownFields? {
            val parts = text?.split(' ') ?: return null
            if (parts.first() != VERSION) return null
            val kinds = HashMap<Kind, Shown>()
            val photoRows = HashMap<Kind, PhotoRow>()
            var borrowed: String? = null
            var sentRows: String? = null
            var companySplit = false
            for (part in parts.drop(1)) {
                val rest = part.drop(1)
                val values = rest.split(',')
                when (val letter = part.firstOrNull() ?: return null) {
                    BORROWED -> borrowed = rest
                    SENT -> sentRows = rest
                    COMPANY_SPLIT -> companySplit = true
                    else -> {
                        val kind = Kind.entries.firstOrNull { it.letter == letter.lowercaseChar() } ?: return null
                        if (letter == kind.letter) {
                            kinds[kind] = Shown(values.first().toIntOrNull() ?: return null, values.drop(1))
                        } else {
                            if (values.size != 3) return null
                            photoRows[kind] = PhotoRow(values[0].toLongOrNull() ?: return null, values[1].toLongOrNull() ?: return null, values[2])
                        }
                    }
                }
            }
            return ShownFields(kinds, photoRows, borrowed, sentRows, companySplit)
        }

        /**
         * The record of a contact whose rows a download wrote from [card] (ContactsMapper): the first job title, role,
         * organisation and nickname are on the phone, the contact photo when [avatar], Samsung's portrait when
         * [portrait]. [borrowedNickname]: the display name it wrote as a nickname (the Nickname name mode), null for none.
         * [photoRows]: the photos' data rows once they are there. A contact photo made of Proton's portrait, for want of
         * another, stands for no photo of Proton's.
         */
        fun ofDownload(
            card: VCard, borrowedNickname: String?, avatar: Boolean, portrait: Boolean, photoRows: Map<Kind, DataRow> = emptyMap(),
        ): ShownFields {
            val kinds = HashMap<Kind, Shown>()
            for ((kind, fields) in listed(card)) {
                // A nickname without a value writes no row.
                val count = if (kind == Kind.NICKNAME && card.nicknames.firstOrNull()?.values.isNullOrEmpty()) 0 else minOf(1, fields.size)
                kinds[kind] = Shown(count, fields.drop(count))
            }
            val shown = listOfNotNull(
                ContactsMapper.primaryPhoto(card).takeIf { avatar },
                ContactsMapper.portraitPhoto(card).takeIf { portrait },
            )
            photos(kinds, avatar, portrait, card.photos.filter { photo -> shown.none { it === photo } })
            return ShownFields(
                kinds, rowsOf(card, photoRows, avatar, portrait), borrowedNickname?.let { digestOf(listOf(it)) }.orEmpty(),
                companySplit = card.organization?.let(WebOrganization::isSplit) == true
            )
        }

        /**
         * The record of a contact whose upload [card] Proton took, [own] what the phone itself had of it (the upload
         * puts the phone's first, ProtonFieldForms.carryListed and carryPhotos). [borrowedNickname]: the display name
         * found in the nickname row (PhoneFields.takeNameFromNickname, ProtonFieldForms.returnBorrowedNickname), as that
         * row holds it once the upload is done; null leaves what [before], the record until now, says. [photoRows]: the
         * photos' data rows the upload was built from.
         */
        fun ofUpload(
            card: VCard, own: Own, before: ShownFields?, borrowedNickname: String?, photoRows: Map<Kind, DataRow> = emptyMap(),
        ): ShownFields =
            ShownFields(
                shownOf(card, own), rowsOf(card, photoRows, own.avatar, own.portrait),
                borrowedNickname?.let { digestOf(listOf(it)) } ?: before?.borrowed,
                // An upload leaves the rows as they are.
                companySplit = before?.companySplit == true
            )

        /**
         * The record of a contact made on the phone, sent as [card] with the rows of the digest [sentRows], the photos'
         * among them [photoRows]: all of it is the phone's. [borrowedNickname]: the display name found in its nickname row
         * (PhoneFields.takeNameFromNickname), null for none.
         */
        fun ofCreate(card: VCard, sentRows: String?, photoRows: Map<Kind, DataRow> = emptyMap(), borrowedNickname: String? = null): ShownFields {
            val own = Own(card)
            return ShownFields(
                shownOf(card, own), rowsOf(card, photoRows, own.avatar, own.portrait), borrowedNickname?.let { digestOf(listOf(it)) }.orEmpty(), sentRows
            )
        }

        /**
         * [photoRows], the phone's, each with the photo of [card] it stands for: the first contact photo and the first
         * portrait, which are the phone's own on an upload (ProtonFieldForms.carryPhotos puts Proton's others after them).
         * Of the kinds the phone shows only ([avatar], [portrait]): a contacts app can leave the row of a photo it
         * deleted, empty, and then the first photo of the card is one of Proton's the phone never had.
         */
        private fun rowsOf(card: VCard, photoRows: Map<Kind, DataRow>, avatar: Boolean, portrait: Boolean): Map<Kind, PhotoRow> =
            photoRows.filterKeys { if (it == Kind.PORTRAIT) portrait else avatar }
                .mapNotNull { (kind, row) -> photoOf(card, kind)?.let { kind to PhotoRow(row.id, row.version, digestOf(it)) } }.toMap()

        /** The first contact photo of [card], or its first portrait. */
        fun photoOf(card: VCard, kind: Kind): Photo? = card.photos.firstOrNull { ContactsMapper.isPortraitPhoto(it) == (kind == Kind.PORTRAIT) }

        private fun shownOf(card: VCard, own: Own): Map<Kind, Shown> {
            val kinds = HashMap<Kind, Shown>()
            for ((kind, fields) in listed(card)) {
                val count = own.listed.getValue(kind)
                kinds[kind] = Shown(count, fields.drop(count))
            }
            photos(kinds, own.avatar, own.portrait, card.photos.drop(own.photos))
            return kinds
        }

        /**
         * The record of a contact whose rows a version before 2.2.10 left, from Proton's copy [server] and [shown], of
         * each kind Proton's fields the phone holds: the first of each, and those after it the phone holds too (two
         * jobs typed on the phone). It says nothing of the photos and of a borrowed nickname.
         */
        fun ofLegacyRows(server: VCard, shown: Map<Kind, List<VCardProperty>>): ShownFields {
            val kinds = listed(server).mapValues { (kind, fields) ->
                val on = properties(server, kind).map { property -> shown[kind].orEmpty().any { it === property } }
                val count = maxOf(on.lastIndexOf(true) + 1, minOf(1, fields.size))
                Shown(count, fields.filterIndexed { i, _ -> i > 0 && !on[i] })
            }
            return ShownFields(kinds, emptyMap(), null)
        }

        /**
         * Of [missing], Proton's fields of [kind] an edit's upload holds none of, in Proton's order, those the phone never
         * showed ([record]: null for a contact without one), by their places: they go up with the edit, the others were
         * deleted or changed on the phone.
         */
        fun neverShown(record: ShownFields?, kind: Kind, missing: List<Field>): Set<Int> {
            val shown = record?.kinds?.get(kind)
            val hidden = shown?.hidden.orEmpty().toMutableList()
            // Proton's last ones first: of two alike, the first is the one the phone showed.
            return missing.asReversed().filter { hidden.remove(it.digest) || it.place >= (shown?.count ?: 1) }.map { it.place }.toSet()
        }

        /**
         * [neverShown] for Proton's photos [missing], in Proton's order: [avatar] and [portrait] are Proton's contact
         * photo and its portrait among them, which the phone showed when the record says so, else when [readable] says
         * the phone can show them (a photo kept as a web link never reached the phone, nor one it cannot decode). Nor, for a
         * contact without a record, one kept as plain Base64, which the versions that wrote none could not read
         * (ContactsMapper.isPlainImage): taken for one deleted on the phone, it went with the contact's next edit.
         */
        fun photosNeverShown(record: ShownFields?, missing: List<Photo>, avatar: Photo?, portrait: Photo?, readable: (Photo) -> Boolean): List<Photo> {
            val hidden = record?.kinds?.get(Kind.AVATAR)?.hidden.orEmpty().toMutableList()
            fun was(photo: Photo, kind: Kind) =
                record?.kinds?.get(kind)?.let { it.count > 0 } ?: (readable(photo) && !ContactsMapper.isPlainImage(photo))
            return missing.asReversed().filter { photo ->
                hidden.remove(digestOf(photo)) ||
                    !((photo === avatar && was(photo, Kind.AVATAR)) || (photo === portrait && was(photo, Kind.PORTRAIT)))
            }.asReversed()
        }

        /** The digest a record keeps of a field with these [values]: enough to tell a contact's few fields apart. */
        fun digestOf(values: List<String?>): String = digest(values.joinToString("\u0000") { it.orEmpty() }.toByteArray(Charsets.UTF_8))

        /** [digestOf] of a photo: its image, or its link. */
        fun digestOf(photo: Photo): String = digest(photo.data ?: photo.url.orEmpty().toByteArray(Charsets.UTF_8))

        private fun digest(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).take(5).joinToString("") { "%02x".format(it) }

        /** The digests of [card]'s fields of the four listed kinds, in order. */
        private fun listed(card: VCard): Map<Kind, List<String>> =
            LISTED.associateWith { kind -> properties(card, kind).map { digestOf(ProtonFieldForms.valuesOf(it)) } }

        private fun properties(card: VCard, kind: Kind): List<VCardProperty> = when (kind) {
            Kind.TITLE -> card.titles
            Kind.ROLE -> card.roles
            Kind.ORGANIZATION -> card.organizations
            Kind.NICKNAME -> card.nicknames
            Kind.AVATAR, Kind.PORTRAIT -> card.photos
        }

        private fun photos(kinds: MutableMap<Kind, Shown>, avatar: Boolean, portrait: Boolean, hidden: List<Photo>) {
            kinds[Kind.AVATAR] = Shown(if (avatar) 1 else 0, hidden.map { digestOf(it) })
            kinds[Kind.PORTRAIT] = Shown(if (portrait) 1 else 0, emptyList())
        }

        private val LISTED = listOf(Kind.TITLE, Kind.ROLE, Kind.ORGANIZATION, Kind.NICKNAME)
    }

    /**
     * What the phone itself has of an upload [card] built from its rows, taken before Proton's others go onto it: how many
     * of each listed kind, whether a contact photo and a portrait, and how many photos in all.
     */
    class Own(card: VCard) {
        internal val listed: Map<Kind, Int> = mapOf(
            Kind.TITLE to card.titles.size, Kind.ROLE to card.roles.size,
            Kind.ORGANIZATION to card.organizations.size, Kind.NICKNAME to card.nicknames.size,
        )
        internal val photos: Int = card.photos.size
        internal val avatar: Boolean = card.photos.any { !ContactsMapper.isPortraitPhoto(it) }
        internal val portrait: Boolean = card.photos.any { ContactsMapper.isPortraitPhoto(it) }
    }
}
