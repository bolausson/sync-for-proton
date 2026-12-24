package me.proton.sync.contacts

import android.accounts.Account
import android.content.ContentProviderOperation
import android.content.ContentUris
import android.net.Uri
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.*
import android.provider.ContactsContract.RawContacts
import android.util.Base64
import me.proton.sync.SyncLog
import me.proton.sync.SyncUtils
import ezvcard.VCard
import java.util.Locale

/**
 * Maps between ez-vcard VCard objects and Android ContactsContract operations.
 */
object ContactsMapper {

    private const val TAG = "ContactsMapper"

    /** Samsung's vendor-specific MIMETYPE for the portrait/profile-card data row. */
    const val SAMSUNG_PROFILE_CARD_MIMETYPE = "vnd.sec.cursor.item/profile_card"

    /** vCard PHOTO parameter used to flag the Samsung portrait when round-tripping via Proton. */
    const val PORTRAIT_PARAM_NAME = "X-SAMSUNG-PORTRAIT"
    const val PORTRAIT_PARAM_VALUE = "1"

    /**
     * Mimetypes we own end-to-end via vCard (read on upload, written on download).
     *
     * The update path in [mapToAndroidOps] only deletes rows whose mimetype is in this
     * set, so vendor-specific extensions we don't manage — Samsung's profile_card,
     * Huawei skin photos, OnePlus tags, etc. — survive the wholesale rewrite that
     * happens on every Remote→Local sync. Keep this in sync with the mimetypes
     * actually emitted by [addDataOps] and consumed by buildVCardFromAndroid.
     */
    private val MANAGED_MIMETYPES = arrayOf(
        StructuredName.CONTENT_ITEM_TYPE,
        Email.CONTENT_ITEM_TYPE,
        Phone.CONTENT_ITEM_TYPE,
        StructuredPostal.CONTENT_ITEM_TYPE,
        Organization.CONTENT_ITEM_TYPE,
        Note.CONTENT_ITEM_TYPE,
        Photo.CONTENT_ITEM_TYPE,
        Event.CONTENT_ITEM_TYPE,
        Nickname.CONTENT_ITEM_TYPE,
        Website.CONTENT_ITEM_TYPE,
        Relation.CONTENT_ITEM_TYPE,
        @Suppress("DEPRECATION") SipAddress.CONTENT_ITEM_TYPE,
        GroupMembership.CONTENT_ITEM_TYPE
    )

    /**
     * The kinds of row a sync sends or writes: [MANAGED_MIMETYPES] and Samsung's portrait. Every other row of a contact is
     * on this phone alone (2.2.10): an instant messenger entry, or what a contacts app or the phone's maker keeps with it.
     */
    internal val SYNCED_MIMETYPES: List<String> = MANAGED_MIMETYPES.toList() + SAMSUNG_PROFILE_CARD_MIMETYPE

    /** [MANAGED_MIMETYPES] without the group memberships, which a rewrite leaves as they are when its groups are not known. */
    private val MANAGED_MIMETYPES_BUT_GROUPS = MANAGED_MIMETYPES.filter { it != GroupMembership.CONTENT_ITEM_TYPE }.toTypedArray()

    internal fun isPortraitPhoto(photo: ezvcard.property.Photo): Boolean =
        photo.parameters.first(PORTRAIT_PARAM_NAME) == PORTRAIT_PARAM_VALUE

    /**
     * The number a TEL holds. vCard 4 allows it as a tel: URI (`TEL;VALUE=uri:tel:+1-555-0100`, as vCard files other
     * apps export write it), and ez-vcard reads every value starting with "tel:" into [ezvcard.property.Telephone.getUri],
     * with or without VALUE=uri, leaving the text null: through 2.2.7 such a number came down as a phone row without a
     * number (B-100). Taken from the URI then, an extension after Android's pause (","), which a dialler sends as
     * tones once the call connects; RFC 3966's ";ext=" form would dial its letters as digits.
     */
    internal fun phoneNumberOf(phone: ezvcard.property.Telephone): String? {
        phone.text?.let { return it }
        val uri = phone.uri ?: return null
        val ext = uri.extension
        return if (ext.isNullOrEmpty()) uri.number else "${uri.number},$ext"
    }

    /** Pick the contact's main avatar photo (non-portrait), falling back to whatever's first. */
    internal fun primaryPhoto(vCard: VCard): ezvcard.property.Photo? =
        vCard.photos.firstOrNull { !isPortraitPhoto(it) } ?: vCard.photos.firstOrNull()

    /** The photo a download restores Samsung's portrait from ([writeSamsungProfileCardFromVCard]). */
    internal fun portraitPhoto(vCard: VCard): ezvcard.property.Photo? = vCard.photos.firstOrNull { isPortraitPhoto(it) }

    /** A photo's image, when the card holds it; null for one that is a link, which never reaches the phone. */
    internal fun imageOf(photo: ezvcard.property.Photo?): ByteArray? =
        photo?.let { it.data ?: tryDecodePhotoUri(it.url) ?: plainImage(it.url) }?.takeIf { it.isNotEmpty() }

    /**
     * Whether Proton keeps [photo] as a vCard 3 file had it, its Base64 text alone (`PHOTO;ENCODING=b;TYPE=JPEG:/9j/4AAQ...`,
     * 2.2.10): what Proton web leaves of the photos of an iCloud or macOS export, and shows by putting "data:image/png;base64,"
     * before it (WebClients shared/lib/helpers/image.ts formatImage). ez-vcard takes the text for a link. No version up to
     * 2.2.9 read it, so such a photo never got to the phone, and any phone edit deleted it on Proton.
     */
    internal fun isPlainImage(photo: ezvcard.property.Photo): Boolean = photo.data == null && plainImage(photo.url) != null

    /** The image whose Base64 [text] is ([isPlainImage]), null for a link and for anything else that is no image Android reads. */
    private fun plainImage(text: String?): ByteArray? {
        val image = try {
            // A file folded with two spaces leaves one of them in the text.
            val written = text.orEmpty()
            java.util.Base64.getDecoder().decode(if (written.any { it.isWhitespace() }) written.filterNot { it.isWhitespace() } else written)
        } catch (e: IllegalArgumentException) {
            return null
        }
        return image.takeIf { IMAGE_START.containsMatchIn(String(it, 0, minOf(it.size, 12), Charsets.ISO_8859_1)) }
    }

    /** How the formats Android reads begin, a character for a byte: JPEG, PNG, GIF, WebP, HEIF and AVIF, BMP. */
    private val IMAGE_START = Regex("^(\u00FF\u00D8\u00FF|\u0089PNG|GIF8|RIFF.{4}WEBP|.{4}ftyp|BM)", RegexOption.DOT_MATCHES_ALL)

    /** Whether this phone can show [photo]: the card holds its image, in a format Android decodes. */
    internal fun isShowable(photo: ezvcard.property.Photo): Boolean {
        val image = imageOf(photo) ?: return false
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(image, 0, image.size, bounds)
        return bounds.outWidth > 0
    }

    /** Above this a photo is not put into the batch at full size; see [photoForBatch]. */
    private const val BATCH_PHOTO_MAX_BYTES = 128_000

    /**
     * Above this Samsung's portrait is scaled before its insert: one call carrying one row, so it can use
     * more than a batch, while staying clear of the ~1 MB Binder limit.
     */
    private const val PORTRAIT_MAX_BYTES = 500_000

    /** Longest side of the copy that goes into the batch instead. */
    private const val BATCH_PHOTO_DIM = 512

    /**
     * RawContacts.SYNC4 of a new contact while [writeContact] fills it in several calls; the last call
     * clears it. A row still carrying it is a half-written contact: the upload never sends it, and the
     * next sync removes it.
     */
    const val PARTIAL_WRITE_MARKER = "sfp-partial-download"

    /**
     * RawContacts.SYNC2 of a contact whose rows are as this version's download writes them (2.2.10, the eighth review of
     * 2.2.10): the version of what that download writes, set in one batch with the rows ([mapToAndroidOps]). Since this
     * one, 4, a postal address's post office box (StructuredPostal.POBOX, R7C-PO-BOX) and its extended address, every part of
     * an address web keeps as a list ([WebAddress]), every SIP address, the type and label [ContactFieldTypes] gives a field,
     * and no text cut on its way (R7C-CUT-REPAIR), none of which a download up to 2.2.9 wrote. A contact without the mark may
     * have been written by one of those, so its upload keeps what they left out (ProtonFieldForms.keep, restoreTrimmed), and
     * LegacyPhoneCopies makes its rows whole and marks it. A contact made on the phone is marked too, before it is sent: its
     * rows are what Proton gets. No released version used SYNC2 before (test builds of 2.2.10 wrote 2, with the box alone,
     * and 3, without web's lists), and an edit on the phone keeps it. Since 2.2.14 5: the rows are the same, but the one-time look that marked
     * them knew that a date without a year can be missing (B-125, [lookKnewYearless]).
     */
    const val ROWS_VERSION = "5"

    /** The first version of the rows that are whole: everything above stands since then. */
    private const val WHOLE_SINCE = 4

    private fun versionOf(mark: String?): Int = mark?.toIntOrNull() ?: 0

    /**
     * Whether the rows of a raw contact whose RawContacts.SYNC2 is [mark] are as this version's download writes them
     * ([ROWS_VERSION]).
     */
    fun rowsCurrent(mark: String?): Boolean = versionOf(mark) >= WHOLE_SINCE

    /** Whether [mark] was set by 2.2.14 or later (PhoneCopy.lookedOnly). */
    fun lookKnewYearless(mark: String?): Boolean = versionOf(mark) >= ROWS_VERSION.toInt()

    sealed class WriteOutcome {
        /** Stored in [calls] provider calls. */
        data class Written(val rawContactId: Long, val calls: Int) : WriteOutcome()

        /** Not written at all; sizes in parcel bytes. */
        data class TooLarge(val totalBytes: Int, val largestRowBytes: Int) : WriteOutcome()

        /**
         * Not written at all, as the batch refused itself ([cause]): the existing contact was edited or deleted on the phone
         * since the caller looked at it ([stillClean]), unless that contact turns out as it was then.
         */
        class RowChanged(val cause: android.content.OperationApplicationException) : WriteOutcome()
    }

    /**
     * Write a downloaded card into [existingRawContactId], or as a new raw contact when that is null.
     *
     * One batch when it fits [ContactWriteBudget.CALL_BYTES], which is nearly always, atomic as before.
     *
     * An existing contact is never split: a failure part way would leave a half-updated contact on the
     * phone, and a later edit to it would send that to Proton in place of the complete version. Up to
     * [ContactWriteBudget.SINGLE_CALL_MAX_BYTES] it is still tried as one batch, which usually fits the
     * Binder buffer, as it always was before the budget existed. A TransactionTooLargeException never
     * reaches the provider, so nothing is applied, and it comes back as [WriteOutcome.TooLarge], as does
     * anything larger. The batch begins with a look of its own at the contact (2.2.10, R10-REV-3): one edited or deleted on
     * the phone since the caller's look is left as it is ([WriteOutcome.RowChanged]).
     *
     * A new contact over the budget is created empty with [PARTIAL_WRITE_MARKER] and filled in several
     * batches, the last of which clears the marker. If a batch fails, the contact is removed again (a
     * sync-adapter delete leaves no tombstone) and the failure propagates, or comes back as TooLarge when
     * the size was refused. Should the removal fail as well, the marker keeps the row from ever being
     * uploaded and has the next sync remove it. A single row too large for any call is TooLarge at once.
     */
    fun writeContact(
        provider: android.content.ContentProviderClient,
        vCard: VCard,
        account: Account,
        existingRawContactId: Long?,
        /** The group rows the contact is in; null leaves the memberships it has as they are ([mapToAndroidOps]). */
        androidGroupIds: List<Long>?,
        nameMode: ContactNameMode,
    ): WriteOutcome {
        val ops = mapToAndroidOps(vCard, account, existingRawContactId, androidGroupIds, nameMode)
        if (existingRawContactId != null) ops.add(0, stillClean(existingRawContactId, account))
        val sizes = ops.map { parcelBytes(it) }
        val total = sizes.sum()
        val largest = sizes.maxOrNull() ?: 0
        if (total <= ContactWriteBudget.CALL_BYTES) {
            val results = try {
                applyBatchRetrying(provider, ops)
            } catch (e: android.content.OperationApplicationException) {
                if (existingRawContactId != null) return WriteOutcome.RowChanged(e) else throw e
            }
            return WriteOutcome.Written(existingRawContactId ?: ContentUris.parseId(results[0].uri!!), 1)
        }
        if (largest > ContactWriteBudget.SINGLE_CALL_MAX_BYTES ||
            (existingRawContactId != null && total > ContactWriteBudget.SINGLE_CALL_MAX_BYTES)
        ) {
            return WriteOutcome.TooLarge(total, largest)
        }
        if (existingRawContactId != null) {
            return try {
                applyBatchRetrying(provider, ops)
                WriteOutcome.Written(existingRawContactId, 1)
            } catch (e: android.os.TransactionTooLargeException) {
                SyncLog.w(TAG, "Contacts provider refused a ${total / 1024} KB update of raw contact $existingRawContactId: ${e.message}")
                WriteOutcome.TooLarge(total, largest)
            } catch (e: android.content.OperationApplicationException) {
                WriteOutcome.RowChanged(e)
            }
        }

        val rawUri = provider.insert(
            SyncUtils.asCallerSyncAdapter(RawContacts.CONTENT_URI, account),
            android.content.ContentValues().apply {
                put(RawContacts.ACCOUNT_NAME, account.name)
                put(RawContacts.ACCOUNT_TYPE, account.type)
                put(RawContacts.SYNC4, PARTIAL_WRITE_MARKER)
            }
        ) ?: throw IllegalStateException("The contacts provider returned no row for a new contact")
        val rawContactId = ContentUris.parseId(rawUri)
        val rawContactUri = SyncUtils.asCallerSyncAdapter(
            ContentUris.withAppendedId(RawContacts.CONTENT_URI, rawContactId), account
        )
        var callKb = emptyList<Int>()
        var call = 0
        try {
            // Rebuilt against the real id, since a back reference only reaches within its own batch. The
            // update form starts by deleting the managed rows, which finds nothing on a contact this new.
            val rowOps = mapToAndroidOps(vCard, account, rawContactId, androidGroupIds, nameMode)
            // Last, so the marker only goes once every row is in.
            rowOps.add(ContentProviderOperation.newUpdate(rawContactUri).withValue(RawContacts.SYNC4, null).build())
            val rowSizes = rowOps.map { parcelBytes(it) }
            val ranges = ContactWriteBudget.chunk(rowSizes)
            callKb = ranges.map { range -> range.sumOf { rowSizes[it] } / 1024 }
            for (range in ranges) {
                call++
                applyBatchRetrying(provider, ArrayList(rowOps.subList(range.first, range.last + 1)))
            }
            SyncLog.i(TAG, "Wrote large contact $rawContactId (${total / 1024} KB) in ${ranges.size + 1} calls")
            return WriteOutcome.Written(rawContactId, ranges.size + 1)
        } catch (e: Throwable) {
            try {
                provider.delete(rawContactUri, null, null)
            } catch (cleanup: Throwable) {
                SyncLog.w(TAG, "Could not remove the half-written contact $rawContactId: ${cleanup.javaClass.simpleName}; the next sync removes it")
            }
            if (e is android.os.TransactionTooLargeException) {
                SyncLog.w(TAG, "Contacts provider refused call $call of ${callKb.size} (KB per call: $callKb) for new contact $rawContactId: ${e.message}")
                return WriteOutcome.TooLarge(total, largest)
            }
            throw e
        }
    }

    /**
     * The first step of a batch that rewrites raw contact [rawContactId]: the whole batch only while the contact is the
     * [account]'s (UPD-2) and holds no edit and no deletion of the user's, checked in the batch's own transaction (2.2.10,
     * R10-REV-3). The caller's look at the row comes some milliseconds before, more for a large contact, and the first thing
     * the batch does is to delete the contact's rows: an edit saved in between was gone at once, with no trace of it.
     */
    fun stillClean(rawContactId: Long, account: Account): ContentProviderOperation =
        ContentProviderOperation.newAssertQuery(RawContacts.CONTENT_URI)
            .withSelection(
                "${RawContacts._ID} = ? AND ${RawContacts.ACCOUNT_NAME} = ? AND ${RawContacts.ACCOUNT_TYPE} = ? AND " +
                    "${RawContacts.DIRTY} = 0 AND ${RawContacts.DELETED} = 0",
                arrayOf(rawContactId.toString(), account.name, account.type)
            )
            .withExpectedCount(1)
            .build()

    /**
     * applyBatch, tried again after [ContactWriteBudget.RETRY_DELAYS_MS] when Binder refuses the size. A
     * refused call never reaches the provider, so nothing was applied and repeating it is safe. The
     * refusal depends on what else is in the buffer at that moment, not only on this call. Rethrows the
     * last refusal; an interrupt (a cancelled sync) stops the retries and is left set.
     */
    private fun applyBatchRetrying(
        provider: android.content.ContentProviderClient,
        ops: ArrayList<ContentProviderOperation>,
    ): Array<android.content.ContentProviderResult> {
        var attempt = 0
        while (true) {
            try {
                return provider.applyBatch(ops)
            } catch (e: android.os.TransactionTooLargeException) {
                if (attempt >= ContactWriteBudget.RETRY_DELAYS_MS.size) throw e
                SyncLog.d(TAG, "Contacts provider refused a call (${e.message}); trying again")
                try {
                    Thread.sleep(ContactWriteBudget.RETRY_DELAYS_MS[attempt])
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw e
                }
                attempt++
            }
        }
    }

    /** What an operation adds to the Binder transaction that carries it. */
    private fun parcelBytes(op: ContentProviderOperation): Int {
        val parcel = android.os.Parcel.obtain()
        return try {
            op.writeToParcel(parcel, 0)
            parcel.dataSize()
        } finally {
            parcel.recycle()
        }
    }

    /**
     * The photo as it goes into the batch's Photo.PHOTO row: unchanged up to [BATCH_PHOTO_MAX_BYTES],
     * above that shrunk to [BATCH_PHOTO_DIM] px, because the full image would take much of the Binder
     * buffer or more than all of it, failing the whole contact. Nothing is lost: the provider keeps only
     * a small thumbnail from this row, and [writeDisplayPhotoFromVCard] streams the full image right
     * after the batch through a file descriptor, which has no such limit. Null when a large image cannot
     * be decoded; the row is then left out rather than sent at a size that fails everything else.
     */
    private fun photoForBatch(bytes: ByteArray): ByteArray? {
        if (bytes.size <= BATCH_PHOTO_MAX_BYTES) return bytes
        val shrunk = scaledJpeg(bytes, BATCH_PHOTO_DIM)
        SyncLog.d(TAG, "Photo of ${bytes.size} bytes goes into the batch as ${shrunk?.size ?: "nothing"} bytes; the full image follows as the display photo")
        return shrunk
    }

    /** The data row of the contact photo [photo] as it goes into a batch ([photoForBatch]); null for one the phone cannot show. */
    internal fun photoRow(photo: ezvcard.property.Photo?): PhoneFields.NewRow? =
        imageOf(photo)?.let { photoForBatch(it) }?.let { PhoneFields.NewRow(Photo.CONTENT_ITEM_TYPE, mapOf(Photo.PHOTO to it)) }

    /** [bytes] re-encoded as a JPEG no larger than [maxDim] px on its longest side, or null if undecodable. */
    internal fun scaledJpeg(bytes: ByteArray, maxDim: Int, quality: Int = 85): ByteArray? = try {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            null
        } else {
            // Decode at the largest power-of-two reduction still at least maxDim, so a huge image never
            // has to fit in memory at full size.
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxDim) sample *= 2
            val decoded = android.graphics.BitmapFactory.decodeByteArray(
                bytes, 0, bytes.size, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
            )
            if (decoded == null) {
                null
            } else {
                val scale = minOf(1f, maxDim.toFloat() / maxOf(decoded.width, decoded.height))
                val scaled = if (scale < 1f) {
                    android.graphics.Bitmap.createScaledBitmap(
                        decoded,
                        (decoded.width * scale).toInt().coerceAtLeast(1),
                        (decoded.height * scale).toInt().coerceAtLeast(1),
                        true
                    )
                } else {
                    decoded
                }
                val out = java.io.ByteArrayOutputStream()
                scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, out)
                if (scaled !== decoded) scaled.recycle()
                decoded.recycle()
                out.toByteArray()
            }
        }
    } catch (e: Exception) {
        null
    } catch (e: OutOfMemoryError) {
        null
    }

    /**
     * Create ContentProviderOperations to insert or update an Android contact from a vCard.
     */
    fun mapToAndroidOps(
        vCard: VCard,
        account: Account,
        existingRawContactId: Long?,
        /**
         * The group rows the contact is in. Null (2.2.10): the memberships an existing contact has stay as they are, for a
         * sync that does not know every group of the contact (ContactGroupLinks.membershipWrite); none for a new one.
         */
        androidGroupIds: List<Long>? = emptyList(),
        nameMode: ContactNameMode = ContactNameMode.ANDROID
    ): ArrayList<ContentProviderOperation> {
        val ops = ArrayList<ContentProviderOperation>()
        val dataUri = SyncUtils.asCallerSyncAdapter(ContactsContract.Data.CONTENT_URI, account)

        if (existingRawContactId != null) {
            // Update: delete only the rows we actually manage (see MANAGED_MIMETYPES).
            // Anything else (Samsung's profile_card portrait, other vendor extensions)
            // is left untouched so it survives the rewrite.
            val managed = if (androidGroupIds == null) MANAGED_MIMETYPES_BUT_GROUPS else MANAGED_MIMETYPES
            val placeholders = managed.joinToString(",") { "?" }
            ops.add(
                ContentProviderOperation.newDelete(dataUri)
                    .withSelection(
                        "${ContactsContract.Data.RAW_CONTACT_ID} = ? AND " +
                                "${ContactsContract.Data.MIMETYPE} IN ($placeholders)",
                        arrayOf(existingRawContactId.toString(), *managed)
                    )
                    .build()
            )
            // What these rows hold (ROWS_VERSION, ShownFields), with them in the one batch.
            ops.add(
                ContentProviderOperation.newUpdate(
                    SyncUtils.asCallerSyncAdapter(ContentUris.withAppendedId(RawContacts.CONTENT_URI, existingRawContactId), account)
                )
                    .withValue(RawContacts.SYNC2, ROWS_VERSION)
                    .withValue(RawContacts.SYNC3, shownBy(vCard, nameMode, portrait = false).text())
                    .build()
            )
            addDataOps(ops, vCard, dataUri, rawContactId = existingRawContactId, androidGroupIds = androidGroupIds, nameMode = nameMode)
        } else {
            // Insert: create RawContact first, then data rows
            ops.add(
                ContentProviderOperation.newInsert(
                    SyncUtils.asCallerSyncAdapter(RawContacts.CONTENT_URI, account)
                )
                    .withValue(RawContacts.ACCOUNT_NAME, account.name)
                    .withValue(RawContacts.ACCOUNT_TYPE, account.type)
                    .withValue(RawContacts.SYNC2, ROWS_VERSION)
                    .withValue(RawContacts.SYNC3, shownBy(vCard, nameMode, portrait = false).text())
                    .build()
            )
            addDataOps(ops, vCard, dataUri, backReference = 0, androidGroupIds = androidGroupIds, nameMode = nameMode)
        }

        return ops
    }

    /**
     * What the phone shows of [vCard]'s job titles, roles, organisations, nicknames and photos once a download wrote it
     * (ShownFields, RawContacts.SYNC3). [avatar], [portrait]: whether the contact photo and Samsung's portrait got there,
     * [photoRows] their rows then ([writePhotos]). Until then the batch's contact photo is taken to be there, and the portrait not,
     * which no batch holds: an app ended in between had the next upload take it for deleted on the phone, and off Proton.
     */
    private fun shownBy(
        vCard: VCard,
        nameMode: ContactNameMode,
        avatar: Boolean = imageOf(primaryPhoto(vCard)) != null,
        portrait: Boolean = imageOf(portraitPhoto(vCard)) != null,
        photoRows: Map<ShownFields.Kind, DataRow> = emptyMap(),
    ): ShownFields = ShownFields.ofDownload(vCard, PhoneFields.borrowedNickname(vCard, nameMode), avatar, portrait, photoRows)

    private fun addDataOps(
        ops: ArrayList<ContentProviderOperation>,
        vCard: VCard,
        dataUri: Uri,
        rawContactId: Long? = null,
        backReference: Int? = null,
        androidGroupIds: List<Long>? = emptyList(),
        nameMode: ContactNameMode = ContactNameMode.ANDROID
    ) {
        fun insert(mimeType: String, columns: Map<String, Any?>) {
            val op = ContentProviderOperation.newInsert(dataUri)
                .withRawContactReference(rawContactId, backReference)
                .withValue(ContactsContract.Data.MIMETYPE, mimeType)
            for ((column, value) in columns) op.withValue(column, value)
            ops.add(op.build())
        }

        for (row in PhoneFields.rowsOf(vCard, nameMode)) insert(row.mimeType, row.columns)

        // Photo - handle both binary data and data URI format
        for (photo in vCard.photos) {
            val rawUrl = photo.url?.toString()
            val portraitTag = if (isPortraitPhoto(photo)) " (portrait)" else ""
            // The URL's scheme and length only: a contact's photo link is the contact's own data.
            val urlShape = rawUrl?.let { "${it.substringBefore(':', "?")}:(${it.length} chars)" }
            SyncLog.d(TAG, "Photo$portraitTag: data=${photo.data?.size ?: "null"} bytes, url=${urlShape ?: "null"}")
        }
        photoRow(primaryPhoto(vCard))?.let { insert(it.mimeType, it.columns) }

        // Group memberships (none written when the existing ones stay: mapToAndroidOps left them out of the delete)
        for (groupId in androidGroupIds.orEmpty()) {
            insert(GroupMembership.CONTENT_ITEM_TYPE, mapOf(GroupMembership.GROUP_ROW_ID to groupId))
        }
    }

    /**
     * Map a vCard date property (BDAY/ANNIVERSARY) to Android's Event.START_DATE string.
     *
     * Handles all four wire forms seen on Proton contacts (v1.6.23):
     *  - text values: our own uploads were text "19900215" through 2.2.9 and are "--02-15" for a date without a year.
     *    Since 2.2.1 a basic-form date is spelled the extended way here ("1990-02-15", "--02-15", see [ContactDates]),
     *    because several calendar and birthday apps skip the basic form; any other text is passed through verbatim;
     *  - real dates (BDAY:19900215, as web and our own uploads since 2.2.10 write one), formatted as yyyy-MM-dd; a
     *    date-time in UTC (BDAY:19900215T000000Z) reaches us as an Instant, which has no calendar date of its own, so its
     *    UTC date is taken. Before 2.2.1 such a date was dropped; a contact written without it gets its row once
     *    LegacyPhoneCopies makes it whole, and its edits keep it on Proton until then (ProtonFieldForms
     *    .carryNotDownloaded, 2.2.10);
     *  - Apple's omit-year convention (BDAY;X-APPLE-OMIT-YEAR=1604:16040215) — the sentinel
     *    year is stripped to Android's native year-less "--MM-dd" instead of leaking a
     *    literal year-1604 birthday;
     *  - RFC 6350 truncated dates (BDAY:--0215, written by iOS/DAVx5/...) — these land in
     *    ez-vcard's PartialDate slot (text and date both null) and were previously dropped
     *    silently.
     *
     * Internal rather than private because the contact filter has to read a birthday the same way
     * this writes one. `VCardContactView` used to do its own two-branch `text ?: date` read, so a
     * year-less BDAY looked absent to a rule and present to the row this mapper had just written
     * from the very same card, and the two disagreed about the same contact.
     *
     * Formatted with Locale.ROOT: with the phone's locale, String.format writes that locale's digits, so a phone set
     * to Arabic or Persian stored a birthday Android and Proton cannot read as a date.
     */
    internal fun parseDateProperty(prop: ezvcard.property.DateOrTimeProperty?): String? {
        if (prop == null) return null
        prop.text?.let { return ContactDates.toExtended(it) ?: it }
        prop.date?.let { date ->
            return try {
                val localDate = if (date is java.time.Instant) {
                    date.atOffset(java.time.ZoneOffset.UTC).toLocalDate()
                } else {
                    java.time.LocalDate.from(date)
                }
                val omitYear = prop.getParameter("X-APPLE-OMIT-YEAR")?.toIntOrNull()
                if (omitYear != null && omitYear == localDate.year) {
                    String.format(Locale.ROOT, "--%02d-%02d", localDate.monthValue, localDate.dayOfMonth)
                } else {
                    String.format(Locale.ROOT, "%04d-%02d-%02d", localDate.year, localDate.monthValue, localDate.dayOfMonth)
                }
            } catch (e: Exception) {
                null
            }
        }
        prop.partialDate?.let { partial ->
            val year = partial.year
            val month = partial.month
            val day = partial.date
            return when {
                year != null && month != null && day != null ->
                    String.format(Locale.ROOT, "%04d-%02d-%02d", year, month, day)
                month != null && day != null ->
                    String.format(Locale.ROOT, "--%02d-%02d", month, day)
                else -> null
            }
        }
        return null
    }

    /**
     * Try to decode a photo from a data URI (data:image/jpeg;base64,...).
     */
    private fun tryDecodePhotoUri(uri: String?): ByteArray? {
        if (uri == null) return null
        try {
            // Handle data URI format: data:image/jpeg;base64\,/9j/4A...
            val dataPrefix = "data:"
            if (uri.startsWith(dataPrefix)) {
                val base64Marker = "base64"
                val base64Idx = uri.indexOf(base64Marker, ignoreCase = true)
                if (base64Idx >= 0) {
                    // Skip past "base64" and any delimiter (comma, escaped comma)
                    var dataStart = base64Idx + base64Marker.length
                    while (dataStart < uri.length && (uri[dataStart] == ',' || uri[dataStart] == '\\')) {
                        dataStart++
                    }
                    val base64Data = uri.substring(dataStart).replace("\\s+".toRegex(), "")
                    return Base64.decode(base64Data, Base64.DEFAULT)
                }
            }
        } catch (e: Exception) {
            SyncLog.w(TAG, "Failed to decode photo URI: ${e.message}")
        }
        return null
    }

    private fun ContentProviderOperation.Builder.withRawContactReference(
        rawContactId: Long?,
        backReference: Int?
    ): ContentProviderOperation.Builder {
        return if (rawContactId != null) {
            withValue(ContactsContract.Data.RAW_CONTACT_ID, rawContactId)
        } else {
            withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, backReference!!)
        }
    }

    /**
     * The photos of a contact a download just wrote, beyond the thumbnail its batch holds: the full-size contact photo
     * ([writeDisplayPhotoFromVCard]) and Samsung's portrait ([writeSamsungProfileCardFromVCard]). Then the contact's
     * record of what the phone shows (ShownFields) takes the rows they are in, by which an edit's upload sees them
     * unchanged, and is put right where one of them did not get there, an image the phone cannot decode say
     * (R8C-REV-5): that upload takes a photo the phone showed and holds no more for one deleted there, and would delete
     * on Proton one the phone never had.
     *
     * Whether the provider has stored all of it: false while a contact photo is still on its way ([awaitPhotoStored]), which
     * marks the contact as edited once it gets there (R10B-REV-3).
     */
    fun writePhotos(
        provider: android.content.ContentProviderClient,
        rawContactId: Long,
        vCard: VCard,
        account: Account,
        nameMode: ContactNameMode,
    ): Boolean {
        val stored = writeDisplayPhotoFromVCard(provider, rawContactId, vCard, account)
        writeSamsungProfileCardFromVCard(provider, rawContactId, vCard, account)
        val avatar = imageOf(primaryPhoto(vCard)) != null
        val portrait = imageOf(portraitPhoto(vCard)) != null
        if (!avatar && !portrait) return stored
        try {
            val rows = HashMap<ShownFields.Kind, DataRow>()
            fun find(kind: ShownFields.Kind, mimeType: String) {
                val (id, version) = rowVersion(provider, rawContactId, mimeType) ?: return
                rows[kind] = DataRow(id, mimeType, emptyMap(), version)
            }
            if (avatar) find(ShownFields.Kind.AVATAR, Photo.CONTENT_ITEM_TYPE)
            if (portrait) find(ShownFields.Kind.PORTRAIT, SAMSUNG_PROFILE_CARD_MIMETYPE)
            val avatarThere = ShownFields.Kind.AVATAR in rows
            val portraitThere = ShownFields.Kind.PORTRAIT in rows
            if (avatarThere != avatar || portraitThere != portrait) {
                SyncLog.i(TAG, "Not every photo of raw contact $rawContactId reached the phone (contact photo $avatarThere of $avatar, portrait $portraitThere of $portrait); an edit's upload keeps Proton's")
            }
            provider.update(
                SyncUtils.asCallerSyncAdapter(ContentUris.withAppendedId(RawContacts.CONTENT_URI, rawContactId), account),
                android.content.ContentValues().apply { put(RawContacts.SYNC3, shownBy(vCard, nameMode, avatarThere, portraitThere, rows).text()) },
                null, null
            )
        } catch (e: Exception) {
            SyncLog.w(TAG, "Could not check the photos of raw contact $rawContactId: ${e.javaClass.simpleName}")
        }
        return stored
    }

    /**
     * Write the vCard's photo to the raw contact's display-photo asset URI.
     *
     * Why a separate call (and not just another batch op): Android's
     * `RawContacts.DisplayPhoto.CONTENT_DIRECTORY` is an *asset* URI, not a
     * regular row. It's written via `openAssetFile(...).createOutputStream()`
     * — there's no `ContentProviderOperation` form for it, so this can't
     * piggyback on the batch and has to run after the rawContactId is known.
     *
     * The thumbnail at `Photo.PHOTO` is still written via the regular batch
     * op in [mapToAndroidOps] for instant display (Photo.PHOTO is what the
     * dialer / calendar / lock-screen read for the small icon). Writing the
     * full-resolution display photo here ensures other apps that ask for
     * the high-res version (e.g. when a contact appears full-screen on
     * incoming call) get the original quality back.
     *
     * No-ops cleanly when the vCard has no photo, when the photo bytes are
     * empty, or when the asset write fails. Errors are logged at WARN level
     * so a single bad photo doesn't break the whole sync. False when a photo
     * was written and the provider had not stored it in time.
     */
    private fun writeDisplayPhotoFromVCard(
        provider: android.content.ContentProviderClient,
        rawContactId: Long,
        vCard: VCard,
        account: Account
    ): Boolean {
        val photoBytes = imageOf(primaryPhoto(vCard)) ?: return true

        var written = false
        return try {
            // Tagged as the sync adapter, which is right for the write itself but does not stop the
            // provider marking the contact changed once it has stored the photo; see awaitPhotoStored.
            val rawContactUri = SyncUtils.asCallerSyncAdapter(
                ContentUris.withAppendedId(ContactsContract.RawContacts.CONTENT_URI, rawContactId),
                account
            )
            val displayPhotoUri = Uri.withAppendedPath(
                rawContactUri, ContactsContract.RawContacts.DisplayPhoto.CONTENT_DIRECTORY
            )
            val rowBefore = rowVersion(provider, rawContactId, Photo.CONTENT_ITEM_TYPE)
            written = provider.openAssetFile(displayPhotoUri, "rw")?.use { afd ->
                afd.createOutputStream().use { out ->
                    out.write(photoBytes)
                }
                true
            } ?: false
            SyncLog.d(TAG, "Wrote display photo for raw contact $rawContactId: ${photoBytes.size} bytes")
            !written || awaitPhotoStored(provider, rawContactId, rowBefore)
        } catch (e: Exception) {
            SyncLog.w(TAG, "Display photo write failed for raw contact $rawContactId: ${e.message}")
            !written
        }
    }

    /** How long [awaitPhotoStored] waits for the provider; measured at 60 to 80 ms on a Note 10+. */
    private const val PHOTO_STORE_TIMEOUT_MS = 2_000L

    /**
     * Returns once the provider has stored a display photo written through its asset file, false when it
     * had not within [PHOTO_STORE_TIMEOUT_MS].
     *
     * The write returns as soon as the bytes are in the pipe. The provider stores the photo afterwards
     * on a background thread, and that step updates the photo row without the sync-adapter flag, so it
     * marks the contact as changed on the phone. Measured on a Note 10+ (Android 12): 60 to 80 ms after
     * the write, DIRTY went to 1 together with the new PHOTO_FILE_ID. The download clears DIRTY after
     * this call; before the wait, that clear came first and was undone, so the same sync uploaded the
     * contact it had just downloaded, with its photo re-encoded. The new size made contact filter rules
     * re-judge the contact, which downloaded it again: every photo contact went down and up on every
     * sync, losing a little photo quality each time.
     *
     * Waits for the photo row to change from [before]: a new row, or its DATA_VERSION bumped by the
     * provider's update. Not PHOTO_FILE_ID, which stays null for an image no larger than the thumbnail
     * size, so waiting for it stalled every small photo for the full timeout. On timeout (an image the
     * provider cannot decode never updates the row) the contact may upload once more, which is what
     * happened on every download before. An interrupt (a cancelled sync) ends the wait and leaves the
     * interrupt set for the sync loop to see.
     */
    private fun awaitPhotoStored(
        provider: android.content.ContentProviderClient,
        rawContactId: Long,
        before: Pair<Long, Long>?,
    ): Boolean {
        val start = android.os.SystemClock.elapsedRealtime()
        try {
            while (android.os.SystemClock.elapsedRealtime() - start < PHOTO_STORE_TIMEOUT_MS) {
                val now = rowVersion(provider, rawContactId, Photo.CONTENT_ITEM_TYPE)
                if (now != null && now != before) {
                    SyncLog.d(TAG, "Display photo for raw contact $rawContactId stored after ${android.os.SystemClock.elapsedRealtime() - start} ms")
                    return true
                }
                Thread.sleep(20)
            }
            SyncLog.d(TAG, "Display photo for raw contact $rawContactId not stored within $PHOTO_STORE_TIMEOUT_MS ms; the contact may upload once")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return false
    }

    /** The (_ID, DATA_VERSION) of a raw contact's row of the kind [mimeType], or null without one. */
    private fun rowVersion(provider: android.content.ContentProviderClient, rawContactId: Long, mimeType: String): Pair<Long, Long>? =
        provider.query(
            ContactsContract.Data.CONTENT_URI,
            arrayOf(ContactsContract.Data._ID, ContactsContract.Data.DATA_VERSION),
            "${ContactsContract.Data.RAW_CONTACT_ID} = ? AND ${ContactsContract.Data.MIMETYPE} = ?",
            arrayOf(rawContactId.toString(), mimeType),
            null
        )?.use { c -> if (c.moveToFirst()) c.getLong(0) to c.getLong(1) else null }

    /**
     * Restore Samsung's `vnd.sec.cursor.item/profile_card` row from a portrait PHOTO
     * carried in the vCard.
     *
     * Samsung Contacts has a "profile card" — a large portrait/landscape image
     * shown alongside the regular round avatar — stored as a vendor-specific data
     * row. We round-trip it via Proton by emitting a second `PHOTO` property
     * marked with `X-SAMSUNG-PORTRAIT=1`; on download, this writer recreates the
     * row with sane defaults.
     *
     * Best-effort: we synthesize `data1` JSON (full-image crop + centered square
     * crop) and a SHA-1 hash for `data14`, and write the JPEG bytes into `data15`.
     * Samsung's UI may render directly from `data15` even without the internal
     * `data2`/`data3` photo file IDs (which only its own writer can mint). If
     * Samsung ignores the row, the [MANAGED_MIMETYPES] allow-list delete still
     * keeps any pre-existing profile_card row untouched, so nothing regresses.
     */
    private fun writeSamsungProfileCardFromVCard(
        provider: android.content.ContentProviderClient,
        rawContactId: Long,
        vCard: VCard,
        account: Account
    ) {
        val original = imageOf(portraitPhoto(vCard)) ?: return
        // The insert below carries the whole image in DATA15, one Binder call with the same limit as a
        // batch. A portrait over the budget is stored at the size the upload caps portraits to anyway.
        val photoBytes = if (original.size <= PORTRAIT_MAX_BYTES) {
            original
        } else {
            scaledJpeg(original, me.proton.sync.SyncConstants.MAX_CONTACT_PHOTO_SIZE)
                ?.takeIf { it.size <= PORTRAIT_MAX_BYTES }
                ?: scaledJpeg(original, BATCH_PHOTO_DIM)?.takeIf { it.size <= PORTRAIT_MAX_BYTES }
                ?: run {
                    SyncLog.w(TAG, "Samsung profile_card for raw contact $rawContactId skipped: ${original.size} bytes and cannot be shrunk")
                    return
                }
        }

        try {
            val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(photoBytes, 0, photoBytes.size, opts)
            val w = opts.outWidth.coerceAtLeast(1)
            val h = opts.outHeight.coerceAtLeast(1)
            val sq = minOf(w, h)
            val sqLeft = (w - sq) / 2
            val sqTop = (h - sq) / 2
            val data1Json =
                """{"crop_rect":[0,0,$w,$h],"square_crop_rect":[$sqLeft,$sqTop,${sqLeft + sq},${sqTop + sq}],"name_color":"adaptive,-405132"}"""

            val hash = java.security.MessageDigest.getInstance("SHA-1").digest(photoBytes)
            val hashB64 = Base64.encodeToString(hash, Base64.NO_WRAP)

            val dataUri = SyncUtils.asCallerSyncAdapter(ContactsContract.Data.CONTENT_URI, account)
            // Idempotent: replace any existing profile_card row for this contact.
            provider.delete(
                dataUri,
                "${ContactsContract.Data.RAW_CONTACT_ID} = ? AND ${ContactsContract.Data.MIMETYPE} = ?",
                arrayOf(rawContactId.toString(), SAMSUNG_PROFILE_CARD_MIMETYPE)
            )
            val values = android.content.ContentValues().apply {
                put(ContactsContract.Data.RAW_CONTACT_ID, rawContactId)
                put(ContactsContract.Data.MIMETYPE, SAMSUNG_PROFILE_CARD_MIMETYPE)
                put(ContactsContract.Data.DATA1, data1Json)
                put(ContactsContract.Data.DATA14, hashB64)
                put(ContactsContract.Data.DATA15, photoBytes)
            }
            provider.insert(dataUri, values)
            SyncLog.d(TAG, "Wrote Samsung profile_card for raw contact $rawContactId: ${photoBytes.size} bytes (${w}x$h)")
        } catch (e: Exception) {
            SyncLog.w(TAG, "Samsung profile_card write failed for raw contact $rawContactId: ${e.message}")
        }
    }

}
